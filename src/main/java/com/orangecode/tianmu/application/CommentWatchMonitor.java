package com.orangecode.tianmu.application;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds read-only, text-free operational monitoring aggregates for site administrators.
 * Note: cost numbers use reference unit rates per million tokens (not vendor invoice amounts),
 * and usage metrics cover background watch batches only (excluding interactive preview calls).
 */
final class CommentWatchMonitor {
    static final int MIN_ADOPTION_SAMPLE = 5;
    static final int MAX_ROWS = 200;

    // Reference estimation prices (unitless display estimate, 1.0 / 2.0 per 1M tokens)
    private static final double INPUT_COST_PER_MILLION_TOKENS = 1.0;
    private static final double OUTPUT_COST_PER_MILLION_TOKENS = 2.0;

    private static final String TRIM_WS_REGEX =
        "'^[ \\t\\r\\n\u000B\u000C\u001C-\u001F\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]+|"
            + "[ \\t\\r\\n\u000B\u000C\u001C-\u001F\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]+$'";

    static final String DIRECT_MATCH_SQL =
        "CASE WHEN i.draft IS NOT NULL AND i.approved_text IS NOT NULL"
            + " AND REGEXP_REPLACE(i.draft, " + TRIM_WS_REGEX + ", '')"
            + " = REGEXP_REPLACE(i.approved_text, " + TRIM_WS_REGEX + ", '')"
            + " THEN 1 ELSE 0 END";

    private CommentWatchMonitor() {
    }

    private static final class Bucket {
        final String key;
        final String videoId;
        final long videoIdNum;
        String label;
        int totalPrimary;
        int draftCovered;
        int fastPathSaved;
        int directAdopted;
        int editedAdopted;
        int draftDismissed;
        int safetyBlocked;
        int negativeBlocked;
        int questionManual;
        int highRiskTotal;
        int modelBatchCount;
        long batchComments;
        long promptTokens;
        long completionTokens;
        long totalDurationMs;
        int fallbackCount;
        long queued, withdrawn, failed, eligible, sent, onTime;

        Bucket(String key, String videoId, long videoIdNum, String label) {
            this.key = key;
            this.videoId = videoId;
            this.videoIdNum = videoIdNum;
            this.label = label;
        }
    }

    static CommentWatch.AdminMonitorReport buildReport(
            JdbcTemplate db,
            String normalizedRange,
            String normalizedGroupBy,
            LocalDateTime utcCutoff,
            long offsetSeconds,
            LocalDateTime commentCutoff, LocalDateTime utcNow) {
        Bucket total = new Bucket("ALL", null, 0L, "ALL");
        Map<String, Bucket> groups = new LinkedHashMap<>();

        queryItemBuckets(db, normalizedGroupBy, utcCutoff, offsetSeconds, commentCutoff, total, groups);
        queryUsageBuckets(db, normalizedGroupBy, utcCutoff, offsetSeconds, total, groups);

        queryDelivery(db, normalizedGroupBy, utcCutoff, offsetSeconds, utcNow, total, groups);

        List<Bucket> sortedBuckets = new ArrayList<>(groups.values());
        if ("day".equals(normalizedGroupBy)) {
            sortedBuckets.sort(Comparator.comparing((Bucket b) -> "UNKNOWN".equals(b.key))
                .thenComparing(Comparator.comparing((Bucket b) -> b.key).reversed()));
        } else {
            sortedBuckets.sort(Comparator.comparingInt((Bucket b) -> b.totalPrimary).reversed()
                .thenComparing(Comparator.comparingInt((Bucket b) -> b.modelBatchCount).reversed())
                .thenComparing(Comparator.comparingLong((Bucket b) -> b.videoIdNum).reversed()));
        }

        // Compute summary over all buckets before capping returned rows for display safety.
        int rowCount = Math.min(sortedBuckets.size(), MAX_ROWS);
        List<CommentWatch.AdminMonitorRow> rows = new ArrayList<>(rowCount);
        for (int idx = 0; idx < rowCount; idx++) {
            rows.add(toRow(sortedBuckets.get(idx)));
        }

        return new CommentWatch.AdminMonitorReport(
            normalizedRange,
            normalizedGroupBy,
            toSummary(total),
            rows,
            true);
    }

