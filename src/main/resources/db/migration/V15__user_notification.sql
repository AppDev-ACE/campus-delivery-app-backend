-- Every push sent to one person, kept so the app can list them under the Home bell.
-- id is the outbox event that sent it, so a retried send is recorded once.
CREATE TABLE user_notification (
    id          uuid PRIMARY KEY,
    user_id     uuid NOT NULL REFERENCES app_user (id),
    title       text NOT NULL,
    body        text,
    data        jsonb NOT NULL DEFAULT '{}',
    created_at  timestamptz NOT NULL DEFAULT now(),
    read_at     timestamptz
);
CREATE INDEX ix_user_notification_user ON user_notification (user_id, created_at DESC);
