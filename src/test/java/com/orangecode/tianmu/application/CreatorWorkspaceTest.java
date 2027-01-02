package com.orangecode.tianmu.application;

import com.orangecode.tianmu.exception.BusinessException;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CreatorWorkspaceTest {
    JdbcTemplate db;
    CreatorWorkspace creator;
    WatchHistory history;
    StringRedisTemplate redis;
    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(source);
        String schema=Files.readString(Path.of("deploy/site/business-schema.sql"));
        for(String table:List.of("user","user_stats","video","video_stats","comment","bullet","user_video_history",
                "feedback_reaction","deleted_bullet")) {
            String marker="CREATE TABLE IF NOT EXISTS `"+table+"`";
            int start=schema.indexOf(marker);
            if(start<0) start=schema.indexOf("CREATE TABLE IF NOT EXISTS "+table+" (");
            assertTrue(start >= 0, "Missing table in business-schema.sql: " + table);
            db.execute(schema.substring(start,schema.indexOf(") ENGINE",start)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")+")");
        }
        redis=mock(StringRedisTemplate.class);
        var manager=new DataSourceTransactionManager(source);
        var creatorProxy=new ProxyFactory(new CreatorWorkspace(db,redis,new CommentWatchInbox(db,false))); creatorProxy.setProxyTargetClass(true);
        creatorProxy.addAdvice(new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource()));
        creator=(CreatorWorkspace)creatorProxy.getProxy();
        var historyProxy=new ProxyFactory(new WatchHistory(db)); historyProxy.setProxyTargetClass(true);
        historyProxy.addAdvice(new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource()));
        history=(WatchHistory)historyProxy.getProxy();
        db.update("INSERT INTO `user`(user_id,nickname) VALUES(1,'author'),(2,'viewer')");
        db.update("INSERT INTO user_stats(user_id,video_count) VALUES(1,1),(2,1)");
        db.update("INSERT INTO video(video_id,user_id,title,duration,status) VALUES(11,1,'first',60,2),(22,2,'other',60,2)");
        db.update("INSERT INTO video_stats(video_id) VALUES(11),(22)");
    }
    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void readsAndMutationsAreBoundToOwnerAndCannotBypassReview() {
        assertEquals(List.of("11"),creator.videos(1,1).items().stream().map(CreatorWorkspace.VideoItem::videoId).toList());
        assertThrows(BusinessException.class,()->creator.deleteVideo(2,11));
        assertThrows(BusinessException.class,()->creator.status(1,11,2,2));
        creator.edit(1,11,new CreatorWorkspace.Edit("new","details","first",""));
        assertEquals(1,db.queryForObject("SELECT status FROM video WHERE video_id=11",Integer.class));
        assertThrows(BusinessException.class,()->creator.edit(1,11,new CreatorWorkspace.Edit("stale","","first","")));
        creator.deleteVideo(1,11);
        assertEquals(0,db.queryForObject("SELECT video_count FROM user_stats WHERE user_id=1",Integer.class));
        assertThrows(BusinessException.class,()->creator.deleteVideo(1,11));
        assertTrue(creator.videos(1,1).items().isEmpty());
    }
    @Test void withdrawAndResubmitUseExpectedState() {
        creator.status(1,11,2,0);
        assertThrows(BusinessException.class,()->creator.status(1,11,2,0));
        creator.status(1,11,0,1);
        assertEquals(1,db.queryForObject("SELECT status FROM video WHERE video_id=11",Integer.class));
    }
    private void comments() {
        db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,content) VALUES(101,11,2,0,'root'),(102,11,2,101,'reply'),(103,11,2,102,'nested'),(201,22,2,0,'other')");
        db.update("UPDATE video_stats SET comment_count=3 WHERE video_id=11");
        db.update("INSERT INTO feedback_reaction(source,item_id,actor_id) VALUES('COMMENT',102,1)");
    }
    @Test void authorModeratesWholeThreadAndCountersAndReactionsFollow() {
        comments();
        assertEquals(3,creator.feedback(1,"COMMENT",1).items().size());
        assertThrows(BusinessException.class,()->creator.deleteFeedback(3,"COMMENT",101,null));
        assertThrows(BusinessException.class,()->creator.deleteFeedback(1,"COMMENT",101,22L));
        creator.deleteFeedback(1,"COMMENT",101,null);
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM comment",Integer.class));
        assertEquals(0,db.queryForObject("SELECT comment_count FROM video_stats WHERE video_id=11",Integer.class));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM feedback_reaction",Integer.class));
        verify(redis).delete("videoDetails:11");
    }
    @Test void deletingAuthorReplyKeepsTheViewerCommentAndOtherReplyThreads() {
        comments();
        assertEquals(2, creator.deleteFeedback(1, "COMMENT", 102, 11L));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM comment WHERE comment_id=101", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM comment WHERE comment_id IN (102,103)", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM comment WHERE comment_id=201", Integer.class));
        assertEquals(1, db.queryForObject("SELECT comment_count FROM video_stats WHERE video_id=11", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM feedback_reaction WHERE source='COMMENT' AND item_id=102", Integer.class));
    }
    @Test void freshSchemaKeepsCommentAndDanmakuReactionsSeparateDuringDeletion() {
        comments();
        db.update("INSERT INTO bullet(bullet_id,video_id,user_id,content) VALUES(102,11,2,'message')");
        var reactions = new FeedbackReactions(db);
        assertEquals(1, reactions.set("COMMENT",102,1,true).likes());
        assertTrue(reactions.set("DANMAKU",102,1,true).liked());
        creator.deleteFeedback(1,"COMMENT",101,null);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM feedback_reaction WHERE source='COMMENT'",Integer.class));
        assertEquals(1,reactions.get("DANMAKU",102,1).likes());
        creator.deleteFeedback(1,"DANMAKU",102,null);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM feedback_reaction",Integer.class));
    }
    @Test void failedCounterUpdateRollsBackThreadDeletion() {
        comments(); db.update("DELETE FROM video_stats WHERE video_id=11");
        assertThrows(BusinessException.class,()->creator.deleteFeedback(1,"COMMENT",101,null));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM comment",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM feedback_reaction",Integer.class));
        verifyNoInteractions(redis);
    }
    @Test void senderCanDeleteOwnDanmakuButCannotDeleteAnotherUsersRecord() {
        db.update("INSERT INTO bullet(bullet_id,video_id,user_id,content,playback_time) VALUES(301,11,2,'message',15)");
        String color=db.queryForObject("SELECT color FROM bullet WHERE bullet_id=301",String.class);
        assertEquals(15,creator.feedback(1,"DANMAKU",1).items().get(0).positionSeconds());
        assertThrows(BusinessException.class,()->creator.deleteFeedback(3,"DANMAKU",301,11L));
        creator.deleteFeedback(2,"DANMAKU",301,11L);
        assertTrue(creator.feedback(1,"DANMAKU",1).items().isEmpty());
        assertEquals(0,db.queryForObject("SELECT bullet_count FROM video_stats WHERE video_id=11",Integer.class));
        var event=new com.orangecode.tianmu.model.dto.bullet.SendBulletRequest();
        event.setBulletId(301L); event.setVideoId(11L); event.setUserId(2L);
        event.setContent("message"); event.setColor(color); event.setPlaybackTime(15d);
        var ingestion=new com.orangecode.tianmu.service.BulletIngestionService(db);
        ingestion.persist(event);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM bullet",Integer.class));
        event.setContent("changed payload");
        assertThrows(IllegalArgumentException.class,()->ingestion.persist(event));
    }
    @Test void deletionInvalidatesCachedHistoryByAdvancingRevision() throws Exception {
        db.update("INSERT INTO bullet(bullet_id,video_id,user_id,content,playback_time) VALUES(301,11,2,'message',15)");
        var values=mock(org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var videos=mock(VideoLookup.class);
        var windows=new BulletWindows(db,redis,mapper,videos);
        var before=windows.read(11,0,0,0);
        assertEquals(1,before.items().size());
        when(values.get("video:11:bullets:window:0")).thenReturn(mapper.writeValueAsString(before));
        creator.deleteFeedback(2,"DANMAKU",301,11L);
        assertEquals(1L,db.queryForObject("SELECT bullet_revision FROM video_stats WHERE video_id=11",Long.class));
        assertTrue(windows.read(11,0,0,0).items().isEmpty());
    }
    @Test void historyIsPrivateUpsertsProgressAndRechecksPublication() {
        history.record(1,11,10); history.record(1,11,25); history.record(2,11,5);
        assertEquals(25,history.list(1,1).items().get(0).positionSeconds());
        assertTrue(java.time.Instant.parse(history.list(1,1).items().get(0).watchedAt()).isAfter(java.time.Instant.now().minusSeconds(60)));
        assertEquals(5,history.list(2,1).items().get(0).positionSeconds());
        assertThrows(BusinessException.class,()->history.record(1,11,Double.NaN));
        assertThrows(BusinessException.class,()->history.record(1,11,70));
        history.delete(1,11); assertTrue(history.list(1,1).items().isEmpty());
        assertEquals(1,history.list(2,1).items().size());
        creator.status(1,11,2,0);
        assertTrue(history.list(2,1).items().isEmpty());
        assertThrows(BusinessException.class,()->history.record(2,11,3));
        history.clear(2); assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM user_video_history",Integer.class));
    }
    @Test void pagesAreBoundedAndKeepLongIdsExact() {
        for(int i=0;i<21;i++) db.update("INSERT INTO video(video_id,user_id,title,duration,status) VALUES(?,1,'item',60,2)",9007199254740993L+i);
        assertEquals(20,creator.videos(1,1).items().size()); assertTrue(creator.videos(1,1).hasMore());
        assertEquals(2,creator.videos(1,2).items().size());
        assertTrue(creator.videos(1,1).items().stream().anyMatch(item->item.videoId().equals("9007199254741013")));
        assertThrows(BusinessException.class,()->creator.videos(1,0));
        assertThrows(BusinessException.class,()->creator.feedback(1,"OTHER",1));
    }

    @Test void videosStatusFilterAndWatchEnrichmentWorkWhenEnabledOrDisabled() throws Exception {
        db.update("INSERT INTO video(video_id,user_id,title,duration,status) VALUES(12,1,'pending',60,1),(13,1,'draft_off',60,0)");
        // Disabled inbox (no comment_watch_* tables exist) -> returns NONE, null, 0, 0
        var pubOnly = creator.videos(1, 1, 2);
        assertEquals(List.of("11"), pubOnly.items().stream().map(CreatorWorkspace.VideoItem::videoId).toList());
        assertEquals("NONE", pubOnly.items().get(0).watchState());
        assertNull(pubOnly.items().get(0).watchEndsAt());
        assertEquals(0, pubOnly.items().get(0).watchPendingCount());
        assertEquals(0, pubOnly.items().get(0).watchUrgentCount());
        assertEquals(List.of("12"), creator.videos(1, 1, 1).items().stream().map(CreatorWorkspace.VideoItem::videoId).toList());
        assertEquals(List.of("13"), creator.videos(1, 1, 0).items().stream().map(CreatorWorkspace.VideoItem::videoId).toList());
        assertThrows(BusinessException.class, () -> creator.videos(1, 1, 9));

        // Now create watch tables and enable inbox
        loadWatchMigrations();
        var enabledCreator = new CreatorWorkspace(db, redis, new CommentWatchInbox(db, true));
        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        db.update("INSERT INTO comment_watch_plan(video_id,owner_id,state,started_at,ends_at,next_run_at) VALUES (11,1,'ACTIVE',?,?,?),(12,1,'ACTIVE',?,?,?)",
            now, now.plusHours(72), now.plusMinutes(5), now, now.plusHours(72), now.plusMinutes(5));
        db.update("INSERT INTO comment_watch_item(comment_id,video_id,state,category,draft) VALUES " +
            "(501,11,'FAILED','SUGGESTED','d1')," +
            "(502,11,'REVIEW','MANUAL',NULL)," +
            "(503,11,'REVIEW','THANKS','d3')," +
            "(504,11,'SENT','THANKS','d4')," +
            "(505,12,'REVIEW','MANUAL',NULL)");

        var allVideos = enabledCreator.videos(1, 1, null).items();
        var v11 = allVideos.stream().filter(v -> v.videoId().equals("11")).findFirst().orElseThrow();
        assertEquals("ACTIVE", v11.watchState());
        assertNotNull(v11.watchEndsAt());
        assertEquals(3, v11.watchPendingCount()); // FAILED + MANUAL + THANKS
        assertEquals(2, v11.watchUrgentCount()); // FAILED + MANUAL
        // Non-published video 12 ALWAYS returns NONE, null, 0, 0
        var v12 = allVideos.stream().filter(v -> v.videoId().equals("12")).findFirst().orElseThrow();
        assertEquals("NONE", v12.watchState());
        assertNull(v12.watchEndsAt());
        assertEquals(0, v12.watchPendingCount());
        assertEquals(0, v12.watchUrgentCount());
    }

    @Test void feedbackFiltersByVideoReplyStatusKeywordAndEnrichesAuthorReplyAndWatchState() throws Exception {
        loadWatchMigrations();
        var enabledCreator = new CreatorWorkspace(db, redis, new CommentWatchInbox(db, true));
        db.update("INSERT INTO video(video_id,user_id,title,duration,status) VALUES(12,1,'second',60,2)");
        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        db.update("INSERT INTO comment_watch_plan(video_id,owner_id,state,started_at,ends_at,next_run_at) VALUES (11,1,'ACTIVE',?,?,?)",
            now, now.plusHours(72), now.plusMinutes(5));
        db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,content) VALUES " +
            "(101,11,2,0,'请问这个参数怎么调？')," +
            "(102,11,1,101,'作者已回复这条')," +
            "(103,11,2,0,'谢谢分享干货！')," +
            "(104,12,2,0,'另一条视频的评论')," +
            "(105,11,1,0,'作者自己发的置顶说明')");
        db.update("INSERT INTO comment_watch_item(comment_id,video_id,state,category,draft,primary_reason) VALUES " +
            "(101,11,'REVIEW','MANUAL',NULL,'QUESTION')," +
            "(103,11,'REVIEW','THANKS','谢谢支持',NULL)," +
            "(104,12,'REVIEW','MANUAL',NULL,NULL)");
        db.update("INSERT INTO bullet(bullet_id,video_id,user_id,content,playback_time) VALUES(301,11,2,'danmaku',12)");

        // All comments hides creator's own nested reply (102) and shows it as authorReplyText on 101,
        // while keeping creator's top-level comment (105) visible.
        var all = enabledCreator.feedback(1, "COMMENT", 1, null, "all", null).items();
        assertEquals(4, all.size());
        assertTrue(all.stream().anyMatch(i -> i.itemId().equals("105")));
        var c101 = all.stream().filter(i -> i.itemId().equals("101")).findFirst().orElseThrow();
        assertEquals("作者已回复这条", c101.authorReplyText());
        assertEquals("ACTIVE", c101.watchState());
        assertEquals("REVIEW", c101.watchItemState());
        assertEquals("MANUAL", c101.watchCategory());
        assertEquals("QUESTION", c101.watchPrimaryReason());
        var c103 = all.stream().filter(i -> i.itemId().equals("103")).findFirst().orElseThrow();
        assertNull(c103.authorReplyText());
        assertEquals("REVIEW", c103.watchItemState());
        assertEquals("THANKS", c103.watchCategory());
        assertNull(c103.watchPrimaryReason());
        var c104 = all.stream().filter(i -> i.itemId().equals("104")).findFirst().orElseThrow();
        assertNull(c104.watchPrimaryReason());
        var c105 = all.stream().filter(i -> i.itemId().equals("105")).findFirst().orElseThrow();
        assertNull(c105.watchPrimaryReason());

        // Filter by replied / unreplied / draft / videoId / keyword
        assertEquals(List.of("101"), enabledCreator.feedback(1, "COMMENT", 1, null, "replied", null).items().stream().map(CreatorWorkspace.FeedbackItem::itemId).toList());
        assertEquals(3, enabledCreator.feedback(1, "COMMENT", 1, null, "unreplied", null).items().size());
        assertEquals(List.of("103"), enabledCreator.feedback(1, "COMMENT", 1, null, "draft", null).items().stream().map(CreatorWorkspace.FeedbackItem::itemId).toList());
        assertEquals(List.of("104"), enabledCreator.feedback(1, "COMMENT", 1, 12L, "all", null).items().stream().map(CreatorWorkspace.FeedbackItem::itemId).toList());
        assertEquals(List.of("101"), enabledCreator.feedback(1, "COMMENT", 1, null, "all", "参数").items().stream().map(CreatorWorkspace.FeedbackItem::itemId).toList());

        // DANMAKU returns null for watch/reply fields including watchPrimaryReason
        var danmaku = enabledCreator.feedback(1, "DANMAKU", 1, null, null, null).items().get(0);
        assertNull(danmaku.authorReplyText());
        assertNull(danmaku.watchState());
        assertNull(danmaku.watchItemState());
        assertNull(danmaku.watchCategory());
        assertNull(danmaku.watchPrimaryReason());
    }

    @Test void enabledWatchInvalidatesOnVideoMutationsAndExcludesRepliedOrUnpublishedFromDraftFilter() throws Exception {
        loadWatchMigrations();
        var enabledCreator = new CreatorWorkspace(db, redis, new CommentWatchInbox(db, true));
        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        db.update("INSERT INTO video(video_id,user_id,title,duration,status) VALUES(12,1,'unpub',60,0)");
        db.update("INSERT INTO comment_watch_plan(video_id,owner_id,state,started_at,ends_at,next_run_at) VALUES (11,1,'ACTIVE',?,?,?),(12,1,'ACTIVE',?,?,?)",
            now, now.plusHours(72), now.plusMinutes(5), now, now.plusHours(72), now.plusMinutes(5));
        db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,content) VALUES " +
            "(601,11,2,0,'已回草稿'),(602,11,1,601,'作者先回了'),(603,11,2,0,'未回草稿'),(604,12,2,0,'未发布草稿')");
        db.update("INSERT INTO comment_watch_item(comment_id,video_id,state,category,draft) VALUES " +
            "(601,11,'REVIEW','THANKS','d1'),(603,11,'REVIEW','SUGGESTED','d3'),(604,12,'REVIEW','THANKS','d4')");

        // Draft filter excludes already-replied (601) and unpublished video (604)
        assertEquals(List.of("603"),
            enabledCreator.feedback(1, "COMMENT", 1, null, "draft", null).items().stream()
                .map(CreatorWorkspace.FeedbackItem::itemId).toList());
        // Unpublished video feedback hides watchItemState
        var unpubFb = enabledCreator.feedback(1, "COMMENT", 1, 12L, "all", null).items().get(0);
        assertEquals("NONE", unpubFb.watchState());
        assertNull(unpubFb.watchItemState());

        // videos() excludes owner-replied 601 from pending count
        var v11 = enabledCreator.videos(1, 1, 2).items().get(0);
        assertEquals(1, v11.watchPendingCount());

        // Edit published video invalidates plan & pending items (run inside transaction like @Transactional proxy)
        new org.springframework.transaction.support.TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource()))
            .executeWithoutResult(status ->
                enabledCreator.edit(1, 11, new CreatorWorkspace.Edit("new_title", "desc", "first", "")));
        assertEquals("STOPPED", db.queryForObject("SELECT state FROM comment_watch_plan WHERE video_id=11", String.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM comment_watch_item WHERE video_id=11 AND state='REVIEW'", Integer.class));

        // StatusChange controller rejects omitted/null expectedStatus or status
        var ctrl = new com.orangecode.tianmu.controller.CreatorWorkspaceController(enabledCreator, mock(CurrentUser.class));
        assertThrows(BusinessException.class,
            () -> ctrl.status(11L, new com.orangecode.tianmu.controller.CreatorWorkspaceController.StatusChange(2, null)));
        assertThrows(BusinessException.class,
            () -> ctrl.status(11L, new com.orangecode.tianmu.controller.CreatorWorkspaceController.StatusChange(null, 0)));

        // GlobalExceptionHandler returns 40000 for unreadable JSON / type mismatch
        var handler = new com.orangecode.tianmu.exception.GlobalExceptionHandler();
        var badResp = handler.handleBadRequestInput(new org.springframework.http.converter.HttpMessageNotReadableException("bad", (org.springframework.http.HttpInputMessage) null));
        assertEquals(com.orangecode.tianmu.common.ErrorCode.PARAMS_ERROR.getCode(), badResp.getCode());
    }

    @Test void storageZoneUpdateTimeAndWatchInvalidationCascadeOnStatusDeleteVideoAndDeleteFeedback() throws Exception {
        loadWatchMigrations();
        var shZone = java.time.ZoneId.of("Asia/Shanghai");
        var txManager = new DataSourceTransactionManager(db.getDataSource());
        var txTemplate = new org.springframework.transaction.support.TransactionTemplate(txManager);
        var enabledCreator = new CreatorWorkspace(db, redis, new CommentWatchInbox(db, true), shZone);
        var utcNow = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);

        // 1. Storage-zone update_time advances to current CST wall-clock instead of freezing at +1ms behind UTC CURRENT_TIMESTAMP
        var shPast = java.time.LocalDateTime.now(shZone).minusHours(2).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        db.update("UPDATE video SET update_time=? WHERE video_id=11", shPast);
        txTemplate.executeWithoutResult(s ->
            enabledCreator.edit(1, 11, new CreatorWorkspace.Edit("sh_title", "sh_desc", "first", "")));
        var updatedAt = db.queryForObject("SELECT update_time FROM video WHERE video_id=11", java.time.LocalDateTime.class);
        assertNotNull(updatedAt);
        assertTrue(updatedAt.isAfter(java.time.LocalDateTime.now(shZone).minusSeconds(30)),
            "update_time must advance to current Asia/Shanghai wall-clock, got " + updatedAt);

        // 2. feedback("COMMENT") formats createdAt as UTC ISO-8601 using storageZone
        var shCommentTime = java.time.LocalDateTime.of(2026, 12, 19, 18, 30, 0);
        db.update("UPDATE video SET status=2 WHERE video_id=11");
        db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,content,create_time) VALUES (701,11,2,0,'时区评论',?)", shCommentTime);
        var commentFb = enabledCreator.feedback(1, "COMMENT", 1, 11L, "all", null).items().get(0);
        assertEquals(shCommentTime.atZone(shZone).toInstant().toString(), commentFb.createdAt());

        // 3. status(2->0), deleteFeedback("COMMENT"), and deleteVideo each cascade-invalidate watch items and advance CST update_time
        db.update("INSERT INTO video(video_id,user_id,title,duration,status,update_time) VALUES (14,1,'withdraw_v',60,2,?),(15,1,'delete_v',60,2,?)", shPast, shPast);
        db.update("INSERT INTO video_stats(video_id,comment_count) VALUES (14,2),(15,1)");
        db.update("UPDATE user_stats SET video_count=3 WHERE user_id=1");
        db.update("INSERT INTO comment_watch_plan(video_id,owner_id,state,started_at,ends_at,next_run_at) VALUES (14,1,'ACTIVE',?,?,?),(15,1,'ACTIVE',?,?,?)",
            utcNow, utcNow.plusHours(72), utcNow.plusMinutes(5), utcNow, utcNow.plusHours(72), utcNow.plusMinutes(5));
        db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,content) VALUES (711,14,2,0,'c1'),(712,14,2,0,'c2'),(715,15,2,0,'c3')");
        db.update("INSERT INTO comment_watch_item(comment_id,video_id,state,category,draft) VALUES "
            + "(711,14,'REVIEW','THANKS','d1'),(712,14,'APPROVED','SUGGESTED','d2'),(715,15,'FAILED','SUGGESTED','d3')");

        // deleteFeedback invalidates only 711, leaving 712 untouched
        txTemplate.executeWithoutResult(s -> enabledCreator.deleteFeedback(1, "COMMENT", 711, null));
        assertEquals("INVALID", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=711", String.class));
        assertEquals("APPROVED", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=712", String.class));

        // status(2 -> 0) stops plan 14 and invalidates 712
        txTemplate.executeWithoutResult(s -> enabledCreator.status(1, 14, 2, 0));
        assertEquals("STOPPED", db.queryForObject("SELECT state FROM comment_watch_plan WHERE video_id=14", String.class));
        assertEquals("INVALID", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=712", String.class));
        var statusUpdatedAt = db.queryForObject("SELECT update_time FROM video WHERE video_id=14", java.time.LocalDateTime.class);
        assertNotNull(statusUpdatedAt);
        assertTrue(statusUpdatedAt.isAfter(java.time.LocalDateTime.now(shZone).minusSeconds(30)),
            "status update_time must advance to current Asia/Shanghai wall-clock, got " + statusUpdatedAt);

        // deleteVideo stops plan 15 and invalidates 715
        txTemplate.executeWithoutResult(s -> enabledCreator.deleteVideo(1, 15));
        assertEquals("STOPPED", db.queryForObject("SELECT state FROM comment_watch_plan WHERE video_id=15", String.class));
        assertEquals("INVALID", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=715", String.class));
        var delUpdatedAt = db.queryForObject("SELECT update_time FROM video WHERE video_id=15", java.time.LocalDateTime.class);
        assertNotNull(delUpdatedAt);
        assertTrue(delUpdatedAt.isAfter(java.time.LocalDateTime.now(shZone).minusSeconds(30)),
            "deleteVideo update_time must advance to current Asia/Shanghai wall-clock, got " + delUpdatedAt);
    }

    @Test void feedbackReturnsVideoStatusAndScopesAuthorRepliesByVideoId() {
        db.update("INSERT INTO video(video_id,user_id,title,duration,status) VALUES (12,1,'reviewing',60,1),(13,1,'offline',60,0)");
        db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,content,create_time) VALUES "
            + "(801,11,2,0,'公开视频评论',TIMESTAMP '2026-12-18 10:00:00'),"
            + "(802,12,2,0,'审核中视频评论',TIMESTAMP '2026-12-18 10:01:00'),"
            + "(803,13,2,0,'已下架视频评论',TIMESTAMP '2026-12-18 10:02:00'),"
            + "(804,11,1,801,'本片作者回复',TIMESTAMP '2026-12-18 10:05:00'),"
            + "(805,22,1,801,'他片同父评论干扰回复',TIMESTAMP '2026-12-18 12:00:00')");
        db.update("INSERT INTO bullet(bullet_id,video_id,user_id,content,playback_time) VALUES (901,11,2,'danmaku',8)");

        JdbcTemplate spyDb = spy(db);
        var capturedSql = new ArrayList<String>();
        doAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            capturedSql.add(sql);
            return inv.callRealMethod();
        }).when(spyDb).query(anyString(), any(org.springframework.jdbc.core.RowCallbackHandler.class), any(Object[].class));

        var spiedCreator = new CreatorWorkspace(spyDb, redis, new CommentWatchInbox(db, false));
        var commentItems = spiedCreator.feedback(1, "COMMENT", 1, null, "all", null).items();
        Map<String, CreatorWorkspace.FeedbackItem> byId = new HashMap<>();
        for (var it : commentItems) {
            byId.put(it.itemId(), it);
        }
        assertEquals(2, byId.get("801").videoStatus());
        assertEquals(1, byId.get("802").videoStatus());
        assertEquals(0, byId.get("803").videoStatus());
        assertEquals("本片作者回复", byId.get("801").authorReplyText());

        // Verify authorReplies query includes video_id IN (...) before parent_comment_id IN (...) and user_id=?
        assertTrue(capturedSql.stream().anyMatch(sql ->
                sql.contains("FROM comment WHERE video_id IN (")
                    && sql.contains(") AND parent_comment_id IN (")
                    && sql.contains(") AND user_id=? ORDER BY create_time DESC,comment_id DESC")),
            "authorReplies SQL must match idx_comment_video_parent_user leftmost prefix, got: " + capturedSql);

        var danmakuItem = spiedCreator.feedback(1, "DANMAKU", 1).items().get(0);
        assertEquals(2, danmakuItem.videoStatus());
    }

    private void loadWatchMigrations() throws Exception {
        String schema = Files.readString(Path.of("deploy/site/business-schema.sql"));
        for (String table : List.of(
                "comment_watch_plan",
                "comment_watch_item",
                "comment_watch_creator_config",
                "comment_watch_usage_log")) {
            String marker = "CREATE TABLE IF NOT EXISTS " + table + " (";
            int start = schema.indexOf(marker);
            assertTrue(start >= 0, "Missing table in business-schema.sql: " + table);
            db.execute(schema.substring(start, schema.indexOf(") ENGINE", start)) + ")");
        }
    }
}
