package com.tianmu.agent.harness;

import com.tianmu.agent.application.BusinessCompletionEvaluator;
import com.tianmu.agent.application.DeliveryService;
import com.tianmu.agent.core.AgentTypes.Answer;
import com.tianmu.agent.core.AgentTypes.Decision;
import com.tianmu.agent.core.AgentTypes.Event;
import com.tianmu.agent.core.AgentTypes.Evidence;
import com.tianmu.agent.core.AgentTypes.MetricData;
import com.tianmu.agent.core.AgentTypes.ModelContext;
import com.tianmu.agent.core.AgentTypes.Status;
import com.tianmu.agent.core.DanmakuTypes;
import com.tianmu.agent.core.ReportTaskState;
import com.tianmu.agent.core.VideoComments;
import com.tianmu.agent.model.ModelPort;
import com.tianmu.agent.prompt.PromptCatalog;
import com.tianmu.agent.runtime.AgentRuntime;
import com.tianmu.agent.runtime.RunState;
import com.tianmu.agent.runtime.control.CallControl;
import com.tianmu.agent.runtime.spi.TaskExecutionPolicy;
import com.tianmu.agent.skill.SkillCatalog;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DemoEvidenceDisclosureTest {
    private static final Instant AS_OF = Instant.parse("2027-01-01T00:00:00Z");

    private static Evidence metricEvidence(RunState run, String id, long videoId, LocalDate date, long value, boolean demo) {
        String source = demo ? "mysql-demo-fixture" : "mysql:bullet:retained-persisted-v1";
        return new Evidence(id, run.id, run.owner, new MetricData(
                videoId, date, "bullet_count", value, "v1", source, AS_OF, "Asia/Shanghai", true, demo));
    }

    private static Evidence commentEvidence(RunState run, String id, long videoId, LocalDate date) {
        LocalDateTime start = date.atStartOfDay();
        LocalDateTime end = date.plusDays(1).atStartOfDay();
        Instant createdAt = start.plusHours(12).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        var comment = new VideoComments.Comment("10", null, "200", "viewer", "讲得很清楚", createdAt, true, false, false);
        var dataset = new VideoComments.Dataset("video-comments-v1",
                new DanmakuTypes.Query(videoId, start, end), 1, 1, 1, List.of(comment), AS_OF, "mysql:comment:v1");
        return new Evidence(id, run.id, run.owner, null, null, null, dataset);
    }

    private static int countOccurrences(String text, String needle) {
        Matcher matcher = Pattern.compile(Pattern.quote(needle)).matcher(text);
        int count = 0;
        while (matcher.find()) count++;
        return count;
    }

    private static TaskExecutionPolicy streamingPolicy() {
        return new TaskExecutionPolicy() {
            @Override public boolean permitsStreaming(ModelContext context) { return true; }
            @Override public int maxTurns(Input input, int configured) { return configured; }
            @Override public ReportTaskState project(Input input) { return null; }
        };
    }

    private static String concatDeltas(List<Event> events) {
        return events.stream()
                .filter(event -> "TEXT_DELTA".equals(event.type()))
                .map(event -> String.valueOf(((Map<?, ?>) event.data()).get("text")))
                .collect(Collectors.joining());
    }

    @Test void singleDemoMetricAppendsDisclosureWithoutAlteringFactsOrEvidence_q5Regression() {
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            run.execution().evidence().put(metricEvidence(run, "ev_q5", 1001L, yesterday, 128L, true));
            String raw = "视频 1001 在昨天（" + yesterday + "）共有 128 条弹幕。\n\n不能据此推断有多少个观众发了弹幕，因为同一位观众可以发送多条弹幕。";
            fixture.execute(run, context -> Decision.answer(raw, List.of("ev_q5")));

            assertEquals(Status.SUCCEEDED, run.snapshot().status());
            Answer answer = run.snapshot().answer();
            assertEquals(List.of("ev_q5"), answer.evidenceIds());
            assertTrue(answer.text().startsWith(raw + "\n\n"));
            assertTrue(answer.text().contains("演示数据"));
            assertTrue(answer.text().contains("128 条弹幕"));
            assertTrue(answer.text().contains("不能据此推断有多少个观众发了弹幕"));
            assertEquals(1, answer.dataNotes().size());
            assertTrue(answer.dataNotes().get(0).text().contains("演示数据"));
            assertTrue(answer.dataNotes().get(0).text().contains("mysql-demo-fixture"));
        }
    }

    @Test void multipleDemoMetricsAppendDisclosureWithoutAlteringDiffOrEvidence_q10Regression() {
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            LocalDate dayBefore = run.businessDate.minusDays(2);
            run.execution().evidence().put(metricEvidence(run, "ev_y", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_p", 1001L, dayBefore, 96L, true));
            String raw = "视频 1001 昨天（" + yesterday + "）有 128 条弹幕，前天（" + dayBefore + "）有 96 条弹幕，昨天多了 32 条。\n\n仅凭弹幕条数无法判断互动率是否更高。";
            fixture.execute(run, context -> Decision.answer(raw, List.of("ev_y", "ev_p")));

            assertEquals(Status.SUCCEEDED, run.snapshot().status());
            Answer answer = run.snapshot().answer();
            assertEquals(List.of("ev_y", "ev_p"), answer.evidenceIds());
            assertTrue(answer.text().startsWith(raw + "\n\n"));
            assertTrue(answer.text().contains("演示数据"));
            assertTrue(answer.text().contains("128"));
            assertTrue(answer.text().contains("96"));
            assertTrue(answer.text().contains("32"));
            assertTrue(answer.text().contains("无法判断互动率"));
            assertEquals(2, answer.dataNotes().size());
            assertTrue(answer.dataNotes().stream().allMatch(note -> note.text().contains("演示数据")));
        }
    }

    @Test void realEvidenceOnlyNeverAddsDemoDisclosure() {
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            run.execution().evidence().put(metricEvidence(run, "ev_real", 1001L, yesterday, 128L, false));
            String raw = "视频 1001 在 " + yesterday + " 共有 128 条弹幕。";
            fixture.execute(run, context -> Decision.answer(raw, List.of("ev_real")));

            assertEquals(Status.SUCCEEDED, run.snapshot().status());
            Answer answer = run.snapshot().answer();
            assertEquals(raw, answer.text());
            assertFalse(answer.text().contains("演示"));
            assertFalse(answer.text().contains("模拟"));
            assertEquals(1, answer.dataNotes().size());
            assertTrue(answer.dataNotes().get(0).text().contains("不含已删除记录"));
        }
    }

    @Test void uncitedDemoEvidenceDoesNotTriggerDemoDisclosure() {
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            run.execution().evidence().put(metricEvidence(run, "ev_demo", 1001L, yesterday, 999L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_real", 1001L, yesterday.minusDays(1), 42L, false));
            String raw = "视频 1001 在 " + yesterday.minusDays(1) + " 共有 42 条弹幕。";
            fixture.execute(run, context -> Decision.answer(raw, List.of("ev_real")));

            assertEquals(Status.SUCCEEDED, run.snapshot().status());
            Answer answer = run.snapshot().answer();
            assertEquals(raw, answer.text());
            assertEquals(List.of("ev_real"), answer.evidenceIds());
            assertFalse(answer.text().contains("演示"));
        }
    }

    @Test void alreadyDisclosedAnswersAreNotDuplicated() {
        List<String> samples = List.of(
                "视频 1001 昨天收到 128 条弹幕。\n\n> ⚠️ 注意：该数据为演示数据（demo），仅供参考。",
                "视频 1001 在 2026-12-31 的弹幕数为 128 条。（演示模拟数据）",
                "【模拟数据】视频 1001 弹幕数 128 条。",
                "注：以上数据来自演示环境（demo），共 128 条弹幕。"
        );
        for (String sample : samples) {
            try (var fixture = new HarnessLifecycleTest.Fixture()) {
                var run = fixture.run();
                run.execution().evidence().put(metricEvidence(run, "ev_1", 1001L, run.businessDate.minusDays(1), 128L, true));
                fixture.execute(run, context -> Decision.answer(sample, List.of("ev_1")));
                assertEquals(Status.SUCCEEDED, run.snapshot().status());
                assertEquals(sample, run.snapshot().answer().text());
            }
        }
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            LocalDate dayBefore = run.businessDate.minusDays(2);
            run.execution().evidence().put(metricEvidence(run, "ev_y", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_p", 1001L, dayBefore, 96L, true));
            String grouped = "视频 1001 的弹幕数量统计如下（演示数据）：\n- 昨天（" + yesterday + "）：128 条\n- 前天（" + dayBefore + "）：96 条";
            fixture.execute(run, context -> Decision.answer(grouped, List.of("ev_y", "ev_p")));
            assertEquals(Status.SUCCEEDED, run.snapshot().status());
            assertEquals(grouped, run.snapshot().answer().text());
        }
    }

    @Test void avoidsFalsePositivesOnDemoVerbNegationAndPartialMultiItemDisclosure() {
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            run.execution().evidence().put(metricEvidence(run, "ev_v", 1001L, run.businessDate.minusDays(1), 128L, true));
            String verb = "视频里演示了安装步骤，昨天共有 128 条弹幕。";
            fixture.execute(run, context -> Decision.answer(verb, List.of("ev_v")));
            assertTrue(run.snapshot().answer().text().contains("注：以上数据为演示数据"));
        }
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            run.execution().evidence().put(metricEvidence(run, "ev_n", 1001L, run.businessDate.minusDays(1), 128L, true));
            String negated = "这不是演示数据，昨天共有 128 条弹幕。";
            fixture.execute(run, context -> Decision.answer(negated, List.of("ev_n")));
            assertTrue(run.snapshot().answer().text().contains("注：以上数据为演示数据"));
        }
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            LocalDate dayBefore = run.businessDate.minusDays(2);
            run.execution().evidence().put(metricEvidence(run, "ev_y", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_p", 1001L, dayBefore, 96L, true));
            String partial = "视频 1001 昨天（" + yesterday + "）有 128 条弹幕（演示数据），前天（" + dayBefore + "）有 96 条弹幕。";
            fixture.execute(run, context -> Decision.answer(partial, List.of("ev_y", "ev_p")));
            assertTrue(run.snapshot().answer().text().contains("注：以上数据为演示数据"));
        }
    }

    @Test void mixedSourcesRequireExactScopeAndDistinguishDataNotes() {
        // 1. Same video, different dates, missing disclosure.
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            LocalDate dayBefore = run.businessDate.minusDays(2);
            run.execution().evidence().put(metricEvidence(run, "ev_demo", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_real", 1001L, dayBefore, 96L, false));
            String raw = "视频 1001 在 " + yesterday + " 有 128 条弹幕，在 " + dayBefore + " 有 96 条弹幕。";
            fixture.execute(run, context -> Decision.answer(raw, List.of("ev_demo", "ev_real")));

            Answer answer = run.snapshot().answer();
            assertEquals(List.of("ev_demo", "ev_real"), answer.evidenceIds());
            String expectedNotice = "注：仅视频 1001 " + yesterday + " 弹幕数为演示数据，其余引用数据按实际来源统计。";
            assertEquals(raw + "\n\n" + expectedNotice, answer.text());
            assertFalse(answer.text().contains("以上数据为演示数据"));
            assertEquals(2, answer.dataNotes().size());
            assertTrue(answer.dataNotes().get(0).text().contains("演示数据"));
            assertTrue(answer.dataNotes().get(1).text().contains("不含已删除记录"));
        }
        // 2. Cross-kind mixed sources (demo metric + real comments).
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            run.execution().evidence().put(metricEvidence(run, "ev_demo_m", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(commentEvidence(run, "ev_real_c", 1001L, yesterday));
            String raw = "视频 1001 在 " + yesterday + " 有 128 条弹幕，另有 1 条评论。";
            fixture.execute(run, context -> Decision.answer(raw, List.of("ev_demo_m", "ev_real_c")));

            Answer answer = run.snapshot().answer();
            String expectedNotice = "注：仅视频 1001 " + yesterday + " 弹幕数为演示数据，其余引用数据按实际来源统计。";
            assertEquals(raw + "\n\n" + expectedNotice, answer.text());
            assertEquals(2, answer.dataNotes().size());
            assertTrue(answer.dataNotes().get(0).text().contains("演示数据"));
            assertTrue(answer.dataNotes().get(1).text().contains("评论"));
            assertFalse(answer.dataNotes().get(1).text().contains("演示数据"));
        }
        // 3. Mixed sources already accurately scoped are kept untouched.
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            LocalDate dayBefore = run.businessDate.minusDays(2);
            run.execution().evidence().put(metricEvidence(run, "ev_demo", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_real", 1001L, dayBefore, 96L, false));
            String scoped = yesterday + " 弹幕 128 条（演示数据），" + dayBefore + " 弹幕 96 条。";
            fixture.execute(run, context -> Decision.answer(scoped, List.of("ev_demo", "ev_real")));
            assertEquals(scoped, run.snapshot().answer().text());
        }
        // 4. Mixed sources with an inaccurate generic trailing notice replace it cleanly.
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            LocalDate dayBefore = run.businessDate.minusDays(2);
            run.execution().evidence().put(metricEvidence(run, "ev_demo", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_real", 1001L, dayBefore, 96L, false));
            String body = "视频 1001 在 " + yesterday + " 有 128 条弹幕，在 " + dayBefore + " 有 96 条弹幕。";
            String wrong = body + "\n\n> ⚠️ 注意：以上数据为演示数据，仅供参考。";
            fixture.execute(run, context -> Decision.answer(wrong, List.of("ev_demo", "ev_real")));

            Answer answer = run.snapshot().answer();
            String expectedNotice = "注：仅视频 1001 " + yesterday + " 弹幕数为演示数据，其余引用数据按实际来源统计。";
            assertEquals(body + "\n\n" + expectedNotice, answer.text());
            assertEquals(1, countOccurrences(answer.text(), "演示数据"));
            assertFalse(answer.text().contains("以上数据为演示数据"));
        }
    }

    @Test void streamingOutputsMatchFinalSnapshotAndStayQuietWhenProtected() {
        // 1. Streaming enabled, missing demo disclosure -> tail TEXT_DELTA matches ANSWER and snapshot.
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            run.execution().evidence().put(metricEvidence(run, "ev_s1", 1001L, run.businessDate.minusDays(1), 128L, true));
            String raw = "视频 1001 昨天收到 128 条弹幕。";
            ModelPort model = new ModelPort() {
                @Override public boolean streamsText() { return true; }
                @Override public Decision decide(ModelContext context) { throw new AssertionError(); }
                @Override public Decision decide(ModelContext context, CallControl control) {
                    control.textOutput().accept(raw);
                    return Decision.answer(raw, List.of("ev_s1"));
                }
            };
            var runtime = new AgentRuntime(model, fixture.tools, fixture.harness, new PromptCatalog(),
                    new DeliveryService(fixture.harness), streamingPolicy(), new BusinessCompletionEvaluator());
            runtime.execute(run);

            List<Event> events = run.events().after(0).events();
            Answer answerEvent = events.stream().filter(e -> "ANSWER".equals(e.type()))
                    .map(e -> (Answer) e.data()).findFirst().orElseThrow();
            String streamed = concatDeltas(events);
            assertEquals(run.snapshot().answer().text(), answerEvent.text());
            assertEquals(run.snapshot().answer().text(), streamed);
            assertEquals(List.of("ev_s1"), run.snapshot().answer().evidenceIds());
            assertTrue(streamed.contains("演示数据"));
            assertTrue(events.stream().noneMatch(e -> "TEXT_END".equals(e.type())));
        }
        // 2. Streaming enabled, already disclosed -> no extra TEXT_DELTA emitted.
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            run.execution().evidence().put(metricEvidence(run, "ev_s2", 1001L, run.businessDate.minusDays(1), 128L, true));
            String raw = "视频 1001 昨天收到 128 条弹幕（演示数据）。";
            ModelPort model = new ModelPort() {
                @Override public boolean streamsText() { return true; }
                @Override public Decision decide(ModelContext context) { throw new AssertionError(); }
                @Override public Decision decide(ModelContext context, CallControl control) {
                    control.textOutput().accept(raw);
                    return Decision.answer(raw, List.of("ev_s2"));
                }
            };
            var runtime = new AgentRuntime(model, fixture.tools, fixture.harness, new PromptCatalog(),
                    new DeliveryService(fixture.harness), streamingPolicy(), new BusinessCompletionEvaluator());
            runtime.execute(run);

            List<Event> events = run.events().after(0).events();
            assertEquals(1, events.stream().filter(e -> "TEXT_DELTA".equals(e.type())).count());
            assertEquals(raw, concatDeltas(events));
            assertEquals(raw, run.snapshot().answer().text());
        }
        // 3. Streaming enabled, mixed trailing notice replaced -> TEXT_END closes stale segment before ANSWER.
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            LocalDate yesterday = run.businessDate.minusDays(1);
            LocalDate dayBefore = run.businessDate.minusDays(2);
            run.execution().evidence().put(metricEvidence(run, "ev_sm1", 1001L, yesterday, 128L, true));
            run.execution().evidence().put(metricEvidence(run, "ev_sm2", 1001L, dayBefore, 96L, false));
            String body = "视频 1001 在 " + yesterday + " 有 128 条弹幕，在 " + dayBefore + " 有 96 条弹幕。";
            String wrong = body + "\n\n注：以上数据为演示数据，仅供参考。";
            ModelPort model = new ModelPort() {
                @Override public boolean streamsText() { return true; }
                @Override public Decision decide(ModelContext context) { throw new AssertionError(); }
                @Override public Decision decide(ModelContext context, CallControl control) {
                    control.textOutput().accept(wrong);
                    return Decision.answer(wrong, List.of("ev_sm1", "ev_sm2"));
                }
            };
            var runtime = new AgentRuntime(model, fixture.tools, fixture.harness, new PromptCatalog(),
                    new DeliveryService(fixture.harness), streamingPolicy(), new BusinessCompletionEvaluator());
            runtime.execute(run);

            List<Event> events = run.events().after(0).events();
            assertEquals(1, events.stream().filter(e -> "TEXT_END".equals(e.type())).count());
            Answer answerEvent = events.stream().filter(e -> "ANSWER".equals(e.type()))
                    .map(e -> (Answer) e.data()).findFirst().orElseThrow();
            assertEquals(run.snapshot().answer().text(), answerEvent.text());
            assertFalse(answerEvent.text().contains("以上数据为演示数据"));
            assertTrue(answerEvent.text().contains("仅视频 1001 " + yesterday + " 弹幕数为演示数据"));
        }
        // 4. Default protected non-streaming policy -> zero TEXT_DELTA, ANSWER matches snapshot with disclosure.
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            run.execution().evidence().put(metricEvidence(run, "ev_p1", 1001L, run.businessDate.minusDays(1), 128L, true));
            String raw = "视频 1001 昨天收到 128 条弹幕。";
            ModelPort model = new ModelPort() {
                @Override public boolean streamsText() { return true; }
                @Override public Decision decide(ModelContext context) { throw new AssertionError(); }
                @Override public Decision decide(ModelContext context, CallControl control) {
                    control.textOutput().accept(raw);
                    return Decision.answer(raw, List.of("ev_p1"));
                }
            };
            fixture.execute(run, model);

            List<Event> events = run.events().after(0).events();
            assertEquals(0, events.stream().filter(e -> "TEXT_DELTA".equals(e.type())).count());
            Answer answerEvent = events.stream().filter(e -> "ANSWER".equals(e.type()))
                    .map(e -> (Answer) e.data()).findFirst().orElseThrow();
            assertEquals(run.snapshot().answer().text(), answerEvent.text());
            assertTrue(answerEvent.text().contains("演示数据"));
        }
    }

    @Test void videoMetricsSkillKeepsViewerAndEngagementBoundaries() throws Exception {
        var skill = new SkillCatalog().read("video-metrics");
        assertTrue(skill.instructions().contains("无法推断人数"));
        assertTrue(skill.instructions().contains("互动率"));
        String reference = Files.readString(Path.of("src/main/resources/skills/video-metrics/references/metric-semantics.md"));
        assertTrue(reference.contains("不代表人数"));
        assertTrue(reference.contains("互动率"));
        assertTrue(reference.contains("观众人数"));
    }

    @Test void rejectsOversizedAnswerAfterAppendingDisclosure() {
        try (var fixture = new HarnessLifecycleTest.Fixture()) {
            var run = fixture.run();
            run.execution().evidence().put(metricEvidence(run, "ev_big", 1001L, run.businessDate.minusDays(1), 128L, true));
            String oversized = "a".repeat(8000);
            fixture.execute(run, context -> Decision.answer(oversized, List.of("ev_big")));
            assertEquals(Status.FAILED, run.snapshot().status());
            assertEquals("INVALID_ANSWER", run.snapshot().errorCode());
            assertNull(run.snapshot().answer());
        }
    }
}
