package com.orangecode.tianmu.client;

import com.orangecode.tianmu.esdao.UserEsDao;
import com.orangecode.tianmu.esdao.VideoEsDao;
import com.orangecode.tianmu.model.es.UserEs;
import com.orangecode.tianmu.model.es.VideoEs;
import lombok.RequiredArgsConstructor;
import org.springframework.data.repository.CrudRepository;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Function;

@Component
@RequiredArgsConstructor
class SearchIndexSync {
    private final JdbcTemplate db;
    private final UserEsDao users;
    private final VideoEsDao videos;

    private static final String USERS = """
            SELECT u.user_id AS id, u.nickname, u.avatar, u.description,
                   COALESCE(s.followers,0) AS followers, COALESCE(s.video_count,0) AS video_count
            FROM `user` u LEFT JOIN user_stats s ON s.user_id=u.user_id AND s.is_delete=0
            WHERE u.is_delete=0
            """;
    private static final String VIDEOS = """
            SELECT v.video_id AS id, v.title, v.cover_url, v.file_url, v.duration, v.create_time,
                   v.user_id, COALESCE(u.nickname,'') AS nick_name,
                   COALESCE(s.view_count,0) AS view_count, COALESCE(s.bullet_count,0) AS bullet_count
            FROM video v LEFT JOIN video_stats s ON s.video_id=v.video_id AND s.is_delete=0
                         LEFT JOIN `user` u ON u.user_id=v.user_id AND u.is_delete=0
            WHERE v.status=2 AND v.is_delete=0
            """;
    private static final BeanPropertyRowMapper<UserEs> USER = new BeanPropertyRowMapper<>(UserEs.class);
    private static final BeanPropertyRowMapper<VideoEs> VIDEO = new BeanPropertyRowMapper<>(VideoEs.class);
    private static final int PAGE = 500;

    void reconcile() {
        removeInactive("SELECT user_id FROM `user` WHERE is_delete<>0 AND user_id>? ORDER BY user_id LIMIT ?", users);
        removeInactive("SELECT video_id FROM video WHERE (is_delete<>0 OR status<>2) AND video_id>? ORDER BY video_id LIMIT ?", videos);
        long cursor = -1;
        while (true) {
            var page = db.query(USERS + " AND u.user_id>? ORDER BY u.user_id LIMIT ?", USER, cursor, PAGE);
            saveChanges(page, UserEs::getId, users);
            if (page.size() < PAGE) break;
            cursor = page.get(page.size() - 1).getId();
        }
        reconcileVideos(null);
    }

    private void removeInactive(String query, CrudRepository<?, Long> index) {
        long cursor = -1;
        while (true) {
            var ids = db.queryForList(query, Long.class, cursor, PAGE);
            if (!ids.isEmpty()) index.deleteAllById(ids);
            if (ids.size() < PAGE) return;
            cursor = ids.get(ids.size() - 1);
        }
    }

    private void reconcileVideos(Long owner) {
        long cursor = -1;
        while (true) {
            var page = owner == null
                    ? db.query(VIDEOS + " AND v.video_id>? ORDER BY v.video_id LIMIT ?", VIDEO, cursor, PAGE)
                    : db.query(VIDEOS + " AND v.user_id=? AND v.video_id>? ORDER BY v.video_id LIMIT ?", VIDEO, owner, cursor, PAGE);
            saveChanges(page, VideoEs::getId, videos);
            if (page.size() < PAGE) break;
            cursor = page.get(page.size() - 1).getId();
        }
    }

    // Compare each page so interrupted backfills resume without rewriting healthy documents.
    private static <T> void saveChanges(List<T> page, Function<T, Long> id, CrudRepository<T, Long> index) {
        if (page.isEmpty()) return;
        var changed = new LinkedHashMap<Long, T>();
        for (T row : page) changed.put(id.apply(row), row);
        for (T stored : index.findAllById(List.copyOf(changed.keySet()))) {
            changed.remove(id.apply(stored), stored);
        }
        if (!changed.isEmpty()) index.saveAll(changed.values());
    }

    void user(long id, boolean deleted, boolean authorChanged) {
        var rows = deleted ? List.<UserEs>of() : db.query(USERS + " AND u.user_id=?", USER, id);
        if (rows.isEmpty()) users.deleteById(id);
        else users.save(rows.get(0));
        if (authorChanged) reconcileVideos(id);
    }

    void video(long id, boolean deleted) {
        var rows = deleted ? List.<VideoEs>of() : db.query(VIDEOS + " AND v.video_id=?", VIDEO, id);
        if (rows.isEmpty()) videos.deleteById(id);
        else videos.save(rows.get(0));
    }
}
