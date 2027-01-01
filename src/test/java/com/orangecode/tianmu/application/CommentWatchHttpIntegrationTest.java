package com.orangecode.tianmu.application;

import com.orangecode.tianmu.config.WebConfig;
import com.orangecode.tianmu.controller.CommentWatchController;
import com.orangecode.tianmu.controller.VideoController;
import com.orangecode.tianmu.exception.GlobalExceptionHandler;
import com.orangecode.tianmu.interceptor.JWTInterceptor;
import com.orangecode.tianmu.service.*;
import com.orangecode.tianmu.service.impl.*;
import com.orangecode.tianmu.utils.JwtUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "COMMENT_WATCH_HTTP_IT", matches = "true")
@SpringBootTest(classes = CommentWatchHttpIntegrationTest.Config.class)
@AutoConfigureMockMvc
class CommentWatchHttpIntegrationTest {
    @SpringBootConfiguration
    @EnableAutoConfiguration(excludeName = {
        "org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration"
    })
    @MapperScan("com.orangecode.tianmu.mapper")
    @Import({CommentWatch.class, CommentWatchInbox.class, CommentWatchController.class,
        com.orangecode.tianmu.controller.CommentWatchAdminController.class, CommentWatchModel.class,
        CommentServiceImpl.class, VideoStatsServiceImpl.class, UserServiceImpl.class, VideoLookup.class,
        CurrentUser.class, SessionAuthentication.class, JWTInterceptor.class, WebConfig.class,
        com.orangecode.tianmu.config.CorsConfig.class, com.orangecode.tianmu.config.JsonConfig.class,
        VideoController.class, com.orangecode.tianmu.controller.CreatorWorkspaceController.class, CreatorWorkspace.class, GlobalExceptionHandler.class})
    static class Config {
        @Bean UserStatsService userStats() { return mock(UserStatsService.class); }
        @Bean FollowService follows() { return mock(FollowService.class); }
        @Bean VideoService videos() { return mock(VideoService.class); }
        @Bean LikeService likes() { return mock(LikeService.class); }
        @Bean CoinService coins() { return mock(CoinService.class); }
        @Bean FavoriteService favorites() { return mock(FavoriteService.class); }
        @Bean BulletWindows bullets() { return mock(BulletWindows.class); }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("tianmu.comment-watch.enabled", () -> "true");
        properties.add("tianmu.comment-watch.model.api-key", () -> "");
        properties.add("agent.bridge.datetime-storage-zone", () -> "Asia/Shanghai");
        properties.add("spring.datasource.url", () -> System.getenv("COMMENT_WATCH_HTTP_JDBC"));
        properties.add("spring.datasource.username", () -> "root");
        properties.add("spring.datasource.password", () -> System.getenv("COMMENT_WATCH_HTTP_PASSWORD"));
        properties.add("spring.data.redis.host", () -> "127.0.0.1");
        properties.add("spring.data.redis.port", () -> System.getenv("COMMENT_WATCH_HTTP_REDIS_PORT"));
        properties.add("spring.sql.init.mode", () -> "never");
        properties.add("mybatis-plus.configuration.map-underscore-to-camel-case", () -> "true");
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    @Autowired CommentWatch watch;
    @Autowired CommentWatchModel model;