    private static void queryItemBuckets(
            JdbcTemplate db,
            String normalizedGroupBy,
            LocalDateTime utcCutoff,
            long offsetSeconds,
            LocalDateTime commentCutoff,
            Bucket total,
            Map<String, Bucket> groups) {
        StringBuilder sql = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if ("day".equals(normalizedGroupBy)) {
            sql.append("""
                SELECT t.bucket_day,
                       COUNT(*) AS total_primary,
                       COALESCE(SUM(t.has_draft), 0) AS draft_covered,
                       COALESCE(SUM(t.fast_saved), 0) AS fast_path_saved,
                       COALESCE(SUM(CASE WHEN t.has_draft = 1 AND t.state = 'DISMISSED' THEN 1 ELSE 0 END), 0) AS draft_dismissed,
                       COALESCE(SUM(CASE WHEN t.has_draft = 1 AND t.state IN ('SENT','APPROVED') AND t.direct_match = 1 THEN 1 ELSE 0 END), 0) AS direct_adopted,
                       COALESCE(SUM(CASE WHEN t.has_draft = 1 AND t.state IN ('SENT','APPROVED') AND t.direct_match = 0 THEN 1 ELSE 0 END), 0) AS edited_adopted,
                       COALESCE(SUM(t.is_safety), 0) AS safety_blocked,
                       COALESCE(SUM(t.is_negative), 0) AS negative_blocked,
                       COALESCE(SUM(t.is_question), 0) AS question_manual,
                       COALESCE(SUM(CASE WHEN t.is_safety = 1 OR t.is_negative = 1 OR t.is_question = 1 THEN 1 ELSE 0 END), 0) AS high_risk_total
                FROM (
                    SELECT CAST(CASE
                               WHEN c.create_time IS NOT NULL THEN c.create_time
                               WHEN p.started_at IS NOT NULL THEN TIMESTAMPADD(SECOND, ?, p.started_at)
                               ELSE NULL
                           END AS DATE) AS bucket_day,
                           i.state,
                           CASE WHEN i.draft IS NOT NULL THEN 1 ELSE 0 END AS has_draft,
                           CASE WHEN i.primary_reason IN ('AUTO_AT_CHAT','FAST_PRAISE_IGNORE','FAST_PRAISE_POOL') THEN 1 ELSE 0 END AS fast_saved,
                           """).append(DIRECT_MATCH_SQL).append("""
                            AS direct_match,
                           CASE WHEN i.primary_reason = 'SAFETY' OR i.secondary_reason = 'SAFETY' THEN 1 ELSE 0 END AS is_safety,
                           CASE WHEN i.primary_reason = 'NEGATIVE' OR i.secondary_reason = 'NEGATIVE' THEN 1 ELSE 0 END AS is_negative,
                           CASE WHEN i.primary_reason = 'QUESTION' OR i.secondary_reason = 'QUESTION' THEN 1 ELSE 0 END AS is_question
                    FROM comment_watch_item i
                    LEFT JOIN comment_watch_plan p ON p.video_id = i.video_id
                    LEFT JOIN comment c ON c.comment_id = i.comment_id AND c.video_id = i.video_id
                """);
            args.add(offsetSeconds);
            appendItemCutoff(sql, args, utcCutoff, commentCutoff);
            sql.append(") t GROUP BY t.bucket_day");
        } else {
            sql.append("""
                SELECT i.video_id,
                       MAX(v.title) AS video_title,
                       COUNT(*) AS total_primary,
                       COALESCE(SUM(CASE WHEN i.draft IS NOT NULL THEN 1 ELSE 0 END), 0) AS draft_covered,
                       COALESCE(SUM(CASE WHEN i.primary_reason IN ('AUTO_AT_CHAT','FAST_PRAISE_IGNORE','FAST_PRAISE_POOL') THEN 1 ELSE 0 END), 0) AS fast_path_saved,
                       COALESCE(SUM(CASE WHEN i.draft IS NOT NULL AND i.state = 'DISMISSED' THEN 1 ELSE 0 END), 0) AS draft_dismissed,
                       COALESCE(SUM(CASE WHEN i.draft IS NOT NULL AND i.state IN ('SENT','APPROVED') AND (""").append(DIRECT_MATCH_SQL).append("""
                                        ) = 1 THEN 1 ELSE 0 END), 0) AS direct_adopted,
                       COALESCE(SUM(CASE WHEN i.draft IS NOT NULL AND i.state IN ('SENT','APPROVED') AND (""").append(DIRECT_MATCH_SQL).append("""
                                        ) = 0 THEN 1 ELSE 0 END), 0) AS edited_adopted,
                       COALESCE(SUM(CASE WHEN i.primary_reason = 'SAFETY' OR i.secondary_reason = 'SAFETY' THEN 1 ELSE 0 END), 0) AS safety_blocked,
                       COALESCE(SUM(CASE WHEN i.primary_reason = 'NEGATIVE' OR i.secondary_reason = 'NEGATIVE' THEN 1 ELSE 0 END), 0) AS negative_blocked,
                       COALESCE(SUM(CASE WHEN i.primary_reason = 'QUESTION' OR i.secondary_reason = 'QUESTION' THEN 1 ELSE 0 END), 0) AS question_manual,
                       COALESCE(SUM(CASE WHEN i.primary_reason IN ('SAFETY','NEGATIVE','QUESTION')
                                          OR i.secondary_reason IN ('SAFETY','NEGATIVE','QUESTION')
                                         THEN 1 ELSE 0 END), 0) AS high_risk_total
                FROM comment_watch_item i
                LEFT JOIN comment_watch_plan p ON p.video_id = i.video_id
                LEFT JOIN video v ON v.video_id = i.video_id AND v.is_delete = 0 AND v.status = 2
                LEFT JOIN comment c ON c.comment_id = i.comment_id AND c.video_id = i.video_id
                """);
            appendItemCutoff(sql, args, utcCutoff, commentCutoff);
            sql.append(" GROUP BY i.video_id");
        }

        db.query(sql.toString(), rs -> {
            Bucket bucket = resolveBucket(rs, normalizedGroupBy, groups);
            int totalPrimary = rs.getInt("total_primary");
            int draftCovered = rs.getInt("draft_covered");
            int fastPathSaved = rs.getInt("fast_path_saved");
            int draftDismissed = rs.getInt("draft_dismissed");
            int directAdopted = rs.getInt("direct_adopted");
            int editedAdopted = rs.getInt("edited_adopted");
            int safetyBlocked = rs.getInt("safety_blocked");
            int negativeBlocked = rs.getInt("negative_blocked");
            int questionManual = rs.getInt("question_manual");
            int highRiskTotal = rs.getInt("high_risk_total");

            for (Bucket b : new Bucket[]{total, bucket}) {
                b.totalPrimary += totalPrimary;
                b.draftCovered += draftCovered;
                b.fastPathSaved += fastPathSaved;
                b.draftDismissed += draftDismissed;
                b.directAdopted += directAdopted;
                b.editedAdopted += editedAdopted;
                b.safetyBlocked += safetyBlocked;
                b.negativeBlocked += negativeBlocked;
                b.questionManual += questionManual;
                b.highRiskTotal += highRiskTotal;
            }
        }, args.toArray());
    }

