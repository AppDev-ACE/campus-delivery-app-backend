CREATE TABLE print_pdf (
    requester_id uuid NOT NULL REFERENCES app_user(id),
    id uuid NOT NULL,
    request_id uuid UNIQUE REFERENCES delivery_request(id),
    file_name text,
    size_bytes integer CHECK (size_bytes BETWEEN 1 AND 10485760),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (requester_id, id),
    CHECK ((file_name IS NULL) = (size_bytes IS NULL)),
    CHECK (request_id IS NULL OR size_bytes IS NOT NULL)
);

CREATE INDEX ix_print_pdf_unclaimed ON print_pdf (created_at) WHERE request_id IS NULL;
