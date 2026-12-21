# Campus Delivery App: System Design & UI/UX Plan

> Status: **Draft v1** · Last updated: 2026-12-04 · Scope: SASTRA (`@sastra.ac.in`) pilot, designed so more colleges can be added later

This folder holds the complete technical and product plan for the Campus Delivery App described in
`CampusDeliveryApp _Project Documentation.pdf`. Each document stands on its own. Read them in order the first time.

## Index

| # | Document | What it answers |
|---|---|---|
| 01 | [Requirements & Scope](01-requirements-and-scope.md) | What exactly are we building, what counts as "done", MVP vs later |
| 02 | [System Architecture](02-system-architecture.md) | The components, how they talk, and where they run |
| 03 | [Auth & Onboarding](03-auth-and-onboarding.md) | Google sign-in, the SASTRA-only gate, phone OTP, sessions |
| 04 | [Fare & Pricing](04-fare-and-pricing.md) | How the distance, fare, convenience fee and commission are calculated |
| 05 | [Delivery Lifecycle](05-delivery-lifecycle.md) | State machine, first-accept-wins, cancel/expire, handover OTP |
| 06 | [Payments (Razorpay)](06-payments-razorpay.md) | Checkout, verification, webhooks, Route escrow, refunds, reconciliation |
| 07 | [Notifications & Live Activities](07-notifications-and-live-activities.md) | FCM, iOS Live Activities, Android 16 Live Updates |
| 08 | [Chat & Realtime](08-chat-and-realtime.md) | Masked chat, live status over WebSocket |
| 09 | [Data Model](09-data-model.md) | PostgreSQL schema, constraints, indexes |
| 10 | [API Spec](10-api-spec.md) | REST + WebSocket contract, error model, idempotency |
| 11 | [Security & Loophole Register](11-security-and-loopholes.md) | Threat model and every known abuse path with its mitigation |
| 12 | [Scalability & Reliability](12-scalability-reliability.md) | Bottlenecks, caching, background jobs, load-test targets |
| 13 | [UI/UX Design](13-ui-ux-design.md) | Design system, every screen and state, wireframes |
| 14 | [Frontend Architecture](14-frontend-architecture.md) | React Native structure, libraries, offline handling, native modules |
| 15 | [DevOps & Environments](15-devops-environments.md) | dev/staging/prod, CI/CD, secrets, monitoring, store release |
| 16 | [Roadmap](16-roadmap.md) | Milestones and their order |
| 17 | [Traffic, caching and resilience](17-traffic-caching-and-resilience.md) | Polling, caching, rate limits |
| 18 | [Print files](18-print-files.md) | Xerox PDF uploads, limits and expiry |

## Key decisions (ADR summary)

