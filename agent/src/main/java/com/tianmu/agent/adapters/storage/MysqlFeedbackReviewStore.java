package com.tianmu.agent.adapters.storage;

import com.tianmu.agent.feedback.FeedbackReview.*;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@DependsOn("agentMigrations")
@ConditionalOnProperty(name="agent.storage.mode", havingValue="mysql")
public final class MysqlFeedbackReviewStore implements Store {
    private final JdbcTemplate db;
    public MysqlFeedbackReviewStore(DataSource source) { db = new JdbcTemplate(source); }

    public Map<String, Mark> load(Key key) {
        var marks = new HashMap<String, Mark>();
        db.query("""
                SELECT entry_id, mark FROM agent_feedback_review
                WHERE tenant_id=? AND owner_user_id=? AND run_id=? AND artifact_id=?
                """, rs -> { marks.put(rs.getString(1), Mark.valueOf(rs.getString(2))); },
                key.tenant(), key.user(), key.run().toString(), key.artifact());
        return marks;
    }

    public void save(Key key, String entry, Mark mark) {
        db.update("""
                INSERT INTO agent_feedback_review (tenant_id,owner_user_id,run_id,artifact_id,entry_id,mark)
                VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE mark=?
                """, key.tenant(), key.user(), key.run().toString(), key.artifact(), entry, mark.name(), mark.name());
    }
}
