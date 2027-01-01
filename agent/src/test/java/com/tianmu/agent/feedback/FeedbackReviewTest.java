package com.tianmu.agent.feedback;

import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.core.FeedbackAnalysis.Source;
import com.tianmu.agent.feedback.FeedbackReview.*;
import com.tianmu.agent.api.ApiExceptionHandler;
import com.tianmu.agent.api.ReportController;
import com.tianmu.agent.runtime.RunService;
import com.tianmu.agent.runtime.store.ReportStore;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FeedbackReviewTest {
    final UUID run = UUID.randomUUID();
    final AccessScope owner = new AccessScope("t","u",Set.of(7L));
    final Store store = new MemoryFeedbackReviewStore();

    private FeedbackCompression.Representative ref(String id, Long ms) {
        return new FeedbackCompression.Representative(id, id.startsWith("C") ? Source.COMMENT : Source.DANMAKU,
                "声音小", "", ms, 0L, 1, false, null, null);
    }

    private FeedbackReportJson report(long duration) {
        var topic = new FeedbackReportJson.TopicView("a","声音","","",1,2,
                List.of(ref("D:1",550L),ref("C:1",50L),ref("D:2",0L)));
        var other = new FeedbackReportJson.TopicView("b","其他","","",0,3,
                List.of(ref("D:3",null),ref("D:4",-1L),ref("D:5",1000L)));
        return new FeedbackReportJson("v","title","",List.of(topic),List.of(other),Map.of(),"",
                Map.of("video_id","7","video_duration_ms",duration),null,"",List.of(),Map.of(),null,null);
    }

    private Timeline review(String entry, Mark mark) {
        return FeedbackReview.review(report(1000),owner,run,"artifact",store,entry,mark);
    }

    @Test void onlyBoundedPlaybackEvidenceCanSeek() {
        var timeline = review(null,null);
        assertEquals(List.of(0L,550L), timeline.timed().stream().map(Entry::playbackMs).toList());
        assertEquals(List.of("C:1","D:3","D:4","D:5"),timeline.wholeVideo().stream().map(Entry::evidenceId).toList());
        assertTrue(timeline.wholeVideo().stream().allMatch(e -> e.playbackMs()==null));
        assertTrue(FeedbackReview.review(report(0),owner,run,"artifact",store,null,null).timed().isEmpty());
    }

    @Test void reportEndpointsRequireAuthenticationAndPersistOnlyValidatedEntries() throws Exception {
        var reports = mock(ReportStore.class);
        var runs = mock(RunService.class, RETURNS_DEEP_STUBS);
        var preparation = mock(FeedbackPreparationService.class);
        var job = UUID.randomUUID();
        when(reports.describeReport(run,owner,"artifact")).thenReturn(new ReportStore.Description("e",null,""));
        var evidence = mock(com.tianmu.agent.core.AgentTypes.Evidence.class, RETURNS_DEEP_STUBS);
        when(evidence.feedback().jobId()).thenReturn(job);
        when(runs.owned(run,owner).execution().evidence().get("e")).thenReturn(evidence);
        when(preparation.storedReportJson(job,owner)).thenReturn(report(1000));
        var controller = new ReportController(token -> owner, reports);
        ReflectionTestUtils.setField(controller,"runs",runs);
        ReflectionTestUtils.setField(controller,"preparation",preparation);
        ReflectionTestUtils.setField(controller,"reviews",store);
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiExceptionHandler()).build();
        String url = "/api/agent/runs/"+run+"/reports/artifact/timeline";
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        String id = review(null,null).timed().get(0).id();
        mvc.perform(put(url+"/"+id).header("Authorization","Bearer test")
                .contentType("application/json").content("{\"mark\":\"WORTH_EDITING\"}"))
                .andExpect(status().isOk());
        mvc.perform(get(url).header("Authorization","Bearer test")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.timed[0].mark").value("WORTH_EDITING"))
                .andExpect(jsonPath("$.timed[0].playbackMs").value(0));
        verify(reports,times(2)).report(run,owner,"artifact");
    }

    @Test void onlyKnownEntriesCanBeMarkedAndRepeatedWritesReplace() {
        var id = review(null,null).wholeVideo().get(0).id();
        for (Mark mark : Mark.values()) {
            assertEquals(mark,review(id,mark).wholeVideo().get(0).mark());
            assertEquals(mark,review(null,null).wholeVideo().get(0).mark());
        }
        assertThrows(AgentException.class,()->review("unknown",Mark.IRRELEVANT));
        assertThrows(AgentException.class,()->review(id,null));
        assertNull(FeedbackReview.review(report(1000),owner,run,"other",store,null,null).wholeVideo().get(0).mark());
        var viewer = new AccessScope("t","u",Set.of(),"",Set.of(7L));
        assertThrows(AgentException.class,()->FeedbackReview.review(report(1000),viewer,run,"artifact",store,id,Mark.IRRELEVANT));
    }
}
