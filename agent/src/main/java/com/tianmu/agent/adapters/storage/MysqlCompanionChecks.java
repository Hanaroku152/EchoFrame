package com.tianmu.agent.adapters.storage;

import com.tianmu.agent.adapters.storage.MysqlCompanionLedger.Key;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.core.FeedbackAnalysis.Source;
import com.tianmu.agent.feedback.CompanionClassifier;
import com.tianmu.agent.feedback.CompanionReminder;
import com.tianmu.agent.runtime.control.CallControl;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** A bounded pass over one authorized video. Text lives only for this request. */
public final class MysqlCompanionChecks {
    public static final int MAX_ITEM_RETRIES = 3;
    public record Row(long id, String text, String parent, Long playbackMs, String viewer) {
        String fingerprint() { return digest(null); }
        boolean matches(String stored,String oldViewer) {
            return fingerprint().equals(stored) || oldViewer!=null && digest(oldViewer).equals(stored);
        }
        String digest(String legacyViewer) {
            try {
                var digest = MessageDigest.getInstance("SHA-256");
                var fields = new ArrayList<>(List.of(text, Objects.toString(parent,""), Objects.toString(playbackMs,"")));
                if (legacyViewer!=null) fields.add(legacyViewer);
                for (String field : fields) {
                    digest.update((field.length()+":"+field).getBytes(StandardCharsets.UTF_8));
                }
                return HexFormat.of().formatHex(digest.digest());
            } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        }
    }
    public interface Reader {
        void verify();
        List<Row> page(Source source, long after);
        default void fence() {}
        default void complete() {}
        default boolean background() { return false; }
    }
    public static final class Busy extends ConcurrentModificationException {}
    public record Activity(String started, String outcome, int scanned, int pending, String commentThrough, String danmakuThrough) {}
    public record Quote(Source source, String text, Long playbackMs) {}
    public record Detail(List<Quote> quotes, int comments, int danmaku, boolean incomplete) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final String tenant, user, goal;
    private final long video;
    private final MysqlCompanionLedger ledger;
    private final Reader reader;
    private static final String SCOPE = " WHERE tenant_id=? AND owner_user_id=? AND goal_id=? ";

    public MysqlCompanionChecks(DataSource data, AccessScope owner, UUID id, long video, Reader reader) {
        if (!owner.videoIds().contains(video)) throw new SecurityException("Outside creator scope");
        db = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tenant = owner.tenantId();
        user = owner.userId();
        goal = id.toString();
        this.video = video;
        ledger = new MysqlCompanionLedger(data,owner,id);
        this.reader = reader;
    }

    public List<Activity> activity() {
        reader.verify();
        return db.query("SELECT started_at,outcome,scanned,pending,comment_through,danmaku_through FROM agent_companion_check" + SCOPE +
                "ORDER BY started_at DESC LIMIT 10", (r,i) -> new Activity(r.getString(1),r.getString(2),
                r.getInt(3),r.getInt(4),r.getString(5),r.getString(6)),tenant,user,goal);
    }

    public Map<UUID,String> findings() {
        reader.verify();
        return ledger.findings();
    }

    public Detail detail(UUID finding) {
        reader.verify();
        var quotes = new ArrayList<Quote>();
        var viewers = new EnumMap<Source,Set<String>>(Source.class);
        var evidence = ledger.evidence(finding);
        for (var e : evidence.stream().limit(12).toList()) {
            Key key = e.key();
            var rows = reader.page(key.source(),key.feedback()-1);
            if (rows.isEmpty() || rows.get(0).id()!=key.feedback()) {
                invalidate(key);
                continue;
            }
            Row row = rows.get(0);
            if (db.queryForObject("SELECT COUNT(*) FROM agent_companion_evidence"+SCOPE+
                    "AND source=? AND video_id=? AND feedback_id=? AND revision=? AND finding_id=? AND fingerprint IN (?,?)",
                    Integer.class,tenant,user,goal,key.source().name(),video,key.feedback(),key.revision(),
                    finding.toString(),row.fingerprint(),row.digest(e.viewerHash()))!=1) {
                invalidate(key);
                continue;
            }
            quotes.add(new Quote(key.source(),row.text(),row.playbackMs()));
            viewers.computeIfAbsent(key.source(),s -> new HashSet<>()).add(row.viewer());
        }
        reader.verify();
        return new Detail(quotes, viewers.getOrDefault(Source.COMMENT,Set.of()).size(),
                viewers.getOrDefault(Source.DANMAKU,Set.of()).size(),evidence.size()!=quotes.size());
    }

