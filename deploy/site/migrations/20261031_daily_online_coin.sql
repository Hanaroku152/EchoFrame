-- Idempotent MySQL 8 migration for daily online coin reward (use mysql CLI with DELIMITER support).
-- Existing users receive their first reward on their next authenticated visit.
DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_daily_online_coin$$
CREATE PROCEDURE migrate_daily_online_coin()
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'user_stats'
      AND column_name = 'last_online_reward_date'
  ) THEN
    ALTER TABLE user_stats ADD COLUMN last_online_reward_date DATE NULL DEFAULT NULL;
  END IF;
END$$
CALL migrate_daily_online_coin()$$
DROP PROCEDURE migrate_daily_online_coin$$
DELIMITER ;
