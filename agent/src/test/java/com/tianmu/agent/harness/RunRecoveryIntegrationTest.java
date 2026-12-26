package com.tianmu.agent.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianmu.agent.adapters.storage.*;
import com.tianmu.agent.application.*;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.core.PreparationTypes.*;
import com.tianmu.agent.runtime.*;
import com.tianmu.agent.runtime.control.LoopPolicy;
import com.zaxxer.hikari.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Dedicated single-writer MySQL only. Derived cache disabled. No production credentials or public endpoints. */
@EnabledIfEnvironmentVariable(named="AGENT_STORAGE_IT",matches="true")
class RunRecoveryIntegrationTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AccessScope owner = new AccessScope("it_"+UUID.randomUUID().toString().substring(0,8),"alice",Set.of(1001L));
    private HikariDataSource source;
    private JdbcTemplate db;
    private MysqlRunRepository repository;

    private void connect() {
        String url=System.getenv("AGENT_JDBC_URL");
        assertTrue(url!=null && url.matches("jdbc:mysql://[^/]+/[^?]*_it(?:\\?.*)?"));
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("AGENT_DB_USER"));
        config.setPassword(System.getenv("AGENT_DB_PASSWORD"));
        config.setConnectionInitSql("SET time_zone = '+00:00'");
        config.setMaximumPoolSize(6);
        source=new HikariDataSource(config);
        db=new JdbcTemplate(source);
    }

    @BeforeEach void open() {
        connect();
        Flyway.configure().dataSource(source).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        startWriter();
    }
    private void startWriter() {
        repository=new MysqlRunRepository(source,json,new RedisMemoryCache(json,false,"",0,""),
                new FileObjectStore(directory),Duration.ofMinutes(15),16);
    }
    @AfterEach void close() {
        try {
            // The shared outbox is drained in small batches, including by unrelated memory tests.
            if (db!=null) db.update("DELETE FROM agent_outbox WHERE tenant_id IN (?,?) AND destination='MEMORY_REFRESH' AND status='PENDING'",
                    owner.tenantId(),owner.tenantId()+"b");
        } finally {
            if (repository!=null) repository.close();
            if (source!=null) source.close();
        }
    }

    @Test void capacity() throws Exception {
        try { RunAdmissionTest.exercise(repository,owner); }
        finally {
            assertEquals(200,db.queryForObject("SELECT COUNT(*) FROM agent_message WHERE tenant_id=? AND role='USER'",Integer.class,owner.tenantId()));
        }
    }

    private RunState waiting(String kind) {
        var r=repository.create("只根据视频1001最近30天的评论和弹幕生成报告，不读取视频内容",owner,null,null,null).run();
        r.start();
        String tool="analyze_feedback";
        if (kind.equals("feedback-report")) {
            tool="create_feedback_report";
            r.configureBudget(LoopPolicy.defaults());
            var spec=com.tianmu.agent.preparation.TaskMeaning.defaults().resolve(r.query(),r.businessDate,r.createdAt);
            r.prepared(new Result(Route.HARNESS,new PreparedRequest(r.message,r.query(),Emotion.NEUTRAL,Set.of(),Set.of(),
                    Intent.DANMAKU_REPORT,spec),null,null));
            var assembler=new TaskAssembler(new com.tianmu.agent.skill.SkillCatalog(),
                    new com.tianmu.agent.prompt.PromptCatalog(),new com.tianmu.agent.tool.ToolCatalog());
            r.task(assembler.assemble(r));
        }
        var op=new PendingOperation(UUID.randomUUID(),kind,r.deadline());
        r.execution().observe(new ToolCall(tool,Map.of(),"id","group"),
                new ToolResult(tool,Map.of("status","PENDING"),null,null,op));
        r.waitFor(op);
        return r;
    }

    @Test void blockedFirstPage() {
        var created=new ArrayList<RunState>();
        for(int i=0;i<100;i++)created.add(waiting("feedback-analysis"));
        var blocked=new HashSet<UUID>();
        created.subList(0,32).forEach(r->blocked.add(r.id));
        repository.close();
        startWriter();
        var queue=new Queue();
        var resumed=new ArrayList<UUID>();
        var runs=new RunService(new RequestOrchestrator(null,null,null,null,null){
            @Override public void resume(RunState r){resumed.add(r.id);}
        },mock(RuntimeHarness.class),repository,queue);
        try {
            var coverage=new ArrayList<Integer>();
            for(int i=0;i<4;i++){
                runs.maintain();
                coverage.add((int)runs.waiting().stream().filter(r->r.owner.equals(owner)).count());
            }
            long eligible=runs.waiting().stream().filter(r->r.owner.equals(owner) && !blocked.contains(r.id)).count();
            for (var r:runs.waiting()) if (r.owner.equals(owner) && !blocked.contains(r.id))
                runs.resumeOperation(r,r.snapshot().operation(),new ToolResult("analyze_feedback",Map.of("status","READY"),null));
            queue.drain();
            System.out.printf("E3,%s,%d,%d%n",coverage,eligible,resumed.size());
            assertEquals(68,new HashSet<>(resumed).size());
            assertEquals(68,resumed.size());
            assertEquals(List.of(32,64,96,100),coverage);
            assertEquals(68,eligible);
        } finally {
            for(var r:created)repository.load(r.id,owner).cancel();
            queue.shutdown();
        }
    }

    private static final class Queue extends ThreadPoolTaskExecutor {
        final Deque<Runnable> pending=new ArrayDeque<>();
        int reject;
        Queue(){initialize();}
        @Override public void execute(Runnable work) {
            if (reject>0) { reject--; throw new RejectedExecutionException("fixture full"); }
            pending.add(work);
        }
        void drain(){while(!pending.isEmpty())pending.removeFirst().run();}
    }

    @Test void rejectThenPollAgain() {
        var run=waiting("feedback-analysis");
        var op=run.snapshot().operation();
        var result=new ToolResult("analyze_feedback",Map.of("status","READY"),null);
        var queue=new Queue();
        var resumed=new ArrayList<UUID>();
        var runs=new RunService(new RequestOrchestrator(null,null,null,null,null) {
            @Override public void resume(RunState r) {resumed.add(r.id);}
        },null,repository,queue);
        try {
            queue.reject=3;
            for(int i=0;i<3 && run.snapshot().status()==Status.WAITING_OPERATION;i++)runs.resumeOperation(run,op,result);
            var afterReject=repository.load(run.id,owner).snapshot();
            for(int i=0;i<5 && run.snapshot().status()==Status.WAITING_OPERATION;i++)runs.resumeOperation(run,op,result);
            int queued=queue.pending.size();
            var beforeWorker=repository.load(run.id,owner).snapshot().status();
            queue.drain();
            System.out.printf("E4,rejection,%s,%s,%d,%s,%d%n",afterReject.status(),afterReject.errorCode(),queued,beforeWorker,resumed.size());
            assertEquals(Status.WAITING_OPERATION,afterReject.status());
            assertEquals(Status.WAITING_OPERATION,beforeWorker);
            assertEquals(1,queued);
            assertEquals(List.of(run.id),resumed);
        } finally {run.cancel();queue.shutdown();}
    }


    @Test void staleProjectionCannotReplayCommittedBinding() {
        var run=waiting("feedback-analysis");
        var op=run.snapshot().operation();
        var stale=repository.load(run.id,owner);
        var ready=new ToolResult("analyze_feedback",Map.of("status","READY"),null);
        assertTrue(run.completeOperation(op,ready));
        var queue=new Queue();
        try {
            var runs=new RunService(new RequestOrchestrator(null,null,null,null,null){
                @Override public void resume(RunState r){fail("unknown commit must not be replayed");}
            },null,repository,queue);
            runs.resumeOperation(stale,op,ready);
            queue.drain();
            assertEquals("RUNNER_LOST",repository.load(run.id,owner).snapshot().errorCode());
        } finally {queue.shutdown();}
    }

    @Test void saveRollbackLeavesTheSameWaitAndCanBePolledAgain() {
        var run=waiting("feedback-analysis");
        var op=run.snapshot().operation();
        var queue=new Queue();
        var resumed=new ArrayList<UUID>();
        var runs=new RunService(new RequestOrchestrator(null,null,null,null,null){
            @Override public void resume(RunState r){resumed.add(r.id);}
        },null,repository,queue);
        var ready=new ToolResult("analyze_feedback",Map.of("status","READY"),null);
        String trigger="reject_binding_"+owner.tenantId();
        try {
            db.execute("CREATE TRIGGER "+trigger+" BEFORE UPDATE ON agent_run FOR EACH ROW "
                    +"BEGIN IF OLD.run_id='"+run.id+"' AND OLD.status='WAITING_OPERATION' AND NEW.status='RUNNING' "
                    +"THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture'; END IF; END");
            try {
                runs.resumeOperation(run,op,ready);
                queue.drain();
                assertTrue(resumed.isEmpty());
                assertEquals(op,repository.load(run.id,owner).snapshot().operation());
                assertEquals(op,run.execution().observations().get(0).pending());
            } finally {db.execute("DROP TRIGGER "+trigger);}
            runs.resumeOperation(run,op,ready);
            queue.drain();
            assertEquals(List.of(run.id),resumed);
        } finally {run.cancel();queue.shutdown();}
    }

    @Test void duplicateCannotRevealExpiredOrRevokedContent() {
        String key=UUID.randomUUID().toString();
        var original=repository.create("first",owner,null,key,null).run();
        var reduced=new AccessScope(owner.tenantId(),owner.userId(),Set.of(1002L));
        assertEquals("FORBIDDEN",assertThrows(AgentException.class,
                ()->repository.create("changed",reduced,null,key,null)).code());
        var bob=new AccessScope(owner.tenantId(),"bob",Set.of(1001L));
        var other=repository.create("first",bob,null,key,null).run();
        assertNotEquals(original.id,other.id);
        original.cancel();
        other.cancel();
        db.update("UPDATE agent_run SET data_expires_at=UTC_TIMESTAMP(6) WHERE run_id=?",original.id.toString());
        assertEquals("RUN_NOT_FOUND",assertThrows(AgentException.class,
                ()->repository.create("first",owner,null,key,null)).code());
    }

    @Test void modelAndTenantRemainPartOfAdmission() {
        for (com.tianmu.agent.runtime.store.RunRepository store : List.of(repository,new MemoryRunRepository())) {
            var other=new AccessScope(owner.tenantId()+"b",owner.userId(),owner.readableVideoIds());
            var model=new com.tianmu.agent.model.RuntimeModelCatalog.Choice("a","A","a","1");
            var changed=new com.tianmu.agent.model.RuntimeModelCatalog.Choice("b","B","b","1");
            var original=store.create("first",owner,null,"same",null,null,model).run();
            var independent=store.create("first",other,null,"same",null,null,model).run();
            try {
                assertNotEquals(original.id,independent.id);
                assertEquals(original.id,store.create("first",owner,null,"same",null,null,model,false).run().id);
                assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(AgentException.class,
                        ()->store.create("first",owner,null,"same",null,null,changed,false)).code());
            } finally { original.cancel(); independent.cancel(); }
        }
    }

    @Test void failedPageKeepsCursorAndOlderWaitAppearsOnWrap() {
        repository.close();
        var flaky=new org.springframework.jdbc.datasource.DelegatingDataSource(source) {
            boolean unavailable;
            @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                if(unavailable) throw new java.sql.SQLTransientConnectionException("fixture");
                return super.getConnection();
            }
        };
        repository=new MysqlRunRepository(flaky,json,new RedisMemoryCache(json,false,"",0,""),
                new FileObjectStore(directory),Duration.ofMinutes(15),16);
        var early=repository.create("early",owner,null,null,null).run();
        var created=new ArrayList<RunState>();
        try {
            for(int i=0;i<33;i++)created.add(waiting("feedback-analysis"));
            var first=repository.recoverWaiting();
            assertEquals(32,first.size());
            early.start();
            var op=new PendingOperation(UUID.randomUUID(),"feedback-analysis",early.deadline());
            early.execution().observe(new ToolCall("analyze_feedback",Map.of()),
                    new ToolResult("analyze_feedback",Map.of(),null,null,op));
            early.waitFor(op);
            flaky.unavailable=true;
            try { assertEquals("STORAGE_UNAVAILABLE",assertThrows(AgentException.class,repository::recoverWaiting).code()); }
            finally { flaky.unavailable=false; }
            assertEquals(List.of(created.get(32).id),repository.recoverWaiting().stream().map(r->r.id).toList());
            assertEquals(early.id,repository.recoverWaiting().get(0).id);
            repository.close();
            startWriter();
            assertEquals(early.id,repository.recoverWaiting().get(0).id);
        } finally {
            repository.load(early.id,owner).cancel();
            for(var r:created)repository.load(r.id,owner).cancel();
        }
    }

    @Test void staleLeaseCannotBindQueuedResult() {
        var run=waiting("feedback-analysis");
        var op=run.snapshot().operation();
        var queue=new Queue();
        var harness=mock(RuntimeHarness.class);
        var runs=new RunService(new RequestOrchestrator(null,null,null,null,null){
            @Override public void resume(RunState r){fail("fenced worker must not resume");}
        },harness,repository,queue);
        try {
            runs.maintain();
            assertEquals(1,runs.waiting().size());
            run=runs.waiting().get(0);
            runs.resumeOperation(run,op,new ToolResult("analyze_feedback",Map.of(),null));
            db.update("UPDATE agent_run SET lease_owner=? WHERE run_id=?",UUID.randomUUID().toString(),run.id.toString());
            queue.drain();
            assertTrue(runs.waiting().isEmpty());
            assertEquals(0,runs.pendingTerminals());
            org.mockito.Mockito.verify(harness).discard(run.id);
            assertEquals(op,repository.load(run.id,owner).snapshot().operation());
            assertEquals("WAITING_OPERATION",db.queryForObject("SELECT status FROM agent_run WHERE run_id=?",String.class,run.id.toString()));
        } finally {
            queue.shutdown();
            repository.close();
            startWriter();
            repository.load(run.id,owner).cancel();
        }
    }

    @Test void equalTimestampsAndWrapAround() {
        var created=new ArrayList<RunState>();
        try {
            for(int n:List.of(31,32,33,64,65)) {
                while(created.size()<n) created.add(waiting("feedback-analysis"));
                db.update("UPDATE agent_run SET created_at=? WHERE tenant_id=?",java.sql.Timestamp.from(created.get(0).createdAt),owner.tenantId());
                repository.close();
                startWriter();
                var ids=new HashSet<UUID>();
                for(int p=0;p<(n+31)/32;p++)
                    for(var r:repository.recoverWaiting()) if (r.owner.equals(owner))assertTrue(ids.add(r.id));
                System.out.printf("E3,tie,%d,%d%n",n,ids.size());
                assertEquals(n,ids.size());
            }
            var next=repository.recoverWaiting();
            assertFalse(next.isEmpty());
            var earliest=next.get(0);
            var bad=next.get(1);
            String original=db.queryForObject("SELECT continuation_json FROM agent_run WHERE run_id=?",String.class,bad.id.toString());
            db.update("UPDATE agent_run SET continuation_json='{}' WHERE run_id=?",bad.id.toString());
            var seen=new HashSet<UUID>();
            try {
                earliest.cancel();
                for(int i=0;i<5;i++)repository.recoverWaiting().forEach(r->seen.add(r.id));
                assertEquals(63,seen.size());
                assertFalse(seen.contains(bad.id));
            } finally {
                db.update("UPDATE agent_run SET continuation_json=? WHERE run_id=?",original,bad.id.toString());
            }
            for(int i=0;i<4;i++)repository.recoverWaiting().forEach(r->seen.add(r.id));
            assertTrue(seen.contains(bad.id));
        } finally {
            for(var r:created)repository.load(r.id,owner).cancel();
        }
    }

    @Test void cancellationOrRevocationDuringQueueingWins() {
        for(boolean cancel:List.of(true,false)){
            var run=waiting("feedback-analysis");
            var queue=new Queue();
            var runs=new RunService(new RequestOrchestrator(null,null,null,null,null) {
                @Override public void resume(RunState r){fail("stale result must not run");}
            },null,repository,queue);
            try {
                runs.resumeOperation(run,run.snapshot().operation(),new ToolResult("analyze_feedback",Map.of("status","READY"),null));
                if(cancel)run.cancel();
                else run.memoryGuard(()->{throw new AgentException("FORBIDDEN","fixture");});
                queue.drain();
                var end=repository.load(run.id,owner).snapshot();
                assertEquals(cancel?Status.CANCELLED:Status.FAILED,end.status());
                if(!cancel)assertEquals("FORBIDDEN",end.errorCode());
                assertNull(end.answer());
            } finally {queue.shutdown();}
        }
    }

    private ToolResult receipt(RunState run) {
        String evidence=run.execution().evidence().snapshot().keySet().iterator().next();
        var ref=repository.reuseOrSaveReport(run.id,run.owner,evidence,"<p>fixture</p>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new ToolResult("create_feedback_report",Map.of("status","READY","url",ref.url(),"artifact_id",ref.artifactId()),evidence);
    }

    private RunService service(HarnessLifecycleTest.Fixture f,Queue queue,UUID stopAfterBinding) {
        var authority=new FeedbackReportAuthority(repository);
        var delivery=new DeliveryService(f.harness,authority);
        var runtime=new AgentRuntime(context->{throw new AssertionError("Should deliver without another model call");},
                f.tools,f.harness,new com.tianmu.agent.prompt.PromptCatalog(),delivery,
                new BusinessTaskExecutionPolicy(),new BusinessCompletionEvaluator(),authority);
        var orchestrator=new RequestOrchestrator(null,runtime,f.harness) {
            @Override public void resume(RunState run) {
                if (!run.id.equals(stopAfterBinding)) super.resume(run);
            }
        };
        return new RunService(orchestrator,f.harness,repository,queue);
    }

    // One writer holds five independent reports at A/B/C/D/E. Only the parent kills this JVM.
    public static void main(String[] args) throws Exception {
        if(!"true".equals(System.getenv("AGENT_STORAGE_IT")))throw new IllegalStateException("Storage IT required");
        var child=new RunRecoveryIntegrationTest();
        child.directory=Path.of(args[0]);
        child.connect();
        child.startWriter();
        var owner=new AccessScope(args[1],"alice",Set.of(1001L));
        var fixture=new HarnessLifecycleTest.Fixture();
        var queue=new Queue();
        var runs=child.service(fixture,queue,UUID.fromString(args[5]));
        for (int point=1;point<=4;point++) {
            var run=child.repository.load(UUID.fromString(args[point+2]),owner);
            var result=child.receipt(run);
            if(point==1)continue;
            runs.resumeOperation(run,run.snapshot().operation(),result);
            if(point>=3)queue.pending.removeLast().run();
            if(point==4)assertEquals(Status.SUCCEEDED,run.snapshot().status(),run.snapshot().errorCode());
        }
        assertEquals(1,queue.pending.size());
        Files.createFile(child.directory.resolve("ready"));
        new CountDownLatch(1).await();
    }

    @Test void killWriterAtFiveBoundaries() throws Exception {
        int rounds=Integer.getInteger("e4.rounds",1);
        var outcomes=new TreeMap<String,Integer>();
        var classpath=directory.resolve("classpath.args");
        Files.writeString(classpath,"-classpath \""+System.getProperty("java.class.path").replace('\\','/')+"\"");
        for(int i=0;i<rounds;i++) {
            var ids=new ArrayList<UUID>();
            for(int point=0;point<5;point++){
                var run=waiting("feedback-report");
                var request=FeedbackTaskPolicy.pipelineRequest(run.task().specification());
                var binding=new FeedbackAnalysis.Binding(run.snapshot().operation().id(),request,
                        new FeedbackAnalysis.Counts(2,1,0,0,3),Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                        "0".repeat(64),"fixture","fixture");
                run.execution().evidence().put(new Evidence("ev_"+UUID.randomUUID(),run.id,owner,null,null,null,null,null,binding));
                ids.add(run.id);
            }
            repository.close();
            repository=null;
            var command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-Xmx160m","-XX:TieredStopAtLevel=1","-XX:ActiveProcessorCount=2","@"+classpath,
                    RunRecoveryIntegrationTest.class.getName(),directory.toString(),owner.tenantId()));
            ids.forEach(id->command.add(id.toString()));
            var log=directory.resolve("child.log").toFile();
            var ready=directory.resolve("ready");
            var child=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start();
            var before=new ArrayList<String>();
            var artifacts=new ArrayList<String>();
            try {
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
                while(!Files.exists(ready) && child.isAlive() && System.nanoTime()<until)Thread.sleep(25);
                assertTrue(Files.exists(ready),()->{
                    try{return Files.readString(log.toPath());}catch(Exception ignored){return "child not ready";}
                });
                for(UUID id:ids){
                    before.add(db.queryForObject("SELECT CONCAT(status,':',continuation_json IS NOT NULL) FROM agent_run WHERE run_id=?",String.class,id.toString()));
                    artifacts.add(artifact(id));
                }
            } finally {
                child.destroyForcibly();
                assertTrue(child.waitFor(20,TimeUnit.SECONDS));
                Files.deleteIfExists(ready);
            }
            // On Windows the TCP disconnect can reach MySQL after Process.waitFor returns.
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
            while (db.queryForObject("SELECT IS_FREE_LOCK(CONCAT('tianmu.writer.',LEFT(SHA2(DATABASE(),256),40)))",Integer.class)!=1) {
                assertTrue(System.nanoTime()<until,"previous writer is still connected");
                Thread.sleep(25);
            }
            startWriter();
            try(var fixture=new HarnessLifecycleTest.Fixture()){
                var queue=new Queue();
                var runs=service(fixture,queue,null);
                for(int j=0;j<5;j++) {
                    var id=ids.get(j);
                    var run=repository.load(id,owner);
                    if(run.snapshot().status()==Status.WAITING_OPERATION) {
                        runs.resumeOperation(run,run.snapshot().operation(),receipt(run));
                        queue.drain();
                    }
                    var end=repository.load(id,owner).snapshot();
                    var point="ABCDE".substring(j,j+1);
                    int done=db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type='DONE'",Integer.class,id.toString());
                    int answers=db.queryForObject("SELECT COUNT(*) FROM agent_message WHERE run_id=? AND role='ASSISTANT'",Integer.class,id.toString());
                    System.out.printf("E4,%d,%s,%s,%s,%s,%d,%d,%d%n",i,point,before.get(j),end.status(),end.errorCode(),done,answers,end.modelCalls());
                    outcomes.merge(point+":"+end.status(),1,Integer::sum);
                    assertEquals(1,done);
                    assertEquals(end.status()==Status.SUCCEEDED?1:0,answers);
                    assertEquals(0,end.modelCalls());
                    assertNotNull(artifact(id));
                    if(j>0)assertEquals(artifacts.get(j),artifact(id));
                    if(end.status()==Status.FAILED)assertEquals("RUNNER_LOST",end.errorCode());
                }
                queue.shutdown();
            }
        }
        assertEquals(Map.of("A:SUCCEEDED",rounds,"B:SUCCEEDED",rounds,"C:SUCCEEDED",rounds,
                "D:FAILED",rounds,"E:SUCCEEDED",rounds),outcomes);
    }

    private String artifact(UUID id) {
        var found=db.queryForList("SELECT artifact_id FROM agent_artifact WHERE run_id=? AND status='READY' AND media_type='text/html'",String.class,id.toString());
        assertTrue(found.size()<=1);
        return found.isEmpty()?null:found.get(0);
    }
}
