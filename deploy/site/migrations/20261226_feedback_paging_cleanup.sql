CREATE TABLE IF NOT EXISTS cover_cleanup (
  object_name VARCHAR(255) PRIMARY KEY,
  retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  INDEX idx_cover_cleanup_retry (retry_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Stop comment writes during the backfill. Each pass jumps to the ancestor's ancestor.
DROP PROCEDURE IF EXISTS migrate_comment_roots;
DELIMITER $$
CREATE PROCEDURE migrate_comment_roots()
BEGIN
  DECLARE passes INT DEFAULT 0;
  IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
      AND table_name='comment' AND column_name='root_comment_id') THEN
    ALTER TABLE comment ADD COLUMN root_comment_id BIGINT NOT NULL DEFAULT 0;
  END IF;
  UPDATE comment SET root_comment_id=COALESCE(parent_comment_id,0)
   WHERE root_comment_id<>COALESCE(parent_comment_id,0);
  REPEAT
    SET passes=passes+1;
    UPDATE comment c JOIN comment p ON p.video_id=c.video_id AND p.comment_id=c.root_comment_id
       SET c.root_comment_id=p.root_comment_id
     WHERE c.root_comment_id<>0 AND p.root_comment_id<>0 AND p.root_comment_id<>c.root_comment_id;
  UNTIL ROW_COUNT()=0 OR passes>=64 END REPEAT;
  IF EXISTS (SELECT 1 FROM comment c LEFT JOIN comment r ON r.video_id=c.video_id AND r.comment_id=c.root_comment_id
              WHERE c.parent_comment_id<>0 AND (r.comment_id IS NULL OR r.parent_comment_id<>0)) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Check orphaned or cyclic comments before switching readers';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE()
      AND table_name='comment' AND index_name='idx_comment_root') THEN
    ALTER TABLE comment ADD INDEX idx_comment_root(video_id,root_comment_id,create_time,comment_id);
  END IF;
END$$
DELIMITER ;
CALL migrate_comment_roots();
DROP PROCEDURE migrate_comment_roots;
