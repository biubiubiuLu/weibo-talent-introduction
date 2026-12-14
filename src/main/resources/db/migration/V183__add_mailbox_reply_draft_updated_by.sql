ALTER TABLE mailbox_reply_draft
    ADD COLUMN updated_by_username VARCHAR(64) NULL AFTER username;

UPDATE mailbox_reply_draft
SET updated_by_username = username
WHERE updated_by_username IS NULL;
