CREATE TABLE IF NOT EXISTS user (
  user_id BIGINT PRIMARY KEY, nickname VARCHAR(255) NOT NULL DEFAULT '', state VARCHAR(32) NOT NULL, role VARCHAR(32) NOT NULL DEFAULT 'user', is_delete INT NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS video (
  video_id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, title VARCHAR(255) NOT NULL DEFAULT '',
  duration DOUBLE DEFAULT 180, cover_url VARCHAR(2048), status INT NOT NULL DEFAULT 1, is_delete INT NOT NULL DEFAULT 0,
  create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  INDEX idx_video_owner(user_id,is_delete)
);
CREATE TABLE IF NOT EXISTS bullet (
  bullet_id BIGINT PRIMARY KEY, video_id BIGINT NOT NULL, user_id BIGINT NOT NULL, content VARCHAR(255) NOT NULL,
  color VARCHAR(16), playback_time DOUBLE NOT NULL, create_time TIMESTAMP(3) NOT NULL,
  INDEX idx_bullet_video_created(video_id,create_time)
);
CREATE TABLE IF NOT EXISTS video_stats (
  video_id BIGINT PRIMARY KEY, view_count INT NOT NULL DEFAULT 0, bullet_count INT NOT NULL DEFAULT 0, bullet_revision BIGINT NOT NULL DEFAULT 0,
  like_count INT NOT NULL DEFAULT 0, coin_count INT NOT NULL DEFAULT 0, favorite_count INT NOT NULL DEFAULT 0,
  comment_count INT NOT NULL DEFAULT 0, create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  update_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, is_delete INT NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS comment (
  comment_id BIGINT PRIMARY KEY, video_id BIGINT NOT NULL, user_id BIGINT,
  parent_comment_id BIGINT, root_comment_id BIGINT NOT NULL DEFAULT 0, content VARCHAR(4096) NOT NULL, create_time TIMESTAMP(3) NOT NULL,
  INDEX idx_comment_video_created(video_id,create_time)
);

CREATE TABLE IF NOT EXISTS deleted_bullet (
  bullet_id BIGINT PRIMARY KEY,
  video_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  deleted_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS companion_goal (
    goal_id CHAR(36) NOT NULL PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    owner_id BIGINT NOT NULL,
    video_id BIGINT NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    state ENUM('ACTIVE','PAUSED','REVOKED') NOT NULL DEFAULT 'ACTIVE',
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX companion_owner (tenant_id,owner_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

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

CREATE TABLE IF NOT EXISTS companion_account_consent (
    tenant_id VARCHAR(64) NOT NULL,
    owner_id BIGINT NOT NULL,
    consent_version VARCHAR(64) NOT NULL,
    accepted_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id, owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
