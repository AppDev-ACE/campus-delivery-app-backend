-- The dispatcher looks up an order's other pushes to skip a retried update that a newer one has replaced.
CREATE INDEX ix_outbox_aggregate ON outbox_event (aggregate_id, created_at);