    private static void queryUsageBuckets(
            JdbcTemplate db,
            String normalizedGroupBy,
            LocalDateTime utcCutoff,
            long offsetSeconds,
            Bucket total,
            Map<String, Bucket> groups) {
        StringBuilder sql = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if ("day".equals(normalizedGroupBy)) {
            sql.append("""
                SELECT t.bucket_day,
                       COUNT(*) AS model_batch_count,
                       COALESCE(SUM(t.batch_size), 0) AS batch_comments,
                       COALESCE(SUM(t.prompt_tokens), 0) AS prompt_tokens,
                       COALESCE(SUM(t.completion_tokens), 0) AS completion_tokens,
                       COALESCE(SUM(t.duration_ms), 0) AS total_duration_ms,
                       COALESCE(SUM(t.fallback_used), 0) AS fallback_count
                FROM (
                    SELECT CAST(CASE
                               WHEN u.created_at IS NOT NULL THEN TIMESTAMPADD(SECOND, ?, u.created_at)
                               ELSE NULL
                           END AS DATE) AS bucket_day,
                           CASE WHEN u.batch_size > 0 THEN u.batch_size ELSE 0 END AS batch_size,
                           CASE WHEN u.prompt_tokens > 0 THEN u.prompt_tokens ELSE 0 END AS prompt_tokens,
                           CASE WHEN u.completion_tokens > 0 THEN u.completion_tokens ELSE 0 END AS completion_tokens,
                           CASE WHEN u.duration_ms > 0 THEN u.duration_ms ELSE 0 END AS duration_ms,
                           CASE WHEN u.fallback_used <> 0 THEN 1 ELSE 0 END AS fallback_used
                    FROM comment_watch_usage_log u
                """);
            args.add(offsetSeconds);
            if (utcCutoff != null) {
                sql.append(" WHERE u.created_at >= ?");
                args.add(utcCutoff);
            }
            sql.append(") t GROUP BY t.bucket_day");
        } else {
            sql.append("""
                SELECT u.video_id,
                       MAX(v.title) AS video_title,
                       COUNT(*) AS model_batch_count,
                       COALESCE(SUM(CASE WHEN u.batch_size > 0 THEN u.batch_size ELSE 0 END), 0) AS batch_comments,
                       COALESCE(SUM(CASE WHEN u.prompt_tokens > 0 THEN u.prompt_tokens ELSE 0 END), 0) AS prompt_tokens,
                       COALESCE(SUM(CASE WHEN u.completion_tokens > 0 THEN u.completion_tokens ELSE 0 END), 0) AS completion_tokens,
                       COALESCE(SUM(CASE WHEN u.duration_ms > 0 THEN u.duration_ms ELSE 0 END), 0) AS total_duration_ms,
                       COALESCE(SUM(CASE WHEN u.fallback_used <> 0 THEN 1 ELSE 0 END), 0) AS fallback_count
                FROM comment_watch_usage_log u
                LEFT JOIN video v ON v.video_id = u.video_id AND v.is_delete = 0 AND v.status = 2
                """);
            if (utcCutoff != null) {
                sql.append(" WHERE u.created_at >= ?");
                args.add(utcCutoff);
            }
            sql.append(" GROUP BY u.video_id");
        }

        db.query(sql.toString(), rs -> {
            Bucket bucket = resolveBucket(rs, normalizedGroupBy, groups);
            int modelBatchCount = rs.getInt("model_batch_count");
            long batchComments = rs.getLong("batch_comments");
            long promptTokens = rs.getLong("prompt_tokens");
            long completionTokens = rs.getLong("completion_tokens");
            long totalDurationMs = rs.getLong("total_duration_ms");
            int fallbackCount = rs.getInt("fallback_count");

            for (Bucket b : new Bucket[]{total, bucket}) {
                b.modelBatchCount += modelBatchCount;
                b.batchComments += batchComments;
                b.promptTokens += promptTokens;
                b.completionTokens += completionTokens;
                b.totalDurationMs += totalDurationMs;
                b.fallbackCount += fallbackCount;
            }
        }, args.toArray());
    }

