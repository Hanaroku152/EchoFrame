package com.orangecode.tianmu.service.impl;

import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orangecode.tianmu.application.*;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.exception.BusinessException;
import com.orangecode.tianmu.model.dto.user.FollowRequest;
import com.orangecode.tianmu.model.dto.user.RegisterRequest;
import com.orangecode.tianmu.model.dto.video.CreateCommentRequest;
import com.orangecode.tianmu.model.dto.video.VideoActionRequest;
import com.orangecode.tianmu.model.dto.video.VideoSubmitRequest;
import com.orangecode.tianmu.service.*;
import com.orangecode.tianmu.utils.BitMapBloomUtil;
import com.orangecode.tianmu.utils.CounterUtil;
import com.orangecode.tianmu.utils.JwtUtil;
import com.orangecode.tianmu.utils.MinioUtil;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import org.mockito.ArgumentCaptor;
import org.springframework.test.context.TestPropertySource;
import jakarta.annotation.Resource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.*;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig
@TestPropertySource(properties = {"minio.bucket-name=covers", "minio.url=http://localhost", "tianmu.comment-watch.enabled=true"})
class ConcurrentBusinessWritesTest {
    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    @MapperScan("com.orangecode.tianmu.mapper")
    @Import({UserServiceImpl.class, UserStatsServiceImpl.class, FollowServiceImpl.class, VideoServiceImpl.class,
            VideoStatsServiceImpl.class, FileServiceImpl.class, CategoryServiceImpl.class, VideoLookup.class,
            LikeServiceImpl.class, CoinServiceImpl.class, FavoriteServiceImpl.class, SessionAuthentication.class,
            UploadSessions.class, ObjectMapper.class, MinioUtil.class, CommentServiceImpl.class,
            CreatorWorkspace.class, CommentWatchInbox.class, FeedbackReactions.class})
    static class Config {
        @Bean DataSource source() {
            return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                    + ";MODE=MySQL;NON_KEYWORDS=USER,FILE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        }
        @Bean SqlSessionFactory sessions(DataSource source) throws Exception {
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setMapperLocations(new ClassPathResource("mapper/VideoMapper.xml"));
            factory.setGlobalConfig(new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig().setLogicDeleteField("isDelete")));
            return factory.getObject();
        }
        @Bean DataSourceTransactionManager transactions(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean JdbcTemplate db(DataSource source) { return new JdbcTemplate(source); }
        @Bean CurrentUser actor() {
            var request = new MockHttpServletRequest();
            request.setAttribute(CurrentUser.ATTRIBUTE, 1L);
            return new CurrentUser(request);
        }
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean CounterUtil counter;
    @MockitoBean MinioClient storage;
    @Resource MinioUtil covers;
    @MockitoBean UploadObjects objects;
    @MockitoBean BulletService bullets;
    @Resource JdbcTemplate db;
    @MockitoSpyBean DataSource source;
    @Resource CommentService comments;
    @Resource CreatorWorkspace workspace;
    @Resource FeedbackReactions reactions;
    @Resource DataSourceTransactionManager transactions;
    @Resource UserService users;
    @Resource FollowService follows;
    @MockitoSpyBean CurrentUser actor;
    @Resource VideoService videos;
    @Resource LikeService likes;
    @Resource FavoriteService favorites;
    @Resource CoinService coins;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @BeforeEach void setup() throws Exception {
        String schema = Files.readString(Path.of("deploy/site/business-schema.sql"));
        for (String table : List.of("user", "user_stats", "follow", "video", "video_stats", "like", "favorite", "coin",
                "category", "file", "video_submission", "comment", "comment_watch_item", "comment_watch_plan", "feedback_reaction",
                "bullet", "deleted_bullet", "cover_cleanup")) {
            int start = schema.indexOf("CREATE TABLE IF NOT EXISTS `" + table + "`");
            if (start < 0) start = schema.indexOf("CREATE TABLE IF NOT EXISTS " + table + " (");
            db.execute(schema.substring(start, schema.indexOf(") ENGINE", start)).replace(" CHARACTER SET ascii COLLATE ascii_bin","") + ")");
            db.update("DELETE FROM `" + table + "`");
        }
        db.execute("CREATE TABLE IF NOT EXISTS upload_session(owner_id BIGINT, file_url VARCHAR(255), status VARCHAR(20))");
        db.update("DELETE FROM upload_session");
        db.update("INSERT INTO `user`(user_id) VALUES(1),(2)");
        db.update("INSERT INTO user_stats(user_id,coin_count) VALUES(1,2),(2,0)");
    }

    @AfterEach void close() { pool.shutdownNow(); }

    @Test void changingViewerOnlyReadsTheAuthenticatedInteractionsAndDoesNotAddViews() throws Exception {
        var action = published();
        var like = likes.likeVideo(action);
        assertEquals(like, videos.interactions(10).getLikeId());
        doReturn(2L).when(actor).requireUserId();
        assertNull(videos.interactions(10).getLikeId());
        assertEquals(0,number("SELECT view_count FROM video_stats WHERE video_id=10"));
        workspace.status(2,10,2,0);
        assertEquals(ErrorCode.VIDEO_NOT_FOUND_ERROR.getCode(),result(() -> videos.interactions(10)));
    }

    @Test void deletedUsersDoNotBreakRemainingFollowLists() {
        db.update("INSERT INTO `user`(user_id,is_delete) VALUES(3,1)");
        db.update("INSERT INTO follow(follow_id,user_id,creator_id) VALUES(1,1,2),(2,1,3),(3,3,2)");
        assertEquals(List.of(2L), follows.followList(1L).stream().map(u -> u.getUserId()).toList());
        assertEquals(List.of(1L), follows.followerList(2L).stream().map(u -> u.getUserId()).toList());
    }

    @Test @SuppressWarnings("unchecked")
    void withdrawalDuringCacheMissReturnsNotFoundWithoutPublishingAHash() throws Exception {
        var request = published();
        BitMapBloomUtil.add("10");
        db.update("UPDATE video_stats SET view_count=100 WHERE video_id=10");
        HashOperations<String,String,String> hash = mock(HashOperations.class);
        when(redis.<String,String>opsForHash()).thenReturn(hash);
        when(hash.entries("videoDetails:10")).thenAnswer(call -> {
            pool.submit(() -> workspace.status(2,10,2,0)).get(5,SECONDS);
            return Map.of();
        });
        assertEquals(ErrorCode.VIDEO_NOT_FOUND_ERROR.getCode(),result(() -> videos.videoDetail(request)));
        verify(hash, never()).putAll(anyString(),anyMap());
    }

    @Test void reciprocalFollowsBothCommitWithBalancedCounters() throws Exception {
        doReturn(2L).when(actor).requireMatchingUser(2L);
        var actors = new ConcurrentLinkedQueue<>(List.of(1L, 2L));
        race(() -> {
            var request = new FollowRequest();
            long user = actors.remove();
            request.setUserId(user);
            request.setCreatorId(user == 1 ? 2L : 1L);
            return follows.follow(request);
        }, 0);
        assertEquals(2, number("SELECT COUNT(*) FROM `follow`"));
        assertEquals(2, number("SELECT COUNT(*) FROM user_stats WHERE followers=1 AND following=1"));
    }


    private int number(String sql) { return db.queryForObject(sql, Integer.class); }

    private int result(Callable<?> action) throws Exception {
        try { action.call(); return 0; }
        catch (BusinessException e) { return e.getCode(); }
    }

    private void race(Callable<?> action, int secondCode) throws Exception {
        var start = new CyclicBarrier(2);
        Callable<Integer> attempt = () -> { start.await(5, SECONDS); return result(action); };
        var a = pool.submit(attempt);
        var b = pool.submit(attempt);
        int[] results = {a.get(20, SECONDS), b.get(20, SECONDS)};
        Arrays.sort(results);
        assertArrayEquals(new int[]{0, secondCode}, results);
    }

    @Test void simultaneousRegistrationCreatesOneActiveAccountAndOneWallet() throws Exception {
        var input = new RegisterRequest();
        input.setAccount("test@example.com");
        input.setPassword(UUID.randomUUID().toString());
        input.setNickname("test");
        input.setCode("123456");
        db.update("INSERT INTO `user`(user_id,email,is_delete) VALUES(3,?,1)", input.getAccount());
        ValueOperations<String, String> codes = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(codes);
        when(codes.get(input.getAccount())).thenReturn(input.getCode());
        race(() -> {
            try (var jwt = mockStatic(JwtUtil.class)) {
                jwt.when(() -> JwtUtil.generate(anyString())).thenReturn("session");
                return users.register(input, null);
            }
        }, ErrorCode.USER_ALREADY_EXISTS.getCode());
        assertEquals(1, number("SELECT COUNT(*) FROM `user` WHERE email<>'' AND is_delete=0"));
        assertEquals(3, number("SELECT COUNT(*) FROM user_stats"));
        verify(redis).delete(input.getAccount());
        verify(codes).set(anyString(), eq("session"), anyLong(), any());
    }

    @Test void duplicateFollowAndCancelOnlyChangeBothCountersOnce() throws Exception {
        var request = new FollowRequest();
        request.setUserId(1L);
        request.setCreatorId(2L);
        race(() -> follows.follow(request), ErrorCode.OPERATION_ERROR.getCode());
        assertFollows(1);
        race(() -> follows.chanelFollow(request), ErrorCode.OPERATION_ERROR.getCode());
        assertFollows(0);
        db.update("INSERT INTO `follow`(follow_id,user_id,creator_id) VALUES(9,1,2)");
        db.update("UPDATE user_stats SET followers=1 WHERE user_id=2");
        assertEquals(ErrorCode.SYSTEM_ERROR.getCode(), result(() -> follows.chanelFollow(request)));
        assertEquals(1, number("SELECT COUNT(*) FROM `follow`"));
        assertEquals(1, number("SELECT followers FROM user_stats WHERE user_id=2"));
        assertEquals(0, number("SELECT following FROM user_stats WHERE user_id=1"));
    }

    private void assertFollows(int expected) {
        assertEquals(expected, number("SELECT COUNT(*) FROM `follow`"));
        assertEquals(expected, number("SELECT followers FROM user_stats WHERE user_id=2"));
        assertEquals(expected, number("SELECT following FROM user_stats WHERE user_id=1"));
    }

    private VideoActionRequest published() {
        db.update("INSERT INTO video(video_id,user_id,status) VALUES(10,2,2)");
        db.update("INSERT INTO video_stats(video_id) VALUES(10)");
        var action = new VideoActionRequest();
        action.setUserId(1L);
        action.setVideoId(10L);
        return action;
    }

    @Test void repliesRetainTheTargetWhenTheOriginalAuthorHasBeenDeleted() throws Exception {
        published();
        db.update("INSERT INTO `user`(user_id,is_delete) VALUES(3,1)");
        db.update("INSERT INTO comment(comment_id,video_id,user_id) VALUES(101,10,3)");
        var reply = new CreateCommentRequest();
        reply.setVideoId(10L);
        reply.setParentCommentId(101L);
        reply.setContent("reply");
        var created = comments.createCommentVideo(reply);
        assertEquals(101L, created.getParentCommentId());
        assertNull(created.getToUserId());
        assertNull(created.getToNickname());
        reply.setUserId(2L);
        assertNull(comments.createAuthorComment(reply, 102L).getToNickname());
        assertEquals(2, number("SELECT COUNT(*) FROM comment WHERE root_comment_id=101"));
        assertEquals(2, number("SELECT comment_count FROM video_stats WHERE video_id=10"));
    }

    @Test @SuppressWarnings("unchecked")
    void cachedVideoFollowsLiveAuthorChangesAndDeletion() throws Exception {
        var action = published();
        action.setIncludeBullets(false);
        BitMapBloomUtil.add("10");
        db.update("UPDATE video_stats SET view_count=99 WHERE video_id=10");
        db.update("UPDATE `user` SET nickname='first',avatar='old' WHERE user_id=2");
        HashOperations<String,String,String> hash = mock(HashOperations.class);
        when(redis.<String,String>opsForHash()).thenReturn(hash);
        var cache = new ConcurrentHashMap<String,String>();
        doAnswer(call -> { cache.putAll(call.getArgument(1)); return null; }).when(hash).putAll(eq("videoDetails:10"), anyMap());
        when(hash.entries("videoDetails:10")).thenAnswer(call -> Map.copyOf(cache));
        assertEquals("first", videos.videoDetail(action).getVideoDetailsResponse().getNickname());
        assertTrue(cache.containsKey("sourceVersion"));
        cache.put("nickname","first");
        cache.put("avatar","old");
        pool.submit(() -> db.update("UPDATE `user` SET nickname='new',avatar='fresh' WHERE user_id=2")).get(5, SECONDS);
        var hot = videos.videoDetail(action).getVideoDetailsResponse();
        db.update("UPDATE `user` SET is_delete=1 WHERE user_id=2");
        assertAll(
            () -> assertEquals("new", hot.getNickname()),
            () -> assertEquals("fresh", hot.getAvatar()),
            () -> assertEquals(100, hot.getViewCount()),
            () -> assertEquals(ErrorCode.VIDEO_NOT_FOUND_ERROR.getCode(), result(() -> videos.videoDetail(action)))
        );
        cache.clear();
        assertEquals(ErrorCode.VIDEO_NOT_FOUND_ERROR.getCode(), result(() -> videos.videoDetail(action)));
    }

    @Test @SuppressWarnings("unchecked")
    void detailUsesOneSnapshotAcrossEvictionAndRepairsIncompleteOrStaleHashes() throws Exception {
        var action = published();
        action.setIncludeBullets(false);
        BitMapBloomUtil.add("10");
        db.update("UPDATE video_stats SET view_count=99 WHERE video_id=10");
        db.update("UPDATE video SET title='original' WHERE video_id=10");
        String key = "videoDetails:10";
        HashOperations<String,String,String> hash = mock(HashOperations.class);
        when(redis.<String,String>opsForHash()).thenReturn(hash);
        var cache = new ConcurrentHashMap<String,String>();
        doAnswer(call -> { cache.putAll(call.getArgument(1)); return null; }).when(hash).putAll(eq(key), anyMap());
        when(hash.entries(key)).thenAnswer(call -> Map.copyOf(cache));
        assertEquals(100, videos.videoDetail(action).getVideoDetailsResponse().getViewCount());
        assertEquals("original", cache.get("title"));

        var read = new CountDownLatch(1);
        var evicted = new CountDownLatch(1);
        doAnswer(call -> {
            var snapshot = Map.copyOf(cache);
            read.countDown();
            assertTrue(evicted.await(5,SECONDS));
            return snapshot;
        }).when(hash).entries(key);
        var response = pool.submit(() -> videos.videoDetail(action));
        assertTrue(read.await(5,SECONDS));
        cache.clear();
        evicted.countDown();
        assertEquals(100, response.get(5,SECONDS).getVideoDetailsResponse().getViewCount());
        assertTrue(cache.isEmpty());
        cache.put("viewCount","2");
        assertEquals(102, videos.videoDetail(action).getVideoDetailsResponse().getViewCount());
        cache.remove("title");
        assertEquals("original", videos.videoDetail(action).getVideoDetailsResponse().getTitle());
        cache.put("duration","NaN");
        assertEquals(104, videos.videoDetail(action).getVideoDetailsResponse().getViewCount());
        cache.put("sourceVersion","0");
        assertEquals(105, videos.videoDetail(action).getVideoDetailsResponse().getViewCount());
        verify(hash,times(6)).entries(key);
        verify(redis,never()).hasKey(key);
        assertEquals(105,number("SELECT view_count FROM video_stats WHERE video_id=10"));
    }

    @Test void allFourActionsRejectDraftWithdrawnDeletedAndMissingVideos() throws Exception {
        var request = published();
        for (String change : List.of("status=1", "status=0", "status=2,is_delete=1", "video_id=11")) {
            db.update("UPDATE video SET " + change);
            int missing = ErrorCode.VIDEO_NOT_FOUND_ERROR.getCode();
            assertEquals(missing, result(() -> likes.likeVideo(request)));
            assertEquals(missing, result(() -> favorites.favoriteVideo(request)));
            assertEquals(missing, result(() -> coins.coinVideo(request)));
            assertEquals(missing, result(() -> videos.tripleAction(request)));
        }
        assertInteractions(0);
    }

    @Test void pendingWithdrawalPreventsCoinDebitAfterCommit() throws Exception {
        var request = published();
        var started = new CountDownLatch(1);
        var attempt = new TransactionTemplate(transactions).execute(status -> {
            db.update("UPDATE video SET status=0 WHERE video_id=10");
            var task = pool.submit(() -> {
                started.countDown();
                return result(() -> coins.coinVideo(request));
            });
            assertDoesNotThrow(() -> assertTrue(started.await(5, SECONDS)));
            assertThrows(TimeoutException.class, () -> task.get(200, MILLISECONDS));
            return task;
        });
        assertEquals(ErrorCode.VIDEO_NOT_FOUND_ERROR.getCode(), attempt.get(10, SECONDS));
        assertInteractions(0);
    }

    @Test void individualActionsOnPublishedVideoStillWork() {
        var request = published();
        assertNotNull(likes.likeVideo(request));
        assertNotNull(favorites.favoriteVideo(request));
        assertTrue(coins.coinVideo(request));
        assertInteractions(1);
    }

    @Test void concurrentTriplesSpendOneCoinAndCountEachInteractionOnce() throws Exception {
        var request = published();
        race(() -> videos.tripleAction(request), ErrorCode.OPERATION_ERROR.getCode());
        assertInteractions(1);
    }

    private void assertInteractions(int expected) {
        for (String table : List.of("like", "favorite", "coin")) {
            assertEquals(expected, number("SELECT COUNT(*) FROM `" + table + "`"));
            assertEquals(expected, number("SELECT " + table + "_count FROM video_stats WHERE video_id=10"));
        }
        assertEquals(2 - expected, number("SELECT coin_count FROM user_stats WHERE user_id=1"));
    }

    @Test void pagesOnlyPublishedRootsAndKeepsCompleteThreadsWithTiedTimestamps() {
        published();
        db.update("INSERT INTO video(video_id,user_id,status) VALUES(11,2,1)");
        for (int id = 1; id <= 21; id++)
            db.update("INSERT INTO comment(comment_id,video_id,user_id,create_time) VALUES(?,10,1,'2026-01-01 00:00:00')", id);
        db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id) VALUES" +
                "(22,10,2,1),(23,10,1,22),(24,11,2,1),(25,10,1,26),(26,10,2,25),(27,10,1,999)");
        var first = comments.getCommentVideoPage(10L, 1);
        assertEquals(21, first.total());
        assertEquals(20, first.items().size());
        assertEquals(21L, first.items().get(0).getCommentId());
        assertTrue(first.items().stream().allMatch(root -> root.getChildren().isEmpty()));
        var last = comments.getCommentVideoPage(10L, Integer.MAX_VALUE);
        assertEquals(2, last.page());
        assertEquals(1, last.items().size());
        var root = last.items().get(0);
        assertEquals(1L, root.getCommentId());
        assertEquals(2, root.getChildren().size());
        assertEquals(2L, root.getChildren().get(0).getToUserId());
        assertEquals(root, comments.getCommentVideoList(10L).get(20));
        assertThrows(BusinessException.class, () -> comments.getCommentVideoPage(11L, 1));
        assertThrows(BusinessException.class, () -> comments.getCommentVideoPage(10L, 0));
        workspace.deleteFeedback(2, "COMMENT", 1, 10L);
        assertEquals(1, comments.getCommentVideoPage(10L, 2).page());
        assertEquals(1, number("SELECT COUNT(*) FROM comment WHERE video_id=11"));
    }

