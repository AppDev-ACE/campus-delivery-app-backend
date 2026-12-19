-- Live Activities (PLANS/07 §4). FCM delivers an ActivityKit push only alongside the FCM registration token of the
-- phone that owns the activity token, so each activity token remembers its phone's FCM token.
ALTER TABLE live_activity_token ADD COLUMN device_fcm_token text;
CREATE INDEX ix_la_user_kind ON live_activity_token (user_id, kind);
