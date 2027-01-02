-- Idempotent MySQL 8 migration for bullet playback window index.
DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_bullet_windows$$
CREATE PROCEDURE migrate_bullet_windows()
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema = DATABASE()
      AND table_name = 'bullet'
      AND index_name = 'idx_bullet_video_playback'
  ) THEN
    CREATE INDEX idx_bullet_video_playback ON bullet(video_id,playback_time,bullet_id);
  END IF;
END$$
CALL migrate_bullet_windows()$$
DROP PROCEDURE migrate_bullet_windows$$
DELIMITER ;
