-- Apply after P1. Historical approval and delivery times cannot be inferred from send_after.
DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_watch_delivery$$
CREATE PROCEDURE migrate_watch_delivery()
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'comment_watch_item' AND column_name = 'queued_at') THEN
    ALTER TABLE comment_watch_item ADD COLUMN queued_at DATETIME(3) NULL;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'comment_watch_item' AND column_name = 'delivered_at') THEN
    ALTER TABLE comment_watch_item ADD COLUMN delivered_at DATETIME(3) NULL;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'comment_watch_item' AND column_name = 'withdrawn_at') THEN
    ALTER TABLE comment_watch_item ADD COLUMN withdrawn_at DATETIME(3) NULL;
  END IF;
END$$
CALL migrate_watch_delivery()$$
DROP PROCEDURE migrate_watch_delivery$$
DELIMITER ;
