package com.orangecode.tianmu.job;

import com.orangecode.tianmu.utils.BitMapBloomUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class FullSyncVideoToBloom implements CommandLineRunner {
    private static final int PAGE = 500;
    private final JdbcTemplate db;

    @Override
    public void run(String... args) {
        long first = Long.MIN_VALUE;
        long total = 0;
        while (true) {
            var ids = db.queryForList("""
                    SELECT video_id FROM video
                    WHERE is_delete=0 AND video_id>=? ORDER BY video_id LIMIT ?
                    """, Long.class, first, PAGE);
            for (long id : ids) BitMapBloomUtil.add(Long.toString(id));
            total += ids.size();
            if (ids.size() < PAGE || ids.get(PAGE - 1) == Long.MAX_VALUE) break;
            first = ids.get(PAGE - 1) + 1;
        }
        log.info("Video Bloom filter loaded {} IDs", total);
    }
}
