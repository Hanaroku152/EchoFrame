-- NULL means unknown, zero reached the tail, positive means covered through this source ID.
ALTER TABLE agent_companion_check
    ADD COLUMN comment_through BIGINT NULL,
    ADD COLUMN danmaku_through BIGINT NULL;
