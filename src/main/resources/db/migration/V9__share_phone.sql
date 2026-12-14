-- The requester's choice, per order, to let the assigned agent call them.
ALTER TABLE delivery_request
    ADD COLUMN share_phone boolean NOT NULL DEFAULT false;
