# 16 · Roadmap

Durations assume a team of 2 mobile + 2 backend + 1 designer (part-time). They are estimates to sequence work, not commitments.

| Milestone | Scope | Exit criteria |
|---|---|---|
| **M0 · Foundations (wk 1–2)** | Repo structure (doc 14), theme tokens, navigation shell with auth gate; Spring Boot skeleton with feature packages, Flyway, Testcontainers, CI pipelines; Firebase projects ×3; Razorpay test account + **apply for Route activation** (approval takes time, so start now); **native-library spike on RN 0.88 New Architecture** (firebase, google-signin, razorpay, mmkv, vision-camera) | All spikes build on both platforms; CI green |
| **M1 · Identity (wk 3–4)** | Onboarding, Google sign-in, blocking function, `/me/bootstrap`, phone OTP + link + sync, profile setup, permissions, ban/denylist | A non-SASTRA account is rejected at both layers; phone uniqueness proven by a test |
| **M2 · Campus & pricing (wk 4–5)** | Campus points + distance matrix + admin CRUD (minimal), pricing config, FareCalculator + tests, quotes | All doc 04 examples pass as tests; ops have measured the top 20 routes |
| **M3 · Requests & payments (wk 5–8)** | Create request, Razorpay order/checkout/verify, webhooks, reconciliation, payment progress UI, cancel/expire + refunds, outbox | E2E: pay → OPEN; kill-app-after-pay recovers; duplicate webhooks harmless |
| **M4 · Agents (wk 7–10)** | Route linked account onboarding + KYC webhooks, online/presence, FCM topic broadcast, feed + WebSocket, atomic accept, pickup + bill upload + top-up, handover OTP, transfers with hold, buffer refund, earnings | Thundering-accept load test passes; money invariant holds for 1,000 simulated orders |
| **M5 · Live & trust (wk 9–12)** | iOS widget extension + LA module + APNs sender; Android LiveUpdate module + native FCM service; chat (STOMP + masking); ratings; issue reports; admin dispute queue | LA/Live Update works with the app killed on a real iPhone and an Android 16 device |
| **M6 · Hardening (wk 12–14)** | Load + chaos tests, security review/pen-test, accessibility pass, store submissions, runbooks, CA review of GST setup | Doc 12 SLOs met in staging; store approvals |
| **Pilot (wk 15–18)** | 1–2 hostels + 2 canteens, 30 vetted agents, daily ops review | > 85% acceptance within 10 min, 0 money mismatches |
| **Launch** | Whole SASTRA campus | |
| **Phase 2** | Batching, scheduled requests, opt-in GPS ETA, tips, promo codes, canteen menu integration, multiple colleges, masked calling | |

## Critical path & long lead items
1. **Razorpay Route activation** for the business account (KYC of the company/LLP or proprietor, website, policies). Start in M0.
2. **Business entity + GST registration + bank account** for live Razorpay keys.
3. **Apple Developer + Google Play accounts** under the organisation (D-U-N-S needed for an organisation Apple account).
4. **SASTRA administration buy-in** (campus access for agents, canteen cooperation, official approval to use the name and domain).
5. Firebase Identity Platform upgrade (blocking functions) on the Blaze plan.

## Open questions to confirm with stakeholders
- Exact pricing numbers (doc 04 defaults are a starting point; validate with a student survey).
- Hold window length (2 h proposed) vs agent cash-flow expectations.
- Whether girls' and boys' hostel access rules restrict which agents can drop where (could become a `drop restrictions` rule per campus point + agent gender opt-in).
- Canteen hours → pickup point availability windows.
