package com.tianmu.agent.adapters.storage;

import com.tianmu.agent.core.AgentTypes.AccessScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.util.*;

/** One outstanding wake-up per goal. Database time governs deadlines and retries. */
public final class MysqlCompanionSchedule {
    public record Goal(UUID id,long version,long video,String tenant,String user) {
        public AccessScope owner() { return new AccessScope(tenant,user,Set.of(video)); }
    }
    public record Lease(Goal goal,UUID request,boolean refreshPending) {}
    public enum State { OFF, ACTIVE, PAUSED }
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    public MysqlCompanionSchedule(DataSource data) {
        db = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
    }

    public State state(Goal g) {
        return db.query("""
                SELECT next_due IS NULL FROM agent_companion_timer WHERE goal_id=? AND goal_version=?
                AND tenant_id=? AND owner_user_id=? AND video_id=?
                """, (rs,i) -> rs.getBoolean(1) ? State.PAUSED : State.ACTIVE,
                g.id().toString(),g.version(),g.tenant(),g.user(),g.video()).stream().findFirst().orElse(State.OFF);
    }

    public void set(Goal g,boolean enabled) {
        tx.executeWithoutResult(s -> {
            String id = g.id().toString();
            db.update("""
                    INSERT INTO agent_companion_timer(goal_id,tenant_id,owner_user_id,video_id,goal_version)
                    VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE goal_id=goal_id
                    """,id,g.tenant(),g.user(),g.video(),g.version());
            var versions = db.queryForList("""
                    SELECT goal_version FROM agent_companion_timer WHERE goal_id=? AND tenant_id=? AND owner_user_id=?
                    AND video_id=? FOR UPDATE
                    """,Long.class,id,g.tenant(),g.user(),g.video());
            if (versions.isEmpty() || versions.get(0)>g.version()) throw new ConcurrentModificationException();
            if (enabled && state(g)==State.ACTIVE) return;
            // Resume a committed refresh only for the same revision. Disabling cascades from the timer.
            if (enabled && versions.get(0)!=g.version())
                db.update("DELETE FROM agent_companion_event WHERE goal_id=?",id);
            if (enabled) db.update("UPDATE agent_companion_timer SET goal_version=?,failures=0,next_due=UTC_TIMESTAMP(6) WHERE goal_id=?",g.version(),id);
            else db.update("DELETE FROM agent_companion_timer WHERE goal_id=?",id);
        });
    }

    /** Preserve auto-check preference across an objective edit while fencing any in-flight lease on the old version. */
    public void preservePreference(Goal previous, long nextVersion) {
        if (nextVersion <= previous.version()) throw new IllegalArgumentException("Version must advance");
        tx.executeWithoutResult(s -> {
            String id = previous.id().toString();
            var rows = db.query("""
                    SELECT goal_version, next_due IS NOT NULL FROM agent_companion_timer
                    WHERE goal_id=? AND tenant_id=? AND owner_user_id=? AND video_id=? FOR UPDATE
                    """, (rs, i) -> new long[]{rs.getLong(1), rs.getBoolean(2) ? 1L : 0L},
                    id, previous.tenant(), previous.user(), previous.video());
            if (rows.isEmpty()) return;
            long currentVersion = rows.get(0)[0];
            if (currentVersion != previous.version()) return;
            boolean active = rows.get(0)[1] == 1L;
            db.update("DELETE FROM agent_companion_event WHERE goal_id=?", id);
            if (active) {
                db.update("UPDATE agent_companion_timer SET goal_version=?,next_due=UTC_TIMESTAMP(6) WHERE goal_id=?",
                        nextVersion, id);
            } else {
                db.update("UPDATE agent_companion_timer SET goal_version=? WHERE goal_id=?", nextVersion, id);
            }
        });
    }

