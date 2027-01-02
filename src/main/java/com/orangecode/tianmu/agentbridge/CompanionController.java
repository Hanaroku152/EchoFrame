package com.orangecode.tianmu.agentbridge;

import com.orangecode.tianmu.application.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.time.*;

@RestController
@ConditionalOnProperty(name={"agent.bridge.enabled","companion.enabled"}, havingValue="true")
public class CompanionController {
    public static final String CURRENT_CONSENT_VERSION = "feedback-deepseek-v1";
    public static final String NATIVE_EXPIRES_AT = "9999-12-31 23:59:59.000000";
    private static final String CONSENT_PROVIDER = "DeepSeek";
    private static final String CONSENT_DATA_USAGE = "读取你所选视频的评论、父评论、弹幕原文片段、弹幕播放位置及关注重点，仅用于归纳观众问题与提醒；不会自动公开回复或发布。";
    public record ConsentStatus(boolean consented, String requiredVersion, String acceptedVersion, String provider, String dataUsage) {}
    public record ConsentAccept(String version) {}
    public record Goal(UUID id, String video, String title, String state, long version, String expiresUtc,String objective) {}
    public record Create(long video, boolean consent,String objective) {
        public Create(long video,boolean consent) { this(video,consent,""); }
    }
    public record Edit(long version,String objective) {}
    private static String checked(String text) {
        if (text==null) return "";
        if (text.length()>500 || text.chars().anyMatch(Character::isISOControl))
            throw new BridgeException("INVALID_OBJECTIVE",400);
        return text.strip();
    }
    public record Change(long version, String state) {}
    public record Page(UUID id, long version, String source, long after) {}
    public record Row(String id, String text, String parent, Long playbackMs, String viewer) {}
    private record Grant(long video, long owner, String state, Double duration) {}
    private final JdbcTemplate db;
    private final CurrentUser user;
    private final BridgeProperties config;
    private final byte[] secret, viewerKey;

