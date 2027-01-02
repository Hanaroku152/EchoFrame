CREATE TABLE IF NOT EXISTS companion_grant (
    watch_id CHAR(36) NOT NULL,
    grant_id CHAR(36) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    consent_version VARCHAR(64) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    revoked BOOLEAN NOT NULL,
    PRIMARY KEY (watch_id,grant_id),
    FOREIGN KEY (watch_id) REFERENCES companion_goal(goal_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS companion_objective (
    objective_id CHAR(36) NOT NULL PRIMARY KEY,
    watch_id CHAR(36) NOT NULL UNIQUE,
    objective VARCHAR(500) NOT NULL DEFAULT '',
    revision BIGINT NOT NULL,
    state ENUM('ACTIVE','PAUSED','ARCHIVED') NOT NULL,
    current_grant_id CHAR(36) NOT NULL,
    FOREIGN KEY (watch_id,current_grant_id) REFERENCES companion_grant(watch_id,grant_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

START TRANSACTION;

INSERT INTO companion_grant(watch_id,grant_id,consent_version,expires_at,revoked)
SELECT g.goal_id,UUID(),'feedback-deepseek-v1',g.expires_at,g.state='REVOKED'
FROM companion_goal g LEFT JOIN companion_grant a ON a.watch_id=g.goal_id
WHERE a.watch_id IS NULL;

INSERT INTO companion_objective(objective_id,watch_id,revision,state,current_grant_id)
SELECT UUID(),g.goal_id,g.version,IF(g.state='REVOKED','ARCHIVED',g.state),a.grant_id
FROM companion_goal g JOIN companion_grant a ON a.watch_id=g.goal_id
LEFT JOIN companion_objective o ON o.watch_id=g.goal_id
WHERE o.watch_id IS NULL;

COMMIT;
