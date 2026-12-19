-- The app pool has a short query timeout. Allow for index builds during migration.
SET LOCAL statement_timeout = '5min';
-- V3 already has ix_req_feed (college_id, status, open_since) WHERE status = 'OPEN'
-- and the chronological requester/agent indexes used for history. Keep active
-- orders in much smaller indexes so a poll doesn't read every past delivery.
CREATE INDEX ix_req_active_requester ON delivery_request (requester_id, status)
    WHERE status NOT IN ('DELIVERED', 'CANCELLED', 'EXPIRED', 'REFUNDED');
CREATE INDEX ix_req_active_agent ON delivery_request (agent_id, status)
    WHERE status NOT IN ('DELIVERED', 'CANCELLED', 'EXPIRED', 'REFUNDED') AND agent_id IS NOT NULL;
CREATE INDEX ix_req_recent ON delivery_request (college_id, delivered_at DESC)
    WHERE status = 'DELIVERED';
CREATE INDEX ix_chat_unread ON chat_message (request_id, sender_id) WHERE read_at IS NULL;
CREATE INDEX ix_notification_unread ON user_notification (user_id) WHERE read_at IS NULL;