    // One row per reply (unique reply_id). Retry scheduling never changes the cohort.
    private static void queryDelivery(JdbcTemplate db, String groupBy, LocalDateTime cutoff,
            long offset, LocalDateTime now, Bucket total, Map<String, Bucket> groups) {
        boolean day = "day".equals(groupBy);
        String dimension = day
            ? "CAST(TIMESTAMPADD(SECOND, ?, i.queued_at) AS DATE) AS bucket_day"
            : "i.video_id, MAX(v.title) AS video_title";
        String sql = "SELECT " + dimension + """
            , COUNT(*) AS queued,
              SUM(CASE WHEN i.withdrawn_at IS NOT NULL THEN 1 ELSE 0 END) AS withdrawn,
              SUM(CASE WHEN i.state='FAILED' THEN 1 ELSE 0 END) AS failed,
              SUM(CASE WHEN i.delivered_at IS NOT NULL THEN 1 ELSE 0 END) AS sent,
              SUM(CASE WHEN i.withdrawn_at IS NULL AND i.queued_at <= ? THEN 1 ELSE 0 END) AS eligible,
              SUM(CASE WHEN i.withdrawn_at IS NULL AND i.queued_at <= ?
                       AND i.delivered_at BETWEEN i.queued_at AND TIMESTAMPADD(HOUR, 24, i.queued_at)
                       THEN 1 ELSE 0 END) AS on_time
            FROM comment_watch_item i LEFT JOIN video v ON v.video_id=i.video_id
            WHERE i.reply_id IS NOT NULL AND i.queued_at <= ?
            """ + (cutoff == null ? "" : " AND i.queued_at >= ?")
                + (day ? " GROUP BY bucket_day" : " GROUP BY i.video_id");
        List<Object> args = new ArrayList<>();
        if (day) args.add(offset);
        args.add(now.minusHours(24));
        args.add(now.minusHours(24));
        args.add(now);
        if (cutoff != null) args.add(cutoff);
        db.query(sql, rs -> {
            Bucket bucket = resolveBucket(rs, groupBy, groups);
            for (Bucket b : new Bucket[]{total, bucket}) {
                b.queued += rs.getLong("queued");
                b.withdrawn += rs.getLong("withdrawn");
                b.failed += rs.getLong("failed");
                b.sent += rs.getLong("sent");
                b.eligible += rs.getLong("eligible");
                b.onTime += rs.getLong("on_time");
            }
        }, args.toArray());
    }

