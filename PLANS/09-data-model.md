# 09 · Data Model (PostgreSQL 16)

Conventions: `id` = ULID stored as `uuid` (time-ordered), `*_paise bigint`, `timestamptz` everywhere (UTC; displayed in IST), `created_at/updated_at` on every table, `version int` for optimistic locking where updates compete. Every college-scoped table carries `college_id` and every query filters by it (enforced by a repository base class).

## 1. ERD

```mermaid
erDiagram
  college ||--o{ college_domain : has
  college ||--o{ campus_location : has
  college ||--o{ app_user : has
  campus_location ||--o{ location_distance : from
  app_user ||--o| agent_profile : may_have
  app_user ||--o{ delivery_request : requests
  agent_profile ||--o{ delivery_request : delivers
  delivery_request ||--o{ assignment_history : logs
  delivery_request ||--|{ payment : paid_by
  payment ||--o{ refund : has
  payment ||--o{ transfer : splits
  delivery_request ||--o{ chat_message : has
  delivery_request ||--o{ rating : rated
  delivery_request ||--o{ issue_report : has
  delivery_request ||--o{ status_event : timeline
  delivery_request ||--o{ ledger_entry : money
  app_user ||--o{ device_token : owns
  delivery_request ||--o{ live_activity_token : tracks
```

## 2. Tables

### Identity
```sql
college(id, name, code UNIQUE, timezone DEFAULT 'Asia/Kolkata', active)
college_domain(domain PK, college_id FK)                       -- 'sastra.ac.in'

app_user(
  id, college_id FK, firebase_uid UNIQUE NOT NULL, email UNIQUE NOT NULL,
  phone_e164 UNIQUE, phone_verified bool DEFAULT false,
  display_name, photo_url, default_drop_location_id FK NULL,
  status text CHECK (status IN ('ACTIVE','SUSPENDED','BANNED')) DEFAULT 'ACTIVE',
  rating_avg numeric(3,2), rating_count int DEFAULT 0,
  created_at, updated_at)

agent_profile(
  user_id PK FK, route_account_id UNIQUE, route_product_id,
  kyc_status CHECK IN ('NOT_STARTED','CREATED','UNDER_REVIEW','NEEDS_CLARIFICATION','ACTIVATED','REJECTED','SUSPENDED'),
  bank_last4, ifsc, legal_name,
  is_online bool, online_since, near_location_id FK,
  strikes_7d int, strikes_30d int, suspended_until timestamptz,
  deliveries_count int, rating_avg, created_at, updated_at)
```

### Campus & pricing
```sql
campus_location(id, college_id, name, zone, type, lat, lng, is_pickup, is_drop, active, sort_order)
location_distance(from_id, to_id, walking_m int CHECK (walking_m > 0), source CHECK IN ('ESTIMATE','MEASURED','COMPUTED'),
                  PRIMARY KEY(from_id,to_id), CHECK (from_id < to_id))
pricing_config(id, college_id, version int, effective_from, config jsonb, created_by, UNIQUE(college_id, version))
```

### Delivery
```sql
delivery_request(
  id, college_id, requester_id FK, agent_id FK NULL,
  status text NOT NULL,                  -- see doc 05
  category, title, description, quantity, size_class,
  pickup_location_id, drop_location_id, drop_detail_encrypted bytea,   -- room no, shown after pickup
  parcel_courier, parcel_name_on_label, parcel_tracking_last4,
  deliver_by timestamptz NULL, notes,
  distance_m int, pricing_version int,
  delivery_fee_paise, convenience_fee_paise, item_estimate_paise, item_hold_paise,
  commission_paise, agent_share_paise, total_paise,
  actual_bill_paise NULL, bill_photo_key NULL, topup_paise DEFAULT 0,
  excluded_agent_ids uuid[] DEFAULT '{}', reopen_count int DEFAULT 0,
  otp_hash bytea, otp_cipher bytea, otp_attempts int DEFAULT 0,
  open_since, accepted_at, picked_up_at, arrived_at, delivered_at, cancelled_at, cancel_reason, cancelled_by,
  version int DEFAULT 0, created_at, updated_at,
  CHECK (agent_id IS NULL OR agent_id <> requester_id),
  CHECK (total_paise = delivery_fee_paise + convenience_fee_paise + item_hold_paise))

CREATE INDEX ix_req_feed ON delivery_request (college_id, status, open_since) WHERE status = 'OPEN';
CREATE INDEX ix_req_requester ON delivery_request (requester_id, created_at DESC);
CREATE INDEX ix_req_agent ON delivery_request (agent_id, created_at DESC);
CREATE UNIQUE INDEX ux_one_active_job_per_agent ON delivery_request(agent_id)
  WHERE status IN ('ACCEPTED','AWAITING_TOPUP','PICKED_UP');
CREATE INDEX ix_req_timers ON delivery_request (status, open_since, accepted_at, picked_up_at)
  WHERE status IN ('PAYMENT_PENDING','OPEN','ACCEPTED','AWAITING_TOPUP','PICKED_UP');

status_event(id, request_id, from_status, to_status, actor_id, actor_role, reason, created_at)   -- timeline, append-only
assignment_history(id, request_id, agent_id, accepted_at, ended_at, end_reason)
```

