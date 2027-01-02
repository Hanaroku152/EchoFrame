package com.orangecode.tianmu.service.impl;


import java.util.*;
import cn.hutool.core.collection.ListUtil;
import com.orangecode.tianmu.application.CommentThreads;
import org.springframework.jdbc.core.JdbcTemplate;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.constants.SnowflakeConstant;
import com.orangecode.tianmu.exception.ThrowUtils;
import com.orangecode.tianmu.mapper.CommentMapper;
import com.orangecode.tianmu.model.dto.video.CancelVideoActionRequest;
import com.orangecode.tianmu.model.dto.video.CreateCommentRequest;
import com.orangecode.tianmu.model.entity.Comment;
import com.orangecode.tianmu.model.entity.User;
import com.orangecode.tianmu.model.entity.VideoStats;
import com.orangecode.tianmu.model.vo.video.CommentResponse;
import com.orangecode.tianmu.model.vo.video.CommentVideoResponse;
import com.orangecode.tianmu.service.CommentService;
import com.orangecode.tianmu.service.UserService;
import com.orangecode.tianmu.service.VideoStatsService;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * @author DP
 * @description 针对表【comment(评论表)】的数据库操作Service实现
 * @createDate 2025-05-07 10:32:46
 */
@Service
@SuppressWarnings({"all"})
public class CommentServiceImpl extends ServiceImpl<CommentMapper, Comment> implements CommentService {
    private static final int MAX_LEGACY_COMMENTS = 5000;
    @Resource private JdbcTemplate db;
    @Resource private com.orangecode.tianmu.application.CreatorWorkspace workspace;
    @Resource private com.orangecode.tianmu.application.CurrentUser currentUser;
    @Resource private com.orangecode.tianmu.application.VideoLookup videoLookup;
    @Resource private com.orangecode.tianmu.application.CommentWatchInbox commentWatchInbox;

    @Resource
    private UserService userService;

    @Resource
    private VideoStatsService videoStatsService;