    public CompanionController(JdbcTemplate db, CurrentUser user, BridgeProperties config,
                               @Value("${companion.read-token:}") String token,
                               @Value("${companion.viewer-key:}") String viewerKey) {
        if (viewerKey.isBlank() || viewerKey.length()<32 || viewerKey.equals(token))
            throw new IllegalArgumentException("Configure an independent companion viewer key");
        this.viewerKey = viewerKey.getBytes(StandardCharsets.UTF_8);
        if (token.isBlank() || token.length() < 32) throw new IllegalArgumentException("Missing companion read token");
        this.db = db;
        this.user = user;
        this.config = config;
        secret = token.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/creator/companion/consent")
    public ConsentStatus consentStatus() {
        String accepted = acceptedConsentVersion(user.requireUserId());
        return new ConsentStatus(CURRENT_CONSENT_VERSION.equals(accepted), CURRENT_CONSENT_VERSION,
                accepted, CONSENT_PROVIDER, CONSENT_DATA_USAGE);
    }

    @PostMapping("/creator/companion/consent")
    @Transactional
    public ConsentStatus acceptConsent(@RequestBody(required = false) ConsentAccept request) {
        if (request != null && request.version() != null && !request.version().isBlank()
                && !CURRENT_CONSENT_VERSION.equals(request.version().strip()))
            throw new BridgeException("CONSENT_VERSION_MISMATCH", 400);
        long owner = user.requireUserId();
        recordAccountConsent(owner);
        return new ConsentStatus(true, CURRENT_CONSENT_VERSION, CURRENT_CONSENT_VERSION,
                CONSENT_PROVIDER, CONSENT_DATA_USAGE);
    }

    private String acceptedConsentVersion(long owner) {
        var rows = db.queryForList("""
                SELECT consent_version FROM companion_account_consent
                WHERE tenant_id=? AND owner_id=?
                """, String.class, config.tenantId(), owner);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void recordAccountConsent(long owner) {
        db.update("""
                INSERT INTO companion_account_consent(tenant_id,owner_id,consent_version,accepted_at)
                VALUES(?,?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE consent_version=VALUES(consent_version),accepted_at=UTC_TIMESTAMP(6)
                """, config.tenantId(), owner, CURRENT_CONSENT_VERSION);
    }

    @GetMapping("/creator/companion")
    public List<Goal> list() {
        return db.query("""
                SELECT g.goal_id,g.video_id,v.title,g.version,LEAST(g.expires_at,COALESCE(a.expires_at,g.expires_at)),
                    CASE WHEN g.state='REVOKED' OR a.revoked THEN 'REVOKED'
                    WHEN a.grant_id IS NULL OR o.revision<>g.version OR o.state<>g.state OR a.consent_version<>'feedback-deepseek-v1' THEN 'UNAVAILABLE'
                    WHEN LEAST(g.expires_at,a.expires_at)<=UTC_TIMESTAMP(6) THEN 'EXPIRED'
                    WHEN v.video_id IS NULL THEN 'UNAVAILABLE' ELSE g.state END effective,o.objective
                FROM companion_goal g
                LEFT JOIN companion_objective o ON o.watch_id=g.goal_id
                LEFT JOIN companion_grant a ON a.watch_id=o.watch_id AND a.grant_id=o.current_grant_id
                LEFT JOIN video v ON v.video_id=g.video_id AND v.user_id=g.owner_id AND v.is_delete=0
                WHERE g.tenant_id=? AND g.owner_id=? ORDER BY g.created_at DESC
                """, (r,i) -> new Goal(UUID.fromString(r.getString(1)),r.getString(2),r.getString(3),r.getString(6),
                r.getLong(4),r.getString(5),r.getString(7)), config.tenantId(), user.requireUserId());
    }

    @PostMapping("/creator/companion")
    @Transactional
    public UUID create(@RequestBody Create request) {
        return create(UUID.randomUUID(),request);
    }

    @PostMapping("/creator/companion/{id}/create")
    @Transactional
    public UUID create(@PathVariable UUID id,@RequestBody Create request) {
        long owner = user.requireUserId();
        String objective = checked(request.objective());
        if (request.video() <= 0) throw new BridgeException("CONSENT_REQUIRED",400);
        boolean alreadyConsented = CURRENT_CONSENT_VERSION.equals(acceptedConsentVersion(owner));
        if (!alreadyConsented && !request.consent()) throw new BridgeException("CONSENT_REQUIRED",400);
        try {
            if (db.update("""
                    INSERT INTO companion_goal(goal_id,tenant_id,owner_id,video_id,expires_at)
                    SELECT ?,?,user_id,video_id,?
                    FROM video WHERE user_id=? AND video_id=? AND is_delete=0
                    """, id.toString(), config.tenantId(), NATIVE_EXPIRES_AT, owner, request.video()) != 1) throw missing();
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            if (db.queryForList("""
                    SELECT goal_id FROM companion_goal WHERE goal_id=? AND tenant_id=? AND owner_id=? AND video_id=?
                    """,id.toString(),config.tenantId(),owner,request.video()).isEmpty()) throw missing();
            if (!alreadyConsented) recordAccountConsent(owner);
            return id;
        }
        String grant = UUID.randomUUID().toString();
        if (db.update("""
                INSERT INTO companion_grant(watch_id,grant_id,consent_version,expires_at,revoked)
                SELECT goal_id,?,?,expires_at,false
                FROM companion_goal WHERE goal_id=? AND tenant_id=? AND owner_id=?
                """,grant,CURRENT_CONSENT_VERSION,id.toString(),config.tenantId(),owner)!=1) throw missing();
        db.update("""
                INSERT INTO companion_objective(objective_id,watch_id,revision,state,current_grant_id,objective)
                VALUES (?,?,1,'ACTIVE',?,?)
                """,UUID.randomUUID().toString(),id.toString(),grant,objective);
        if (!alreadyConsented) recordAccountConsent(owner);
        return id;
    }

    public record Renewal(long version,boolean renewConsent) {}

    @PostMapping("/creator/companion/{id}/renew")
    @Transactional
    public void renew(@PathVariable UUID id,@RequestBody Renewal request) {
        long owner = user.requireUserId();
        if (!request.renewConsent()) throw new BridgeException("CONSENT_REQUIRED",400);
        String watch = id.toString(), grant = UUID.randomUUID().toString();
        if (db.update("""
                UPDATE companion_goal g JOIN companion_objective o ON o.watch_id=g.goal_id
                JOIN companion_grant a ON a.watch_id=g.goal_id AND a.grant_id=o.current_grant_id
                JOIN video v ON v.video_id=g.video_id AND v.user_id=g.owner_id AND v.is_delete=0
                SET a.revoked=true,a.version=a.version+1,g.version=g.version+1,g.expires_at=?
                WHERE g.goal_id=? AND g.tenant_id=? AND g.owner_id=? AND g.version=? AND o.revision=g.version
                AND g.state IN ('ACTIVE','PAUSED') AND o.state=g.state AND NOT a.revoked
                AND LEAST(g.expires_at,a.expires_at)<=UTC_TIMESTAMP(6)
                """,NATIVE_EXPIRES_AT,watch,config.tenantId(),owner,request.version())==0) throw missing();
        db.update("""
                INSERT INTO companion_grant(watch_id,grant_id,consent_version,expires_at,revoked)
                SELECT goal_id,?,?,expires_at,false FROM companion_goal WHERE goal_id=?
                """,grant,CURRENT_CONSENT_VERSION,watch);
        if (db.update("UPDATE companion_objective SET current_grant_id=?,revision=revision+1 WHERE watch_id=?",
                grant,watch)!=1) throw missing();
        recordAccountConsent(owner);
    }

    @PostMapping("/creator/companion/{id}/objective")
    @Transactional
    public long edit(@PathVariable UUID id,@RequestBody Edit edit) {
        if (edit.objective()==null) throw new BridgeException("INVALID_OBJECTIVE",400);
        if (db.update("""
                UPDATE companion_goal g JOIN companion_objective o ON o.watch_id=g.goal_id
                JOIN companion_grant a ON a.watch_id=g.goal_id AND a.grant_id=o.current_grant_id
                SET o.objective=?,o.revision=o.revision+1,g.version=g.version+1
                WHERE g.goal_id=? AND g.tenant_id=? AND g.owner_id=? AND g.version=? AND o.revision=g.version
                AND g.state IN ('ACTIVE','PAUSED') AND g.state=o.state AND NOT a.revoked
                AND LEAST(g.expires_at,a.expires_at)>UTC_TIMESTAMP(6)
                """,checked(edit.objective()),id.toString(),config.tenantId(),user.requireUserId(),edit.version())==0)
            throw missing();
        return edit.version() + 1;
    }

    @PostMapping("/creator/companion/{id}")
    @Transactional
    public void change(@PathVariable UUID id, @RequestBody Change change) {
        if (!Set.of("ACTIVE","PAUSED","REVOKED").contains(Objects.toString(change.state(),"")))
            throw new BridgeException("INVALID_STATE",400);
        boolean revoke = change.state().equals("REVOKED");
        int updated = db.update("""
                UPDATE companion_goal g
                JOIN companion_objective o ON o.watch_id=g.goal_id
                JOIN companion_grant a ON a.watch_id=o.watch_id AND a.grant_id=o.current_grant_id
                SET g.state=?,g.version=g.version+1,o.state=?,o.revision=o.revision+1,
                    a.revoked=?,a.version=a.version+?
                WHERE g.tenant_id=? AND g.owner_id=? AND g.goal_id=? AND g.version=? AND o.revision=g.version
                AND g.state=o.state AND g.state<>'REVOKED' AND NOT a.revoked AND g.state<>?
                AND (? OR LEAST(g.expires_at,a.expires_at)>UTC_TIMESTAMP(6))
                """,change.state(),revoke ? "ARCHIVED" : change.state(),revoke,revoke ? 1 : 0,
                config.tenantId(),user.requireUserId(),id.toString(),change.version(),change.state(),revoke);
        if (updated==0) throw missing();
    }

    public record Snapshot(UUID objectiveId,String objective,UUID grantId,long grantVersion) {}

    @PostMapping("/internal/agent/companion/snapshot")
    @Transactional
    public ResponseEntity<Snapshot> snapshot(@RequestHeader(value="X-Companion-Token",required=false) String token,
                                              @RequestBody Page page) {
        grant(token,page);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(db.queryForObject("""
                SELECT o.objective_id,o.objective,a.grant_id,a.version FROM companion_objective o
                JOIN companion_grant a ON a.watch_id=o.watch_id AND a.grant_id=o.current_grant_id
                WHERE o.watch_id=? AND o.revision=? FOR SHARE
                """,(r,i)->new Snapshot(UUID.fromString(r.getString(1)),r.getString(2),
                UUID.fromString(r.getString(3)),r.getLong(4)),page.id().toString(),page.version()));
    }

    @PostMapping("/internal/agent/companion/page")
    @Transactional
    public ResponseEntity<List<Row>> page(@RequestHeader(value="X-Companion-Token",required=false) String token,
                                          @RequestBody Page page) throws GeneralSecurityException {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(rows(page,grant(token,page),null,null));
    }

    public record Window(UUID id,long version,String source,long offsetMs,int hours) {}
    public record Sample(String video,long publishedMs,long expiresMs,List<Row> rows) {}

    @PostMapping("/internal/agent/companion/window")
    @Transactional
    public ResponseEntity<Sample> window(@RequestHeader(value="X-Companion-Token",required=false) String token,
                                         @RequestBody Window window) throws GeneralSecurityException {
        var page = new Page(window.id(),window.version(),window.source(),0);
        var grant = grant(token,page);
        if (window.hours()<0 || window.hours()>168 || window.offsetMs()<0 || window.offsetMs()>Duration.ofDays(30).toMillis())
            throw new BridgeException("INVALID_WINDOW",400);
        var dates = db.query("""
                SELECT v.create_time,LEAST(g.expires_at,a.expires_at) FROM video v JOIN companion_goal g ON v.video_id=g.video_id
                JOIN companion_objective o ON o.watch_id=g.goal_id
                JOIN companion_grant a ON a.watch_id=o.watch_id AND a.grant_id=o.current_grant_id
                WHERE v.video_id=? AND v.status=2 AND g.goal_id=? AND g.tenant_id=?
                """,(r,i) -> {
            var zone = storageZone(r.getMetaData().getColumnTypeName(1));
            return new long[]{r.getTimestamp(1,Calendar.getInstance(TimeZone.getTimeZone(zone))).getTime(),
                    r.getTimestamp(2,Calendar.getInstance(TimeZone.getTimeZone("UTC"))).getTime()};
        },grant.video(),window.id().toString(),config.tenantId());
        if (dates.size()!=1) throw missing();
        long published = dates.get(0)[0];
        var start = Instant.ofEpochMilli(published+window.offsetMs());
        var end = start.plus(Duration.ofHours(window.hours()));
        var data = window.hours()==0 ? List.<Row>of() : rows(page,grant,start,end);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                new Sample(Long.toString(grant.video()),published,dates.get(0)[1],data));
    }

    private ZoneId storageZone(String type) {
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "timestamp" -> ZoneOffset.UTC;
            case "datetime" -> ZoneId.of(config.datetimeStorageZone());
            default -> throw new BridgeException("UNSUPPORTED_TIME_COLUMN",503);
        };
    }

