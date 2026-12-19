-- Run with psql on an isolated, migrated PostgreSQL database. Only temporary tables
-- receive data. LIKE copies the current indexes but no foreign keys or triggers.
\set ON_ERROR_STOP 1
BEGIN;
CREATE TEMP TABLE bench_order (LIKE delivery_request INCLUDING ALL) ON COMMIT DROP;
CREATE TEMP TABLE bench_chat (LIKE chat_message INCLUDING ALL) ON COMMIT DROP;

INSERT INTO bench_order (id, college_id, requester_id, agent_id, status, category, title,
    size_class, pickup_location_id, drop_location_id, distance_m, pricing_version,
    delivery_fee_paise, convenience_fee_paise, commission_paise, agent_share_paise,
    cancel_fee_paise, total_paise, created_at, open_since, delivered_at)
SELECT md5('order' || n)::uuid, md5('college')::uuid, md5('r' || (n % 1000))::uuid,
       CASE WHEN n > 99800 THEN NULL ELSE md5('a' || (n % 1000))::uuid END,
       CASE WHEN n > 99800 THEN 'OPEN' WHEN n > 99600 THEN 'ACCEPTED' ELSE 'DELIVERED' END,
       'OTHER', 'Books', 'SMALL', md5('pickup')::uuid, md5('drop')::uuid, 100, 1,
       2500, 500, 500, 2000, 0, 3000, now() - (100001-n) * interval '1 minute',
       now() - (100001-n) * interval '1 minute',
       CASE WHEN n <= 99600 THEN now() - (100000-n) * interval '1 minute' END
FROM generate_series(1, 100000) n;

INSERT INTO bench_chat (id, request_id, sender_id, client_msg_id, body, read_at)
SELECT gen_random_uuid(), md5('order' || (n % 100))::uuid, md5('sender')::uuid, n::text, 'Hi',
       CASE WHEN n < 49999 THEN now() END FROM generate_series(1, 50000) n;
ANALYZE bench_order;
ANALYZE bench_chat;

\echo Active requester
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bench_order
WHERE requester_id = md5('r901')::uuid AND status NOT IN ('DELIVERED','CANCELLED','EXPIRED','REFUNDED')
ORDER BY created_at DESC, id DESC LIMIT 50;

\echo Active agent
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bench_order
WHERE agent_id = md5('a701')::uuid AND status NOT IN ('DELIVERED','CANCELLED','EXPIRED','REFUNDED')
ORDER BY created_at DESC, id DESC LIMIT 50;

\echo Open feed
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM bench_order
WHERE college_id = md5('college')::uuid AND status = 'OPEN' AND requester_id <> md5('r701')::uuid
  AND NOT (md5('r701')::uuid = ANY(excluded_agent_ids))
  AND NOT EXISTS (SELECT 1 FROM campus_location l WHERE l.id IN (pickup_location_id, drop_location_id)
                  AND l.entry_gender IS NOT NULL AND l.entry_gender IS DISTINCT FROM 'FEMALE')
ORDER BY open_since LIMIT 500;

\echo Recent campus deliveries
EXPLAIN (ANALYZE, BUFFERS) SELECT agent_id, agent_share_paise, delivered_at FROM bench_order
WHERE college_id = md5('college')::uuid AND status = 'DELIVERED'
  AND delivered_at > now() - interval '7 days'
ORDER BY delivered_at DESC LIMIT 10;

\echo Unread from the other participant
EXPLAIN (ANALYZE, BUFFERS) SELECT EXISTS (SELECT 1 FROM bench_chat
WHERE request_id = md5('order73')::uuid AND sender_id <> md5('recipient')::uuid AND read_at IS NULL);
ROLLBACK;