    @Test
    void audienceCommentCanBeReviewedAndPublishedOnce() throws Exception {
        String jdbc = System.getenv("COMMENT_WATCH_HTTP_JDBC");
        if (jdbc == null || !jdbc.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/comment_watch_http_it.*"))
            throw new IllegalStateException("A dedicated localhost comment_watch_http_it database is required");
        // Do not let the fresh schema silently recreate missing migration tables.
        if (!jdbc.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/comment_watch_http_it_upgrade([?].*)?")) {
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.FileSystemResource("deploy/site/business-schema.sql"))
                .execute(java.util.Objects.requireNonNull(db.getDataSource()));
        }
        String prevJwtSecret = System.getProperty("tianmu.jwt.secret-base64");
        try {
            db.update("INSERT INTO user(user_id,nickname,role) VALUES(1,'creator','user'),(2,'viewer','user'),(99,'admin','admin')");
            LocalDateTime cstNow = LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            db.update("INSERT INTO video(video_id,user_id,title,status,create_time,update_time) VALUES(10,1,'test',2,?,?)", cstNow, cstNow);
            db.update("INSERT INTO video_stats(video_id,comment_count) VALUES(10,0)");
            System.setProperty("tianmu.jwt.secret-base64", Base64.getEncoder().encodeToString(new byte[32]));
            String author = JwtUtil.generate("1"), viewer = JwtUtil.generate("2"), admin = JwtUtil.generate("99");
            redis.opsForValue().set("1", author);
            redis.opsForValue().set("2", viewer);
            redis.opsForValue().set("99", admin);
        mvc.perform(put("/creator/videos/10/comment-watch").header("Authorization", author)
                .contentType("application/json").content("{\"enabled\":true}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
        mvc.perform(post("/video/create/comment").header("Authorization", viewer)
                .contentType("application/json").content("{\"videoId\":10,\"content\":\"谢谢分享！\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
        long comment = db.queryForObject("SELECT comment_id FROM comment WHERE user_id=2", Long.class);
        db.update("UPDATE comment_watch_plan SET next_run_at=? WHERE video_id=10", LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        watch.process(10);
        mvc.perform(get("/creator/videos/10/comment-watch").header("Authorization", viewer))
            .andExpect(jsonPath("$.code").value(40400));
        mvc.perform(get("/creator/videos/10/comment-watch").header("Authorization", author))
            .andExpect(jsonPath("$.data.items[0].category").value("THANKS"));
        var queued = mvc.perform(post("/creator/videos/10/comment-watch/batch-approve").header("Authorization", author)
                .contentType("application/json").content("{\"items\":[{\"commentId\":\"" + comment + "\",\"text\":\"谢谢分享\"}]}"))
            .andExpect(jsonPath("$.data.queuedCount").value(1)).andReturn();
        String key = com.jayway.jsonpath.JsonPath.read(queued.getResponse().getContentAsString(), "$.data.batchKey");
        var scheduled = db.queryForObject("SELECT send_after FROM comment_watch_item WHERE comment_id=?", LocalDateTime.class, comment);
        mvc.perform(post("/creator/videos/10/comment-watch/batch-undo").header("Authorization", author)
                .contentType("application/json").content("{\"commentIds\":[\"" + comment + "\"],\"opType\":\"approve\",\"batchKey\":\"" + key + "\"}"))
            .andExpect(jsonPath("$.data.revertedCount").value(1));
        watch.deliver(new CommentWatch.Delivery(10, comment, 0, scheduled));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=?", Integer.class, comment));
        assertEquals("REVIEW", db.queryForObject(
            "SELECT state FROM comment_watch_item WHERE comment_id=? AND send_after IS NULL AND withdrawn_at IS NOT NULL",
            String.class, comment));

        String path = "/creator/videos/10/comment-watch/" + comment + "/approve";
        race(() -> {
            mvc.perform(post(path).header("Authorization", author).contentType("application/json").content("{\"text\":\"谢谢你\"}"))
                .andExpect(jsonPath("$.code").value(200));
            return null;
        });
        long reply = db.queryForObject("SELECT reply_id FROM comment_watch_item WHERE comment_id=?", Long.class, comment);
        failAndRetry(author, comment, reply);
        var pending = watch.dueDeliveries().get(0);
        assertEquals(comment, pending.commentId());
        var worker = new CommentWatchWorker(watch, model);
        try {
            worker.start();
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < until && !"SENT".equals(db.queryForObject(
                    "SELECT state FROM comment_watch_item WHERE comment_id=?", String.class, comment))) {
                Thread.sleep(100);
            }
        } finally {
            worker.stop();
        }
        assertEquals("SENT", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=?", String.class, comment));
        watch.deliver(pending);
        mvc.perform(post(path).header("Authorization", author).contentType("application/json").content("{\"text\":\"谢谢你\"}"))
            .andExpect(jsonPath("$.code").value(200));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=? AND user_id=1", Integer.class, comment));
        assertEquals(reply, db.queryForObject("""
            SELECT c.comment_id FROM comment c JOIN comment_watch_item i ON c.comment_id=i.reply_id
            WHERE i.comment_id=? AND c.parent_comment_id=i.comment_id AND c.content='谢谢你'
              AND i.delivered_at IS NOT NULL AND i.send_attempts=0
            """, Long.class, comment));
        assertEquals(2, db.queryForObject("SELECT comment_count FROM video_stats WHERE video_id=10", Integer.class));

        long deleted = approveViewerComment(author, viewer);
        mvc.perform(post("/video/delete/comment").header("Authorization", viewer).contentType("application/json")
                .content("{\"videoId\":10,\"id\":" + deleted + "}"))
            .andExpect(jsonPath("$.code").value(200));
        assertEquals("INVALID", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=?", String.class, deleted));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=?", Integer.class, deleted));

        mvc.perform(get("/creator/comment-watch/videos").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(200))
            .andExpect(jsonPath("$.data.items[0].videoId").value("10"));
        mvc.perform(get("/creator/videos/10/comment-watch").param("tab", "history").param("page", "1").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.activeTab").value("history"));
        mvc.perform(get("/creator/videos/10/comment-watch/pending-impact").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.activePendingCount").value(0));
        mvc.perform(post("/creator/videos/10/comment-watch/stop").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.state").value("PAUSED"));
        mvc.perform(get("/creator/comment-watch/adoption-summary").param("videoId", "10").param("range", "7d").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.denominator").value(1))
            .andExpect(jsonPath("$.data.sampleInsufficient").value(true));

        // Creator/admin config, preview & monitor routes + CorsConfig PATCH preflight + empty batch-dismiss / invalid archive / batch-undo with batchKey
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options("/creator/videos/10")
                .header("Origin", "https://example.com")
                .header("Access-Control-Request-Method", "PATCH"))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("Access-Control-Allow-Credentials", "true"));
        mvc.perform(patch("/creator/videos/10").contentType("application/json").content("{}"))
            .andExpect(status().isUnauthorized());
        mvc.perform(get("/creator/comment-watch/config").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.available").value(true));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/creator/comment-watch/config")
                .header("Authorization", author).contentType("application/json")
                .content("{\"toneStyle\":\"WARM\",\"fastPraiseMode\":\"PHRASE_POOL\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.toneStyle").value("WARM"));
        mvc.perform(get("/creator/comment-watch/config").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.toneStyle").value("WARM"))
            .andExpect(jsonPath("$.data.fastPraiseMode").value("PHRASE_POOL"));
        mvc.perform(get("/creator/videos/10/comment-watch/config").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.available").value(true));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/creator/videos/10/comment-watch/config")
                .header("Authorization", author).contentType("application/json")
                .content("{\"videoStance\":\"TUTORIAL\",\"videoContextNote\":\"教程说明\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.videoStance").value("TUTORIAL"));
        mvc.perform(get("/creator/videos/10/comment-watch/config").header("Authorization", author))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.videoStance").value("TUTORIAL"))
            .andExpect(jsonPath("$.data.videoContextNote").value("教程说明"));
        mvc.perform(post("/creator/comment-watch/preview").header("Authorization", author)
                .contentType("application/json").content("{\"videoId\":\"10\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.mode").value("RULE_DEMO"))
            .andExpect(jsonPath("$.data.remainingToday").value(9))
            .andExpect(jsonPath("$.data.samples.length()").value(3));
        mvc.perform(get("/admin/comment-watch/monitor").param("range", "7d").param("groupBy", "day").header("Authorization", author))
            .andExpect(jsonPath("$.code").value(40101));
        mvc.perform(get("/admin/comment-watch/monitor").param("range", "7d").param("groupBy", "day").header("Authorization", admin))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.data.available").value(true))
            .andExpect(jsonPath("$.data.groupBy").value("day"))
            .andExpect(jsonPath("$.data.summary.totalPrimaryComments").value(2))
            .andExpect(jsonPath("$.data.summary.delivery.sent").value(1))
            .andExpect(jsonPath("$.data.summary.delivery.eligible").value(0))
            .andExpect(jsonPath("$.data.rows[0].key").value(org.hamcrest.Matchers.matchesPattern("\\d{4}-\\d{2}-\\d{2}")));
        mvc.perform(get("/admin/comment-watch/monitor").param("range", "7d").param("groupBy", "video").header("Authorization", admin))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.groupBy").value("video"))
            .andExpect(jsonPath("$.data.rows[0].videoId").value("10"))
            .andExpect(jsonPath("$.data.rows[0].totalPrimaryComments").value(2));
        mvc.perform(post("/creator/videos/10/comment-watch/batch-dismiss").header("Authorization", author)
                .contentType("application/json").content("{\"dismissChatAll\":true}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.dismissedCount").value(0));
        mvc.perform(post("/creator/videos/10/comment-watch/items/" + comment + "/archive").header("Authorization", author))
            .andExpect(jsonPath("$.code").value(50001));
        mvc.perform(post("/creator/videos/10/comment-watch/batch-undo").header("Authorization", author)
                .contentType("application/json").content("{\"commentIds\":[\"" + comment + "\"],\"opType\":\"approve\",\"batchKey\":\"2099-01-01T00:00:00Z\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.alreadySentCount").value(1));
        verifyPauseAndDisable(author, viewer);
        } finally {
            if (prevJwtSecret == null) {
                System.clearProperty("tianmu.jwt.secret-base64");
            } else {
                System.setProperty("tianmu.jwt.secret-base64", prevJwtSecret);
            }
            try {
                redis.delete(java.util.List.of("1", "2", "99"));
            } catch (Exception ignored) {
                // ignore Redis cleanup errors during teardown
            }
            for (String table : java.util.List.of(
                "comment_watch_usage_log", "comment_watch_item", "comment_watch_plan",
                "comment_watch_creator_config", "feedback_reaction", "comment",
                "video_stats", "video", "user")) {
                try {
                    db.update("DELETE FROM " + table);
                } catch (Exception ignored) {
                    // ignore missing optional table during teardown
                }
            }
        }
    }

    private long approveViewerComment(String author, String viewer) throws Exception {
        mvc.perform(post("/video/create/comment").header("Authorization", viewer)
                .contentType("application/json").content("{\"videoId\":10,\"content\":\"谢谢！\"}"))
            .andExpect(jsonPath("$.code").value(200));
        long comment = db.queryForObject("SELECT MAX(comment_id) FROM comment WHERE user_id=2", Long.class);
        db.update("UPDATE comment_watch_plan SET next_run_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE video_id=10");
        watch.process(10);
        mvc.perform(post("/creator/videos/10/comment-watch/" + comment + "/approve").header("Authorization", author)
                .contentType("application/json").content("{\"text\":\"感谢\"}"))
            .andExpect(jsonPath("$.code").value(200));
        return comment;
    }

    private void verifyPauseAndDisable(String author, String viewer) throws Exception {
        String plan = "/creator/videos/10/comment-watch";
        mvc.perform(put(plan).header("Authorization", author).contentType("application/json").content("{\"enabled\":true}"))
            .andExpect(jsonPath("$.code").value(200));
        long approved = approveViewerComment(author, viewer);
        long comment = approveViewerComment(author, viewer);
        db.update("UPDATE comment_watch_item SET send_after=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE comment_id IN (?,?)", approved, comment);
        mvc.perform(post(plan + "/stop").header("Authorization", author))
            .andExpect(jsonPath("$.data.state").value("PAUSED"));
        var due = watch.dueDeliveries();
        assertEquals(2, due.size());
        var first = due.stream().filter(job -> job.commentId() == approved).findFirst().orElseThrow();
        var pending = due.stream().filter(job -> job.commentId() == comment).findFirst().orElseThrow();
        race(() -> {
            watch.deliver(first);
            return null;
        });
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=?", Integer.class, approved));
        assertEquals("SENT", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=?", String.class, approved));
        mvc.perform(put(plan).header("Authorization", author).contentType("application/json").content("{\"enabled\":false}"))
            .andExpect(jsonPath("$.code").value(200));
        watch.deliver(pending);
        watch.retryLater(pending);
        assertEquals("INVALID", db.queryForObject("SELECT state FROM comment_watch_item WHERE comment_id=?", String.class, comment));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=?", Integer.class, comment));
    }

    private void failAndRetry(String author, long comment, long reply) throws Exception {
        // Fail after the public reply insert, before its transaction can record SENT.
        db.execute("""
            CREATE TRIGGER watch_it_fail_sent BEFORE UPDATE ON comment_watch_item FOR EACH ROW
            BEGIN
              IF NEW.state='SENT' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='watch_it_forced_failure'; END IF;
            END
            """);
        var failedWorker = new CommentWatchWorker(watch, model);
        try {
            for (int attempt = 1; attempt <= 3; attempt++) {
                db.update("UPDATE comment_watch_item SET send_after=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE comment_id=?", comment);
                var stale = watch.dueDeliveries().get(0);
                failedWorker.deliver();
                assertEquals(attempt, db.queryForObject("SELECT send_attempts FROM comment_watch_item WHERE comment_id=?", Integer.class, comment));
                watch.retryLater(stale);
                assertEquals(attempt == 3 ? "FAILED" : "APPROVED", db.queryForObject("""
                    SELECT state FROM comment_watch_item WHERE comment_id=? AND reply_id=?
                      AND send_attempts=? AND delivered_at IS NULL AND send_after>UTC_TIMESTAMP(3)
                    """, String.class, comment, reply, attempt));
                assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM comment WHERE parent_comment_id=?", Integer.class, comment));
                assertEquals(1, db.queryForObject("SELECT comment_count FROM video_stats WHERE video_id=10", Integer.class));
            }
        } finally {
            failedWorker.stop();
            db.execute("DROP TRIGGER watch_it_fail_sent");
        }
        mvc.perform(post("/creator/videos/10/comment-watch/items/" + comment + "/retry").header("Authorization", author)
                .contentType("application/json").content("{\"text\":\"谢谢你\"}"))
            .andExpect(jsonPath("$.data.state").value("APPROVED"))
            .andExpect(jsonPath("$.data.replyId").value(Long.toString(reply)));
    }

    private static void race(Callable<Void> operation) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        Callable<Void> concurrent = () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return operation.call();
        };
        try {
            var first = pool.submit(concurrent);
            var second = pool.submit(concurrent);
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
