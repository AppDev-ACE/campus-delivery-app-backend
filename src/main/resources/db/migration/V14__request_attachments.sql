-- Photos the requester attaches to a delivery (bill, order receipt). The file lives in object storage under
-- requests/{request_id}/; client_id makes a retried upload land on the same row.
CREATE TABLE request_attachment (
    id           uuid PRIMARY KEY,
    request_id   uuid NOT NULL REFERENCES delivery_request(id),
    client_id    text NOT NULL,
    object_key   text NOT NULL,
    content_type text NOT NULL,
    size_bytes   integer NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    UNIQUE (request_id, client_id)
);
CREATE INDEX ix_request_attachment_request ON request_attachment (request_id, created_at);
