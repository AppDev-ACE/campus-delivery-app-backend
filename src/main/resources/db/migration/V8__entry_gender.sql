-- Who may go into a place. NULL means anyone. When a location is 'FEMALE' or
-- 'MALE', only agents of that gender are offered, or can accept, a request that
-- is collected from or delivered to it.
--
-- Nothing is marked yet. Mark girls' and boys' hostels together: marking only one
-- side would treat the unmarked ones as open to everyone.
ALTER TABLE campus_location
    ADD COLUMN entry_gender text CHECK (entry_gender IN ('FEMALE', 'MALE'));
