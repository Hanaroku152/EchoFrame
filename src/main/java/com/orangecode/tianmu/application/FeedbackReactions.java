package com.orangecode.tianmu.application;

import com.orangecode.tianmu.common.ErrorCode;
import com.orangecode.tianmu.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

/** Feedback popularity is authoritative, actor-bound and independent of video likes. */
@Service
public class FeedbackReactions {
    private final JdbcTemplate db;
    public FeedbackReactions(JdbcTemplate db){this.db=db;}
    public record State(String source,long itemId,long likes,boolean liked) {}
    private static String table(String source) {
        if ("COMMENT".equals(source)) return "comment";
        if ("DANMAKU".equals(source)) return "bullet";
        throw new BusinessException(ErrorCode.PARAMS_ERROR);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public State set(String source,long item,long actor,boolean liked) {
        if (actor <= 0) throw new BusinessException(ErrorCode.NOT_LOGIN_ERROR);
        if (item <= 0) throw new BusinessException(ErrorCode.PARAMS_ERROR);
        String table = table(source), key = table + "_id";
        // Match deletion's lock order and recheck the item after waiting for the video.
        var videos = db.queryForList("SELECT video_id FROM "+table+" WHERE "+key+"=?", Long.class, item);
        if (videos.isEmpty()) throw new BusinessException(ErrorCode.NOT_FOUND_ERROR);
        long video = videos.get(0);
        if (db.queryForList("SELECT video_id FROM video WHERE video_id=? AND status=2 AND is_delete=0 FOR UPDATE",video).isEmpty()
                || db.queryForList("SELECT "+key+" FROM "+table+" WHERE "+key+"=? AND video_id=? FOR UPDATE",item,video).isEmpty())
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR);
        if(liked)db.update("INSERT INTO feedback_reaction(source,item_id,actor_id) VALUES(?,?,?) ON DUPLICATE KEY UPDATE actor_id=actor_id",source,item,actor);
        else db.update("DELETE FROM feedback_reaction WHERE source=? AND item_id=? AND actor_id=?",source,item,actor);
        return get(source,item,actor);
    }
    @Transactional(readOnly=true)
    public State get(String source,long item,long actor) {
        var states = batch(source, List.of(item), actor);
        if (states.isEmpty()) throw new BusinessException(ErrorCode.NOT_FOUND_ERROR);
        return states.get(0);
    }

    @Transactional(readOnly=true)
    public List<State> batch(String source, List<Long> items, long actor) {
        if (actor <= 0) throw new BusinessException(ErrorCode.NOT_LOGIN_ERROR);
        if (items == null || items.isEmpty() || items.size() > 100 || items.stream().anyMatch(id -> id == null || id <= 0))
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        String table = table(source), key = table + "_id";
        return new NamedParameterJdbcTemplate(db).query("""
                SELECT f.%1$s,COUNT(r.actor_id),MAX(CASE WHEN r.actor_id=:actor THEN 1 ELSE 0 END)
                FROM %2$s f JOIN video v ON v.video_id=f.video_id AND v.status=2 AND v.is_delete=0
                LEFT JOIN feedback_reaction r ON r.source=:source AND r.item_id=f.%1$s
                WHERE f.%1$s IN (:ids) GROUP BY f.%1$s
                """.formatted(key,table), Map.of("actor",actor,"source",source,"ids",items),
                (row,n) -> new State(source,row.getLong(1),row.getLong(2),row.getBoolean(3)));
    }
}