    @Test void reactionsRacingDeletionCannotLeaveOrphansForEitherSource() throws Exception {
        published();
        for (String kind : List.of("COMMENT","DANMAKU")) {
            String table = kind.equals("COMMENT") ? "comment" : "bullet";
            for (long id = 1; id <= 6; id++) {
                long item = id;
                db.update("INSERT INTO "+table+"("+table+"_id,video_id,user_id) VALUES(?,10,1)",item);
                var start = new CyclicBarrier(2);
                var like = pool.submit(() -> {
                    start.await(5,SECONDS);
                    return result(() -> reactions.set(kind,item,1,true));
                });
                start.await(5,SECONDS);
                workspace.deleteFeedback(2,kind,item,10L);
                assertTrue(Set.of(0,ErrorCode.NOT_FOUND_ERROR.getCode()).contains(like.get(10,SECONDS)));
                assertEquals(0, number("SELECT COUNT(*) FROM feedback_reaction"));
            }
        }
    }

    @Test void reactionBatchUsesOneQueryForSixtyVisibleItemsIncludingZeros() throws Exception {
        published();
        db.update("INSERT INTO video(video_id,user_id,status) VALUES(11,2,0)");
        db.update("INSERT INTO comment(comment_id,video_id,user_id) VALUES(61,11,1)");
        var ids = java.util.stream.LongStream.rangeClosed(1,60).boxed().toList();
        db.batchUpdate("INSERT INTO comment(comment_id,video_id,user_id) VALUES(?,10,1)",
                ids.stream().map(id -> new Object[]{id}).toList());
        db.update("INSERT INTO feedback_reaction(source,item_id,actor_id) VALUES('COMMENT',1,1),('COMMENT',1,2),('DANMAKU',1,1)");
        var statements = countStatements();
        var states = reactions.batch("COMMENT",ids,1);
        assertEquals(1,statements.get());
        assertEquals(60,states.size());
        assertTrue(states.contains(new FeedbackReactions.State("COMMENT",1,2,true)));
        assertTrue(states.contains(new FeedbackReactions.State("COMMENT",60,0,false)));
        assertEquals(List.of(new FeedbackReactions.State("COMMENT",1,2,false)),
                reactions.batch("COMMENT",List.of(1L,1L,61L,99L),3));
        assertThrows(BusinessException.class, () -> reactions.batch("COMMENT",Collections.nCopies(101,1L),1));
        assertThrows(BusinessException.class, () -> reactions.batch("COMMENT",List.of(1L),0));
        assertThrows(BusinessException.class, () -> reactions.batch("UNKNOWN",List.of(1L),1));
    }

