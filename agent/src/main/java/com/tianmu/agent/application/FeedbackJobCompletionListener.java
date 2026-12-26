package com.tianmu.agent.application;

import com.tianmu.agent.core.AgentTypes.Snapshot;
import com.tianmu.agent.core.AgentTypes.Status;
import com.tianmu.agent.core.FeedbackAnalysis.Phase;
import com.tianmu.agent.feedback.FeedbackAnalysisService;
import com.tianmu.agent.feedback.FeedbackJobStore;
import com.tianmu.agent.runtime.*;
import org.springframework.stereotype.Component;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public final class FeedbackJobCompletionListener implements RunCompletionListener {
    private final FeedbackAnalysisService service;
    private final Map<UUID,Long> progress = new ConcurrentHashMap<>();
    public FeedbackJobCompletionListener(FeedbackAnalysisService service){this.service=service;}

    boolean reportProgress(RunState run, FeedbackJobStore.Job job) {
        // A poll may have read the job before cancellation, discard or delivery won.
        synchronized (run) {
            var current = run.snapshot();
            if (current.status() != Status.WAITING_OPERATION || run.cancellation().cancelled()
                    || current.operation() == null || !job.id().equals(current.operation().id())) return false;
            Long old = progress.get(run.id);
            if (old != null && old >= job.version()) return true;
            run.emit("PROGRESS", Map.of("stage", job.phase() == Phase.WAITING_AUTH ? "analysis_waiting_auth" : "feedback_analysis",
                    "phase", job.phase().name(), "completed_work", job.completedWork(),
                    "model_calls", job.modelCalls(), "charged_tokens", job.chargedTokens()));
            progress.put(run.id, job.version());
            return true;
        }
    }

    void clearProgress(UUID runId) { progress.remove(runId); }

    public void completed(RunState run,Snapshot snapshot){
        clearProgress(run.id);
        var job=service.forRun(run.id);
        if(job!=null && job.phase()!=Phase.READY)service.cancel(job.id());
    }
    public void discarded(RunState run){completed(run,run.snapshot());}
}
