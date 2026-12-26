package com.orangecode.tianmu.application;

import cn.hutool.core.collection.ListUtil;
import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.*;

public final class CommentThreads {
    public static final int BATCH_SIZE = 500;

    private CommentThreads() {}

    public static List<Long> ids(JdbcTemplate db, long video, List<Long> roots, boolean deleting) {
        var sql = new NamedParameterJdbcTemplate(db);
        var seen = new LinkedHashSet<>(roots);
        // Zero denotes a root's parent, never an edge to a comment with that ID.
        List<Long> level = roots.stream().filter(id -> id != 0).toList();
        // Stay below MySQL's default recursion depth. Continue only from the last level.
        while (!level.isEmpty()) {
            var next = new ArrayList<Long>();
            for (var batch : ListUtil.partition(level, BATCH_SIZE)) {
                sql.query("""
                    WITH RECURSIVE replies(id,depth) AS (
                        SELECT comment_id,1 FROM comment
                        WHERE video_id=:video AND parent_comment_id IN (:parents) AND comment_id<>0
                        UNION ALL
                        SELECT c.comment_id,r.depth+1 FROM replies r JOIN comment c
                          ON c.video_id=:video AND c.parent_comment_id=r.id
                        WHERE r.depth<900 AND c.comment_id<>0
                    %s
                    ) SELECT id,depth FROM replies
                    """.formatted(deleting ? "/*!80019 LIMIT 10001 */" : "") + (deleting ? " LIMIT 10001" : ""), Map.of("video",video,"parents",batch), row -> {
                    long id = row.getLong(1);
                    if (seen.add(id) && row.getInt(2) == 900) next.add(id);
                    checkLimit(deleting, seen.size());
                });
            }
            level = next;
        }
        return new ArrayList<>(seen);
    }

    private static void checkLimit(boolean deleting, int size) {
        if (deleting && size > 10000)
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "回复数量过多，请联系管理员处理");
    }
}
