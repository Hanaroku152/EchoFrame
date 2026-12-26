package com.orangecode.tianmu.client;

import com.alibaba.otter.canal.client.CanalConnector;
import com.alibaba.otter.canal.protocol.CanalEntry;
import com.alibaba.otter.canal.protocol.Message;
import com.google.protobuf.InvalidProtocolBufferException;
import com.orangecode.tianmu.agentbridge.FeedbackVectorWork;
import com.orangecode.tianmu.constants.VideoConstant;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.alibaba.otter.canal.protocol.CanalEntry.EventType.*;

@Component
@RequiredArgsConstructor
@Slf4j
public class CanalClient implements CommandLineRunner {
    private final CanalConnector connector;
    private final SearchIndexSync index;
    private final StringRedisTemplate redis;
    private final ObjectProvider<FeedbackVectorWork> vectorWork;

    @Value("${canal.filter}")
    private String filter;
    private Thread worker;

    private static final Set<String> TABLES = Set.of("user", "video", "video_stats", "user_stats", "bullet", "comment");

    @Override
    public void run(String... args) {
        // Finish the snapshot before consuming changes, so it cannot overwrite a newer event.
        index.reconcile();
        worker = new Thread(this::process, "canal-sync");
        worker.start();
    }

    @PreDestroy
    void stop() {
        if (worker != null) worker.interrupt();
    }

    private void process() {
        int failures = 0;
        boolean reconnect = false;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (reconnect || !connector.checkValid()) {
                    connector.disconnect();
                    connector.connect();
                    connector.subscribe(filter);
                    connector.rollback();
                    reconnect = false;
                }
                Message message = connector.getWithoutAck(1000);
                if (message.getId() == -1) {
                    Thread.sleep(5000);
                    continue;
                }
                processBatch(message);
                failures = 0;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                reconnect = true;
                failures++;
                int delay = Math.min(60, 1 << Math.min(failures, 6));
                if (failures >= 5) {
                    log.error("Canal 同步连续失败 {} 次，暂停确认，{} 秒后重试", failures, delay, e);
                } else {
                    log.warn("Canal 同步失败，{} 秒后重试", delay, e);
                }
                try {
                    Thread.sleep(delay * 1000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    void processBatch(Message message) {
        long id = message.getId();
        try {
            if (message.getEntries().isEmpty()) {
                throw new IllegalStateException("Canal 批次没有已解码的事件");
            }
            handleMessage(message.getEntries());
            connector.ack(id);
        } catch (RuntimeException failure) {
            try {
                connector.rollback(id);
            } catch (RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw new IllegalStateException("Canal 批次处理失败，等待重放 batchId=" + id, failure);
        }
    }

    private void handleMessage(List<CanalEntry.Entry> entries) {
        var latestStats = new LinkedHashMap<String, List<CanalEntry.Column>>();
        for (var entry : entries) {
            String table = entry.getHeader().getTableName();
            if (entry.getEntryType() != CanalEntry.EntryType.ROWDATA || !TABLES.contains(table)) continue;
            CanalEntry.RowChange change;
            try {
                change = CanalEntry.RowChange.parseFrom(entry.getStoreValue());
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException("解析 binlog 事件失败", e);
            }

            var type = change.getEventType();
            if (table.equals("video") || (table.equals("video_stats") && type != UPDATE)) {
                flushStats(latestStats);
            }
            for (var row : change.getRowDatasList()) {
                if (type != INSERT && type != UPDATE && type != DELETE) {
                    throw new IllegalStateException("未知 Canal 事件类型 " + type);
                }
                boolean deleted = type == DELETE;
                var columns = deleted ? row.getBeforeColumnsList() : row.getAfterColumnsList();
                if (table.equals("user") || table.equals("user_stats")) {
                    boolean user = table.equals("user");
                    boolean authorChanged = user && (type != UPDATE || columns.stream().anyMatch(c ->
                            c.getUpdated() && (c.getName().equals("nickname") || c.getName().equals("is_delete"))));
                    index.user(id(columns, "user_id"), user && deleted, authorChanged);
                    continue;
                }
                long videoId = id(columns, "video_id");
                if (table.equals("video_stats")) {
                    if (type == UPDATE) latestStats.put(entry.getHeader().getSchemaName() + ":" + videoId, columns);
                    else index.video(videoId, false);
                    continue;
                }

                var work = vectorWork.getIfAvailable();
                if (work != null) work.changed(videoId);
                if (table.equals("video")) index.video(videoId, deleted);
            }
        }
        flushStats(latestStats);
    }

    private static long id(List<CanalEntry.Column> columns, String key) {
        return columns.stream().filter(c -> c.getName().equals(key))
                .mapToLong(c -> Long.parseLong(c.getValue())).findFirst().orElseThrow();
    }

    // A concurrent invalidation must not leave a hash containing only counters.
    static final DefaultRedisScript<Long> UPDATE_COUNTS = new DefaultRedisScript<>("""
            if redis.call('HEXISTS', KEYS[1], 'sourceVersion') == 0 then return 0 end
            redis.call('HSET', KEYS[1], unpack(ARGV, 2))
            return redis.call('EXPIRE', KEYS[1], ARGV[1])
            """, Long.class);

    private void flushStats(Map<String, List<CanalEntry.Column>> latestStats) {
        for (var columns : latestStats.values()) {
            long videoId = id(columns, "video_id");
            index.video(videoId, false);
            String key = "videoDetails:" + videoId;
            var args = new ArrayList<String>();
            args.add(Long.toString(TimeUnit.DAYS.toSeconds(VideoConstant.VIDEO_DETAIL_DAYS)));
            for (var column : columns) {
                switch (column.getName()) {
                    case "view_count", "bullet_count", "like_count", "coin_count", "favorite_count", "comment_count" -> {
                        args.add(column.getName().replace("_count", "Count"));
                        args.add(column.getValue());
                    }
                }
            }
            if (args.size() > 1) redis.execute(UPDATE_COUNTS, List.of(key), args.toArray());
        }
        latestStats.clear();
    }
}
