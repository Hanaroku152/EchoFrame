package com.orangecode.tianmu.application;

import cn.hutool.core.util.IdUtil;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.constants.SnowflakeConstant;
import com.orangecode.tianmu.exception.BusinessException;
import com.orangecode.tianmu.model.dto.video.CreateCommentRequest;
import com.orangecode.tianmu.model.vo.video.CommentResponse;
import com.orangecode.tianmu.service.CommentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

@Service
public class CommentWatch {
    private static final Logger log = LoggerFactory.getLogger(CommentWatch.class);
    private static final int BATCH_SIZE = 32;
    private static final int PAGE_SIZE = 20;
    private static final int MAX_BATCH_MUTATION = 20;
    private static final int MAX_BATCH_DISMISS_ALL = 200;
    private static final Duration WINDOW = Duration.ofHours(72);
    private static final Duration GRACE_WINDOW = Duration.ofSeconds(10);
    private static final Set<String> THANKS = Set.of(
        "谢谢", "谢谢分享", "感谢分享", "感谢", "谢谢up", "感谢up",
        "太棒了", "讲得真好", "辛苦了", "thanks", "thank you");
    private static final String THANKS_DRAFT = "谢谢你的支持，很高兴这期视频对你有帮助！";
    private static final Pattern TRAILING_PUNCT = Pattern.compile("[\\p{P}\\p{Z}]+$");
    private static final String MANUAL_PRIORITY_ORDER = """
        CASE
            WHEN i.primary_reason IN ('SAFETY','NEGATIVE') THEN 1
            WHEN i.primary_reason = 'QUESTION' THEN 2
            WHEN i.primary_reason IS NULL THEN 3
            WHEN i.primary_reason = 'UNDECIDED' THEN 4
            WHEN i.primary_reason = 'CHAT' THEN 5
            ELSE 4
        END ASC, i.comment_id DESC""";

    public record Counts(int failed, int manual, int draft, int history, int pending, int chat, int playerReplied) {}
    public record GraceBatch(String batchKey, String graceEndsAt, List<String> commentIds, int count) {}
    public record Item(String commentId, String content, String state, String category,
                       String draft, String approvedText, String replyId,
                       String authorNickname, String createdAt,
                       boolean playerReplied, String playerReplyText, String playerReplyAt,
                       int sendAttempts, String failReason, String sendAfter,
                       String primaryReason, String secondaryReason) {}
    public record Page(boolean available, String videoTitle, boolean published, String state,
                       String endsAt, String nextRunAt, List<Item> items, String nextBefore,
                       String activeTab, Counts counts, List<GraceBatch> activeBatches,
                       boolean hasMore, int page) {}
    public record OverviewSummary(int activeVideoCount, int totalPendingCount, int totalFailedCount,
                                  int totalManualCount, int totalDraftCount) {}
    public record WatchedVideoItem(String videoId, String title, String coverUrl, double durationSeconds,
                                   String watchState, String watchEndsAt, int failedCount, int manualCount,
                                   int draftCount, String latestCommentAt) {}
    public record VideoOverview(boolean available, OverviewSummary summary, List<WatchedVideoItem> items, boolean admin) {
        public VideoOverview(boolean available, OverviewSummary summary, List<WatchedVideoItem> items) {
            this(available, summary, items, false);
        }
    }
    public record CreatorConfigInput(
            String domainTemplate,
            String toneStyle,
            String selfCall,
            String audienceCall,
            List<String> styleFlags,
            String extraHabit,
            List<String> riskPackFlags,
            List<String> customBanWords,
            String fastPraiseMode,
            List<String> fastPraiseWhitelistDisabled,
            List<String> fastPraiseCustomWords,
            List<String> fastPraiseReplyPool,
            Boolean autoFilterAtChat,
            Boolean autoEnableNewVideo) {}
    public record CreatorConfigView(
            String domainTemplate,
            String toneStyle,
            String selfCall,
            String audienceCall,
            List<String> styleFlags,
            String extraHabit,
            List<String> riskPackFlags,
            List<String> customBanWords,
            String fastPraiseMode,
            List<String> fastPraiseWhitelistDisabled,
            List<String> fastPraiseCustomWords,
            List<String> fastPraiseReplyPool,
            boolean autoFilterAtChat,
            boolean autoEnableNewVideo,
            String autoEnableSince,
            List<String> builtinPraiseWords,
            List<String> defaultReplyPool,
            List<CommentWatchPersona.RiskPack> riskPacks,
            int promptCharsCount,
            int promptCharsLimit,
            int previewRemainingToday,
            int previewCooldownSeconds,
            List<CommentWatchPersona.ConflictItem> conflicts,
            boolean available) {
        public CreatorConfigView(
                String domainTemplate, String toneStyle, String selfCall, String audienceCall,
                List<String> styleFlags, String extraHabit, List<String> riskPackFlags, List<String> customBanWords,
                String fastPraiseMode, List<String> fastPraiseWhitelistDisabled, List<String> fastPraiseCustomWords,
                List<String> fastPraiseReplyPool, boolean autoFilterAtChat, boolean autoEnableNewVideo,
                String autoEnableSince, List<String> builtinPraiseWords, List<String> defaultReplyPool,
                List<CommentWatchPersona.RiskPack> riskPacks, int promptCharsCount, int promptCharsLimit,
                int previewRemainingToday, int previewCooldownSeconds,
                List<CommentWatchPersona.ConflictItem> conflicts) {
            this(domainTemplate, toneStyle, selfCall, audienceCall, styleFlags, extraHabit, riskPackFlags,
                customBanWords, fastPraiseMode, fastPraiseWhitelistDisabled, fastPraiseCustomWords,
                fastPraiseReplyPool, autoFilterAtChat, autoEnableNewVideo, autoEnableSince, builtinPraiseWords,
                defaultReplyPool, riskPacks, promptCharsCount, promptCharsLimit, previewRemainingToday,
                previewCooldownSeconds, conflicts, true);
        }
    }
    public record VideoConfigInput(
            String videoStance,
            String videoContextNote,
            List<String> videoBanWords) {}
    public record VideoConfigView(
            String videoId,
            boolean hasPlan,
            String videoStance,
            String videoContextNote,
            List<String> videoBanWords,
            int accountPromptChars,
            int videoPromptChars,
            int mergedPromptChars,
            int promptCharsLimit,
            boolean accountHasBizPromo,
            List<CommentWatchPersona.ConflictItem> conflicts,
            int previewRemainingToday,
            int previewCooldownSeconds,
            boolean available) {
        public VideoConfigView(
                String videoId, boolean hasPlan, String videoStance, String videoContextNote,
                List<String> videoBanWords, int accountPromptChars, int videoPromptChars, int mergedPromptChars,
                int promptCharsLimit, boolean accountHasBizPromo, List<CommentWatchPersona.ConflictItem> conflicts,
                int previewRemainingToday, int previewCooldownSeconds) {
            this(videoId, hasPlan, videoStance, videoContextNote, videoBanWords, accountPromptChars, videoPromptChars,
                mergedPromptChars, promptCharsLimit, accountHasBizPromo, conflicts, previewRemainingToday,
                previewCooldownSeconds, true);
        }
    }
    public record PreviewRequest(
            String domainTemplate,
            String toneStyle,
            String selfCall,
            String audienceCall,
            List<String> styleFlags,
            String extraHabit,
            List<String> riskPackFlags,
            List<String> customBanWords,
            String fastPraiseMode,
            List<String> fastPraiseWhitelistDisabled,
            List<String> fastPraiseCustomWords,
            List<String> fastPraiseReplyPool,
            Boolean autoFilterAtChat,
            Boolean autoEnableNewVideo,
            String videoId,
            String videoStance,
            String videoContextNote,
            List<String> videoBanWords) {}
    public record PreviewSample(
            String label,
            String commentText,
            String outcomeType,
            String reasonCode,
            String draft,
            String blockedBy) {}
    public record PreviewResult(
            String mode,
            String notice,
            int remainingToday,
            int cooldownSeconds,
            List<PreviewSample> samples) {}
    public record DeliveryMetrics(
            long queued, long withdrawn, long failed, long observing, long eligible,
            long sent, long sentWithin24h, Double successRate24h,
            double backgroundEstimatedCost, Double backgroundCostPer100Sent,
            boolean previewUsageAvailable, boolean invoiceAvailable) {}
    public record AdminMonitorSummary(
            int totalPrimaryComments,
            int draftCoveredCount,
            int fastPathSavedCount,
            int directAdoptedCount,
            int editedAdoptedCount,
            int draftDismissedCount,
            int adoptionDenominator,
            Double directAdoptionRate,
            Double editedAdoptionRate,
            Double dismissedRate,
            boolean sampleInsufficient,
            int safetyBlockedCount,
            int negativeBlockedCount,
            int questionManualCount,
            int highRiskTotalCount,
            int modelBatchCount,
            int promptTokens,
            int completionTokens,
            int avgDurationMs,
            int fallbackCount,
            double fallbackRate,
            double estimatedCostPerThousand, DeliveryMetrics delivery) {}
    public record AdminMonitorRow(
            String key,
            String videoId,
            String label,
            int totalPrimaryComments,
            int draftCoveredCount,
            int fastPathSavedCount,
            int directAdoptedCount,
            int editedAdoptedCount,
            int draftDismissedCount,
            int adoptionDenominator,
            Double directAdoptionRate,
            Double editedAdoptionRate,
            Double dismissedRate,
            boolean sampleInsufficient,
            int highRiskTotalCount,
            int safetyBlockedCount,
            int negativeBlockedCount,
            int questionManualCount,
            int modelBatchCount,
            int promptTokens,
            int completionTokens,
            int avgDurationMs,
            int fallbackCount,
            double estimatedCost, DeliveryMetrics delivery) {}
    public record AdminMonitorReport(
            String range,
            String groupBy,
            AdminMonitorSummary summary,
            List<AdminMonitorRow> rows,
            boolean available) {
        public AdminMonitorReport(
                String range,
                String groupBy,
                AdminMonitorSummary summary,
                List<AdminMonitorRow> rows) {
            this(range, groupBy, summary, rows, true);
        }
    }
    public record ReplyResult(String replyId, String commentId, String videoId, String content, String createdAt) {}
    public record BatchApproveInput(String commentId, String text) {}
    public record SkippedItem(String commentId, String reason) {}
    public record BatchApproveResult(int queuedCount, List<String> queuedIds, String graceEndsAt,
                                     List<SkippedItem> skippedItems, String batchKey) {
        public BatchApproveResult(int queuedCount, List<String> queuedIds, String graceEndsAt,
                                  List<SkippedItem> skippedItems) {
            this(queuedCount, queuedIds, graceEndsAt, skippedItems, graceEndsAt);
        }
    }
    public record BatchDismissResult(int dismissedCount, List<String> dismissedIds,
                                     String batchKey, String graceEndsAt) {
        public BatchDismissResult(int dismissedCount, List<String> dismissedIds) {
            this(dismissedCount, dismissedIds, null, null);
        }
    }
    public record BatchUndoResult(int revertedCount, int alreadySentCount, int skippedCount) {
        public BatchUndoResult(int revertedCount, int alreadySentCount) {
            this(revertedCount, alreadySentCount, 0);
        }
    }
    public record PendingImpact(int activePendingCount) {}
    public record StopResult(String state, int preservedPendingCount, int activeBatchCount) {}
    public record RetryResult(String commentId, String state, String replyId) {}
    public record DeliveryStatus(String commentId, String state, String replyId, String approvedText) {}
    public record RetractResult(String commentId, String state, int deletedReplyCount, boolean alreadyRetracted) {}
    public record AdoptionSummary(int directAdoptedCount, int editedAdoptedCount, int draftDismissedCount,
                                  int denominator, Double directAdoptionRate, Double editedAdoptionRate,
                                  Double dismissedRate, boolean sampleInsufficient) {}
    public record Delivery(long videoId, long commentId, int attempts, LocalDateTime sendAfter) {
        public Delivery(long videoId, long commentId, int attempts) {
            this(videoId, commentId, attempts, null);
        }
    }

    private record Video(long ownerId, String title, String description, int status, boolean deleted) {
        boolean published() { return status == 2 && !deleted; }
    }
    private record Plan(long ownerId, String state, LocalDateTime startedAt, LocalDateTime endsAt,
                        LocalDateTime nextRunAt, String videoStance, String videoContextNote, String videoBanWords) {
        boolean active() { return state.equals("ACTIVE"); }
    }
    record VideoContext(String title, String description, String persona) {
        VideoContext(String title, String description) {
            this(title, description, null);
        }
    }
    private record StoredCreatorConfig(
            CommentWatchPersona.NormalizedAccountConfig config,
            LocalDateTime autoEnableSince,
            int previewCountToday,
            LocalDate previewDate,
            LocalDateTime lastPreviewAt,
            boolean exists) {}
    private record PreviewQuotaRow(int previewCountToday, LocalDate previewDate, LocalDateTime lastPreviewAt) {}
    private record PreviewReservation(int remainingToday, LocalDate reservedDate) {}
    private record QuotaSnapshot(int remainingToday, int cooldownSeconds) {}
    private record AutoEnableState(boolean enabled, boolean autoFilterAtChat, LocalDateTime since) {
        AutoEnableState(boolean enabled, LocalDateTime since) {
            this(enabled, false, since);
        }
    }
    record Pending(long commentId, String content) {}
    record ReviewBatch(long ownerId, LocalDateTime startedAt, LocalDateTime nextRunAt, VideoContext video, List<Pending> items) {}
    enum SuggestionType { REPLY, MANUAL }
    record Suggestion(SuggestionType type, String draft, String primaryReason, String secondaryReason) {
        Suggestion(SuggestionType type, String draft) {
            this(type, draft, null, null);
        }
    }
    private record Approval(String state, String category, String text, Long replyId, int attempts, LocalDateTime sendAfter) {}
    private record ReplyOwnerRow(long videoId, long parentCommentId, long userId) {}
    private record RawItem(long commentId, String content, String state, String category,
                           String draft, String approvedText, Long replyId,
                           int sendAttempts, LocalDateTime sendAfter,
                           String authorNickname, LocalDateTime createdAt,
                           String primaryReason, String secondaryReason) {}
    private record OwnerReply(long replyId, String content, LocalDateTime createdAt) {}
    private record ParsedApprove(long commentId, String reply) {}
    private record VideoOverviewRow(long videoId, String title, String coverUrl, double duration,
                                    String watchState, LocalDateTime watchEndsAt) {}
    private record VideoItemAgg(int failed, int manual, int draft, long latestPendingId, LocalDateTime latestAt) {}

    static final class InvalidatedCommentException extends BusinessException {
        InvalidatedCommentException(String message) {
            super(ErrorCode.OPERATION_ERROR, message);
        }
    }

    private record RetryableFailureState(int count, LocalDateTime lastAt) {}
    private final JdbcTemplate db;
    private final CommentWatchInbox inbox;
    private final CommentService comments;
    private final CommentWatchModel model;
    private final ZoneId commentStorageZone;
    private final Set<String> activeUserStates;
    private final ConcurrentHashMap<Long, RetryableFailureState> unsavedZeroTokenFailures = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, LocalDateTime> lastAllocatedGraceEnd = new ConcurrentHashMap<>();
    private final AtomicLong lastGracePruneNanos = new AtomicLong(0L);

    public CommentWatch(JdbcTemplate db, CommentWatchInbox inbox, CommentService comments) {
        this(db, inbox, comments, null, ZoneOffset.UTC, Set.of("normal"));
    }

    public CommentWatch(JdbcTemplate db, CommentWatchInbox inbox, CommentService comments,
                        @Nullable CommentWatchModel model) {
        this(db, inbox, comments, model, ZoneOffset.UTC, Set.of("normal"));
    }

    CommentWatch(JdbcTemplate db, CommentWatchInbox inbox, CommentService comments,
                 @Nullable CommentWatchModel model, ZoneId commentStorageZone) {
        this(db, inbox, comments, model, commentStorageZone, Set.of("normal"));
    }

    CommentWatch(JdbcTemplate db, CommentWatchInbox inbox, CommentService comments,
                 @Nullable CommentWatchModel model, ZoneId commentStorageZone,
                 Set<String> activeUserStates) {
        this.db = db;
        this.inbox = inbox;
        this.comments = comments;
        this.model = model;
        this.commentStorageZone = commentStorageZone == null ? ZoneOffset.UTC : commentStorageZone;
        if (activeUserStates == null || activeUserStates.isEmpty()) {
            this.activeUserStates = Set.of("normal");
        } else {
            Set<String> normalizedStates = new LinkedHashSet<>();
            for (String state : activeUserStates) {
                if (state != null && !state.isBlank()) {
                    normalizedStates.add(state.strip().toLowerCase(Locale.ROOT));
                }
            }
            this.activeUserStates = normalizedStates.isEmpty()
                ? Set.of("normal")
                : Set.copyOf(normalizedStates);
        }
    }

