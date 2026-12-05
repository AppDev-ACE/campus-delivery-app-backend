# 02 · System Architecture

## 1. Big picture

```mermaid
flowchart LR
  subgraph Clients
    RN_A[Android app<br/>React Native CLI]
    RN_I[iOS app<br/>React Native CLI<br/>+ Widget Extension]
    ADM[Admin web console]
  end

  subgraph Google_Firebase[Google / Firebase]
    FA[Firebase Auth<br/>Google + Phone]
    BF[Blocking function<br/>beforeUserCreated]
    AC[App Check<br/>Play Integrity / App Attest]
    FCM[FCM]
  end

  APNS[Apple APNs<br/>liveactivity + alert]
  RZP[Razorpay<br/>Orders · Payments · Route · Refunds]
  S3[(Object storage<br/>bill photos)]

  subgraph Backend[Backend VPC · ap-south-1 Mumbai]
    LB[Load balancer / WAF<br/>TLS 1.2+]
    API[Spring Boot API<br/>stateless × N]
    WRK[Spring Boot Worker<br/>outbox · jobs · webhooks]
    PG[(PostgreSQL 16<br/>primary + replica)]
    RD[(Redis 7<br/>cache · rate limit · pub/sub)]
  end

  RN_A & RN_I -- HTTPS REST + WSS --> LB --> API
  ADM --> LB
  RN_A & RN_I -- sign in --> FA
  FA --> BF
  RN_A & RN_I -- attestation --> AC
  API -- verify ID token / App Check --> FA
  API <--> PG
  API <--> RD
  WRK <--> PG
  WRK <--> RD
  API -- create order/refund --> RZP
  RZP -- webhooks --> LB
  WRK -- data/notification msgs --> FCM --> RN_A & RN_I
  WRK -- liveactivity pushes --> APNS --> RN_I
  RN_A & RN_I -- presigned PUT --> S3
```

## 2. Why a modular monolith

- Assignment, payment and refund state must change **in one ACID transaction** together with the order row. One Postgres instance + one codebase makes that trivial.
- The team is small. One deployable means one pipeline, one place to look in logs, one schema.
- Package boundaries are strict (enforced with ArchUnit tests), so a module can be extracted later (e.g. `notification` first) without a rewrite.

Two process roles run from **the same artifact**, chosen by a Spring profile:

| Role | Profile | Responsibilities | Scaling |
|---|---|---|---|
| `api` | `role-api` | REST, WebSocket/STOMP, webhook *ingest* (verify + store + 200 OK) | Horizontal, CPU-based autoscale |
| `worker` | `role-worker` | Outbox dispatcher (FCM/APNs), webhook processing, scheduled jobs (expiry, reconciliation, token cleanup), Razorpay transfers/refunds | 2 instances; jobs guarded by ShedLock |

## 3. Backend package layout (feature-first, per PDF §8)

```
com.campusdelivery
├── common/            # error model, idempotency filter, money (Paise), clock, ids (ULID)
├── security/          # FirebaseTokenFilter, AppCheckFilter, RateLimitFilter, CurrentUser
├── auth/              # user bootstrap, phone link sync, ban/revoke
├── college/           # colleges, domains, campus points, distance matrix
├── pricing/           # PricingConfig, FareCalculator (pure), QuoteService
├── delivery/          # DeliveryRequest aggregate, state machine, AcceptService, HandoverOtpService
├── agent/             # agent profile, KYC/Route onboarding, online presence, earnings
├── payment/           # RazorpayClient, PaymentService, WebhookController, TransferService, RefundService, Reconciler
├── notification/      # OutboxDispatcher, FcmSender, ApnsLiveActivitySender, templates
├── chat/              # STOMP endpoints, ChatService
├── trust/             # ratings, issue reports, strikes
├── admin/             # admin APIs (role ADMIN)
└── storage/           # presigned URL service
```

Each feature has `api/` (controllers + DTOs), `domain/` (entities, pure logic), `infra/` (repositories, external clients) and `app/` (services/use-cases).

## 4. Core technology choices

