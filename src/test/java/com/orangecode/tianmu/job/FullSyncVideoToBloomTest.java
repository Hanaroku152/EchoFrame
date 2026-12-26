package com.orangecode.tianmu.job;

import com.orangecode.tianmu.utils.BitMapBloomUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.LongStream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class FullSyncVideoToBloomTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));

    @BeforeEach void setup() {
        db.execute("CREATE TABLE video(video_id BIGINT PRIMARY KEY, is_delete INT DEFAULT 0, status INT DEFAULT 0)");
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void readsOnlyIdsInBoundedPagesIncludingDraftsAndSparseKeys() {
        var sizes = new ArrayList<Integer>();
        var scan = new JdbcTemplate(db.getDataSource()) {
            @Override public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
                var ids = super.queryForList(sql, type, args);
                sizes.add(ids.size());
                return ids;
            }
        };
        var loader = new FullSyncVideoToBloom(scan);
        loader.run();
        assertEquals(List.of(0), sizes);
        sizes.clear();
        var rows = LongStream.rangeClosed(1, 10000).mapToObj(i -> new Object[]{i * 3, i % 3}).toList();
        db.batchUpdate("INSERT INTO video(video_id,status) VALUES(?,?)", rows);
        db.update("INSERT INTO video(video_id,is_delete) VALUES(7,1),(8,1)");
        loader.run();
        assertEquals(21, sizes.size());
        assertTrue(sizes.subList(0, 20).stream().allMatch(size -> size == 500));
        assertEquals(0, sizes.get(20));
        for (var row : rows) assertTrue(BitMapBloomUtil.contains(row[0].toString()));
    }

    @Test void concurrentPublicationAndDeletionDoNotShiftTheCursorOrReplaceLiveWrites() throws Exception {
        db.batchUpdate("INSERT INTO video(video_id) VALUES(?)",
                LongStream.rangeClosed(1, 501).mapToObj(i -> new Object[]{i * 2}).toList());
        var betweenPages = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var scan = new JdbcTemplate(db.getDataSource()) {
            @Override public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
                var ids = super.queryForList(sql, type, args);
                if (ids.size() == 500) {
                    betweenPages.countDown();
                    assertDoesNotThrow(() -> assertTrue(resume.await(10, SECONDS)));
                }
                return ids;
            }
        };
        var pool = Executors.newSingleThreadExecutor();
        try {
            var running = pool.submit(() -> new FullSyncVideoToBloom(scan).run());
            assertTrue(betweenPages.await(10, SECONDS));
            db.update("UPDATE video SET is_delete=1 WHERE video_id IN (2,4)");
            db.update("INSERT INTO video(video_id) VALUES(999),(?)", Long.MAX_VALUE);
            BitMapBloomUtil.add("999");
            assertTrue(BitMapBloomUtil.contains("999"));
            resume.countDown();
            running.get(10, SECONDS);
            for (long id : List.of(999L, 1000L, 1002L, Long.MAX_VALUE))
                assertTrue(BitMapBloomUtil.contains(Long.toString(id)));
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }
}
