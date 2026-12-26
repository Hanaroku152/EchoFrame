package com.orangecode.tianmu.client;

import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.orangecode.tianmu.agentbridge.FeedbackVectorWork;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.*;

import static com.alibaba.otter.canal.protocol.CanalEntry.EventType.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CanalStatsBatchTest {
    private final CanalConnector connector = mock(CanalConnector.class);
    private final SearchIndexSync index = mock(SearchIndexSync.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final CanalClient client = new CanalClient(connector, index, redis,
            new DefaultListableBeanFactory().getBeanProvider(FeedbackVectorWork.class));

    @Test void failedStatsFlushDoesNotContinuePastDeletionBarrier() {
        doThrow(new IllegalStateException("index unavailable")).when(index).video(99, false);
        var batch = new Message(1, List.of(entry("video_stats", UPDATE, 2), entry("video", DELETE, 0)));
        assertThrows(IllegalStateException.class, () -> client.processBatch(batch));
        verify(index, never()).video(99, true);
        verify(connector).rollback(1);
        verify(connector, never()).ack(anyLong());
    }

    @Test void statsUseLatestValueButFlushBeforeVideoDelete() {
        client.processBatch(new Message(2, List.of(entry("video_stats", UPDATE, 1),
                entry("video_stats", UPDATE, 2), entry("video", DELETE, 0))));
        var order = inOrder(index, redis, connector);
        order.verify(index).video(99, false);
        order.verify(redis).execute(CanalClient.UPDATE_COUNTS, List.of("videoDetails:99"),
                "259200", "viewCount", "0", "bulletCount", "2");
        verify(redis, never()).opsForHash();
        order.verify(index).video(99, true);
        order.verify(connector).ack(2);
        verify(index, times(1)).video(99, false);
    }

    @Test void cacheFailurePreventsAckAndRetainsOriginalErrorIfRollbackAlsoFails() {
        var unavailable = new IllegalStateException("redis unavailable");
        when(redis.execute(eq(CanalClient.UPDATE_COUNTS), anyList(), any(Object[].class))).thenThrow(unavailable);
        doThrow(new IllegalStateException("lost connection")).when(connector).rollback(3);
        var batch = new Message(3, List.of(entry("video_stats", UPDATE, 2)));
        var error = assertThrows(IllegalStateException.class, () -> client.processBatch(batch));
        assertSame(unavailable, error.getCause());
        assertEquals(1, unavailable.getSuppressed().length);
        verify(connector, never()).ack(anyLong());
    }

    @Test @EnabledIfEnvironmentVariable(named="BUSINESS_IT", matches="true")
    void concurrentStatsAndEvictionNeverExposeOrRecreateACounterOnlyHash() throws Exception {
        var factory = new LettuceConnectionFactory(System.getenv("BUSINESS_REDIS_HOST"),
                Integer.parseInt(System.getenv("BUSINESS_REDIS_PORT")));
        factory.afterPropertiesSet();
        var store = new StringRedisTemplate(factory);
        var pool = Executors.newFixedThreadPool(2);
        String key = "videoDetails:it:" + java.util.UUID.randomUUID();
        var hash = store.<String,String>opsForHash();
        Callable<Long> update = () -> store.execute(CanalClient.UPDATE_COUNTS, List.of(key), "60", "viewCount", "2");
        try {
            hash.putAll(key, java.util.Map.of("sourceVersion","1","title","test","viewCount","1"));
            assertEquals(1L, update.call());
            assertEquals("2", hash.get(key,"viewCount"));
            assertTrue(store.getExpire(key) > 0);
            var start = new CyclicBarrier(3);
            var write = pool.submit(() -> { start.await(5,SECONDS); return update.call(); });
            var evict = pool.submit(() -> { start.await(5,SECONDS); return store.delete(key); });
            start.await(5,SECONDS);
            var snapshot = hash.entries(key);
            assertTrue(snapshot.isEmpty() || "test".equals(snapshot.get("title")));
            write.get(5,SECONDS);
            assertTrue(evict.get(5,SECONDS));
            assertEquals(0L, update.call());
            assertTrue(hash.entries(key).isEmpty());
        } finally {
            pool.shutdownNow();
            try { store.delete(key); } finally { factory.destroy(); }
        }
    }

    @Test void ackFailureRollsBackEvenAfterSuccessfulWrites() {
        doThrow(new IllegalStateException("lost connection")).when(connector).ack(4);
        var batch = new Message(4, List.of(entry("video", UPDATE, 0)));
        assertThrows(IllegalStateException.class, () -> client.processBatch(batch));
        var order = inOrder(index, connector);
        order.verify(index).video(99, false);
        order.verify(connector).ack(4);
        order.verify(connector).rollback(4);
    }

    @Test void undecodedEntriesCannotBeAcknowledgedAsAnEmptyBatch() {
        var raw = new Message(7, true, List.of(entry("video", UPDATE, 0).toByteString()));
        assertThrows(IllegalStateException.class, () -> client.processBatch(raw));
        verify(connector).rollback(7);
        verify(connector, never()).ack(anyLong());
    }

    @Test void consumptionStartsAfterReconciliationAndWaitsForWritesBeforeAck() throws Exception {
        var snapshot = new CountDownLatch(1);
        var finishSnapshot = new CountDownLatch(1);
        var writing = new CountDownLatch(1);
        var finishWrite = new CountDownLatch(1);
        var ack = new CountDownLatch(1);
        doAnswer(call -> { snapshot.countDown(); assertTrue(finishSnapshot.await(5, SECONDS)); return null; })
                .when(index).reconcile();
        doAnswer(call -> { writing.countDown(); assertTrue(finishWrite.await(5, SECONDS)); return null; })
                .when(index).video(99, false);
        when(connector.checkValid()).thenReturn(true);
        when(connector.getWithoutAck(anyInt())).thenReturn(new Message(5, List.of(entry("video", UPDATE, 0))), new Message(-1));
        doAnswer(call -> { ack.countDown(); return null; }).when(connector).ack(5);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var start = executor.submit(() -> client.run());
            assertTrue(snapshot.await(5, SECONDS));
            verifyNoInteractions(connector);
            finishSnapshot.countDown();
            start.get(5, SECONDS);
            assertTrue(writing.await(5, SECONDS));
            verify(connector, never()).ack(anyLong());
            finishWrite.countDown();
            assertTrue(ack.await(5, SECONDS));
        } finally {
            finishSnapshot.countDown();
            finishWrite.countDown();
            executor.shutdownNow();
            client.stop();
        }
    }

    @Test void retriesFailedBatchAfterResubscribingAndResettingTheCursor() throws Exception {
        var complete = new CountDownLatch(1);
        ReflectionTestUtils.setField(client, "filter", "site\\..*");
        when(connector.checkValid()).thenReturn(true);
        var batch = new Message(6, List.of(entry("video", INSERT, 0)));
        when(connector.getWithoutAck(anyInt())).thenReturn(batch, batch, new Message(-1));
        doThrow(new IllegalStateException("index unavailable")).doNothing().when(index).video(99, false);
        doAnswer(call -> { complete.countDown(); return null; }).when(connector).ack(6);
        client.run();
        try {
            assertTrue(complete.await(10, SECONDS));
            var order = inOrder(connector, index);
            order.verify(connector).rollback(6);
            order.verify(connector).connect();
            order.verify(connector).subscribe("site\\..*");
            order.verify(connector).rollback();
            order.verify(index).video(99, false);
            order.verify(connector).ack(6);
            verify(connector, times(1)).ack(anyLong());
        } finally {
            client.stop();
        }
    }

    static CanalEntry.Entry entry(String table, CanalEntry.EventType type, int count) {
        var row = CanalEntry.RowData.newBuilder();
        var columns = table.startsWith("user")
                ? List.of(col("user_id", "1"), col("nickname", "author"))
                : List.of(col("video_id", "99"), col("view_count", "0"), col("bullet_count", Integer.toString(count)));
        if (type == DELETE) row.addAllBeforeColumns(columns);
        else row.addAllAfterColumns(columns);
        return CanalEntry.Entry.newBuilder().setEntryType(CanalEntry.EntryType.ROWDATA)
                .setHeader(CanalEntry.Header.newBuilder().setSchemaName("tianmu").setTableName(table))
                .setStoreValue(CanalEntry.RowChange.newBuilder().setEventType(type).addRowDatas(row).build().toByteString()).build();
    }

    private static CanalEntry.Column col(String name, String value) {
        return CanalEntry.Column.newBuilder().setName(name).setValue(value).setUpdated(true).build();
    }
}
