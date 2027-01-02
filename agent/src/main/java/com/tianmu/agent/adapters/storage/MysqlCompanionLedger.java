package com.tianmu.agent.adapters.storage;

import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.core.FeedbackAnalysis.Source;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.tianmu.agent.feedback.CompanionClassifier;
import com.tianmu.agent.runtime.control.CallControl;

import javax.sql.DataSource;
import java.util.*;

/** One authorized goal. The caller supplies a current creator scope and monotonically increasing source revisions. */
public final class MysqlCompanionLedger {
    public record Key(Source source, long video, long feedback, long revision) {
        public Key {
            Objects.requireNonNull(source);
            if (video <= 0 || feedback <= 0 || revision < 0) throw new IllegalArgumentException("Invalid feedback key");
        }
    }

    public record Evidence(Key key, String viewerHash, Long playbackMs) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccessScope owner;
    private final UUID goal;

    public MysqlCompanionLedger(DataSource source, AccessScope owner, UUID goal) {
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.owner = Objects.requireNonNull(owner);
        this.goal = Objects.requireNonNull(goal);
    }

    public void observe(Key key, String viewerHash, Long playbackMs) {
        if (viewerHash == null || !viewerHash.matches("[0-9a-f]{64}") ||
                playbackMs != null && (playbackMs < 0 || key.source() != Source.DANMAKU))
            throw new IllegalArgumentException("Invalid feedback metadata");
        write(key, viewerHash, playbackMs);
    }

    public void delete(Key key) {
        write(key, null, null);
    }

    private void requireVideo(long video) {
        if (!owner.videoIds().contains(video)) throw new SecurityException("Outside creator scope");
    }

    private void write(Key key, String viewerHash, Long playbackMs) {
        requireVideo(key.video());
        // Assign revision last. Equal revisions preserve classification and older replays cannot revive tombstones.
        db.update("""
                INSERT INTO agent_companion_evidence
                (tenant_id,owner_user_id,goal_id,source,video_id,feedback_id,revision,viewer_hash,playback_ms)
                VALUES (?,?,?,?,?,?,?,?,?) AS incoming
                ON DUPLICATE KEY UPDATE
                fingerprint=IF(incoming.revision>agent_companion_evidence.revision,NULL,agent_companion_evidence.fingerprint),
                skip_count=IF(incoming.revision>agent_companion_evidence.revision,0,agent_companion_evidence.skip_count),
                retry_after=IF(incoming.revision>agent_companion_evidence.revision,NULL,agent_companion_evidence.retry_after),
                retry_count=IF(incoming.revision>agent_companion_evidence.revision,0,agent_companion_evidence.retry_count),
                retry_exhausted=IF(incoming.revision>agent_companion_evidence.revision,FALSE,agent_companion_evidence.retry_exhausted),
                batch_id=IF(incoming.revision>agent_companion_evidence.revision,NULL,agent_companion_evidence.batch_id),
                finding_id=IF(incoming.revision>agent_companion_evidence.revision,NULL,agent_companion_evidence.finding_id),
                viewer_hash=IF(incoming.revision>agent_companion_evidence.revision,incoming.viewer_hash,agent_companion_evidence.viewer_hash),
                playback_ms=IF(incoming.revision>agent_companion_evidence.revision,incoming.playback_ms,agent_companion_evidence.playback_ms),
                revision=GREATEST(incoming.revision,agent_companion_evidence.revision)
                """, owner.tenantId(), owner.userId(), goal.toString(), key.source().name(), key.video(),
                key.feedback(), key.revision(), viewerHash, playbackMs);
    }

    public boolean assign(Key key, UUID finding) {
        requireVideo(key.video());
        return db.update("""
                UPDATE agent_companion_evidence SET finding_id=?
                WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND source=? AND video_id=?
                AND feedback_id=? AND revision=? AND viewer_hash IS NOT NULL AND finding_id IS NULL AND batch_id IS NULL
                AND EXISTS (SELECT 1 FROM agent_companion_finding f WHERE f.tenant_id=? AND f.owner_user_id=?
                    AND f.goal_id=? AND f.finding_id=?)
                """, finding.toString(), owner.tenantId(), owner.userId(), goal.toString(), key.source().name(),
                key.video(), key.feedback(), key.revision(), owner.tenantId(), owner.userId(), goal.toString(), finding.toString()) == 1;
    }

