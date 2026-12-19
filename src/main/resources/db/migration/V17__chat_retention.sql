-- Retention (PLANS/09 §3): the cleanup job deletes chat photo files once they expire and attachment files once the
-- retention window ends. The rows keep their keys (the app still shows "photo expired"); *_deleted_at records that
-- the file is gone so the job doesn't try again.
ALTER TABLE chat_message ADD COLUMN image_deleted_at timestamptz;
CREATE INDEX ix_chat_image_expiry ON chat_message (image_expires_at)
    WHERE image_key IS NOT NULL AND image_deleted_at IS NULL;
CREATE INDEX ix_chat_created ON chat_message (created_at);

ALTER TABLE request_attachment ADD COLUMN file_deleted_at timestamptz;

-- The agent's bill photo (bills/ prefix) follows the same 180-day rule.
ALTER TABLE delivery_request ADD COLUMN bill_photo_deleted_at timestamptz;
