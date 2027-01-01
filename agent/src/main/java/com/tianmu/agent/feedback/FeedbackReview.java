package com.tianmu.agent.feedback;

import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.core.FeedbackAnalysis.Source;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Stream;

public final class FeedbackReview {
    private FeedbackReview() {}

    public enum Mark { WORTH_EDITING, IRRELEVANT, INSUFFICIENT_EVIDENCE }
    public record Key(String tenant, String user, UUID run, String artifact) {}
    public interface Store {
        Map<String, Mark> load(Key key);
        void save(Key key, String entry, Mark mark);
    }
    public record Entry(String id, String topicId, String topic, String evidenceId, Source source,
                        String quote, boolean excerpt, Long playbackMs, Mark mark) {}
    public record Timeline(String videoId, List<Entry> timed, List<Entry> wholeVideo) {}

    public static Timeline review(FeedbackReportJson report, AccessScope owner, UUID run, String artifact,
                                  Store store, String entry, Mark mark) {
        String video = String.valueOf(report.scope().get("video_id"));
        if (owner.videoIds().stream().noneMatch(id -> id.toString().equals(video)))
            throw new AgentException("FORBIDDEN", "Creator access required");
        Key key = new Key(owner.tenantId(), owner.userId(), run, artifact);
        long duration = report.scope().get("video_duration_ms") instanceof Number n ? n.longValue() : 0;
        var marks = store.load(key);
        var timed = new ArrayList<Entry>();
        var whole = new ArrayList<Entry>();
        boolean found = false;
        for (var topic : Stream.concat(report.topics().stream(), report.otherTopics().stream()).toList()) {
            for (var ref : topic.representatives()) {
                String id = FeedbackObjects.sha((topic.id() + "\n" + ref.source() + "\n" + ref.id()).getBytes(StandardCharsets.UTF_8));
                boolean selected = id.equals(entry);
                found |= selected;
                Long at = ref.playbackMs();
                if (ref.source() != Source.DANMAKU || at == null || at < 0 || at >= duration) at = null;
                (at == null ? whole : timed).add(new Entry(id, topic.id(), topic.title(), ref.id(), ref.source(),
                        ref.text(), ref.excerpt(), at, selected ? mark : marks.get(id)));
            }
        }
        if (entry != null) {
            if (!found || mark == null) throw new AgentException("INVALID_REQUEST", "Invalid review entry or mark");
            store.save(key, entry, mark);
        }
        timed.sort(Comparator.comparing(Entry::playbackMs));
        return new Timeline(video, timed, whole);
    }
}