    private static CommentWatch.DeliveryMetrics delivery(Bucket b) {
        double cost = computeRawCost(b.promptTokens, b.completionTokens);
        return new CommentWatch.DeliveryMetrics(b.queued, b.withdrawn, b.failed,
            b.queued - b.withdrawn - b.eligible, b.eligible, b.sent, b.onTime,
            b.eligible == 0 ? null : roundOneDecimal(100.0 * b.onTime / b.eligible),
            cost, b.sent == 0 ? null : cost * 100.0 / b.sent,
            false, false);
    }

    private static void appendItemCutoff(StringBuilder sql, List<Object> args,
                                         LocalDateTime utcCutoff, LocalDateTime commentCutoff) {
        if (utcCutoff != null) {
            sql.append("""
                WHERE ((c.create_time IS NOT NULL AND c.create_time >= ?)
                    OR (c.create_time IS NULL AND p.started_at IS NOT NULL AND p.started_at >= ?))
                """);
            args.add(commentCutoff);
            args.add(utcCutoff);
        }
    }

    private static Bucket resolveBucket(java.sql.ResultSet rs, String normalizedGroupBy,
                                        Map<String, Bucket> groups) throws java.sql.SQLException {
        if ("day".equals(normalizedGroupBy)) {
            LocalDate bucketDay = rs.getObject("bucket_day", LocalDate.class);
            String key = bucketDay != null ? bucketDay.toString() : "UNKNOWN";
            String label = bucketDay != null ? key : "未知日期";
            return groups.computeIfAbsent(key, k -> new Bucket(k, null, 0L, label));
        }
        long videoId = rs.getLong("video_id");
        String videoTitle = rs.getString("video_title");
        String key = Long.toString(videoId);
        String label = (videoTitle != null && !videoTitle.isBlank()) ? videoTitle : ("视频 #" + videoId);
        Bucket bucket = groups.computeIfAbsent(key, k -> new Bucket(k, key, videoId, label));
        if (videoTitle != null && !videoTitle.isBlank()) {
            bucket.label = videoTitle;
        }
        return bucket;
    }

