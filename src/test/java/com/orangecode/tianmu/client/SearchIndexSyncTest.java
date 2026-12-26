package com.orangecode.tianmu.client;

import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.protocol.CanalEntry.EventType;
import com.alibaba.otter.canal.protocol.Message;
import com.orangecode.tianmu.agentbridge.FeedbackVectorWork;
import com.orangecode.tianmu.esdao.UserEsDao;
import com.orangecode.tianmu.esdao.VideoEsDao;
import com.orangecode.tianmu.model.es.UserEs;
import com.orangecode.tianmu.model.es.VideoEs;
import com.orangecode.tianmu.controller.SearchController;
import org.springframework.data.elasticsearch.client.elc.ElasticsearchTemplate;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.Query;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.LongStream;

import static com.alibaba.otter.canal.protocol.CanalEntry.EventType.*;
import static com.orangecode.tianmu.client.CanalStatsBatchTest.entry;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SearchIndexSyncTest {
    private final UserEsDao users = mock(UserEsDao.class);
    private final VideoEsDao videos = mock(VideoEsDao.class);
    private final CanalConnector connector = mock(CanalConnector.class);
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    private final SearchIndexSync index = new SearchIndexSync(db, users, videos);
    private final CanalClient client = new CanalClient(connector, index, mock(StringRedisTemplate.class),
            new DefaultListableBeanFactory().getBeanProvider(FeedbackVectorWork.class));

    @BeforeEach void setup() throws Exception {
        String schema = Files.readString(Path.of("deploy/site/business-schema.sql"));
        for (String table : List.of("user", "user_stats", "video", "video_stats")) {
            int start = schema.indexOf("CREATE TABLE IF NOT EXISTS `" + table + "`");
            db.execute(schema.substring(start, schema.indexOf(") ENGINE", start)) + ")");
        }
        db.update("INSERT INTO `user`(user_id,nickname,avatar,description) VALUES(1,'author','avatar','bio')");
        db.update("INSERT INTO user_stats(user_id,followers,video_count) VALUES(1,12,4)");
        db.update("""
                INSERT INTO video(video_id,user_id,title,status,cover_url,file_url,duration,create_time)
                VALUES(99,1,'title',2,'cover','media',42.5,'2026-10-01 12:13:14.123')
                """);
        db.update("INSERT INTO video_stats(video_id,view_count,bullet_count) VALUES(99,20,3)");
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void restartRepairsPartialDocumentsAndSkipsCompleteOnes() {
        var partial = new VideoEs();
        partial.setId(99L);
        partial.setTitle("title");
        when(videos.findAllById(List.of(99L))).thenReturn(List.of(partial));
        db.update("INSERT INTO `user`(user_id,is_delete) VALUES(2,1)");
        db.update("INSERT INTO video(video_id,status,is_delete) VALUES(100,1,0),(101,0,0),(102,2,1)");
        index.reconcile();
        verify(users).deleteAllById(List.of(2L));
        verify(videos).deleteAllById(List.of(100L,101L,102L));
        var user = new UserEs();
        user.setId(1L);
        user.setNickname("author");
        user.setAvatar("avatar");
        user.setDescription("bio");
        user.setFollowers(12);
        user.setVideoCount(4);
        var video = new VideoEs();
        video.setId(99L);
        video.setUserId(1L);
        video.setNickName("author");
        video.setTitle("title");
        video.setCoverUrl("cover");
        video.setFileUrl("media");
        video.setDuration(42.5);
        video.setCreateTime(new java.util.Date(db.queryForObject("SELECT create_time FROM video WHERE video_id=99",
                java.sql.Timestamp.class).getTime()));
        video.setViewCount(20);
        video.setBulletCount(3);
        verify(users).saveAll(argThat(rows -> List.of(user).equals(toList(rows))));
        verify(videos).saveAll(argThat(rows -> List.of(video).equals(toList(rows))));

        when(users.findAllById(List.of(1L))).thenReturn(List.of(user));
        when(videos.findAllById(List.of(99L))).thenReturn(List.of(video));
        new SearchIndexSync(db, users, videos).reconcile();
        verify(users, times(1)).saveAll(any());
        verify(videos, times(1)).saveAll(any());
    }

    @Test void inactivePagesAreBoundedAndFailedCleanupIsRetriedBeforeConsumption() {
        db.batchUpdate("INSERT INTO video(video_id,status) VALUES(?,0)",
                LongStream.range(100,601).mapToObj(id -> new Object[]{id}).toList());
        doThrow(new IllegalStateException("offline")).doNothing().when(videos).deleteAllById(List.of(600L));
        assertThrows(IllegalStateException.class, client::run);
        verifyNoInteractions(connector);
        index.reconcile();
        verify(videos,times(2)).deleteAllById(LongStream.range(100,600).boxed().toList());
        verify(videos,times(2)).deleteAllById(List.of(600L));
    }

    @Test @SuppressWarnings("unchecked")
    void userSearchFiltersDeletedAndMissingHitsEvenBeforeCanalCatchesUp() {
        db.update("INSERT INTO `user`(user_id,is_delete) VALUES(2,1),(3,0)");
        var es = mock(ElasticsearchTemplate.class);
        var controller = new SearchController();
        ReflectionTestUtils.setField(controller,"elasticsearchTemplate",es);
        ReflectionTestUtils.setField(controller,"db",new NamedParameterJdbcTemplate(db));
        SearchHits<UserEs> hits = mock(SearchHits.class);
        when(es.search(any(Query.class),eq(UserEs.class),any(IndexCoordinates.class))).thenReturn(hits);
        when(hits.stream()).thenAnswer(call -> List.of(3L,4L,2L,1L).stream().map(id -> {
            SearchHit<UserEs> hit = mock(SearchHit.class);
            var doc = new UserEs();
            doc.setId(id);
            when(hit.getContent()).thenReturn(doc);
            return hit;
        }));
        assertEquals(List.of(3L,1L),controller.searchUser("name").getData().stream().map(u -> u.getUserId()).toList());
        db.update("UPDATE `user` SET is_delete=1 WHERE user_id=3");
        assertEquals(List.of(1L),controller.searchUser("name").getData().stream().map(u -> u.getUserId()).toList());
    }

    private static List<?> toList(Iterable<?> values) {
        return java.util.stream.StreamSupport.stream(values.spliterator(), false).toList();
    }

    @Test void userBackfillBatchesSparseIdsAndPicksUpChangesBeyondTheCursor() throws Exception {
        db.batchUpdate("INSERT INTO `user`(user_id) VALUES(?)",
                LongStream.rangeClosed(2, 1000).mapToObj(id -> new Object[]{id * 2}).toList());
        var firstPage = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var sizes = new ArrayList<Integer>();
        var indexed = new ArrayList<UserEs>();
        when(users.findAllById(any())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            sizes.add(ids.size());
            if (sizes.size() == 1) {
                firstPage.countDown();
                assertTrue(resume.await(10, SECONDS));
            }
            return List.of();
        });
        when(users.saveAll(any())).thenAnswer(call -> {
            Iterable<UserEs> page = call.getArgument(0);
            page.forEach(indexed::add);
            return List.of();
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var running = pool.submit(index::reconcile);
            assertTrue(firstPage.await(10, SECONDS));
            db.update("UPDATE `user` SET is_delete=1 WHERE user_id IN (4,1004)");
            db.update("UPDATE `user` SET nickname='updated' WHERE user_id=1002");
            db.update("INSERT INTO `user`(user_id) VALUES(2001),(2002)");
            resume.countDown();
            running.get(10, SECONDS);
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
        assertEquals(List.of(500, 500, 1), sizes);
        assertEquals(1001, indexed.size());
        assertEquals(1001, indexed.stream().map(UserEs::getId).distinct().count());
        assertEquals(1002L, indexed.get(500).getId());
        assertEquals("updated", indexed.get(500).getNickname());
        assertTrue(indexed.stream().noneMatch(user -> user.getId() == 1004));
        assertEquals(2002L, indexed.get(1000).getId());
    }

    @Test void partialBackfillResumesAcrossPageBoundaryWithMissingStats() {
        db.update("DELETE FROM video_stats");
        db.update("DELETE FROM user_stats");
        db.batchUpdate("INSERT INTO video(video_id,user_id,status) VALUES(?,1,2)",
                java.util.stream.LongStream.rangeClosed(1001, 1500).mapToObj(id -> new Object[]{id}).toList());
        when(videos.findAllById(List.of(1500L))).thenThrow(new IllegalStateException("offline")).thenReturn(List.of());
        assertThrows(IllegalStateException.class, client::run);
        verifyNoInteractions(connector);
        index.reconcile();
        verify(videos).saveAll(argThat(rows -> {
            var it = rows.iterator();
            var doc = it.next();
            return doc.getId() == 1500 && doc.getViewCount() == 0 && doc.getBulletCount() == 0 && !it.hasNext();
        }));
        verify(users, times(2)).saveAll(argThat(rows -> rows.iterator().next().getFollowers() == 0));
    }

    @Test void replayUsesCurrentJoinedDataEvenForAnOldOrIncompleteEvent() {
        db.update("UPDATE `user` SET nickname='renamed'");
        db.update("UPDATE video SET title='new title'");
        db.update("UPDATE video_stats SET view_count=45");
        client.processBatch(new Message(10, List.of(entry("user", UPDATE, 0), entry("video_stats", UPDATE, 1))));
        verify(users).save(argThat(user -> user.getNickname().equals("renamed") && user.getFollowers() == 12));
        verify(videos).saveAll(argThat(rows -> rows.iterator().next().getNickName().equals("renamed")));
        var doc = ArgumentCaptor.forClass(VideoEs.class);
        verify(videos).save(doc.capture());
        assertEquals("new title", doc.getValue().getTitle());
        assertEquals("renamed", doc.getValue().getNickName());
        assertEquals("cover", doc.getValue().getCoverUrl());
        assertEquals(45, doc.getValue().getViewCount());
        assertEquals(3, doc.getValue().getBulletCount());
        verify(connector).ack(10);
    }

    @Test void withdrawalAndLogicalDeletionRemoveRatherThanRepublishDocuments() {
        db.update("UPDATE video SET status=0");
        db.update("UPDATE `user` SET is_delete=1");
        client.processBatch(new Message(11, List.of(entry("user", UPDATE, 0), entry("video", UPDATE, 0))));
        verify(users).deleteById(1L);
        verify(videos).deleteById(99L);
        verify(users, never()).save(any());
        verify(videos, never()).save(any());
        verify(connector).ack(11);
    }

    @Test void laterFailureReplaysEarlierWritesWithoutDuplicatingCounters() {
        when(videos.save(any())).thenThrow(new IllegalStateException("offline")).thenAnswer(call -> call.getArgument(0));
        var batch = new Message(13, List.of(entry("user_stats", UPDATE, 0), entry("video", UPDATE, 0)));
        assertThrows(IllegalStateException.class, () -> client.processBatch(batch));
        client.processBatch(batch);
        var order = inOrder(users, videos, connector);
        order.verify(users).save(argThat(user -> user.getFollowers() == 12));
        order.verify(videos).save(any());
        order.verify(connector).rollback(13);
        order.verify(users).save(argThat(user -> user.getFollowers() == 12));
        order.verify(videos).save(any());
        order.verify(connector).ack(13);
        verify(connector, times(1)).ack(anyLong());
    }

    @ParameterizedTest
    @CsvSource({"user,INSERT", "user,UPDATE", "user,DELETE", "user_stats,UPDATE",
                "video,INSERT", "video,UPDATE", "video,DELETE", "video_stats,UPDATE"})
    void indexFailuresRollbackAndReplayBeforeAck(String table, EventType type) {
        var failure = new IllegalStateException("offline");
        if (table.startsWith("user")) {
            if (type == DELETE) doThrow(failure).doNothing().when(users).deleteById(1L);
            else when(users.save(any())).thenThrow(failure).thenAnswer(call -> call.getArgument(0));
        } else {
            if (type == DELETE) doThrow(failure).doNothing().when(videos).deleteById(99L);
            else when(videos.save(any())).thenThrow(failure).thenAnswer(call -> call.getArgument(0));
        }
        var message = new Message(12, List.of(entry(table, type, 0)));
        assertSame(failure, assertThrows(IllegalStateException.class, () -> client.processBatch(message)).getCause());
        verify(connector).rollback(12);
        verify(connector, never()).ack(anyLong());
        client.processBatch(message);
        verify(connector).ack(12);
    }
}
