package com.tianmu.agent.adapters.storage;

import com.tianmu.agent.adapters.storage.MysqlCompanionSchedule.Goal;
import com.tianmu.agent.core.FeedbackAnalysis.Source;
import com.tianmu.agent.feedback.CompanionReminder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.*;
import java.util.*;

public final class MysqlCompanionInbox {
    public enum Response { OPEN, DONE, INACCURATE, MUTED }
    public record Item(String title, int comments, int danmaku, boolean verifyOnly, Response response, long unread, String note) {}
    public record Delivery(UUID finding, long sequence, Instant at) {
        public String cursor() { return at + "|" + finding + "|" + sequence; }
    }
    public record Page(List<Delivery> deliveries, String before) {}

    public boolean delivered(UUID finding,long sequence) {
        return db.queryForObject("SELECT COUNT(*) FROM agent_companion_delivery"+SCOPE+
                "AND finding_id=? AND sequence_no=? AND state IN ('READ','UNREAD') AND sent_at IS NOT NULL",
                Integer.class,scope[0],scope[1],scope[2],scope[3],finding.toString(),sequence)>0;
    }

    public Page deliveries(String before) {
        var args = new ArrayList<>(Arrays.asList(scope));
        String filter = "";
        if (before!=null && !before.isEmpty()) {
            try {
                var parts = before.split("[|]",-1);
                if (parts.length!=3) throw new IllegalArgumentException();
                args.add(LocalDateTime.ofInstant(Instant.parse(parts[0]),ZoneOffset.UTC));
                args.add(UUID.fromString(parts[1]).toString());
                args.add(Long.parseLong(parts[2]));
                filter = " AND (sent_at,finding_id,sequence_no)<(?,?,?)";
            } catch (DateTimeException | IllegalArgumentException invalid) {
                throw new com.tianmu.agent.core.AgentException("INVALID_REQUEST","Invalid delivery cursor");
            }
        }
        var rows = db.query("SELECT finding_id,sequence_no,sent_at FROM agent_companion_delivery"+SCOPE+
                "AND state IN ('READ','UNREAD') AND sent_at IS NOT NULL"+filter+
                " ORDER BY sent_at DESC,finding_id DESC,sequence_no DESC LIMIT 51",
                (r,i) -> new Delivery(UUID.fromString(r.getString(1)),r.getLong(2),
                        r.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC)),args.toArray());
        return rows.size()>50 ? new Page(rows.subList(0,50),rows.get(49).cursor()) : new Page(rows,"");
    }

    private record Link(UUID finding, String fingerprint, String signal, String viewer) {}
    private record Last(long seq, int comments, int danmaku, Instant sent, String state) {}
    private static final String SCOPE = " WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND goal_version=? ";
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Goal goal;
    private final MysqlCompanionChecks.Reader reader;
    private final Clock clock;
    private final Object[] scope;

    public MysqlCompanionInbox(DataSource data, Goal goal, MysqlCompanionChecks.Reader reader, Clock clock) {
        db = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        this.goal = goal;
        this.reader = reader;
        this.clock = clock;
        scope = new Object[]{goal.tenant(),goal.user(),goal.id().toString(),historyVersion(db,goal)};
    }

    // Reuse the last legacy partition. New watches always start in partition 1, regardless of grant revision.
    static long historyVersion(JdbcTemplate db,Goal goal) {
        long version = db.queryForObject("""
                SELECT COALESCE(MAX(goal_version),1) FROM agent_companion_todo
                WHERE tenant_id=? AND owner_user_id=? AND goal_id=?
                """,Long.class,goal.tenant(),goal.user(),goal.id().toString());
        if (version>goal.version()) throw new ConcurrentModificationException("Stale goal");
        return version;
    }

    private Object[] key(UUID finding) {
        return new Object[]{scope[0],scope[1],scope[2],scope[3],finding.toString()};
    }

    private static final class Votes {
        final Set<String> comments = new HashSet<>(), danmaku = new HashSet<>();
        final Set<String> strongComments = new HashSet<>(), strongDanmaku = new HashSet<>();
        boolean error;
    }

    // The two sources use unrelated viewer pseudonyms. Never combine their counts.
    private Map<Long,Link> links(Source source) {
        Map<Long,Link> links = new HashMap<>();
        db.query("""
                SELECT feedback_id,finding_id,fingerprint,signal_kind,viewer_hash FROM agent_companion_evidence
                WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND video_id=? AND source=?
                AND finding_id IS NOT NULL AND signal_kind IS NOT NULL
                """, r -> { links.put(r.getLong(1),new Link(UUID.fromString(r.getString(2)),r.getString(3),r.getString(4),r.getString(5))); },
                scope[0],scope[1],scope[2],goal.video(),source.name());
        return links;
    }

    private int collect(Source source,Map<Long,Link> links,Map<UUID,Votes> votes,long start) {
        if (links.isEmpty()) return 0;
        Set<String> audience = new HashSet<>();
        long cursor = 0;
        while (true) {
            if (System.nanoTime()-start > Duration.ofSeconds(15).toNanos())
                throw new IllegalStateException("Inbox verification timed out");
            var rows = reader.page(source,cursor);
            for (var row : rows) {
                if (row.id()<=cursor) throw new IllegalArgumentException("Unordered feedback");
                cursor = row.id();
                if (!CompanionReminder.substantive(row.text())) continue;
                audience.add(row.viewer());
                Link link = links.get(cursor);
                if (link==null || !row.matches(link.fingerprint(),link.viewer())) continue;
                var v = votes.computeIfAbsent(link.finding(), ignored -> new Votes());
                (source==Source.COMMENT ? v.comments : v.danmaku).add(row.viewer());
                v.error |= "CODE_ERROR".equals(link.signal());
                if ("NORMAL".equals(link.signal()) || "CODE_ERROR".equals(link.signal()))
                    (source==Source.COMMENT ? v.strongComments : v.strongDanmaku).add(row.viewer());
            }
            if (rows.size()<100) return audience.size();
        }
    }

    private boolean lock() {
        return !db.queryForList("SELECT goal_id FROM agent_companion_scan WHERE tenant_id=? AND owner_user_id=? AND goal_id=? FOR UPDATE",
                String.class,scope[0],scope[1],scope[2]).isEmpty();
    }

    public Map<UUID,Item> refresh() {
        reader.verify();
        var commentLinks = links(Source.COMMENT);
        var danmakuLinks = links(Source.DANMAKU);
        Map<UUID,Votes> votes = new HashMap<>();
        long start = System.nanoTime();
        int comments = collect(Source.COMMENT,commentLinks,votes,start);
        int danmaku = collect(Source.DANMAKU,danmakuLinks,votes,start);
        reader.verify();
        return tx.execute(s -> {
            Map<UUID,Item> result = new LinkedHashMap<>();
            if (!lock()) return result;
            if (!commentLinks.equals(links(Source.COMMENT)) || !danmakuLinks.equals(links(Source.DANMAKU)))
                throw new ConcurrentModificationException("Evidence changed during inbox refresh");
            Map<UUID,Response> responses = new HashMap<>();
            Map<UUID,String> notes = new HashMap<>();
            db.query("SELECT finding_id,response,change_note FROM agent_companion_todo"+SCOPE,
                    r -> {
                        UUID id = UUID.fromString(r.getString(1));
                        responses.put(id,Response.valueOf(r.getString(2)));
                        notes.put(id,r.getString(3));
                    },scope);
            Map<UUID,String> titles = new LinkedHashMap<>();
            db.query("SELECT finding_id,title FROM agent_companion_finding WHERE tenant_id=? AND owner_user_id=? AND goal_id=? ORDER BY created_at DESC,finding_id",
                    r -> { titles.put(UUID.fromString(r.getString(1)),r.getString(2)); },scope[0],scope[1],scope[2]);
            titles.forEach((id,title) -> {
                var v = votes.get(id);
                int c = v==null ? 0 : v.comments.size(), d = v==null ? 0 : v.danmaku.size();
                var fromComments = new CompanionReminder(c,v==null ? 0 : v.strongComments.size(),comments);
                var fromDanmaku = new CompanionReminder(d,v==null ? 0 : v.strongDanmaku.size(),danmaku);
                boolean existing = responses.containsKey(id);
                boolean verify = !fromComments.todo(existing) && !fromDanmaku.todo(existing);
                if (v==null || verify && !v.error) {
                    if (responses.containsKey(id)) cancel(id);
                    if (responses.get(id)==Response.DONE && notes.get(id)!=null)
                        result.put(id,new Item(title,c,d,false,Response.DONE,0,notes.get(id)));
                    return;
                }
                if (!responses.containsKey(id))
                    db.update("INSERT INTO agent_companion_todo(tenant_id,owner_user_id,goal_id,goal_version,finding_id) VALUES(?,?,?,?,?)",key(id));
                Response response = responses.getOrDefault(id,Response.OPEN);
                long unread = 0;
                if (response!=Response.OPEN || !(fromComments.qualifies() || fromDanmaku.qualifies())) cancel(id);
                else unread = deliver(id,fromComments,fromDanmaku);
                result.put(id,new Item(title,c,d,verify,response,unread,notes.get(id)));
            });
            reader.verify();
            return result;
        });
    }

    private void cancel(UUID id) {
        db.update("UPDATE agent_companion_delivery SET state='CANCELLED'"+SCOPE+
                "AND finding_id=? AND state IN ('DEFERRED','UNREAD')",key(id));
    }

    private long deliver(UUID id,CompanionReminder comments,CompanionReminder danmaku) {
        var history = db.query("SELECT sequence_no,comments,danmaku,sent_at,state FROM agent_companion_delivery"+
                SCOPE+"AND finding_id=? ORDER BY sequence_no DESC",
                (r,i) -> new Last(r.getLong(1),r.getInt(2),r.getInt(3),r.getObject(4,LocalDateTime.class)==null ?
                        null : r.getObject(4,LocalDateTime.class).toInstant(ZoneOffset.UTC),r.getString(5)),key(id));
        Last latest = history.isEmpty() ? null : history.get(0);
        Last prior = history.stream().filter(h -> h.sent()!=null).findFirst().orElse(null);
        if (prior==null && (long)scope[3]>1) {
            // Keep the reminder threshold across pauses without accepting old acknowledgement IDs.
            prior = db.query("""
                    SELECT comments,danmaku,sent_at FROM agent_companion_delivery
                    WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND goal_version<? AND finding_id=?
                    AND sent_at IS NOT NULL ORDER BY goal_version DESC,sequence_no DESC LIMIT 1
                    """,(r,i) -> new Last(0,r.getInt(1),r.getInt(2),r.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC),"READ"),
                    key(id)).stream().findFirst().orElse(null);
        }
        boolean waiting = latest!=null && latest.state().equals("DEFERRED");
        if (prior!=null && !(comments.grew(prior.comments()) || danmaku.grew(prior.danmaku()))) {
            if (waiting) db.update("UPDATE agent_companion_delivery SET state='CANCELLED'"+SCOPE+
                    "AND finding_id=? AND state='DEFERRED'",key(id));
            return prior.state().equals("UNREAD") ? prior.seq() : 0;
        }
        Instant now = clock.instant();
        boolean defer = CompanionReminder.defer(now,prior==null ? null : prior.sent());
        long unread = prior!=null && prior.state().equals("UNREAD") ? prior.seq() : 0;
        if (waiting && defer) return unread;
        long seq = latest==null ? 1 : latest.seq()+1;
        if (!defer) cancel(id);
        db.update("""
                INSERT INTO agent_companion_delivery(tenant_id,owner_user_id,goal_id,goal_version,finding_id,
                    sequence_no,comments,danmaku,state,sent_at) VALUES(?,?,?,?,?,?,?,?,?,?)
                """,scope[0],scope[1],scope[2],scope[3],id.toString(),seq,comments.strong(),danmaku.strong(),defer?"DEFERRED":"UNREAD",
                defer?null:LocalDateTime.ofInstant(now,ZoneOffset.UTC));
        return defer ? unread : seq;
    }

    public void note(UUID id,String text) {
        if (text==null || text.isBlank() || text.length()>500)
            throw new com.tianmu.agent.core.AgentException("INVALID_REQUEST","修改项须为 1 至 500 字");
        tx.executeWithoutResult(s -> {
            if (!lock()) throw new ConcurrentModificationException();
            reader.verify();
            if (db.update("UPDATE agent_companion_todo SET response='DONE',change_no=change_no+1,change_note=?"+SCOPE+
                    "AND finding_id=? AND response='OPEN'",text.strip(),scope[0],scope[1],scope[2],scope[3],id.toString())!=1)
                throw new ConcurrentModificationException("Refresh finding");
            cancel(id);
        });
    }

    public void respond(UUID id,Response response,long seen) {
        tx.executeWithoutResult(s -> {
            if (!lock()) throw new ConcurrentModificationException();
            reader.verify();
            if (response!=null) {
                db.update("UPDATE agent_companion_todo SET response=?"+SCOPE+"AND finding_id=?",
                        response.name(),scope[0],scope[1],scope[2],scope[3],id.toString());
                if (response!=Response.OPEN) cancel(id);
                if (response!=Response.DONE)
                    db.update("UPDATE agent_companion_followup SET state='CHANGED'"+SCOPE+"AND finding_id=?",
                            key(id));
            } else {
                db.update("UPDATE agent_companion_delivery SET state='READ'"+SCOPE+
                        "AND finding_id=? AND sequence_no=? AND state='UNREAD'",
                        scope[0],scope[1],scope[2],scope[3],id.toString(),seen);
            }
        });
    }
}
