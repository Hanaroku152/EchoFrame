package com.orangecode.tianmu.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
public class CommentWatchInbox {
    private static final Logger log = LoggerFactory.getLogger(CommentWatchInbox.class);
    private final JdbcTemplate db;
    private final boolean enabled;

    private record ActivePlan(long ownerId, String videoBanWords) {}
    private record LoadedCreatorConfig(CommentWatchFastPath.CreatorFastConfig fastConfig) {}

    public CommentWatchInbox(JdbcTemplate db, @Value("${tianmu.comment-watch.enabled:false}") boolean enabled) {
        this.db = db;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    // Call from the comment transaction, while the video row is locked.
    public void capture(long video, long comment, long sender) {
        capture(video, comment, sender, null);
    }

    // Call from the comment transaction, while the video row is locked.
    public void capture(long video, long comment, long sender, String content) {
        if (!enabled) return;
        try {
            List<ActivePlan> plans = db.query("""
                SELECT owner_id, video_ban_words FROM comment_watch_plan
                WHERE video_id=? AND owner_id<>? AND state='ACTIVE' AND ends_at>?
                """, (r, n) -> new ActivePlan(
                    r.getLong("owner_id"),
                    r.getString("video_ban_words")),
                video, sender, LocalDateTime.now(ZoneOffset.UTC));
            if (plans.isEmpty()) return;

            if (content == null) {
                db.update("INSERT INTO comment_watch_item(comment_id,video_id) VALUES (?,?)", comment, video);
                return;
            }

            ActivePlan plan = plans.get(0);
            LoadedCreatorConfig loaded = loadCreatorConfig(plan.ownerId());
            LinkedHashSet<String> mergedBans = new LinkedHashSet<>();
            mergedBans.addAll(loaded.fastConfig().customBanWords());
            mergedBans.addAll(CommentWatchGuard.parseWordList(plan.videoBanWords()));
            List<String> expandedBanWords = List.copyOf(mergedBans);
            CommentWatchFastPath.Decision decision = CommentWatchFastPath.evaluate(
                comment, content, loaded.fastConfig(), expandedBanWords);

            switch (decision.action()) {
                case AUTO_AT_CHAT -> db.update("""
                    INSERT INTO comment_watch_item(comment_id,video_id,state,category,primary_reason)
                    VALUES (?,?,'DISMISSED','MANUAL','AUTO_AT_CHAT')
                    """, comment, video);
                case FAST_PRAISE_IGNORE -> db.update("""
                    INSERT INTO comment_watch_item(comment_id,video_id,state,category,primary_reason)
                    VALUES (?,?,'DISMISSED','THANKS','FAST_PRAISE_IGNORE')
                    """, comment, video);
                case FAST_PRAISE_POOL -> db.update("""
                    INSERT INTO comment_watch_item(comment_id,video_id,state,category,draft,primary_reason)
                    VALUES (?,?,'REVIEW','THANKS',?,'FAST_PRAISE_POOL')
                    """, comment, video, decision.draft());
                case PASS_TO_MODEL -> db.update(
                    "INSERT INTO comment_watch_item(comment_id,video_id) VALUES (?,?)", comment, video);
            }
            if (decision.action() != CommentWatchFastPath.Action.PASS_TO_MODEL) {
                log.info("comment_watch_fast_path videoId={} ruleType={}", video, decision.action().name());
            }
        } catch (ConcurrencyFailureException e) {
            throw e;
        } catch (DataAccessException e) {
            log.warn("comment_watch_capture_failed videoId={} commentId={}", video, comment, e);
        }
    }

    private LoadedCreatorConfig loadCreatorConfig(long ownerId) {
        List<LoadedCreatorConfig> rows = db.query("""
            SELECT fast_praise_mode, fast_praise_whitelist_disabled, fast_praise_custom_words,
                   fast_praise_reply_pool, auto_filter_at_chat, custom_ban_words
            FROM comment_watch_creator_config
            WHERE user_id=?
            """, (r, n) -> new LoadedCreatorConfig(
                new CommentWatchFastPath.CreatorFastConfig(
                    r.getString("fast_praise_mode"),
                    Set.copyOf(CommentWatchGuard.parseWordList(r.getString("fast_praise_whitelist_disabled"))),
                    Set.copyOf(CommentWatchGuard.parseWordList(r.getString("fast_praise_custom_words"))),
                    CommentWatchGuard.parseWordList(r.getString("fast_praise_reply_pool")),
                    r.getInt("auto_filter_at_chat") != 0,
                    CommentWatchGuard.parseWordList(r.getString("custom_ban_words")))),
            ownerId);
        return rows.isEmpty()
            ? new LoadedCreatorConfig(CommentWatchFastPath.CreatorFastConfig.defaults())
            : rows.get(0);
    }

    // Stop and invalidate pending work under the same video lock used by reply publication.
    public void stop(long video) {
        if (!enabled) return;
        db.update("UPDATE comment_watch_plan SET state='STOPPED' WHERE video_id=?", video);
        db.update("""
            UPDATE comment_watch_item SET state='INVALID'
            WHERE video_id=? AND state IN ('PENDING','REVIEW','APPROVED','FAILED')
            """, video);
    }

    // Pause active watch without invalidating existing pending, reviewed, or queued items.
    public void pause(long video) {
        if (!enabled) return;
        db.update("UPDATE comment_watch_plan SET state='PAUSED' WHERE video_id=? AND state='ACTIVE'", video);
    }

    public void commentDeleted(long video, long comment) {
        commentsDeleted(video, List.of(comment));
    }

    public void commentsDeleted(long video, List<Long> comments) {
        if (!enabled || comments.isEmpty()) return;
        new NamedParameterJdbcTemplate(db).update("""
            UPDATE comment_watch_item SET state='INVALID'
            WHERE video_id=:video AND comment_id IN (:ids) AND state IN ('PENDING','REVIEW','APPROVED','FAILED')
            """, Map.of("video", video, "ids", comments));
    }
}
