package com.tianmu.agent.adapters.storage;

import com.tianmu.agent.adapters.storage.MysqlCompanionSchedule.Goal;
import com.tianmu.agent.core.AgentException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;

public final class MysqlCompanionActions {
    private final JdbcTemplate db;

    public MysqlCompanionActions(DataSource data) { db = new JdbcTemplate(data); }

    private static AgentException conflict() {
        return new AgentException("IDEMPOTENCY_CONFLICT","请求编号已用于其他操作");
    }

    public void reserve(Goal g,UUID finding,String action,UUID request,Long sequence,UUID session) {
        try {
            db.update("""
                    INSERT INTO agent_companion_action(tenant_id,owner_user_id,request_id,goal_id,finding_id,
                        goal_version,action,reply_sequence,session_id) VALUES(?,?,?,?,?,?,?,?,?)
                    """,g.tenant(),g.user(),request.toString(),g.id().toString(),finding.toString(),
                    g.version(),action,sequence,session.toString());
        } catch (DuplicateKeyException duplicate) {
            if (db.queryForObject("""
                    SELECT COUNT(*) FROM agent_companion_action WHERE tenant_id=? AND owner_user_id=? AND request_id=?
                    AND goal_id=? AND finding_id=? AND goal_version=? AND action=? AND reply_sequence <=> ? AND session_id=?
                    """,Integer.class,g.tenant(),g.user(),request.toString(),g.id().toString(),finding.toString(),
                    g.version(),action,sequence,session.toString())!=1) throw conflict();
        }
    }

    public record Entry(UUID runId,String action,String status,String draftState) {}

    public List<Entry> recent(Goal goal,UUID finding) {
        return db.query("""
                SELECT r.run_id,a.action,r.status,JSON_UNQUOTE(JSON_EXTRACT(d.payload,'$.state')) AS draft_state
                FROM agent_companion_action a
                JOIN agent_run r ON r.tenant_id=a.tenant_id AND r.owner_user_id=a.owner_user_id
                    AND r.run_id=CONVERT(a.run_id USING ascii) AND r.session_id=CONVERT(a.session_id USING ascii)
                JOIN agent_session s ON s.tenant_id=r.tenant_id AND s.owner_user_id=r.owner_user_id AND s.session_id=r.session_id
                LEFT JOIN agent_creator_draft d ON d.run_id=r.run_id
                WHERE a.tenant_id=? AND a.owner_user_id=? AND a.goal_id=? AND a.finding_id=?
                    AND r.data_expires_at>UTC_TIMESTAMP(6) AND s.status='OPEN' AND s.expires_at>UTC_TIMESTAMP(6)
                ORDER BY a.created_at DESC,a.request_id DESC LIMIT 5
                """,(r,i) -> new Entry(UUID.fromString(r.getString("run_id")),r.getString("action"),
                        r.getString("status"),r.getString("draft_state")),
                goal.tenant(),goal.user(),goal.id().toString(),finding.toString());
    }

    public void link(Goal g,UUID request,UUID run) {
        if (db.update("""
                UPDATE agent_companion_action SET run_id=? WHERE tenant_id=? AND owner_user_id=? AND request_id=?
                AND (run_id IS NULL OR run_id=?)
                """,run.toString(),g.tenant(),g.user(),request.toString(),run.toString())!=1) throw conflict();
    }
}
