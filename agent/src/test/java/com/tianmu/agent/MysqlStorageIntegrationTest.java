package com.tianmu.agent;

import com.tianmu.agent.adapters.storage.*;
import com.tianmu.agent.interaction.CreatorDraft;
import com.tianmu.agent.interaction.CreatorPublicationPort;
import com.tianmu.agent.interaction.CreatorPublicationService;
import com.tianmu.agent.feedback.FeedbackReview;
import com.tianmu.agent.feedback.CompanionClassifier;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.core.PreparationTypes.*;
import com.tianmu.agent.runtime.RunState;
import com.tianmu.agent.runtime.RunService;
import com.tianmu.agent.runtime.RequestOrchestrator;
import com.tianmu.agent.harness.RuntimeHarness;
import com.tianmu.agent.runtime.control.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Opt-in real MySQL/Redis integration. Refuses URLs outside a database ending in _it. */
@EnabledIfEnvironmentVariable(named="AGENT_STORAGE_IT", matches="true")
class MysqlStorageIntegrationTest {
    @Test void deliveryCursorSurvivesRestartAndTiedTimes() {
        var goal = new MysqlCompanionSchedule.Goal(UUID.randomUUID(),1,1001,owner.tenantId(),owner.userId());
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var finding = UUID.randomUUID();
        for (int n=1;n<=54;n++) db.update("""
                INSERT INTO agent_companion_delivery(tenant_id,owner_user_id,goal_id,goal_version,finding_id,
                    sequence_no,comments,danmaku,state,sent_at) VALUES(?,?,?,1,?,?,3,0,?,'2027-01-01 10:00:00')
                """,goal.tenant(),goal.user(),goal.id().toString(),finding.toString(),n,
                n==54?"CANCELLED":n==53?"DEFERRED":n==52?"UNREAD":"READ");
        var page = new MysqlCompanionInbox(source,goal,reader,Clock.systemUTC()).deliveries("");
        assertEquals(50,page.deliveries().size());
        assertEquals(52,page.deliveries().get(0).sequence());
        var restarted = new MysqlCompanionInbox(source,goal,reader,Clock.systemUTC());
        assertEquals(page,restarted.deliveries(""));
        var tail = restarted.deliveries(page.before());
        assertEquals(List.of(2L,1L),tail.deliveries().stream().map(MysqlCompanionInbox.Delivery::sequence).toList());
        assertEquals("",tail.before());
        assertThrows(AgentException.class,()->restarted.deliveries("bad"));
        var other = new MysqlCompanionSchedule.Goal(goal.id(),1,1001,goal.tenant(),"bob");
        assertTrue(new MysqlCompanionInbox(source,other,reader,Clock.systemUTC()).deliveries("").deliveries().isEmpty());
    }

