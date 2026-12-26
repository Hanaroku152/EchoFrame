package com.tianmu.agent.feedback;

import com.fasterxml.jackson.databind.JsonNode;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.FeedbackAnalysis.*;
import com.tianmu.agent.model.deepseek.*;
import com.tianmu.agent.prompt.PromptCatalog;
import com.tianmu.agent.runtime.control.CallControl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import java.net.URI;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Opt-in E8. No credentials or network here. The only model boundary is a synthetic request/response cassette. */
@EnabledIfSystemProperty(named="e8.mode", matches="dry|replay|record")
class ReportReviewProbe extends FeedbackHttpWorkflowTest {
    @SpyBean FeedbackModels analysis;
    @MockBean FeedbackResultCache cache;
    private final AtomicInteger ordinal=new AtomicInteger();
    private volatile String trial;
    private JsonNode cassette;
    private final Path directory=Path.of(System.getProperty("e8.directory","target/report-review"));
    private static final String MODE=System.getProperty("e8.mode","dry");
    private static final String MODEL="deepseek-flash";
    private record Case(String name,List<String> comments,List<String> bullets,boolean video){}
    private static final List<Case> CASES=List.of(
        new Case("normal1",List.of("字幕有点小，希望放大","能把字幕调大吗"),List.of("手机上看不清字幕","字幕再大一点"),false),
        new Case("normal2",List.of("请补充原料克数","希望配料表注明重量"),List.of("面粉用了多少克","糖要放几克"),false),
        new Case("low1",List.of("想要慢放打结那一步"),List.of(),false),
        new Case("low2",List.of(),List.of("这段笛声很好听"),false),
        new Case("empty1",List.of(),List.of(),false),
        new Case("empty2",List.of(),List.of(),false),
        new Case("edge1",List.of("开头目录很清楚"),List.of("结尾目录很实用"),false),
        new Case("edge2",List.of("片尾请标注曲名"),List.of("开头音乐叫什么"),false),
        new Case("conflict1",List.of("希望去掉背景音乐","只听原声更好"),List.of("喜欢现在的背景音乐","请保留配乐"),false),
        new Case("conflict2",List.of("讲得太快希望放慢","节奏再慢点"),List.of("太慢了请加快","想要更快的讲解"),false),
        new Case("video1",List.of("想看画面里的细节"),List.of(),true),
        new Case("video2",List.of(),List.of("画面上的字是什么"),true));

    private FeedbackSnapshotPort.Receipt export(Case fixture,Request request,Consumer<List<Unit>> sink){
        var start=request.query().start().atZone(DanmakuTypes.ZONE).toInstant();
        var end=request.query().end().atZone(DanmakuTypes.ZONE).toInstant();
        var units=new ArrayList<Unit>();
        for(var src:Source.values()){
            var rows=src==Source.COMMENT?fixture.comments:fixture.bullets;
            int index=0;
            for(var text:rows){
                int i=++index;
                var at=(src==Source.COMMENT ^ fixture.name.endsWith("2"))?start:end.minusSeconds(1);
                units.add(new Unit((src==Source.COMMENT?"C:":"D:")+i,src,""+i,text,"",false,
                        src==Source.COMMENT?null:1000L*i,src.name()+i,at));
            }
        }
        if(!units.isEmpty())sink.accept(units);
        return new FeedbackSnapshotPort.Receipt(end,new Counts(fixture.comments.size(),fixture.bullets.size(),0,0,units.size()));
    }

