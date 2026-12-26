package com.tianmu.agent.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianmu.agent.adapters.storage.*;
import com.tianmu.agent.api.*;
import com.tianmu.agent.application.*;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.core.PreparationTypes.*;
import com.tianmu.agent.core.TaskTypes.*;
import com.tianmu.agent.model.ModelPort;
import com.tianmu.agent.runtime.*;
import com.tianmu.agent.runtime.control.*;
import com.zaxxer.hikari.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@EnabledIfEnvironmentVariable(named="AGENT_STORAGE_IT",matches="true")
class RunBoundaryIntegrationTest {
    private static final String MARK="本周差评率 97% E6_PRIVATE_83c2";
    private final AccessScope owner=new AccessScope("it_"+UUID.randomUUID().toString().substring(0,8),"alice",Set.of(1001L));
    private HikariDataSource source;
    private JdbcTemplate db;
    private MysqlRunRepository repository;
    private SseEventStreams streams;
    private MockMvc mvc;

    @BeforeEach void open(@TempDir Path objects) {
        var url=System.getenv("AGENT_JDBC_URL");
        assertTrue(url!=null && url.matches("jdbc:mysql://[^/]+/[^?]*_it(?:\\?.*)?"));
        var config=new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("AGENT_DB_USER"));
        config.setPassword(System.getenv("AGENT_DB_PASSWORD"));
        config.setConnectionInitSql("SET time_zone = '+00:00'");
        source=new HikariDataSource(config);
        db=new JdbcTemplate(source);
        Flyway.configure().dataSource(source).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        var json=new ObjectMapper().findAndRegisterModules();
        repository=new MysqlRunRepository(source,json,new RedisMemoryCache(json,false,"",0,""),
                new FileObjectStore(objects),Duration.ofMinutes(10),16);
        streams=new SseEventStreams();
        var runs=new RunService(null,null,repository,new org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor());
        mvc=MockMvcBuilders.standaloneSetup(new AgentController(runs,token->owner,streams)).build();
    }

    @AfterEach void close(){
        if(streams!=null)streams.close();
        try {
            // The shared outbox is drained in small batches, including by unrelated memory tests.
            if (db!=null) db.update("DELETE FROM agent_outbox WHERE tenant_id=? AND destination='MEMORY_REFRESH' AND status='PENDING'",
                    owner.tenantId());
        } finally {
            if (repository!=null) repository.close();
            if (source!=null) source.close();
        }
    }

    private RunState create(){return repository.create("fixture",owner,null,null,null).run();}

    @Test void cancellationAndSuccessHaveOneDurableWinner() throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        int won=0;
        try {
            for(int i=-2;i<100;i++){
                var run=create();
                run.start();
                var ticket=run.reserveFinalResponse();
                var start=new CyclicBarrier(2);
                Callable<Boolean> answer=()->run.succeed(ticket,new Answer("approved",List.of()),StopReason.ANSWER);
                boolean committed;
                if(i==-2){run.cancel();committed=answer.call();assertFalse(committed);}
                else if(i==-1){committed=answer.call();run.cancel();assertTrue(committed);}
                else {
                    var a=pool.submit(()->{start.await(5,TimeUnit.SECONDS);return answer.call();});
                    var b=pool.submit(()->{start.await(5,TimeUnit.SECONDS);run.cancel();return true;});
                    committed=a.get(10,TimeUnit.SECONDS);
                    b.get(10,TimeUnit.SECONDS);
                    if(committed)won++;
                }
                run.cancel();
                run.fail("LATE");
                var stored=repository.load(run.id,owner);
                assertEquals(committed?Status.SUCCEEDED:Status.CANCELLED,stored.snapshot().status());
                assertEquals(stored.snapshot().status(),run.snapshot().status());
                assertEquals(1,stored.events().after(0).events().stream().filter(e->e.type().equals("DONE")).count());
                assertEquals(committed?1:0,db.queryForObject("SELECT COUNT(*) FROM agent_message WHERE run_id=? AND role='ASSISTANT'",Integer.class,run.id.toString()));
                assertThrows(AgentException.class,run::modelCallStarted);
                assertEquals(0,run.snapshot().modelCalls());
            }
            System.out.printf("E5,race,%d,%d,102%n",won,100-won);
        } finally {pool.shutdownNow();}
    }

    @Test void waitingRestoresUnsettledChargesAndBackgroundHighWaterMark() {
        var run=create();
        run.start();
        run.configureBudget(LoopPolicy.defaults());
        run.modelCallStarted();
        var control=run.callControl(run.deadline(),new CancellationToken());
        ModelBudget.execute(control,"text",false,()->new ObjectMapper().createObjectNode());
        run.modelCallStarted();
        assertThrows(AgentException.class,()->ModelBudget.execute(control,"text",false,()->{
            throw new AgentException("MODEL_CALL_TIMEOUT","fixture");
        }));
        run.backgroundModelCalls(3);
        var op=new PendingOperation(UUID.randomUUID(),"feedback-analysis",run.deadline());
        run.execution().observe(new ToolCall("analyze_feedback",Map.of()),new ToolResult("analyze_feedback",Map.of(),null,null,op));
        run.waitFor(op);
        var restored=repository.load(run.id,owner);
        try(var loop=new LoopControl(LoopPolicy.defaults())){
            loop.arm(restored);
            for(int n:List.of(3,2,3,4,4))restored.backgroundModelCalls(n);
            assertTrue(restored.completeOperation(op,new ToolResult("analyze_feedback",Map.of(),null)));
            loop.arm(restored);
            var budget=restored.modelBudget().snapshot();
            System.out.printf("E5,budget,%d,%d,%d,%d%n",budget.charged(),budget.unknown(),restored.snapshot().backgroundModelCalls(),restored.snapshot().totalModelCalls());
            assertEquals(run.modelBudget().snapshot(),budget);
            assertEquals(2*budget.reservation(),budget.charged());
            assertEquals(2,budget.unknown());
            assertEquals(6,repository.load(run.id,owner).snapshot().totalModelCalls());
        } finally {restored.cancel();}
    }

    @Test void revokeBeforeBindingOrBeforeDeliveryCannotPublishAnAnswer(){
        for(boolean bindFirst:List.of(true,false)){
            var run=create();
            run.start();
            var op=new PendingOperation(UUID.randomUUID(),"feedback-analysis",run.deadline());
            var ready=new ToolResult("analyze_feedback",Map.of(),null);
            run.execution().observe(new ToolCall("analyze_feedback",Map.of()),new ToolResult("analyze_feedback",Map.of(),null,null,op));
            run.waitFor(op);
            if(bindFirst)assertTrue(run.completeOperation(op,ready));
            run.memoryGuard(()->{throw new AgentException("FORBIDDEN","fixture");});
            var denial=assertThrows(AgentException.class,()->{
                if(!bindFirst)run.completeOperation(op,ready);
                run.checkpoint();
            });
            assertEquals("FORBIDDEN",denial.code());
            assertEquals(bindFirst?Status.RUNNING:Status.WAITING_OPERATION,repository.load(run.id,owner).snapshot().status());
            run.fail(denial.code());
            assertNull(repository.load(run.id,owner).snapshot().answer());
        }
    }

    private MvcResult subscribe(RunState run,long after) throws Exception {
        return mvc.perform(get("/api/agent/runs/"+run.id+"/events").header("Authorization","Bearer test")
                .header("Last-Event-ID",Long.toString(after))).andReturn();
    }
    private String sse(MvcResult result) throws Exception {
        result.getAsyncResult(10000);
        var response=mvc.perform(asyncDispatch(result)).andReturn().getResponse();
        assertEquals(200,response.getStatus());
        var body=response.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("event:DONE"),body);
        return body;
    }

    @Test void terminalEventsStillReachReconnectingClients() throws Exception {
        var run=create();
        run.start();
        for(long i=run.events().after(0).lastSequence();i<509;i++)run.emit("PROGRESS",Map.of("stage","running"));
        run.emit("TEXT_START",Map.of("step",1));
        run.emit("TEXT_END",Map.of("step",1));
        run.succeed(new Answer("approved",List.of()));
        for(int cursor:List.of(0,509,510,511)){
            var body=sse(subscribe(run,cursor));
            var ids=body.lines().filter(line->line.startsWith("id:")).map(line->Integer.parseInt(line.substring(3))).toList();
            System.out.printf("E6,cursor,%d,%d,%d%n",cursor,ids.size(),ids.get(ids.size()-1));
            assertEquals(java.util.stream.IntStream.rangeClosed(cursor+1,512).boxed().toList(),ids);
            assertEquals(cursor<511,body.contains("event:ANSWER"));
            assertEquals("approved",repository.load(run.id,owner).snapshot().answer().text());
        }
    }

    private void prepare(RunState run,String type){
        Map<String,Object> values=switch(type) {
            case "video.metric" -> Map.of("video_id",1001L,"metric","bullet_count","date",run.businessDate.minusDays(1).toString());
            case "video.content" -> Map.of("video_id",1001L);
            case "creator.draft" -> Map.of("video_id",1001L,"kind","COMMENT");
            case "danmaku.report" -> Map.of("video_id",1001L,"start","2026-01-01T00:00:00","end","2026-01-02T00:00:00");
            default -> Map.of();
        };
        var spec=new Specification(type,values,Map.of());
        var req=new PreparedRequest(run.message,run.query(),Emotion.NEUTRAL,Set.of(),Set.of(),Intent.OTHER,spec);
        run.prepared(new Result(Route.HARNESS,req,null,null));
        run.task(new PreparedTask(run.id,run.message,run.query(),run.businessDate,"Asia/Shanghai",owner,req,spec,
                Map.of(),type.equals("conversation")?Set.of("ask_clarification"):
                Set.of("read_skill","ask_clarification","query_video_metrics"),run.deadline(),run.modelCallLimit()));
    }

    private long elapsed(RunState run,List<Event> events,String type){
        return events.stream().filter(e->e.type().equals(type)).findFirst()
                .map(e->Duration.between(run.createdAt,e.at()).toMillis()).orElse(-1L);
    }

    @Test void unverifiedTextNeverLeavesProtectedCalls() throws Exception {
        var leaks=new ArrayList<String>();
        try(var f=new HarnessLifecycleTest.Fixture()){
            for(String scenario:List.of("conversation","video.metric","danmaku.report","creator.draft","video.content",
                    "unknown","private","persistent","veto","cancel","intermediate","approved","unbound")){
                var run=create();
                boolean plain=scenario.equals("conversation");
                boolean approved=scenario.equals("approved");
                var type=switch(scenario){
                    case "private","persistent","veto" -> "conversation";
                    case "cancel","intermediate","approved" -> "video.metric";
                    default -> scenario;
                };
                if(!scenario.equals("unbound"))prepare(run,type);
                if(scenario.equals("private"))run.memory(new MemoryTypes.View(1,"private context",List.of(),false));
                if(scenario.equals("persistent"))run.memory(MemoryTypes.View.empty().withPersistent(List.of(
                        new MemoryTypes.Persistent(UUID.randomUUID(),1,"USER","alice","PREFERENCE","fixture"))));
                var model=new ModelPort(){
                    public boolean streamsText(){return true;}
                    public Decision decide(ModelContext c){throw new AssertionError("missing control");}
                    public Decision decide(ModelContext c,CallControl control){
                        control.textOutput().accept(plain?"hello":MARK);
                        if(plain)return Decision.answer("hello",List.of());
                        if(scenario.equals("cancel"))run.cancel();
                        if(scenario.equals("intermediate") && c.observations().isEmpty())
                            return Decision.tool("read_skill",Map.of("name","video-metrics"));
                        if(approved){
                            if(c.observations().isEmpty())return LoopControlTest.query();
                            return Decision.answer("128",List.of(run.execution().evidence().snapshot().keySet().iterator().next()));
                        }
                        return Decision.answer(MARK,List.of("forged"));
                    }
                };
                if(approved)run.execution().activateSkill("video-metrics");
                var runtime=AgentRuntimeFactory.create(model,f.tools,f.harness);
                var veto=new com.tianmu.agent.runtime.spi.ContextAuthority(){
                    public void verify(RunState r){}
                    public boolean permitsStreaming(RunState r){return !scenario.equals("veto");}
                };
                org.springframework.test.util.ReflectionTestUtils.setField(runtime,"contextAuthorities",List.of(new VideoAnswerBoundary(),veto));
                var live=subscribe(run,0);
                runtime.execute(run);
                var snapshot=repository.load(run.id,owner).snapshot();
                assertTrue(AgentTypes.terminal(snapshot.status()),scenario);
                var events=repository.load(run.id,owner).events().after(0).events();
                var body=sse(live);
                var replay=sse(subscribe(run,1));
                boolean saved=events.stream().anyMatch(e->e.data().toString().contains(MARK));
                boolean history=repository.messages(run.sessionId,owner,Long.MAX_VALUE).stream().anyMatch(m->m.text().contains(MARK));
                assertFalse(history);
                assertTrue(events.stream().anyMatch(e->e.type().equals("PROGRESS")));
                if(scenario.equals("intermediate"))assertEquals(2,snapshot.modelCalls());
                System.out.printf("E6,stream,%s,%s,%s,%d,%b,%b,%b,%b,%d,%d,%d%n",scenario,snapshot.status(),snapshot.errorCode(),
                        snapshot.modelCalls(),saved,body.contains(MARK),replay.contains(MARK),history,
                        elapsed(run,events,"PROGRESS"),elapsed(run,events,"TEXT_DELTA"),elapsed(run,events,"ANSWER"));
                if(saved || body.contains(MARK) || replay.contains(MARK) || history)leaks.add(scenario);
                if(plain || approved){
                    assertEquals(Status.SUCCEEDED,snapshot.status(),scenario);
                    if(plain)assertTrue(body.contains("event:TEXT_DELTA") && body.contains("hello"));
                    assertEquals(1,body.lines().filter("event:ANSWER"::equals).count());
                }else{
                    assertTrue(snapshot.modelCalls()>0,scenario);
                    assertNull(snapshot.answer(),scenario);
                }
            }
        }
        assertEquals(List.of(),leaks);
    }
}
