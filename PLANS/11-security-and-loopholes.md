# 11 · Security & Loophole Register

## 1. Threat model (STRIDE summary)

| Asset | Threats | Primary controls |
|---|---|---|
| Identity (college-only community) | Spoofing via personal Gmail, forged tokens | Blocking function + server domain check, Firebase signature verification, App Check |
| Money (payments, transfers, refunds) | Tampering with price, replayed callbacks, forged webhooks, double refunds | Signed quotes, HMAC verification, idempotency + unique constraints, ledger + reconciliation |
| Assignment integrity | Race conditions, self-assignment | Atomic conditional UPDATE, partial unique index, CHECK constraint |
| Handover proof | OTP leakage or brute force | In-app-only OTP, hashed, 5 attempts, never in pushes |
| PII (phone, email, room) | Exposure in chat, logs, pushes, IDOR | Masking, role-shaped responses, 404 for others, log scrubbing |
| Availability | Spam, SMS pumping, DoS | Rate limits, App Check, WAF, quotas |

## 2. Loophole register

| # | Loophole / abuse | Mitigation | Test idea |
|---|---|---|---|
| L1 | Non-SASTRA user signs in (personal Gmail, other college) | `hostedDomain` hint (UX) + `beforeUserCreated` blocking function + **server** `email_verified` & domain check on every request | Sign in with gmail.com → 403 `DOMAIN_NOT_ALLOWED`, no user row |
| L2 | Token from another Firebase project / forged token | Admin SDK verifies `aud`/`iss` = our project id and signature | Token from a dev project against prod → 401 |
| L3 | Fake or someone else's phone number | Firebase SMS OTP; phone read only from the token claim; unique `phone_e164` | Body containing a phone is ignored; duplicate link → 409 |
| L4 | SMS pumping (bots triggering OTPs to premium numbers) | App Check enforced, Firebase SMS region policy = India only, Firebase quotas, client resend timer | Configure SMS region policy; attempt a +44 number → blocked |
| L5 | Client tampers with fare/amount | Server quote, `quote_id` only, Razorpay order amount set by the server, verify checks the captured amount equals the expected amount | Modify the app to send a lower amount → ignored |
| L6 | Quote reused after a price change / replayed | Quote is single-use (`GETDEL`), 5-minute TTL, bound to the user | Two parallel creates with the same quote → one 201, one 410 |
| L7 | Two agents accept at the same instant | Atomic `UPDATE … WHERE status='OPEN'` | 200 concurrent accepts in a load test → exactly 1 success |
| L8 | One agent holds many jobs | Partial unique index (one active job) | Accept two in parallel → one `AGENT_BUSY` |
| L9 | Requester accepts their own request (self-delivery to farm payouts) | `requester_id <> agent_id` in the UPDATE + table CHECK | Self-accept → 409 |
| L10 | Collusion: two friends create fake orders to farm earnings/promos | No platform subsidies at launch (the requester pays more than the agent earns, so farming loses money); later: velocity rules on repeated pairs (> 5 deliveries/week between the same pair → review), device fingerprint + same-device detection | Analytics alert on pair frequency |
| L11 | Payment success faked on the client | Server-side signature HMAC + fetch payment from Razorpay | Call `/verify` with a fake signature → 400 |
| L12 | Replayed / duplicate webhook | `webhook_event.event_id` PK, idempotent handlers | Replay the same event 10× → one state change |
| L13 | Forged webhook | `X-Razorpay-Signature` on the raw body, constant-time compare, secret in vault | Unsigned POST → 400 + alert |
| L14 | Paid but app crashed / lost callback → request stuck | Webhook + reconciliation job every 5 min + client resumes `PendingConfirmation` | Kill app after payment → order becomes OPEN within 5 min |
| L15 | Late capture after the user cancelled | Capture handler checks the state → auto refund (`LATE_CAPTURE`) | Simulate in Razorpay test mode |
| L16 | Double refund / refund > paid | `UNIQUE(request_id, kind)`, sum check in the service + DB trigger | Retry the refund job twice → one refund |
| L17 | Transfer created twice (worker retry after timeout) | `UNIQUE(request_id, kind)` + query existing transfers by notes before a retry | Kill the worker mid-call → only one transfer |
| L18 | OTP seen by the agent on the requester's lock screen / notification | OTP never in pushes, Live Activities, chat; in-app "tap to reveal" only; `FLAG_SECURE` on the OTP screen (Android) | Inspect all push payloads in tests for the `otp` field |
| L19 | Agent brute-forces the OTP | 4 digits, 5 attempts total, then DISPUTED; per-minute rate limit | 6th attempt → `OTP_LOCKED` |
| L20 | Agent marks delivered without delivering | Only a correct OTP completes; hold window lets the requester dispute; transfer on hold | — |
| L21 | Requester claims "not delivered" after giving the OTP | The OTP is proof of handover; dispute review with chat + timestamps; repeated false claims → strikes/ban | Ops playbook |
| L22 | Agent inflates the bill | Bill photo required; reimbursement capped at the item hold; requester sees the bill photo and can dispute inside the hold window; transfer is reversible while on hold; outliers flagged (bill > estimate by > 10% often) | Bill > cap → top-up flow only |
| L23 | Requester sets a low estimate so the agent pays out of pocket | Agent can decline at the counter with `PRICE_MISMATCH` (no strike), or request a top-up the requester must pay before pickup | — |
| L24 | Agent no-show after accepting | SLA nudges at 25/45 min, agent cancel → re-open; strikes → suspension | Timer tests |
| L25 | Requester no-show at handover | "I've arrived" + 2 pushes + chat, 10-minute timer → DISPUTED; for food, the agent is paid (requester pays); repeat offenders get strikes | — |
| L26 | Chat used to share numbers / UPI to go off-platform | Server-side masking of phone/UPI/links; no phone in the profile; ToS clause | Message "call 98765 43210" → masked |
| L27 | Request spam / fake requests | Payment before broadcast (costs money to spam); max 3 active; 10 creates/hour; strikes for repeated cancels | — |
| L28 | Cancellation abuse by requesters (cancel after the agent walked) | Cancel fee after accept goes to the agent; no cancel after pickup | — |
| L29 | IDOR: reading another user's request/chat by id | ULID ids (not sequential) + ownership check in every query + `404` for non-participants + STOMP subscription interceptor | Automated authorisation tests per endpoint |
| L30 | Banned/graduated user still has a valid token | Redis denylist checked on each request + `revokeRefreshTokens` + WebSocket disconnect | Ban during an active socket → disconnected within 1 s |
| L31 | Stale Live Activity / push tokens leak updates to the wrong device | Tokens deleted on sign-out, APNs/FCM error cleanup, tokens bound to the user + request | Sign out → no further LA pushes |
| L32 | Modified/rooted app or emulator automation (e.g. auto-accept bots) | App Check (Play Integrity / App Attest) on accept; rate limit; detect sub-200 ms accept bursts | — |
| L33 | Agent provides someone else's bank account / PAN | Razorpay KYC matches PAN name ↔ bank account name; legal name must match the Google display name loosely (manual review if not) | — |
| L34 | Price changes between quote and payment | The quote locks the price; a new quote is needed after 5 min; "Price updated" sheet | — |
| L35 | Pickup photo reused / fake | Camera-only capture (no gallery) in the MVP, EXIF timestamp checked ±30 min, image hash stored to detect reuse | — |
| L36 | Chargeback after delivery | Transfer still on hold → freeze; after settlement, Route reversal from the linked account if allowed, else platform absorbs + agent flagged | — |
| L37 | Secrets leaked from the app bundle | No secrets in the app (only Razorpay `key_id`, Firebase config, which are public by design); everything else is server-side | Secret scanning in CI |

## 3. Application security baseline
- TLS 1.2+ only, HSTS; certificate pinning **not** used (risky with rotations); App Check covers client integrity instead.
- Input validation with Bean Validation on every DTO; length limits on every string field.
- SQL only through JPA/parameterised queries; no string-built SQL.
- Logs: a JSON structured logger with a scrubber that removes `phone`, `email`, `otp`, `pan`, `account_number`, `Authorization`.
- PII encryption: `drop_detail`, `otp_cipher` with AES-GCM via KMS envelope keys.
- Admin: Firebase custom claim `role=admin` + IP allow-list + MFA on the Google account + audit log for every admin action.
- Dependencies: Renovate + OWASP Dependency-Check / Snyk in CI; container image scanning (Trivy).
- Mobile: Hermes bytecode, ProGuard/R8 on Android, no sensitive data in AsyncStorage (MMKV with encryption for cached data, Keychain/Keystore for anything secret), `FLAG_SECURE` on OTP and payment result screens, jailbreak/root → warn only.
- Privacy: DPDP Act consent screen (part of onboarding: "We use your email and phone to…"), a privacy policy link, data export/delete.
- Pen-test before public launch (OWASP MASVS L1 checklist + API ASVS L2).
