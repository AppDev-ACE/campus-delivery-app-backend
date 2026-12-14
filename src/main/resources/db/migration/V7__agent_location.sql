-- Last position an agent reported while delivering; shown only to that delivery's requester.
ALTER TABLE agent_profile
    ADD COLUMN lat double precision,
    ADD COLUMN lng double precision,
    ADD COLUMN located_at timestamptz;