    @Test void companionOriginIsImmutableOwnedAndFallsBackToMain() {
        var origins = new com.tianmu.agent.adapters.storage.MysqlCompanionOrigins(source);
        var topic = create("独立专题").sessionId;
        var main = repository.mainSession(owner);
        sessions.add(main);
        var request = UUID.randomUUID();
        var other = new AccessScope(owner.tenantId(),"bob",Set.of(1001L));
        assertEquals("SESSION_NOT_FOUND",assertThrows(AgentException.class,
                () -> origins.reserve(other,request,1001,topic)).code());
        var id = origins.reserve(owner,request,1001,topic);
        assertEquals(id,origins.reserve(owner,request,1001,topic));
        assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(AgentException.class,
                () -> origins.reserve(owner,request,1001,main)).code());
        assertThrows(AgentException.class,() -> origins.reserve(owner,request,1002,topic));
        var goal = new MysqlCompanionSchedule.Goal(id,2,1001,owner.tenantId(),owner.userId());
        assertEquals(topic,origins.source(goal).orElseThrow());
        assertTrue(origins.source(new MysqlCompanionSchedule.Goal(id,1,1001,other.tenantId(),other.userId())).isEmpty());
        assertTrue(origins.source(new MysqlCompanionSchedule.Goal(UUID.randomUUID(),1,1001,goal.tenant(),goal.user())).isEmpty());
        repository.deleteSession(topic,owner);
        assertEquals(main,origins.source(goal).orElseGet(() -> repository.mainSession(owner)));
    }

    @Test void mainSessionIsUniqueAndReplacedAfterExpiryOrDeletion() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        UUID main;
        try {
            var start = new java.util.concurrent.CyclicBarrier(4);
            var calls = java.util.stream.IntStream.range(0,4).mapToObj(i -> pool.submit(() -> {
                start.await();
                return repository.mainSession(owner);
            })).toList();
            main = calls.get(0).get();
            for (var call : calls) assertEquals(main,call.get());
        } finally { pool.shutdownNow(); }
        sessions.add(main);
        assertEquals(main,repository.mainSession(owner));
        assertNotEquals(main,create("专题").sessionId);
        assertTrue(repository.messages(main,owner,Long.MAX_VALUE).isEmpty());
        db.update("UPDATE agent_session SET expires_at=UTC_TIMESTAMP(6) WHERE session_id=?",main.toString());
        var replacement = repository.mainSession(owner);
        assertNotEquals(main,replacement);
        repository.deleteSession(replacement,owner);
        var current = repository.mainSession(owner);
        sessions.add(current);
        assertNotEquals(replacement,current);
        assertEquals(current,repository.mainSession(owner));
    }

    @Test void companionFollowupUsesOneClassificationAndMatchedWindows() throws Exception {
        var goal = new MysqlCompanionSchedule.Goal(UUID.randomUUID(),1,1001,owner.tenantId(),owner.userId());
        var next = new MysqlCompanionSchedule.Goal(UUID.randomUUID(),1,1002,owner.tenantId(),owner.userId());
        var reader = mock(MysqlCompanionFollowup.Reader.class);
        var service = new MysqlCompanionFollowup(source,reader);
        var model = mock(CompanionClassifier.Model.class);
        when(model.name()).thenReturn("test");
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var comment = FeedbackAnalysis.Source.COMMENT;
        long hour = 3600000, now = System.currentTimeMillis(), effective = now-hour;
        var rows = java.util.stream.LongStream.rangeClosed(1,201)
                .mapToObj(i -> new MysqlCompanionChecks.Row(i,"fixture"+i,null,null,"viewer"+i)).toList();
        var before = new MysqlCompanionFollowup.Sample("1001",now-100*hour,now+48*hour,rows.subList(0,200));
        var noisy = new ArrayList<>(rows.subList(0,20));
        noisy.add(0,new MysqlCompanionChecks.Row(400,"哈哈哈",null,null,"laugh"));
        noisy.add(new MysqlCompanionChecks.Row(401,"66666",null,null,"spam"));
        var after = new MysqlCompanionFollowup.Sample("1002",now-2*hour,now+48*hour,noisy);
        when(reader.read(goal,comment,0,0)).thenReturn(before);
        when(reader.read(next,comment,0,0)).thenReturn(after);
        when(reader.read(goal,comment,hour,1)).thenReturn(before);
        when(reader.read(next,comment,hour,1)).thenReturn(after);
        var id = UUID.randomUUID();
        db.update("INSERT INTO agent_companion_scan(tenant_id,owner_user_id,goal_id) VALUES(?,?,?)",
                goal.tenant(),goal.user(),goal.id().toString());
        assertThrows(AgentException.class,()->service.schedule(goal,id,next,comment,effective,1,now));
        db.update("INSERT INTO agent_companion_finding(tenant_id,owner_user_id,goal_id,finding_id,title) VALUES(?,?,?,?,?)",
                goal.tenant(),goal.user(),goal.id().toString(),id.toString(),"audio");
        db.update("INSERT INTO agent_companion_todo(tenant_id,owner_user_id,goal_id,goal_version,finding_id,response,change_note) VALUES(?,?,?,1,?,'DONE','fix')",
                goal.tenant(),goal.user(),goal.id().toString(),id.toString());
        assertThrows(AgentException.class,()->service.schedule(goal,id,goal,comment,effective,1,now));
        assertThrows(AgentException.class,()->service.schedule(goal,id,next,comment,effective,100,now));
        for (int i=0;i<2;i++) service.schedule(goal,id,next,comment,effective,1,now);
        assertThrows(AgentException.class,()->service.schedule(goal,id,next,comment,effective,2,now));
        assertEquals("WAITING",service.states(goal).get(id));
        var renewed = new MysqlCompanionSchedule.Goal(goal.id(),2,goal.video(),goal.tenant(),goal.user());
        assertEquals("PREVIOUS",service.states(goal,Map.of(next.id(),2L)).get(id));
        assertEquals("PREVIOUS",service.result(goal,id,Map.of(next.id(),2L)).orElseThrow().state());
        assertEquals("PREVIOUS",service.states(renewed).get(id));
        assertEquals("PREVIOUS",service.result(renewed,id).orElseThrow().state());
        assertEquals(now,service.result(goal,id).orElseThrow().dueMs());
        service.poll(now-1,model,control);
        String scan = " WHERE goal_id=?";
        db.update("UPDATE agent_companion_scan SET running=UUID(),deadline=UTC_TIMESTAMP(6)+INTERVAL 1 MINUTE"+scan,goal.id().toString());
        service.poll(now,model,control);
        assertEquals("WAITING",service.states(goal).get(id));
        db.update("UPDATE agent_companion_scan SET deadline=UTC_TIMESTAMP(6)-INTERVAL 1 MINUTE"+scan,goal.id().toString());
        verify(model,never()).infer(any(),any(),any());
        var matches = java.util.stream.IntStream.rangeClosed(1,205).filter(i -> i<=20 || i>200).boxed().toList();
        when(model.infer(anyString(),anyMap(),any())).thenReturn(mapper.valueToTree(Map.of("ids",matches)));
        service.poll(now,model,control);
        service.poll(now+1,model,control);
        var result = service.result(goal,id).orElseThrow();
        assertEquals("READY",result.state());
        assertNull(db.queryForObject("SELECT running FROM agent_companion_scan WHERE goal_id=?",String.class,goal.id().toString()));
        assertEquals("UP",result.trend());
        var resumed = new MysqlCompanionSchedule.Goal(goal.id(),3,goal.video(),goal.tenant(),goal.user());
        assertEquals("READY",service.states(resumed).get(id));
        when(reader.read(resumed,comment,hour,1)).thenReturn(before);
        assertEquals("UP",service.result(resumed,id).orElseThrow().trend());
        verify(reader).read(resumed,comment,hour,1);
        assertEquals(20,result.before().people());
        assertEquals(200,result.before().total());
        assertEquals(5,result.after().people());
        assertEquals(20,result.after().total());
        assertEquals("fixture1",result.after().evidence().get(0).text());
        assertEquals("followup-v3",db.queryForObject("SELECT prompt_version FROM agent_companion_followup WHERE finding_id=?",String.class,id.toString()));
        db.update("UPDATE agent_companion_followup SET prompt_version='unknown' WHERE finding_id=?",id.toString());
        assertEquals("CHANGED",service.result(goal,id).orElseThrow().state());
        db.update("UPDATE agent_companion_followup SET prompt_version='followup-v2' WHERE finding_id=?",id.toString());
        when(reader.read(next,comment,hour,1)).thenReturn(new MysqlCompanionFollowup.Sample("1002",after.publishedMs(),after.expiresMs(),rows.subList(0,20)));
        assertEquals("UP",service.result(goal,id).orElseThrow().trend());
        assertTrue(service.result(next,id).isEmpty());
        when(reader.read(next,comment,hour,1)).thenReturn(new MysqlCompanionFollowup.Sample("1002",after.publishedMs(),after.expiresMs(),rows.subList(1,20)));
        assertEquals("CHANGED",service.result(goal,id).orElseThrow().state());
        verify(model,times(1)).infer(anyString(),anyMap(),any());
        var small = new ArrayList<>(rows.subList(0,19));
        small.add(small.get(0));
        small.add(new MysqlCompanionChecks.Row(402,"😂",null,null,"emoji"));
        when(reader.read(next,comment,hour,1)).thenReturn(new MysqlCompanionFollowup.Sample("1002",after.publishedMs(),after.expiresMs(),small));
        for (int i=0;i<5;i++) {
            var other = UUID.randomUUID();
            db.update("INSERT INTO agent_companion_finding(tenant_id,owner_user_id,goal_id,finding_id,title) VALUES(?,?,?,?,?)",
                    goal.tenant(),goal.user(),goal.id().toString(),other.toString(),"issue");
            db.update("INSERT INTO agent_companion_todo(tenant_id,owner_user_id,goal_id,goal_version,finding_id,response,change_note) VALUES(?,?,?,1,?,'DONE','fix')",
                    goal.tenant(),goal.user(),goal.id().toString(),other.toString());
            service.schedule(goal,other,next,comment,effective,1,now);
            if (i==1) doReturn(mapper.readTree("{\"matches\":\"1\"}")).when(model).infer(any(),any(),any());
            if (i==2) when(reader.read(goal,comment,hour,1)).thenReturn(new MysqlCompanionFollowup.Sample("1001",before.publishedMs(),before.expiresMs(),rows));
            if (i==4) when(reader.read(goal,comment,hour,1)).thenReturn(new MysqlCompanionFollowup.Sample(
                    "1001",before.publishedMs(),before.expiresMs(),List.of(noisy.get(0))));
            if (i==1) assertThrows(IllegalArgumentException.class,()->service.poll(now,model,control));
            else service.poll(i==3 ? now+25*hour : now,model,control);
            var actual = service.result(goal,other).orElseThrow();
            assertEquals(List.of("READY","FAILED","LIMIT","EXPIRED","EMPTY").get(i),actual.state());
            if (i==0) {
                assertEquals(19,actual.after().total());
                assertEquals("SMALL",actual.trend());
            } else assertNull(actual.trend());
        }
        verify(model,times(3)).infer(any(),any(),any());
        var inbox = new MysqlCompanionInbox(source,goal,mock(MysqlCompanionChecks.Reader.class),Clock.systemUTC());
        inbox.respond(id,MysqlCompanionInbox.Response.OPEN,0);
        inbox.note(id,"new change");
        assertFalse(service.states(goal).containsKey(id));
        for (int i=0;i<2;i++) service.schedule(goal,id,next,comment,effective,1,now);
        assertEquals("WAITING",service.states(goal).get(id));
        service.poll(now+25*hour,model,control);
        assertEquals("EXPIRED",service.states(goal).get(id));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM agent_companion_followup WHERE finding_id=?",Integer.class,id.toString()));
        when(reader.read(renewed,comment,0,0)).thenReturn(before);
        service.schedule(renewed,id,next,comment,effective,1,now);
        assertEquals("WAITING",service.states(renewed).get(id));
        when(reader.read(renewed,comment,hour,1)).thenThrow(new IllegalStateException());
        assertThrows(IllegalStateException.class,()->service.poll(now,model,control));
        assertEquals("PREVIOUS",service.states(renewed).get(id));
        service.schedule(renewed,id,next,comment,effective,1,now);
        service.poll(now+25*hour,model,control);
        assertEquals("EXPIRED",service.states(renewed).get(id));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_companion_followup WHERE finding_id=? AND started_ms IS NOT NULL",Integer.class,id.toString()));
    }

    @Test void companionHttpUsesSeparateCredentialsAndSkipsEmptyPages() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        String service = UUID.randomUUID().toString();
        var topic = create("来源专题").sessionId;
        var key = UUID.randomUUID();
        UUID goal = new MysqlCompanionOrigins(source).reserve(owner,key,1001,topic);
        UUID next = UUID.randomUUID();
        long now = System.currentTimeMillis(), hour = 3_600_000L;
        var expires = new java.util.concurrent.atomic.AtomicReference<Object>("invalid");
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var available = new java.util.concurrent.atomic.AtomicBoolean();
        var offline = new java.util.concurrent.atomic.AtomicBoolean();
        var failRefresh = new java.util.concurrent.atomic.AtomicBoolean(true);
        server.createContext("/api/", exchange -> {
            boolean page = exchange.getRequestURI().getPath().equals("/api/internal/agent/companion/page");
            var headers = exchange.getRequestHeaders();
            boolean snapshot = exchange.getRequestURI().getPath().equals("/api/internal/agent/companion/snapshot");
            boolean window = exchange.getRequestURI().getPath().equals("/api/internal/agent/companion/window");
            boolean ok = page || snapshot || window ? service.equals(headers.getFirst("X-Companion-Token")) && headers.getFirst("Authorization")==null
                    : "Bearer creator".equals(headers.getFirst("Authorization")) && headers.getFirst("X-Companion-Token")==null;
            if (exchange.getRequestURI().getPath().equals("/api/creator/companion/"+goal+"/create")) {
                var grant = mapper.readTree(exchange.getRequestBody());
                ok &= grant.path("video").asLong()==1001 && grant.path("consent").asBoolean() && "audio".equals(grant.path("objective").asText());
                var body = mapper.writeValueAsBytes(goal);
                exchange.sendResponseHeaders(ok ? 200 : 403,body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (snapshot) {
                var body = mapper.writeValueAsBytes(Map.of("objective","audio","objectiveId",goal,"grantId",key,"grantVersion",1));
                exchange.sendResponseHeaders(ok ? 200 : 403,body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (window) {
                var id = mapper.readTree(exchange.getRequestBody()).path("id").asText();
                boolean original = id.equals(goal.toString());
                var body = mapper.writeValueAsBytes(Map.of("video",original ? "1001" : "1002","rows",List.of(),
                        "publishedMs",original ? Long.toString(now-50*hour) : now-hour, "expiresMs",expires.get()));
                exchange.sendResponseHeaders(ok ? 200 : 403,body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            if (page) requests.incrementAndGet();
            if (offline.get() && !page) ok = false;
            var data = page ? mapper.readTree(exchange.getRequestBody()) : null;
            boolean sample = page && (offline.get() || available.get()) && data.path("after").asLong()==0 && "COMMENT".equals(data.path("source").asText());
            if (sample && failRefresh.get() && db.queryForObject(
                    "SELECT COUNT(*) FROM agent_companion_event WHERE goal_id=? AND refresh_pending",Integer.class,goal.toString())==1) {
                failRefresh.set(false);
                exchange.sendResponseHeaders(503,-1);
                exchange.close();
                return;
            }
            byte[] body = mapper.writeValueAsBytes(sample ? List.of(new MysqlCompanionChecks.Row(1,"low volume",null,null,"a".repeat(64)))
                    : page ? List.of() : List.of(Map.of("id",goal,"version",1,"video","1001","state","ACTIVE"),
                    Map.of("id",next,"version",1,"video","1002","state","ACTIVE")));
            exchange.sendResponseHeaders(ok ? 200 : 403,body.length);
            try(var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            var identity = mock(com.tianmu.agent.access.IdentityPort.class);
            when(identity.authenticate("creator")).thenReturn(owner);
            var business = new com.tianmu.agent.adapters.business.BusinessProperties(
                    java.net.URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/api"),3000);
            var provider = mock(com.tianmu.agent.model.deepseek.DeepSeekProperties.class);
            when(provider.baseUrl()).thenReturn(java.net.URI.create("https://api.deepseek.com"));
            var client = mock(com.tianmu.agent.model.deepseek.DeepSeekClient.class);
            when(provider.analysisModel()).thenReturn("fixture");
            var runs = mock(RunService.class);
            var app = new com.tianmu.agent.application.CompanionCheckService(identity,source,business,provider,client,mapper,service,runs);
            var api = new com.tianmu.agent.api.CompanionCheckController(app);
            var input = new com.tianmu.agent.application.CompanionCheckService.Create(1001,true,topic,"audio");
            assertEquals(goal,api.create(key,input,"Bearer creator"));
            assertEquals(goal,api.create(key,input,"Bearer creator"));
            assertThrows(AgentException.class,()->api.check(UUID.randomUUID(),1,UUID.randomUUID(),"Bearer creator"));
            assertThrows(AgentException.class,()->api.check(goal,2,UUID.randomUUID(),"Bearer creator"));
            api.check(goal,1,UUID.randomUUID(),"Bearer creator");
            assertEquals(2,requests.get());
            assertEquals(Map.of(),api.summary(goal,1,"Bearer creator").get("findings"));
            verifyNoInteractions(client);
            assertThrows(AgentException.class,()->api.inbox(goal,1,"Bearer creator"));
            org.springframework.test.util.ReflectionTestUtils.setField(app,"inboxEnabled",true);
            assertEquals(Map.of(),api.inbox(goal,1,"Bearer creator"));
            var timeline = mapper.valueToTree(api.timeline(goal,1,"","Bearer creator"));
            assertEquals(topic.toString(),timeline.path("sessionId").asText());
            assertTrue(timeline.path("deliveries").isArray());
            assertTrue(timeline.path("deliveries").isEmpty());
            assertThrows(AgentException.class,()->api.timeline(goal,2,"","Bearer creator"));
            verifyNoInteractions(runs);
            assertThrows(AgentException.class,()->api.schedule(goal,1,true,"Bearer creator"));
            org.springframework.test.util.ReflectionTestUtils.setField(app,"backgroundEnabled",true);
            assertEquals("ACTIVE",api.schedule(goal,1,true,"Bearer creator").get("state"));
            var queue = new MysqlCompanionSchedule(source);
            var scheduled = new MysqlCompanionSchedule.Goal(goal,1,1001,owner.tenantId(),owner.userId());
            var answer = mapper.readTree("""
                    {"groups":[{"title":"volume","signal":"CODE_ERROR","prior":null,"ids":[1]}],"skip":[]}
                    """);
            when(client.completeStructuredOnce(anyString(),anyList(),anyInt(),anyInt(),any()))
                    .thenAnswer(c -> { queue.set(scheduled,false); return answer; })
                    .thenAnswer(c -> {
                        db.update("UPDATE agent_companion_event SET available_at=UTC_TIMESTAMP(6) WHERE goal_id=?",goal.toString());
                        var replacement = new MysqlCompanionSchedule(source).claim().orElseThrow();
                        queue.retry(replacement,true);
                        return answer;
                    }).thenReturn(answer);
            when(client.messages(anyString(),anyMap(),any())).thenAnswer(c -> {
                Map<String,?> payload = c.getArgument(1);
                assertEquals("audio",payload.get("objective"));
                assertFalse(payload.containsKey("grantId"));
                return List.of();
            });
            offline.set(true);
            clearInvocations(identity);
            assertThrows(ConcurrentModificationException.class,()->app.poll(new CancellationToken()));
            var ledger = new MysqlCompanionLedger(source,owner,goal);
            assertTrue(ledger.findings().isEmpty());
            queue.set(scheduled,true);
            assertThrows(ConcurrentModificationException.class,()->app.poll(new CancellationToken()));
            assertTrue(ledger.findings().isEmpty());
            assertEquals(1,db.update("UPDATE agent_companion_event SET available_at=UTC_TIMESTAMP(6) WHERE goal_id=? AND lease_id IS NULL",goal.toString()));
            assertThrows(AgentException.class,()->app.poll(new CancellationToken()));
            assertFalse(failRefresh.get());
            assertEquals(1,ledger.findings().size());
            assertEquals(1,db.update("UPDATE agent_companion_event SET available_at=UTC_TIMESTAMP(6) WHERE goal_id=? AND refresh_pending AND lease_id IS NULL",goal.toString()));
            app.poll(new CancellationToken());
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_companion_todo WHERE goal_id=?",Integer.class,goal.toString()));
            assertTrue(queue.claim().isEmpty());
            app.poll(new CancellationToken());
            assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_companion_batch WHERE goal_id=?",Integer.class,goal.toString()));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_companion_batch WHERE goal_id=? AND committed",Integer.class,goal.toString()));
            verify(client,times(3)).completeStructuredOnce(anyString(),anyList(),anyInt(),anyInt(),any());
            verifyNoInteractions(identity,runs);
            offline.set(false);
            available.set(true);
            var finding = ledger.findings().keySet().iterator().next();
            var action = com.tianmu.agent.application.CompanionCheckService.Action.COMMENT;
            var run = new RunState(owner,action.message(1001));
            var request = UUID.randomUUID();
            when(identity.forCreate(eq("creator"),eq(run.message),isNull(),any(),eq(topic))).thenReturn(owner);
            when(runs.create(eq(run.message),eq(owner),eq(topic),eq("finding:"+request),isNull(),
                    argThat(ctx -> ctx.viewerInput().quotes().equals(List.of("评论：low volume"))),isNull())).thenReturn(run);
            for (int attempt=0;attempt<2;attempt++)
                assertEquals(run.id,api.handle(goal,finding,1,action,request,null,"Bearer creator").get("runId"));
            assertEquals(run.id.toString(),db.queryForObject("SELECT run_id FROM agent_companion_action WHERE finding_id=? AND request_id=?",
                    String.class,finding.toString(),request.toString()));
            var actions = new com.tianmu.agent.adapters.storage.MysqlCompanionActions(source);
            var original = new MysqlCompanionSchedule.Goal(goal,1,1001,owner.tenantId(),owner.userId());
            assertThrows(AgentException.class,()->actions.reserve(original,finding,"CHECK",request,null,topic));
            db.update("""
                    INSERT INTO agent_companion_delivery(tenant_id,owner_user_id,goal_id,goal_version,finding_id,
                        sequence_no,comments,danmaku,state,sent_at) VALUES(?,?,?,1,?,77,1,0,'READ',UTC_TIMESTAMP())
                    """,owner.tenantId(),owner.userId(),goal.toString(),finding.toString());
            var check = com.tianmu.agent.application.CompanionCheckService.Action.CHECK;
            var reply = new com.tianmu.agent.application.CompanionCheckService.Reply(topic,77,"怎么改？");
            var follow = new RunState(owner,check.message(1001)+"\n创作者追问：怎么改？");
            when(identity.forCreate(eq("creator"),eq(follow.message),isNull(),any(),eq(topic))).thenReturn(owner);
            when(runs.create(eq(follow.message),eq(owner),eq(topic),anyString(),isNull(),
                    argThat(ctx -> ctx.videoId().equals("1001") && ctx.viewerInput().quotes().equals(List.of("评论：low volume"))),isNull())).thenReturn(follow);
            for (var invalid : List.of(
                    new com.tianmu.agent.application.CompanionCheckService.Reply(topic,78,"怎么改？"),
                    new com.tianmu.agent.application.CompanionCheckService.Reply(UUID.randomUUID(),77,"怎么改？"),
                    new com.tianmu.agent.application.CompanionCheckService.Reply(topic,77,"视频1002怎么改？")))
                assertThrows(AgentException.class,()->api.handle(goal,finding,1,check,UUID.randomUUID(),invalid,"Bearer creator"));
            assertEquals(follow.id,api.handle(goal,finding,1,check,UUID.randomUUID(),reply,"Bearer creator").get("runId"));
            api.note(goal,finding,1,"Bearer creator",new com.tianmu.agent.api.CompanionCheckController.Note("fix audio"));
            assertTrue(mapper.valueToTree(api.inbox(goal,1,"Bearer creator")).toString().contains("fix audio"));
            var plan = new com.tianmu.agent.application.CompanionCheckService.Plan(next,1,
                    com.tianmu.agent.core.FeedbackAnalysis.Source.COMMENT,now-2*hour,24);
            for (Object value : List.of("invalid",1.5,"9223372036854775808")) {
                expires.set(value);
                var failure = assertThrows(AgentException.class,()->app.followup(goal,1,finding,"Bearer creator",plan));
                assertEquals("BUSINESS_UNAVAILABLE",failure.code());
            }
            expires.set(Long.toString(now+72*hour));
            var review = (MysqlCompanionFollowup.Result)app.followup(goal,1,finding,"Bearer creator",plan);
            assertEquals("WAITING",review.state());
            assertEquals(now+23*hour,review.dueMs());
            api.respond(goal,finding,1,"OPEN",0,"Bearer creator");
            available.set(false);
            assertThrows(AgentException.class,()->api.handle(goal,finding,1,action,request,null,"Bearer creator"));
            verify(runs,times(3)).create(any(),any(),any(),any(),any(),any(),any());
            var stopped = new CancellationToken();
            stopped.cancel(StopReason.SHUTDOWN);
            assertThrows(AgentException.class,()->app.poll(stopped));
        } finally {
            db.update("DELETE FROM agent_companion_timer WHERE goal_id=?",goal.toString());
            server.stop(0);
        }
    }

    @Test void skippedFeedbackRejoinsFreshEvidenceWithBoundedRetries() throws Exception {
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var id = UUID.randomUUID();
        var checks = new MysqlCompanionChecks(source,owner,id,1001,reader);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var rows = new ArrayList<MysqlCompanionChecks.Row>();
        when(reader.page(FeedbackAnalysis.Source.DANMAKU,0)).thenReturn(rows);
        when(model.name()).thenReturn("fixture");
        when(model.infer(anyString(),anyMap(),any())).thenAnswer(call -> {
            Map<String,?> input = call.getArgument(1);
            int n = ((List<?>)input.get("items")).size();
            if (rows.size()==5) {
                assertEquals(4,n);
                return mapper.readTree("""
                        {"groups":[{"title":"audio","signal":"NORMAL","prior":null,"ids":[1,2,3,4]}],"skip":[]}
                        """);
            }
            return mapper.readTree("{\"groups\":[],\"skip\":" + java.util.stream.IntStream.rangeClosed(1,n).boxed().toList() + "}");
        });
        Runnable scan = () -> checks.run(UUID.randomUUID(),1,model,control);
        rows.add(new MysqlCompanionChecks.Row(1,"哈哈哈",null,1000L,"%064x".formatted(1)));
        scan.run();
        verifyNoInteractions(model);
        for (int i=2;i<=4;i++) rows.add(new MysqlCompanionChecks.Row(i,"听不清",null,40000L,"%064x".formatted(i)));
        scan.run();
        scan.run();
        verify(model).infer(anyString(),anyMap(),any());
        rows.add(new MysqlCompanionChecks.Row(5,"声音小",null,42000L,"%064x".formatted(5)));
        scan.run();
        assertEquals(1,checks.findings().size());
        assertEquals(4,db.queryForObject("SELECT COUNT(DISTINCT viewer_hash) FROM agent_companion_evidence WHERE goal_id=? AND finding_id IS NOT NULL",Integer.class,id.toString()));
        for (int i=6;i<=9;i++) {
            rows.add(new MysqlCompanionChecks.Row(i,"待定",null,50000L,"%064x".formatted(i)));
            scan.run();
        }
        String attempts = "SELECT skip_count FROM agent_companion_evidence WHERE goal_id=? AND feedback_id=6";
        assertEquals(3,db.queryForObject(attempts,Integer.class,id.toString()));
        db.update("UPDATE agent_companion_evidence SET skip_version='old' WHERE goal_id=? AND feedback_id=6",id.toString());
        rows.add(new MysqlCompanionChecks.Row(10,"新增",null,50000L,"%064x".formatted(10)));
        scan.run();
        assertEquals(1,db.queryForObject(attempts,Integer.class,id.toString()));
    }

    @Test void companionWeakVotesCannotTriggerOrSuppressIndependentEvidence() throws Exception {
        var id = UUID.randomUUID();
        var goal = new MysqlCompanionSchedule.Goal(id,1,1001,owner.tenantId(),owner.userId());
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var checks = new MysqlCompanionChecks(source,owner,id,1001,reader);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var comment = FeedbackAnalysis.Source.COMMENT;
        var rows = java.util.stream.LongStream.rangeClosed(1,11)
                .mapToObj(n -> new MysqlCompanionChecks.Row(n,"feedback"+n,null,null,"%064x".formatted(n))).toList();
        when(reader.page(comment,0)).thenReturn(rows);
        when(model.name()).thenReturn("fixture");
        when(model.infer(anyString(),anyMap(),any())).thenReturn(mapper.readTree("""
                {"groups":[{"title":"audio","prior":null,"signal":"VETO","ids":[1,2,3,4,5,6,7,8,9,10,11]}],"skip":[]}
                """));
        checks.run(UUID.randomUUID(),1,model,control);
        var finding = checks.findings().keySet().iterator().next();
        var clock = Clock.fixed(Instant.parse("2027-01-02T01:00:00Z"),ZoneOffset.UTC);
        var inbox = new MysqlCompanionInbox(source,goal,reader,clock);
        assertEquals(0,inbox.refresh().get(finding).unread());
        db.update("UPDATE agent_companion_evidence SET signal_kind='NORMAL' WHERE goal_id=? AND feedback_id>1",id.toString());
        assertTrue(inbox.refresh().get(finding).unread()>0);
        assertEquals(1,inbox.refresh().get(finding).unread());
        assertEquals(10,db.queryForObject("SELECT comments FROM agent_companion_delivery WHERE goal_id=?",Integer.class,id.toString()));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_companion_todo WHERE goal_id=?",Integer.class,id.toString()));
        when(reader.page(comment,0)).thenReturn(rows.subList(0,3));
        assertEquals(0,inbox.refresh().get(finding).unread());
        assertTrue(inbox.deliveries("").deliveries().isEmpty());
    }

    @Test void companionInboxRechecksLiveEvidenceAndDeduplicatesDeliveries() throws Exception {
        var id = UUID.randomUUID();
        var goal = new MysqlCompanionSchedule.Goal(id,1,1001,owner.tenantId(),owner.userId());
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var checks = new MysqlCompanionChecks(source,owner,id,1001,reader);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var comment = FeedbackAnalysis.Source.COMMENT;
        var rows = java.util.stream.LongStream.rangeClosed(1,8)
                .mapToObj(n -> new MysqlCompanionChecks.Row(n,"feedback"+n,null,null,
                        Integer.toString(n==4?3:(int)n).repeat(64))).toList();
        when(model.name()).thenReturn("fixture");
        when(model.infer(anyString(),anyMap(),any())).thenReturn(mapper.readTree("""
                {"groups":[{"title":"audio","prior":null,"signal":"NORMAL","ids":[1,2,3,4]},
                           {"title":"bug","prior":null,"signal":"CODE_ERROR","ids":[5]},
                           {"title":"noise","prior":null,"signal":"VETO","ids":[6,7,8]}],"skip":[]}
                """));
        when(reader.page(comment,0)).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return rows;
        });
        checks.run(UUID.randomUUID(),1,model,control);
        var findings = checks.findings();
        var audio = findings.entrySet().stream().filter(e -> e.getValue().equals("audio")).findFirst().orElseThrow().getKey();
        var clock = mock(Clock.class);
        var night = Instant.parse("2027-01-01T14:00:00Z");
        var day = Instant.parse("2027-01-02T00:00:00Z");
        when(clock.instant()).thenReturn(night);
        var inbox = new MysqlCompanionInbox(source,goal,reader,clock);
        doAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(1,db.update("UPDATE agent_companion_evidence SET signal_kind='VETO' WHERE goal_id=? AND feedback_id=1",id.toString()));
            return rows;
        }).when(reader).page(comment,0);
        assertThrows(ConcurrentModificationException.class,inbox::refresh);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM agent_companion_todo WHERE goal_id=?",Integer.class,id.toString()));
        db.update("UPDATE agent_companion_evidence SET signal_kind='NORMAL' WHERE goal_id=? AND feedback_id=1",id.toString());
        doReturn(rows).when(reader).page(comment,0);
        assertTrue(inbox.refresh().values().stream().allMatch(item -> item.unread()==0));
        assertEquals(3,inbox.refresh().get(audio).comments());
        when(reader.page(comment,0)).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class,inbox::refresh);
        doReturn(rows).when(reader).page(comment,0);
        when(clock.instant()).thenReturn(day);
        doNothing().doNothing().doThrow(new SecurityException()).when(reader).verify();
        assertThrows(SecurityException.class,inbox::refresh);
        assertEquals(0,new JdbcTemplate(source).queryForObject(
                "SELECT COUNT(*) FROM agent_companion_delivery WHERE goal_id=? AND state='UNREAD'",Integer.class,id.toString()));
        doNothing().when(reader).verify();
        var active = inbox.refresh();
        assertEquals(3,active.size());
        assertEquals(1,active.values().stream().filter(MysqlCompanionInbox.Item::verifyOnly).count());
        assertEquals(1,active.values().stream().filter(item -> item.unread()>0).count());
        long seq = active.get(audio).unread();
        assertEquals(2,seq);
        assertEquals(seq,inbox.deliveries("").deliveries().get(0).sequence());
        assertEquals(seq,inbox.refresh().get(audio).unread());
        inbox.respond(audio,null,seq-1);
        assertEquals(seq,inbox.refresh().get(audio).unread());
        inbox.respond(audio,null,seq);
        assertEquals(1,inbox.deliveries("").deliveries().size());
        assertEquals(0,inbox.refresh().get(audio).unread());
        var more = new ArrayList<>(rows);
        more.add(new MysqlCompanionChecks.Row(9,"more",null,null,"a".repeat(64)));
        more.add(new MysqlCompanionChecks.Row(10,"again",null,null,"b".repeat(64)));
        when(reader.page(comment,0)).thenReturn(more);
        String alias = "F"+(new ArrayList<>(findings.keySet()).indexOf(audio)+1);
        doReturn(mapper.readTree("""
                {"groups":[{"title":"audio","prior":"%s","signal":"NORMAL","ids":[1,2]}],"skip":[]}
                """.formatted(alias))).when(model).infer(anyString(),anyMap(),any());
        checks.run(UUID.randomUUID(),1,model,control);
        assertEquals(0,inbox.refresh().get(audio).unread());
        when(clock.instant()).thenReturn(day.plus(Duration.ofDays(1)));
        assertEquals(4,inbox.refresh().get(audio).unread());
        assertEquals(3,inbox.refresh().size());
        inbox.respond(audio,MysqlCompanionInbox.Response.MUTED,0);
        assertEquals(MysqlCompanionInbox.Response.MUTED,inbox.refresh().get(audio).response());
        assertEquals(0,new JdbcTemplate(source).queryForObject(
                "SELECT COUNT(*) FROM agent_companion_delivery WHERE goal_id=? AND state IN ('UNREAD','DEFERRED')",
                Integer.class,id.toString()));
        var other = active.keySet().stream().filter(k -> !k.equals(audio)).findFirst().orElseThrow();
        inbox.note(other,"review-note");
        var restored = new MysqlCompanionSchedule.Goal(id,3,1001,owner.tenantId(),owner.userId());
        var resumed = new MysqlCompanionInbox(source,restored,reader,clock);
        var after = resumed.refresh();
        assertEquals(MysqlCompanionInbox.Response.MUTED,after.get(audio).response());
        assertEquals(0,after.get(audio).unread());
        assertEquals("review-note",after.get(other).note());
        assertEquals(MysqlCompanionInbox.Response.DONE,after.get(other).response());
        resumed.respond(audio,MysqlCompanionInbox.Response.OPEN,0);
        assertEquals(MysqlCompanionInbox.Response.OPEN,resumed.refresh().get(audio).response());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM agent_companion_todo WHERE goal_id=? AND finding_id=?",
                Integer.class,id.toString(),audio.toString()));
        when(reader.page(comment,0)).thenReturn(rows.subList(1,8));
        assertFalse(inbox.refresh().containsKey(audio));
        doThrow(new SecurityException()).when(reader).verify();
        assertThrows(SecurityException.class,inbox::refresh);
        assertThrows(SecurityException.class,()->inbox.respond(audio,MysqlCompanionInbox.Response.OPEN,0));
    }

    @Test void companionManualChecksRecoverAndRespectRevocation() throws Exception {
        var goal = UUID.randomUUID();
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var checks = new MysqlCompanionChecks(source,owner,goal,1001,reader);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var comment = FeedbackAnalysis.Source.COMMENT;
        var bullet = FeedbackAnalysis.Source.DANMAKU;
        var row = new MysqlCompanionChecks.Row(3,"low volume",null,null,"a".repeat(64));
        var late = new MysqlCompanionChecks.Row(1,"quiet",null,null,"b".repeat(64));
        when(model.name()).thenReturn("fixture");
        var result = mapper.readTree("""
                {"groups":[{"title":"audio","signal":"NORMAL","prior":null,"ids":[1]}],"skip":[]}
                """);
        when(model.infer(anyString(),anyMap(),any())).thenReturn(result);
        when(reader.page(comment,0)).thenReturn(List.of(row));
        when(reader.page(bullet,0)).thenThrow(new IllegalStateException()).thenReturn(List.of());
        assertThrows(IllegalStateException.class,()->checks.run(UUID.randomUUID(),1,model,control));
        assertEquals("FAILED",checks.activity().get(0).outcome());
        var request = UUID.randomUUID();
        checks.run(request,1,model,control);
        checks.run(request,1,model,control);
        checks.run(UUID.randomUUID(),1,model,control);
        verify(model,times(1)).infer(anyString(),anyMap(),any());
        assertEquals(3,checks.activity().size());
        var finding = checks.findings().keySet().iterator().next();
        when(reader.page(comment,2)).thenReturn(List.of(row)).thenReturn(List.of());
        assertEquals(1,checks.detail(finding).comments());
        assertTrue(checks.detail(finding).quotes().isEmpty());
        assertTrue(checks.findings().isEmpty());
        when(reader.page(comment,0)).thenReturn(List.of(row,late));
        assertThrows(IllegalArgumentException.class,()->checks.run(UUID.randomUUID(),1,model,control));
        when(reader.page(comment,0)).thenReturn(List.of(late));
        when(model.infer(anyString(),anyMap(),any())).thenAnswer(call -> {
            doThrow(new SecurityException()).when(reader).verify();
            return result;
        });
        assertThrows(SecurityException.class,()->checks.run(UUID.randomUUID(),1,model,control));
        assertThrows(SecurityException.class,checks::findings);
        doNothing().when(reader).verify();
        assertTrue(checks.findings().isEmpty());
        doReturn(result).when(model).infer(anyString(),anyMap(),any());
        when(reader.page(comment,0)).thenReturn(List.of(late)).thenReturn(List.of());
        assertThrows(ConcurrentModificationException.class,()->checks.run(UUID.randomUUID(),2,model,control));
        assertTrue(checks.findings().isEmpty());
        when(reader.page(comment,0)).thenReturn(List.of(late));
        checks.run(UUID.randomUUID(),2,model,control);
        assertEquals(1,checks.findings().size());
        var many = java.util.stream.LongStream.rangeClosed(1,100)
                .mapToObj(n -> new MysqlCompanionChecks.Row(n," ",null,null,"a".repeat(64))).toList();
        when(reader.page(comment,0)).thenReturn(many);
        checks.run(UUID.randomUUID(),2,model,control);
        assertEquals("MORE",checks.activity().get(0).outcome());
        checks.run(UUID.randomUUID(),2,model,control);
        verify(reader).page(comment,100);
        assertEquals("DONE",checks.activity().get(0).outcome());
    }

    @Test void companionDuplicateRequestReconcilesExpiredRunWithoutReplayingIt() {
        var goal = UUID.randomUUID();
        var request = UUID.randomUUID();
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var checks = new MysqlCompanionChecks(source,owner,goal,1001,reader);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var db = new JdbcTemplate(source);
        checks.run(request,1,model,control);
        db.update("UPDATE agent_companion_scan SET running=?,deadline=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE goal_id=?",
                request.toString(),goal.toString());
        db.update("UPDATE agent_companion_check SET outcome='RUNNING' WHERE goal_id=?",goal.toString());
        checks.run(request,1,model,control);
        assertEquals("FAILED",checks.activity().get(0).outcome());
        assertEquals(1,checks.activity().size());
        verify(reader,times(2)).page(any(),anyLong());
        verifyNoInteractions(model);
    }

    @Test void companionSweepResumesAndRepairsLateOrDeletedFeedback() throws Exception {
        var goal = UUID.randomUUID();
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var checks = new MysqlCompanionChecks(source,owner,goal,1001,reader);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var comment = FeedbackAnalysis.Source.COMMENT;
        var bullet = FeedbackAnalysis.Source.DANMAKU;
        var page = java.util.stream.LongStream.rangeClosed(2,101)
                .mapToObj(n -> new MysqlCompanionChecks.Row(n," ",null,null,"a".repeat(64))).toList();
        var late = new MysqlCompanionChecks.Row(1,"quiet",null,null,"b".repeat(64));
        when(reader.page(comment,0)).thenReturn(page).thenReturn(List.of(late));
        when(reader.page(bullet,0)).thenThrow(new IllegalStateException()).thenReturn(List.of());
        assertThrows(IllegalStateException.class,()->checks.run(UUID.randomUUID(),1,model,control));
        var partial = checks.activity().get(0);
        assertEquals("FAILED",partial.outcome());
        assertEquals("101",partial.commentThrough());
        assertNull(partial.danmakuThrough());
        when(reader.page(comment,101)).thenReturn(List.of(late));
        assertThrows(IllegalArgumentException.class,()->checks.run(UUID.randomUUID(),1,model,control));
        assertNull(checks.activity().get(0).commentThrough());
        when(reader.page(comment,101)).thenReturn(List.of());
        checks.run(UUID.randomUUID(),1,model,control);
        verify(reader,times(2)).page(comment,101);
        assertEquals("0",checks.activity().get(0).commentThrough());
        verifyNoInteractions(model);
        when(model.name()).thenReturn("fixture");
        when(model.infer(anyString(),anyMap(),any())).thenReturn(mapper.readTree("""
                {"groups":[{"title":"audio","signal":"NORMAL","prior":null,"ids":[1]}],"skip":[]}
                """));
        checks.run(UUID.randomUUID(),1,model,control);
        assertEquals(1,checks.findings().size());
        checks.run(UUID.randomUUID(),1,model,control);
        when(reader.page(comment,0)).thenReturn(List.of());
        checks.run(UUID.randomUUID(),1,model,control);
        assertTrue(checks.findings().isEmpty());
        verify(model,times(1)).infer(anyString(),anyMap(),any());
    }

    @Test void companionClassificationIsAtomicAndReversible() throws Exception {
        var goal = UUID.randomUUID();
        var ledger = new MysqlCompanionLedger(source, owner, goal);
        var model = mock(CompanionClassifier.Model.class);
        when(model.name()).thenReturn("fixture");
        var control = new CallControl(Instant.now().plusSeconds(60), new CancellationToken());
        var item = new CompanionClassifier.Item("too quiet", null);
        var first = new MysqlCompanionLedger.Key(FeedbackAnalysis.Source.COMMENT, 1001, 8, 1);
        var next = new MysqlCompanionLedger.Key(FeedbackAnalysis.Source.DANMAKU, 1002, 8, 1);
        var noise = new MysqlCompanionLedger.Key(FeedbackAnalysis.Source.COMMENT, 1002, 9, 1);
        var batch = new LinkedHashMap<MysqlCompanionLedger.Key, CompanionClassifier.Item>();
        batch.put(next, new CompanionClassifier.Item("cannot hear", null));
        batch.put(noise, new CompanionClassifier.Item("thanks", null));
        var create = mapper.readTree("""
                {"groups":[{"title":"volume","signal":"NORMAL","prior":null,"ids":[1]}],"skip":[]}
                """);
        var extend = mapper.readTree("""
                {"groups":[{"title":"quiet","signal":"NORMAL","prior":"F1","ids":[1]}],"skip":[2]}
                """);
        var usage = mapper.readTree("""
                {"usage":{"prompt_tokens":30,"completion_tokens":10}}
                """);
        try {
            ledger.observe(first, "a".repeat(64), null);
            ledger.observe(next, "b".repeat(64), 500L);
            ledger.observe(noise, "c".repeat(64), null);
            when(model.infer(anyString(), anyMap(), any())).thenAnswer(call -> {
                ModelBudget.execute(control, "fixture", false, () -> usage);
                return create;
            }).thenReturn(extend, extend).thenAnswer(call -> {
                ledger.delete(new MysqlCompanionLedger.Key(noise.source(), noise.video(), noise.feedback(), 3));
                return extend;
            });
            assertTrue(ledger.classify(Map.of(first, item), model, control));
            assertFalse(ledger.classify(Map.of(first, item), model, control));
            var id = ledger.findings().keySet().iterator().next();
            assertTrue(ledger.classify(batch, model, control));
            assertEquals(Map.of(id,"volume"), ledger.findings());
            assertEquals(2, ledger.evidence(id).size());
            assertFalse(ledger.classify(batch, model, control));
            assertFalse(ledger.detach(next, UUID.randomUUID()));
            assertTrue(ledger.detach(next, id));
            assertEquals(1, ledger.evidence(id).size());
            assertThrows(IllegalArgumentException.class, () -> ledger.classify(Map.of(next, item), model, control));
            var revised = new MysqlCompanionLedger.Key(noise.source(), noise.video(), noise.feedback(), 2);
            ledger.observe(revised, "c".repeat(64), null);
            batch.remove(noise);
            batch.put(revised, item);
            assertThrows(ConcurrentModificationException.class, () -> ledger.classify(batch, model, control));
            assertEquals(1, ledger.evidence(id).size());
            assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM agent_companion_batch WHERE goal_id=? AND committed", Integer.class, goal.toString()));
            assertEquals(40, db.queryForObject("SELECT SUM(charged_tokens) FROM agent_companion_batch WHERE goal_id=?", Integer.class, goal.toString()));
            verify(model, times(4)).infer(anyString(), anyMap(), any());
        } finally {
            db.update("DELETE FROM agent_companion_evidence WHERE goal_id=?", goal.toString());
            db.update("DELETE FROM agent_companion_finding WHERE goal_id=?", goal.toString());
            db.update("DELETE FROM agent_companion_batch WHERE goal_id=?", goal.toString());
        }
    }

    @Test void companionCommittedRefreshSurvivesPauseButNotReplacement() {
        var db = new JdbcTemplate(source);
        var queue = new MysqlCompanionSchedule(source);
        var goal = new MysqlCompanionSchedule.Goal(UUID.randomUUID(),1,1001,owner.tenantId(),owner.userId());
        String id = goal.id().toString();
        try {
            queue.set(goal,true);
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
            assertThrows(IllegalStateException.class,()->tx.executeWithoutResult(status -> {
                queue.enqueue();
                throw new IllegalStateException("stop before enqueue commit");
            }));
            assertTrue(queue.claim().isEmpty());
            queue.enqueue();
            var first = queue.claim().orElseThrow();
            queue.requireRefresh(first);
            for (int crash=0;crash<4;crash++) {
                db.update("UPDATE agent_companion_event SET available_at=UTC_TIMESTAMP(6) WHERE goal_id=?",id);
                var next = new MysqlCompanionSchedule(source).claim();
                if (crash<3) assertTrue(next.orElseThrow().refreshPending());
                else assertTrue(next.isEmpty());
            }
            assertEquals(MysqlCompanionSchedule.State.PAUSED,queue.state(goal));
            assertThrows(ConcurrentModificationException.class,()->queue.requireRefresh(first));
            queue.set(goal,true);
            queue.enqueue();
            var resumed = queue.claim().orElseThrow();
            assertTrue(resumed.refreshPending());
            assertNotEquals(first.request(),resumed.request());
            queue.retry(resumed,true);
            assertEquals(0,db.queryForObject("SELECT failures FROM agent_companion_timer WHERE goal_id=?",Integer.class,id));
            var revised = new MysqlCompanionSchedule.Goal(goal.id(),2,1001,owner.tenantId(),owner.userId());
            queue.set(revised,true);
            queue.enqueue();
            assertFalse(queue.claim().orElseThrow().refreshPending());
        } finally {
            db.update("DELETE FROM agent_companion_timer WHERE goal_id=?",id);
        }
    }

    @Test void companionTimerCoalescesAndFencesExpiredWorkers() {
        var queue = new MysqlCompanionSchedule(source);
        var goal = new MysqlCompanionSchedule.Goal(UUID.randomUUID(),1,1001,owner.tenantId(),owner.userId());
        String id = goal.id().toString();
        try {
            assertEquals(MysqlCompanionSchedule.State.OFF,queue.state(goal));
            queue.set(goal,true);
            queue.enqueue();
            db.update("UPDATE agent_companion_timer SET next_due=UTC_TIMESTAMP()-INTERVAL 1 DAY WHERE goal_id=?",id);
            queue.enqueue();
            var old = queue.claim().orElseThrow();
            assertTrue(queue.claim().isEmpty());
            queue.renew(old);
            db.update("UPDATE agent_companion_event SET available_at=UTC_TIMESTAMP()-INTERVAL 1 MINUTE WHERE goal_id=?",id);
            var fresh = queue.claim().orElseThrow();
            assertThrows(ConcurrentModificationException.class,()->queue.complete(old));
            var transaction = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(source));
            assertThrows(IllegalStateException.class,()->transaction.executeWithoutResult(status -> {
                queue.complete(fresh);
                throw new IllegalStateException("interrupted before commit");
            }));
            var restarted = new MysqlCompanionSchedule(source);
            restarted.renew(fresh);
            db.update("UPDATE agent_companion_event SET available_at=UTC_TIMESTAMP()-INTERVAL 1 MINUTE WHERE goal_id=?",id);
            var recovered = restarted.claim().orElseThrow();
            assertNotEquals(fresh.request(),recovered.request());
            assertThrows(ConcurrentModificationException.class,()->queue.complete(fresh));
            restarted.complete(recovered);
            assertTrue(new MysqlCompanionSchedule(source).claim().isEmpty());
            db.update("UPDATE agent_companion_timer SET next_due=UTC_TIMESTAMP() WHERE goal_id=?",id);
            queue.enqueue();
            for (int i=0;i<4;i++) {
                db.update("UPDATE agent_companion_event SET available_at=UTC_TIMESTAMP() WHERE goal_id=?",id);
                queue.retry(queue.claim().orElseThrow(),false);
            }
            assertEquals(MysqlCompanionSchedule.State.PAUSED,queue.state(goal));
            queue.set(goal,true);
            queue.enqueue();
            var pending = queue.claim().orElseThrow();
            var revised = new MysqlCompanionSchedule.Goal(goal.id(),2,1001,owner.tenantId(),owner.userId());
            queue.set(revised,true);
            assertThrows(ConcurrentModificationException.class,()->queue.renew(pending));
            assertThrows(ConcurrentModificationException.class,()->queue.set(goal,false));
            queue.enqueue();
            var revisedJob = queue.claim().orElseThrow();
            queue.set(revised,false);
            assertThrows(ConcurrentModificationException.class,()->queue.complete(revisedJob));
            assertTrue(queue.claim().isEmpty());
        } finally {
            db.update("DELETE FROM agent_companion_timer WHERE goal_id=?",id);
        }
    }

    @Test void companionBatchSharesSlotsAndLendsUnusedCapacity() throws Exception {
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        when(model.name()).thenReturn("fixture");
        var skipped = mapper.readTree("""
                {"groups":[],"skip":[1,2,3,4,5,6,7,8,9,10,11,12]}
                """);
        for (int bullets : List.of(12,1,0)) {
            var checks = new MysqlCompanionChecks(source,owner,UUID.randomUUID(),1001,reader);
            var comments = new ArrayList<MysqlCompanionChecks.Row>();
            var danmaku = new ArrayList<MysqlCompanionChecks.Row>();
            for (int i=1;i<=12;i++) {
                comments.add(new MysqlCompanionChecks.Row(i,"comment"+i,null,null,"a".repeat(64)));
                if (i<=bullets) danmaku.add(new MysqlCompanionChecks.Row(i,"bullet"+i,null,(long)i,"b".repeat(64)));
            }
            when(reader.page(FeedbackAnalysis.Source.COMMENT,0)).thenReturn(comments);
            when(reader.page(FeedbackAnalysis.Source.DANMAKU,0)).thenReturn(danmaku);
            doAnswer(call -> {
                Map<String,?> input = call.getArgument(1);
                var items = mapper.valueToTree(input.get("items"));
                assertEquals(12,items.size());
                assertEquals(Math.min(6,bullets),items.findValues("playbackMs").size());
                return skipped;
            }).when(model).infer(anyString(),anyMap(),any());
            checks.run(UUID.randomUUID(),1,model,control);
            assertEquals(bullets,checks.activity().get(0).pending());
        }
        verify(model,times(3)).infer(anyString(),anyMap(),any());
    }

    @Test void companionCopiedTitleStillCountsDistinctViewers() throws Exception {
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var checks = new MysqlCompanionChecks(source,owner,UUID.randomUUID(),1001,reader);
        when(reader.page(FeedbackAnalysis.Source.DANMAKU,0)).thenReturn(List.of(
                new MysqlCompanionChecks.Row(1,"声音太小",null,1000L,"a".repeat(64)),
                new MysqlCompanionChecks.Row(2,"听不清",null,2000L,"b".repeat(64)),
                new MysqlCompanionChecks.Row(3,"人声大点",null,3000L,"c".repeat(64))));
        var model = mock(CompanionClassifier.Model.class);
        when(model.name()).thenReturn("fixture");
        when(model.infer(anyString(),anyMap(),any())).thenReturn(mapper.readTree("""
                {"groups":[{"title":"声音太小","signal":"NORMAL","prior":null,"ids":[1,2,3]}],"skip":[]}
                """));
        checks.run(UUID.randomUUID(),1,model,new CallControl(Instant.now().plusSeconds(60),new CancellationToken()));
        var findings = checks.findings();
        assertEquals(1,findings.size());
        var id = findings.keySet().iterator().next();
        assertEquals("观众反馈音频清晰度问题",findings.get(id));
        // Legacy fingerprints included the viewer hash. Rekeying must not reset a classified row.
        db.update("""
                UPDATE agent_companion_evidence SET fingerprint=SHA2(CONCAT('4:声音太小0:4:100064:',viewer_hash),256)
                WHERE finding_id=? AND feedback_id=1
                """,id.toString());
        when(reader.page(FeedbackAnalysis.Source.DANMAKU,0)).thenReturn(List.of(
                new MysqlCompanionChecks.Row(1,"声音太小",null,1000L,"d".repeat(64)),
                new MysqlCompanionChecks.Row(2,"听不清",null,2000L,"e".repeat(64)),
                new MysqlCompanionChecks.Row(3,"人声大点",null,3000L,"f".repeat(64))));
        checks.run(UUID.randomUUID(),1,model,new CallControl(Instant.now().plusSeconds(60),new CancellationToken()));
        verify(model,times(1)).infer(anyString(),anyMap(),any());
        assertEquals(findings,checks.findings());
        assertEquals(3,db.queryForObject("SELECT COUNT(DISTINCT viewer_hash) FROM agent_companion_evidence WHERE finding_id=?",
                Integer.class,id.toString()));
    }

    @Test void companionRejectedRowsAreIsolatedAcrossRestarts() throws Exception {
        var goal = UUID.randomUUID();
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var checks = new MysqlCompanionChecks(source,owner,goal,1001,reader);
        var rows = new ArrayList<MysqlCompanionChecks.Row>();
        rows.add(new MysqlCompanionChecks.Row(1,"bad",null,null,"a".repeat(64)));
        rows.add(new MysqlCompanionChecks.Row(2,"good",null,null,"b".repeat(64)));
        when(reader.page(FeedbackAnalysis.Source.COMMENT,0)).thenReturn(rows);
        when(model.name()).thenReturn("fixture");
        var seen = new ArrayList<String>();
        when(model.infer(anyString(),anyMap(),any())).thenAnswer(call -> {
            Map<String,?> input = call.getArgument(1);
            var texts = mapper.valueToTree(input.get("items")).findValuesAsText("text");
            seen.add(String.join(",",texts));
            if (texts.contains("bad")) return mapper.readTree("{\"groups\":[],\"skip\":[99]}");
            return mapper.readTree("""
                    {"groups":[{"title":"issue","signal":"NORMAL","prior":null,"ids":[1]}],"skip":[]}
                    """);
        });
        assertThrows(CompanionClassifier.InvalidBatch.class,()->checks.run(UUID.randomUUID(),1,model,control));
        var resumed = new MysqlCompanionChecks(source,owner,goal,1001,reader);
        rows.add(new MysqlCompanionChecks.Row(3,"fresh",null,null,"c".repeat(64)));
        resumed.run(UUID.randomUUID(),1,model,control);
        assertThrows(CompanionClassifier.InvalidBatch.class,()->resumed.run(UUID.randomUUID(),1,model,control));
        resumed.run(UUID.randomUUID(),1,model,control);
        resumed.run(UUID.randomUUID(),1,model,control);
        assertEquals(List.of("bad,good","fresh","bad","good"),seen);
        assertEquals(2,resumed.findings().size());
        assertEquals("FORMAT_ERROR",db.queryForObject(
                "SELECT outcome FROM agent_companion_check WHERE goal_id=? ORDER BY started_at DESC LIMIT 1 OFFSET 2",
                String.class,goal.toString()));
        // Exhaust the single-item retry cap (MAX_ITEM_RETRIES = 3) and verify poison item stops retrying.
        for (int attempt=2; attempt<=MysqlCompanionChecks.MAX_ITEM_RETRIES; attempt++) {
            db.update("UPDATE agent_companion_evidence SET retry_after=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE goal_id=? AND feedback_id=1",goal.toString());
            assertThrows(CompanionClassifier.InvalidBatch.class,()->resumed.run(UUID.randomUUID(),1,model,control));
        }
        assertTrue(db.queryForObject("SELECT retry_exhausted FROM agent_companion_evidence WHERE goal_id=? AND feedback_id=1",Boolean.class,goal.toString()));
        int callsBefore = seen.size();
        resumed.run(UUID.randomUUID(),1,model,control);
        assertEquals(callsBefore,seen.size());
        // Editing the poison item resets retry_count and retry_exhausted.
        rows.set(0,new MysqlCompanionChecks.Row(1,"edited",null,null,"a".repeat(64)));
        resumed.run(UUID.randomUUID(),1,model,control);
        assertEquals("edited",seen.get(seen.size()-1));
    }

    @Test void companionBackgroundReservesLastDailyCallAndSharesManualAdmission() throws Exception {
        var goal = UUID.randomUUID();
        var reader = mock(MysqlCompanionChecks.Reader.class);
        var model = mock(CompanionClassifier.Model.class);
        var checks = new MysqlCompanionChecks(source,owner,goal,1001,reader);
        var control = new CallControl(Instant.now().plusSeconds(60),new CancellationToken());
        var comment = FeedbackAnalysis.Source.COMMENT;
        var response = mapper.readTree("""
                {"groups":[],"skip":[1]}
                """);
        when(model.name()).thenReturn("fixture");
        when(reader.background()).thenReturn(true);
        when(model.infer(anyString(),anyMap(),any())).thenAnswer(call -> {
            assertThrows(MysqlCompanionChecks.Busy.class,()->checks.run(UUID.randomUUID(),1,model,control));
            throw new IllegalArgumentException("bad response");
        }).thenReturn(response);
        for (int i=0;i<6;i++) {
            when(reader.page(comment,0)).thenReturn(List.of(new MysqlCompanionChecks.Row(1,"quiet"+i,null,null,"d".repeat(64))));
            if (i==0) assertThrows(IllegalArgumentException.class,()->checks.run(UUID.randomUUID(),1,model,control));
            else checks.run(UUID.randomUUID(),1,model,control);
        }
        when(reader.page(comment,0)).thenReturn(List.of(new MysqlCompanionChecks.Row(1,"new",null,null,"d".repeat(64))));
        checks.run(UUID.randomUUID(),1,model,control);
        assertEquals("AUTO_LIMIT",checks.activity().get(0).outcome());
        verify(model,times(6)).infer(anyString(),anyMap(),any());
        when(reader.background()).thenReturn(false);
        checks.run(UUID.randomUUID(),1,model,control);
        assertEquals("DONE",checks.activity().get(0).outcome());
        when(reader.page(comment,0)).thenReturn(List.of(new MysqlCompanionChecks.Row(1,"updated",null,null,"d".repeat(64))));
        checks.run(UUID.randomUUID(),1,model,control);
        assertEquals("DEFERRED",checks.activity().get(0).outcome());
        verify(model,times(7)).infer(anyString(),anyMap(),any());
    }

    @Test void companionLedgerRejectsStaleEvidence() {
        UUID goal = UUID.randomUUID(), finding = UUID.randomUUID();
        var ledger = new MysqlCompanionLedger(source, owner, goal);
        var comment = FeedbackAnalysis.Source.COMMENT;
        var danmaku = FeedbackAnalysis.Source.DANMAKU;
        var first = new MysqlCompanionLedger.Key(comment, 1001, 1, 1);
        var second = new MysqlCompanionLedger.Key(comment, 1002, 1, 1);
        var bullet = new MysqlCompanionLedger.Key(danmaku, 1001, 1, 1);
        String viewer = "a".repeat(64);
        try {
            db.update("""
                    INSERT INTO agent_companion_finding (tenant_id,owner_user_id,goal_id,finding_id,title)
                    VALUES (?,?,?,?,?)
                    """, owner.tenantId(), owner.userId(), goal.toString(), finding.toString(), "volume");
            for (var key : List.of(first, second, bullet)) {
                Long position = key.equals(bullet) ? 1200L : null;
                ledger.observe(key, viewer, position);
                assertFalse(ledger.assign(key, UUID.randomUUID()));
                assertTrue(ledger.assign(key, finding));
                ledger.observe(key, viewer, position);
                assertFalse(ledger.assign(key, UUID.randomUUID()));
            }
            assertEquals(Map.of(comment, 1, danmaku, 1), ledger.viewers(finding));
            assertEquals(3, ledger.evidence(finding).size());
            assertTrue(ledger.evidence(finding).contains(new MysqlCompanionLedger.Evidence(bullet, viewer, 1200L)));
            assertTrue(new MysqlCompanionLedger(source, owner, UUID.randomUUID()).evidence(finding).isEmpty());
            var other = new AccessScope(owner.tenantId(), "bob", owner.videoIds());
            assertTrue(new MysqlCompanionLedger(source, other, goal).evidence(finding).isEmpty());
            assertThrows(SecurityException.class, () -> ledger.delete(new MysqlCompanionLedger.Key(comment, 42, 1, 2)));
            assertThrows(IllegalArgumentException.class, () -> ledger.observe(first, "raw", null));
            var edited = new MysqlCompanionLedger.Key(comment, 1001, 1, 2);
            ledger.observe(edited, "b".repeat(64), null);
            assertEquals(2, ledger.evidence(finding).size());
            assertFalse(ledger.assign(first, finding));
            assertTrue(ledger.assign(edited, finding));
            assertEquals(2, ledger.viewers(finding).get(comment));
            var deleted = new MysqlCompanionLedger.Key(danmaku, 1001, 1, 2);
            ledger.delete(deleted);
            ledger.observe(bullet, viewer, 1200L);
            assertFalse(ledger.assign(bullet, finding));
            assertFalse(ledger.assign(deleted, finding));
            assertEquals(Map.of(comment, 2), ledger.viewers(finding));
        } finally {
            db.update("DELETE FROM agent_companion_evidence WHERE tenant_id=? AND goal_id=?", owner.tenantId(), goal.toString());
            db.update("DELETE FROM agent_companion_finding WHERE tenant_id=? AND goal_id=?", owner.tenantId(), goal.toString());
        }
    }

    @Test void representativeMaterialsAndReportSurviveTwoWaitingRestartsWithoutRepeatingCalls()throws Exception {representativeRecovery(false);}
    @Test void fiveBucketsAndUnclassifiedSurviveTwoWaitingRestartsWithoutRepeatingCalls()throws Exception {representativeRecovery(true);}
    private void representativeRecovery(boolean five)throws Exception {
        var exports=new java.util.concurrent.atomic.AtomicInteger();var embeddings=new java.util.concurrent.atomic.AtomicInteger();var modelCalls=new java.util.concurrent.atomic.AtomicInteger();
        var policy=new com.tianmu.agent.feedback.FeedbackCompressionProperties(true,3,15000,.90,32,.75,2,3,60,.96,300,600,32768,67108864,512);
        com.tianmu.agent.feedback.FeedbackEmbedding embedding=new com.tianmu.agent.feedback.FeedbackEmbedding(){public String version(){return "sql-fixture-v1";}public int dimension(){return 3;}public List<List<Float>> embed(List<String> texts,com.tianmu.agent.runtime.control.CallControl c){embeddings.incrementAndGet();return texts.stream().map(t->List.of(1f,0f,0f)).toList();}};
        var vectors=mock(com.tianmu.agent.feedback.FeedbackVectorIndex.class);when(vectors.dimension()).thenReturn(3);when(vectors.fetch(any(),anyList(),any())).thenReturn(Map.of());
        com.tianmu.agent.feedback.FeedbackSnapshotPort snapshotSource=new com.tianmu.agent.feedback.FeedbackSnapshotPort(){
            public void authorize(AccessScope caller,long id){if(!caller.tenantId().equals(owner.tenantId()) || !caller.userId().equals(owner.userId()) || !caller.videoIds().contains(id))throw new AgentException("FORBIDDEN","fixture");}
            public Receipt export(FeedbackAnalysis.Request request,AccessScope caller,com.tianmu.agent.runtime.control.CallControl control,java.util.function.Consumer<List<FeedbackAnalysis.Unit>> sink){
                authorize(caller,request.query().videoId());exports.incrementAndGet();var at=request.query().end().minusSeconds(1).atZone(DanmakuTypes.ZONE).toInstant();
                var rows=new ArrayList<>(List.of(new FeedbackAnalysis.Unit("C:1",FeedbackAnalysis.Source.COMMENT,"1","背景音乐盖住人声了",five?"":"父评论说明了播放场景",false,null,"viewer1",at,100L),new FeedbackAnalysis.Unit("C:2",FeedbackAnalysis.Source.COMMENT,"2","音乐太大听不清楚",five?"":"父评论说明了播放场景",false,null,"viewer2",at,1L),new FeedbackAnalysis.Unit("D:3",FeedbackAnalysis.Source.DANMAKU,"3","手机外放听不清楚","",false,1000L,"viewer3",at,null)));
                if(five)rows.add(new FeedbackAnalysis.Unit("C:4",FeedbackAnalysis.Source.COMMENT,"4","完全同意","其他父评论",false,null,"viewer4",at,0L));sink.accept(rows);
                return new Receipt(Instant.now(),new FeedbackAnalysis.Counts(five?3:2,1,0,0,five?4:3));
            }
        };
        com.tianmu.agent.feedback.FeedbackModels models=new com.tianmu.agent.feedback.FeedbackModels(){
            public String modelName(){return "sql-fixture";}public String policyHash(){return "sql-fixture-v1";}
            public List<Proposal> analyze(Input input,com.tianmu.agent.runtime.control.CallControl control){
                modelCalls.incrementAndGet();com.tianmu.agent.runtime.control.ModelBudget.execute(control,"sql-fixture",true,8192,()->mapper.createObjectNode().set("usage",mapper.createObjectNode().put("prompt_tokens",100).put("completion_tokens",40)));
                var ids=input.kind()==FeedbackAnalysis.WorkKind.CLASSIFY?input.groups().stream().map(Group::id).toList():input.children().stream().map(FeedbackAnalysis.Topic::id).toList();return List.of(new Proposal("T1","音频清晰度","代表反馈提到配乐与人声的平衡。","建议检查音量。",ids));
            }
        };
        record Fixture(com.tianmu.agent.feedback.FeedbackAnalysisService analysis,com.tianmu.agent.feedback.FeedbackPreparationService preparation){}
        java.util.function.Supplier<Fixture> fixture=()->{
            var jobs=new MysqlFeedbackJobStore(source,mapper,()->repository.verifyReady());var work=new com.tianmu.agent.adapters.storage.MysqlFeedbackPreparationStore(source,mapper,()->repository.verifyReady());
            var objects=new com.tianmu.agent.feedback.FeedbackObjects(new FileObjectStore(directory),mapper,new com.tianmu.agent.adapters.storage.MysqlFeedbackObjectIndex(source,()->repository.verifyReady()));
            var service=new com.tianmu.agent.feedback.FeedbackAnalysisService(jobs,objects,snapshotSource,models,com.tianmu.agent.feedback.FeedbackPolicy.defaults());
            var prep=new com.tianmu.agent.feedback.FeedbackPreparationService(service,work,objects,com.tianmu.agent.feedback.FeedbackPolicy.defaults(),new com.tianmu.agent.feedback.FeedbackClusters(null,null),com.tianmu.agent.feedback.FeedbackRuntimeProperties.defaults(),new com.tianmu.agent.feedback.FeedbackCompression(embedding,vectors,policy,mapper));return new Fixture(service,prep);
        };
        var run=create("只根据视频1001最近30天的评论和弹幕生成报告，不读取视频内容");run.start();run.configureBudget(LoopPolicy.defaults());
        var spec=com.tianmu.agent.preparation.TaskMeaning.defaults().resolve(run.query(),run.businessDate,run.createdAt);
        run.prepared(new Result(Route.HARNESS,new PreparedRequest(run.message,run.query(),Emotion.NEUTRAL,Set.of(),Set.of(),Intent.DANMAKU_REPORT,spec),null,null));
        var assembler=new com.tianmu.agent.application.TaskAssembler(new com.tianmu.agent.skill.SkillCatalog(),new com.tianmu.agent.prompt.PromptCatalog(),new com.tianmu.agent.tool.ToolCatalog());org.springframework.test.util.ReflectionTestUtils.invokeMethod(assembler,"compressionPolicy",policy);run.task(assembler.assemble(run));
        var current=com.tianmu.agent.application.FeedbackTaskPolicy.compressedRequest(run.task().specification());var request=five?current:new FeedbackAnalysis.Request(current.query(),current.sources(),current.grounding(),current.videoStartMs(),current.videoEndMs(),com.tianmu.agent.feedback.FeedbackCompression.VERSION,current.forceReanalysis());var first=fixture.get();var job=first.preparation().requestMaterials(run.id,owner,request,run.deadline());
        var materialOp=PendingOperation.bounded(job.id(),"feedback-materials",job.deadline(),run.deadline());run.execution().observe(new ToolCall("prepare_feedback_materials",Map.of(),"material-call","material-group","","先筛选代表。"),new ToolResult("prepare_feedback_materials",Map.of("status","PENDING"),null,null,materialOp));run.waitFor(materialOp);
        for(int n=0;n<8 && !first.preparation().materialsReady(job.id());n++)for(var step:first.preparation().pending(job.id()))first.preparation().advance(job.id(),step,new com.tianmu.agent.runtime.control.CancellationToken());
        assertEquals(2,embeddings.get());repository.close();repository=new MysqlRunRepository(source,mapper,cache,new FileObjectStore(directory),Duration.ofSeconds(30),16);
        var recovered=repository.recoverWaiting().stream().filter(r->r.id.equals(run.id)).findFirst().orElseThrow();var second=fixture.get();assertEquals(Status.WAITING_OPERATION,recovered.snapshot().status());
        var control=new com.tianmu.agent.runtime.control.CallControl(recovered.deadline(),recovered.cancellation());var material=second.preparation().materials(job.id(),owner,control);assertEquals(five?3:2,material.representativeCount());assertEquals(five?1:0,material.unclassified().size());assertNotNull(material.stats());assertEquals(five?4:3,material.stats().daily().values().stream().mapToLong(Long::longValue).sum());assertEquals(1L,material.stats().playback().get(1000L));
        var result=com.tianmu.agent.application.FeedbackMaterialEvidence.bind(recovered,second.analysis().forJob(job.id()),material);assertTrue(recovered.completeOperation(materialOp,result));
        second.preparation().startCompressedReport(job.id(),owner,null,control);var reportOp=PendingOperation.bounded(job.id(),"representative-report",job.deadline(),recovered.deadline());recovered.execution().observe(new ToolCall("generate_feedback_report",Map.of("materials_id",result.evidenceId()),"report-call","report-group"),new ToolResult("generate_feedback_report",Map.of("status","PENDING"),null,null,reportOp));recovered.waitFor(reportOp);
        for(int n=0;n<12 && second.analysis().forJob(job.id()).phase()!=FeedbackAnalysis.Phase.READY;n++)second.analysis().advance(job.id());
        assertEquals(FeedbackAnalysis.Phase.READY,second.analysis().forJob(job.id()).phase());assertEquals(1,modelCalls.get());assertEquals(1,exports.get());
        repository.close();repository=new MysqlRunRepository(source,mapper,cache,new FileObjectStore(directory),Duration.ofSeconds(30),16);var finalRun=repository.recoverWaiting().stream().filter(r->r.id.equals(run.id)).findFirst().orElseThrow();var third=fixture.get();
        var reportJson=third.preparation().reportJson(job.id(),owner,new com.tianmu.agent.runtime.control.CallControl(finalRun.deadline(),finalRun.cancellation()));
        assertEquals(1,reportJson.playback().plotted());assertEquals(five?4:3,reportJson.daily().values().stream().mapToLong(Long::longValue).sum());
        var asset=third.analysis().asset(job.id(),owner,request);var evidence=com.tianmu.agent.application.FeedbackEvidenceBinding.bind(finalRun,asset);var receipt=new com.tianmu.agent.application.ReportArtifacts(repository).save(finalRun,evidence.id(),reportJson.html());
        assertEquals(receipt,repository.reuseOrSaveReport(finalRun.id,owner,evidence.id(),reportJson.html()));
        assertTrue(finalRun.completeOperation(reportOp,new ToolResult("generate_feedback_report",Map.of("status","READY","url",receipt.url(),"artifact_id",receipt.artifactId()),evidence.id())));
        assertInstanceOf(com.tianmu.agent.runtime.spi.CompletionEvaluator.Deliver.class,new com.tianmu.agent.application.BusinessCompletionEvaluator().evaluate(com.tianmu.agent.runtime.AgentRuntime.completionInput(finalRun,new com.tianmu.agent.application.FeedbackReportAuthority(repository))));
        assertEquals(2,embeddings.get());assertEquals(1,modelCalls.get());assertEquals(1,db.queryForObject("SELECT model_calls FROM agent_feedback_job WHERE job_id=?",Integer.class,job.id().toString()));assertEquals(2,db.queryForObject("SELECT embedding_calls FROM agent_feedback_preparation WHERE job_id=? AND step='SNAPSHOT'",Integer.class,job.id().toString()));
        assertEquals(reportJson,third.preparation().storedReportJson(job.id(),owner));assertTrue(repository.report(run.id,owner,receipt.artifactId()).length>0);finalRun.cancel();
    }
    @Test void changedReportResourcesRejectPriorManifestWithoutInventingContentHashes() throws Exception {
        var fixture=mapper.readTree(getClass().getResourceAsStream("/compat/agent-59a1746-resource-manifest.json"));
        Map<String,String> resources=mapper.convertValue(fixture.get("resourceVersions"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,String>>(){});
        Set<String> tools=mapper.convertValue(fixture.get("allowedTools"),new com.fasterxml.jackson.core.type.TypeReference<Set<String>>(){});
        var run=create("视频1001的评论报告，不读取视频内容");run.start();run.configureBudget(LoopPolicy.defaults());
        var spec=com.tianmu.agent.preparation.TaskMeaning.defaults().resolve(run.query(),run.businessDate,run.createdAt);
        run.prepared(new Result(Route.HARNESS,new PreparedRequest(run.message,run.query(),Emotion.NEUTRAL,Set.of(),Set.of(),Intent.DANMAKU_REPORT,spec),null,null));
        var assembler=new com.tianmu.agent.application.TaskAssembler(new com.tianmu.agent.skill.SkillCatalog(),new com.tianmu.agent.prompt.PromptCatalog(),new com.tianmu.agent.tool.ToolCatalog());var task=assembler.assemble(run);
        run.task(new com.tianmu.agent.core.TaskTypes.PreparedTask(task.runId(),task.originalQuery(),task.query(),task.businessDate(),task.timezone(),task.scope(),task.preparation(),task.specification(),resources,tools,task.deadline(),task.maxModelCalls()));
        var op=new PendingOperation(UUID.randomUUID(),"feedback-analysis",run.deadline());run.execution().observe(new ToolCall("analyze_feedback",Map.of()),new ToolResult("analyze_feedback",Map.of("status","PENDING"),null,null,op));run.waitFor(op);
        repository.close();repository=new MysqlRunRepository(source,mapper,cache,new FileObjectStore(directory),Duration.ofSeconds(30),16);
        var restored=repository.recoverWaiting().stream().filter(value->value.id.equals(run.id)).findFirst().orElseThrow();
        assertEquals("RESOURCE_VERSION_MISMATCH",assertThrows(AgentException.class,()->assembler.verify(restored.task())).code());assertEquals(resources,restored.task().resourceVersions());assertNull(restored.executionPolicy());
        assertFalse(restored.task().resourceVersions().containsKey("prompt-content:harness.system"));restored.cancel();
    }
    @Test void versionedWaitingSurvivesRestartAndWriterRollbackWithoutResettingUsage() {
        var factory=new com.tianmu.agent.config.ExecutionPolicyFactory(new com.tianmu.agent.config.PolicySnapshotProperties(true),LoopPolicy.defaults(),com.tianmu.agent.model.ContextPolicy.defaults(),
                new com.tianmu.agent.preparation.PreparationPolicy(Duration.ofMillis(300),Duration.ofSeconds(8)),com.tianmu.agent.feedback.FeedbackPolicy.defaults());
        org.springframework.test.util.ReflectionTestUtils.setField(repository,"policyFactory",factory);
        var run=create("视频1001的评论和弹幕报告，不读取视频内容");run.start();
        var spec=com.tianmu.agent.preparation.TaskMeaning.defaults().resolve(run.query(),run.businessDate,run.createdAt);
        run.prepared(new Result(Route.HARNESS,new PreparedRequest(run.message,run.query(),Emotion.NEUTRAL,Set.of(),Set.of(),Intent.DANMAKU_REPORT,spec),null,null));
        new com.tianmu.agent.application.TaskAssembler(new com.tianmu.agent.skill.SkillCatalog(),new com.tianmu.agent.prompt.PromptCatalog(),new com.tianmu.agent.tool.ToolCatalog()).assemble(run);
        ModelBudget.execute(run.callControl(),"fixture",false,()->mapper.createObjectNode());
        var op=new PendingOperation(UUID.randomUUID(),"feedback-analysis",run.deadline());
        run.execution().observe(new ToolCall("analyze_feedback",Map.of()),new ToolResult("analyze_feedback",Map.of("status","PENDING"),null,null,op));run.waitFor(op);
        var policy=run.executionPolicy();var budget=run.modelBudget().snapshot();
        repository.close();repository=new MysqlRunRepository(source,mapper,cache,new FileObjectStore(directory),Duration.ofSeconds(2),1);
        var off=new com.tianmu.agent.config.ExecutionPolicyFactory(new com.tianmu.agent.config.PolicySnapshotProperties(false),LoopPolicy.defaults(),com.tianmu.agent.model.ContextPolicy.defaults(),new com.tianmu.agent.preparation.PreparationPolicy(Duration.ofMillis(300),Duration.ofSeconds(8)),com.tianmu.agent.feedback.FeedbackPolicy.defaults());
        org.springframework.test.util.ReflectionTestUtils.setField(repository,"policyFactory",off);
        var restored=repository.recoverWaiting().stream().filter(value->value.id.equals(run.id)).findFirst().orElseThrow();assertEquals(Status.WAITING_OPERATION,restored.snapshot().status());
        assertEquals(policy,restored.executionPolicy());assertEquals(policy.contentHash(),restored.continuation().policyHash());assertEquals(budget,restored.modelBudget().snapshot());
        assertEquals(8192,budget.charged());assertEquals(1,budget.unknown());assertEquals(16,restored.modelCallLimit());assertEquals(run.deadline(),restored.deadline());
        assertTrue(restored.completeOperation(op,new ToolResult("analyze_feedback",Map.of("status","READY"),null)));restored.cancel();
        var legacy=create("writer rollback creates legacy only");assertNull(legacy.executionPolicy());legacy.cancel();
        assertEquals(policy,repository.load(run.id,owner).executionPolicy());
    }
    @Test void committedTaskBindingWithLostAcknowledgementCannotCorruptTerminalPolicy() {
        var factory=new com.tianmu.agent.config.ExecutionPolicyFactory(new com.tianmu.agent.config.PolicySnapshotProperties(true),LoopPolicy.defaults(),com.tianmu.agent.model.ContextPolicy.defaults(),
                new com.tianmu.agent.preparation.PreparationPolicy(Duration.ofMillis(300),Duration.ofSeconds(8)),com.tianmu.agent.feedback.FeedbackPolicy.defaults());
        org.springframework.test.util.ReflectionTestUtils.setField(repository,"policyFactory",factory);
        var run=create("视频1001的评论和弹幕报告，不读取视频内容");run.start();
        var spec=com.tianmu.agent.preparation.TaskMeaning.defaults().resolve(run.query(),run.businessDate,run.createdAt);
        run.prepared(new Result(Route.HARNESS,new PreparedRequest(run.message,run.query(),Emotion.NEUTRAL,Set.of(),Set.of(),Intent.DANMAKU_REPORT,spec),null,null));
        var backend=(com.tianmu.agent.runtime.store.RunBackend)org.springframework.test.util.ReflectionTestUtils.getField(run,"backend");
        org.springframework.test.util.ReflectionTestUtils.setField(run,"backend",new com.tianmu.agent.runtime.store.RunBackend(){
            public void save(RunState value){backend.save(value);throw new AgentException("STORAGE_UNAVAILABLE","Acknowledgement lost after commit");}
            public void checkpoint(RunState value){backend.checkpoint(value);}
            public Snapshot commit(RunState value,Snapshot proposed,String event,Object data,Object done){return backend.commit(value,proposed,event,data,done);}
        });
        var assembler=new com.tianmu.agent.application.TaskAssembler(new com.tianmu.agent.skill.SkillCatalog(),new com.tianmu.agent.prompt.PromptCatalog(),new com.tianmu.agent.tool.ToolCatalog());
        assertThrows(AgentException.class,()->assembler.assemble(run));assertNull(run.task());
        var committed=repository.load(run.id,owner);assertNotNull(committed.task());assertEquals("FEEDBACK",committed.executionPolicy().windowReason());
        run.fail("STORAGE_UNAVAILABLE");
        var restored=repository.load(run.id,owner);assertEquals(Status.FAILED,restored.snapshot().status());
        assertEquals(committed.task(),restored.task());assertEquals(committed.executionPolicy(),restored.executionPolicy());assertEquals(committed.deadline(),restored.deadline());
        assertEquals(restored.executionPolicy(),run.executionPolicy());
        assertEquals(1,restored.events().after(0).events().stream().filter(e->e.type().equals("DONE")).count());
    }
    @Test void policyWriterCapturesInCreateWhileLegacyRecordsStayLegacy() {
        var legacy=create("legacy queued");assertNull(legacy.executionPolicy());
        var factory=new com.tianmu.agent.config.ExecutionPolicyFactory(new com.tianmu.agent.config.PolicySnapshotProperties(true),LoopPolicy.defaults(),com.tianmu.agent.model.ContextPolicy.defaults(),
                new com.tianmu.agent.preparation.PreparationPolicy(Duration.ofMillis(300),Duration.ofSeconds(8)),com.tianmu.agent.feedback.FeedbackPolicy.defaults());
        org.springframework.test.util.ReflectionTestUtils.setField(repository,"policyFactory",factory);
        var fresh=create("captured queued");var policy=fresh.executionPolicy();assertNotNull(policy);policy.verify();
        var reloaded=repository.load(fresh.id,owner);assertEquals(policy,reloaded.executionPolicy());assertEquals(policy.effectiveDeadline(),reloaded.deadline());
        assertNull(repository.load(legacy.id,owner).executionPolicy());
        fresh.start();fresh.cancel();assertEquals(policy,repository.load(fresh.id,owner).snapshot().executionPolicy());
        legacy.cancel();assertFalse(db.queryForObject("SELECT snapshot_json FROM agent_run WHERE tenant_id=? AND run_id=?",String.class,owner.tenantId(),legacy.id.toString()).contains("executionPolicy"));
    }
    @Test void reportClarificationResumesBothSourcesAndTwoDateBounds() {
        var original=create("视频1001的评论和弹幕报告，不读取视频内容");original.start();original.clarify("请补充时间范围");
        var day=LocalDate.now(com.tianmu.agent.core.DanmakuTypes.ZONE);String reply="从"+day.minusDays(3)+"到"+day.minusDays(1);
        var resumed=repository.create(reply,owner,original.sessionId,UUID.randomUUID().toString(),original.id,null).run();sessions.add(resumed.sessionId);
        var spec=com.tianmu.agent.preparation.TaskMeaning.defaults().resolve(resumed.query(),resumed.businessDate,resumed.createdAt);
        assertEquals("audience.report",spec.type());assertEquals(Set.of(com.tianmu.agent.core.AnalysisContract.Source.COMMENT,com.tianmu.agent.core.AnalysisContract.Source.DANMAKU),spec.reading().sources());
        assertEquals(day.minusDays(3).atStartOfDay().toString(),spec.conditions().get("start"));assertEquals(day.atStartOfDay().toString(),spec.conditions().get("end"));resumed.cancel();
    }
    @Test void reportClarificationResumesATitleWithOrWithoutAnExplicitTime() {
        String title="佳能 R5 Mark II";
        for(String reply:List.of(title,title+" 过去两周")){
            var first=create("帮我把这个做成一份观众反馈报告");
            first.start();first.clarify("请补充视频");
            var other=new AccessScope(owner.tenantId(),"other-user",owner.videoIds());
            assertEquals("RUN_NOT_FOUND",assertThrows(AgentException.class,
                    ()->repository.reportClarificationTitle(first.id,first.sessionId,other,reply)).code());
            assertEquals(Optional.of(title),repository.reportClarificationTitle(first.id,first.sessionId,owner,reply));
            assertTrue(repository.reportClarificationTitle(first.id,UUID.randomUUID(),owner,reply).isEmpty());
            var next=repository.create(reply,owner,first.sessionId,UUID.randomUUID().toString(),first.id,null).run();
            assertEquals(2,next.turnSeq);
            assertEquals(reply,next.message);
            assertEquals(title,com.tianmu.agent.preparation.VideoDiscovery.request(next.query(),next.businessDate).orElseThrow().query());
            var resolved=com.tianmu.agent.preparation.TaskMeaning.defaults().resolve(next.query(),next.businessDate,next.createdAt,new RequestContext("1001"));
            assertEquals("audience.report",resolved.type());
            assertEquals(1001L,((Number)resolved.conditions().get("video_id")).longValue());
            assertEquals(reply.equals(title)?DanmakuTypes.ALL_TIME_START.toString():
                    next.createdAt.atZone(DanmakuTypes.ZONE).toLocalDateTime().withNano(0).minusWeeks(2).toString(),resolved.conditions().get("start"));
            next.cancel();
        }
    }
    @Test void pinnedModelAndStreamingEventsSurviveReload() {
        var choice=new com.tianmu.agent.model.RuntimeModelCatalog.Choice("fast","Fast","compatible-chat","v1");
        var created=repository.create("stream test",owner,null,"stream-model",null,null,choice);var run=created.run();sessions.add(run.sessionId);
        assertEquals(choice,run.modelChoice());run.start();
        run.emit("MODEL_SELECTED",choice);run.emit("TEXT_START",Map.of());run.emit("TEXT_DELTA",Map.of("text","你好"));run.emit("TEXT_END",Map.of());
        assertEquals(choice,repository.load(run.id,owner).modelChoice());
        var events=repository.load(run.id,owner).events().after(0).events();assertTrue(events.stream().anyMatch(e->e.type().equals("TEXT_DELTA")));
        var changed=new com.tianmu.agent.model.RuntimeModelCatalog.Choice("fast","Fast","compatible-v2","v2");
        assertEquals(choice,repository.create("stream test",owner,null,"stream-model",null,null,changed).run().modelChoice());
        assertThrows(AgentException.class,()->repository.create("stream test",owner,null,"stream-model",null,null,new com.tianmu.agent.model.RuntimeModelCatalog.Choice("other","Other","other","v1")));
        run.cancel();
    }
    @Test void videoIndexPersistsAndRejectsStaleWritersAcrossStoreInstances(){
        var first=new com.tianmu.agent.video.index.MysqlVideoIndexStore(source,null,mapper);
        var second=new com.tianmu.agent.video.index.MysqlVideoIndexStore(source,null,mapper);
        var now=Instant.now();var job=new com.tianmu.agent.video.index.VideoIndex(UUID.randomUUID(),1001,"v1",10000,"RUNNING",0,1,List.of(),null,now,now.plusSeconds(60));
        try{
            assertEquals(job,first.start(owner,job));assertEquals(job,second.get(owner,1001));
            assertNull(first.get(new AccessScope(owner.tenantId(),"other",Set.of(1001L)),1001));
            var cancelled=job.state("CANCELLED",List.of(),null);assertTrue(second.replace(owner,job,cancelled));
            assertFalse(first.replace(owner,job,job.state("READY",List.of(),null)));
            var retry=new com.tianmu.agent.video.index.VideoIndex(UUID.randomUUID(),1001,"v1",10000,"QUEUED",0,1,List.of(),null,now,now.plusSeconds(60));
            assertEquals(retry,first.start(owner,retry));assertEquals(retry,second.start(owner,job));
        }finally{db.update("DELETE FROM agent_video_index WHERE tenant_id=? AND owner_user_id=?",owner.tenantId(),owner.userId());}
    }
    @Test void sourcePreparationLedgerFencesRetriesAndPersistsSharedEmbeddingBudget(){
        var run=create("来源准备");var jobs=new MysqlFeedbackJobStore(source,mapper,repository::verifyReady);
        var now=Instant.now();var request=new FeedbackAnalysis.Request(new DanmakuTypes.Query(1001,LocalDate.now().minusDays(1).atStartOfDay(),LocalDate.now().atStartOfDay()),Set.of(FeedbackAnalysis.Source.COMMENT),FeedbackAnalysis.Grounding.FEEDBACK_ONLY,null,null,com.tianmu.agent.feedback.FeedbackPreparationService.VERSION);
        var job=jobs.create(new com.tianmu.agent.feedback.FeedbackJobStore.Job(UUID.randomUUID(),run.id,owner,request,FeedbackAnalysis.Phase.QUEUED,now,now.plusSeconds(120),20000,3,0,0,"fixture","hash",null,null,null,null,0,0));
        var ledger=new MysqlFeedbackPreparationStore(source,mapper,repository::verifyReady);
        var step=com.tianmu.agent.feedback.FeedbackPreparationStore.Step.SNAPSHOT;
        var trigger=new com.tianmu.agent.feedback.FeedbackPreparationStore.Reference("1".repeat(32),"2".repeat(16));
        var accepted=new com.tianmu.agent.feedback.FeedbackPreparationStore.Reference("1".repeat(32),"3".repeat(16));
        ledger.request(job.id(),step,trigger);ledger.request(job.id(),step);
        var first=ledger.claim(job.id(),step,now,Duration.ofSeconds(30));assertNotNull(first);
        assertNull(ledger.claim(job.id(),step,now,Duration.ofSeconds(30)));
        ledger.reserveEmbedding(job.id(),1);
        db.update("UPDATE agent_feedback_preparation SET lease_until=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE job_id=?",job.id().toString());
        var rebuilt=new MysqlFeedbackPreparationStore(source,mapper,repository::verifyReady);
        var second=rebuilt.claim(job.id(),step,Instant.now(),Duration.ofSeconds(30));assertEquals(first.fence()+1,second.fence());
        var blob=new FeedbackAnalysis.Blob("fb_"+UUID.randomUUID().toString().replace("-","")+".json",2,"0".repeat(64));
        assertFalse(ledger.complete(first,blob,trigger));assertTrue(rebuilt.complete(second,blob,accepted));
        assertEquals(blob,ledger.get(job.id(),step).result());assertEquals(trigger,rebuilt.get(job.id(),step).triggeredBy());assertEquals(accepted,ledger.get(job.id(),step).acceptedBy());assertNull(ledger.claim(job.id(),step,now,Duration.ofSeconds(30)));
        var child=com.tianmu.agent.feedback.FeedbackPreparationStore.Step.COMMENT;ledger.request(job.id(),child);
        var stale=ledger.claim(job.id(),child,now,Duration.ofSeconds(30));rebuilt.settle(job.id(),"FAILED");
        assertEquals("COMPLETE",ledger.get(job.id(),step).state());assertEquals("FAILED",ledger.get(job.id(),child).state());
        assertFalse(ledger.complete(stale,blob));assertNull(ledger.claim(job.id(),child,Instant.now().plusSeconds(60),Duration.ofSeconds(30)));
        assertEquals("EMBEDDING_BUDGET_EXCEEDED",assertThrows(AgentException.class,()->rebuilt.reserveEmbedding(job.id(),1)).code());
    }
    @Test void rerankAndConfirmationReservationsSurviveSqlLeaseTakeover(){
        var run=create("精排接管");
        var jobs=new MysqlFeedbackJobStore(source,mapper,repository::verifyReady);
        var now=Instant.now();
        var request=new FeedbackAnalysis.Request(new DanmakuTypes.Query(1001,LocalDate.now().minusDays(1).atStartOfDay(),LocalDate.now().atStartOfDay()),
                Set.of(FeedbackAnalysis.Source.COMMENT),FeedbackAnalysis.Grounding.FEEDBACK_ONLY,null,null,
                com.tianmu.agent.feedback.FeedbackCompression.RERANK_VERSION);
        var job=jobs.create(new com.tianmu.agent.feedback.FeedbackJobStore.Job(UUID.randomUUID(),run.id,owner,request,FeedbackAnalysis.Phase.QUEUED,
                now,now.plusSeconds(120),20000,3,0,0,"fixture","hash",null,null,null,null,0,0));
        var ledger=new MysqlFeedbackPreparationStore(source,mapper,repository::verifyReady);
        var step=com.tianmu.agent.feedback.FeedbackPreparationStore.Step.MATERIALS;
        ledger.request(job.id(),step);
        var old=ledger.claim(job.id(),step,now,Duration.ofSeconds(30));
        var blob=new FeedbackAnalysis.Blob("fb_"+"1".repeat(32)+".json",2,"0".repeat(64));
        assertTrue(ledger.reserveRerank(old,"PLAN",blob));
        assertTrue(ledger.reserveRerank(old,"B1",null));
        db.update("UPDATE agent_feedback_preparation SET lease_until=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE job_id=?",
                job.id().toString());
        var rebuilt=new MysqlFeedbackPreparationStore(source,mapper,repository::verifyReady);
        var replacement=rebuilt.claim(job.id(),step,Instant.now(),Duration.ofSeconds(30));
        assertEquals(blob,rebuilt.rerankSlot(job.id(),"PLAN").result());
        assertFalse(rebuilt.reserveRerank(replacement,"B1",null));
        assertThrows(AgentException.class,()->ledger.completeRerank(old,"B1",blob));
        assertTrue(rebuilt.reserveRerank(replacement,"B2",null));
        rebuilt.completeRerank(replacement,"B2",blob);
        assertEquals(blob,ledger.rerankSlot(job.id(),"B2").result());
        var snapshot=new FeedbackAnalysis.Snapshot("feedback-snapshot-v1",now,new FeedbackAnalysis.Counts(0,0,0,0,0),List.of(),"0".repeat(64));
        assertTrue(jobs.initialize(job.id(),job.version(),snapshot,null,List.of(blob)));
        var original=jobs.claim(job.id(),Instant.now(),Duration.ofSeconds(30));
        jobs.reserve(job.id(),original.id(),original.fence(),8192);
        db.update("UPDATE agent_feedback_work SET lease_until=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE job_id=?",job.id().toString());
        var reclaimed=jobs.claim(job.id(),Instant.now(),Duration.ofSeconds(30));
        assertFalse(jobs.transitionClaim(original,FeedbackAnalysis.Phase.WAITING_AUTH,null));
        assertEquals("MODEL_DISPATCH_ALREADY_RESERVED",assertThrows(AgentException.class,
                ()->jobs.reserve(job.id(),reclaimed.id(),reclaimed.fence(),8192)).code());
        assertEquals(1,jobs.get(job.id()).modelCalls());
    }
    @Test void confirmationReservesAgainOnlyAfterARecordedRetry(){
        var run=create("定题补试");
        var jobs=new MysqlFeedbackJobStore(source,mapper,repository::verifyReady);
        var now=Instant.now();
        var today=LocalDate.now();
        var request=new FeedbackAnalysis.Request(new DanmakuTypes.Query(1001,today.minusDays(1).atStartOfDay(),today.atStartOfDay()),
                Set.of(FeedbackAnalysis.Source.COMMENT),FeedbackAnalysis.Grounding.FEEDBACK_ONLY,null,null,
                com.tianmu.agent.feedback.FeedbackCompression.RERANK_VERSION);
        var job=jobs.create(new com.tianmu.agent.feedback.FeedbackJobStore.Job(UUID.randomUUID(),run.id,owner,request,
                FeedbackAnalysis.Phase.QUEUED,now,now.plusSeconds(120),30000,4,0,0,"fixture","hash",null,null,null,null,0,0));
        var input=new FeedbackAnalysis.Blob("fb_"+"2".repeat(32)+".json",2,"0".repeat(64));
        var snapshot=new FeedbackAnalysis.Snapshot("feedback-snapshot-v1",now,new FeedbackAnalysis.Counts(0,0,0,0,0),List.of(),"0".repeat(64));
        assertTrue(jobs.initialize(job.id(),job.version(),snapshot,null,List.of(input)));
        var first=jobs.claim(job.id(),Instant.now(),Duration.ofSeconds(30));
        jobs.reserve(job.id(),first.id(),first.fence(),8192);
        assertTrue(jobs.retry(first,"MODEL_CALL_TIMEOUT",now,2,input));
        var second=jobs.claim(job.id(),Instant.now(),Duration.ofSeconds(30));
        assertEquals(2,second.attempts());
        jobs.reserve(job.id(),second.id(),second.fence(),8192);
        assertFalse(jobs.retry(second,"MODEL_CALL_TIMEOUT",now,2));
        assertNull(jobs.claim(job.id(),Instant.now(),Duration.ofSeconds(30)));
        assertEquals(2,jobs.get(job.id()).modelCalls());
    }
    @Test void lookupAndSavedReportProvenanceSurviveReload(){
        var run=create("historical video report");run.start();
        String id="ev_"+UUID.randomUUID();
        var video=new VideoContent.Facts("video-content-v1",1001,"fixture",0,10000,"历史摘要",List.of(),"","SAMPLED_FRAMES",List.of(1000L),"fixture",Instant.parse("2026-10-01T00:00:00Z"));
        run.execution().evidence().put(new Evidence(id,run.id,owner,null,null,video));
        var artifact=repository.saveReport(run.id,owner,id,"<html>fixture</html>".getBytes());
        run.succeed(new Answer("已保存",List.of(id)));
        assertEquals(id,repository.describeReport(run.id,owner,artifact.artifactId()).evidenceId());
        var reader=new com.tianmu.agent.application.HistoricalReportReader(repository,repository,null);
        assertEquals("历史摘要",((Map<?,?>)reader.read(reader.source(run.id,artifact.artifactId(),owner,null),artifact.artifactId(),"summary",0,10).get("content")).get("summary"));
        db.update("UPDATE agent_artifact SET source_evidence_id=NULL WHERE artifact_id=?",artifact.artifactId());
        assertEquals("LEGACY_SINGLE_FINAL_EVIDENCE",repository.describeReport(run.id,owner,artifact.artifactId()).provenance());
        assertThrows(AgentException.class,()->reader.source(run.id,artifact.artifactId(),new AccessScope(owner.tenantId(),owner.userId(),Set.of(1002L)),null));
        var current=create("lookup roundtrip");current.start();String lookupId="ev_"+UUID.randomUUID();
        var facts=new LookupFacts("resource-lookup-v1","read_report",Map.of("source_run_id",run.id.toString(),"artifact_id",artifact.artifactId()),Set.of(1001L),Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        current.execution().evidence().put(new Evidence(lookupId,current.id,owner,null,null,null,null,null,null,facts));
        assertEquals(facts,repository.load(current.id,owner).execution().evidence().get(lookupId).lookup());current.cancel();
    }
    @Test void feedbackEvidenceRoundTripsInMysqlAndAllowsTheWaitingRunToResume(){
        var run=create("反馈报告");run.start();run.configureBudget(LoopPolicy.defaults());
        var request=new FeedbackAnalysis.Request(new DanmakuTypes.Query(1001,LocalDate.now().minusDays(1).atStartOfDay(),LocalDate.now().atStartOfDay()),Set.of(FeedbackAnalysis.Source.COMMENT),FeedbackAnalysis.Grounding.FEEDBACK_ONLY,null,null,"feedback-analysis-v1");
        var op=new PendingOperation(UUID.randomUUID(),"feedback-analysis",run.deadline());
        run.execution().observe(new ToolCall("analyze_feedback",Map.of()),new ToolResult("analyze_feedback",Map.of("status","PENDING"),null,null,op));run.waitFor(op);
        var binding=new FeedbackAnalysis.Binding(op.id(),request,new FeedbackAnalysis.Counts(2,0,0,0,2),Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS),"0".repeat(64),"fixture","fixture");
        String id="ev_"+UUID.randomUUID();run.execution().evidence().put(new Evidence(id,run.id,owner,null,null,null,null,null,binding));
        var loaded=repository.load(run.id,owner);assertEquals(binding,loaded.execution().evidence().get(id).feedback());
        assertEquals(binding,loaded.execution().evidence().snapshot().get(id).feedback());
        assertTrue(run.completeOperation(op,new ToolResult("analyze_feedback",Map.of("status","READY"),id)));
        assertEquals(Status.RUNNING,repository.load(run.id,owner).snapshot().status());run.cancel();
    }
    @Test void pendingOperationSurvivesWriterRestartWithPairedCallAndBudget() {
        var run=create("后台反馈分析");run.start();
        run.configureBudget(LoopPolicy.defaults());
        var op=new PendingOperation(UUID.randomUUID(),"feedback-analysis",run.deadline());
        run.execution().activateSkill("audience-report");
        run.execution().observe(new ToolCall("analyze_feedback",Map.of(),"it-provider-call"),new ToolResult("analyze_feedback",Map.of("status","PENDING"),null,null,op));
        ModelBudget.execute(run.callControl(),"fixture",false,()->mapper.createObjectNode());
        run.waitFor(op);var budget=run.modelBudget().snapshot();repository.close();
        repository=new MysqlRunRepository(source,mapper,cache,new FileObjectStore(directory),Duration.ofSeconds(30),16);
        var recovered=repository.recoverWaiting().stream().filter(r->r.id.equals(run.id)).findFirst().orElseThrow();
        assertEquals(Status.WAITING_OPERATION,recovered.snapshot().status());assertEquals(budget,recovered.modelBudget().snapshot());assertTrue(budget.charged()>0);
        assertEquals("it-provider-call",recovered.execution().exchanges().get(0).call().providerCallId());
        assertTrue(recovered.completeOperation(op,new ToolResult("analyze_feedback",Map.of("status","READY"),"ev_it")));
        assertEquals(Status.RUNNING,repository.load(run.id,owner).snapshot().status());recovered.cancel();
    }
    @Test void feedbackSqlFencesLateResultsAndKeepsUnknownSpendingAcrossClaims() {
        var run=create("反馈任务");var store=new MysqlFeedbackJobStore(source,mapper,repository::verifyReady);
        var now=Instant.now();var request=new FeedbackAnalysis.Request(new DanmakuTypes.Query(1001,LocalDate.now().minusDays(1).atStartOfDay(),LocalDate.now().atStartOfDay()),Set.of(FeedbackAnalysis.Source.COMMENT),FeedbackAnalysis.Grounding.FEEDBACK_ONLY,null,null,"feedback-analysis-v1");
        var j=store.create(new com.tianmu.agent.feedback.FeedbackJobStore.Job(UUID.randomUUID(),run.id,owner,request,FeedbackAnalysis.Phase.QUEUED,now,now.plusSeconds(120),20000,3,0,0,"fixture","hash",null,null,null,null,0,0));
        var blob=new FeedbackAnalysis.Blob("fb_"+UUID.randomUUID().toString().replace("-","")+".json",2,"0".repeat(64));
        assertTrue(store.initialize(j.id(),j.version(),new FeedbackAnalysis.Snapshot("feedback-snapshot-v1",now,new FeedbackAnalysis.Counts(1,0,0,0,1),List.of(blob),"0".repeat(64)),null,List.of(blob)));
        db.update("UPDATE agent_feedback_work SET available_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 10 SECOND) WHERE job_id=?",j.id().toString());
        assertNull(store.claim(j.id(),Instant.now().plusSeconds(30),Duration.ofSeconds(30)),"Host clock cannot bypass database retry time");
        db.update("UPDATE agent_feedback_work SET available_at=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE job_id=?",j.id().toString());
        var first=store.claim(j.id(),Instant.now(),Duration.ofSeconds(30));assertNotNull(first);store.reserve(j.id(),first.id(),first.fence(),8192);
        assertThrows(AgentException.class,()->store.reserve(j.id(),first.id(),first.fence(),8192));
        db.update("UPDATE agent_feedback_work SET lease_until=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE work_id=?",first.id().toString());
        var second=store.claim(j.id(),Instant.now(),Duration.ofSeconds(30));assertTrue(second.fence()>first.fence());assertFalse(store.complete(first,blob));
        store.reserve(j.id(),second.id(),second.fence(),8192);assertEquals(16384,store.get(j.id()).chargedTokens());
        store.settle(j.id(),second.id(),second.fence(),100,20);assertEquals(8312,store.get(j.id()).chargedTokens());store.settle(j.id(),second.id(),second.fence(),100,20);assertEquals(8312,store.get(j.id()).chargedTokens());
        var correction=new FeedbackAnalysis.Blob("fb_"+UUID.randomUUID().toString().replace("-","")+".json",2,"1".repeat(64));
        assertFalse(store.retry(first,"INVALID_ANALYSIS",Instant.now().minusSeconds(1),3,correction));
        assertEquals(blob,store.work(second.id()).input(),"A stale worker cannot overwrite correction input");
        assertTrue(store.retry(second,"INVALID_ANALYSIS",Instant.now().minusSeconds(1),3,correction));
        var third=store.claim(j.id(),Instant.now(),Duration.ofSeconds(30));assertEquals(correction,third.input());
        store.cancel(j.id());assertFalse(store.complete(third,blob));
        var index=new MysqlFeedbackObjectIndex(source,repository::verifyReady);var objects=new com.tianmu.agent.feedback.FeedbackObjects(new FileObjectStore(directory),mapper,index);
        var real=objects.put(j.id(),Map.of("private","fixture"));assertTrue(java.nio.file.Files.exists(directory.resolve(real.key())));
        run.cancel();repository.deleteSession(run.sessionId,owner);repository.garbageCollect();objects.collectExpired();
        assertFalse(java.nio.file.Files.exists(directory.resolve(real.key())));assertNull(store.get(j.id()));
    }
    @Test void feedbackObservationRangesAreOrderedBoundedAndJobScoped(){
        var run=create("分页反馈");var store=new MysqlFeedbackJobStore(source,mapper,repository::verifyReady);
        var now=Instant.now();var request=new FeedbackAnalysis.Request(new DanmakuTypes.Query(1001,LocalDate.now().minusDays(1).atStartOfDay(),LocalDate.now().atStartOfDay()),Set.of(FeedbackAnalysis.Source.COMMENT),FeedbackAnalysis.Grounding.FEEDBACK_ONLY,null,null,"feedback-analysis-v1");
        var job=store.create(new com.tianmu.agent.feedback.FeedbackJobStore.Job(UUID.randomUUID(),run.id,owner,request,FeedbackAnalysis.Phase.QUEUED,now,now.plusSeconds(120),20000,3,0,0,"fixture","hash",null,null,null,null,0,0));
        var blob=new FeedbackAnalysis.Blob("fb_"+UUID.randomUUID().toString().replace("-","")+".json",2,"0".repeat(64));
        assertTrue(store.initialize(job.id(),job.version(),new FeedbackAnalysis.Snapshot("feedback-snapshot-v1",now,new FeedbackAnalysis.Counts(3,0,0,0,3),List.of(blob),"0".repeat(64)),null,List.of(blob,blob,blob)));
        for(int i=0;i<3;i++)assertTrue(store.complete(store.claim(job.id(),Instant.now(),Duration.ofSeconds(30)),blob));
        assertEquals(List.of(1,2),store.completedRange(job.id(),0,1,2).stream().map(com.tianmu.agent.feedback.FeedbackJobStore.Work::ordinal).toList());
        assertEquals(1,store.completedRange(job.id(),0,1,1).size());
        assertTrue(store.completedRange(job.id(),0,3,1).isEmpty());
        assertTrue(store.completedRange(job.id(),1,0,3).isEmpty());
        assertTrue(store.completedRange(UUID.randomUUID(),0,0,3).isEmpty());
        db.update("UPDATE agent_feedback_work SET state='PENDING' WHERE job_id=? AND ordinal_no=1",job.id().toString());
        assertEquals(List.of(2),store.completedRange(job.id(),0,1,2).stream().map(com.tianmu.agent.feedback.FeedbackJobStore.Work::ordinal).toList());
    }
    @TempDir Path directory;
    HikariDataSource source; MysqlRunRepository repository; RedisMemoryCache cache; JdbcTemplate db;
    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    AccessScope owner; final List<UUID> sessions = new ArrayList<>();
    @BeforeEach void open() {
        String url = System.getenv("AGENT_JDBC_URL"); assertTrue(url.matches("jdbc:mysql://[^/]+/[^?]*_it(?:\\?.*)?"), "Integration requires a dedicated _it database");
        HikariConfig config = new HikariConfig(); config.setJdbcUrl(url); config.setUsername(System.getenv("AGENT_DB_USER"));
        config.setPassword(System.getenv("AGENT_DB_PASSWORD")); config.setMaximumPoolSize(5); config.setConnectionInitSql("SET time_zone = '+00:00'");
        source = new HikariDataSource(config); db = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        cache = new RedisMemoryCache(mapper, true, System.getenv("AGENT_REDIS_HOST"), Integer.parseInt(System.getenv("AGENT_REDIS_PORT")), "");
        repository = new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofSeconds(30), 16);
        owner = new AccessScope("it_" + UUID.randomUUID().toString().substring(0, 8), "alice", Set.of(1001L, 1002L));
    }
    @AfterEach void close() {
        if (repository != null) {
            for (UUID session : sessions) { try { repository.deleteSession(session, owner); } catch (Exception ignored) {} }
            repository.garbageCollect(); repository.close();
        }
        if (cache != null) cache.close(); if (source != null) source.close();
    }
    RunState create(String query) { RunState run = repository.create(query, owner, null, UUID.randomUUID().toString(), null).run(); sessions.add(run.sessionId); return run; }
    @Test void userOnlyQuoteSurvivesRunReloadWithoutEnteringStoredConversationHistory(){
        var run=create("翻出上一份报告里的原话");
        run.start();
        String quote="只在已授权运行结果中显示的留言原话";
        var answer=new Answer(quote,List.of(),List.of(),true);
        assertTrue(run.succeed(run.reserveFinalResponse(),answer,StopReason.TOOL_DELIVERY));
        repository.close();
        repository=new MysqlRunRepository(source,mapper,cache,new FileObjectStore(directory),Duration.ofSeconds(30),16);
        assertEquals(answer,repository.load(run.id,owner).snapshot().answer());
        var messages=repository.messages(run.sessionId,owner,Long.MAX_VALUE);
        assertEquals(List.of(answer.modelText()),messages.stream().filter(m->m.role().equals("assistant"))
                .map(MemoryTypes.Message::text).toList());
        assertFalse(db.queryForList("SELECT content FROM agent_message WHERE run_id=?",String.class,run.id.toString())
                .stream().anyMatch(content->content.contains(quote)));
    }
    @Test void historySearchAndPagingTraverseDatabaseWindowsWithoutIncludingTheActiveTurn() {
        var first=create("needle-first");faq(first);
        for(int i=1;i<=26;i++) {
            var older=repository.create(i==14?"needle-middle":"filler-"+i,owner,first.sessionId,UUID.randomUUID().toString(),null).run();faq(older);
        }
        var current=repository.create("needle-current",owner,first.sessionId,UUID.randomUUID().toString(),null).run();
        var service=new com.tianmu.agent.application.HistoryQueryService(repository,current.sessionId,owner,current.turnSeq);
        var recent=service.read(Long.MAX_VALUE,1,"needle");
        assertEquals(5L,recent.get("next_before"));assertEquals(true,recent.get("more_available"));
        assertTrue(recent.toString().contains("needle-middle"));assertFalse(recent.toString().contains("needle-current"));
        var oldest=service.read(5,1,"needle");assertTrue(oldest.toString().contains("needle-first"));assertEquals(false,oldest.get("more_available"));
        var seen=new ArrayList<Long>();long cursor=Long.MAX_VALUE;
        for(int page=0;page<12;page++) {
            var result=service.read(cursor,7,"");
            for(var raw:(List<?>)result.get("messages"))seen.add(((Number)((Map<?,?>)raw).get("sequence")).longValue());
            long next=((Number)result.get("next_before")).longValue();assertTrue(next<cursor);
            if(!Boolean.TRUE.equals(result.get("more_available")))break;cursor=next;
        }
        assertEquals(54,seen.size());assertEquals(54,new HashSet<>(seen).size());
        assertEquals(java.util.stream.LongStream.rangeClosed(1,54).boxed().toList(),seen.stream().sorted().toList());current.cancel();
    }
    @Test void historyQueryRedactsBeforeSearchAndRejectsForeignSessionsAndExpiredTurns() {
        var first=create("公开历史问题");faq(first);
        var narrow=new AccessScope(owner.tenantId(),owner.userId(),Set.of(1002L));
        var current=repository.create("current",narrow,first.sessionId,null,null).run();
        var service=new com.tianmu.agent.application.HistoryQueryService(repository,current.sessionId,narrow,current.turnSeq);
        assertTrue(((List<?>)service.read(Long.MAX_VALUE,4,"approved").get("messages")).isEmpty());
        assertTrue(service.read(Long.MAX_VALUE,4,"").toString().contains("已隐藏"));
        assertFalse(service.read(Long.MAX_VALUE,4,"").toString().contains("approved"));
        for(var foreign:List.of(new AccessScope(owner.tenantId(),"bob",owner.videoIds()),new AccessScope("other-"+owner.tenantId(),owner.userId(),owner.videoIds())))
            assertEquals("SESSION_NOT_FOUND",assertThrows(AgentException.class,()->new com.tianmu.agent.application.HistoryQueryService(repository,current.sessionId,foreign,current.turnSeq).read(Long.MAX_VALUE,4,"")).code());
        var sibling=create("sibling-only-history");faq(sibling);
        assertTrue(((List<?>)service.read(Long.MAX_VALUE,4,"sibling-only-history").get("messages")).isEmpty());
        db.update("UPDATE agent_run SET data_expires_at=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE run_id=?",first.id.toString());
        assertTrue(((List<?>)new com.tianmu.agent.application.HistoryQueryService(repository,current.sessionId,owner,current.turnSeq).read(Long.MAX_VALUE,4,"").get("messages")).isEmpty());
        current.cancel();
    }
    @Test void historicalReportCheckpointRemainsReadableAfterReloadAndRequiresOwnership() {
        var run=create("report checkpoint");run.start();
        var q=new DanmakuTypes.Query(1001,run.businessDate.minusDays(1).atStartOfDay(),run.businessDate.atStartOfDay());
        var groups=List.of(new AudienceData.TextGroup("1","问题一",1,500L,false),new AudienceData.TextGroup("2","问题二",1,500L,false));
        var bins=java.util.stream.IntStream.range(0,12).mapToObj(i->new DanmakuTypes.Bucket(i,i==0?2:0)).toList();
        var data=new DanmakuTypes.Dataset(q,2,1,bins,List.of(),Instant.now(),"fixture",false,
                new AudienceData.Overview(List.of(),List.of(new AudienceData.Position(0,1000,2)),0,groups,2,2));
        String id="ev_"+UUID.randomUUID();run.execution().evidence().put(new Evidence(id,run.id,owner,null,data));
        var topic=new AudienceData.Topic("T1","讨论","原文","",List.of("1"),1,"",List.of());
        var first=new DanmakuClassification(1,List.of(topic),null,false);
        run.execution().evidence().put(new Evidence("ev_"+UUID.randomUUID(),run.id,owner,null,null,null,null,new ReportCheckpoint("audience-report-checkpoint-v1",id,first)));
        var loaded=repository.load(run.id,owner);
        assertEquals(first,loaded.execution().evidence().snapshot().values().stream().filter(e->e.reportCheckpoint()!=null).findFirst().orElseThrow().reportCheckpoint().classification());
        assertEquals(1,loaded.execution().evidence().snapshot().values().stream().filter(e->e.reportCheckpoint()!=null).count());
        assertEquals("RUN_NOT_FOUND",assertThrows(AgentException.class,()->repository.load(run.id,new AccessScope(owner.tenantId(),"bob",owner.videoIds()))).code());
        run.cancel();
    }
    @Test void conversationFocusForeignKeyColumnsMatchSessionCollations(){
        for(String column:List.of("tenant_id","owner_user_id","session_id")){
            String sessionCollation=db.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_session' AND COLUMN_NAME=?",String.class,column);
            String focusCollation=db.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_conversation_focus' AND COLUMN_NAME=?",String.class,column);
            assertNotNull(sessionCollation);assertEquals(sessionCollation,focusCollation,column);
        }
    }
    void faq(RunState run) {
        run.start(); run.prepared(new Result(Route.FAQ, new PreparedRequest(run.message, run.query(), Emotion.UNKNOWN, Set.of()), new FaqAnswer("fixture", "1", "approved"), null));
        assertTrue(run.succeed(run.reserveFinalResponse(), new Answer("approved", List.of()), StopReason.FAQ_ANSWER));
    }
    @Test void pageAndConversationFocusSurviveReloadWithoutMixingUserTextWithMetadata() {
        var page=new RequestContext("1001","author supplied title",1500L);
        var run=repository.create("下一个视频给我一点灵感",owner,null,UUID.randomUUID().toString(),null,page).run();sessions.add(run.sessionId);
        var focus=new MemoryTypes.Focus(run.message,run.id,"1001");repository.focus(run,focus);faq(run);
        var loaded=repository.load(run.id,owner);assertEquals(page,loaded.pageContext());assertEquals(run.message,loaded.query());
        var next=repository.create("就是现在的视频",owner,run.sessionId,UUID.randomUUID().toString(),null,page).run();
        assertEquals(focus,repository.memory(next).focus());
        repository.focus(next,new MemoryTypes.Focus("新目标",next.id,"1001"));
        repository.focus(run,focus);
        assertEquals(2L,db.queryForObject("SELECT turn_seq FROM agent_conversation_focus WHERE tenant_id=? AND session_id=?",Long.class,owner.tenantId(),run.sessionId.toString()));
        faq(next);
    }
    @Test void creatorConfirmationHasOneWriterAcrossRestartAndLostResponse() throws Exception {
        var run = create("creator confirmation");
        var actions = new MysqlCompanionActions(source);
        var goal = new MysqlCompanionSchedule.Goal(UUID.randomUUID(),1,1001,owner.tenantId(),owner.userId());
        var request = UUID.randomUUID();
        var finding = UUID.randomUUID();
        actions.reserve(goal,finding,"COMMENT",request,null,run.sessionId);
        assertTrue(actions.recent(goal,finding).isEmpty());
        actions.link(goal,request,run.id);
        assertTrue(actions.recent(goal,UUID.randomUUID()).isEmpty());
        assertTrue(actions.recent(new MysqlCompanionSchedule.Goal(goal.id(),1,1001,goal.tenant(),"other"),finding).isEmpty());
        var store = new MysqlCreatorDraftStore(source,mapper);
        var draft = new CreatorDraft(run.id,owner.tenantId(),owner.userId(),"1001","COMMENT","DRAFT",
                List.of(new CreatorDraft.Item("123","draft",null)));
        store.create(draft);
        assertEquals("DRAFT",actions.recent(goal,finding).get(0).draftState());
        var edited = List.of(new CreatorDraft.Item("123","confirmed",null));
        var frozen = draft.with("PUBLISHING",edited);
        var port = mock(CreatorPublicationPort.class);
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("port",port);
        var provider = beans.getBeanProvider(CreatorPublicationPort.class);
        var first = new CreatorPublicationService(store,provider);
        var second = new CreatorPublicationService(new MysqlCreatorDraftStore(source,mapper),provider);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            assertTrue(release.await(10,java.util.concurrent.TimeUnit.SECONDS));
            throw new AgentException("BUSINESS_TIMEOUT","lost response");
        }).when(port).publish(frozen,owner);
        var writer = java.util.concurrent.CompletableFuture.runAsync(() ->
                assertThrows(AgentException.class,()->first.confirm(run.id,"1001",0L,edited,owner)));
        try {
            assertTrue(started.await(10,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(frozen,second.confirm(run.id,"1001",0L,edited,owner));
        } finally { release.countDown(); }
        writer.get();
        assertEquals(frozen,second.status(run.id,owner));
        assertEquals("PUBLISHING",actions.recent(goal,finding).get(0).draftState());
        assertThrows(AgentException.class,()->second.confirm(run.id,"1001",0L,draft.items(),owner));
        when(port.published(frozen,owner)).thenReturn(true);
        assertEquals("PUBLISHED",second.status(run.id,owner).state());
        assertEquals("PUBLISHED",first.confirm(run.id,"1001",0L,edited,owner).state());
        verify(port,times(1)).publish(any(),any());
        var renewed = new MysqlCompanionSchedule.Goal(goal.id(),2,1001,goal.tenant(),goal.user());
        assertEquals(1,actions.recent(renewed,finding).size());
        assertEquals("PUBLISHED",actions.recent(renewed,finding).get(0).draftState());
        faq(run);
        repository.deleteSession(run.sessionId,owner);
        assertTrue(actions.recent(goal,finding).isEmpty());
    }

    @Test void creatorDraftCasSurvivesReloadAndSessionDeletionRemovesIt() {
        var run = create("creator draft");
        var store = new MysqlCreatorDraftStore(source,mapper);
        var draft = new com.tianmu.agent.interaction.CreatorDraft(run.id,owner.tenantId(),owner.userId(),"1001","COMMENT","DRAFT",
                List.of(new com.tianmu.agent.interaction.CreatorDraft.Item("123","作者留言",null)));
        store.create(draft);
        assertEquals(draft,new MysqlCreatorDraftStore(source,mapper).get(run.id));
        var frozen = draft.with("PUBLISHING",draft.items());
        assertTrue(store.replace(draft,frozen)); assertFalse(store.replace(draft,frozen));
        assertEquals(frozen,store.get(run.id));
        faq(run); repository.deleteSession(run.sessionId,owner); repository.garbageCollect();
        assertNull(store.get(run.id));
    }
    @Test void frozenAnalysisFocusAndVideoOnlyArtifactSurviveDurableReload() {
        var run=create("生成视频1001的视频内容报告，只看视频内容");run.start();
        run.prepared(new Result(Route.HARNESS,new PreparedRequest(run.message,run.query(),Emotion.UNKNOWN,Set.of()),null,null));
        run.task(new com.tianmu.agent.application.TaskAssembler(new com.tianmu.agent.skill.SkillCatalog(),new com.tianmu.agent.prompt.PromptCatalog(),new com.tianmu.agent.tool.ToolCatalog()).assemble(run));
        var specification=run.task().specification();
        repository.focus(run,new MemoryTypes.Focus(run.message,run.id,"1001",specification));
        var facts=new VideoContent.Facts("video-content-v1",1001,"fixture",0,1000,"画面",List.of(new VideoContent.Moment(500,"场景")),"","SAMPLED_FRAMES",List.of(500L),"fixture",Instant.now());
        var evidence=new com.tianmu.agent.application.BusinessEvidencePolicy().registerVideoEvidence(run,facts);
        byte[] html="<!doctype html><html>video-only</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var ref=new com.tianmu.agent.application.ReportArtifacts(repository).save(run,evidence.id(),html);
        assertTrue(run.execution().hasReport(evidence.id()));
        assertTrue(run.succeed(run.reserveFinalResponse(),new Answer("report",List.of(evidence.id())),StopReason.TOOL_DELIVERY));
        var loaded=repository.load(run.id,owner);
        assertEquals(specification.analysis(),loaded.task().specification().analysis());
        assertEquals(specification.typed(),loaded.task().specification().typed());
        assertArrayEquals(html,repository.report(run.id,owner,ref.artifactId()));
        var next=repository.create("再加上评论",owner,run.sessionId,UUID.randomUUID().toString(),null,new RequestContext("1001")).run();
        var focus=repository.memory(next).focus();assertNotNull(focus.task());
        assertEquals(specification.analysis(),focus.task().analysis());assertEquals(specification.typed(),focus.task().typed());
        next.cancel();
    }
    @Test void retryIsIdempotentAndOwnershipIsCheckedOnRead() {
        String key = UUID.randomUUID().toString(); var first = repository.create("question", owner, null, key, null); sessions.add(first.run().sessionId);
        assertTrue(first.fresh()); assertEquals(first.run().id, repository.create("question", owner, null, key, null).run().id);
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(AgentException.class, () -> repository.create("different", owner, null, key, null)).code());
        assertEquals("RUN_NOT_FOUND", assertThrows(AgentException.class, () -> repository.load(first.run().id, new AccessScope(owner.tenantId(), "bob", owner.videoIds()))).code());
        faq(first.run()); assertEquals(Status.SUCCEEDED, repository.load(first.run().id, owner).snapshot().status());
    }
    @Test void actualSqlFailureRollsBackMessageEventsAuditAndTerminalState() {
        RunState run = create("rollback"); run.start(); String trigger = "it_done_" + UUID.randomUUID().toString().replace("-", "");
        db.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON agent_run_event FOR EACH ROW BEGIN IF NEW.run_id='" + run.id + "' AND NEW.event_type='DONE' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='integration terminal fault'; END IF; END");
        try {
            assertEquals("STORAGE_UNAVAILABLE", assertThrows(AgentException.class, () -> run.succeed(new Answer("candidate", List.of()))).code());
            assertEquals(Status.RUNNING, run.snapshot().status()); assertEquals(Status.RUNNING, repository.load(run.id, owner).snapshot().status());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_message WHERE run_id=? AND role='ASSISTANT'", Integer.class, run.id.toString()));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type IN ('ANSWER','DONE')", Integer.class, run.id.toString()));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_audit_event WHERE run_id=? AND action='RUN_COMMITTED'", Integer.class, run.id.toString()));
        } finally { db.execute("DROP TRIGGER " + trigger); }
        run.cancel(); assertEquals(Status.CANCELLED, repository.load(run.id, owner).snapshot().status());
    }
    String rejectDone(RunState run) {
        String trigger = "it_done_" + UUID.randomUUID().toString().replace("-", "");
        db.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON agent_run_event FOR EACH ROW BEGIN IF NEW.run_id='" + run.id + "' AND NEW.event_type='DONE' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='integration terminal fault'; END IF; END");
        return trigger;
    }
    void maintainUntil(RunService service, java.util.function.BooleanSupplier completed) throws Exception {
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!completed.getAsBoolean() && System.nanoTime() < until) { service.maintain(); Thread.sleep(25); }
        assertTrue(completed.getAsBoolean(), "Storage recovery must converge without another client request");
    }
    @Test void maintenanceRetriesOnlyTerminalTransactionAfterSqlOutageCrossesDeadline() throws Exception {
        repository.close();
        repository = new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofMillis(600), 16);
        var orchestrator = mock(RequestOrchestrator.class);
        var service = new RunService(orchestrator, mock(RuntimeHarness.class), repository);
        var failed = new java.util.concurrent.CountDownLatch(1);
        var trigger = new java.util.concurrent.atomic.AtomicReference<String>();
        try (var control = new LoopControl(LoopPolicy.defaults())) {
            doAnswer(invocation -> {
                RunState run = invocation.getArgument(0);
                try {
                    run.start(); run.modelCallStarted(); control.arm(run);
                    trigger.set(rejectDone(run)); run.fail("MODEL_ERROR");
                } catch (AgentException expected) { assertEquals("STORAGE_UNAVAILABLE", expected.code()); }
                finally { failed.countDown(); }
                return null;
            }).when(orchestrator).execute(any());
            RunState run = service.create("recovery", owner); sessions.add(run.sessionId);
            assertTrue(failed.await(3, java.util.concurrent.TimeUnit.SECONDS)); assertNotNull(trigger.get());
            Thread.sleep(Math.max(1, Duration.between(Instant.now(), run.deadline()).toMillis() + 100));
            assertEquals(Status.RUNNING, repository.load(run.id, owner).snapshot().status());
            assertEquals(1, service.pendingTerminals());
            assertEquals(StopReason.ERROR, run.cancellation().reason());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type='DONE'", Integer.class, run.id.toString()));
            db.execute("DROP TRIGGER " + trigger.getAndSet(null));
            maintainUntil(service, () -> AgentTypes.terminal(run.snapshot().status()));
            assertEquals(Status.FAILED, repository.load(run.id, owner).snapshot().status());
            assertEquals("MODEL_ERROR", run.snapshot().errorCode()); assertEquals(1, run.snapshot().modelCalls());
            assertEquals(0, service.pendingTerminals()); verify(orchestrator, times(1)).execute(run);
            service.maintain();
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type='DONE'", Integer.class, run.id.toString()));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_audit_event WHERE run_id=? AND action='RUN_COMMITTED'", Integer.class, run.id.toString()));
        } finally {
            if (trigger.get() != null) db.execute("DROP TRIGGER " + trigger.get());
            service.shutdown();
        }
    }
    @Test void mysqlRowLockOnOneTerminationDoesNotDelayAnotherWatchdogOrPublishAnEarlyDone() throws Exception {
        repository.close();
        repository = new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofSeconds(1), 16);
        RunState first = create("locked termination"), second = create("independent termination"); first.start(); second.start();
        var firstStopped = new java.util.concurrent.CountDownLatch(1); var firstEnded = new java.util.concurrent.CountDownLatch(1);
        var secondEnded = new java.util.concurrent.CountDownLatch(1);
        first.cancellation().onCancel(firstStopped::countDown); first.onTerminal(s -> firstEnded.countDown());
        second.onTerminal(s -> secondEnded.countDown());
        try (var lock = source.getConnection(); var control = new LoopControl(LoopPolicy.defaults())) {
            lock.setAutoCommit(false);
            try (var statement = lock.prepareStatement("SELECT run_id FROM agent_run WHERE tenant_id=? AND run_id=? FOR UPDATE")) {
                statement.setString(1, owner.tenantId()); statement.setString(2, first.id.toString());
                try (var rows = statement.executeQuery()) { assertTrue(rows.next()); }
            }
            try {
                control.arm(first); control.arm(second);
                assertTrue(firstStopped.await(2, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(secondEnded.await(2, java.util.concurrent.TimeUnit.SECONDS), "The other run must finish while the first row lock is still held");
                assertEquals(1, firstEnded.getCount());
                assertEquals(Status.RUNNING, repository.load(first.id, owner).snapshot().status());
                assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type='DONE'", Integer.class, first.id.toString()));
                assertEquals(Status.FAILED, repository.load(second.id, owner).snapshot().status());
                assertEquals("DEADLINE_EXCEEDED", second.snapshot().errorCode());
                assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type='DONE'", Integer.class, second.id.toString()));
            } finally { lock.rollback(); }
            assertTrue(firstEnded.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("DEADLINE_EXCEEDED", repository.load(first.id, owner).snapshot().errorCode());
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type='DONE'", Integer.class, first.id.toString()));
        }
    }
    @Test void pendingFailureAdoptsSupersededTerminalWithoutOverwritingNextTurn() {
        RunState old = create("first"); old.start();
        String trigger = rejectDone(old);
        try { assertThrows(AgentException.class, () -> old.fail("MODEL_ERROR")); }
        finally { db.execute("DROP TRIGGER " + trigger); }
        RunState next = repository.create("next", owner, old.sessionId, UUID.randomUUID().toString(), null).run();
        repository.refresh(old); old.reconcileTerminal(old.terminalReconciliationAt());
        assertEquals(Status.CANCELLED, old.snapshot().status());
        assertEquals(StopReason.SUPERSEDED, old.snapshot().stopReason()); assertFalse(old.terminalPending());
        assertEquals(Status.QUEUED, repository.load(next.id, owner).snapshot().status());
        assertEquals(next.id.toString(), db.queryForObject("SELECT current_run_id FROM agent_session WHERE tenant_id=? AND session_id=?", String.class, owner.tenantId(), old.sessionId.toString()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_run_event WHERE run_id=? AND event_type='DONE'", Integer.class, old.id.toString()));
    }
    @Test void pendingFailureCanObserveCommittedCancellationAfterSessionDeletion() {
        RunState run = create("delete pending"); run.start();
        String trigger = rejectDone(run);
        try { assertThrows(AgentException.class, () -> run.fail("MODEL_ERROR")); }
        finally { db.execute("DROP TRIGGER " + trigger); }
        repository.deleteSession(run.sessionId, owner);
        repository.refresh(run);
        assertEquals(Status.CANCELLED, run.snapshot().status()); assertFalse(run.terminalPending());
        assertEquals("SESSION_NOT_FOUND", assertThrows(AgentException.class, () -> repository.load(run.id, owner)).code());
    }
    @Test void purgedPendingRunIsRetiredInsteadOfRetryingForever() throws Exception {
        var service = new RunService(mock(RequestOrchestrator.class), mock(RuntimeHarness.class), repository);
        try {
            RunState run = service.create("purged pending", owner); sessions.add(run.sessionId); run.start();
            String trigger = rejectDone(run);
            try { assertThrows(AgentException.class, () -> run.fail("MODEL_ERROR")); }
            finally { db.execute("DROP TRIGGER " + trigger); }
            repository.deleteSession(run.sessionId, owner); repository.garbageCollect();
            maintainUntil(service, () -> service.pendingTerminals() == 0);
            assertTrue(run.cancellation().cancelled());
            assertEquals(Instant.MAX, run.terminalReconciliationAt());
            assertEquals("RUN_NOT_FOUND", assertThrows(AgentException.class, () -> repository.load(run.id, owner)).code());
        } finally { service.shutdown(); }
    }
    @Test void pageContextAndOriginalWordsSurviveReloadAndIdempotency() {
        String key = "context-" + UUID.randomUUID();
        var page = new RequestContext("1001");
        RunState run = repository.create("昨天有多少条弹幕？", owner, null, key, null, page).run();
        sessions.add(run.sessionId);
        assertEquals("昨天有多少条弹幕？", run.message);
        assertEquals(run.message,run.query());assertEquals("1001",run.pageContext().videoId());
        assertEquals("1001", db.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(request_json,'$.context.videoId')) FROM agent_run WHERE run_id=?", String.class, run.id.toString()));
        faq(run);
        assertFalse(repository.create("昨天有多少条弹幕？", owner, null, key, null, page).fresh());
        assertThrows(AgentException.class, () -> repository.create("昨天有多少条弹幕？", owner, null, key, null, new RequestContext("1002")));
        repository.close(); repository = new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofSeconds(30), 16);
        RunState restored = repository.load(run.id, owner);
        assertEquals(run.message, restored.message);
        assertEquals(run.query(), restored.query());
        assertEquals("1001",restored.pageContext().videoId());
    }
    @Test void evidenceArtifactAndEventReplaySurviveRepositoryReconstruction() throws Exception {
        RunState run = create("metric"); run.start();
        var data = new MetricData(1001L, run.businessDate.minusDays(1), "bullet_count", 128, "v1", "integration-fixture", Instant.now(), "Asia/Shanghai", true, true);
        var evidence = new Evidence("ev_" + UUID.randomUUID(), run.id, owner, data); run.execution().evidence().put(evidence);
        run.succeed(new Answer("128", List.of(evidence.id())));
        assertEquals(1, repository.artifacts(run.id, owner).size());
        String artifact = repository.artifacts(run.id, owner).get(0).get("artifactId").toString();
        assertEquals(128, mapper.readTree(repository.artifact(run.id, artifact, owner)).get("value").asInt());
        repository.close(); repository = new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofSeconds(30), 16);
        RunState restored = repository.load(run.id, owner);
        assertEquals(128, restored.execution().evidence().get(evidence.id()).data().value());
        assertEquals(1, restored.events().after(0).events().stream().filter(e -> e.type().equals("DONE")).count());
        assertEquals(Status.SUCCEEDED, restored.snapshot().status());
    }
    @Test void aNarrowedScopeCannotReuseTheBroaderCachedHistory() {
        RunState original = create("private historical fixture"); faq(original); repository.deliverOutbox();
        var narrow = new AccessScope(owner.tenantId(), owner.userId(), Set.of(1002L));
        RunState next = repository.create("new", narrow, original.sessionId, null, null).run();
        var messages=repository.memory(next).recent();assertEquals(2,messages.size());
        assertEquals("user",messages.get(0).role());assertEquals(original.message,messages.get(0).text());
        assertEquals("assistant",messages.get(1).role());assertEquals("[先前视频结果当前无权限，已隐藏]",messages.get(1).text());
        assertTrue(messages.stream().noneMatch(message->message.text().equals("approved")));
        assertEquals(messages,repository.memory(next).recent());
        assertEquals("FORBIDDEN", assertThrows(AgentException.class, () -> repository.load(original.id, narrow)).code());
        next.cancel();
    }
    @Test void secondWriterIsRejectedAndDeletingSessionRemovesPrivateObjects() throws Exception {
        assertThrows(IllegalStateException.class, () -> new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofSeconds(30), 16));
        RunState run = create("delete"); run.start();
        String id = "ev_" + UUID.randomUUID();
        run.execution().evidence().put(new Evidence(id, run.id, owner, new MetricData(1001L, run.businessDate.minusDays(1), "bullet_count", 1, "v1", "fixture", Instant.now(), "Asia/Shanghai", true, true)));
        run.succeed(new Answer("1", List.of(id)));
        try (var files = java.nio.file.Files.list(directory)) { assertEquals(1, files.count()); }
        repository.deleteSession(run.sessionId, owner);
        assertEquals("SESSION_NOT_FOUND", assertThrows(AgentException.class, () -> repository.load(run.id, owner)).code());
        repository.garbageCollect(); assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_run WHERE run_id=?", Integer.class, run.id.toString()));
        try (var files = java.nio.file.Files.list(directory)) { assertEquals(0, files.count()); }
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM agent_audit_event WHERE tenant_id=? AND session_id=? AND action='SESSION_DELETE_REQUESTED'", Integer.class, owner.tenantId(), run.sessionId.toString()));
    }
    @Test void liveEvidenceAndHtmlReportSurviveReloadAndAreDeletedWithSession() throws Exception {
        RunState run=create("live report"); run.start();
        var q=new com.tianmu.agent.core.DanmakuTypes.Query(1001,run.businessDate.minusDays(1).atStartOfDay(),run.businessDate.atStartOfDay());
        var bins=new java.util.ArrayList<com.tianmu.agent.core.DanmakuTypes.Bucket>();
        for(int i=0;i<12;i++) bins.add(new com.tianmu.agent.core.DanmakuTypes.Bucket(i,0));
        var data=new com.tianmu.agent.core.DanmakuTypes.Dataset(q,0,0,bins,List.of(),Instant.now(),"fixture",true);
        String id="ev_"+UUID.randomUUID();
        run.execution().evidence().put(new Evidence(id,run.id,owner,null,data));
        assertEquals(data,repository.load(run.id,owner).execution().evidence().get(id).analysis());
        byte[] html="<!doctype html><html>report</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var ref=repository.saveReport(run.id,owner,id,html);
        run.emit("ARTIFACT_READY",Map.of("artifact_id",ref.artifactId(),"url",ref.url(),"media_type","text/html"));
        run.succeed(new Answer("report",List.of(id)));
        repository.close();
        repository=new MysqlRunRepository(source,mapper,cache,new FileObjectStore(directory),Duration.ofSeconds(30),16);
        assertArrayEquals(html,repository.report(run.id,owner,ref.artifactId()));
        var reviews = new MysqlFeedbackReviewStore(source);
        var key = new FeedbackReview.Key(owner.tenantId(), owner.userId(), run.id, ref.artifactId());
        String entry = "a".repeat(64);
        reviews.save(key, entry, FeedbackReview.Mark.IRRELEVANT);
        reviews.save(key, entry, FeedbackReview.Mark.WORTH_EDITING);
        assertEquals(Map.of(entry, FeedbackReview.Mark.WORTH_EDITING), new MysqlFeedbackReviewStore(source).load(key));
        assertTrue(reviews.load(new FeedbackReview.Key(owner.tenantId(),"bob",run.id,ref.artifactId())).isEmpty());
        assertEquals(1,repository.load(run.id,owner).events().after(0).events().stream().filter(e->e.type().equals("ARTIFACT_READY")).count());
        assertThrows(AgentException.class,()->repository.report(run.id,new AccessScope(owner.tenantId(),"bob",owner.videoIds()),ref.artifactId()));
        repository.deleteSession(run.sessionId,owner); repository.garbageCollect();
        try(var files=java.nio.file.Files.list(directory)) { assertEquals(0,files.count()); }
    }
    @Test void interruptedExecutionBecomesRunnerLostAndTheOldWriterCannotPublish() {
        RunState run = create("interrupted"); run.start(); repository.close();
        repository = new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofSeconds(30), 16);
        Snapshot recovered = repository.load(run.id, owner).snapshot();
        assertEquals(Status.FAILED, recovered.status()); assertEquals("RUNNER_LOST", recovered.errorCode());
        assertThrows(AgentException.class, () -> run.succeed(new Answer("late", List.of())));
        assertNull(repository.load(run.id, owner).snapshot().answer());
        assertEquals(1, repository.load(run.id, owner).events().after(0).events().stream().filter(e -> e.type().equals("DONE")).count());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void restartAcrossResultBindingRetainsTheDocumentedHandoffBoundary(boolean bindBeforeCrash) {
        RunState run = create("governance recovery handoff");
        run.start();
        run.preparationCallStarted();
        var operation = new PendingOperation(UUID.randomUUID(), "feedback-analysis", run.deadline());
        run.execution().observe(new ToolCall("analyze_feedback", Map.of(), "handoff-provider-call", "handoff-group", "我先查一下。", "先核对范围再分析。"),
                new ToolResult("analyze_feedback", Map.of("status", "PENDING"), null, null, operation));
        run.waitFor(operation);
        if (bindBeforeCrash) {
            assertTrue(run.completeOperation(operation, new ToolResult("analyze_feedback", Map.of("status", "READY"), "ev_handoff")));
            assertNull(db.queryForObject("SELECT continuation_json FROM agent_run WHERE run_id=?", String.class, run.id.toString()));
        }

        repository.close(); // No resume runnable has been submitted at either simulated crash point.
        repository = new MysqlRunRepository(source, mapper, cache, new FileObjectStore(directory), Duration.ofSeconds(30), 16);
        var recovered = repository.load(run.id, owner);
        assertEquals(1, recovered.snapshot().preparationCalls());
        if (bindBeforeCrash) {
            assertEquals(Status.FAILED, recovered.snapshot().status());
            assertEquals("RUNNER_LOST", recovered.snapshot().errorCode());
            assertNull(recovered.continuation());
            assertEquals(1, recovered.events().after(0).events().stream().filter(e -> e.type().equals("DONE")).count());
        } else {
            assertEquals(Status.WAITING_OPERATION, recovered.snapshot().status());
            assertEquals(operation, recovered.continuation().operation());
            assertEquals("handoff-provider-call", recovered.execution().exchanges().get(0).call().providerCallId());
            assertEquals("先核对范围再分析。", recovered.execution().exchanges().get(0).call().reasoningContent());
            assertTrue(recovered.completeOperation(operation, new ToolResult("analyze_feedback", Map.of("status", "READY"), "ev_handoff")));
            assertFalse(recovered.completeOperation(operation, new ToolResult("analyze_feedback", Map.of("status", "READY"), "ev_handoff")));
            recovered.cancel();
        }
    }


}
