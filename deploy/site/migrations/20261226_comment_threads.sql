SET @comment_index_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.statistics
            WHERE table_schema = DATABASE() AND table_name = 'comment' AND index_name = 'idx_comment_thread'),
    'SELECT 1',
    'CREATE INDEX idx_comment_thread ON `comment` (video_id, parent_comment_id, create_time, comment_id)'
);
PREPARE comment_index FROM @comment_index_sql;
EXECUTE comment_index;
DEALLOCATE PREPARE comment_index;
