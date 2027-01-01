CREATE TABLE agent_feedback_review (
    tenant_id VARCHAR(64) NOT NULL,
    owner_user_id VARCHAR(64) NOT NULL,
    run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    artifact_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    entry_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    mark ENUM('WORTH_EDITING','IRRELEVANT','INSUFFICIENT_EVIDENCE') NOT NULL,
    PRIMARY KEY (tenant_id, owner_user_id, run_id, artifact_id, entry_id),
    FOREIGN KEY (tenant_id, owner_user_id, run_id, artifact_id)
        REFERENCES agent_artifact (tenant_id, owner_user_id, run_id, artifact_id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
