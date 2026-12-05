# 01 · Requirements & Scope

## 1. Actors

| Actor | Description |
|---|---|
| Student (Requester) | Any verified `@sastra.ac.in` user with a verified phone. Can post requests. |
| Student (Agent) | A Requester who has also finished agent onboarding (Razorpay Route linked account, KYC activated). Can switch "Online". One person can be both, but **never on the same order**. |
| Admin / Ops | Campus operations staff. Manages campus points, distances, pricing, disputes, bans, refunds. |
| System | Scheduled jobs (expiry, reconciliation, hold release), webhooks. |

## 2. Functional requirements (testable)

### 2.1 Onboarding & identity
- **FR-A1** The first launch shows 3 onboarding slides (skippable). They are never shown again after "Get started".
- **FR-A2** The only sign-in method is Google. Accounts outside `@sastra.ac.in` are rejected with a clear screen and a "Use another account" action.
- **FR-A3** After Google sign-in, the user must verify an Indian mobile number (+91) with an SMS OTP before reaching Home.
- **FR-A4** One phone number ↔ one account. Linking a number that is already in use is rejected.
- **FR-A5** Profile: display name (from Google, editable), default drop point (hostel/block), optional photo (from Google).
- **FR-A6** Sign-out clears local caches, deregisters the push token and ends active Live Activities on the device.

### 2.2 Requests
- **FR-R1** Category is one of: `FOOD`, `PARCEL`, `ESSENTIALS`, `OTHER`.
- **FR-R2** Pickup and drop are chosen from the **campus points** list (searchable, grouped by zone). Pickup ≠ drop.
- **FR-R3** Item details: title (required), description, quantity, size class (`SMALL`/`MEDIUM`/`BULKY`), estimated item cost (required for FOOD/ESSENTIALS), parcel info (courier + name on parcel + last 4 digits of the tracking ID, for PARCEL), notes for the agent, and "deliver by" (optional, ≥ now + 15 min).
- **FR-R4** The user sees a full fare breakdown before paying (see doc 04).
- **FR-R5** The request becomes visible to agents **only after payment is captured**.
- **FR-R6** The requester can cancel: free before acceptance; with a cancellation fee after acceptance and before pickup; not after pickup (only a dispute).
- **FR-R7** A request in `OPEN` for longer than 20 minutes (configurable) without acceptance → `EXPIRED` + full automatic refund.
- **FR-R8** A requester can have at most 3 active requests at once.

### 2.3 Agent operations
- **FR-G1** Agent onboarding: PAN, bank account/IFSC (or UPI-linked bank), legal name → Razorpay Route linked account. The agent can go online only when `kyc_status = ACTIVATED`.
- **FR-G2** "Online" toggle. Only online agents get new-request pushes. They are switched offline automatically after 2 hours idle, or when the app sends no heartbeat for 15 minutes.
- **FR-G3** Live feed of `OPEN` requests in the agent's college, sorted by distance from the agent's chosen "I'm near" campus point, then by age.
- **FR-G4** Accept: only the first accept succeeds; the others get "Already taken". An agent can hold only **1 active delivery** (MVP).
- **FR-G5** The agent marks `PICKED_UP`. For FOOD/ESSENTIALS, a bill photo and the actual amount are required.
- **FR-G6** The agent enters the handover OTP to finish. Five wrong attempts lock the order and escalate to support.
- **FR-G7** The agent can cancel before pickup (the order re-opens for others; the agent gets a strike).
- **FR-G8** Earnings screen: today/week/all-time, per-order breakdown, transfer status (`on_hold` → `settled`).

### 2.4 Trust & communication
- **FR-T1** In-app chat between requester and assigned agent, open from `ACCEPTED` until 24 hours after the final state. No phone numbers are shown.
- **FR-T2** Push notification for every status change, to the relevant party.
- **FR-T3** Live Activity (iOS) / Live Update (Android) for the active order, for both the requester and the agent.
- **FR-T4** After `DELIVERED`, each side rates the other from 1 to 5 with an optional review. The prompt is shown once and can be skipped.
- **FR-T5** Report issue on any order (categories: not delivered, wrong item, damaged, overcharged, behaviour, payment). This opens a ticket. If it is raised inside the hold window, the agent's transfer stays held.
- **FR-T6** Refunds can be automatic (expiry, cancel, unused buffer) or admin-approved (disputes).

### 2.5 Admin (web console, Phase 1.5)
- **FR-M1** CRUD for campus points + the distance matrix (with a symmetry check).
- **FR-M2** Versioned pricing config.
- **FR-M3** Dispute queue: view the order timeline, chat and bill photo; actions: refund (full/partial), release/reverse the transfer, strike/ban the user.
- **FR-M4** User search, ban/unban, force sign-out.
- **FR-M5** Dashboards: orders/hour, acceptance time, expiry rate, GMV, refunds.

## 3. Non-functional requirements → measurable targets

| NFR (PDF §4) | Target | How it's checked |
|---|---|---|
| Performance | API p95 < 300 ms, p99 < 800 ms (excluding Razorpay calls); status → push delivered p95 < 3 s | k6 load test, APM |
| Availability | 99.9% monthly for the API; with zero-downtime deploys | Uptime monitor, rolling deploys |
| Scalability | 20k users per college, 50 colleges; 50 accepts/sec peak on one hot request | Load test "thundering accept" |
| Reliability | **0** double assignments; **0** orders broadcast without captured payment; **0** money lost in reconciliation | DB constraints + daily reconciliation report |
| Security | OWASP MASVS L1 + ASVS L2; no PII in pushes/logs; data at rest encrypted | Pen-test checklist, log scrubbing tests |
| Usability | Create + pay a request in ≤ 45 s, ≤ 6 taps after the first time | Usability test with 5 students |
| Maintainability | Feature-packaged code, > 70% unit coverage on pricing/lifecycle/payment | CI gates |
| Compatibility | Android 8+ (API 26), iOS 16+; works on 2G/3G (requests ≤ 5 KB, retries, cache) | Device matrix, network-link conditioner |

## 4. Scope

### MVP (Phase 1)
Onboarding, Google + phone auth, campus points, fare quotes, create/pay/cancel request, broadcast, accept, pickup (with bill), handover OTP, Route transfers with hold, automatic refunds, push for each status, Live Activities (iOS) + Live Updates (Android 16+, fallback below), chat (text only), ratings, issue reporting, a minimal admin console, a single college.

### Phase 2
Multiple agents batching orders, scheduled requests, image messages in chat, agent live GPS (opt-in) for ETA, tips, promo codes, multi-college self-serve onboarding, a canteen partner menu integration, web admin analytics, masked voice calls (e.g. Exotel).

### Out of scope
Cash on delivery (it breaks escrow and the OTP trust model), deliveries outside campus, delivery by non-students.
