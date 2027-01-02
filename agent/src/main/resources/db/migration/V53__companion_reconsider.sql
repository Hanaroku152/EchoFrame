ALTER TABLE agent_companion_evidence
    ADD COLUMN skip_count TINYINT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN skip_version VARCHAR(64) NULL;
