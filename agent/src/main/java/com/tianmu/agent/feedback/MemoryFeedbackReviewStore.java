package com.tianmu.agent.feedback;

import com.tianmu.agent.feedback.FeedbackReview.*;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="agent.storage.mode", havingValue="memory", matchIfMissing=true)
public final class MemoryFeedbackReviewStore implements Store {
    private final Map<Key, Map<String, Mark>> reports = Caffeine.newBuilder().maximumSize(1000)
            .<Key, Map<String, Mark>>build().asMap();

    public Map<String, Mark> load(Key key) { return Map.copyOf(reports.getOrDefault(key, Map.of())); }
    public void save(Key key, String entry, Mark mark) {
        reports.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>()).put(entry, mark);
    }
}
