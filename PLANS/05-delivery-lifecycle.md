# 05 · Delivery Lifecycle

## 1. State machine

```mermaid
stateDiagram-v2
  [*] --> PAYMENT_PENDING: POST /requests
  PAYMENT_PENDING --> OPEN: payment captured (verify or webhook)
  PAYMENT_PENDING --> CANCELLED: user abandons / 15 min no payment
  OPEN --> ACCEPTED: first agent accepts (atomic)
  OPEN --> CANCELLED: requester cancels (full refund)
  OPEN --> EXPIRED: 20 min without accept (full refund)
  ACCEPTED --> OPEN: agent cancels before pickup (re-open, strike)
  ACCEPTED --> CANCELLED: requester cancels (refund − cancel fee)
  ACCEPTED --> PICKED_UP: agent confirms pickup (+ bill for food)
  ACCEPTED --> AWAITING_TOPUP: bill > item hold
  AWAITING_TOPUP --> ACCEPTED: top-up paid
  AWAITING_TOPUP --> CANCELLED: top-up declined / timeout (full refund, no strike)
  PICKED_UP --> DELIVERED: correct handover OTP
  PICKED_UP --> DISPUTED: OTP locked / no-show / issue raised
  DELIVERED --> DISPUTED: issue raised inside hold window
  DISPUTED --> DELIVERED: resolved in agent's favour
  DISPUTED --> REFUNDED: resolved in requester's favour
  DELIVERED --> [*]
  CANCELLED --> [*]
  EXPIRED --> [*]
  REFUNDED --> [*]
```

**Final states:** `DELIVERED`, `CANCELLED`, `EXPIRED`, `REFUNDED` (as the PDF requires: Cancelled and Expired are final).
`DISPUTED` is not final; only admins move it out.

### 1.1 Transition rules table (single source of truth: `DeliveryStateMachine.java`)

| From | Event | Actor | Guard | To | Side effects (outbox) |
|---|---|---|---|---|---|
| — | create | requester | valid quote, < 3 active, not banned | PAYMENT_PENDING | Razorpay order |
| PAYMENT_PENDING | payment_captured | system | amount == expected, order id matches | OPEN | broadcast to agents, LA start for requester |
| PAYMENT_PENDING | payment_timeout | job (15 min) | not captured | CANCELLED | none (nothing charged); late capture → auto refund |
| OPEN | accept | agent | agent ≠ requester, KYC activated, online, no active job, same college | ACCEPTED | OTP generated, push + LA update both parties, open chat |
| OPEN | cancel | requester | — | CANCELLED | full refund, LA end |
| OPEN | expire | job | `open_since + 20m < now` | EXPIRED | full refund, LA end, push "No agent found" |
| ACCEPTED | agent_cancel | agent | — | OPEN | strike, re-broadcast (excluding this agent), `assignment_history` row, OTP rotated |
| ACCEPTED | requester_cancel | requester | — | CANCELLED | refund minus cancel fee; transfer cancel fee to agent |
| ACCEPTED | pickup | agent | for FOOD/ESSENTIALS: bill photo + amount ≤ itemHold | PICKED_UP | push + LA |
| ACCEPTED | pickup_over_cap | agent | amount > itemHold, top-up ≤ 25% | AWAITING_TOPUP | top-up order + push to requester |
| PICKED_UP | handover_ok | agent | OTP matches, attempts < 5 | DELIVERED | transfer (on_hold), buffer refund, LA end, rating prompt |
| PICKED_UP | otp_locked | system | 5 bad attempts | DISPUTED | alert ops |
| PICKED_UP | requester_no_show | agent | at least 10 min after "I've arrived", requester notified twice | DISPUTED | ops review |
| DELIVERED | issue_reported | requester | `now < delivered_at + hold_window` | DISPUTED | keep transfer on hold |

## 2. First-accept-wins (NFR-4: never double-assigned)