| ID | Decision | Why | Alternatives rejected |
|---|---|---|---|
| ADR-01 | **Modular monolith** in Spring Boot (packages: `auth`, `delivery`, `payment`, `notification`, `admin`, `chat`, `pricing`) | Small team, one DB, strong transactions for money and assignment. Can be split later along these package lines | Microservices: too much operational load and distributed-transaction risk |
| ADR-02 | **Firebase Auth for identity only**; Spring Boot verifies the Firebase ID token on every request | Free Google and phone sign-in, automatic token refresh, no password storage | Our own JWT issuer (more code and risk) |
| ADR-03 | **College domain enforced on the server** (`email_verified` + domain in the `college_domain` table), plus a Firebase blocking function | The client-side `hostedDomain` hint can be bypassed | Client-only check |
| ADR-04 | **Phone verified with Firebase Phone OTP**, linked to the Google user; the backend reads the phone only from the token claim | Stops fake numbers; the number can't be spoofed in a request body | Unverified number entry |
| ADR-05 | **Fixed campus points + curated walking-distance matrix** | Deterministic, free, can't be gamed, works offline, matches real campus paths | Google Routes API (costly, inaccurate inside campus, spoofable pins) |
| ADR-06 | **Server-signed fare quotes** (`quote_id`, 5-minute TTL) | The client never sends a price, so no price tampering | Client computes the fare |
| ADR-07 | **First-accept-wins with an atomic conditional UPDATE in PostgreSQL** | Correct under any concurrency, no distributed lock needed | Redis lock as the source of truth |
| ADR-08 | **Razorpay Orders + Route linked accounts; transfer created at handover with `on_hold`** | Real escrow. The agent's money never sits in a wallet we run; the dispute window comes built in | Our own wallet + RazorpayX (pooled-funds compliance burden) |
| ADR-09 | **Item buffer of up to 15% + bill photo + automatic partial refund** | Handles real canteen bills honestly; the agent is never short | Exact menu (upkeep burden) |
| ADR-10 | **Transactional outbox** for all push, Live Activity and broadcast side effects | Status changes and notifications can never drift apart; API calls never block on FCM/APNs | Sending inside the request thread |
| ADR-11 | **Live Activities: native ActivityKit (iOS) + `NotificationCompat.ProgressStyle` promoted ongoing (Android 16+) with a fallback** | The real native surfaces on both platforms | A plain notification only |
| ADR-12 | **Handover OTP shown only inside the requester's app**, never on the lock screen, Live Activity or in a push | A lock screen can be seen by the agent standing in front of you | OTP in the notification |

## Traceability: PDF → plan

| PDF section | Requirement | Covered in |
|---|---|---|
| 2.1 | Create request with item, pickup, drop | 05, 13 (Create Request), 10 |
| 2.2 / 3.3 | Notify all agents in the same college | 07 (topic broadcast), 12 |
| 2.3 / 3.3 / NFR-4 | First agent to accept wins; only one agent | 05 (atomic accept), 09 (partial unique index), 11 |
| 2.4 | Requester gets agent details | 05, 13 (Tracking) |
| 2.6 | One-time code at handover | 05 (Handover OTP), 11 |
| 2.7 | Agent earnings + platform commission | 04, 06 (Route transfers) |
| 3.1 | College email sign-up + phone | 03 |
| 3.2 | Food / parcels / essentials; cancel | 04, 05 |
| 3.3 | Current delivery, history, earnings | 13 (Agent mode), 10 |
| 3.4 | Cancelled / Expired are final; agent cancel before pickup re-opens | 05 |
| 3.5 | UPI/card via Razorpay; food prepay + reimbursement | 06 |
| 3.5 | Chat without exposing phones | 08 |
| 3.5 | Push for every status change | 07 |
| 3.5 | Ratings, reviews, issues, refunds | 05, 06, 13 |
| 4 | NFRs (performance, availability, scale, security, weak network) | 01, 11, 12, 14 |
| 5 | Stack: RN CLI, Spring Boot, PostgreSQL, Redis, Razorpay | 02, 14 |
| 6 | Play Store / App Store, dev/staging/prod, GitHub Actions | 15 |
| 7 | Commission + platform fee | 04 |
| 8 | Feature-based code organisation | 02, 14 |
| Extra (this request) | Onboarding, Google login (SASTRA only), Live Activities, payment progress UI | 03, 07, 06, 13 |

## Glossary

- **Requester**: the student who posts a delivery request.
- **Agent**: a student who has finished KYC and delivers requests.
- **Campus point**: an admin-defined named location (e.g. "Main Gate", "Canteen A", "Hostel V").
- **Quote**: a server-calculated, time-limited fare breakdown, referenced by `quote_id`.
- **Item hold**: the money prepaid for the goods (estimate × 1.15) for food and essentials orders.
- **Route / linked account**: Razorpay's marketplace feature that splits a payment to a sub-merchant (the agent).
- **Handover OTP**: the 4-digit code the requester tells the agent, who enters it to finish the delivery.
- **Live Activity / Live Update**: the system lock-screen surface for an ongoing task (iOS Dynamic Island & Lock Screen; Android 16 promoted notification / status-bar chip).
