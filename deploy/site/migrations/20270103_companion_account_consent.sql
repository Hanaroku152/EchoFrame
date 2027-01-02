CREATE TABLE IF NOT EXISTS companion_account_consent (
    tenant_id VARCHAR(64) NOT NULL,
    owner_id BIGINT NOT NULL,
    consent_version VARCHAR(64) NOT NULL,
    accepted_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tenant_id, owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