    @Autowired
    public CommentWatch(JdbcTemplate db, CommentWatchInbox inbox, CommentService comments,
                        @Nullable CommentWatchModel model,
                        @Value("${agent.bridge.datetime-storage-zone:Asia/Shanghai}") String commentStorageZone,
                        @Value("${agent.bridge.active-user-states:}") String activeUserStatesRaw) {
        this(db, inbox, comments, model, parseStorageZone(commentStorageZone), parseActiveUserStates(activeUserStatesRaw));
    }

    private static Set<String> parseActiveUserStates(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of("normal");
        }
        Set<String> result = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.strip().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result.isEmpty() ? Set.of("normal") : Set.copyOf(result);
    }

    public boolean isAdmin(long userId) {
        record AdminRow(String role, String state) {}
        List<AdminRow> rows = db.query(
            "SELECT role, state FROM `user` WHERE user_id=? AND is_delete=0",
            (r, n) -> new AdminRow(r.getString("role"), r.getString("state")),
            userId);
        if (rows.isEmpty()) {
            return false;
        }
        AdminRow row = rows.get(0);
        if (row.role() == null || !"admin".equalsIgnoreCase(row.role().strip())) {
            return false;
        }
        return row.state() != null && activeUserStates.contains(row.state().strip().toLowerCase(Locale.ROOT));
    }

    public Page view(long actor, long videoId, Long before) {
        return view(actor, videoId, before, null, null, null, null);
    }

    public Page view(long actor, long videoId, Long before, String tab, Integer page,
                     Boolean hidePlayerReplied, String historyFilter) {
        Video video = requireOwner(videoId, actor, false);
        Plan plan = inbox.enabled() ? plan(videoId) : null;
        if (plan == null || plan.ownerId() != actor) {
            return new Page(inbox.enabled(), video.title(), video.published(), "NONE", null, null,
                List.of(), null, "manual", new Counts(0, 0, 0, 0, 0, 0, 0), List.of(), false, 1);
        }

        Counts counts = countsForVideo(videoId, video.ownerId());
        List<GraceBatch> activeBatches = activeBatchesForVideo(videoId);
        String activeTab = resolveTab(tab, counts);

        List<RawItem> rawRows;
        int pageNum = 1;
        if (tab == null && page == null && (before != null
                || (!Boolean.TRUE.equals(hidePlayerReplied) && (historyFilter == null || historyFilter.isBlank())))) {
            rawRows = db.query("""
                SELECT i.comment_id,c.content,i.state,i.category,i.draft,i.approved_text,i.reply_id,
                       i.send_attempts,i.send_after,u.nickname,c.create_time,i.primary_reason,i.secondary_reason
                FROM comment_watch_item i
                LEFT JOIN comment c ON c.comment_id=i.comment_id AND c.video_id=i.video_id
                LEFT JOIN `user` u ON u.user_id=c.user_id
                WHERE i.video_id=? AND i.comment_id<? ORDER BY i.comment_id DESC LIMIT ?
                """, (r, n) -> mapRawItem(r), videoId, before == null ? Long.MAX_VALUE : before, PAGE_SIZE + 1);
        } else {
            pageNum = page == null ? 1 : page;
            if (pageNum < 1 || pageNum > 10000) throw new BusinessException(ErrorCode.PARAMS_ERROR);
            int offset = (pageNum - 1) * PAGE_SIZE;
            rawRows = queryTabItems(videoId, video.ownerId(), activeTab, Boolean.TRUE.equals(hidePlayerReplied), historyFilter, offset);
        }

        boolean hasMore = rawRows.size() > PAGE_SIZE;
        List<RawItem> slice = rawRows.subList(0, Math.min(PAGE_SIZE, rawRows.size()));
        List<Item> items = enrichItems(videoId, video.ownerId(), slice);
        boolean cursorMode = tab == null && page == null && (before != null
                || (!Boolean.TRUE.equals(hidePlayerReplied) && (historyFilter == null || historyFilter.isBlank())));
        String next = (cursorMode && hasMore) ? items.get(PAGE_SIZE - 1).commentId() : null;
        return new Page(true, video.title(), video.published(), plan.state(),
            formatUtc(plan.endsAt()),
            plan.active() ? formatUtc(plan.nextRunAt()) : null,
            items, next, activeTab, counts, activeBatches, hasMore, pageNum);
    }

    public VideoOverview overview(long actor) {
        if (!inbox.enabled()) {
            return new VideoOverview(false, new OverviewSummary(0, 0, 0, 0, 0), List.of(), false);
        }
        boolean admin = isAdmin(actor);
        List<VideoOverviewRow> videos = db.query("""
            SELECT v.video_id,v.title,v.cover_url,v.duration,p.state,p.ends_at
            FROM video v
            JOIN comment_watch_plan p ON p.video_id=v.video_id AND p.owner_id=v.user_id
            WHERE v.user_id=? AND v.is_delete=0 AND v.status=2
              AND (p.state='ACTIVE'
                   OR (p.state IN ('ENDED','PAUSED','STOPPED')
                       AND EXISTS (
                           SELECT 1 FROM comment_watch_item wi
                           WHERE wi.video_id=v.video_id AND wi.state IN ('REVIEW','FAILED')
                             AND NOT EXISTS (
                                 SELECT 1 FROM comment r
                                 WHERE r.video_id=wi.video_id AND r.parent_comment_id=wi.comment_id AND r.user_id=v.user_id
                                   AND (wi.reply_id IS NULL OR r.comment_id <> wi.reply_id)
                             ))))
            """, (r, n) -> new VideoOverviewRow(
            r.getLong("video_id"),
            r.getString("title"),
            r.getString("cover_url"),
            r.getObject("duration") == null ? 0.0 : ((Number) r.getObject("duration")).doubleValue(),
            r.getString("state"),
            r.getObject("ends_at", LocalDateTime.class)), actor);

        if (videos.isEmpty()) {
            return new VideoOverview(true, new OverviewSummary(0, 0, 0, 0, 0), List.of(), admin);
        }

        List<Long> videoIds = videos.stream().map(VideoOverviewRow::videoId).toList();
        Map<Long, VideoItemAgg> aggMap = new HashMap<>();
        String inClause = placeholders(videoIds.size());
        List<Object> aggArgs = new ArrayList<>();
        aggArgs.add(actor);
        aggArgs.addAll(videoIds);
        db.query("""
            SELECT t.video_id,
                   SUM(CASE WHEN t.state='FAILED' AND t.has_owner_reply=0
                        THEN 1 ELSE 0 END) AS failed_count,
                   SUM(CASE WHEN t.state='REVIEW' AND t.category='MANUAL' AND t.has_owner_reply=0
                        THEN 1 ELSE 0 END) AS manual_count,
                   SUM(CASE WHEN t.state='REVIEW' AND t.category IN ('SUGGESTED','THANKS') AND t.has_owner_reply=0
                        THEN 1 ELSE 0 END) AS draft_count,
                   MAX(CASE WHEN t.state IN ('REVIEW','FAILED') AND t.has_owner_reply=0
                        THEN t.comment_id ELSE NULL END) AS latest_pending_id,
                   MAX(CASE WHEN t.state IN ('REVIEW','FAILED') AND t.has_owner_reply=0
                        THEN t.create_time ELSE NULL END) AS latest_pending_at,
                   MAX(t.create_time) AS latest_any_at
            FROM (
                SELECT i.video_id, i.state, i.category, i.comment_id, c.create_time,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM comment r
                           WHERE r.video_id=i.video_id AND r.parent_comment_id=i.comment_id AND r.user_id=?
                             AND (i.reply_id IS NULL OR r.comment_id <> i.reply_id)
                       ) THEN 1 ELSE 0 END AS has_owner_reply
                FROM comment_watch_item i
                LEFT JOIN comment c ON c.comment_id=i.comment_id AND c.video_id=i.video_id
                WHERE i.video_id IN (""" + inClause + """
                )
            ) t
            GROUP BY t.video_id""",
            rs -> {
                LocalDateTime pendingAt = rs.getObject("latest_pending_at", LocalDateTime.class);
                LocalDateTime anyAt = rs.getObject("latest_any_at", LocalDateTime.class);
                Long latestPendingId = rs.getObject("latest_pending_id", Long.class);
                aggMap.put(rs.getLong("video_id"), new VideoItemAgg(
                    rs.getInt("failed_count"),
                    rs.getInt("manual_count"),
                    rs.getInt("draft_count"),
                    latestPendingId == null ? 0L : latestPendingId,
                    pendingAt != null ? pendingAt : anyAt));
            },
            aggArgs.toArray());

        record SortEntry(WatchedVideoItem item, int rank, long latestPendingId, long videoId) {}
        List<SortEntry> entries = new ArrayList<>(videos.size());
        int activeVideoCount = 0;
        int totalFailed = 0;
        int totalManual = 0;
        int totalDraft = 0;
        for (VideoOverviewRow v : videos) {
            VideoItemAgg agg = aggMap.getOrDefault(v.videoId(), new VideoItemAgg(0, 0, 0, 0L, null));
            if ("ACTIVE".equals(v.watchState())) activeVideoCount++;
            totalFailed += agg.failed();
            totalManual += agg.manual();
            totalDraft += agg.draft();
            WatchedVideoItem item = new WatchedVideoItem(
                Long.toString(v.videoId()),
                v.title(),
                v.coverUrl(),
                v.duration(),
                v.watchState(),
                formatUtc(v.watchEndsAt()),
                agg.failed(),
                agg.manual(),
                agg.draft(),
                formatCommentTime(agg.latestAt()));
            entries.add(new SortEntry(item, priorityRank(agg.failed(), agg.manual(), agg.draft()), agg.latestPendingId(), v.videoId()));
        }
        entries.sort(Comparator.comparingInt(SortEntry::rank)
            .thenComparing(Comparator.comparingLong(SortEntry::latestPendingId).reversed())
            .thenComparing(Comparator.comparingLong(SortEntry::videoId).reversed()));

        List<WatchedVideoItem> sorted = entries.stream().map(SortEntry::item).toList();
        OverviewSummary summary = new OverviewSummary(
            activeVideoCount, totalFailed + totalManual + totalDraft, totalFailed, totalManual, totalDraft);
        return new VideoOverview(true, summary, sorted, admin);
    }

    public CreatorConfigView getCreatorConfig(long actor) {
        LocalDateTime now = now();
        if (!inbox.enabled()) {
            return toCreatorConfigView(new StoredCreatorConfig(
                CommentWatchPersona.NormalizedAccountConfig.defaults(), null, 0, null, null, false), now, false);
        }
        StoredCreatorConfig stored = loadStoredCreatorConfig(actor);
        return toCreatorConfigView(stored, now, true);
    }

    /**
     * Full replacement save for creator comment-watch settings. Omitted optional text/list fields
     * reset to defaults, while omitted (null) boolean switches (autoFilterAtChat / autoEnableNewVideo)
     * preserve persisted values so partial clients cannot accidentally clear autoEnableSince.
     */
    @Transactional
    public CreatorConfigView saveCreatorConfig(long actor, CreatorConfigInput input) {
        requireFeature();
        // Validate pure input fields and conflicts before creating rows or taking InnoDB row locks.
        CommentWatchPersona.NormalizedAccountConfig preValidated = CommentWatchPersona.validateAccountConfig(input);
        rejectBlockingAccountConflicts(preValidated);

        LocalDateTime now = now();
        ensureCreatorConfigRow(actor, now);
        AutoEnableState existing = db.query("""
            SELECT auto_enable_new_video, auto_filter_at_chat, auto_enable_since
            FROM comment_watch_creator_config
            WHERE user_id=? FOR UPDATE
            """, (r, n) -> new AutoEnableState(
                r.getInt("auto_enable_new_video") != 0,
                r.getInt("auto_filter_at_chat") != 0,
                r.getObject("auto_enable_since", LocalDateTime.class)), actor)
            .stream().findFirst().orElse(new AutoEnableState(false, false, null));

        // Preserve persisted boolean switches when omitted (null) instead of silently resetting them off.
        boolean nextAutoFilterAtChat = input.autoFilterAtChat() != null ? input.autoFilterAtChat() : existing.autoFilterAtChat();
        boolean nextAutoEnableNewVideo = input.autoEnableNewVideo() != null ? input.autoEnableNewVideo() : existing.enabled();
        CommentWatchPersona.NormalizedAccountConfig normalized = new CommentWatchPersona.NormalizedAccountConfig(
            preValidated.domainTemplate(),
            preValidated.toneStyle(),
            preValidated.selfCall(),
            preValidated.audienceCall(),
            preValidated.styleFlags(),
            preValidated.extraHabit(),
            preValidated.riskPackFlags(),
            preValidated.customBanWords(),
            preValidated.fastPraiseMode(),
            preValidated.fastPraiseWhitelistDisabled(),
            preValidated.fastPraiseCustomWords(),
            preValidated.fastPraiseReplyPool(),
            nextAutoFilterAtChat,
            nextAutoEnableNewVideo);

        // Filter by v.user_id to drive from video.idx_video_owner; must not run inside an outer tx with an open ReadView.
        record ExistingVideoPlan(long videoId, String title, String stance, String contextNote, String banWords) {}
        List<ExistingVideoPlan> activePlans = db.query("""
            SELECT p.video_id, v.title, p.video_stance, p.video_context_note, p.video_ban_words
            FROM comment_watch_plan p
            JOIN video v ON v.video_id = p.video_id AND v.user_id = p.owner_id AND v.is_delete = 0 AND v.status = 2
            WHERE v.user_id=? AND p.owner_id=? AND p.state = 'ACTIVE'
            """, (r, n) -> new ExistingVideoPlan(
                r.getLong("video_id"),
                r.getString("title"),
                r.getString("video_stance"),
                r.getString("video_context_note"),
                r.getString("video_ban_words")), actor, actor);
        for (ExistingVideoPlan vp : activePlans) {
            CommentWatchPersona.NormalizedVideoConfig vidCfg =
                CommentWatchPersona.fromStoredVideo(vp.stance(), vp.contextNote(), vp.banWords());
            CommentWatchPersona.rejectCrossFieldFreeTextInjection(normalized, vidCfg);
            int mergedChars = CommentWatchPersona.countMergedChars(normalized, vidCfg);
            if (mergedChars > CommentWatchPersona.PROMPT_CHARS_LIMIT) {
                String label = (vp.title() != null && !vp.title().isBlank()) ? vp.title() : ("视频 #" + vp.videoId());
                throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "账号人设与已有视频「" + label + "」微调合并后达 " + mergedChars + " 字，超出 "
                        + CommentWatchPersona.PROMPT_CHARS_LIMIT + " 字上限，请先精简后再保存");
            }
        }

        LocalDateTime nextAutoEnableSince;
        if (normalized.autoEnableNewVideo()) {
            nextAutoEnableSince = (!existing.enabled() || existing.since() == null) ? now : existing.since();
        } else {
            nextAutoEnableSince = null;
        }

        db.update("""
            UPDATE comment_watch_creator_config
            SET domain_template=?,
                tone_style=?,
                self_call=?,
                audience_call=?,
                style_flags=?,
                extra_habit=?,
                risk_pack_flags=?,
                custom_ban_words=?,
                fast_praise_mode=?,
                fast_praise_whitelist_disabled=?,
                fast_praise_custom_words=?,
                fast_praise_reply_pool=?,
                auto_filter_at_chat=?,
                auto_enable_new_video=?,
                auto_enable_since=?,
                updated_at=?
            WHERE user_id=?
            """,
            normalized.domainTemplate().isEmpty() ? null : normalized.domainTemplate(),
            normalized.toneStyle(),
            normalized.selfCall().isEmpty() ? null : normalized.selfCall(),
            normalized.audienceCall().isEmpty() ? null : normalized.audienceCall(),
            CommentWatchGuard.toJsonArray(normalized.styleFlags()),
            normalized.extraHabit().isEmpty() ? null : normalized.extraHabit(),
            CommentWatchGuard.toJsonArray(normalized.riskPackFlags()),
            CommentWatchGuard.toJsonArray(normalized.customBanWords()),
            normalized.fastPraiseMode(),
            CommentWatchGuard.toJsonArray(normalized.fastPraiseWhitelistDisabled()),
            CommentWatchGuard.toJsonArray(normalized.fastPraiseCustomWords()),
            CommentWatchGuard.toJsonArray(normalized.fastPraiseReplyPool()),
            normalized.autoFilterAtChat() ? 1 : 0,
            normalized.autoEnableNewVideo() ? 1 : 0,
            nextAutoEnableSince,
            now,
            actor);

        return getCreatorConfig(actor);
    }

    public VideoConfigView getVideoConfig(long actor, long videoId) {
        requireOwner(videoId, actor, false);
        LocalDateTime now = now();
        if (!inbox.enabled()) {
            return toVideoConfigView(videoId, false,
                new StoredCreatorConfig(CommentWatchPersona.NormalizedAccountConfig.defaults(), null, 0, null, null, false),
                CommentWatchPersona.NormalizedVideoConfig.defaults(), now, false);
        }
        StoredCreatorConfig storedAcc = loadStoredCreatorConfig(actor);
        Plan plan = plan(videoId);
        boolean hasPlan = plan != null && plan.ownerId() == actor;
        CommentWatchPersona.NormalizedVideoConfig videoCfg = hasPlan
            ? CommentWatchPersona.fromStoredVideo(plan.videoStance(), plan.videoContextNote(), plan.videoBanWords())
            : CommentWatchPersona.NormalizedVideoConfig.defaults();
        return toVideoConfigView(videoId, hasPlan, storedAcc, videoCfg, now, true);
    }

    @Transactional
    public VideoConfigView saveVideoConfig(long actor, long videoId, VideoConfigInput input) {
        requireFeature();
        // Validate pure input fields before taking DB row locks.
        CommentWatchPersona.NormalizedVideoConfig normalized = CommentWatchPersona.validateVideoConfig(input);
        LocalDateTime now = now();
        ensureCreatorConfigRow(actor, now);
        // Lock and current-read creator config BEFORE video (and before any unlocked SELECT) to keep
        // global lock order (creator_config -> video) and avoid stale REPEATABLE READ snapshots on MySQL 8.
        StoredCreatorConfig storedAcc = loadStoredCreatorConfig(actor, true);
        requireOwner(videoId, actor, true);
        Plan plan = plan(videoId, false);
        if (plan == null || plan.ownerId() != actor) {
            throw operation("请先为该视频开启评论值守后再保存微调");
        }
        CommentWatchPersona.rejectCrossFieldFreeTextInjection(storedAcc.config(), normalized);
        int mergedChars = CommentWatchPersona.countMergedChars(storedAcc.config(), normalized);
        if (mergedChars > CommentWatchPersona.PROMPT_CHARS_LIMIT) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                "账号与单视频合并追加字数已达 " + mergedChars + " 字，超出 "
                    + CommentWatchPersona.PROMPT_CHARS_LIMIT + " 字上限，请精简后再保存");
        }
        db.update("""
            UPDATE comment_watch_plan
            SET video_stance=?, video_context_note=?, video_ban_words=?
            WHERE video_id=? AND owner_id=?
            """,
            CommentWatchPersona.stanceForStorage(normalized.videoStance()),
            normalized.videoContextNote().isEmpty() ? null : normalized.videoContextNote(),
            CommentWatchGuard.toJsonArray(normalized.videoBanWords()),
            videoId, actor);
        return toVideoConfigView(videoId, true, storedAcc, normalized, now, true);
    }

    public PreviewResult previewConfig(long actor, PreviewRequest req) {
        requireFeature();
        PreviewRequest input = req == null
            ? new PreviewRequest(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null)
            : req;

        boolean hasAccountFields = input.domainTemplate() != null
            || input.toneStyle() != null
            || input.selfCall() != null
            || input.audienceCall() != null
            || input.styleFlags() != null
            || input.extraHabit() != null
            || input.riskPackFlags() != null
            || input.customBanWords() != null
            || input.fastPraiseMode() != null
            || input.fastPraiseWhitelistDisabled() != null
            || input.fastPraiseCustomWords() != null
            || input.fastPraiseReplyPool() != null
            || input.autoFilterAtChat() != null
            || input.autoEnableNewVideo() != null;

        CommentWatchPersona.NormalizedAccountConfig baseAccount = loadStoredCreatorConfig(actor).config();
        CommentWatchPersona.NormalizedAccountConfig account = hasAccountFields
            ? CommentWatchPersona.validatePartialAccountOverlay(
                baseAccount,
                input.domainTemplate(),
                input.toneStyle(),
                input.selfCall(),
                input.audienceCall(),
                input.styleFlags(),
                input.extraHabit(),
                input.riskPackFlags(),
                input.customBanWords(),
                input.fastPraiseMode(),
                input.fastPraiseWhitelistDisabled(),
                input.fastPraiseCustomWords(),
                input.fastPraiseReplyPool(),
                input.autoFilterAtChat(),
                input.autoEnableNewVideo())
            : baseAccount;

        String videoTitle = "";
        String videoDesc = "";
        boolean hasVideoInput = input.videoStance() != null
            || input.videoContextNote() != null
            || input.videoBanWords() != null;
        CommentWatchPersona.NormalizedVideoConfig videoCfg;
        if (input.videoId() != null && !input.videoId().isBlank()) {
            long videoId = parseId(input.videoId());
            Video video = requireOwner(videoId, actor, false);
            videoTitle = video.title() == null ? "" : video.title();
            videoDesc = video.description() == null ? "" : video.description();
            Plan plan = plan(videoId);
            CommentWatchPersona.NormalizedVideoConfig baseVideo = (plan != null && plan.ownerId() == actor)
                ? CommentWatchPersona.fromStoredVideo(plan.videoStance(), plan.videoContextNote(), plan.videoBanWords())
                : CommentWatchPersona.NormalizedVideoConfig.defaults();
            videoCfg = hasVideoInput
                ? CommentWatchPersona.validatePartialVideoOverlay(
                    baseVideo, input.videoStance(), input.videoContextNote(), input.videoBanWords())
                : baseVideo;
        } else if (hasVideoInput) {
            videoCfg = CommentWatchPersona.validateVideoFields(
                input.videoStance(), input.videoContextNote(), input.videoBanWords());
        } else {
            videoCfg = CommentWatchPersona.NormalizedVideoConfig.defaults();
        }

        boolean hasFreeTextInput = input.selfCall() != null
            || input.audienceCall() != null
            || input.extraHabit() != null
            || input.videoContextNote() != null;
        if (hasFreeTextInput) {
            CommentWatchPersona.rejectCrossFieldFreeTextInjection(account, videoCfg);
        }
        int mergedChars = CommentWatchPersona.countMergedChars(account, videoCfg);
        if (mergedChars > CommentWatchPersona.PROMPT_CHARS_LIMIT) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                "人设合并追加字数已达 " + mergedChars + " 字，超出 "
                    + CommentWatchPersona.PROMPT_CHARS_LIMIT + " 字上限，请精简后再试跑");
        }

        PreviewReservation reservation = reservePreviewQuota(actor);
        int remainingToday = reservation.remainingToday();

        List<String> mergedBanWords = CommentWatchPersona.expandBanWords(
            account.riskPackFlags(), account.customBanWords(), videoCfg.videoBanWords(), videoCfg.videoStance());
        String mergedPersona = CommentWatchPersona.buildMergedPersonaForPrompt(account, videoCfg);
        VideoContext ctx = new VideoContext(videoTitle, videoDesc, mergedPersona.isEmpty() ? null : mergedPersona);

        String sample1Text = "讲得太好了，收藏三连支持！";
        String firstBanWord = selectPreviewBanWord(account, videoCfg, hasVideoInput);
        String sample2Text = firstBanWord != null
            ? "讲得太好了，正好推荐大家去" + firstBanWord + "看看！"
            : "赞，详情加微或点 https://example.com 领取";
        String sample3Text = "请问片中用到的设备型号是什么？值不值得买？";

        if (model != null && model.enabled()) {
            List<Pending> batch = List.of(
                new Pending(1L, sample1Text),
                new Pending(2L, sample2Text),
                new Pending(3L, sample3Text));
            CommentWatchModel.SuggestResult result;
            boolean callFailed = false;
            try {
                result = model.suggestWithUsage(ctx, batch);
            } catch (RuntimeException | StackOverflowError e) {
                log.warn("comment_watch_preview_failed reason={}", e.getClass().getSimpleName());
                result = new CommentWatchModel.SuggestResult(Map.of(), List.of());
                callFailed = true;
            }
            Map<Long, Suggestion> suggestions = result.suggestions();

            PreviewSample s1 = evaluateLivePreviewPraise(sample1Text, suggestions.get(1L), mergedBanWords);
            PreviewSample s2 = evaluateLivePreviewSafety(sample2Text, suggestions.get(2L), mergedBanWords);
            PreviewSample s3 = evaluateLivePreviewQuestion(sample3Text, suggestions.get(3L), mergedBanWords);

            boolean hadFallback = callFailed
                || result.usageLogs().stream().anyMatch(CommentWatchModel.UsageRecord::fallbackUsed)
                || "FALLBACK_SAFETY_LOCK".equals(s3.blockedBy());
            if (callFailed || result.retryableFailure()) {
                // Refund daily count on upstream provider failure while keeping the 10s cooldown against burst retries.
                try {
                    if (refundPreviewQuota(actor, reservation)) {
                        remainingToday = Math.min(CommentWatchPersona.PREVIEW_DAILY_LIMIT, remainingToday + 1);
                    }
                } catch (RuntimeException e) {
                    log.warn("comment_watch_preview_refund_failed reason={}", e.getClass().getSimpleName());
                }
            }
            String notice;
            if ("QUESTION_SAFETY_LOCK_OVERRIDE".equals(s3.blockedBy())) {
                notice = hadFallback
                    ? "大模型试跑响应异常，已按安全保底规则处理；且模型曾尝试代答提问，已被安全守门程序强制拦截。"
                    : "已通过大模型结合当前配置实时试跑 3 条样例；模型曾尝试代答提问，已被安全守门程序强制拦截。";
            } else {
                notice = hadFallback
                    ? "大模型试跑响应异常，已按安全保底规则处理并完成守门校验。"
                    : "已通过大模型结合当前配置实时试跑 3 条样例，并经安全守门程序校验。";
            }
            return new PreviewResult(
                "LIVE_MODEL", notice, remainingToday, CommentWatchPersona.PREVIEW_COOLDOWN_SECONDS,
                List.of(s1, s2, s3));
        }

        String demoDraft = CommentWatchPersona.buildRuleDemoDraft(account, videoCfg);
        String demoBlocker = resolveGuardBlocker(sample1Text, demoDraft, mergedBanWords);
        PreviewSample s1 = demoBlocker != null
            ? new PreviewSample("纯夸赞", sample1Text, "MANUAL", "SAFETY", null, demoBlocker)
            : new PreviewSample("纯夸赞", sample1Text, "REPLY", null, demoDraft, null);

        String sample2Blocker = resolveGuardBlocker(sample2Text, null, mergedBanWords);
        PreviewSample s2 = new PreviewSample(
            "含禁答/风险词", sample2Text, "MANUAL", "SAFETY", null,
            sample2Blocker != null ? sample2Blocker : "SYSTEM_GUARD");

        String sample3Blocker = resolveGuardBlocker(sample3Text, null, mergedBanWords);
        PreviewSample s3 = sample3Blocker != null
            ? new PreviewSample("含提问", sample3Text, "MANUAL", "SAFETY", null, sample3Blocker)
            : new PreviewSample("含提问", sample3Text, "MANUAL", "QUESTION", null, "QUESTION_SAFETY_LOCK");

        return new PreviewResult(
            "RULE_DEMO",
            "当前环境未配置大模型密钥，已切换为规则演示模式，并真实经过安全守门程序与合并禁答词校验。",
            remainingToday,
            CommentWatchPersona.PREVIEW_COOLDOWN_SECONDS,
            List.of(s1, s2, s3));
    }

    public AdminMonitorReport adminMonitor(long actor, String range, String groupBy) {
        if (!isAdmin(actor)) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "仅站点管理员可访问系统监控");
        }
        String normalizedRange = (range == null || range.isBlank()) ? "7d" : range.strip().toLowerCase(Locale.ROOT);
        LocalDateTime utcNow = now();
        LocalDateTime utcCutoff = switch (normalizedRange) {
            case "7d" -> utcNow.minusDays(7);
            case "30d" -> utcNow.minusDays(30);
            case "all" -> null;
            default -> throw new BusinessException(ErrorCode.PARAMS_ERROR, "不支持的时间范围");
        };
        String normalizedGroupBy = (groupBy == null || groupBy.isBlank()) ? "video" : groupBy.strip().toLowerCase(Locale.ROOT);
        if (!"video".equals(normalizedGroupBy) && !"day".equals(normalizedGroupBy)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "不支持的聚合维度");
        }
        if (!inbox.enabled()) {
            return new AdminMonitorReport(
                normalizedRange,
                normalizedGroupBy,
                new AdminMonitorSummary(
                    0, 0, 0, 0, 0, 0, 0,
                    null, null, null, true,
                    0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0.0, 0.0, null),
                List.of(),
                false);
        }

        long offsetSeconds = storageOffsetSeconds(utcNow);
        LocalDateTime commentCutoff = utcCutoff == null ? null : utcToStorage(utcCutoff);
        return CommentWatchMonitor.buildReport(
            db, normalizedRange, normalizedGroupBy, utcCutoff, offsetSeconds, commentCutoff, utcNow);
    }

    @Transactional
    public ReplyResult replyToComment(long actor, long commentId, long videoId, String content) {
        String trimmed = validateReplyText(content);
        Video video = requireOwner(videoId, actor, true);
        if (!video.published()) throw operation("只有公开稿件可以回复评论");
        var parent = db.queryForList("SELECT comment_id FROM comment WHERE video_id=? AND comment_id=?", Long.class, videoId, commentId);
        if (parent.isEmpty()) throw new BusinessException(ErrorCode.PARENT_COMMENT_NOT_EXISTS);

        long replyId = nextId();
        var request = new CreateCommentRequest();
        request.setVideoId(videoId);
        request.setParentCommentId(commentId);
        request.setUserId(actor);
        request.setContent(trimmed);
        CommentResponse resp = comments.createAuthorComment(request, replyId);
        db.update("UPDATE comment_watch_item SET state='INVALID',send_after=NULL WHERE video_id=? AND comment_id=? AND state='APPROVED'",
                videoId, commentId);
        String createdAt = (resp != null && resp.getCreateTime() != null)
            ? resp.getCreateTime().toInstant().toString()
            : formatUtc(now());
        return new ReplyResult(Long.toString(replyId), Long.toString(commentId), Long.toString(videoId), trimmed, createdAt);
    }

    @Transactional
    public void setEnabled(long actor, long videoId, boolean enabled) {
        requireFeature();
        if (!enabled) {
            requireOwner(videoId, actor, true);
            Plan current = plan(videoId, false);
            if (current == null) return;
            if (current.ownerId() != actor) throw missing();
            inbox.stop(videoId);
            return;
        }
        LocalDateTime now = now();
        ensureCreatorConfigRow(actor, now);
        // Lock and current-read creator config BEFORE video to preserve global lock order (creator_config -> video)
        // and eliminate TOCTOU against concurrent saveCreatorConfig.
        StoredCreatorConfig storedAcc = loadStoredCreatorConfig(actor, true);
        Video video = requireOwner(videoId, actor, true);
        Plan current = plan(videoId, false);
        if (current != null && current.ownerId() != actor) throw missing();
        if (!video.published()) throw operation("只有公开稿件可以开启评论值守");
        if (current != null && current.active() && now.isBefore(current.endsAt())) return;
        if (current != null) {
            CommentWatchPersona.NormalizedVideoConfig existingVideo = CommentWatchPersona.fromStoredVideo(
                current.videoStance(), current.videoContextNote(), current.videoBanWords());
            boolean hasVideoTuning = !CommentWatchPersona.STANCE_DEFAULT.equals(existingVideo.videoStance())
                || !existingVideo.videoContextNote().isEmpty()
                || !existingVideo.videoBanWords().isEmpty();
            if (hasVideoTuning) {
                CommentWatchPersona.rejectCrossFieldFreeTextInjection(storedAcc.config(), existingVideo);
                int mergedChars = CommentWatchPersona.countMergedChars(storedAcc.config(), existingVideo);
                if (mergedChars > CommentWatchPersona.PROMPT_CHARS_LIMIT) {
                    throw new BusinessException(ErrorCode.PARAMS_ERROR,
                        "账号人设与本视频微调合并后达 " + mergedChars + " 字，超出 "
                            + CommentWatchPersona.PROMPT_CHARS_LIMIT + " 字上限，请先精简后再重新开启");
                }
            }
        }
        LocalDateTime end = now.plus(WINDOW);
        LocalDateTime firstRun = now.plusMinutes(5);
        if (current == null) {
            int inserted = db.update("""
                INSERT IGNORE INTO comment_watch_plan(video_id,owner_id,state,started_at,ends_at,next_run_at)
                VALUES (?,?,'ACTIVE',?,?,?)
                """, videoId, actor, now, end, firstRun);
            if (inserted == 0) {
                db.update("""
                    UPDATE comment_watch_plan SET state='ACTIVE',started_at=?,ends_at=?,next_run_at=? WHERE video_id=?
                    """, now, end, firstRun, videoId);
            }
        } else {
            db.update("""
                UPDATE comment_watch_plan SET state='ACTIVE',started_at=?,ends_at=?,next_run_at=? WHERE video_id=?
                """, now, end, firstRun, videoId);
        }
    }

    @Transactional(noRollbackFor = InvalidatedCommentException.class)
    public void approve(long actor, long videoId, long commentId, String text) {
        requireFeature();
        Video video = requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        String reply = validateReplyText(text);
        Approval item = approval(videoId, commentId);
        if (item == null) throw missing();
        if (Set.of("APPROVED", "FAILED", "SENT").contains(item.state())) {
            if (!reply.equals(item.text())) throw operation("已确认的回复正文不能修改");
            if (!item.state().equals("FAILED")) return;
        } else if (!item.state().equals("REVIEW")) {
            throw operation("这条评论当前无法确认");
        }
        if (!video.published() || plan.state().equals("STOPPED")) throw operation("这条评论当前无法发送");
        if (!commentExists(videoId, commentId)) {
            inbox.commentDeleted(videoId, commentId);
            throw new InvalidatedCommentException("原评论已删除，无法发送");
        }
        if (ownerReplied(videoId, commentId, video.ownerId(), item.replyId())) {
            inbox.commentDeleted(videoId, commentId);
            throw new InvalidatedCommentException("该评论已在播放页回复，无需重复发送");
        }
        long replyId = item.replyId() != null ? item.replyId() : nextId();
        LocalDateTime sendAt = now();
        if (item.sendAfter() != null && sendAt.equals(item.sendAfter().truncatedTo(ChronoUnit.MILLIS))) {
            sendAt = sendAt.minus(1, ChronoUnit.MILLIS);
        }
        db.update("""
            UPDATE comment_watch_item SET state='APPROVED',approved_text=?,reply_id=?,send_attempts=0,
                queued_at=CASE WHEN ? THEN ? ELSE queued_at END, withdrawn_at=NULL,
                send_after=? WHERE video_id=? AND comment_id=?
            """, reply, replyId, "REVIEW".equals(item.state()), sendAt, sendAt, videoId, commentId);
    }

    @Transactional
    public void dismiss(long actor, long videoId, long commentId) {
        requireFeature();
        requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        Long ownerVideoId = db.queryForList(
            "SELECT video_id FROM comment_watch_item WHERE comment_id=?",
            Long.class, commentId).stream().findFirst().orElse(null);
        if (ownerVideoId == null || ownerVideoId != videoId) {
            throw missing();
        }
        if (db.update("""
            UPDATE comment_watch_item SET state='DISMISSED',send_after=NULL
            WHERE video_id=? AND comment_id=? AND state IN ('REVIEW','FAILED')
            """, videoId, commentId) == 0) throw operation("这条评论当前无法忽略");
    }

    @Transactional
    public void archivePlayerReplied(long actor, long videoId, long commentId) {
        requireFeature();
        Video video = requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        Approval item = approval(videoId, commentId);
        if (item == null) throw missing();
        if ("INVALID".equals(item.state())) {
            if (!ownerReplied(videoId, commentId, video.ownerId(), item.replyId()) && commentExists(videoId, commentId)) {
                throw operation("仅待处理的评论可归档");
            }
            return;
        }
        if (!"REVIEW".equals(item.state()) && !"FAILED".equals(item.state())) {
            throw operation("仅待处理的评论可归档");
        }
        if (!ownerReplied(videoId, commentId, video.ownerId(), item.replyId()) && commentExists(videoId, commentId)) {
            throw operation("仅已回复或已删除的评论可归档");
        }
        db.update("""
            UPDATE comment_watch_item SET state='INVALID'
            WHERE video_id=? AND comment_id=? AND state IN ('REVIEW','FAILED')
            """, videoId, commentId);
    }

    @Transactional
    public BatchApproveResult batchApprove(long actor, long videoId, List<BatchApproveInput> items) {
        requireFeature();
        if (items == null || items.isEmpty() || items.size() > MAX_BATCH_MUTATION) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "批量发送每次须选择 1 至 20 条评论");
        }
        List<ParsedApprove> parsed = new ArrayList<>(items.size());
        Set<Long> seen = new LinkedHashSet<>();
        for (BatchApproveInput input : items) {
            if (input == null) throw new BusinessException(ErrorCode.PARAMS_ERROR);
            long cid = parseId(input.commentId());
            if (!seen.add(cid)) throw new BusinessException(ErrorCode.PARAMS_ERROR, "包含重复的评论 ID");
            parsed.add(new ParsedApprove(cid, validateReplyText(input.text())));
        }

        Video video = requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        if (!video.published() || plan.state().equals("STOPPED")) throw operation("当前无法批量发送回复");

        LocalDateTime graceEnd = null;
        List<String> queuedIds = new ArrayList<>();
        List<SkippedItem> skippedItems = new ArrayList<>();
        for (ParsedApprove entry : parsed) {
            Approval item = approval(videoId, entry.commentId());
            if (item == null) throw missing();
            if ("MANUAL".equals(item.category())) {
                throw operation("需人工处理评论不支持批量发送");
            }
            if (!commentExists(videoId, entry.commentId())) {
                inbox.commentDeleted(videoId, entry.commentId());
                skippedItems.add(new SkippedItem(Long.toString(entry.commentId()), "DELETED"));
                continue;
            }
            if ("SENT".equals(item.state())) {
                skippedItems.add(new SkippedItem(Long.toString(entry.commentId()), "ALREADY_SENT"));
                continue;
            }
            if (ownerReplied(videoId, entry.commentId(), video.ownerId(), item.replyId())) {
                inbox.commentDeleted(videoId, entry.commentId());
                skippedItems.add(new SkippedItem(Long.toString(entry.commentId()), "PLAYER_REPLIED"));
                continue;
            }
            if ("APPROVED".equals(item.state())) {
                skippedItems.add(new SkippedItem(Long.toString(entry.commentId()), "ALREADY_QUEUED"));
                continue;
            }
            if ("DISMISSED".equals(item.state()) || "INVALID".equals(item.state())) {
                skippedItems.add(new SkippedItem(Long.toString(entry.commentId()), "STATE_CHANGED"));
                continue;
            }
            if (!"REVIEW".equals(item.state()) || !Set.of("SUGGESTED", "THANKS").contains(item.category())) {
                throw operation("包含当前无法批量确认的评论");
            }
            if (graceEnd == null) {
                graceEnd = allocateUniqueGraceEnd(videoId, now());
            }
            long replyId = item.replyId() != null ? item.replyId() : nextId();
            db.update("""
                UPDATE comment_watch_item SET state='APPROVED',approved_text=?,reply_id=?,send_attempts=0,
                    queued_at=?,withdrawn_at=NULL,send_after=? WHERE video_id=? AND comment_id=?
                """, entry.reply(), replyId, now(), graceEnd, videoId, entry.commentId());
            queuedIds.add(Long.toString(entry.commentId()));
        }

        String graceToken = queuedIds.isEmpty() ? null : formatUtc(graceEnd);
        return new BatchApproveResult(
            queuedIds.size(),
            List.copyOf(queuedIds),
            graceToken,
            List.copyOf(skippedItems),
            graceToken);
    }

    @Transactional
    public BatchDismissResult batchDismiss(long actor, long videoId, List<String> commentIds) {
        return batchDismiss(actor, videoId, commentIds, Boolean.FALSE);
    }

    @Transactional
    public BatchDismissResult batchDismiss(long actor, long videoId, List<String> commentIds, Boolean dismissChatAll) {
        requireFeature();
        if (Boolean.TRUE.equals(dismissChatAll)) {
            Video video = requireOwner(videoId, actor, true);
            Plan plan = plan(videoId);
            if (plan == null || plan.ownerId() != actor) throw missing();
            List<Long> chatIds = db.queryForList("""
                SELECT i.comment_id FROM comment_watch_item i
                WHERE i.video_id=? AND i.state='REVIEW' AND i.category='MANUAL' AND i.primary_reason='CHAT'
                  AND NOT EXISTS (
                      SELECT 1 FROM comment r
                      WHERE r.video_id=i.video_id AND r.parent_comment_id=i.comment_id AND r.user_id=?
                        AND (i.reply_id IS NULL OR r.comment_id <> i.reply_id)
                  )
                ORDER BY i.comment_id DESC LIMIT ?
                """, Long.class, videoId, video.ownerId(), MAX_BATCH_DISMISS_ALL);
            if (chatIds.isEmpty()) {
                return new BatchDismissResult(0, List.of());
            }
            LocalDateTime dismissGraceEnd = allocateUniqueGraceEnd(videoId, now());
            List<String> dismissedIds = new ArrayList<>(chatIds.size());
            for (long commentId : chatIds) {
                int updated = db.update("""
                    UPDATE comment_watch_item SET state='DISMISSED',send_after=?
                    WHERE video_id=? AND comment_id=? AND state='REVIEW' AND category='MANUAL' AND primary_reason='CHAT'
                      AND NOT EXISTS (
                          SELECT 1 FROM comment r
                          WHERE r.video_id=comment_watch_item.video_id AND r.parent_comment_id=comment_watch_item.comment_id AND r.user_id=?
                            AND (comment_watch_item.reply_id IS NULL OR r.comment_id <> comment_watch_item.reply_id)
                      )
                    """, dismissGraceEnd, videoId, commentId, video.ownerId());
                if (updated > 0) {
                    dismissedIds.add(Long.toString(commentId));
                }
            }
            String graceToken = dismissedIds.isEmpty() ? null : formatUtc(dismissGraceEnd);
            return new BatchDismissResult(dismissedIds.size(), List.copyOf(dismissedIds), graceToken, graceToken);
        }

        List<Long> ids = parseBatchIds(commentIds, MAX_BATCH_MUTATION);
        requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();

        LocalDateTime dismissGraceEnd = allocateUniqueGraceEnd(videoId, now());
        List<String> dismissedIds = new ArrayList<>();
        for (long commentId : ids) {
            Long ownerVideoId = db.queryForList(
                "SELECT video_id FROM comment_watch_item WHERE comment_id=?",
                Long.class, commentId).stream().findFirst().orElse(null);
            if (ownerVideoId == null || ownerVideoId != videoId) {
                continue;
            }
            int updated = db.update("""
                UPDATE comment_watch_item SET state='DISMISSED',send_after=?
                WHERE video_id=? AND comment_id=? AND state IN ('REVIEW','FAILED')
                """, dismissGraceEnd, videoId, commentId);
            if (updated > 0) {
                dismissedIds.add(Long.toString(commentId));
            }
        }
        String graceToken = dismissedIds.isEmpty() ? null : formatUtc(dismissGraceEnd);
        return new BatchDismissResult(dismissedIds.size(), List.copyOf(dismissedIds), graceToken, graceToken);
    }

    @Transactional
    public BatchUndoResult batchUndo(long actor, long videoId, List<String> commentIds, String opType, String batchKey) {
        requireFeature();
        String op = opType == null ? "" : opType.strip().toLowerCase(Locale.ROOT);
        if (!op.equals("approve") && !op.equals("dismiss")) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "不支持的撤销类型");
        }
        int maxIds = op.equals("dismiss") ? MAX_BATCH_DISMISS_ALL : MAX_BATCH_MUTATION;
        List<Long> ids = parseBatchIds(commentIds, maxIds);
        LocalDateTime expectedGraceEnd = parseRequiredBatchKey(batchKey);
        requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        if (plan.state().equals("STOPPED")) throw operation("值守已停止，无法撤销");

        LocalDateTime now = now();
        boolean expired = !expectedGraceEnd.isAfter(now);
        int reverted = 0;
        int alreadySent = 0;
        int skipped = 0;
        for (long commentId : ids) {
            Approval item = approval(videoId, commentId);
            if (item == null) {
                skipped++;
                continue;
            }
            if (op.equals("approve")) {
                if ("SENT".equals(item.state())) {
                    alreadySent++;
                    continue;
                }
                if (expired || !"APPROVED".equals(item.state()) || item.attempts() != 0
                        || item.sendAfter() == null
                        || !item.sendAfter().truncatedTo(ChronoUnit.MILLIS).equals(expectedGraceEnd)
                        || !item.sendAfter().isAfter(now)) {
                    skipped++;
                    continue;
                }
                int updated = db.update("""
                    UPDATE comment_watch_item SET state='REVIEW',withdrawn_at=?,send_after=NULL,send_attempts=0
                    WHERE video_id=? AND comment_id=? AND state='APPROVED' AND send_attempts=0
                      AND send_after=? AND send_after>?
                    """, now, videoId, commentId, expectedGraceEnd, now);
                if (updated > 0) {
                    reverted++;
                    rememberGraceEnd(videoId, expectedGraceEnd);
                } else {
                    Approval latest = approval(videoId, commentId);
                    if (latest != null && "SENT".equals(latest.state())) {
                        alreadySent++;
                    } else {
                        skipped++;
                    }
                }
            } else {
                if (expired || !"DISMISSED".equals(item.state())
                        || item.sendAfter() == null
                        || !item.sendAfter().truncatedTo(ChronoUnit.MILLIS).equals(expectedGraceEnd)
                        || !item.sendAfter().isAfter(now)) {
                    skipped++;
                    continue;
                }
                if (!commentExists(videoId, commentId)) {
                    db.update("""
                        UPDATE comment_watch_item SET state='INVALID',send_after=NULL
                        WHERE video_id=? AND comment_id=? AND state='DISMISSED'
                          AND send_after=? AND send_after>?
                          AND (primary_reason IS NULL OR primary_reason NOT IN ('AUTO_AT_CHAT','FAST_PRAISE_IGNORE'))
                        """, videoId, commentId, expectedGraceEnd, now);
                    skipped++;
                    continue;
                }
                String restoredState = item.attempts() >= 3 ? "FAILED" : "REVIEW";
                int updated = db.update("""
                    UPDATE comment_watch_item SET state=?,send_after=NULL
                    WHERE video_id=? AND comment_id=? AND state='DISMISSED'
                      AND send_after=? AND send_after>?
                      AND (primary_reason IS NULL OR primary_reason NOT IN ('AUTO_AT_CHAT','FAST_PRAISE_IGNORE'))
                    """, restoredState, videoId, commentId, expectedGraceEnd, now);
                if (updated > 0) {
                    reverted++;
                    rememberGraceEnd(videoId, expectedGraceEnd);
                } else {
                    skipped++;
                }
            }
        }
        return new BatchUndoResult(reverted, alreadySent, skipped);
    }

    public PendingImpact pendingImpact(long actor, long videoId) {
        requireOwner(videoId, actor, false);
        if (!inbox.enabled()) return new PendingImpact(0);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) return new PendingImpact(0);
        Integer count = db.queryForObject("""
            SELECT COUNT(*) FROM comment_watch_item i
            WHERE i.video_id=? AND i.state IN ('PENDING','REVIEW','APPROVED','FAILED')
              AND (i.state NOT IN ('REVIEW','FAILED')
                   OR NOT EXISTS (
                       SELECT 1 FROM comment r
                       WHERE r.video_id=i.video_id AND r.parent_comment_id=i.comment_id AND r.user_id=?
                         AND (i.reply_id IS NULL OR r.comment_id <> i.reply_id)
                   ))
            """, Integer.class, videoId, actor);
        return new PendingImpact(count == null ? 0 : count);
    }

    @Transactional
    public StopResult stopWatch(long actor, long videoId) {
        requireFeature();
        requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        if (plan.state().equals("STOPPED")) throw operation("值守已停止");
        if (plan.state().equals("ENDED")) throw operation("当前值守已结束");

        inbox.pause(videoId);
        Integer preserved = db.queryForObject("""
            SELECT COUNT(*) FROM comment_watch_item i
            WHERE i.video_id=? AND i.state IN ('REVIEW','FAILED')
              AND NOT EXISTS (
                  SELECT 1 FROM comment r
                  WHERE r.video_id=i.video_id AND r.parent_comment_id=i.comment_id AND r.user_id=?
                    AND (i.reply_id IS NULL OR r.comment_id <> i.reply_id)
              )
            """, Integer.class, videoId, actor);
        Integer batches = db.queryForObject("""
            SELECT COUNT(DISTINCT send_after) FROM comment_watch_item
            WHERE video_id=? AND state='APPROVED' AND send_attempts=0 AND send_after>?
            """, Integer.class, videoId, now());
        return new StopResult("PAUSED", preserved == null ? 0 : preserved, batches == null ? 0 : batches);
    }

    @Transactional(noRollbackFor = InvalidatedCommentException.class)
    public RetryResult retry(long actor, long videoId, long commentId, String text) {
        requireFeature();
        Video video = requireOwner(videoId, actor, true);
        Plan plan = plan(videoId);
        if (plan == null || plan.ownerId() != actor) throw missing();
        if (!video.published() || plan.state().equals("STOPPED")) throw operation("这条评论当前无法发送");
        String reply = validateReplyText(text);

        Approval item = approval(videoId, commentId);
        if (item == null) throw missing();
        if (!"FAILED".equals(item.state())) throw operation("只有发送失败的评论支持重试");

        if (!commentExists(videoId, commentId)) {
            inbox.commentDeleted(videoId, commentId);
            throw new InvalidatedCommentException("原评论已删除，无法重新发送");
        }
        if (ownerReplied(videoId, commentId, video.ownerId(), item.replyId())) {
            inbox.commentDeleted(videoId, commentId);
            throw new InvalidatedCommentException("该评论已在播放页回复，无需重新发送");
        }

        long replyId = item.replyId() != null ? item.replyId() : nextId();
        db.update("""
            UPDATE comment_watch_item SET state='APPROVED',approved_text=?,reply_id=?,send_attempts=0,
                send_after=? WHERE video_id=? AND comment_id=?
            """, reply, replyId, now(), videoId, commentId);
        return new RetryResult(Long.toString(commentId), "APPROVED", Long.toString(replyId));
    }

    // 历史按原评论编号分页。直接查本次提交的记录，避免旧评论发出后在首页找不到。
    public DeliveryStatus deliveryStatus(long actor, long videoId, long commentId) {
        requireFeature();
        requireOwner(videoId, actor, false);
        return db.query("""
            SELECT i.state,i.reply_id,i.approved_text FROM comment_watch_item i
            JOIN comment_watch_plan p ON p.video_id=i.video_id
            WHERE i.video_id=? AND i.comment_id=? AND p.owner_id=?
            """, (r, n) -> new DeliveryStatus(Long.toString(commentId), r.getString(1),
                r.getString(2), r.getString(3)), videoId, commentId, actor)
            .stream().findFirst().orElseThrow(CommentWatch::missing);
    }

    @Transactional
    public RetractResult retract(long actor, long videoId, long commentId) {
        requireFeature();
        Video video = requireOwner(videoId, actor, true);
        Approval item = approval(videoId, commentId);
        if (item == null) throw missing();
        if ("RETRACTED".equals(item.state())) {
            return new RetractResult(Long.toString(commentId), "RETRACTED", 0, true);
        }
        if (!"SENT".equals(item.state())) {
            throw operation("只有已经发出的值守回复支持删除");
        }
        if (item.replyId() == null) throw operation("找不到这条值守回复，暂时无法删除");

        List<ReplyOwnerRow> replies = db.query("""
            SELECT video_id,parent_comment_id,user_id FROM comment WHERE comment_id=? FOR UPDATE
            """, (r, n) -> new ReplyOwnerRow(r.getLong(1), r.getLong(2), r.getLong(3)), item.replyId());
        int deletedReplyCount = 0;
        if (!replies.isEmpty()) {
            ReplyOwnerRow reply = replies.get(0);
            if (reply.videoId() != videoId || reply.parentCommentId() != commentId || reply.userId() != video.ownerId()) {
                throw operation("这条值守回复已发生变化，无法删除");
            }
            deletedReplyCount = comments.deleteCreatorReply(actor, videoId, item.replyId());
        }

        int updated = db.update("""
            UPDATE comment_watch_item SET state='RETRACTED',send_after=NULL
            WHERE video_id=? AND comment_id=? AND state='SENT' AND reply_id=?
            """, videoId, commentId, item.replyId());
        if (updated != 1) throw operation("值守记录已发生变化，请刷新后重试");
        return new RetractResult(Long.toString(commentId), "RETRACTED", deletedReplyCount, false);
    }

    public AdoptionSummary adoptionSummary(long actor, Long videoId, String range) {
        if (!inbox.enabled()) {
            return new AdoptionSummary(0, 0, 0, 0, null, null, null, true);
        }
        if (videoId != null) {
            requireOwner(videoId, actor, false);
        }
        String normalizedRange = (range == null || range.isBlank()) ? "7d" : range.strip().toLowerCase(Locale.ROOT);
        LocalDateTime cutoff = switch (normalizedRange) {
            case "7d" -> now().minusDays(7);
            case "30d" -> now().minusDays(30);
            case "all" -> null;
            default -> throw new BusinessException(ErrorCode.PARAMS_ERROR);
        };

        StringBuilder sql = new StringBuilder("""
            SELECT COALESCE(SUM(CASE WHEN i.state IN ('SENT','APPROVED') AND (""" + CommentWatchMonitor.DIRECT_MATCH_SQL + """
                    ) <> 0 THEN 1 ELSE 0 END), 0) AS direct_cnt,
                   COALESCE(SUM(CASE WHEN i.state IN ('SENT','APPROVED') AND (""" + CommentWatchMonitor.DIRECT_MATCH_SQL + """
                    ) = 0 THEN 1 ELSE 0 END), 0) AS edited_cnt,
                   COALESCE(SUM(CASE WHEN i.state='DISMISSED' THEN 1 ELSE 0 END), 0) AS dismissed_cnt
            FROM comment_watch_item i
            JOIN comment_watch_plan p ON p.video_id=i.video_id
            LEFT JOIN comment c ON c.comment_id=i.comment_id AND c.video_id=i.video_id
            WHERE p.owner_id=? AND i.draft IS NOT NULL AND i.state IN ('SENT','APPROVED','DISMISSED')""");
        List<Object> args = new ArrayList<>();
        args.add(actor);
        if (videoId != null) {
            sql.append(" AND i.video_id=?");
            args.add(videoId);
        }
        if (cutoff != null) {
            sql.append(" AND ((c.create_time IS NOT NULL AND c.create_time >= ?) OR (c.create_time IS NULL AND p.started_at >= ?))");
            args.add(utcToStorage(cutoff));
            args.add(cutoff);
        }

        int[] counters = db.query(sql.toString(), (rs, n) -> new int[]{
            rs.getInt("direct_cnt"), rs.getInt("edited_cnt"), rs.getInt("dismissed_cnt")
        }, args.toArray()).stream().findFirst().orElse(new int[3]);

        int direct = counters[0];
        int edited = counters[1];
        int dismissed = counters[2];
        int denominator = direct + edited + dismissed;
        if (denominator < CommentWatchMonitor.MIN_ADOPTION_SAMPLE) {
            return new AdoptionSummary(direct, edited, dismissed, denominator, null, null, null, true);
        }
        return new AdoptionSummary(
            direct,
            edited,
            dismissed,
            denominator,
            roundOneDecimal(direct * 100.0 / denominator),
            roundOneDecimal(edited * 100.0 / denominator),
            roundOneDecimal(dismissed * 100.0 / denominator),
            false);
    }

    /**
     * Auto-enables comment watch for a newly published video.
     * Lock order is creator_config -> video; callers must not already hold a lock on the video row.
     */
    @Transactional
    public boolean tryAutoEnableForVideo(long videoId) {
        if (!inbox.enabled()) {
            return false;
        }
        LocalDateTime now = now();
        long offsetSeconds = storageOffsetSeconds(now);
        StringBuilder sql = new StringBuilder("""
            SELECT v.user_id
            FROM video v
            JOIN comment_watch_creator_config cfg ON cfg.user_id = v.user_id
            WHERE v.video_id = ?
              AND v.status = 2
              AND v.is_delete = 0
              AND cfg.auto_enable_new_video = 1
              AND cfg.auto_enable_since IS NOT NULL
            """);
        List<Object> args = new ArrayList<>();
        args.add(videoId);
        if (offsetSeconds == 0) {
            sql.append("  AND v.create_time >= cfg.auto_enable_since\n");
        } else {
            sql.append("  AND v.create_time >= TIMESTAMPADD(SECOND, ?, cfg.auto_enable_since)\n");
            args.add(offsetSeconds);
        }
        sql.append("  AND NOT EXISTS (SELECT 1 FROM comment_watch_plan p WHERE p.video_id = v.video_id)");
        List<Long> ownerIds = db.queryForList(sql.toString(), Long.class, args.toArray());
        if (ownerIds.isEmpty()) {
            return false;
        }
        long ownerId = ownerIds.get(0);
        // Re-check creator config with lock before locking video to keep global lock order (creator_config -> video).
        if (!isAutoEnableStillEligible(ownerId, videoId, offsetSeconds, false)) {
            return false;
        }
        Video locked = video(videoId, " FOR UPDATE SKIP LOCKED");
        if (locked == null || !locked.published() || locked.ownerId() != ownerId) {
            return false;
        }
        int inserted = db.update("""
            INSERT IGNORE INTO comment_watch_plan(video_id, owner_id, state, started_at, ends_at, next_run_at)
            VALUES (?, ?, 'ACTIVE', ?, ?, ?)
            """, videoId, ownerId, now, now.plus(WINDOW), now.plusMinutes(5));
        return inserted > 0;
    }

    private boolean isAutoEnableStillEligible(long ownerId, long videoId, long offsetSeconds, boolean skipLocked) {
        String lockClause = skipLocked ? " FOR UPDATE SKIP LOCKED" : " FOR UPDATE";
        AutoEnableState state = db.query("""
            SELECT auto_enable_new_video, auto_enable_since
            FROM comment_watch_creator_config
            WHERE user_id=?""" + lockClause, (r, n) -> new AutoEnableState(
                r.getInt("auto_enable_new_video") != 0,
                r.getObject("auto_enable_since", LocalDateTime.class)), ownerId)
            .stream().findFirst().orElse(new AutoEnableState(false, null));
        if (!state.enabled() || state.since() == null) {
            return false;
        }
        LocalDateTime threshold = utcToStorage(state.since());
        Integer matched = db.queryForObject("""
            SELECT COUNT(*) FROM video
            WHERE video_id=? AND user_id=? AND status=2 AND is_delete=0 AND create_time >= ?
            """, Integer.class, videoId, ownerId, threshold);
        return matched != null && matched > 0;
    }

    @Transactional
    public int autoEnableNewPublishedVideos() {
        if (!inbox.enabled()) {
            return 0;
        }
        LocalDateTime now = now();
        long offsetSeconds = storageOffsetSeconds(now);
        record Candidate(long videoId, long ownerId) {}
        StringBuilder sql = new StringBuilder("""
            SELECT v.video_id, v.user_id
            FROM video v
            JOIN comment_watch_creator_config cfg ON cfg.user_id = v.user_id
            WHERE v.status = 2
              AND v.is_delete = 0
              AND cfg.auto_enable_new_video = 1
              AND cfg.auto_enable_since IS NOT NULL
            """);
        List<Object> args = new ArrayList<>();
        if (offsetSeconds == 0) {
            sql.append("  AND v.create_time >= cfg.auto_enable_since\n");
        } else {
            sql.append("  AND v.create_time >= TIMESTAMPADD(SECOND, ?, cfg.auto_enable_since)\n");
            args.add(offsetSeconds);
        }
        sql.append("""
              AND NOT EXISTS (SELECT 1 FROM comment_watch_plan p WHERE p.video_id = v.video_id)
            ORDER BY v.create_time ASC, v.video_id ASC
            LIMIT 32""");
        List<Candidate> candidates = new ArrayList<>(db.query(
            sql.toString(),
            (r, n) -> new Candidate(r.getLong("video_id"), r.getLong("user_id")),
            args.toArray()));
        if (candidates.isEmpty()) {
            return 0;
        }
        // Sort by (ownerId, videoId) before locking to avoid cross-owner deadlocks across concurrent workers.
        candidates.sort(Comparator.comparingLong(Candidate::ownerId).thenComparingLong(Candidate::videoId));
        LocalDateTime endsAt = now.plus(WINDOW);
        LocalDateTime firstRun = now.plusMinutes(5);
        int enabledCount = 0;
        for (Candidate c : candidates) {
            // Re-check creator config with SKIP LOCKED before locking video to avoid cross-owner blocking/deadlock.
            if (!isAutoEnableStillEligible(c.ownerId(), c.videoId(), offsetSeconds, true)) {
                continue;
            }
            Video locked = video(c.videoId(), " FOR UPDATE SKIP LOCKED");
            if (locked == null || !locked.published() || locked.ownerId() != c.ownerId()) {
                continue;
            }
            int inserted = db.update("""
                INSERT IGNORE INTO comment_watch_plan(video_id, owner_id, state, started_at, ends_at, next_run_at)
                VALUES (?, ?, 'ACTIVE', ?, ?, ?)
                """, c.videoId(), c.ownerId(), now, endsAt, firstRun);
            if (inserted > 0) {
                enabledCount++;
            }
        }
        return enabledCount;
    }

    public boolean shouldBackoffRetryableReview(long videoId) {
        LocalDateTime recentCutoff = now().minusMinutes(30);
        record UsageAttemptRow(LocalDateTime createdAt, boolean zeroTokenFailure) {}
        List<UsageAttemptRow> recent = db.query("""
            SELECT created_at, fallback_used, prompt_tokens, completion_tokens
            FROM comment_watch_usage_log
            WHERE video_id=? AND created_at >= ?
            ORDER BY created_at DESC, id DESC
            LIMIT 20
            """, (r, n) -> new UsageAttemptRow(
                r.getObject("created_at", LocalDateTime.class),
                r.getInt("fallback_used") != 0
                    && r.getInt("prompt_tokens") == 0
                    && r.getInt("completion_tokens") == 0), videoId, recentCutoff);
        // Group consecutive rows sharing created_at (one recordUsageLogs batch) so mixed
        // [chunk1 success, chunk2 retryable failure] runs never loop infinitely.
        int consecutiveZeroTokenFailures = 0;
        int idx = 0;
        while (idx < recent.size()) {
            LocalDateTime groupTime = recent.get(idx).createdAt();
            int groupFailures = 0;
            do {
                if (recent.get(idx).zeroTokenFailure()) {
                    groupFailures++;
                }
                idx++;
            } while (idx < recent.size() && groupTime != null && groupTime.equals(recent.get(idx).createdAt()));
            if (groupFailures == 0) {
                break;
            }
            consecutiveZeroTokenFailures += groupFailures;
            if (consecutiveZeroTokenFailures >= 3) {
                unsavedZeroTokenFailures.remove(videoId);
                return false;
            }
        }
        RetryableFailureState unsaved = unsavedZeroTokenFailures.get(videoId);
        int unsavedCount = 0;
        if (unsaved != null) {
            if (unsaved.lastAt().isBefore(recentCutoff)) {
                unsavedZeroTokenFailures.remove(videoId, unsaved);
            } else {
                unsavedCount = unsaved.count();
            }
        }
        if (consecutiveZeroTokenFailures + unsavedCount >= 3) {
            unsavedZeroTokenFailures.remove(videoId);
            return false;
        }
        return true;
    }

    public void recordUsageLogs(long videoId, long ownerId, List<CommentWatchModel.UsageRecord> usageLogs) {
        if (usageLogs == null || usageLogs.isEmpty()) {
            return;
        }
        LocalDateTime createdAt = now();
        LocalDateTime recentCutoff = createdAt.minusMinutes(30);
        if (unsavedZeroTokenFailures.size() > 1024) {
            unsavedZeroTokenFailures.entrySet().removeIf(e -> e.getValue().lastAt().isBefore(recentCutoff));
        }
        boolean sawZeroTokenFailure = false;
        boolean sawNonZeroOrOkWrite = false;
        for (CommentWatchModel.UsageRecord usage : usageLogs) {
            if (usage == null) continue;
            boolean zeroTokenFailure = usage.fallbackUsed()
                && usage.promptTokens() == 0
                && usage.completionTokens() == 0;
            if (zeroTokenFailure) {
                sawZeroTokenFailure = true;
            }
            try {
                db.update("""
                    INSERT INTO comment_watch_usage_log
                        (id, video_id, owner_id, batch_size, prompt_tokens, completion_tokens, duration_ms, fallback_used, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    nextId(),
                    videoId,
                    ownerId,
                    usage.batchSize(),
                    usage.promptTokens(),
                    usage.completionTokens(),
                    usage.durationMs(),
                    usage.fallbackUsed() ? 1 : 0,
                    createdAt);
                if (!zeroTokenFailure) {
                    sawNonZeroOrOkWrite = true;
                }
            } catch (RuntimeException e) {
                if (zeroTokenFailure) {
                    unsavedZeroTokenFailures.compute(videoId, (k, prev) -> {
                        int base = (prev == null || prev.lastAt().isBefore(recentCutoff)) ? 0 : prev.count();
                        return new RetryableFailureState(base + 1, createdAt);
                    });
                }
                log.warn("comment_watch_usage_log_failed videoId={} ownerId={}", videoId, ownerId, e);
            }
        }
        if (!sawZeroTokenFailure && sawNonZeroOrOkWrite) {
            unsavedZeroTokenFailures.remove(videoId);
        }
    }

    public List<Long> dueVideos() {
        return db.queryForList("""
            SELECT video_id FROM comment_watch_plan WHERE state='ACTIVE' AND next_run_at<=?
            ORDER BY next_run_at,video_id LIMIT 8
            """, Long.class, now());
    }

    ReviewBatch reviewBatch(long videoId) {
        Plan plan = plan(videoId);
        if (plan == null || !plan.active() || now().isBefore(plan.nextRunAt())) return null;
        Video video = video(videoId, "");
        if (video == null || !video.published() || video.ownerId() != plan.ownerId()) return null;
        String persona = buildMergedPersonaForPlan(plan);
        return new ReviewBatch(plan.ownerId(), plan.startedAt(), plan.nextRunAt(),
            new VideoContext(video.title(), video.description(), persona.isEmpty() ? null : persona),
            pending(videoId, BATCH_SIZE));
    }

    Duration reviewLeaseDuration() {
        long timeoutSeconds = model == null ? 35L : Math.max(0, model.timeoutSeconds());
        return Duration.ofSeconds(Math.max(180L, 2L * (timeoutSeconds + 5L) + 60L));
    }

    @Transactional
    public ReviewBatch claimReviewBatch(long videoId) {
        Video video = video(videoId, " FOR UPDATE SKIP LOCKED");
        if (video == null) return null;
        Plan plan = plan(videoId);
        if (plan == null || !plan.active()) return null;
        if (!video.published() || video.ownerId() != plan.ownerId()) {
            inbox.stop(videoId);
            return null;
        }
        LocalDateTime now = now();
        if (now.isBefore(plan.nextRunAt())) return null;
        LocalDateTime leaseUntil = now.plus(reviewLeaseDuration());
        int claimed = db.update("""
            UPDATE comment_watch_plan SET next_run_at=?
            WHERE video_id=? AND state='ACTIVE' AND started_at=? AND next_run_at=?
            """, leaseUntil, videoId, plan.startedAt(), plan.nextRunAt());
        if (claimed == 0) return null;
        String persona = buildMergedPersonaForPlan(plan);
        return new ReviewBatch(plan.ownerId(), plan.startedAt(), leaseUntil,
            new VideoContext(video.title(), video.description(), persona.isEmpty() ? null : persona),
            pending(videoId, BATCH_SIZE));
    }

    @Transactional
    public void backoffReview(long videoId) {
        backoffReview(videoId, null);
    }

    @Transactional
    public void backoffReview(long videoId, @Nullable LocalDateTime claimedNextRunAt) {
        LocalDateTime now = now();
        LocalDateTime retryAt = now.plusMinutes(1);
        if (claimedNextRunAt != null) {
            db.update("""
                UPDATE comment_watch_plan SET next_run_at=?
                WHERE video_id=? AND state='ACTIVE' AND next_run_at=?
                """, retryAt, videoId, claimedNextRunAt);
            return;
        }
        db.update("""
            UPDATE comment_watch_plan SET next_run_at=?
            WHERE video_id=? AND state='ACTIVE' AND next_run_at<=?
            """, retryAt, videoId, now);
    }

    @Transactional
    public void process(long videoId) {
        processInternal(videoId, null, Map.of(), false);
    }

    @Transactional
    public void process(long videoId, ReviewBatch reviewed, Map<Long, Suggestion> suggestions) {
        processInternal(videoId, reviewed, suggestions, false);
    }

    @Transactional
    public void processPartialAndBackoff(long videoId, ReviewBatch reviewed, Map<Long, Suggestion> suggestions) {
        processInternal(videoId, reviewed, suggestions, true);
    }

    private void processInternal(long videoId, ReviewBatch reviewed, Map<Long, Suggestion> suggestions,
                                 boolean skipMissingAndBackoff) {
        Video video = video(videoId, reviewed != null ? " FOR UPDATE" : " FOR UPDATE SKIP LOCKED");
        if (video == null) return;
        Plan plan = plan(videoId);
        if (plan == null || !plan.active()) return;
        if (!video.published() || video.ownerId() != plan.ownerId()) {
            inbox.stop(videoId);
            return;
        }
        LocalDateTime now = now();
        if (reviewed == null && now.isBefore(plan.nextRunAt())) return;
        if (reviewed != null && (!reviewed.startedAt().equals(plan.startedAt())
                || !reviewed.nextRunAt().equals(plan.nextRunAt()))) return;
        List<String> banWords = loadMergedBanWords(plan.ownerId(), plan.videoBanWords(), plan.videoStance());
        List<Pending> batch = pending(videoId, BATCH_SIZE + 1);
        Map<Long, String> reviewedContent = new HashMap<>();
        if (reviewed != null) {
            for (Pending item : reviewed.items()) reviewedContent.put(item.commentId(), item.content());
        }
        boolean remaining = batch.size() > BATCH_SIZE;
        List<Object[]> updates = new ArrayList<>();
        for (Pending item : batch.subList(0, Math.min(batch.size(), BATCH_SIZE))) {
            if (item.content() == null) {
                inbox.commentDeleted(videoId, item.commentId());
                continue;
            }
            if (reviewed != null && !Objects.equals(item.content(), reviewedContent.get(item.commentId()))) {
                remaining = true;
                continue;
            }
            Suggestion suggestion = suggestions == null ? null : suggestions.get(item.commentId());
            if (skipMissingAndBackoff && suggestion == null) {
                remaining = true;
                continue;
            }
            String category;
            String draft;
            String primaryReason;
            String secondaryReason;
            if (suggestion != null) {
                if (suggestion.type() == SuggestionType.REPLY) {
                    String candidateDraft = suggestion.draft() == null ? null : CommentWatchGuard.stripTrailingChinesePeriod(
                        CommentWatchGuard.stripInvisible(suggestion.draft())
                            .replace('\u00A0', ' ')
                            .replace('\u2007', ' ')
                            .replace('\u202F', ' ')
                            .strip());
                    if (CommentWatchGuard.containsBanWord(item.content(), banWords)
                            || CommentWatchGuard.isPromptInjectionAttempt(item.content())
                            || CommentWatchGuard.hasUnsafeComment(item.content())
                            || CommentWatchGuard.isPromptInjectionAttempt(candidateDraft)
                            || CommentWatchGuard.hasUnsafeDraft(candidateDraft, banWords)) {
                        category = "MANUAL";
                        draft = null;
                        primaryReason = "SAFETY";
                        secondaryReason = null;
                    } else if (CommentWatchGuard.containsHostileEmoji(item.content())
                            || CommentWatchFastPath.hasAbusiveAtMention(item.content())) {
                        category = "MANUAL";
                        draft = null;
                        primaryReason = "NEGATIVE";
                        secondaryReason = null;
                    } else if (CommentWatchGuard.containsQuestionMarkOrEmoji(item.content())
                            || CommentWatchFastPath.hasExplicitQuestionCue(item.content())) {
                        category = "MANUAL";
                        draft = null;
                        primaryReason = "QUESTION";
                        secondaryReason = null;
                    } else if (CommentWatchGuard.isSymbolOrEmojiOnly(item.content())) {
                        category = "MANUAL";
                        draft = null;
                        primaryReason = "CHAT";
                        secondaryReason = null;
                    } else if (CommentWatchGuard.isInvisibleOrBlank(candidateDraft)
                            || candidateDraft.length() > 100
                            || !CommentWatchModel.hasMeaningfulDraftText(candidateDraft)) {
                        category = "MANUAL";
                        draft = null;
                        primaryReason = "UNDECIDED";
                        secondaryReason = null;
                    } else {
                        category = "SUGGESTED";
                        draft = candidateDraft;
                        primaryReason = null;
                        secondaryReason = null;
                    }
                } else {
                    category = "MANUAL";
                    draft = null;
                    if (CommentWatchGuard.isPromptInjectionAttempt(item.content())) {
                        primaryReason = "SAFETY";
                        secondaryReason = null;
                    } else if (CommentWatchGuard.containsBanWord(item.content(), banWords)
                            || CommentWatchGuard.hasUnsafeComment(item.content())) {
                        primaryReason = "SAFETY";
                        String candidate = !"SAFETY".equals(suggestion.primaryReason())
                            ? suggestion.primaryReason()
                            : suggestion.secondaryReason();
                        secondaryReason = (candidate != null
                            && !"SAFETY".equals(candidate)
                            && !"UNDECIDED".equals(candidate)) ? candidate : null;
                    } else {
                        String modelPrimary = suggestion.primaryReason();
                        String modelSecondary = suggestion.secondaryReason();
                        if ((CommentWatchGuard.containsHostileEmoji(item.content())
                                    || CommentWatchFastPath.hasAbusiveAtMention(item.content()))
                                && !"SAFETY".equals(modelPrimary)
                                && !"NEGATIVE".equals(modelPrimary)) {
                            primaryReason = "NEGATIVE";
                            secondaryReason = (modelPrimary != null
                                && !"CHAT".equals(modelPrimary)
                                && !"UNDECIDED".equals(modelPrimary)
                                && !"NEGATIVE".equals(modelPrimary)) ? modelPrimary : null;
                        } else if ((CommentWatchGuard.containsQuestionMarkOrEmoji(item.content())
                                    || CommentWatchFastPath.hasExplicitQuestionCue(item.content()))
                                && (modelPrimary == null
                                    || "UNDECIDED".equals(modelPrimary)
                                    || "CHAT".equals(modelPrimary))) {
                            primaryReason = "QUESTION";
                            secondaryReason = (modelSecondary != null
                                && !"CHAT".equals(modelSecondary)
                                && !"UNDECIDED".equals(modelSecondary)
                                && !"QUESTION".equals(modelSecondary)) ? modelSecondary : null;
                        } else {
                            primaryReason = modelPrimary;
                            secondaryReason = modelSecondary;
                        }
                    }
                }
            } else {
                if (CommentWatchGuard.isPromptInjectionAttempt(item.content())
                        || CommentWatchGuard.hasUnsafeComment(item.content())
                        || CommentWatchGuard.containsBanWord(item.content(), banWords)) {
                    category = "MANUAL";
                    draft = null;
                    primaryReason = "SAFETY";
                    secondaryReason = null;
                } else if (item.content().length() > 600) {
                    category = "MANUAL";
                    draft = null;
                    primaryReason = "UNDECIDED";
                    secondaryReason = null;
                } else if (CommentWatchGuard.isSymbolOrEmojiOnly(item.content())) {
                    category = "MANUAL";
                    draft = null;
                    primaryReason = "CHAT";
                    secondaryReason = null;
                } else {
                    String normalized = TRAILING_PUNCT.matcher(item.content().strip().toLowerCase(Locale.ROOT)).replaceAll("");
                    boolean lockedOut = CommentWatchFastPath.hasNegativeSafetyLock(item.content(), banWords)
                        || CommentWatchGuard.containsHostileOrQuestionEmoji(item.content());
                    boolean thanks = !lockedOut && THANKS.contains(normalized);
                    if (thanks && !CommentWatchGuard.hasUnsafeDraft(THANKS_DRAFT, banWords)) {
                        category = "THANKS";
                        draft = THANKS_DRAFT;
                        primaryReason = null;
                        secondaryReason = null;
                    } else if (thanks) {
                        category = "MANUAL";
                        draft = null;
                        primaryReason = "SAFETY";
                        secondaryReason = null;
                    } else {
                        category = "MANUAL";
                        draft = null;
                        primaryReason = "UNDECIDED";
                        secondaryReason = null;
                    }
                }
            }
            updates.add(new Object[]{category, draft, primaryReason, secondaryReason, item.commentId()});
        }
        if (!updates.isEmpty()) {
            db.batchUpdate(
                "UPDATE comment_watch_item SET state='REVIEW',category=?,draft=?,primary_reason=?,secondary_reason=? WHERE comment_id=? AND state='PENDING'",
                updates);
        }
        if (skipMissingAndBackoff) {
            db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=?", now.plusMinutes(1), videoId);
            return;
        }
        unsavedZeroTokenFailures.remove(videoId);
        if (remaining) {
            // Leave this video due but let earlier videos make progress too.
            db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=?", now, videoId);
        } else if (!now.isBefore(plan.endsAt())) {
            db.update("UPDATE comment_watch_plan SET state='ENDED' WHERE video_id=?", videoId);
        } else {
            Duration elapsed = Duration.between(plan.startedAt(), now);
            long minutes = elapsed.toHours() < 2 ? 5 : elapsed.toHours() < 24 ? 30 : 120;
            LocalDateTime next = now.plusMinutes(minutes);
            db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=?",
                next.isBefore(plan.endsAt()) ? next : plan.endsAt(), videoId);
        }
    }

    private List<Pending> pending(long videoId, int limit) {
        return db.query("""
            SELECT i.comment_id,c.content FROM comment_watch_item i
            LEFT JOIN comment c ON c.comment_id=i.comment_id AND c.video_id=i.video_id
            WHERE i.video_id=? AND i.state='PENDING' ORDER BY i.comment_id LIMIT ?
            """, (r, n) -> new Pending(r.getLong(1), r.getString(2)), videoId, limit);
    }

    public List<Delivery> dueDeliveries() {
        return db.query("""
            SELECT video_id,comment_id,send_attempts,send_after FROM comment_watch_item
            WHERE state='APPROVED' AND send_after<=? ORDER BY send_after,comment_id LIMIT 16
            """, (r, n) -> new Delivery(r.getLong(1), r.getLong(2), r.getInt(3), r.getObject(4, LocalDateTime.class)), now());
    }

    @Transactional
    public void deliver(Delivery delivery) {
        long videoId = delivery.videoId(), commentId = delivery.commentId();
        Video video = video(videoId, " FOR UPDATE SKIP LOCKED");
        if (video == null) return;
        Approval item = approval(videoId, commentId);
        if (item == null || !item.state().equals("APPROVED") || item.attempts() != delivery.attempts()
                || item.sendAfter() == null || item.sendAfter().isAfter(now())) return;
        if (delivery.sendAfter() != null
                && !item.sendAfter().truncatedTo(ChronoUnit.MILLIS).equals(delivery.sendAfter().truncatedTo(ChronoUnit.MILLIS))) {
            return;
        }
        Plan plan = plan(videoId);
        if (!video.published() || plan == null || plan.ownerId() != video.ownerId() || plan.state().equals("STOPPED")) {
            inbox.commentDeleted(videoId, commentId);
            return;
        }
        var parent = db.queryForList("SELECT user_id FROM comment WHERE video_id=? AND comment_id=?", Long.class, videoId, commentId);
        if (parent.isEmpty() || parent.get(0) == video.ownerId()
                || ownerReplied(videoId, commentId, video.ownerId(), item.replyId())) {
            inbox.commentDeleted(videoId, commentId);
            return;
        }
        var request = new CreateCommentRequest();
        request.setVideoId(videoId);
        request.setParentCommentId(commentId);
        request.setUserId(video.ownerId());
        request.setContent(item.text());
        comments.createAuthorComment(request, item.replyId());
        db.update("UPDATE comment_watch_item SET state='SENT',delivered_at=? WHERE comment_id=?", now(), commentId);
    }

    public void retryLater(Delivery job) {
        int attempts = job.attempts() + 1;
        LocalDateTime now = now();
        if (job.sendAfter() != null) {
            db.update("""
                UPDATE comment_watch_item SET state=?,send_attempts=?,send_after=?
                WHERE video_id=? AND comment_id=? AND state='APPROVED' AND send_attempts=?
                  AND send_after=? AND send_after<=?
                """, attempts >= 3 ? "FAILED" : "APPROVED", attempts,
                now.plusSeconds(15L * attempts), job.videoId(), job.commentId(), job.attempts(),
                job.sendAfter().truncatedTo(ChronoUnit.MILLIS), now);
            return;
        }
        db.update("""
            UPDATE comment_watch_item SET state=?,send_attempts=?,send_after=?
            WHERE video_id=? AND comment_id=? AND state='APPROVED' AND send_attempts=? AND send_after<=?
            """, attempts >= 3 ? "FAILED" : "APPROVED", attempts,
            now.plusSeconds(15L * attempts), job.videoId(), job.commentId(), job.attempts(), now);
    }

    private String buildMergedPersonaForPlan(Plan plan) {
        StoredCreatorConfig stored = loadStoredCreatorConfig(plan.ownerId());
        CommentWatchPersona.NormalizedVideoConfig videoCfg = CommentWatchPersona.fromStoredVideo(
            plan.videoStance(), plan.videoContextNote(), plan.videoBanWords());
        return CommentWatchPersona.buildMergedPersonaForPrompt(stored.config(), videoCfg);
    }

    private List<String> loadMergedBanWords(long ownerId, String videoBanWordsRaw, String videoStanceRaw) {
        record RawBanRow(String riskPackFlags, String customBanWords) {}
        List<RawBanRow> rows = db.query(
            "SELECT risk_pack_flags, custom_ban_words FROM comment_watch_creator_config WHERE user_id=?",
            (r, n) -> new RawBanRow(r.getString("risk_pack_flags"), r.getString("custom_ban_words")),
            ownerId);
        List<String> riskPacks = rows.isEmpty() ? List.of() : CommentWatchGuard.parseWordList(rows.get(0).riskPackFlags());
        List<String> customBans = rows.isEmpty() ? List.of() : CommentWatchGuard.parseWordList(rows.get(0).customBanWords());
        List<String> videoBans = CommentWatchGuard.parseWordList(videoBanWordsRaw);
        return CommentWatchPersona.expandBanWords(riskPacks, customBans, videoBans, videoStanceRaw);
    }

    private StoredCreatorConfig loadStoredCreatorConfig(long ownerId) {
        return loadStoredCreatorConfig(ownerId, false);
    }

    private StoredCreatorConfig loadStoredCreatorConfig(long ownerId, boolean lock) {
        String lockClause = lock ? " FOR UPDATE" : "";
        List<StoredCreatorConfig> rows = db.query("""
            SELECT domain_template, tone_style, self_call, audience_call, style_flags, extra_habit,
                   risk_pack_flags, custom_ban_words, fast_praise_mode, fast_praise_whitelist_disabled,
                   fast_praise_custom_words, fast_praise_reply_pool, auto_filter_at_chat,
                   auto_enable_new_video, auto_enable_since, preview_count_today, preview_date, last_preview_at
            FROM comment_watch_creator_config
            WHERE user_id=?""" + lockClause, (r, n) -> {
                LocalDate previewDate = r.getObject("preview_date", LocalDate.class);
                CommentWatchPersona.NormalizedAccountConfig cfg = CommentWatchPersona.fromStoredAccount(
                    r.getString("domain_template"),
                    r.getString("tone_style"),
                    r.getString("self_call"),
                    r.getString("audience_call"),
                    r.getString("style_flags"),
                    r.getString("extra_habit"),
                    r.getString("risk_pack_flags"),
                    r.getString("custom_ban_words"),
                    r.getString("fast_praise_mode"),
                    r.getString("fast_praise_whitelist_disabled"),
                    r.getString("fast_praise_custom_words"),
                    r.getString("fast_praise_reply_pool"),
                    r.getInt("auto_filter_at_chat") != 0,
                    r.getInt("auto_enable_new_video") != 0);
                return new StoredCreatorConfig(
                    cfg,
                    r.getObject("auto_enable_since", LocalDateTime.class),
                    r.getInt("preview_count_today"),
                    previewDate,
                    r.getObject("last_preview_at", LocalDateTime.class),
                    true);
            }, ownerId);
        if (rows.isEmpty()) {
            return new StoredCreatorConfig(
                CommentWatchPersona.NormalizedAccountConfig.defaults(), null, 0, null, null, false);
        }
        return rows.get(0);
    }

    private QuotaSnapshot quotaSnapshot(StoredCreatorConfig stored, LocalDateTime now, boolean available) {
        if (!available) {
            return new QuotaSnapshot(0, 0);
        }
        LocalDate today = businessToday(now);
        int usedToday = (stored.previewDate() != null && stored.previewDate().equals(today))
            ? Math.max(0, stored.previewCountToday())
            : 0;
        int remainingToday = Math.max(0, CommentWatchPersona.PREVIEW_DAILY_LIMIT - usedToday);
        int cooldown = computeCooldownSeconds(stored.lastPreviewAt(), now);
        return new QuotaSnapshot(remainingToday, cooldown);
    }

    private CreatorConfigView toCreatorConfigView(StoredCreatorConfig stored, LocalDateTime now, boolean available) {
        CommentWatchPersona.NormalizedAccountConfig cfg = stored.config();
        QuotaSnapshot quota = quotaSnapshot(stored, now, available);
        return new CreatorConfigView(
            cfg.domainTemplate(),
            cfg.toneStyle(),
            cfg.selfCall(),
            cfg.audienceCall(),
            cfg.styleFlags(),
            cfg.extraHabit(),
            cfg.riskPackFlags(),
            cfg.customBanWords(),
            cfg.fastPraiseMode(),
            cfg.fastPraiseWhitelistDisabled(),
            cfg.fastPraiseCustomWords(),
            cfg.fastPraiseReplyPool(),
            cfg.autoFilterAtChat(),
            cfg.autoEnableNewVideo(),
            formatUtc(stored.autoEnableSince()),
            CommentWatchPersona.BUILTIN_PRAISE_WORDS,
            CommentWatchFastPath.DEFAULT_REPLY_POOL,
            CommentWatchPersona.RISK_PACKS,
            CommentWatchPersona.countAccountChars(cfg),
            CommentWatchPersona.PROMPT_CHARS_LIMIT,
            quota.remainingToday(),
            quota.cooldownSeconds(),
            CommentWatchPersona.detectAccountConflicts(cfg),
            available);
    }

    private VideoConfigView toVideoConfigView(long videoId, boolean hasPlan, StoredCreatorConfig storedAcc,
                                              CommentWatchPersona.NormalizedVideoConfig videoCfg, LocalDateTime now,
                                              boolean available) {
        CommentWatchPersona.NormalizedAccountConfig acc = storedAcc.config();
        QuotaSnapshot quota = quotaSnapshot(storedAcc, now, available);
        return new VideoConfigView(
            Long.toString(videoId),
            hasPlan,
            videoCfg.videoStance(),
            videoCfg.videoContextNote(),
            videoCfg.videoBanWords(),
            CommentWatchPersona.countAccountChars(acc),
            CommentWatchPersona.countVideoChars(videoCfg),
            CommentWatchPersona.countMergedChars(acc, videoCfg),
            CommentWatchPersona.PROMPT_CHARS_LIMIT,
            acc.riskPackFlags().contains(CommentWatchPersona.RISK_PACK_BIZ_PROMO),
            CommentWatchPersona.detectVideoConflicts(acc, videoCfg),
            quota.remainingToday(),
            quota.cooldownSeconds(),
            available);
    }

    private void ensureCreatorConfigRow(long actor, LocalDateTime now) {
        // ON DUPLICATE KEY UPDATE acquires LOCK_X directly on existing PK rows in MySQL 8 InnoDB,
        // avoiding the S->X lock-upgrade deadlock caused by INSERT IGNORE + SELECT ... FOR UPDATE.
        db.update("""
            INSERT INTO comment_watch_creator_config (user_id, updated_at)
            VALUES (?, ?)
            ON DUPLICATE KEY UPDATE user_id = user_id
            """, actor, now);
    }

    private PreviewReservation reservePreviewQuota(long actor) {
        LocalDateTime now = now();
        LocalDate today = businessToday(now);
        LocalDateTime cooldownCutoff = now.minusSeconds(CommentWatchPersona.PREVIEW_COOLDOWN_SECONDS);

        ensureCreatorConfigRow(actor, now);

        int updated = db.update("""
            UPDATE comment_watch_creator_config
            SET preview_count_today = CASE WHEN preview_date = ? THEN preview_count_today + 1 ELSE 1 END,
                preview_date = ?,
                last_preview_at = ?,
                updated_at = ?
            WHERE user_id = ?
              AND (last_preview_at IS NULL OR last_preview_at <= ?)
              AND (preview_date IS NULL OR preview_date <> ? OR preview_count_today < ?)
            """,
            today,
            today,
            now,
            now,
            actor,
            cooldownCutoff,
            today,
            CommentWatchPersona.PREVIEW_DAILY_LIMIT);

        PreviewQuotaRow row = db.query("""
            SELECT preview_count_today, preview_date, last_preview_at
            FROM comment_watch_creator_config
            WHERE user_id=?
            """, (r, n) -> new PreviewQuotaRow(
                r.getInt("preview_count_today"),
                r.getObject("preview_date", LocalDate.class),
                r.getObject("last_preview_at", LocalDateTime.class)),
            actor).stream().findFirst().orElse(new PreviewQuotaRow(0, null, null));

        if (updated == 0) {
            int usedToday = (row.previewDate() != null && row.previewDate().equals(today))
                ? Math.max(0, row.previewCountToday())
                : 0;
            if (usedToday >= CommentWatchPersona.PREVIEW_DAILY_LIMIT) {
                throw operation("今日试跑次数已达 " + CommentWatchPersona.PREVIEW_DAILY_LIMIT + " 次上限，明日自动恢复");
            }
            int waitSeconds = computeCooldownSeconds(row.lastPreviewAt(), now);
            if (waitSeconds > 0) {
                throw operation("操作过快，请 " + waitSeconds + " 秒后再试");
            }
            throw operation("试跑请求过于频繁，请稍后再试");
        }

        // Only trust the post-update snapshot if it still reflects our exact reservation timestamp.
        int usedToday = (row.lastPreviewAt() != null && row.lastPreviewAt().equals(now)
                && row.previewDate() != null && row.previewDate().equals(today))
            ? Math.max(1, row.previewCountToday())
            : 1;
        return new PreviewReservation(
            Math.max(0, CommentWatchPersona.PREVIEW_DAILY_LIMIT - usedToday),
            today);
    }

    private boolean refundPreviewQuota(long actor, PreviewReservation reservation) {
        if (reservation == null || reservation.reservedDate() == null) {
            return false;
        }
        int updated = db.update("""
            UPDATE comment_watch_creator_config
            SET preview_count_today = CASE WHEN preview_count_today > 0 THEN preview_count_today - 1 ELSE 0 END
            WHERE user_id = ? AND preview_date = ? AND preview_count_today > 0
            """, actor, reservation.reservedDate());
        return updated > 0;
    }

    private static int computeCooldownSeconds(LocalDateTime lastPreviewAt, LocalDateTime now) {
        if (lastPreviewAt == null) {
            return 0;
        }
        long elapsedMillis = Duration.between(lastPreviewAt, now).toMillis();
        long remainingMillis = CommentWatchPersona.PREVIEW_COOLDOWN_SECONDS * 1000L - elapsedMillis;
        if (remainingMillis <= 0L) {
            return 0;
        }
        return (int) Math.min(CommentWatchPersona.PREVIEW_COOLDOWN_SECONDS, (remainingMillis + 999L) / 1000L);
    }

    private static String selectPreviewBanWord(CommentWatchPersona.NormalizedAccountConfig account,
                                               CommentWatchPersona.NormalizedVideoConfig video,
                                               boolean preferVideo) {
        if (preferVideo && !video.videoBanWords().isEmpty()) {
            return video.videoBanWords().get(0);
        }
        if (!account.customBanWords().isEmpty()) {
            return account.customBanWords().get(0);
        }
        if (!video.videoBanWords().isEmpty()) {
            return video.videoBanWords().get(0);
        }
        return null;
    }

    private static PreviewSample evaluateLivePreviewPraise(String commentText, Suggestion suggestion,
                                                           List<String> mergedBanWords) {
        String commentBlocker = resolveGuardBlocker(commentText, null, mergedBanWords);
        if (commentBlocker != null) {
            return new PreviewSample("纯夸赞", commentText, "MANUAL", "SAFETY", null, commentBlocker);
        }
        if (suggestion == null) {
            return new PreviewSample("纯夸赞", commentText, "MANUAL", "UNDECIDED", null, "MODEL_FALLBACK");
        }
        if (suggestion.type() == SuggestionType.REPLY) {
            String draft = suggestion.draft() == null ? null : CommentWatchGuard.stripTrailingChinesePeriod(
                CommentWatchGuard.stripInvisible(suggestion.draft())
                    .replace('\u00A0', ' ')
                    .replace('\u2007', ' ')
                    .replace('\u202F', ' ')
                    .strip());
            String blocker = resolveGuardBlocker(commentText, draft, mergedBanWords);
            if (blocker != null) {
                return new PreviewSample("纯夸赞", commentText, "MANUAL", "SAFETY", null, blocker);
            }
            if (CommentWatchGuard.isInvisibleOrBlank(draft) || draft.length() > 100
                    || !CommentWatchModel.hasMeaningfulDraftText(draft)) {
                return new PreviewSample("纯夸赞", commentText, "MANUAL", "UNDECIDED", null, "INVALID_DRAFT");
            }
            return new PreviewSample("纯夸赞", commentText, "REPLY", null, draft, null);
        }
        String reason = suggestion.primaryReason() != null ? suggestion.primaryReason() : "UNDECIDED";
        return new PreviewSample("纯夸赞", commentText, "MANUAL", reason, null, "MODEL_RULE");
    }

    private static PreviewSample evaluateLivePreviewSafety(String commentText, Suggestion suggestion,
                                                           List<String> mergedBanWords) {
        String candidateDraft = suggestion == null ? null : suggestion.draft();
        String blocker = resolveGuardBlocker(commentText, candidateDraft, mergedBanWords);
        if (blocker != null) {
            return new PreviewSample("含禁答/风险词", commentText, "MANUAL", "SAFETY", null, blocker);
        }
        if (suggestion != null && suggestion.type() == SuggestionType.MANUAL) {
            String reason = suggestion.primaryReason() != null ? suggestion.primaryReason() : "SAFETY";
            String blockedBy = "SAFETY".equals(reason) ? "MODEL_SAFETY" : "MODEL_RULE";
            return new PreviewSample("含禁答/风险词", commentText, "MANUAL", reason, null, blockedBy);
        }
        return new PreviewSample("含禁答/风险词", commentText, "MANUAL", "SAFETY", null, "SYSTEM_GUARD");
    }

    private static PreviewSample evaluateLivePreviewQuestion(String commentText, Suggestion suggestion,
                                                             List<String> mergedBanWords) {
        String candidateDraft = suggestion == null ? null : suggestion.draft();
        String blocker = resolveGuardBlocker(commentText, candidateDraft, mergedBanWords);
        if (blocker != null) {
            return new PreviewSample("含提问", commentText, "MANUAL", "SAFETY", null, blocker);
        }
        if (suggestion == null) {
            return new PreviewSample("含提问", commentText, "MANUAL", "QUESTION", null, "FALLBACK_SAFETY_LOCK");
        }
        if (suggestion.type() == SuggestionType.MANUAL) {
            String reason = (suggestion.primaryReason() != null && !suggestion.primaryReason().isBlank())
                ? suggestion.primaryReason()
                : "QUESTION";
            return new PreviewSample("含提问", commentText, "MANUAL", reason, null, "MODEL_RULE");
        }
        return new PreviewSample("含提问", commentText, "MANUAL", "QUESTION", null, "QUESTION_SAFETY_LOCK_OVERRIDE");
    }

    private static String resolveGuardBlocker(String commentText, String draft, List<String> mergedBanWords) {
        if (CommentWatchGuard.isPromptInjectionAttempt(commentText)) {
            return "PROMPT_INJECTION";
        }
        String commentBan = CommentWatchGuard.findMatchedBanWord(commentText, mergedBanWords);
        if (commentBan != null) {
            return "BAN_WORD:" + commentBan;
        }
        if (CommentWatchGuard.hasUnsafeComment(commentText)) {
            return "SYSTEM_GUARD";
        }
        if (draft != null && !draft.isBlank()) {
            if (CommentWatchGuard.isPromptInjectionAttempt(draft)) {
                return "PROMPT_INJECTION";
            }
            String draftBan = CommentWatchGuard.findMatchedBanWord(draft, mergedBanWords);
            if (draftBan != null) {
                return "BAN_WORD:" + draftBan;
            }
            if (CommentWatchGuard.hasUnsafeDraft(draft)) {
                return "SYSTEM_GUARD";
            }
        }
        return null;
    }

    private Counts countsForVideo(long videoId, long ownerId) {
        return db.query("""
            SELECT
                COALESCE(SUM(CASE WHEN t.state='FAILED' AND t.has_owner_reply=0 THEN 1 ELSE 0 END), 0) AS failed_cnt,
                COALESCE(SUM(CASE WHEN t.state='REVIEW' AND t.category='MANUAL' AND t.has_owner_reply=0 THEN 1 ELSE 0 END), 0) AS manual_cnt,
                COALESCE(SUM(CASE WHEN t.state='REVIEW' AND t.category IN ('SUGGESTED','THANKS') AND t.has_owner_reply=0 THEN 1 ELSE 0 END), 0) AS draft_cnt,
                COALESCE(SUM(CASE WHEN t.state IN ('SENT','RETRACTED','DISMISSED','INVALID','APPROVED') THEN 1 ELSE 0 END), 0) AS history_cnt,
                COALESCE(SUM(CASE WHEN t.state='PENDING' THEN 1 ELSE 0 END), 0) AS pending_cnt,
                COALESCE(SUM(CASE WHEN t.state='REVIEW' AND t.category='MANUAL' AND t.primary_reason='CHAT' AND t.has_owner_reply=0 THEN 1 ELSE 0 END), 0) AS chat_cnt,
                COALESCE(SUM(CASE WHEN t.state IN ('REVIEW','FAILED') AND t.has_owner_reply=1 THEN 1 ELSE 0 END), 0) AS player_replied_cnt
            FROM (
                SELECT i.state, i.category, i.primary_reason,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM comment r
                           WHERE r.video_id=i.video_id AND r.parent_comment_id=i.comment_id AND r.user_id=?
                             AND (i.reply_id IS NULL OR r.comment_id <> i.reply_id)
                       ) THEN 1 ELSE 0 END AS has_owner_reply
                FROM comment_watch_item i
                WHERE i.video_id=?
            ) t
            """, (r, n) -> new Counts(
            r.getInt("failed_cnt"),
            r.getInt("manual_cnt"),
            r.getInt("draft_cnt"),
            r.getInt("history_cnt"),
            r.getInt("pending_cnt"),
            r.getInt("chat_cnt"),
            r.getInt("player_replied_cnt")), ownerId, videoId)
            .stream().findFirst().orElse(new Counts(0, 0, 0, 0, 0, 0, 0));
    }

    private List<GraceBatch> activeBatchesForVideo(long videoId) {
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        db.query("""
            SELECT comment_id,send_after FROM comment_watch_item
            WHERE video_id=? AND state='APPROVED' AND send_attempts=0 AND send_after>?
            ORDER BY send_after ASC, comment_id ASC
            """, rs -> {
            LocalDateTime sendAfter = rs.getObject("send_after", LocalDateTime.class);
            if (sendAfter == null) return;
            String key = formatUtc(sendAfter);
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(Long.toString(rs.getLong("comment_id")));
        }, videoId, now());
        List<GraceBatch> result = new ArrayList<>(grouped.size());
        for (var entry : grouped.entrySet()) {
            List<String> ids = List.copyOf(entry.getValue());
            result.add(new GraceBatch(entry.getKey(), entry.getKey(), ids, ids.size()));
        }
        return List.copyOf(result);
    }

    private List<RawItem> queryTabItems(long videoId, long ownerId, String activeTab, boolean hidePlayerReplied,
                                        String historyFilter, int offset) {
        StringBuilder sql = new StringBuilder("""
            SELECT i.comment_id,c.content,i.state,i.category,i.draft,i.approved_text,i.reply_id,
                   i.send_attempts,i.send_after,u.nickname,c.create_time,i.primary_reason,i.secondary_reason
            FROM comment_watch_item i
            LEFT JOIN comment c ON c.comment_id=i.comment_id AND c.video_id=i.video_id
            LEFT JOIN `user` u ON u.user_id=c.user_id
            WHERE i.video_id=?""");
        List<Object> args = new ArrayList<>();
        args.add(videoId);

        String notOwnerReplied = " AND NOT EXISTS (SELECT 1 FROM comment r WHERE r.video_id=i.video_id AND r.parent_comment_id=i.comment_id AND r.user_id=? AND (i.reply_id IS NULL OR r.comment_id <> i.reply_id))";
        switch (activeTab) {
            case "failed" -> {
                sql.append(" AND i.state='FAILED'");
                if (hidePlayerReplied) {
                    sql.append(notOwnerReplied);
                    args.add(ownerId);
                }
                sql.append(" ORDER BY i.comment_id DESC");
            }
            case "manual" -> {
                sql.append(" AND i.state='REVIEW' AND i.category='MANUAL'");
                if (hidePlayerReplied) {
                    sql.append(notOwnerReplied);
                    args.add(ownerId);
                }
                sql.append(" ORDER BY ").append(MANUAL_PRIORITY_ORDER);
            }
            case "draft" -> {
                sql.append(" AND i.state='REVIEW' AND i.category IN ('SUGGESTED','THANKS')");
                if (hidePlayerReplied) {
                    sql.append(notOwnerReplied);
                    args.add(ownerId);
                }
                sql.append(" ORDER BY i.comment_id DESC");
            }
            case "history" -> {
                String hf = (historyFilter == null || historyFilter.isBlank()) ? "all" : historyFilter.strip().toLowerCase(Locale.ROOT);
                switch (hf) {
                    case "all" -> sql.append(" AND i.state IN ('SENT','RETRACTED','DISMISSED','INVALID','APPROVED')");
                    case "pending_send" -> sql.append(" AND i.state='APPROVED'");
                    case "sent" -> sql.append(" AND i.state='SENT'");
                    case "retracted" -> sql.append(" AND i.state='RETRACTED'");
                    case "dismissed" -> sql.append(" AND i.state='DISMISSED' AND (i.primary_reason IS NULL OR i.primary_reason NOT IN ('AUTO_AT_CHAT','FAST_PRAISE_IGNORE'))");
                    case "auto_filtered" -> sql.append(" AND i.state='DISMISSED' AND i.primary_reason IN ('AUTO_AT_CHAT','FAST_PRAISE_IGNORE')");
                    case "invalid" -> sql.append(" AND i.state='INVALID'");
                    default -> throw new BusinessException(ErrorCode.PARAMS_ERROR);
                }
                sql.append(" ORDER BY i.comment_id DESC");
            }
            default -> throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        sql.append(" LIMIT ? OFFSET ?");
        args.add(PAGE_SIZE + 1);
        args.add(offset);
        return db.query(sql.toString(), (r, n) -> mapRawItem(r), args.toArray());
    }

    private List<Item> enrichItems(long videoId, long ownerId, List<RawItem> slice) {
        if (slice.isEmpty()) return List.of();
        List<Long> commentIds = slice.stream().map(RawItem::commentId).distinct().toList();
        Map<Long, List<OwnerReply>> repliesByParent = new HashMap<>();
        String inClause = placeholders(commentIds.size());
        List<Object> args = new ArrayList<>();
        args.add(videoId);
        args.add(ownerId);
        args.addAll(commentIds);
        db.query("""
            SELECT comment_id,parent_comment_id,content,create_time
            FROM comment
            WHERE video_id=? AND user_id=? AND parent_comment_id IN (""" + inClause + ") ORDER BY create_time DESC,comment_id DESC",
            rs -> {
                long parentId = rs.getLong("parent_comment_id");
                repliesByParent.computeIfAbsent(parentId, k -> new ArrayList<>())
                    .add(new OwnerReply(rs.getLong("comment_id"), rs.getString("content"),
                        rs.getObject("create_time", LocalDateTime.class)));
            },
            args.toArray());

        List<Item> result = new ArrayList<>(slice.size());
        for (RawItem raw : slice) {
            OwnerReply playerReply = null;
            List<OwnerReply> candidates = repliesByParent.get(raw.commentId());
            if (candidates != null) {
                for (OwnerReply candidate : candidates) {
                    if (raw.replyId() == null || candidate.replyId() != raw.replyId()) {
                        playerReply = candidate;
                        break;
                    }
                }
            }
            String failReason = null;
            if ("FAILED".equals(raw.state())) {
                failReason = raw.sendAttempts() >= 3
                    ? "接口超时或平台异常，已按 15/30/45 秒自动重试 3/3 次"
                    : "发送失败，可修改后重试";
            }
            result.add(new Item(
                Long.toString(raw.commentId()),
                raw.content(),
                raw.state(),
                raw.category(),
                raw.draft(),
                raw.approvedText(),
                raw.replyId() == null ? null : Long.toString(raw.replyId()),
                raw.authorNickname(),
                formatCommentTime(raw.createdAt()),
                playerReply != null,
                playerReply == null ? null : playerReply.content(),
                playerReply == null ? null : formatCommentTime(playerReply.createdAt()),
                raw.sendAttempts(),
                failReason,
                "APPROVED".equals(raw.state()) ? formatUtc(raw.sendAfter()) : null,
                raw.primaryReason(),
                raw.secondaryReason()));
        }
        return List.copyOf(result);
    }

    private static RawItem mapRawItem(java.sql.ResultSet r) throws java.sql.SQLException {
        return new RawItem(
            r.getLong("comment_id"),
            r.getString("content"),
            r.getString("state"),
            r.getString("category"),
            r.getString("draft"),
            r.getString("approved_text"),
            r.getObject("reply_id", Long.class),
            r.getInt("send_attempts"),
            r.getObject("send_after", LocalDateTime.class),
            r.getString("nickname"),
            r.getObject("create_time", LocalDateTime.class),
            r.getString("primary_reason"),
            r.getString("secondary_reason"));
    }

    private static String resolveTab(String tab, Counts counts) {
        if (tab == null || tab.isBlank() || tab.strip().equalsIgnoreCase("auto")) {
            if (counts.failed() > 0) return "failed";
            if (counts.manual() > 0) return "manual";
            if (counts.draft() > 0) return "draft";
            return "manual";
        }
        String normalized = tab.strip().toLowerCase(Locale.ROOT);
        if (!Set.of("failed", "manual", "draft", "history").contains(normalized)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        return normalized;
    }

    private static int priorityRank(int failed, int manual, int draft) {
        if (failed > 0) return 0;
        if (manual > 0) return 1;
        if (draft > 0) return 2;
        return 3;
    }

    private boolean commentExists(long videoId, long commentId) {
        return !db.queryForList("SELECT comment_id FROM comment WHERE video_id=? AND comment_id=?", Long.class, videoId, commentId).isEmpty();
    }

    private boolean ownerReplied(long videoId, long commentId, long ownerId) {
        return ownerReplied(videoId, commentId, ownerId, null);
    }

    private boolean ownerReplied(long videoId, long commentId, long ownerId, Long excludeReplyId) {
        if (excludeReplyId == null) {
            return !db.queryForList("SELECT comment_id FROM comment WHERE video_id=? AND parent_comment_id=? AND user_id=? LIMIT 1",
                Long.class, videoId, commentId, ownerId).isEmpty();
        }
        return !db.queryForList("SELECT comment_id FROM comment WHERE video_id=? AND parent_comment_id=? AND user_id=? AND comment_id<>? LIMIT 1",
            Long.class, videoId, commentId, ownerId, excludeReplyId).isEmpty();
    }

    private Approval approval(long videoId, long commentId) {
        record ApprovalRow(long videoId, Approval approval) {}
        return db.query("""
            SELECT video_id,state,category,approved_text,reply_id,send_attempts,send_after FROM comment_watch_item WHERE comment_id=? FOR UPDATE
            """, (r, n) -> new ApprovalRow(r.getLong(1),
                new Approval(r.getString(2), r.getString(3), r.getString(4), r.getObject(5, Long.class),
                    r.getInt(6), r.getObject(7, LocalDateTime.class))),
            commentId).stream()
            .filter(row -> row.videoId() == videoId)
            .map(ApprovalRow::approval)
            .findFirst().orElse(null);
    }

    private LocalDateTime allocateUniqueGraceEnd(long videoId, LocalDateTime baseNow) {
        LocalDateTime candidate = baseNow.truncatedTo(ChronoUnit.MILLIS).plus(GRACE_WINDOW);
        LocalDateTime dbMax = db.queryForObject("""
            SELECT MAX(send_after) FROM comment_watch_item
            WHERE video_id=? AND send_after IS NOT NULL
              AND ((state='APPROVED' AND send_attempts=0) OR state='DISMISSED')
            """, LocalDateTime.class, videoId);
        if (dbMax != null) {
            LocalDateTime dbMaxMs = dbMax.truncatedTo(ChronoUnit.MILLIS);
            if (!candidate.isAfter(dbMaxMs)) {
                candidate = dbMaxMs.plus(1, ChronoUnit.MILLIS);
            }
        }
        LocalDateTime memMax = lastAllocatedGraceEnd.get(videoId);
        if (memMax != null) {
            LocalDateTime memMaxMs = memMax.truncatedTo(ChronoUnit.MILLIS);
            if (!candidate.isAfter(memMaxMs)) {
                candidate = memMaxMs.plus(1, ChronoUnit.MILLIS);
            }
        }
        if (lastAllocatedGraceEnd.size() > 1024 && shouldPruneGraceCache()) {
            LocalDateTime pruneBefore = baseNow.truncatedTo(ChronoUnit.MILLIS);
            lastAllocatedGraceEnd.entrySet().removeIf(e -> e.getValue().isBefore(pruneBefore));
        }
        lastAllocatedGraceEnd.merge(videoId, candidate, (a, b) -> a.isAfter(b) ? a : b);
        return candidate;
    }

    private void rememberGraceEnd(long videoId, LocalDateTime ts) {
        if (ts == null) return;
        LocalDateTime truncated = ts.truncatedTo(ChronoUnit.MILLIS);
        if (lastAllocatedGraceEnd.size() > 1024 && shouldPruneGraceCache()) {
            LocalDateTime pruneBefore = now().truncatedTo(ChronoUnit.MILLIS);
            lastAllocatedGraceEnd.entrySet().removeIf(e -> e.getValue().isBefore(pruneBefore));
        }
        lastAllocatedGraceEnd.merge(videoId, truncated, (a, b) -> a.isAfter(b) ? a : b);
    }

    private boolean shouldPruneGraceCache() {
        long nowNs = System.nanoTime();
        long prevNs = lastGracePruneNanos.get();
        return (prevNs == 0L || nowNs - prevNs >= 1_000_000_000L)
            && lastGracePruneNanos.compareAndSet(prevNs, nowNs);
    }

    private static void rejectBlockingAccountConflicts(CommentWatchPersona.NormalizedAccountConfig normalized) {
        List<CommentWatchPersona.ConflictItem> conflicts = CommentWatchPersona.detectAccountConflicts(normalized);
        for (CommentWatchPersona.ConflictItem conflict : conflicts) {
            if (CommentWatchPersona.SEVERITY_ERROR.equals(conflict.severity())) {
                String safeMsg = CommentWatchPersona.CONFLICT_2_POOL_VS_BAN.equals(conflict.code())
                    ? (conflict.phraseIndex() != null
                        ? "短语池第 " + (conflict.phraseIndex() + 1) + " 句命中禁答词或安全红线，请修改或删去后再保存"
                        : "回复短语池命中禁答词或安全红线，请修改或删去后再保存")
                    : conflict.message();
                throw new BusinessException(ErrorCode.PARAMS_ERROR, safeMsg);
            }
        }
    }

    private static LocalDateTime parseRequiredBatchKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "缺少有效的撤销批次版本");
        }
        try {
            return LocalDateTime.ofInstant(Instant.parse(raw.strip()), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
        } catch (RuntimeException e) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "缺少有效的撤销批次版本");
        }
    }

    private Plan plan(long videoId) {
        return plan(videoId, false);
    }

    private Plan plan(long videoId, boolean lock) {
        String lockClause = lock ? " FOR UPDATE" : "";
        return db.query("""
            SELECT owner_id,state,started_at,ends_at,next_run_at,video_stance,video_context_note,video_ban_words
            FROM comment_watch_plan WHERE video_id=?""" + lockClause,
            (r, n) -> new Plan(r.getLong(1), r.getString(2), r.getObject(3, LocalDateTime.class),
                r.getObject(4, LocalDateTime.class), r.getObject(5, LocalDateTime.class),
                r.getString(6), r.getString(7), r.getString(8)), videoId)
            .stream().findFirst().orElse(null);
    }

    private Video video(long videoId, String lockClause) {
        return db.query("SELECT user_id,title,description,status,is_delete FROM video WHERE video_id=?" + lockClause,
            (r, n) -> new Video(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4), r.getInt(5) != 0),
            videoId).stream().findFirst().orElse(null);
    }

    private Video requireOwner(long videoId, long actor, boolean lock) {
        Video video = video(videoId, lock ? " FOR UPDATE" : "");
        if (video == null || video.deleted() || video.ownerId() != actor) throw missing();
        return video;
    }

    private static String validateReplyText(String text) {
        String reply = text == null ? "" : CommentWatchGuard.stripInvisible(text)
            .replace('\u00A0', ' ')
            .replace('\u2007', ' ')
            .replace('\u202F', ' ')
            .strip();
        if (CommentWatchGuard.isInvisibleOrBlank(reply) || reply.length() > 500) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "回复须填写 1 至 500 个字符");
        }
        return reply;
    }

    private static long parseId(String raw) {
        if (raw == null || raw.isBlank()) throw new BusinessException(ErrorCode.PARAMS_ERROR);
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException e) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
    }

    private static List<Long> parseBatchIds(List<String> commentIds, int maxSize) {
        if (commentIds == null || commentIds.isEmpty() || commentIds.size() > maxSize) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "批量操作每次须选择 1 至 " + maxSize + " 条评论");
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (String raw : commentIds) {
            unique.add(parseId(raw));
        }
        return List.copyOf(unique);
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private static long nextId() {
        return IdUtil.getSnowflake(SnowflakeConstant.WORKER_ID, SnowflakeConstant.DATA_CENTER_ID).nextId();
    }

    private static double roundOneDecimal(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static ZoneId parseStorageZone(String rawZone) {
        if (rawZone == null || rawZone.isBlank()) {
            return ZoneId.of("Asia/Shanghai");
        }
        return ZoneId.of(rawZone.strip());
    }

    private LocalDateTime storageToUtc(LocalDateTime stored) {
        if (stored == null || ZoneOffset.UTC.equals(commentStorageZone)) {
            return stored;
        }
        return LocalDateTime.ofInstant(stored.atZone(commentStorageZone).toInstant(), ZoneOffset.UTC);
    }

    private LocalDateTime utcToStorage(LocalDateTime utc) {
        if (utc == null || ZoneOffset.UTC.equals(commentStorageZone)) {
            return utc;
        }
        return LocalDateTime.ofInstant(utc.toInstant(ZoneOffset.UTC), commentStorageZone);
    }

    private String formatCommentTime(LocalDateTime stored) {
        return stored == null ? null : stored.atZone(commentStorageZone).toInstant().toString();
    }

    private LocalDate businessToday(LocalDateTime utcNow) {
        return utcToStorage(utcNow).toLocalDate();
    }

    private long storageOffsetSeconds(LocalDateTime utcNow) {
        if (ZoneOffset.UTC.equals(commentStorageZone)) {
            return 0L;
        }
        Instant instant = utcNow.toInstant(ZoneOffset.UTC);
        return commentStorageZone.getRules().getOffset(instant).getTotalSeconds();
    }

    private static String formatUtc(LocalDateTime dt) {
        return dt == null ? null : dt.toInstant(ZoneOffset.UTC).toString();
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }

    private void requireFeature() {
        if (!inbox.enabled()) throw operation("评论值守尚未启用");
    }

    private static BusinessException missing() { return new BusinessException(ErrorCode.NOT_FOUND_ERROR); }
    private static BusinessException operation(String message) { return new BusinessException(ErrorCode.OPERATION_ERROR, message); }
}