    private void invalidate(Key key) {
        db.update("UPDATE agent_companion_evidence SET finding_id=NULL,batch_id=NULL,viewer_hash=NULL,"+
                "playback_ms=NULL,fingerprint=NULL,revision=revision+1"+SCOPE+
                "AND source=? AND video_id=? AND feedback_id=? AND revision=?",
                tenant,user,goal,key.source().name(),video,key.feedback(),key.revision());
    }

    private void lock(String request) {
        reader.fence();
        if (db.queryForList("SELECT running FROM agent_companion_scan" + SCOPE +
                "AND running=? AND deadline>UTC_TIMESTAMP(6) FOR UPDATE",String.class,tenant,user,goal,request).isEmpty())
            throw new ConcurrentModificationException("Check expired");
    }

    // Both callers hold this lock through admission. Expired scans must not strand a manual-only goal.
    static boolean scanAvailable(JdbcTemplate db,String tenant,String user,String goal) {
        var idle = db.queryForList("SELECT running IS NULL FROM agent_companion_scan"+SCOPE+
                "AND (running IS NULL OR deadline<=UTC_TIMESTAMP(6)) FOR UPDATE",Boolean.class,tenant,user,goal);
        if (idle.isEmpty()) return false;
        if (!idle.get(0)) {
            db.update("UPDATE agent_companion_scan SET running=NULL,deadline=NULL"+SCOPE,tenant,user,goal);
            db.update("UPDATE agent_companion_check SET outcome='FAILED'"+SCOPE+"AND outcome='RUNNING'",tenant,user,goal);
        }
        return true;
    }