| Concern | Choice | Notes |
|---|---|---|
| Runtime | Java 21 (virtual threads on), Spring Boot 3.5.x | Virtual threads keep blocking I/O to Razorpay cheap |
| DB | PostgreSQL 16 (managed: AWS RDS / GCP Cloud SQL), Flyway migrations | `SERIALIZABLE` not needed; conditional updates + constraints |
| Cache | Redis 7 (managed, e.g. ElastiCache / Memorystore) | Quotes, rate limits, presence, pub/sub, idempotency results |
| Auth | Firebase Admin SDK (Java) | Verifies ID tokens; public keys cached |
| Payments | Razorpay Java SDK + a thin typed client | All calls carry our idempotency key in `notes` |
| Push | Firebase Admin SDK (FCM HTTP v1); Pushy (APNs HTTP/2, `.p8` token auth) for Live Activities | |
| Realtime | Spring WebSocket + STOMP, Redis pub/sub relay | |
| Storage | S3-compatible, presigned PUT/GET (5-minute expiry) | Bill photos, issue attachments |
| Jobs | Spring `@Scheduled` + ShedLock (Postgres-backed) | |
| Observability | OpenTelemetry → Grafana/Tempo/Loki or Datadog; Sentry for app + backend | |
| API docs | springdoc-openapi; the TS client is generated from it for the app | |

## 5. Main request flows

### 5.1 Create & pay
```mermaid
sequenceDiagram
  participant App
  participant API
  participant Redis
  participant PG as Postgres
  participant RZP as Razorpay
  App->>API: POST /quotes {pickup, drop, category, size, itemEstimate}
  API->>PG: read distance + pricing_config
  API->>Redis: SET quote:{id} (TTL 5m)
  API-->>App: quote breakdown + quote_id
  App->>API: POST /requests {quote_id, item details} (Idempotency-Key)
  API->>Redis: GETDEL quote:{id} (single use)
  API->>RZP: POST /orders {amount, receipt=request_id}
  API->>PG: INSERT delivery_request(PAYMENT_PENDING), payment(CREATED)
  API-->>App: {request_id, razorpay_order_id, key_id, amount}
  App->>RZP: Checkout (UPI / card / netbanking)
  RZP-->>App: {payment_id, order_id, signature}
  App->>API: POST /payments/verify
  API->>API: HMAC verify
  API->>PG: tx: payment=CAPTURED, request=OPEN, outbox(BROADCAST)
  RZP-->>API: webhook payment.captured (same transition, idempotent)
```

### 5.2 Accept → deliver
```mermaid
sequenceDiagram
  participant Agent
  participant API
  participant PG as Postgres
  participant W as Worker
  participant Req as Requester
  Agent->>API: POST /requests/{id}/accept
  API->>PG: UPDATE ... WHERE status='OPEN' (atomic)
  alt 1 row updated
    API->>PG: generate OTP hash, outbox(ACCEPTED)
    API-->>Agent: 200 assignment
  else 0 rows
    API-->>Agent: 409 ALREADY_TAKEN
  end
  W->>Req: push + Live Activity update "Agent assigned"
  Agent->>API: POST /pickup {billPhotoKey, actualAmount}
  W->>Req: "Picked up"
  Agent->>API: POST /handover {otp}
  API->>PG: tx: DELIVERED, settlement rows, outbox(TRANSFER, REFUND, END_LA)
  W->>W: Razorpay transfer(on_hold) + refund unused buffer
```

## 6. Deployment topology

- Region: **ap-south-1 (Mumbai)**, keeping Indian user data in India (in line with the DPDP Act).
- API: ≥ 2 replicas across 2 AZs; worker: 2 replicas.
- Postgres: Multi-AZ primary, 1 read replica (for history/earnings/analytics reads).
- Redis: primary + replica, AOF off (no data in Redis that can't be rebuilt; everything authoritative is in Postgres).
- Ingress: managed LB + WAF (rate rules, geo rules optional), HTTP/2, WebSocket upgrade allowed.
- The container platform can be AWS ECS Fargate or GCP Cloud Run (Cloud Run needs session affinity off; WebSockets are supported). Recommendation: **ECS Fargate** for long-lived WebSockets.

## 7. Configuration per environment

| Key | dev | staging | prod |
|---|---|---|---|
| Firebase project | `cda-dev` | `cda-staging` | `cda-prod` |
| Razorpay | Test keys | Test keys (Route test mode) | Live keys |
| APNs | sandbox | sandbox | production |
| Allowed domains | `sastra.ac.in` + test domain | `sastra.ac.in` | `sastra.ac.in` |
| Data | seeded fake | anonymised snapshot | real |