```sql
-- inside one transaction
UPDATE delivery_request
   SET status = 'ACCEPTED',
       agent_id = :agentId,
       accepted_at = now(),
       version = version + 1
 WHERE id = :requestId
   AND status = 'OPEN'
   AND college_id = :agentCollegeId
   AND requester_id <> :agentId
   AND NOT (:agentId = ANY(excluded_agent_ids));
-- rowsAffected == 1 → winner; 0 → 409 ALREADY_TAKEN (or 404/403 based on a follow-up read)
```
Plus a database guarantee that an agent never has two active jobs:
```sql
CREATE UNIQUE INDEX ux_one_active_job_per_agent
  ON delivery_request(agent_id)
  WHERE status IN ('ACCEPTED','AWAITING_TOPUP','PICKED_UP');
```
If two different requests are accepted by the same agent at the same moment, one hits `23505` → `409 AGENT_BUSY`.

Why no Redis lock: Postgres row-level locking on the conditional UPDATE already serialises competing accepts. A hot row with 50 accepts per second is trivial for Postgres. A Redis lock would be a second source of truth that can disagree after a failover.

**Thundering-herd optimisation (UX, not correctness):** once accepted, the worker publishes `request.taken` on Redis pub/sub → WebSocket → all agent feeds remove the card within ~200 ms, and an FCM data message (`collapse_key=req_{id}`) replaces the "New request" notification with "Taken". This cuts down pointless accept taps.

## 3. Agent cancel before pickup (PDF 3.4)
- The order returns to `OPEN` (the same order id, so payment and Live Activity stay valid). The PDF's "a new request is opened" is satisfied by re-opening; `assignment_history` gets a row.
- `excluded_agent_ids` gets that agent (they can't grab it again).
- `open_since` resets to now, so the 20-minute expiry timer restarts; a maximum of 3 re-opens, after that → CANCELLED + full refund + apology push.
- Strike rules: 3 agent cancels in 7 days → 24-hour agent suspension; 6 in 30 days → manual review. `PRICE_MISMATCH` and "requester asked me to cancel" (confirmed in chat by the requester) do not count.

## 4. Handover OTP
- 4 random digits from `SecureRandom`, created at **accept** time (rotated if re-opened).
- Stored as `HMAC-SHA256(server_pepper, request_id || otp)`; the plain OTP is stored **encrypted** (AES-GCM, KMS key) only so the requester can see it again; it is deleted at a final state.
- `GET /requests/{id}/otp` → requester only; rate-limited at 10 per minute. Shown behind a "Tap to reveal" control inside the app; never in a push, Live Activity, chat, or logs.
- Agent submits `POST /requests/{id}/handover {otp}`:
  - constant-time compare; counter in the DB (`otp_attempts`) incremented in the same tx.
  - 5 failures → DISPUTED + ops alert; the requester sees "Too many wrong codes, support has been notified".
- With a 4-digit code and 5 tries the chance of guessing is 0.05%, which is acceptable for physical handover with a person present.

## 5. Timers (all jobs run every 30 s in the worker, ShedLock-guarded, use `FOR UPDATE SKIP LOCKED` batches)

| Timer | Default | Action |
|---|---|---|
| Payment pending | 15 min | → CANCELLED (and refund any late capture via webhook handler) |
| Open expiry | 20 min | → EXPIRED + full refund |
| Pickup SLA nudge | 25 min after accept | push to agent "Still on it?"; 45 min → ops alert |
| Delivery SLA nudge | 30 min after pickup | push to both parties; 60 min → ops alert |
| Top-up timeout | 10 min | → CANCELLED + full refund (no strike) |
| Hold window | 2 h after DELIVERED | worker confirms no open dispute; transfer `on_hold_until` passes (Razorpay auto-settles) |
| Chat read-only | 24 h after final state | chat closed |
| Agent presence | 15 min no heartbeat | set offline, unsubscribe topic |

## 6. Requester / agent details shown
- On ACCEPTED the requester sees the agent's first name, photo, rating, delivery count, a **masked** phone (never the full number), "Chat" button.
- The agent sees the requester's first name, drop point, notes. The exact room number is only shown after PICKED_UP.

## 7. Ratings & issues
- `rating(request_id, rater_id, ratee_id, stars, review, created_at)`, unique on `(request_id, rater_id)`.
- An agent with an average below 3.5 after ≥ 10 deliveries → review; below 3.0 → suspended.
- `issue_report` categories as in FR-T5. When raised inside the hold window → DISPUTED + `PATCH transfer on_hold=true` (no `on_hold_until`) until resolved.