    private boolean claim(String request,long version) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            db.update("INSERT INTO agent_companion_scan(tenant_id,owner_user_id,goal_id) VALUES(?,?,?) " +
                    "ON DUPLICATE KEY UPDATE goal_id=goal_id",tenant,user,goal);
            boolean available = scanAvailable(db,tenant,user,goal);
            if (db.queryForObject("SELECT COUNT(*) FROM agent_companion_check"+SCOPE+"AND request_id=?",
                    Integer.class,tenant,user,goal,request)>0) return false;
            if (!available) throw new Busy();
            db.update("UPDATE agent_companion_scan SET running=?,deadline=UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE"+SCOPE,
                    request,tenant,user,goal);
            db.update("INSERT INTO agent_companion_check(tenant_id,owner_user_id,goal_id,request_id,goal_version,started_at,outcome) "+
                    "VALUES(?,?,?,?,?,UTC_TIMESTAMP(6),'RUNNING')",tenant,user,goal,request,version);
            return true;
        }));
    }

    public void run(UUID requestId,long version,CompanionClassifier.Model model,CallControl control) {
        reader.verify();
        String request = requestId.toString();
        if (!claim(request, version)) return;
        try {
            var pending = new LinkedHashMap<Key,CompanionClassifier.Item>();
            var isolated = new LinkedHashMap<Key,CompanionClassifier.Item>();
            var skipped = new LinkedHashMap<Key,CompanionClassifier.Item>();
            var previous = new HashMap<Key,String>();
            var pages = new EnumMap<Source,List<Row>>(Source.class);
            var cursors = new EnumMap<Source,Long>(Source.class);
            int scanned = 0;
            boolean more = false;
            for (Source source : Source.values()) {
                String column = source==Source.COMMENT ? "comment_after" : "danmaku_after";
                long after = db.queryForObject("SELECT "+column+" FROM agent_companion_scan"+SCOPE,Long.class,tenant,user,goal);
                var rows = reader.page(source,after);
                pages.put(source,rows);
                cursors.put(source,after);
                reader.verify();
                more |= Boolean.TRUE.equals(tx.execute(s -> {
                    lock(request);
                    return ingest(request, source, column, after, rows, pending, isolated, skipped, previous);
                }));
                scanned += rows.size();
            }
            String outcome = more ? "MORE" : "DONE";
            int total = pending.size()+isolated.size();
            // Revisit uncertain rows only alongside fresh work, never on an idle or isolation pass.
            int revisit = pending.isEmpty() ? 0 : Math.min(3, skipped.size());
            int freshLimit = CompanionClassifier.MAX_ITEMS - revisit;
            // Retry a rejected batch one item per check, after fresh feedback.
            if (pending.isEmpty() && !isolated.isEmpty()) {
                var first = isolated.entrySet().iterator().next();
                pending.put(first.getKey(),first.getValue());
            }
            if (!pending.isEmpty()) {
                int calls = callsToday(db,tenant,user,goal);
                if (calls>=7) outcome="DEFERRED";
                else if (reader.background() && calls>=6) outcome="AUTO_LIMIT";
                else {
                    var batch = new LinkedHashMap<Key,CompanionClassifier.Item>();
                    // Reserve half for each source, then lend unused slots in page order.
                    for (Source source : Source.values()) {
                        pending.entrySet().stream().filter(e -> e.getKey().source()==source)
                                .limit(freshLimit/2).forEach(e -> batch.put(e.getKey(),e.getValue()));
                    }
                    for (var entry : pending.entrySet()) {
                        if (batch.size()==freshLimit) break;
                        batch.put(entry.getKey(),entry.getValue());
                    }
                    reader.verify();
                    int remaining = total-batch.size();
                    skipped.entrySet().stream().limit(revisit).forEach(e -> batch.put(e.getKey(),e.getValue()));
                    int count = scanned;
                    String result = more || remaining>0 ? "MORE" : "DONE";
                    try {
                        if (!ledger.classify(batch,model,control,previous,() -> {
                            reader.verify();
                            for (Source source : Source.values()) {
                                var ids = batch.keySet().stream().filter(k -> k.source()==source).map(Key::feedback).toList();
                                if (ids.isEmpty()) continue;
                                var current = reader.page(source,cursors.get(source));
                                for (Row row : pages.get(source))
                                    if (ids.contains(row.id()) && !current.contains(row))
                                        throw new ConcurrentModificationException("Feedback changed during inference");
                            }
                        },() -> {
                            // Keep the final authorization check and lease fence inside the commit.
                            reader.verify();
                            finish(request,result,count,remaining);
                        })) throw new ConcurrentModificationException("Batch no longer pending");
                    } catch (CompanionClassifier.InvalidBatch invalid) {
                        reader.verify();
                        tx.executeWithoutResult(status -> {
                            lock(request);
                            if (batch.size() == 1) {
                                Key key = batch.keySet().iterator().next();
                                db.update("UPDATE agent_companion_evidence SET retry_count=retry_count+1,"
                                        + "retry_exhausted=(retry_count>=?),"
                                        + "retry_after=IF(retry_count>=?,NULL,UTC_TIMESTAMP(6)+INTERVAL 24 HOUR)"
                                        + SCOPE + "AND source=? AND video_id=? AND feedback_id=? AND revision=? AND batch_id IS NULL",
                                        MAX_ITEM_RETRIES, MAX_ITEM_RETRIES, tenant, user, goal,
                                        key.source().name(), video, key.feedback(), key.revision());
                            } else {
                                for (Key key : batch.keySet()) {
                                    db.update("UPDATE agent_companion_evidence SET retry_after=UTC_TIMESTAMP(6)"
                                            + SCOPE + "AND source=? AND video_id=? AND feedback_id=? AND revision=? AND batch_id IS NULL",
                                            tenant, user, goal, key.source().name(), video, key.feedback(), key.revision());
                                }
                            }
                        });
                        finish(request, "FORMAT_ERROR", count, remaining);
                        throw invalid;
                    }
                    return;
                }
            }
            reader.verify();
            finish(request,outcome,scanned,total);
        } catch (CompanionClassifier.InvalidBatch invalid) {
            throw invalid;
        } catch (RuntimeException ex) {
            finish(request,"FAILED",0,0);
            throw ex;
        }
    }

    static int callsToday(JdbcTemplate db,String tenant,String user,String goal) {
        return db.queryForObject("SELECT (SELECT COUNT(*) FROM agent_companion_batch"+SCOPE+
                "AND created_at>=UTC_DATE())+(SELECT COUNT(*) FROM agent_companion_followup"+SCOPE+
                "AND started_ms>=TIMESTAMPDIFF(SECOND,'1970-01-01',UTC_DATE())*1000)",
                Integer.class,tenant,user,goal,tenant,user,goal);
    }

    private void finish(String request,String outcome,int scanned,int pending) {
        tx.executeWithoutResult(s -> {
            if (!"FAILED".equals(outcome)) {
                lock(request);
                if (!"FORMAT_ERROR".equals(outcome)) reader.complete();
            }
            if (db.update("UPDATE agent_companion_scan SET running=NULL,deadline=NULL"+SCOPE+"AND running=?",
                    tenant,user,goal,request)==1)
                db.update("UPDATE agent_companion_check SET outcome=?,scanned=?,pending=?"+SCOPE+"AND request_id=?",
                        outcome,scanned,pending,tenant,user,goal,request);
        });
    }

    private record Prior(long revision,String hash,boolean pending,boolean isolated,String viewer,String skippedBatch) {}

    private boolean ingest(String request,Source source,String column,long after,List<Row> rows,Map<Key,CompanionClassifier.Item> pending,
                           Map<Key,CompanionClassifier.Item> isolated, Map<Key,CompanionClassifier.Item> skipped,
                           Map<Key,String> previous) {
        if (rows.size()>100) throw new IllegalArgumentException("Invalid page");
        long end = rows.size()==100 ? rows.get(rows.size()-1).id() : Long.MAX_VALUE;
        Map<Long,Prior> existing = new HashMap<>();
        db.query("SELECT feedback_id,revision,fingerprint,batch_id IS NULL AND finding_id IS NULL "
                + "AND NOT retry_exhausted AND (retry_after IS NULL OR retry_after<=UTC_TIMESTAMP(6)),retry_after IS NOT NULL,viewer_hash,"
                + "IF(finding_id IS NULL AND (skip_count<3 OR NOT(skip_version <=> ?)),batch_id,NULL) FROM agent_companion_evidence"+
                SCOPE+"AND source=? AND video_id=? AND feedback_id>? AND feedback_id<=? FOR UPDATE",
                r -> { existing.put(r.getLong(1),new Prior(r.getLong(2),r.getString(3),r.getBoolean(4),r.getBoolean(5),r.getString(6),r.getString(7))); },
                CompanionClassifier.VERSION,tenant,user,goal,source.name(),video,after,end);
        long last = after;
        boolean backlog = false;
        for (Row row : rows) {
            if (row.id()<=last) throw new IllegalArgumentException("Unordered page");
            last = row.id();
            var prior = existing.remove(last);
            String hash = row.fingerprint();
            boolean changed = prior==null || !row.matches(prior.hash(),prior.viewer());
            long revision = prior==null ? 1 : prior.revision()+(changed?1:0);
            var key = new Key(source,video,last,revision);
            if (changed) ledger.observe(key,row.viewer(),row.playbackMs());
            if (changed || !hash.equals(prior.hash()) || !row.viewer().equals(prior.viewer())) {
                db.update("UPDATE agent_companion_evidence SET fingerprint=?,viewer_hash=?"+SCOPE+
                        "AND source=? AND video_id=? AND feedback_id=?",hash,row.viewer(),tenant,user,goal,source.name(),video,last);
            }
            if (!CompanionReminder.substantive(row.text())) continue;
            if (changed || prior.pending()) {
                var queue = !changed && prior.isolated() ? isolated : pending;
                queue.put(key,new CompanionClassifier.Item(row.text(),row.parent()));
                backlog = true;
            } else if (prior.skippedBatch()!=null) {
                skipped.put(key,new CompanionClassifier.Item(row.text(),row.parent()));
                previous.put(key,prior.skippedBatch());
            }
        }
        for (var absent : existing.entrySet()) {
            if (absent.getValue().hash()!=null)
                ledger.delete(new Key(source,video,absent.getKey(),absent.getValue().revision()+1));
        }
        // Reread pending pages after interruption; restart at zero after a sweep to catch late IDs and edits.
        long cursor = backlog ? after : rows.size()==100 ? last : 0;
        db.update("UPDATE agent_companion_scan SET "+column+"=?"+SCOPE,cursor,tenant,user,goal);
        // Coverage describes what we read, even when pending classification pins the resume cursor.
        String through = source==Source.COMMENT ? "comment_through" : "danmaku_through";
        db.update("UPDATE agent_companion_check SET "+through+"=?"+SCOPE+"AND request_id=?",
                rows.size()==100 ? last : 0,tenant,user,goal,request);
        return rows.size()==100 || cursor!=0;
    }
}