    private static CommentWatch.AdminMonitorRow toRow(Bucket b) {
        int denom = b.directAdopted + b.editedAdopted + b.draftDismissed;
        boolean insufficient = denom < MIN_ADOPTION_SAMPLE;
        Double directRate = insufficient ? null : roundOneDecimal(b.directAdopted * 100.0 / denom);
        Double editedRate = insufficient ? null : roundOneDecimal(b.editedAdopted * 100.0 / denom);
        Double dismissedRate = insufficient ? null : roundOneDecimal(b.draftDismissed * 100.0 / denom);
        int avgMs = b.modelBatchCount == 0 ? 0 : (int) Math.round((double) b.totalDurationMs / b.modelBatchCount);
        double rowCost = roundTwoDecimals(computeRawCost(b.promptTokens, b.completionTokens));
        return new CommentWatch.AdminMonitorRow(
            b.key,
            b.videoId,
            b.label,
            b.totalPrimary,
            b.draftCovered,
            b.fastPathSaved,
            b.directAdopted,
            b.editedAdopted,
            b.draftDismissed,
            denom,
            directRate,
            editedRate,
            dismissedRate,
            insufficient,
            b.highRiskTotal,
            b.safetyBlocked,
            b.negativeBlocked,
            b.questionManual,
            b.modelBatchCount,
            clampInt(b.promptTokens),
            clampInt(b.completionTokens),
            avgMs,
            b.fallbackCount,
            rowCost, delivery(b));
    }

    private static CommentWatch.AdminMonitorSummary toSummary(Bucket total) {
        int totalDenom = total.directAdopted + total.editedAdopted + total.draftDismissed;
        boolean totalInsufficient = totalDenom < MIN_ADOPTION_SAMPLE;
        Double totalDirectRate = totalInsufficient ? null : roundOneDecimal(total.directAdopted * 100.0 / totalDenom);
        Double totalEditedRate = totalInsufficient ? null : roundOneDecimal(total.editedAdopted * 100.0 / totalDenom);
        Double totalDismissedRate = totalInsufficient ? null : roundOneDecimal(total.draftDismissed * 100.0 / totalDenom);
        int totalAvgMs = total.modelBatchCount == 0
            ? 0 : (int) Math.round((double) total.totalDurationMs / total.modelBatchCount);
        double totalFallbackRate = total.modelBatchCount == 0
            ? 0.0 : roundOneDecimal(total.fallbackCount * 100.0 / total.modelBatchCount);
        double totalRawCost = computeRawCost(total.promptTokens, total.completionTokens);
        // Cost denominator matches the usage-log source (actual reviewed batch comments) so
        // cross-window re-reviews cannot artificially inflate cost per 1,000 comments.
        double costPerThousand = total.batchComments == 0
            ? 0.0 : roundTwoDecimals(totalRawCost * 1000.0 / total.batchComments);
        return new CommentWatch.AdminMonitorSummary(
            total.totalPrimary,
            total.draftCovered,
            total.fastPathSaved,
            total.directAdopted,
            total.editedAdopted,
            total.draftDismissed,
            totalDenom,
            totalDirectRate,
            totalEditedRate,
            totalDismissedRate,
            totalInsufficient,
            total.safetyBlocked,
            total.negativeBlocked,
            total.questionManual,
            total.highRiskTotal,
            total.modelBatchCount,
            clampInt(total.promptTokens),
            clampInt(total.completionTokens),
            totalAvgMs,
            total.fallbackCount,
            totalFallbackRate,
            costPerThousand, delivery(total));
    }

    private static double computeRawCost(long promptTokens, long completionTokens) {
        return (Math.max(0L, promptTokens) * INPUT_COST_PER_MILLION_TOKENS
            + Math.max(0L, completionTokens) * OUTPUT_COST_PER_MILLION_TOKENS) / 1_000_000.0;
    }

    private static int clampInt(long value) {
        if (value <= 0L) return 0;
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    private static double roundOneDecimal(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static double roundTwoDecimals(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
