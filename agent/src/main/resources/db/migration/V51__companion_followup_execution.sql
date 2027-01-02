-- goal_version remains the historical inbox partition, not authorization for a new job.
ALTER TABLE agent_companion_followup ADD COLUMN execution_version BIGINT NULL;
