CREATE TABLE agent_companion_action (
    tenant_id VARCHAR(64) NOT NULL, owner_user_id VARCHAR(64) NOT NULL, request_id CHAR(36) NOT NULL,
    goal_id CHAR(36) NOT NULL, finding_id CHAR(36) NOT NULL, goal_version BIGINT NOT NULL,
    action ENUM('CHECK','COMMENT','DANMAKU') NOT NULL, reply_sequence BIGINT,
    session_id CHAR(36) NOT NULL, run_id CHAR(36),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY(tenant_id,owner_user_id,request_id),
    UNIQUE KEY action_run(run_id),
    INDEX finding_actions(tenant_id,owner_user_id,goal_id,finding_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