    public void enqueue() {
        tx.executeWithoutResult(s -> {
            var due = db.queryForList("""
                    SELECT goal_id FROM agent_companion_timer WHERE next_due<=UTC_TIMESTAMP(6)
                    ORDER BY next_due LIMIT 32 FOR UPDATE SKIP LOCKED
                    """,String.class);
            for (String id : due) {
                db.update("""
                        INSERT INTO agent_companion_event(goal_id,goal_version,available_at)
                        SELECT goal_id,goal_version,UTC_TIMESTAMP(6) FROM agent_companion_timer WHERE goal_id=?
                        ON DUPLICATE KEY UPDATE available_at=agent_companion_event.available_at
                        """,id);
                db.update("UPDATE agent_companion_timer SET next_due=UTC_TIMESTAMP(6)+INTERVAL 15 MINUTE WHERE goal_id=?",id);
            }
        });
    }

    public Optional<Lease> claim() {
        return tx.execute(s -> {
            var jobs = db.query("""
                    SELECT t.goal_id,t.goal_version,t.video_id,t.tenant_id,t.owner_user_id,e.lease_id,e.refresh_pending
                    FROM agent_companion_event e JOIN agent_companion_timer t USING(goal_id,goal_version)
                    WHERE t.next_due IS NOT NULL AND e.available_at<=UTC_TIMESTAMP(6)
                    ORDER BY e.available_at LIMIT 1 FOR UPDATE SKIP LOCKED
                    """, (r,i) -> new Lease(new Goal(UUID.fromString(r.getString(1)),r.getLong(2),r.getLong(3),
                    r.getString(4),r.getString(5)),r.getString(6)==null ? null : UUID.fromString(r.getString(6)),r.getBoolean(7)));
            if (jobs.isEmpty()) return Optional.empty();
            var previous = jobs.get(0);
            if (previous.request()!=null && failure(previous.goal())) return Optional.empty();
            var lease = new Lease(previous.goal(),UUID.randomUUID(),previous.refreshPending());
            db.update("UPDATE agent_companion_event SET lease_id=?,available_at=UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE WHERE goal_id=?",
                    lease.request().toString(),lease.goal().id().toString());
            return Optional.of(lease);
        });
    }

    public void renew(Lease job) {
        if (db.update("""
                UPDATE agent_companion_event e JOIN agent_companion_timer t USING(goal_id,goal_version)
                SET e.available_at=UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE
                WHERE e.goal_id=? AND e.goal_version=? AND e.lease_id=? AND e.available_at>UTC_TIMESTAMP(6)
                AND t.next_due IS NOT NULL
                """,job.goal().id().toString(),job.goal().version(),job.request().toString())!=1)
            throw new ConcurrentModificationException("Lost companion lease");
    }

    // Joins the scan commit. A later retry must not classify another batch.
    public void requireRefresh(Lease job) {
        if (db.update("""
                UPDATE agent_companion_event SET refresh_pending=TRUE
                WHERE goal_id=? AND goal_version=? AND lease_id=? AND available_at>UTC_TIMESTAMP(6)
                """,job.goal().id().toString(),job.goal().version(),job.request().toString())!=1)
            throw new ConcurrentModificationException("Lost companion lease");
    }

    public void complete(Lease job) {
        tx.executeWithoutResult(s -> {
            renew(job);
            db.update("DELETE FROM agent_companion_event WHERE goal_id=?",job.goal().id().toString());
            db.update("UPDATE agent_companion_timer SET failures=0 WHERE goal_id=?",job.goal().id().toString());
        });
    }

    public void retry(Lease job, boolean busy) {
        tx.executeWithoutResult(s -> {
            renew(job);
            if (!busy && failure(job.goal())) return;
            db.update("UPDATE agent_companion_event SET lease_id=NULL,available_at=UTC_TIMESTAMP(6)+INTERVAL 1 MINUTE WHERE goal_id=?",
                    job.goal().id().toString());
        });
    }

    private boolean failure(Goal g) {
        String id = g.id().toString();
        db.update("UPDATE agent_companion_timer SET failures=failures+1 WHERE goal_id=?",id);
        if (db.update("UPDATE agent_companion_timer SET next_due=NULL WHERE goal_id=? AND failures>=4",id)==0) return false;
        db.update("UPDATE agent_companion_event SET lease_id=NULL,available_at=UTC_TIMESTAMP(6) WHERE goal_id=?",id);
        return true;
    }
}
