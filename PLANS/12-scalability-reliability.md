# 12 · Scalability & Reliability

## 1. Load model (per college, SASTRA-sized ≈ 12–15k students)

| Metric | Expected | Design target (10× headroom) |
|---|---|---|
| Daily active users | 2,000 | 20,000 |
| Requests/day | 600 | 6,000 |
| Peak requests/min (lunch 12:30–13:30) | 25 | 250 |
| Online agents at peak | 150 | 1,500 |
| Accept attempts on one hot request | 20 in 1 s | 200 in 1 s |
| API RPS at peak (feeds, polling, chat) | 50 | 500 |
| Open WebSockets | 1,000 | 10,000 |
At 50 colleges, multiply the targets above by 50. This is still a single-region, mid-size Postgres workload.

## 2. Bottleneck analysis & solutions

| Potential bottleneck | Why it could hurt | Solution |
|---|---|---|
| **Hot-row accept race** | Hundreds of agents tapping accept at once | One conditional UPDATE, < 2 ms each, Postgres row lock serialises them; losers get a fast 409. The `TAKEN` pub/sub event removes the card from every feed within ~200 ms |
| **Broadcast fan-out** | Notifying 1,500 agents per request | One FCM topic send (O(1) for us); FCM does the fan-out |
| **Push / APNs latency inside requests** | Slow external calls block API threads | Transactional outbox → worker dispatch, batched FCM sends (500 per call), APNs HTTP/2 multiplexing |
| **Razorpay API latency/outages** | Order creation is in the user path | Timeout 5 s, 2 retries with jitter; circuit breaker (Resilience4j); on open circuit: "Payments are slow, please try again" instead of hanging; webhooks + reconciliation cover the rest |
| **Firebase token verification** | Per-request crypto | Public keys cached by the SDK; verification is local CPU (~0.2 ms) |
| **Feed queries** | Agents refreshing the open list | Partial index `WHERE status='OPEN'`; feed cached in Redis per college for 2 s; WebSocket deltas instead of polling |
| **Distance lookups** | Every quote | In-memory matrix per college (≤ 200² ints); version-busted on admin edit |
| **Postgres connections** | Many pods × pool size | HikariCP pool 20 per pod; PgBouncer (transaction mode) when > 10 pods |
| **Scheduled jobs on multiple workers** | Duplicate processing | ShedLock + `FOR UPDATE SKIP LOCKED` batches |
| **Chat/presence writes** | Heartbeats every few minutes | Presence lives in Redis (ZSET), never Postgres |
| **Bill photo uploads** | Large files through the API | Direct-to-S3 presigned PUT, client compresses to ≤ 1600 px / ~300 KB |
| **Weak campus networks** | Slow, flaky requests | Small payloads (gzip), idempotent retries, cache-first UI, polling fallback, timeouts tuned (connect 5 s, read 15 s) |

## 3. Transactional outbox
```
BEGIN;
  UPDATE delivery_request ...;                -- state change
  INSERT INTO status_event ...;
  INSERT INTO outbox_event(type='REQUEST_ACCEPTED', payload=...);
COMMIT;
-- worker loop (every 200 ms or LISTEN/NOTIFY wake-up):
SELECT * FROM outbox_event WHERE processed_at IS NULL AND available_at <= now()
  ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED;
→ dispatch (FCM, APNs, Redis pub/sub, Razorpay transfer/refund) → mark processed / backoff (2^n s, max 10 min) → DLQ after 12 attempts + alert
```
Guarantees: at-least-once delivery. Every consumer is idempotent (collapse keys, LA `timestamp`, unique money rows).

## 4. Availability
- Stateless API pods across 2 AZs, rolling deploys with readiness probes (DB + Redis reachable) and graceful shutdown (drain WebSockets with a reconnect hint).
- Postgres Multi-AZ failover (~60 s). Clients retry idempotently, so a failover is a blip, not data loss.
- **Redis is not a source of truth.** If Redis is down: quotes fail closed (the app re-quotes later), rate limiting fails open with conservative in-memory limits, presence falls back to "everyone online gets the topic" (FCM topic subscriptions are client-side anyway), chat falls back to REST polling.
- Firebase/FCM outage: in-app WebSocket still delivers status; Live Activity updates via APNs are independent.
- Razorpay outage: creating new requests is paused with a banner; existing orders keep flowing (transfers/refunds queue in the outbox).
- RPO ≤ 5 min (PITR), RTO ≤ 1 h. Daily snapshot restore drill monthly in staging.

## 5. Observability & SLOs

| SLO | Target | Alert |
|---|---|---|
| API availability | 99.9% / 30 days | burn rate 2% in 1 h |
| Accept latency p95 | < 250 ms | > 500 ms for 5 min |
| Payment captured → OPEN p95 | < 5 s | > 30 s |
| Status change → push sent p95 | < 3 s | outbox lag > 30 s |
| Webhook processing lag | < 10 s | > 60 s |
| Reconciliation mismatches | 0 | any |
| Open requests expiring | < 10% | > 25% in 1 h (supply problem → nudge agents) |

Dashboards: orders funnel (quote → paid → accepted → delivered), time-to-accept, agent supply vs demand per hour, refunds by kind, failed payments by error code.
Tracing: OpenTelemetry spans across API → DB → Razorpay → outbox → FCM, with `request_id` as baggage.

## 6. Load-test plan (k6, against staging with Razorpay test mode)
1. **Lunch rush:** 250 creates/min + 500 RPS mixed reads for 30 minutes. Pass if p95 < 300 ms, 0 errors > 0.1%.
2. **Thundering accept:** 200 virtual agents accept the same request within 1 s, repeated for 100 requests. Pass if exactly 100 winners and 0 `agent has 2 active jobs`.
3. **Webhook storm:** 1,000 duplicate/out-of-order webhooks. Pass if state is identical to a clean run.
4. **Soak:** 4 hours at 50% load, no memory growth, no outbox lag.
5. **Chaos:** kill a worker mid-transfer, restart Redis, fail Postgres over → verify invariants via the reconciliation report.

## 7. Growing to many colleges
- `college` + `college_domain` tables; every row and query scoped by `college_id`; FCM topics per college; pricing and campus maps per college.
- Onboarding a new college = insert the domain + points + distances + pricing → add the domain to the blocking function config.
- If one college becomes huge: partition `delivery_request`/`chat_message` by month (declarative partitioning) and move analytics to the read replica / a warehouse.