    @Override
    @Transactional(rollbackFor = Exception.class)
    public CommentResponse createCommentVideo(CreateCommentRequest createCommentRequest) {
        ThrowUtils.throwIf(createCommentRequest==null || createCommentRequest.getVideoId()==null
                || (createCommentRequest.getParentCommentId()!=null && createCommentRequest.getParentCommentId()<0L),
                ErrorCode.PARAMS_ERROR);
        createCommentRequest.setUserId(currentUser.requireMatchingUser(createCommentRequest.getUserId()));
        videoLookup.lockPublished(createCommentRequest.getVideoId());
        Snowflake snowflake = IdUtil.getSnowflake(SnowflakeConstant.WORKER_ID, SnowflakeConstant.DATA_CENTER_ID);
        long commentId = snowflake.nextId();
        CommentResponse response = createAuthorComment(createCommentRequest, commentId);
        if (createCommentRequest.getParentCommentId() == null || createCommentRequest.getParentCommentId() == 0L) {
            commentWatchInbox.capture(
                createCommentRequest.getVideoId(),
                commentId,
                createCommentRequest.getUserId(),
                createCommentRequest.getContent());
        }
        return response;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CommentResponse createAuthorComment(CreateCommentRequest createCommentRequest, long stableId) {

        ThrowUtils.throwIf(createCommentRequest==null || createCommentRequest.getVideoId()==null
                || createCommentRequest.getContent()==null || createCommentRequest.getContent().isBlank()
                || createCommentRequest.getContent().length()>4096,ErrorCode.PARAMS_ERROR);
        long expectedParentId = createCommentRequest.getParentCommentId() == null ? 0L : createCommentRequest.getParentCommentId();
        ThrowUtils.throwIf(expectedParentId < 0L, ErrorCode.PARAMS_ERROR);
        videoLookup.lockExisting(createCommentRequest.getVideoId());

        Comment existing = this.getById(stableId);
        if (existing != null) {
            boolean sameTarget = Objects.equals(existing.getVideoId(), createCommentRequest.getVideoId())
                    && Objects.equals(existing.getUserId(), createCommentRequest.getUserId())
                    && Objects.equals(existing.getParentCommentId() == null ? 0L : existing.getParentCommentId(), expectedParentId);
            ThrowUtils.throwIf(!sameTarget, ErrorCode.CREATE_COMMENT_ERROR);
            CommentResponse replayResp = new CommentResponse();
            BeanUtil.copyProperties(existing, replayResp);
            if (expectedParentId > 0L) {
                Comment parentComment = this.getOne(new QueryWrapper<Comment>()
                        .eq("comment_id", expectedParentId)
                        .eq("video_id", createCommentRequest.getVideoId()));
                if (parentComment != null) {
                    User parentUser = userService.lambdaQuery().eq(User::getUserId, parentComment.getUserId()).one();
                    if (parentUser != null) {
                        replayResp.setToUserId(parentUser.getUserId());
                        replayResp.setToNickname(parentUser.getNickname());
                    }
                }
            }
            User existingAuthor = userService.lambdaQuery().eq(User::getUserId, existing.getUserId()).one();
            if (existingAuthor != null) {
                replayResp.setNickname(existingAuthor.getNickname());
                replayResp.setAvatar(existingAuthor.getAvatar());
            }
            return replayResp;
        }

        CommentResponse commentResponse = new CommentResponse();
        // 创建评论
        Comment comment = new Comment();
        comment.setContent(createCommentRequest.getContent());
        comment.setVideoId(createCommentRequest.getVideoId());
        comment.setUserId(createCommentRequest.getUserId());
        comment.setCommentId(stableId);
        comment.setParentCommentId(0L);
        // DATETIME has no timezone. Let JDBC encode the current instant using its configured storage zone;
        // the database CURRENT_TIMESTAMP default may run in a different session zone (UTC in production).
        comment.setCreateTime(new Date());

        // 如果有父评论，则设置父评论id
        if (expectedParentId > 0L) {
            Comment parentComment = this.getOne(new QueryWrapper<Comment>()
                    .eq("comment_id",createCommentRequest.getParentCommentId())
                    .eq("video_id",createCommentRequest.getVideoId()).last("FOR UPDATE"));
            ThrowUtils.throwIf(parentComment==null,ErrorCode.PARENT_COMMENT_NOT_EXISTS);
            comment.setParentCommentId(createCommentRequest.getParentCommentId());
            Long root = parentComment.getRootCommentId();
            comment.setRootCommentId(root == null || root == 0 ? parentComment.getCommentId() : root);
            User parentUser = userService.lambdaQuery().eq(User::getUserId, parentComment.getUserId()).one();
            if (parentUser != null) {
                commentResponse.setToUserId(parentUser.getUserId());
                commentResponse.setToNickname(parentUser.getNickname());
            }
        }

        // 保存评论
        boolean save = this.save(comment);
        ThrowUtils.throwIf(!save, ErrorCode.CREATE_COMMENT_ERROR);

        // 更新视频评论数
        boolean updatedVideComment = videoStatsService.lambdaUpdate().setSql("comment_count = comment_count + 1").eq(VideoStats::getVideoId, createCommentRequest.getVideoId()).update();
        ThrowUtils.throwIf(!updatedVideComment, ErrorCode.SYSTEM_ERROR, "更新用户评论数失败");

        // 获取评论的用户信息
        BeanUtil.copyProperties(comment, commentResponse);

        // 获取评论的用户信息
        User user = userService.lambdaQuery().eq(User::getUserId, comment.getUserId()).one();
        if (user != null) {
            commentResponse.setNickname(user.getNickname());
            commentResponse.setAvatar(user.getAvatar());
        }
        return commentResponse;
    }



    @Override
    public Boolean deleteCommentVideo(CancelVideoActionRequest input) {
        deleteCommentCount(input);
        return true;
    }

    @Override
    public int deleteCommentCount(CancelVideoActionRequest input) {
        if(input==null || input.getId()==null || input.getVideoId()==null) throw new com.orangecode.tianmu.exception.BusinessException(ErrorCode.PARAMS_ERROR);
        long actor = currentUser.requireUserId();
        return workspace.deleteFeedback(actor,"COMMENT",input.getId(),input.getVideoId());
    }

    @Override
    public int deleteCreatorReply(long actor, long videoId, long replyId) {
        return workspace.deleteFeedback(actor, "COMMENT", replyId, videoId);
    }



    @Override
    public List<CommentVideoResponse> getCommentVideoList(Long videoId) {
        videoLookup.requirePublished(videoId);
        return buildTree(list(new QueryWrapper<Comment>().eq("video_id", videoId)
                .orderByDesc("create_time", "comment_id").last("LIMIT " + MAX_LEGACY_COMMENTS)));
    }

    @Override
    @Transactional(readOnly = true)
    public CommentPage getCommentVideoPage(Long videoId, int page) {
        return page(videoId, page, false);
    }

    @Override
    @Transactional(readOnly = true)
    public CommentPage preview(Long videoId, int page) {
        return page(videoId, page, true);
    }

    private CommentPage page(Long videoId, int page, boolean preview) {
        ThrowUtils.throwIf(page < 1, ErrorCode.PARAMS_ERROR);
        videoLookup.requirePublished(videoId);
        var roots = new QueryWrapper<Comment>().eq("video_id", videoId)
                .and(q -> q.eq("parent_comment_id", 0).or().isNull("parent_comment_id"));
        long total = count(roots);
        if (total == 0) return new CommentPage(List.of(), 0, 1);
        int size = 20;
        int current = (int) Math.min(page, 1 + (total - 1) / size);
        var rootIds = list(roots.select("comment_id").orderByDesc("create_time", "comment_id")
                .last("LIMIT " + size + " OFFSET " + (current - 1L) * size))
                .stream().map(Comment::getCommentId).toList();
        var ids = preview ? rootIds : CommentThreads.ids(db, videoId, rootIds, false);
        var comments = new ArrayList<Comment>(ids.size());
        for (var batch : ListUtil.partition(ids, CommentThreads.BATCH_SIZE)) {
            comments.addAll(list(new QueryWrapper<Comment>().eq("video_id", videoId).in("comment_id", batch)));
        }
        var threads = buildTree(comments);
        if (preview && !threads.isEmpty()) {
            var pages = replyPages(videoId, rootIds, null, null, 2);
            for (var thread : threads) {
                var replies = pages.get(thread.getCommentId());
                thread.setChildren(replies.items());
                thread.setMoreReplies(replies.hasMore());
            }
        }
        return new CommentPage(threads, total, current);
    }

    @Override
    @Transactional(readOnly = true)
    public ReplyPage replies(Long videoId, long root, long before, Long beforeTime) {
        ThrowUtils.throwIf(root <= 0 || before <= 0 || (beforeTime != null &&
                (beforeTime < 0 || beforeTime > 253402300799999L)), ErrorCode.PARAMS_ERROR);
        videoLookup.requirePublished(videoId);
        return replyPages(videoId, List.of(root), before, beforeTime, 10).get(root);
    }

    private Map<Long,ReplyPage> replyPages(long video, List<Long> roots, Long before, Long beforeTime, int size) {
        var args = new ArrayList<Object>();
        var byRoot = new HashMap<Long,List<CommentResponse>>();
        for (long id : roots) {
            byRoot.put(id, new ArrayList<>());
            args.add(video);
            args.add(id);
        }
        String cursor = "";
        if (before != null) {
            // Older clients send only an ID. New cursors survive deletion of that row.
            if (beforeTime == null) {
                var times = db.queryForList("SELECT create_time FROM comment WHERE video_id=? AND root_comment_id=? AND comment_id=?",
                        java.sql.Timestamp.class, video, roots.get(0), before);
                ThrowUtils.throwIf(times.isEmpty(), ErrorCode.NOT_FOUND_ERROR);
                beforeTime = times.get(0).getTime();
            }
            var time = new java.sql.Timestamp(beforeTime);
            cursor = " AND (create_time < ? OR (create_time = ? AND comment_id < ?))";
            args.add(time);
            args.add(time);
            args.add(before);
        }
        // Limit each indexed branch before joining authors. One extra row tells us whether to offer more.
        String branch = "(SELECT * FROM comment WHERE video_id=? AND root_comment_id=?" + cursor
                + " ORDER BY create_time DESC,comment_id DESC LIMIT " + (size + 1) + ")";
        String branches = String.join(" UNION ALL ", Collections.nCopies(roots.size(),branch));
        String sql = """
                SELECT c.*,u.nickname,u.avatar,p.user_id AS to_user_id,a.nickname AS to_nickname
                FROM (%s) c LEFT JOIN `user` u ON u.user_id=c.user_id AND u.is_delete=0
                LEFT JOIN comment p ON p.comment_id=c.parent_comment_id AND p.video_id=c.video_id
                LEFT JOIN `user` a ON a.user_id=p.user_id AND a.is_delete=0
                ORDER BY c.root_comment_id,c.create_time DESC,c.comment_id DESC
                """.formatted(branches);
        var mapper = new org.springframework.jdbc.core.BeanPropertyRowMapper<>(CommentResponse.class);
        db.query(sql, row -> {
            byRoot.get(row.getLong("root_comment_id")).add(mapper.mapRow(row,0));
        }, args.toArray());
        var pages = new HashMap<Long,ReplyPage>();
        byRoot.forEach((id, rows) -> pages.put(id, new ReplyPage(rows.subList(0,Math.min(size,rows.size())),rows.size()>size)));
        return pages;
    }

    private List<CommentVideoResponse> buildTree(List<Comment> comments) {
        Map<Long, List<Comment>> children = new HashMap<>();
        Set<Long> userIds = new HashSet<>();
        for (var comment : comments) {
            Long parent = comment.getParentCommentId();
            children.computeIfAbsent(parent == null ? 0L : parent, k -> new ArrayList<>()).add(comment);
            userIds.add(comment.getUserId());
        }
        Map<Long, User> users = new HashMap<>();
        for (var batch : ListUtil.partition(new ArrayList<>(userIds), CommentThreads.BATCH_SIZE)) {
            for (var user : userService.listByIds(Set.copyOf(batch))) users.put(user.getUserId(), user);
        }

        var result = new ArrayList<CommentVideoResponse>();
        var roots = children.remove(0L);
        if (roots == null) return result;
        for (var root : roots) {
            var thread = new CommentVideoResponse();
            BeanUtil.copyProperties(root, thread);
            var author = users.get(root.getUserId());
            if (author != null) {
                thread.setNickname(author.getNickname());
                thread.setAvatar(author.getAvatar());
            }
            var replies = new ArrayList<CommentResponse>();
            var pending = new ArrayDeque<Comment>();
            pending.add(root);
            while (!pending.isEmpty()) {
                var parent = pending.remove();
                for (var child : children.getOrDefault(parent.getCommentId(), List.of())) {
                    var reply = new CommentResponse();
                    BeanUtil.copyProperties(child, reply);
                    var sender = users.get(child.getUserId());
                    if (sender != null) {
                        reply.setNickname(sender.getNickname());
                        reply.setAvatar(sender.getAvatar());
                    }
                    reply.setToUserId(parent.getUserId());
                    var target = users.get(parent.getUserId());
                    if (target != null) reply.setToNickname(target.getNickname());
                    replies.add(reply);
                    pending.add(child);
                }
            }
            replies.sort(Comparator.comparing(CommentResponse::getCreateTime, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(CommentResponse::getCommentId, Comparator.nullsLast(Comparator.reverseOrder())));
            thread.setChildren(replies);
            result.add(thread);
        }
        result.sort(Comparator.comparing(CommentVideoResponse::getCreateTime, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(CommentVideoResponse::getCommentId, Comparator.nullsLast(Comparator.reverseOrder())));
        return result;
    }
}