    private Grant grant(String token,Page page) {
        if (token == null || !MessageDigest.isEqual(secret,token.getBytes(StandardCharsets.UTF_8)))
            throw new BridgeException("UNAUTHORIZED",401);
        boolean comment = "COMMENT".equals(page.source());
        if ((!comment && !"DANMAKU".equals(page.source())) || page.after()<0 || page.id()==null)
            throw new BridgeException("INVALID_PAGE",400);
        var videos = db.query("""
                SELECT g.video_id,g.owner_id,u.state,v.duration FROM companion_goal g
                JOIN companion_objective o ON o.watch_id=g.goal_id AND o.revision=g.version AND o.state='ACTIVE'
                JOIN companion_grant a ON a.watch_id=o.watch_id AND a.grant_id=o.current_grant_id
                    AND NOT a.revoked AND a.expires_at>UTC_TIMESTAMP(6) AND a.consent_version='feedback-deepseek-v1'
                JOIN video v ON v.video_id=g.video_id AND v.user_id=g.owner_id AND v.is_delete=0
                JOIN user u ON u.user_id=g.owner_id AND u.is_delete=0
                WHERE g.tenant_id=? AND g.goal_id=? AND g.version=? AND g.state='ACTIVE'
                AND g.expires_at>UTC_TIMESTAMP(6) FOR SHARE
                """, (r,i) -> new Grant(r.getLong(1),r.getLong(2),r.getString(3),r.getObject(4,Double.class)),
                config.tenantId(),page.id().toString(),page.version());
        if (videos.size()!=1 || !config.activeUserStates().contains(videos.get(0).state())) throw missing();
        return videos.get(0);
    }