    public Map<UUID,String> findings() {
        Map<UUID,String> result = new LinkedHashMap<>();
        db.query("""
                SELECT f.finding_id,f.title FROM agent_companion_finding f
                WHERE f.tenant_id=? AND f.owner_user_id=? AND f.goal_id=? AND EXISTS (
                    SELECT 1 FROM agent_companion_evidence e WHERE e.tenant_id=f.tenant_id
                    AND e.owner_user_id=f.owner_user_id AND e.goal_id=f.goal_id AND e.finding_id=f.finding_id)
                ORDER BY f.created_at DESC,f.finding_id LIMIT ?
                """, rs -> { result.put(UUID.fromString(rs.getString(1)), rs.getString(2)); },
                owner.tenantId(), owner.userId(), goal.toString(), CompanionClassifier.MAX_HISTORY);
        if (!result.isEmpty()) {
            var ids = result.keySet().stream().map(UUID::toString).toList();
            var args = new ArrayList<Object>(List.of(owner.tenantId(), owner.userId(), goal.toString()));
            args.addAll(ids);
            db.queryForList("""
                    SELECT DISTINCT video_id FROM agent_companion_evidence
                    WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND finding_id IN (
                    """ + String.join(",", Collections.nCopies(ids.size(), "?")) + ")", Long.class, args.toArray())
                    .forEach(this::requireVideo);
        }
        return result;
    }

    /** The caller resolves text only for the exact source revision, outside storage. */
    public boolean classify(Map<Key,CompanionClassifier.Item> input, CompanionClassifier.Model model, CallControl control) {
        return classify(input,model,control,Map.of(),() -> {},() -> {});
    }

