package com.tianmu.agent.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tianmu.agent.application.AgentRuntimeFactory;
import com.tianmu.agent.config.ExecutionConfiguration;
import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.core.PendingOperation;
import com.tianmu.agent.runtime.RunState;
import com.tianmu.agent.runtime.ToolBatchExecutor;
import com.tianmu.agent.skill.SkillCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

/** Same scripted decisions, provider identities and handler outcomes in both modes. */
class ToolSemanticsTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final String TOOL = "query_video_metrics";

    private static ToolCall call(RunState run, int day, String id, String group) {
        return new ToolCall(TOOL, Map.of("video_id",1001, "metric","bullet_count",
                "date",day == 0 ? "bad-date" : run.businessDate().minusDays(day).toString()), id, group);
    }

    private static Decision batch(List<ToolCall> calls) {
        return new Decision(Kind.TOOL, calls.get(0), null, null, calls.subList(1,calls.size()));
    }

    private record Outcome(Status status, String error, int turns, int starts, int evidence, List<String> pairs) {
        String decision() { return status + "/" + error + "/" + turns; }
    }

    private static Outcome execute(HarnessLifecycleTest.Fixture f, ThreadPoolTaskExecutor workers,
                                   boolean parallel, String scenario, int position, int seed) throws Exception {
        var run = f.run();
        run.execution().activateSkill("video-metrics");
        var turns = new AtomicInteger();
        var starts = new AtomicInteger();
        var both = new CountDownLatch(2);
        var tools = HarnessLifecycleTest.dispatcher(new SkillCatalog(), (q,scope) -> {
            int day = (int)java.time.temporal.ChronoUnit.DAYS.between(q.date(),run.businessDate());
            starts.incrementAndGet();
            if (parallel && position > 0) {
                both.countDown();
                try { assertTrue(both.await(2,TimeUnit.SECONDS), "expected two concurrent handlers"); }
                catch (InterruptedException e) { throw new AgentException("CANCELLED","interrupted"); }
            }
            if (position > 0) {
                int first = 1 + seed % 2;
                if (day != first) LockSupport.parkNanos(1_000_000 + new Random(seed).nextInt(1_000_000));
                if (day == position && !scenario.equals("OK")) throw new AgentException(scenario,"fixture");
            }
            if (scenario.startsWith("correction") && day == 3)
                throw new AgentException("TOOL_TEMPORARY_ERROR","fixture");
            if (scenario.equals("streak") && day <= 3)
                throw new AgentException("TOOL_CALL_TIMEOUT","fixture");
            return new MetricData(q.videoId(),q.date(),q.metric(),42,"v1","fixture",Instant.EPOCH,"Asia/Shanghai",true,true);
        },f.harness);
        var invalid = batch(List.of(call(run,1,"a","invalid"),call(run,0,"b","invalid")));
        if (scenario.equals("correction-restored")) {
            var source = f.run();
            source.execution().activateSkill("video-metrics");
            f.execute(source, c -> c.exchanges().isEmpty() ? invalid : Decision.clarify("请补充"));
            var pending = new PendingOperation(UUID.randomUUID(),"example-export",Instant.now().plusSeconds(60));
            var frame = new PendingOperation.Continuation(pending,source.execution().activeSkills(),
                    source.execution().exchanges().subList(0,2),null,null);
            run.execution().restore(JSON.readValue(JSON.writeValueAsBytes(frame), PendingOperation.Continuation.class));
        }
        var runtime = AgentRuntimeFactory.create(ctx -> {
            int n = turns.incrementAndGet();
            if (scenario.startsWith("correction")) {
                if (scenario.equals("correction-live") && n == 1) return invalid;
                if (ctx.exchanges().size() == 2) return Decision.tool(TOOL,call(run,3,"c","next").arguments());
            } else if (scenario.equals("streak") && n == 1) {
                return batch(List.of(call(run,1,"a","g"),call(run,2,"b","g"),call(run,3,"c","g"),call(run,4,"d","g")));
            } else if (n == 1 && !scenario.equals("zero")) {
                if (scenario.equals("one")) return Decision.tool(TOOL,call(run,1,"a","g").arguments());
                if (scenario.startsWith("invalid")) {
                    int count = Integer.parseInt(scenario.substring(7));
                    var calls = new ArrayList<ToolCall>();
                    for (int i=0;i<count;i++) calls.add(call(run,i==count-1?0:i+1,"id"+i,"g"));
                    return batch(calls);
                }
                return batch(List.of(call(run,1,"a","g"),call(run,2,scenario.equals("duplicate")?"a":"b","g")));
            }
            return Decision.clarify("请补充");
        }, tools, f.harness);
        ReflectionTestUtils.setField(runtime,"toolBatches",new ToolBatchExecutor(f.harness,workers,parallel,4));
        runtime.execute(run);
        var pairs = run.execution().exchanges().stream().filter(x -> x.call().name().equals(TOOL))
                .map(x -> x.call().providerCallId()+"="+x.result().data().getOrDefault("error_code","OK")
                        +"@"+x.result().data().getOrDefault("attempt",0)).toList();
        var outcome = new Outcome(run.snapshot().status(),run.snapshot().errorCode(),turns.get(),
                starts.get(),run.execution().evidence().snapshot().size(),pairs);
        if (Boolean.getBoolean("e1.report"))
            System.out.printf("E1,%d,%s,%d,%s,%s,%s,%d,%d,%d,%s%n",seed,scenario,position,parallel?"P":"S",
                    outcome.status,outcome.error,outcome.turns,outcome.starts,outcome.evidence,String.join("|",pairs));
        return outcome;
    }

    @Test void pairedRuns() throws Exception {
        var workers = ExecutionConfiguration.standalone("semantics",4,4,8);
        var errors = new LinkedHashSet<String>();
        try {
            for (int seed=0;seed<Integer.getInteger("e1.seeds",2);seed++) {
                try (var f = new HarnessLifecycleTest.Fixture()) {
                    for (String code : List.of("OK","TOOL_CALL_TIMEOUT","TOOL_TEMPORARY_ERROR","VIDEO_MODEL_TIMEOUT",
                            "DATE_OUT_OF_RANGE","UNKNOWN_FIXTURE","FORBIDDEN")) {
                        for (int position : List.of(1,2)) {
                            var s = execute(f,workers,false,code,position,seed);
                            var p = execute(f,workers,true,code,position,seed);
                            boolean recoverable = Set.of("OK","TOOL_CALL_TIMEOUT","TOOL_TEMPORARY_ERROR","VIDEO_MODEL_TIMEOUT").contains(code);
                            if (!s.decision().equals(p.decision())) errors.add(code+"-"+position+" diverged");
                            for (var result : List.of(s,p)) {
                                if (recoverable) {
                                    var a = position==1 && !code.equals("OK") ? code+"@1" : "OK@0";
                                    var b = position==2 && !code.equals("OK") ? code+"@1" : "OK@0";
                                    if (result.status!=Status.NEEDS_INPUT || result.turns!=2 || result.starts!=2 ||
                                            result.evidence!=(code.equals("OK")?2:1) || !result.pairs.equals(List.of("a="+a,"b="+b)))
                                        errors.add(code+" bad pair "+result);
                                } else if (result.status!=Status.FAILED || !code.equals(result.error) || result.turns!=1)
                                    errors.add(code+" failed open "+result.decision());
                            }
                        }
                    }
                    for (boolean parallel : List.of(false,true)) {
                        for (var scenario : List.of("zero","one","invalid2","invalid3","invalid4","duplicate",
                                "correction-live","correction-restored","streak")) {
                            var result = execute(f,workers,parallel,scenario,0,seed);
                            boolean ok = switch (scenario) {
                                case "zero" -> result.starts==0 && result.turns==1 && result.status==Status.NEEDS_INPUT;
                                case "one" -> result.starts==1 && result.turns==2 && result.evidence==1 && result.status==Status.NEEDS_INPUT;
                                case "duplicate" -> "INVALID_DECISION".equals(result.error) && result.starts==0 && result.turns==1;
                                case "streak" -> "TOOL_FAILURE_LIMIT".equals(result.error) && result.turns==1;
                                case "correction-live","correction-restored" -> result.status==Status.NEEDS_INPUT &&
                                        result.starts==1 && result.pairs.size()==3 && result.pairs.get(2).endsWith("TOOL_TEMPORARY_ERROR@1");
                                default -> result.starts==0 && result.status==Status.NEEDS_INPUT && result.turns==2 &&
                                        result.pairs.size()==Integer.parseInt(scenario.substring(7)) &&
                                        result.pairs.stream().allMatch(x->x.endsWith("INVALID_ARGUMENTS@0"));
                            };
                            if (!ok) errors.add(scenario+" "+result);
                        }
                    }
                }
            }
        } finally { workers.shutdown(); }
        assertTrue(errors.isEmpty(),errors::toString);
    }
}
