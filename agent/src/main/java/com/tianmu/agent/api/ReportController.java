package com.tianmu.agent.api;

import com.tianmu.agent.access.IdentityPort;
import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.feedback.FeedbackReview;
import com.tianmu.agent.runtime.store.ReportStore;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/agent/runs/{runId}/reports")
public final class ReportController {
    private final IdentityPort identity; private final ReportStore reports;
    @org.springframework.beans.factory.annotation.Autowired private FeedbackReview.Store reviews;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.tianmu.agent.runtime.RunService runs;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.tianmu.agent.feedback.FeedbackPreparationService preparation;
    public ReportController(IdentityPort identity, ReportStore reports) { this.identity = identity; this.reports = reports; }
    @GetMapping("/{artifactId}")
    public ResponseEntity<byte[]> report(@PathVariable UUID runId, @PathVariable String artifactId,
            @RequestHeader(value="Authorization", required=false) String auth) {
        if (auth == null || !auth.startsWith("Bearer ")) throw new AgentException("UNAUTHORIZED", "Bearer authentication required");
        var owner = identity.forRun(auth.substring(7), runId);
        byte[] body = reports.report(runId, owner, artifactId);
        return ResponseEntity.ok().contentType(new MediaType("text", "html", java.nio.charset.StandardCharsets.UTF_8)).cacheControl(CacheControl.noStore())
                .header("Content-Security-Policy", com.tianmu.agent.feedback.FeedbackReportSecurity.responsePolicy())
                .header("X-Content-Type-Options", "nosniff").body(body);
    }
    @GetMapping("/{artifactId}/json")
    public ResponseEntity<com.tianmu.agent.feedback.FeedbackReportJson> json(@PathVariable UUID runId,@PathVariable String artifactId,@RequestHeader(value="Authorization",required=false) String auth){
        var access = feedback(runId, artifactId, auth);
        var value=preparation.creatorReportJson(access.job(),access.owner());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff").body(value);
    }

    @GetMapping("/{artifactId}/timeline")
    public ResponseEntity<FeedbackReview.Timeline> timeline(@PathVariable UUID runId, @PathVariable String artifactId,
            @RequestHeader(value="Authorization",required=false) String auth) {
        return review(runId, artifactId, auth, null, null);
    }

    public record Decision(FeedbackReview.Mark mark) {}

    @PutMapping("/{artifactId}/timeline/{entryId}")
    public ResponseEntity<FeedbackReview.Timeline> mark(@PathVariable UUID runId, @PathVariable String artifactId,
            @PathVariable String entryId, @RequestHeader(value="Authorization",required=false) String auth,
            @RequestBody Decision decision) {
        return review(runId, artifactId, auth, entryId, decision.mark());
    }

    private ResponseEntity<FeedbackReview.Timeline> review(UUID runId, String artifactId, String auth,
                                                          String entry, FeedbackReview.Mark mark) {
        var access = feedback(runId, artifactId, auth);
        var report = preparation.storedReportJson(access.job(), access.owner());
        var value = FeedbackReview.review(report, access.owner(), runId, artifactId, reviews, entry, mark);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    private record FeedbackAccess(AccessScope owner, UUID job) {}

    private FeedbackAccess feedback(UUID runId, String artifactId, String auth) {
        if(auth==null || !auth.startsWith("Bearer "))throw new AgentException("UNAUTHORIZED","Bearer authentication required");
        var owner=identity.forRun(auth.substring(7),runId);reports.report(runId,owner,artifactId);
        var provenance=reports.describeReport(runId,owner,artifactId);if(runs==null || preparation==null)throw new AgentException("RESULT_NOT_FOUND","Report JSON unavailable");
        var run=runs.owned(runId,owner);var evidence=run.execution().evidence().get(provenance.evidenceId());if(evidence==null || evidence.feedback()==null)throw new AgentException("RESULT_NOT_FOUND","Report JSON unavailable");
        return new FeedbackAccess(owner, evidence.feedback().jobId());
    }
}
