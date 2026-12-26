package com.tianmu.agent.application;

import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.core.FeedbackAnalysis.Phase;
import com.tianmu.agent.core.PendingOperation;
import com.tianmu.agent.feedback.FeedbackAnalysisService;
import com.tianmu.agent.feedback.FeedbackJobStore.Job;
import com.tianmu.agent.runtime.RunState;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FeedbackProgressTest {
    private final FeedbackAnalysisService service = mock(FeedbackAnalysisService.class);
    private final FeedbackJobCompletionListener jobs = new FeedbackJobCompletionListener(service);
    private final RunState run = new RunState(new AccessScope("demo", "alice", Set.of(1001L)), "feedback");
    private final PendingOperation operation = new PendingOperation(UUID.randomUUID(), "feedback-analysis", run.deadline());

    @BeforeEach void waitForAnalysis() {
        run.start();
        run.execution().observe(new ToolCall("analyze_feedback", Map.of()),
                new ToolResult("analyze_feedback", Map.of("status", "PENDING"), null, null, operation));
        run.waitFor(operation);
        run.onTerminal(snapshot -> jobs.completed(run, snapshot));
    }

    private Job job(Phase phase, long version) {
        return new Job(operation.id(), run.id, run.owner, null, phase, run.createdAt, run.deadline(),
                1000, 10, 0, 0, "demo", "fixture", null, null, null, null, 1, version);
    }

    private Map<?,?> progress() {
        return (Map<?,?>) ReflectionTestUtils.getField(jobs, "progress");
    }

    @Test void concurrentPollsEmitOnceAndOlderVersionsCannotRegress() throws Exception {
        int before = run.events().after(0).events().size();
        var poll = job(Phase.ANALYZING, 2);
        var pool = Executors.newFixedThreadPool(4);
        var barrier = new CyclicBarrier(4);
        try {
            var attempts = new ArrayList<Future<Boolean>>();
            for (int i=0; i<4; i++) attempts.add(pool.submit(() -> {
                barrier.await(5, SECONDS);
                return jobs.reportProgress(run, poll);
            }));
            for (var attempt : attempts) assertTrue(attempt.get(10, SECONDS));
            jobs.reportProgress(run, job(Phase.QUEUED, 1));
            assertEquals(before + 1, run.events().after(0).events().size());
            jobs.reportProgress(run, job(Phase.WAITING_AUTH, 3));
            assertEquals(before + 2, run.events().after(0).events().size());
        } finally {
            pool.shutdownNow();
            run.cancel();
        }
        assertTrue(progress().isEmpty());
    }

    @Test void delayedPollCannotRecreateProgressAfterCancellation() throws Exception {
        var poll = job(Phase.ANALYZING, 1);
        when(service.forRun(run.id)).thenReturn(poll);
        jobs.reportProgress(run, poll);
        var read = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var late = pool.submit(() -> {
                var update = job(Phase.MERGING, 2);
                read.countDown();
                assertTrue(release.await(5, SECONDS));
                return jobs.reportProgress(run, update);
            });
            assertTrue(read.await(5, SECONDS));
            run.cancel();
            release.countDown();
            assertFalse(late.get(5, SECONDS));
            assertTrue(progress().isEmpty());
            verify(service).cancel(operation.id());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test void failedRunCleansUpEvenIfJobStoreIsUnavailable() {
        jobs.reportProgress(run, job(Phase.ANALYZING, 1));
        assertTrue(progress().containsKey(run.id));
        when(service.forRun(run.id)).thenThrow(new IllegalStateException("unavailable"));
        run.fail("ANALYSIS_FAILED");
        assertTrue(progress().isEmpty());
        assertFalse(jobs.reportProgress(run, job(Phase.ANALYZING, 2)));
    }

    @Test void discardClearsWithoutPublishingAFakeTerminal() {
        var poll = job(Phase.ANALYZING, 1);
        jobs.reportProgress(run, poll);
        ReflectionTestUtils.invokeMethod(run, "discard");
        jobs.discarded(run);
        assertFalse(jobs.reportProgress(run, poll));
        assertTrue(progress().isEmpty());
        assertEquals(Status.WAITING_OPERATION, run.snapshot().status());
    }

    @Test void completedRunReleasesProgressWithoutCancellingReadyJob() {
        var poll = job(Phase.ANALYZING, 1);
        jobs.reportProgress(run, poll);
        when(service.forRun(run.id)).thenReturn(job(Phase.READY, 2));
        assertTrue(run.completeOperation(operation, new ToolResult("analyze_feedback", Map.of("status", "READY"), null)));
        assertFalse(jobs.reportProgress(run, poll));
        run.succeed(new Answer("done", List.of()));
        assertEquals(Status.SUCCEEDED, run.snapshot().status());
        assertTrue(progress().isEmpty());
        verify(service, never()).cancel(any());
    }
}
