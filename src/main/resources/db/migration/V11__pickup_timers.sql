ALTER TABLE delivery_request
    ADD COLUMN pickup_reminder_at timestamptz,
    ADD COLUMN pickup_deadline_at timestamptz,
    ADD COLUMN pickup_delay_reason text
        CHECK (pickup_delay_reason IN ('PICKUP_NOT_READY', 'QUEUE', 'OTHER'));

-- Give agents already on a delivery a full window when the timers go live.
UPDATE delivery_request
SET pickup_reminder_at = now() + interval '5 minutes',
    pickup_deadline_at = now() + interval '12 minutes'
WHERE status = 'ACCEPTED' AND agent_id IS NOT NULL;

CREATE INDEX ix_req_pickup_due
    ON delivery_request (LEAST(pickup_reminder_at, pickup_deadline_at))
    WHERE status = 'ACCEPTED' AND pickup_deadline_at IS NOT NULL;
