-- MySQL 8. Back up and pause business writes first. Never merge accounts automatically.
SELECT email, COUNT(*) AS accounts FROM `user`
 WHERE is_delete=0 AND email<>'' GROUP BY email HAVING COUNT(*)>1;
SELECT user_id, creator_id, COUNT(*) AS copies FROM `follow`
 GROUP BY user_id,creator_id HAVING COUNT(*)>1;

DELIMITER $$
DROP PROCEDURE IF EXISTS migrate_business_writes$$
CREATE PROCEDURE migrate_business_writes()
BEGIN
  DECLARE EXIT HANDLER FOR SQLEXCEPTION
  BEGIN
    ROLLBACK;
    RESIGNAL;
  END;

  IF EXISTS(SELECT 1 FROM `user` WHERE is_delete=0 AND email<>'' GROUP BY email HAVING COUNT(*)>1) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Resolve duplicate active email accounts before migration';
  END IF;
  IF EXISTS(SELECT 1 FROM `follow` GROUP BY user_id,creator_id HAVING COUNT(*)>1) THEN
    IF COALESCE(@follow_repair_approved,0)<>1 THEN
      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Review duplicates and set @follow_repair_approved=1 to archive extra follows';
    END IF;
    CREATE TABLE IF NOT EXISTS follow_duplicate_archive LIKE `follow`;
    START TRANSACTION;
    INSERT INTO follow_duplicate_archive
      SELECT f.* FROM `follow` f JOIN
        (SELECT user_id,creator_id,MIN(follow_id) kept FROM `follow` GROUP BY user_id,creator_id) k
        ON f.user_id=k.user_id AND f.creator_id=k.creator_id WHERE f.follow_id<>k.kept;
    DELETE f FROM `follow` f JOIN follow_duplicate_archive a ON a.follow_id=f.follow_id;
    COMMIT;
  END IF;

  IF NOT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='user' AND column_name='active_email') THEN
    ALTER TABLE `user` ADD COLUMN active_email VARCHAR(255)
      GENERATED ALWAYS AS (CASE WHEN is_delete=0 THEN NULLIF(email,'') END);
  END IF;
  IF NOT EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='user' AND index_name='uq_user_active_email') THEN
    ALTER TABLE `user` ADD UNIQUE KEY uq_user_active_email (active_email);
  END IF;
  IF NOT EXISTS(SELECT 1 FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='follow' AND index_name='uq_follow_user_creator') THEN
    ALTER TABLE `follow` ADD UNIQUE KEY uq_follow_user_creator (user_id,creator_id);
  END IF;

  UPDATE user_stats s
    LEFT JOIN (SELECT user_id,COUNT(*) n FROM `follow` GROUP BY user_id) a ON a.user_id=s.user_id
    LEFT JOIN (SELECT creator_id,COUNT(*) n FROM `follow` GROUP BY creator_id) b ON b.creator_id=s.user_id
    SET s.following=COALESCE(a.n,0),s.followers=COALESCE(b.n,0);
END$$
CALL migrate_business_writes()$$
DROP PROCEDURE migrate_business_writes$$
DELIMITER ;

CREATE TABLE IF NOT EXISTS video_submission (
  user_id BIGINT NOT NULL,
  submission_key VARCHAR(64) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  video_id BIGINT NOT NULL,
  PRIMARY KEY (user_id, submission_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