    private List<Row> rows(Page page,Grant grant,Instant start,Instant end) throws GeneralSecurityException {
        boolean comment = "COMMENT".equals(page.source());
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(viewerKey,"HmacSHA256"));
        String sql = comment ? """
                SELECT c.comment_id,c.content,p.content,NULL,c.user_id FROM comment c
                LEFT JOIN comment p ON p.video_id=c.video_id AND p.comment_id=c.parent_comment_id
                WHERE c.video_id=? AND c.comment_id>? AND c.user_id>0 AND c.user_id<>?
                """ : """
                SELECT bullet_id,content,NULL,ROUND(playback_time*1000),user_id FROM bullet
                WHERE video_id=? AND bullet_id>? AND user_id>0 AND user_id<>?
                """;
        var args = new ArrayList<Object>(List.of(grant.video(),page.after(),grant.owner()));
        if (start!=null) {
            var type = db.queryForObject("SELECT DATA_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME='create_time'",
                    String.class,comment?"comment":"bullet");
            var zone = storageZone(type);
            String column = comment ? "c.create_time" : "create_time";
            sql += " AND "+column+">=? AND "+column+"<?";
            args.add(LocalDateTime.ofInstant(start,zone).toString().replace('T',' '));
            args.add(LocalDateTime.ofInstant(end,zone).toString().replace('T',' '));
        }
        sql += comment ? " ORDER BY c.comment_id" : " ORDER BY bullet_id";
        sql += start==null ? " LIMIT 100" : " LIMIT 201";
        return db.query(sql, (r,i) -> {
            String identity = page.id()+"/"+page.source()+"/"+r.getString(5);
            String hash = HexFormat.of().formatHex(mac.doFinal(identity.getBytes(StandardCharsets.UTF_8)));
            Long ms = r.getObject(4,Long.class);
            if (ms!=null && (ms<0 || grant.duration()==null || ms>=grant.duration()*1000)) ms=null;
            return new Row(r.getString(1), clean(r.getString(2)), clean(r.getString(3)), ms, hash);
        },args.toArray());
    }

    private static String clean(String text) {
        if (text==null) return null;
        String value = BusinessDanmakuAnalysis.redact(text);
        return value.substring(0,Math.min(300,value.length()));
    }
    private static BridgeException missing() { return new BridgeException("GOAL_UNAVAILABLE",404); }
    @ExceptionHandler(BridgeException.class)
    ResponseEntity<Map<String,String>> failure(BridgeException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code",e.code()));
    }
}