    boolean classify(Map<Key,CompanionClassifier.Item> input, CompanionClassifier.Model model, CallControl control,
                     Map<Key,String> previous, Runnable recheckPages, Runnable beforeCommit) {
        if (input.isEmpty()) return false;
        if (input.size() > CompanionClassifier.MAX_ITEMS) throw new IllegalArgumentException("Batch too large");
        var rows = new LinkedHashMap<>(input);
        var keys = List.copyOf(rows.keySet());
        List<Long> positions = new ArrayList<>();
        for (Key key : keys) {
            requireVideo(key.video());
            positions.addAll(db.query("""
                    SELECT playback_ms FROM agent_companion_evidence WHERE tenant_id=? AND owner_user_id=? AND goal_id=?
                    AND source=? AND video_id=? AND feedback_id=? AND revision=? AND viewer_hash IS NOT NULL
                    AND finding_id IS NULL AND batch_id <=> ?
                    """, (rs,i) -> rs.getObject(1, Long.class), owner.tenantId(), owner.userId(), goal.toString(),
                    key.source().name(), key.video(), key.feedback(), key.revision(), previous.get(key)));
        }
        if (positions.isEmpty()) return false;
        if (positions.size() != keys.size()) throw new ConcurrentModificationException("Refresh batch");
        var history = findings();
        var batch = UUID.randomUUID();
        var before = control.budget().snapshot();
        String revisions = keys.stream().map(k -> "\"" + k.source().name() + "/" + k.video() + "/" +
                k.feedback() + "/" + k.revision() + "\"").collect(java.util.stream.Collectors.joining(",", "[", "]"));
        db.update("""
                INSERT INTO agent_companion_batch
                (tenant_id,owner_user_id,goal_id,batch_id,model_name,prompt_version,revisions,charged_tokens,estimated,committed)
                VALUES (?,?,?,?,?,?,?,0,true,false)
                """, owner.tenantId(), owner.userId(), goal.toString(), batch.toString(), model.name(),
                CompanionClassifier.VERSION, revisions);
        List<CompanionClassifier.Group> groups;
        try {
            groups = CompanionClassifier.classify(model, List.copyOf(rows.values()), positions, history, control);
        } finally {
            var usage = control.budget().snapshot();
            db.update("""
                    UPDATE agent_companion_batch SET charged_tokens=?,estimated=?
                    WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND batch_id=?
                    """, usage.charged() - before.charged(), usage.reported() == before.reported(),
                    owner.tenantId(), owner.userId(), goal.toString(), batch.toString());
        }
        control.checkpoint();
        recheckPages.run();
        tx.executeWithoutResult(status -> {
            control.checkpoint();
            String[] signals = new String[keys.size()];
            UUID[] links = new UUID[keys.size()];
            for (var group : groups) {
                UUID id = group.prior();
                if (id == null) {
                    id = UUID.randomUUID();
                    db.update("""
                            INSERT INTO agent_companion_finding (tenant_id,owner_user_id,goal_id,finding_id,title)
                            VALUES (?,?,?,?,?)
                            """, owner.tenantId(), owner.userId(), goal.toString(), id.toString(), group.title());
                } else if (db.queryForList("""
                        SELECT feedback_id FROM agent_companion_evidence WHERE tenant_id=? AND owner_user_id=?
                        AND goal_id=? AND finding_id=? LIMIT 1 FOR UPDATE
                        """, Long.class, owner.tenantId(), owner.userId(), goal.toString(), id.toString()).isEmpty()) {
                    throw new ConcurrentModificationException("Finding lost its evidence");
                }
                for (int index : group.ids()) {
                    links[index] = id;
                    signals[index] = group.signal().name();
                }
            }
            for (int i = 0; i < keys.size(); i++) {
                Key key = keys.get(i);
                if (db.update("""
                        UPDATE agent_companion_evidence SET finding_id=?,batch_id=?,signal_kind=?,retry_after=NULL,
                        skip_count=IF(? IS NULL,IF(skip_version <=> ?,skip_count+1,1),0),skip_version=?
                        WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND source=? AND video_id=?
                        AND feedback_id=? AND revision=? AND viewer_hash IS NOT NULL AND finding_id IS NULL AND batch_id <=> ?
                        """, Objects.toString(links[i], null), batch.toString(), signals[i], signals[i],
                        CompanionClassifier.VERSION, CompanionClassifier.VERSION, owner.tenantId(), owner.userId(),
                        goal.toString(), key.source().name(), key.video(), key.feedback(), key.revision(),previous.get(key)) != 1)
                    throw new ConcurrentModificationException("Stale evidence");
            }
            beforeCommit.run();
            db.update("""
                    UPDATE agent_companion_batch SET committed=true WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND batch_id=?
                    """, owner.tenantId(), owner.userId(), goal.toString(), batch.toString());
        });
        return true;
    }

    public boolean detach(Key key, UUID expected) {
        requireVideo(key.video());
        return db.update("""
                UPDATE agent_companion_evidence SET finding_id=NULL,batch_id=NULL
                WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND source=? AND video_id=?
                AND feedback_id=? AND revision=? AND finding_id=?
                """, owner.tenantId(), owner.userId(), goal.toString(), key.source().name(), key.video(),
                key.feedback(), key.revision(), expected.toString()) == 1;
    }

    public List<Evidence> evidence(UUID finding) {
        return db.query("""
                SELECT source,video_id,feedback_id,revision,viewer_hash,playback_ms FROM agent_companion_evidence
                WHERE tenant_id=? AND owner_user_id=? AND goal_id=? AND finding_id=?
                ORDER BY source,video_id,feedback_id
                """, (rs, i) -> {
            long video = rs.getLong("video_id");
            requireVideo(video);
            return new Evidence(new Key(Source.valueOf(rs.getString("source")), video,
                    rs.getLong("feedback_id"), rs.getLong("revision")), rs.getString("viewer_hash"),
                    rs.getObject("playback_ms", Long.class));
        }, owner.tenantId(), owner.userId(), goal.toString(), finding.toString());
    }

    public Map<Source,Integer> viewers(UUID finding) {
        Map<Source,Set<String>> distinct = new EnumMap<>(Source.class);
        for (Evidence e : evidence(finding))
            distinct.computeIfAbsent(e.key().source(), ignored -> new HashSet<>()).add(e.viewerHash());
        Map<Source,Integer> counts = new EnumMap<>(Source.class);
        distinct.forEach((source, viewers) -> counts.put(source, viewers.size()));
        return counts;
    }
}
