-- Several PDFs per order, and an explicit expiry on every file (PLANS/18).
ALTER TABLE print_pdf DROP CONSTRAINT print_pdf_request_id_key;

ALTER TABLE print_pdf
    ADD COLUMN page_count integer,
    ADD COLUMN position smallint NOT NULL DEFAULT 0,
    ADD COLUMN expires_at timestamptz,
    ADD COLUMN retry_after timestamptz;

UPDATE print_pdf SET expires_at = created_at
    + CASE WHEN request_id IS NULL THEN interval '1 hour' ELSE interval '7 days' END;

ALTER TABLE print_pdf
    ALTER COLUMN expires_at SET NOT NULL,
    ALTER COLUMN expires_at SET DEFAULT now() + interval '1 hour';

DROP INDEX ix_print_pdf_unclaimed;
CREATE INDEX ix_print_pdf_request ON print_pdf (request_id) WHERE request_id IS NOT NULL;
CREATE INDEX ix_print_pdf_expiry ON print_pdf (expires_at);
