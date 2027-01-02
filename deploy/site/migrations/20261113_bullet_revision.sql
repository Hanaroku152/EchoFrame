-- Idempotent MySQL 8 migration; apply before starting the new business version.
DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_bullet_revision$$
CREATE PROCEDURE migrate_bullet_revision()
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'video_stats'
      AND column_name = 'bullet_revision'
  ) THEN
    ALTER TABLE video_stats ADD COLUMN bullet_revision BIGINT NOT NULL DEFAULT 0;
  END IF;
END$$
CALL migrate_bullet_revision()$$
DROP PROCEDURE migrate_bullet_revision$$
DELIMITER ;
