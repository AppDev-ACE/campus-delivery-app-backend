ALTER TABLE delivery_request
    ADD COLUMN drop_pin_encrypted bytea;

-- GPS destinations retain the nearest campus point for pricing and access rules.
-- That point can also be the pickup, as long as the exact drop pin differs.
ALTER TABLE delivery_request
    DROP CONSTRAINT delivery_request_check1,
    ADD CONSTRAINT delivery_request_distinct_drop
        CHECK (pickup_location_id <> drop_location_id OR drop_pin_encrypted IS NOT NULL);
