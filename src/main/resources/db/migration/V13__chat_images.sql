-- Chat photos: the file lives in object storage (B2 / local disk) under image_key; the row is the chat message.
ALTER TABLE chat_message
    ADD COLUMN image_key        text,
    ADD COLUMN image_type       text,
    ADD COLUMN image_expires_at timestamptz;