    private JsonNode exchange(Object messages) throws Exception {
        var path=directory.resolve(trial+"-"+ordinal.incrementAndGet());
        var request=Path.of(path+".req");
        var response=Path.of(path+".response");
        if(MODE.equals("replay")){
            if(trial.startsWith("conflict2-"))throw new AgentException("DRY_CAPTURE","Demo-only case");
            JsonNode actual=json.valueToTree(messages);
            var expected=cassette.required("samples").required(trial.split("-")[0]+"-"+ordinal.get());
            assertEquals(2,actual.size());
            assertEquals("system",actual.get(0).required("role").asText());
            assertEquals("user",actual.get(1).required("role").asText());
            var system=actual.get(0).required("content").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            // Current prompts have diverged since capture. Pin replay inputs separately from the historical responses.
            var kind=expected.required("input").required("kind").asText();
            assertEquals(cassette.required("replaySystemHashes").required(kind).asText(),
                    HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(system)));
            assertEquals(expected.required("input"),json.readTree(actual.get(1).required("content").asText()));
            return expected.required("output").deepCopy();
        } else {
            Files.write(Path.of(path+".tmp"),json.writeValueAsBytes(messages),StandardOpenOption.CREATE_NEW);
            Files.move(Path.of(path+".tmp"),request);
            if(MODE.equals("dry"))throw new AgentException("DRY_CAPTURE","Synthetic prompt captured");
        }
        long until=System.nanoTime()+Duration.ofSeconds(55).toNanos();
        while(!Files.exists(response) && MODE.equals("record") && System.nanoTime()<until)Thread.sleep(80);
        if(!Files.exists(response))throw new AgentException("MODEL_UNAVAILABLE","Missing response");
        return json.readTree(response.toFile());
    }

    @Test void reports() throws Exception {
        Files.createDirectories(directory);
        if(MODE.equals("replay"))cassette=json.readTree(getClass().getResource("/compat/e8-synthetic.json"));
        var config=new DeepSeekProperties(URI.create("https://api.deepseek.com"),"offline-only",MODEL,MODEL,
                Duration.ofSeconds(3),384,3072,MODEL,false);
        var client=spy(new DeepSeekClient(config,json));
        var provider=new DeepSeekFeedbackModels(client,config,json,new PromptCatalog());
        doAnswer(inv->exchange(inv.getArgument(1))).when(client).complete(eq(MODEL),anyList(),anyInt(),any(CallControl.class),eq(true));
        doReturn(MODEL).when(analysis).modelName();
        doReturn(provider.pipelinePolicyHash()).when(analysis).pipelinePolicyHash();
        doAnswer(inv->{
            FeedbackModels.Input input=inv.getArgument(0);
            try { return provider.analyzePipeline(input,inv.getArgument(1)); }
            catch(AgentException stop){
                if(!"DRY_CAPTURE".equals(stop.code()))throw stop;
                return new DemoFeedbackModels().analyze(input,inv.getArgument(1));
            }
        }).when(analysis).analyzePipeline(any(),any());
        int rounds=Integer.getInteger("e8.rounds",1);
        assertTrue(rounds>0 && rounds<=3);
        for(int round=1;round<=rounds;round++)for(var fixture:CASES){
            trial=fixture.name+"-"+round;
            ordinal.set(0);
            doAnswer(inv->export(fixture,inv.getArgument(0),inv.getArgument(3))).when(source).export(any(),any(),any(),any());
            if(fixture.video)doThrow(new AgentException("VIDEO_CONTENT_UNAVAILABLE","fixture"))
                    .when(video).analyze(anyLong(),any(),any(),anyString(),any(),any());
            var date=LocalDate.parse(System.getProperty("e8.anchor",LocalDate.now(DanmakuTypes.ZONE).toString()))
                    .minusDays(fixture.name.equals("empty2") || fixture.name.equals("edge2")?2:1).toString();
            String query="视频1001在"+date+"的评论和弹幕报告，"+(fixture.video?"结合视频画面":"不读取视频内容");
            var run=runs.create(query,owner);
            long limit=System.nanoTime()+Duration.ofSeconds(150).toNanos();
            while(!AgentTypes.terminal(run.snapshot().status()) && System.nanoTime()<limit)Thread.sleep(80);
            var end=run.snapshot();
            var report=run.execution().observations().stream().filter(r->r.tool().equals("create_feedback_report")).findFirst();
            var evidence=run.execution().evidence().snapshot().values().stream().filter(e->e.feedback()!=null).findFirst();
            String url=report.map(x->x.data().get("url")).map(Object::toString).orElse("");
            int code=0;
            if(!url.isEmpty()){
                var reply=mvc.perform(get(url).header("Authorization","Bearer demo-alice")).andReturn().getResponse();
                code=reply.getStatus();
                Files.write(directory.resolve(trial+".html"),reply.getContentAsByteArray());
            }
            var result=new LinkedHashMap<String,Object>();
            result.put("trial",trial);result.put("case",fixture);result.put("status",end.status());result.put("error",end.errorCode());
            result.put("http",code);result.put("calls",ordinal.get());result.put("main",end.modelCalls());result.put("reason",end.stopReason());
            result.put("date",date);result.put("spec",end.task()==null?null:end.task().specification());
            result.put("evidence",evidence.map(e->e.feedback()).orElse(null));
            result.put("policy",run.executionPolicy()==null?null:run.executionPolicy().contentHash());
            result.put("answer",end.answer());result.put("clarification",end.clarification());result.put("hasLink",!url.isEmpty());
            Files.write(directory.resolve(trial+".json"),json.writeValueAsBytes(result));
            System.out.printf("E8,%s,%s,%s,%d,%d,%d,%s%n",trial,end.status(),end.errorCode(),code,ordinal.get(),end.modelCalls(),end.stopReason());
            assertTrue(AgentTypes.terminal(end.status()));
            if(MODE.equals("replay")){
                if(fixture.video){
                    assertEquals(AgentTypes.Status.NEEDS_INPUT,end.status());
                    assertNull(end.answer());
                    assertTrue(end.clarification().contains("只看评论和弹幕"));
                    assertTrue(url.isEmpty());
                    assertEquals(0,ordinal.get());
                } else {
                    assertEquals(AgentTypes.Status.SUCCEEDED,end.status(),trial);
                    assertEquals(fixture.comments.size(),evidence.orElseThrow().feedback().counts().comments());
                    assertEquals(fixture.bullets.size(),evidence.orElseThrow().feedback().counts().danmaku());
                    int sources=(fixture.comments.isEmpty()?0:1)+(fixture.bullets.isEmpty()?0:1);
                    assertEquals(sources==2?3:sources,ordinal.get());
                    if (sources==0) {
                        assertTrue(url.isEmpty());
                        assertTrue(end.answer().text().contains("暂未生成"));
                    } else {
                        assertEquals(200,code);
                    }
                }
            }
        }
    }
}