    @Test void deepThreadDoesNotLockOrLoadUnrelatedReplies() throws Exception {
        published();
        for (int id = 1; id <= 12; id++)
            db.update("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id) VALUES(?,10,1,?)",id,id-1);
        db.update("INSERT INTO comment(comment_id,video_id,user_id) VALUES(20,10,1)");
        db.batchUpdate("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id) VALUES(?,10,1,20)",
                java.util.stream.LongStream.range(100,5100).mapToObj(id -> new Object[]{id}).toList());
        var counted = new JdbcTemplate(source) {
            int rows;
            @Override public void query(PreparedStatementCreator query, RowCallbackHandler handler) {
                super.query(query, row -> { rows++; handler.processRow(row); });
            }
        };
        assertEquals(12,CommentThreads.ids(counted,10,List.of(1L),false).size());
        assertEquals(11,counted.rows);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            db.queryForList("SELECT comment_id FROM comment WHERE comment_id=101 FOR UPDATE");
            var deletion = pool.submit(() -> workspace.deleteFeedback(2,"COMMENT",1,10L));
            assertDoesNotThrow(() -> deletion.get(5,SECONDS));
        });
        assertEquals(5001,number("SELECT comment_count FROM video_stats WHERE video_id=10"));
    }

    @Test void continuationSurvivesConcurrentDeletionOfTheLastVisibleReply() throws Exception {
        published();
        db.update("INSERT INTO comment(comment_id,video_id,user_id) VALUES(1,10,1)");
        db.update("""
            INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,root_comment_id,create_time)
            VALUES(30,10,1,1,1,'2026-10-10 10:00:00.987'),(20,10,1,1,1,'2026-10-10 10:00:00.123'),
                  (10,10,1,1,1,'2026-10-10 10:00:00.123'),(40,10,1,1,1,'2026-10-10 10:00:00.122')
            """);
        var cursor = comments.preview(10L,1).items().get(0).getChildren().get(1);
        assertEquals(20L, cursor.getCommentId());
        pool.submit(() -> workspace.deleteFeedback(1L,"COMMENT",20L,10L)).get(5,SECONDS);
        assertEquals(123L, cursor.getCursorTime() % 1000);
        assertEquals(cursor.getCursorTime().longValue(), new ObjectMapper().valueToTree(cursor).path("cursorTime").asLong());
        assertThrows(BusinessException.class, () -> comments.replies(10L,1L,cursor.getCommentId(),null));
        var next = comments.replies(10L,1L,cursor.getCommentId(),cursor.getCursorTime());
        assertEquals(List.of(10L,40L), next.items().stream().map(r -> r.getCommentId()).toList());
        assertFalse(next.hasMore());
    }

    @Test void popularThreadPreviewAndContinuationStayBoundedEvenWithTiedTimestamps() throws Exception {
        published();
        db.update("INSERT INTO comment(comment_id,video_id,user_id) VALUES(1,10,1),(2,10,1)");
        db.batchUpdate("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id,root_comment_id,create_time) VALUES(?,10,2,1,1,'2026-10-10 10:00:00')",
                java.util.stream.LongStream.rangeClosed(3,10002).mapToObj(id -> new Object[]{id}).toList());
        var statements = countStatements();
        var page = comments.preview(10L,1);
        var root = page.items().stream().filter(r -> r.getCommentId()==1L).findFirst().orElseThrow();
        assertTrue(root.isMoreReplies());
        assertEquals(List.of(10002L,10001L),root.getChildren().stream().map(r -> r.getCommentId()).toList());
        assertTrue(statements.get() < 9,statements::toString);
        var next = comments.replies(10L,1L,10001L,null);
        assertEquals(10,next.items().size());
        assertEquals(10000L,next.items().get(0).getCommentId());
        assertTrue(next.hasMore());
        assertEquals(1L,next.items().get(0).getToUserId());
        assertFalse(comments.replies(10L,1L,5L,null).hasMore());
        assertThrows(BusinessException.class,()->comments.replies(10L,1L,5L,-1L));
        assertThrows(BusinessException.class,()->comments.replies(10L,1L,5L,Long.MAX_VALUE));
        assertThrows(BusinessException.class,()->comments.replies(10L,0L,1L,null));
        assertThrows(BusinessException.class,()->comments.replies(10L,1L,0L,null));
        assertThrows(BusinessException.class,()->comments.replies(10L,2L,5L,null));
        var reply = new CreateCommentRequest();
        reply.setVideoId(10L);
        reply.setContent("nested");
        reply.setParentCommentId(4L);
        var posted = comments.createCommentVideo(reply);
        assertEquals(1,number("SELECT root_comment_id FROM comment WHERE comment_id="+posted.getCommentId()));
        workspace.status(2,10,2,0);
        assertThrows(BusinessException.class,()->comments.replies(10L,1L,5L,null));
    }

    @Test void tenThousandDeepRepliesUseBoundedQueriesAndBatchDeletes() throws Exception {
        published();
        List<Object[]> rows = new ArrayList<>();
        for (long id = 1; id <= 10001; id++) rows.add(new Object[]{id, id - 1});
        db.batchUpdate("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id) VALUES(?,10,1,?)", rows);
        db.update("INSERT INTO feedback_reaction(source,item_id,actor_id) VALUES('COMMENT',1,1),('COMMENT',9999,1),('DANMAKU',1,1)");
        db.update("INSERT INTO comment_watch_item(comment_id,video_id,state) VALUES(1,10,'PENDING'),(9999,10,'REVIEW'),(2000,10,'SENT')");
        // Count actual SQL preparations across both JdbcTemplate and MyBatis.
        var statements = countStatements();
        var replies = comments.getCommentVideoPage(10L, 1).items().get(0).getChildren();
        assertEquals(10000, replies.size());
        assertEquals(10000L, replies.get(0).getParentCommentId());
        assertTrue(statements.get() > 0 && statements.get() < 50, statements::toString);
        assertThrows(BusinessException.class, () -> workspace.deleteFeedback(2, "COMMENT", 1, 10L));
        assertEquals(10001, number("SELECT COUNT(*) FROM comment"));
        db.update("DELETE FROM comment WHERE comment_id=10001");
        statements.set(0);
        workspace.deleteFeedback(2, "COMMENT", 1, 10L);
        assertTrue(statements.get() > 0 && statements.get() < 90, statements::toString);
        assertEquals(0, number("SELECT COUNT(*) FROM comment"));
        assertEquals(0, number("SELECT COUNT(*) FROM feedback_reaction WHERE source='COMMENT'"));
        assertEquals(1, number("SELECT COUNT(*) FROM feedback_reaction WHERE source='DANMAKU'"));
        assertEquals(2, number("SELECT COUNT(*) FROM comment_watch_item WHERE state='INVALID'"));
        assertEquals(1, number("SELECT COUNT(*) FROM comment_watch_item WHERE state='SENT'"));
        assertEquals(0, comments.getCommentVideoPage(10L, 1).total());
    }

    private java.util.concurrent.atomic.AtomicInteger countStatements() throws Exception {
        var statements = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            var proxy = new org.springframework.aop.framework.ProxyFactory(call.callRealMethod());
            proxy.addAdvice((org.aopalliance.intercept.MethodInterceptor) invocation -> {
                if (invocation.getMethod().getName().equals("prepareStatement")) statements.incrementAndGet();
                return invocation.proceed();
            });
            return proxy.getProxy();
        }).when(source).getConnection();
        return statements;
    }

    @Test void wideThreadIncludesRepliesAcrossBatchesAndRollsBackAllRelatedDeletes() {
        published();
        db.update("INSERT INTO comment(comment_id,video_id,user_id) VALUES(1,10,1)");
        List<Object[]> rows = new ArrayList<>();
        for (long id = 2; id <= 1002; id++) rows.add(new Object[]{id, 1});
        rows.add(new Object[]{1003, 1002});
        db.batchUpdate("INSERT INTO comment(comment_id,video_id,user_id,parent_comment_id) VALUES(?,10,1,?)", rows);
        assertEquals(1002, comments.getCommentVideoPage(10L, 1).items().get(0).getChildren().size());
        db.update("INSERT INTO feedback_reaction(source,item_id,actor_id) VALUES('COMMENT',1003,1)");
        db.update("INSERT INTO comment_watch_item(comment_id,video_id) VALUES(1003,10)");
        db.update("DELETE FROM video_stats");
        assertThrows(BusinessException.class, () -> workspace.deleteFeedback(2, "COMMENT", 1, 10L));
        assertEquals(1003, number("SELECT COUNT(*) FROM comment"));
        assertEquals(1, number("SELECT COUNT(*) FROM feedback_reaction"));
        assertEquals(1, number("SELECT COUNT(*) FROM comment_watch_item WHERE state='PENDING'"));
    }

    @Test void concurrentReplyAndParentDeletionLeaveNoOrphanOrStaleCounter() throws Exception {
        published();
        db.update("INSERT INTO comment(comment_id,video_id,user_id) VALUES(1,10,1),(2,10,1)");
        db.update("UPDATE video_stats SET comment_count=2 WHERE video_id=10");
        var request = new CreateCommentRequest();
        request.setVideoId(10L);
        request.setUserId(1L);
        request.setContent("reply");
        request.setParentCommentId(1L);
        var start = new CyclicBarrier(2);
        var reply = pool.submit(() -> {
            start.await(5, SECONDS);
            return result(() -> comments.createCommentVideo(request));
        });
        start.await(5, SECONDS);
        workspace.deleteFeedback(2, "COMMENT", 1, 10L);
        assertTrue(Set.of(0, ErrorCode.PARENT_COMMENT_NOT_EXISTS.getCode()).contains(reply.get(10, SECONDS)));
        assertEquals(1, number("SELECT COUNT(*) FROM comment"));
        assertEquals(2, number("SELECT comment_id FROM comment"));
        assertEquals(1, number("SELECT comment_count FROM video_stats WHERE video_id=10"));
    }

    private VideoSubmitRequest submission() throws Exception {
        db.update("INSERT INTO category(category_id) VALUES(1)");
        db.update("INSERT INTO `file`(file_id,file_url) VALUES(1,'media')");
        db.update("INSERT INTO upload_session VALUES(1,'media','COMPLETE')");
        when(storage.bucketExists(any())).thenReturn(true);
        return new VideoSubmitRequest("media", 1L, new MockMultipartFile("cover", "cover.jpg", "image/jpeg", new byte[]{1}),
                "title", 1, 2.0, 1, "[]", "", UUID.randomUUID());
    }

    @Test void retryOfFinalPostReturnsSuccessButOnlyWritesOnce() throws Exception {
        var request = submission();
        race(() -> videos.submit(request), 0);
        assertTrue(videos.submit(request));
        verify(storage).putObject(any());
        verify(storage, never()).removeObject(any());
        assertPosts(1);
        request.setTitle("changed");
        assertEquals(ErrorCode.OPERATION_ERROR.getCode(), result(() -> videos.submit(request)));
        assertPosts(1);
        request.setSubmissionId(UUID.randomUUID());
        assertTrue(videos.submit(request));
        assertPosts(2);
        db.update("UPDATE upload_session SET owner_id=2");
        assertEquals(ErrorCode.NO_AUTH_ERROR.getCode(), result(() -> videos.submit(request)));
    }

    @Test void twoTabsUsingOneSubmissionIdCannotCommitDifferentContent() throws Exception {
        var first = submission();
        var other = new VideoSubmitRequest("media", 1L, first.getFile(), "different title", 1, 2.0, 1,
                "[]", "", first.getSubmissionId());
        var attempts = new ConcurrentLinkedQueue<>(List.of(first, other));
        race(() -> videos.submit(attempts.remove()), ErrorCode.OPERATION_ERROR.getCode());
        assertPosts(1);
        var saved = db.queryForObject("SELECT title FROM video", String.class);
        assertTrue(videos.submit(saved.equals(first.getTitle()) ? first : other));
        verify(storage).putObject(any());
        verify(storage, never()).removeObject(any());
        assertPosts(1);
    }

    @Test void failedLegacyPostRollsBackClaimAndConcurrentRetriesSucceed() throws Exception {
        var request = submission();
        request.setSubmissionId(null);
        db.update("DELETE FROM user_stats WHERE user_id=1");
        assertEquals(ErrorCode.SYSTEM_ERROR.getCode(), result(() -> videos.submit(request)));
        assertEquals(0, number("SELECT COUNT(*) FROM video_submission"));
        db.update("INSERT INTO user_stats(user_id) VALUES(1)");
        assertPosts(0);
        race(() -> videos.submit(request), 0);
        assertPosts(1);
        var uploads = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(storage, times(2)).putObject(uploads.capture());
        var failed = uploads.getAllValues().get(0);
        verify(storage).removeObject(argThat(obj -> obj.bucket().equals(failed.bucket()) && obj.object().equals(failed.object())));
        assertNotEquals(failed.object(), uploads.getValue().object());
        assertTrue(db.queryForObject("SELECT cover_url FROM video", String.class).endsWith(uploads.getValue().object()));
    }

    @Test void concurrentRollbackRemovesOnlyItsOwnCover() throws Exception {
        var first = submission();
        var second = new VideoSubmitRequest("media", 1L, first.getFile(), "other", 1, 2.0, 1, "[]", "", UUID.randomUUID());
        var start = new CyclicBarrier(2);
        var rollback = pool.submit(() -> {
            start.await(5, SECONDS);
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                assertTrue(assertDoesNotThrow(() -> videos.submit(first)));
                status.setRollbackOnly();
            });
            return null;
        });
        start.await(5, SECONDS);
        assertTrue(videos.submit(second));
        rollback.get(15, SECONDS);
        assertPosts(1);
        var removed = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(storage).removeObject(removed.capture());
        var uploads = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(storage, times(2)).putObject(uploads.capture());
        var saved = db.queryForObject("SELECT cover_url FROM video WHERE title='other'", String.class);
        assertEquals(Set.of(saved.substring(saved.lastIndexOf('/') + 1), removed.getValue().object()),
                new HashSet<>(uploads.getAllValues().stream().map(PutObjectArgs::object).toList()));
    }

    @Test void invalidPostSkipsUploadAndCleanupFailurePreservesDatabaseError() throws Exception {
        var request = submission();
        request.setCategoryId(999);
        assertEquals(ErrorCode.PARAMS_ERROR.getCode(), result(() -> videos.submit(request)));
        verifyNoInteractions(storage);
        request.setCategoryId(1);
        db.update("DELETE FROM user_stats");
        doThrow(new java.io.IOException("offline")).when(storage).removeObject(any(RemoveObjectArgs.class));
        assertEquals(ErrorCode.SYSTEM_ERROR.getCode(), result(() -> videos.submit(request)));
        verify(storage).removeObject(any());
        assertEquals(0, number("SELECT COUNT(*) FROM video"));
        assertEquals(1, number("SELECT COUNT(*) FROM cover_cleanup"));
        String failed = db.queryForObject("SELECT object_name FROM cover_cleanup",String.class);
        db.update("INSERT INTO video(video_id,user_id,cover_url) VALUES(10,1,?)",covers.downloadUrl("live.jpg"));
        db.update("INSERT INTO cover_cleanup(object_name) VALUES('live.jpg')");
        doNothing().when(storage).removeObject(any());
        covers.retryCoverCleanup();
        covers.retryCoverCleanup();
        verify(storage,times(2)).removeObject(argThat(args -> failed.equals(args.object())));
        verify(storage,never()).removeObject(argThat(args -> "live.jpg".equals(args.object())));
        assertEquals(0, number("SELECT COUNT(*) FROM cover_cleanup"));
    }

    @Test void lostPutResponseRollsBackOnlyTheFailedObjectAndAllowsConcurrentRetry() throws Exception {
        var request = submission();
        var objects = ConcurrentHashMap.<String>newKeySet();
        var uploads = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            PutObjectArgs args = call.getArgument(0);
            objects.add(args.object());
            if (uploads.incrementAndGet() == 1) throw new java.net.SocketTimeoutException("response lost");
            return null;
        }).when(storage).putObject(any());
        doAnswer(call -> {
            RemoveObjectArgs args = call.getArgument(0);
            assertEquals("covers", args.bucket());
            objects.remove(args.object());
            return null;
        }).when(storage).removeObject(any(RemoveObjectArgs.class));

        var error = assertThrows(RuntimeException.class, () -> videos.submit(request));
        assertInstanceOf(java.net.SocketTimeoutException.class, error.getCause());
        assertTrue(objects.isEmpty());
        assertPosts(0);
        race(() -> videos.submit(request), 0);
        assertPosts(1);
        assertEquals(2, uploads.get());
        verify(storage).removeObject(any(RemoveObjectArgs.class));
        assertEquals(1, objects.size());
        assertTrue(db.queryForObject("SELECT cover_url FROM video", String.class).endsWith(objects.iterator().next()));
    }

    @Test void invalidMetadataNeverClaimsAnIdOrTouchesStorage() throws Exception {
        var request = submission();
        for (String title : Arrays.asList(null, "", " \t　", "a".repeat(256))) {
            request.setTitle(title);
            assertEquals(ErrorCode.PARAMS_ERROR.getCode(), result(() -> videos.submit(request)));
        }
        request.setTitle("title");
        for (String description : Arrays.asList(null, "a".repeat(4097))) {
            request.setDescription(description);
            assertEquals(ErrorCode.PARAMS_ERROR.getCode(), result(() -> videos.submit(request)));
        }
        request.setDescription("");
        for (Double duration : Arrays.asList(null, 0d, -1d, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            request.setDuration(duration);
            assertEquals(ErrorCode.PARAMS_ERROR.getCode(), result(() -> videos.submit(request)));
        }
        request.setDuration(0.25);
        for (String tags : Arrays.asList(null, "", "abc", "{}", "\"tag\"", "null", "[1]", "[null]", "[\" \"]",
                "[[\"x\"]]", "[\"ok\"] []", "[\"ok\"]bad", "[\"" + "a".repeat(2045) + "\"]")) {
            request.setTags(tags);
            assertEquals(ErrorCode.PARAMS_ERROR.getCode(), result(() -> videos.submit(request)));
        }
        verifyNoInteractions(storage);
        assertPosts(0);
    }

    @Test void validMetadataAtColumnLimitsCanBeRetriedWithoutAnotherPost() throws Exception {
        var request = submission();
        request.setTitle("影".repeat(255));
        request.setDescription("文".repeat(4096));
        request.setTags("[\"" + "a".repeat(2044) + "\"]");
        request.setDuration(0.25);
        assertTrue(videos.submit(request));
        assertTrue(videos.submit(request));
        assertPosts(1);
        verify(storage).putObject(any());
        verify(storage, never()).removeObject(any());
    }

    private void assertPosts(int expected) {
        assertEquals(expected, number("SELECT COUNT(*) FROM video_submission"));
        assertEquals(expected, number("SELECT COUNT(*) FROM video"));
        assertEquals(expected, number("SELECT COUNT(*) FROM video_stats"));
        assertEquals(expected, number("SELECT video_count FROM user_stats WHERE user_id=1"));
    }
}
