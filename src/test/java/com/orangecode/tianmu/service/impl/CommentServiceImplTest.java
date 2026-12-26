package com.orangecode.tianmu.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.orangecode.tianmu.controller.VideoController;
import com.orangecode.tianmu.model.entity.Comment;
import com.orangecode.tianmu.model.entity.User;
import com.orangecode.tianmu.service.UserService;
import com.orangecode.tianmu.service.CommentService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class CommentServiceImplTest {
    @Test void listKeepsLegacyArrayAndUsesPageEnvelopeOnlyWhenRequested() throws Exception {
        var service = mock(CommentService.class);
        when(service.getCommentVideoPage(99L, 2)).thenReturn(new CommentService.CommentPage(List.of(), 21, 2));
        var controller = new VideoController();
        ReflectionTestUtils.setField(controller, "commentService", service);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var request = get("/video/comment/list").param("videoId", "99");
        mvc.perform(request).andExpect(jsonPath("$.data").isArray());
        mvc.perform(request.param("page", "2"))
                .andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.items").isArray());
        verify(service).getCommentVideoList(99L);
    }

    @Test void creationSuppliesCurrentInstantInsteadOfDatabaseTimezoneDefault() {
        var service = spy(new CommentServiceImpl());
        var lookup = mock(com.orangecode.tianmu.application.VideoLookup.class);
        ReflectionTestUtils.setField(service,"videoLookup",lookup);
        var users = mock(UserService.class);
        var stats = mock(com.orangecode.tianmu.service.VideoStatsService.class);
        var update = mock(com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper.class, RETURNS_SELF);
        var query = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class, RETURNS_SELF);
        doReturn(update).when(update).setSql(anyString(),any(Object[].class));
        doReturn(update).when(update).eq(any(),any());
        doReturn(query).when(query).eq(any(),any());
        when(stats.lambdaUpdate()).thenReturn(update); when(update.update()).thenReturn(true);
        when(users.lambdaQuery()).thenReturn(query); when(query.one()).thenReturn(user(1));
        ReflectionTestUtils.setField(service,"userService",users); ReflectionTestUtils.setField(service,"videoStatsService",stats);
        var saved = new java.util.concurrent.atomic.AtomicReference<Comment>();
        doAnswer(call -> { saved.set(call.getArgument(0)); return true; }).when(service).save(any(Comment.class));
        doAnswer(call -> saved.get()).when(service).getById(any(java.io.Serializable.class));
        var request = new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        request.setContent("作者留言"); request.setUserId(1L); request.setVideoId(99L);
        long before = System.currentTimeMillis();
        var result = service.createAuthorComment(request,123L);
        assertNotNull(saved.get().getCreateTime());
        assertTrue(saved.get().getCreateTime().getTime() >= before);
        assertTrue(saved.get().getCreateTime().getTime() <= System.currentTimeMillis());
        assertEquals(saved.get().getCreateTime(),result.getCreateTime());
        verify(lookup).lockExisting(99L);
        verify(lookup,never()).lockPublished(any());
    }

    @Test void publicCommentCannotForgeActorOrTargetUnpublishedVideo() {
        var service=spy(new CommentServiceImpl());
        var request=new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        request.setVideoId(99L); request.setUserId(2L); request.setContent("text");
        var http=new org.springframework.mock.web.MockHttpServletRequest();
        http.setAttribute(com.orangecode.tianmu.application.CurrentUser.ATTRIBUTE,1L);
        var lookup=mock(com.orangecode.tianmu.application.VideoLookup.class);
        ReflectionTestUtils.setField(service,"currentUser",new com.orangecode.tianmu.application.CurrentUser(http));
        ReflectionTestUtils.setField(service,"videoLookup",lookup);
        assertThrows(com.orangecode.tianmu.exception.BusinessException.class,()->service.createCommentVideo(request));
        verifyNoInteractions(lookup);
        request.setUserId(1L);
        doThrow(new com.orangecode.tianmu.exception.BusinessException(com.orangecode.tianmu.common.ErrorCode.VIDEO_NOT_FOUND_ERROR))
                .when(lookup).lockPublished(99L);
        assertThrows(com.orangecode.tianmu.exception.BusinessException.class,()->service.createCommentVideo(request));
        verify(service,never()).save(any(Comment.class));
    }
    @Test void rootAndReplyTimestampsCarryExplicitOffsetAcrossServerTimezones() throws Exception {
        var instant = Date.from(java.time.Instant.parse("2026-10-28T16:38:24Z"));
        var root = new com.orangecode.tianmu.model.vo.video.CommentVideoResponse();root.setCreateTime(instant);
        var reply = new com.orangecode.tianmu.model.vo.video.CommentResponse();reply.setCreateTime(instant);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        for (Object response : List.of(root,reply))
            assertEquals("2026-10-29T00:38:24+08:00",mapper.readTree(mapper.writeValueAsString(response)).get("createTime").asText());
    }
    @Test
    void listsZeroAndNullRootsWithDirectAndNestedReplies() {
        var service = spy(new CommentServiceImpl());
        ReflectionTestUtils.setField(service,"videoLookup",mock(com.orangecode.tianmu.application.VideoLookup.class));
        var users = mock(UserService.class);
        ReflectionTestUtils.setField(service, "userService", users);
        doReturn(List.of(comment(11, 0L, 1), comment(12, null, 2),
                comment(13, 11L, 3), comment(14, 13L, 4)))
                .when(service).list(any(Wrapper.class));
        when(users.listByIds(any())).thenReturn(List.of(user(1), user(2), user(3), user(4)));

        var result = service.getCommentVideoList(99L);

        assertEquals(List.of(12L, 11L), result.stream().map(r -> r.getCommentId()).toList());
        assertTrue(result.get(0).getChildren().isEmpty());
        var replies = result.get(1).getChildren();
        assertEquals(List.of(14L, 13L), replies.stream().map(r -> r.getCommentId()).toList());
        assertEquals(3L, replies.get(0).getToUserId());
        assertEquals("user3", replies.get(0).getToNickname());
        assertEquals(1L, replies.get(1).getToUserId());
        assertEquals("user1", replies.get(1).getToNickname());
        verify(users).listByIds(java.util.Set.of(1L, 2L, 3L, 4L));
    }

    @Test
    void authorReplySurvivesSoftDeletedParentAndAuthorUsers() {
        var service = spy(new CommentServiceImpl());
        var lookup = mock(com.orangecode.tianmu.application.VideoLookup.class);
        ReflectionTestUtils.setField(service, "videoLookup", lookup);
        var users = mock(UserService.class);
        var stats = mock(com.orangecode.tianmu.service.VideoStatsService.class);
        var update = mock(com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper.class, RETURNS_SELF);
        var query = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class, RETURNS_SELF);
        doReturn(update).when(update).setSql(anyString(), any(Object[].class));
        doReturn(update).when(update).eq(any(), any());
        doReturn(query).when(query).eq(any(), any());
        when(stats.lambdaUpdate()).thenReturn(update);
        when(update.update()).thenReturn(true);
        when(users.lambdaQuery()).thenReturn(query);
        when(query.one()).thenReturn(null); // Simulate soft-deleted users
        ReflectionTestUtils.setField(service, "userService", users);
        ReflectionTestUtils.setField(service, "videoStatsService", stats);
        var saved = new java.util.concurrent.atomic.AtomicReference<Comment>();
        doReturn(comment(10, 0L, 999L)).when(service).getOne(any(Wrapper.class));
        doAnswer(call -> { saved.set(call.getArgument(0)); return true; }).when(service).save(any(Comment.class));
        doAnswer(call -> saved.get()).when(service).getById(any(java.io.Serializable.class));

        var req = new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        req.setVideoId(99L);
        req.setUserId(1L);
        req.setParentCommentId(10L);
        req.setContent("回复已注销用户");
        var resp = assertDoesNotThrow(() -> service.createAuthorComment(req, 777L));
        assertNull(resp.getToUserId());
        assertNull(resp.getNickname());
    }

    @Test
    void getCommentVideoListSurvivesSoftDeletedRootAndReplyUsers() {
        var service = spy(new CommentServiceImpl());
        ReflectionTestUtils.setField(service, "videoLookup", mock(com.orangecode.tianmu.application.VideoLookup.class));
        var users = mock(UserService.class);
        ReflectionTestUtils.setField(service, "userService", users);
        doReturn(List.of(
            comment(21, 0L, 1),
            comment(22, 0L, 901),
            comment(23, 21L, 902)))
            .when(service).list(any(Wrapper.class));
        // Users 901 & 902 are soft-deleted so listByIds omits them
        when(users.listByIds(any())).thenReturn(List.of(user(1)));

        var result = assertDoesNotThrow(() -> service.getCommentVideoList(99L));
        assertEquals(2, result.size());
        var deletedRoot = result.stream().filter(r -> r.getCommentId().equals(22L)).findFirst().orElseThrow();
        assertNull(deletedRoot.getNickname());
        assertNull(deletedRoot.getAvatar());
        var activeRoot = result.stream().filter(r -> r.getCommentId().equals(21L)).findFirst().orElseThrow();
        assertEquals("user1", activeRoot.getNickname());
        assertEquals(1, activeRoot.getChildren().size());
        var deletedReply = activeRoot.getChildren().get(0);
        assertEquals(23L, deletedReply.getCommentId());
        assertNull(deletedReply.getNickname());
        assertEquals(1L, deletedReply.getToUserId());
        assertEquals("user1", deletedReply.getToNickname());
    }

    @Test
    void createCommentVideoSucceedsWhenCommentWatchCaptureSwallowsDatabaseFailure() {
        var service = spy(new CommentServiceImpl());
        var currentUser = mock(com.orangecode.tianmu.application.CurrentUser.class);
        var lookup = mock(com.orangecode.tianmu.application.VideoLookup.class);
        var brokenDb = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(brokenDb.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(), any(), any()))
            .thenThrow(new org.springframework.jdbc.BadSqlGrammarException("capture", "SELECT", new java.sql.SQLException("table missing")));
        var inbox = new com.orangecode.tianmu.application.CommentWatchInbox(brokenDb, true);
        ReflectionTestUtils.setField(service, "currentUser", currentUser);
        ReflectionTestUtils.setField(service, "videoLookup", lookup);
        ReflectionTestUtils.setField(service, "commentWatchInbox", inbox);
        when(currentUser.requireMatchingUser(2L)).thenReturn(2L);
        var expected = new com.orangecode.tianmu.model.vo.video.CommentResponse();
        expected.setContent("主评论正常发布");
        doReturn(expected).when(service).createAuthorComment(any(), anyLong());

        var req = new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        req.setVideoId(99L);
        req.setUserId(2L);
        req.setContent("主评论正常发布");
        var actual = assertDoesNotThrow(() -> service.createCommentVideo(req));
        assertSame(expected, actual);
        verify(brokenDb).query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(99L), eq(2L), any());
    }

    @Test
    void createCommentVideoPropagatesConcurrencyFailureFromCommentWatchCapture() {
        var service = spy(new CommentServiceImpl());
        var currentUser = mock(com.orangecode.tianmu.application.CurrentUser.class);
        var lookup = mock(com.orangecode.tianmu.application.VideoLookup.class);
        var deadlockedDb = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(deadlockedDb.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), any(), any(), any()))
            .thenThrow(new org.springframework.dao.DeadlockLoserDataAccessException("deadlock", new java.sql.SQLException("Deadlock found")));
        var inbox = new com.orangecode.tianmu.application.CommentWatchInbox(deadlockedDb, true);
        ReflectionTestUtils.setField(service, "currentUser", currentUser);
        ReflectionTestUtils.setField(service, "videoLookup", lookup);
        ReflectionTestUtils.setField(service, "commentWatchInbox", inbox);
        when(currentUser.requireMatchingUser(2L)).thenReturn(2L);
        var expected = new com.orangecode.tianmu.model.vo.video.CommentResponse();
        expected.setContent("主评论遇锁冲突");
        doReturn(expected).when(service).createAuthorComment(any(), anyLong());

        var req = new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        req.setVideoId(99L);
        req.setUserId(2L);
        req.setContent("主评论遇锁冲突");
        assertThrows(org.springframework.dao.DeadlockLoserDataAccessException.class,
            () -> service.createCommentVideo(req));
    }

    @Test
    void createCommentVideoRollsBackUnderTransactionProxyWhenInboxUpdateHitsLockFailure() {
        var ds = new org.springframework.jdbc.datasource.SingleConnectionDataSource(
            "jdbc:h2:mem:cmt_tx_rb_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", true);
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE video_stats (video_id BIGINT PRIMARY KEY, comment_count INT NOT NULL)");
        jdbc.update("INSERT INTO video_stats VALUES (99, 0)");
        jdbc.execute("CREATE TABLE comment_watch_plan (video_id BIGINT PRIMARY KEY, owner_id BIGINT, state VARCHAR(16), ends_at TIMESTAMP, video_stance VARCHAR(24), video_ban_words VARCHAR(300))");
        jdbc.update("INSERT INTO comment_watch_plan VALUES (99, 1, 'ACTIVE', ?, 'DEFAULT', NULL)",
            java.sql.Timestamp.valueOf(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1)));
        jdbc.execute("CREATE TABLE comment_watch_creator_config (user_id BIGINT PRIMARY KEY, fast_praise_mode VARCHAR(24), fast_praise_whitelist_disabled VARCHAR(200), fast_praise_custom_words VARCHAR(200), fast_praise_reply_pool VARCHAR(400), auto_filter_at_chat INT, risk_pack_flags VARCHAR(100), custom_ban_words VARCHAR(300))");
        var txManager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds);
        var txTemplate = new org.springframework.transaction.support.TransactionTemplate(txManager);

        var service = spy(new CommentServiceImpl());
        var currentUser = mock(com.orangecode.tianmu.application.CurrentUser.class);
        var lookup = mock(com.orangecode.tianmu.application.VideoLookup.class);
        var lockFailDb = spy(jdbc);
        doThrow(new org.springframework.dao.CannotAcquireLockException("lock wait timeout"))
            .when(lockFailDb).update(contains("INSERT INTO comment_watch_item"), any(Object[].class));
        var inbox = new com.orangecode.tianmu.application.CommentWatchInbox(lockFailDb, true);
        ReflectionTestUtils.setField(service, "currentUser", currentUser);
        ReflectionTestUtils.setField(service, "videoLookup", lookup);
        ReflectionTestUtils.setField(service, "commentWatchInbox", inbox);
        when(currentUser.requireMatchingUser(2L)).thenReturn(2L);
        doAnswer(call -> {
            jdbc.update("UPDATE video_stats SET comment_count = comment_count + 1 WHERE video_id = 99");
            var resp = new com.orangecode.tianmu.model.vo.video.CommentResponse();
            resp.setCommentId(12345L);
            resp.setContent("应回滚");
            return resp;
        }).when(service).createAuthorComment(any(), anyLong());

        var req = new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        req.setVideoId(99L);
        req.setUserId(2L);
        req.setContent("应回滚");
        assertThrows(org.springframework.dao.CannotAcquireLockException.class,
            () -> txTemplate.execute(status -> service.createCommentVideo(req)));
        assertEquals(0, jdbc.queryForObject("SELECT comment_count FROM video_stats WHERE video_id=99", Integer.class));
        ds.destroy();
    }

    @Test
    void createAuthorCommentReplaysSameStableIdWithoutDoubleIncrementingCount() {
        var service = spy(new CommentServiceImpl());
        var lookup = mock(com.orangecode.tianmu.application.VideoLookup.class);
        var users = mock(UserService.class);
        var stats = mock(com.orangecode.tianmu.service.VideoStatsService.class);
        var query = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class, RETURNS_SELF);
        doReturn(query).when(query).eq(any(), any());
        when(users.lambdaQuery()).thenReturn(query);
        when(query.one()).thenReturn(user(2), user(1));
        ReflectionTestUtils.setField(service, "videoLookup", lookup);
        ReflectionTestUtils.setField(service, "userService", users);
        ReflectionTestUtils.setField(service, "videoStatsService", stats);

        var existing = new Comment();
        existing.setCommentId(555L);
        existing.setVideoId(99L);
        existing.setUserId(1L);
        existing.setParentCommentId(10L);
        existing.setContent("作者已写入的回复");
        existing.setCreateTime(new Date(1700000000000L));
        doReturn(existing).when(service).getById(555L);
        doReturn(comment(10, 0L, 2)).when(service).getOne(any(Wrapper.class));

        var req = new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        req.setVideoId(99L);
        req.setUserId(1L);
        req.setParentCommentId(10L);
        req.setContent("作者重试内容");

        var replayed = service.createAuthorComment(req, 555L);
        assertEquals(555L, replayed.getCommentId());
        assertEquals("作者已写入的回复", replayed.getContent());
        assertEquals(existing.getCreateTime(), replayed.getCreateTime());
        assertEquals(2L, replayed.getToUserId());
        verify(service, never()).save(any(Comment.class));
        verifyNoInteractions(stats);

        // Mismatched target for the same stableId fails closed
        var badReq = new com.orangecode.tianmu.model.dto.video.CreateCommentRequest();
        badReq.setVideoId(100L);
        badReq.setUserId(1L);
        badReq.setParentCommentId(10L);
        badReq.setContent("冲突目标");
        assertThrows(com.orangecode.tianmu.exception.BusinessException.class,
            () -> service.createAuthorComment(badReq, 555L));
    }

    private Comment comment(long id, Long parentId, long userId) {
        var comment = new Comment();
        comment.setCommentId(id);
        comment.setVideoId(99L);
        comment.setParentCommentId(parentId);
        comment.setUserId(userId);
        comment.setContent("comment" + id);
        comment.setCreateTime(new Date(id * 1000));
        return comment;
    }

    private User user(long id) {
        var user = new User();
        user.setUserId(id);
        user.setNickname("user" + id);
        return user;
    }
}