### Money
```sql
payment(id, request_id, purpose CHECK IN ('ORDER','TOPUP'), razorpay_order_id UNIQUE, razorpay_payment_id UNIQUE NULL,
        amount_paise, status CHECK IN ('CREATED','ATTEMPTED','CAPTURED','FAILED','REFUNDED_FULL'),
        method, attempts int, last_error_code, captured_at, created_at, updated_at)

refund(id, payment_id, request_id, kind CHECK IN ('CANCEL','EXPIRE','BUFFER','DISPUTE','LATE_CAPTURE','TOPUP_TIMEOUT'),
       amount_paise CHECK (amount_paise > 0), razorpay_refund_id UNIQUE NULL,
       status CHECK IN ('PENDING','REQUESTED','PROCESSED','FAILED'), created_at, updated_at,
       UNIQUE(request_id, kind))

transfer(id, payment_id, request_id, agent_id, kind CHECK IN ('DELIVERY_PAYOUT','TOPUP_REIMBURSE','CANCEL_FEE'),
         amount_paise, razorpay_transfer_id UNIQUE NULL, on_hold bool, on_hold_until,
         status CHECK IN ('PENDING','REQUESTED','PROCESSED','FAILED','REVERSED'),
         settlement_status, created_at, updated_at, UNIQUE(request_id, kind))

ledger_entry(id, request_id, account CHECK IN ('REQUESTER','PLATFORM','AGENT','GATEWAY_FEE'),
             direction CHECK IN ('DEBIT','CREDIT'), amount_paise, ref_type, ref_id, created_at)   -- append-only

webhook_event(event_id PK, source, type, payload jsonb, received_at, processed_at, attempts, last_error)
```
A trigger `trg_money_cap` on `refund`/`transfer` inserts rejects rows when `sum(refund)+sum(transfer) > captured amount` for the payment (defence in depth on top of service checks).

### Communication & trust
```sql
chat_message(id, request_id, sender_id, client_msg_id, body, masked bool, created_at, read_at,
             UNIQUE(request_id, client_msg_id))
rating(id, request_id, rater_id, ratee_id, stars smallint CHECK (stars BETWEEN 1 AND 5), review, created_at,
       UNIQUE(request_id, rater_id))
issue_report(id, request_id, reporter_id, category, description, attachment_keys text[], status, resolution, resolved_by, created_at, resolved_at)
strike(id, user_id, request_id, reason, created_at)
```

### Devices & async
```sql
device_token(id, user_id, platform, fcm_token UNIQUE, app_version, last_seen_at)
live_activity_token(id, request_id, user_id, platform, kind CHECK IN ('UPDATE','START'), token, created_at, UNIQUE(token))
outbox_event(id, aggregate_type, aggregate_id, type, payload jsonb, created_at, available_at, attempts, processed_at, last_error)
CREATE INDEX ix_outbox_pending ON outbox_event(available_at) WHERE processed_at IS NULL;
idempotency_key(key, user_id, endpoint, request_hash, response_status, response_body jsonb, created_at,  PRIMARY KEY(user_id, key))
audit_log(id, actor_id, action, target_type, target_id, before jsonb, after jsonb, ip, created_at)
shedlock(name PK, lock_until, locked_at, locked_by)
```

## 3. Data retention (DPDP Act aligned)

| Data | Retention |
|---|---|
| Chat messages | 180 days, then deleted |
| Bill photos / issue attachments | 180 days |
| Requests, payments, ledger | 8 years (tax/accounting) |
| Device / LA tokens | until invalid or 60 days unseen |
| Deleted account | PII nulled (email/phone hashed), financial rows kept |

Users can export and delete their data from Profile → Privacy (deletion is blocked while an order is active or a dispute is open).

## 4. Migrations
Flyway `V{n}__description.sql`; every migration is backward compatible for one release (expand → migrate → contract), so rolling deploys never break running pods.
