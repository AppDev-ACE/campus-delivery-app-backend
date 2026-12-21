# Campus Delivery App: API Documentation (Frontend Guide)

Base URL (local): `http://localhost:8081`

There are **two API surfaces**:

| Surface | Prefix | Auth | Status |
|---|---|---|---|
| **Main app API** | `/v1/...` | Firebase ID token (Bearer) | The real product API. Build the app on this. |
| **Legacy / test API** | `/api/...` | None | Email+password demo auth, test records, health check. Not used by the main app flow. |

Money is always **integer paise** (₹1 = 100 paise) in fields named `...Paise`. IDs are UUID strings. Timestamps are ISO-8601 UTC (`2026-12-06T10:15:30Z`).

---

## Table of contents

1. [Conventions (read first)](#1-conventions-read-first)
2. [Onboarding sequence](#2-onboarding-sequence-what-the-app-does-after-login)
3. [Errors](#3-errors)
4. [Config](#4-config)
5. [Me / profile / devices](#5-me--profile--devices)
6. [Campus & quotes](#6-campus--quotes)
7. [Requests (requester side)](#7-requests-requester-side)
8. [Payments](#8-payments)
9. [Agent onboarding & presence](#9-agent-onboarding--presence)
10. [Agent job actions](#10-agent-job-actions)
11. [Uploads (bill photo)](#11-uploads-bill-photo)
12. [Chat](#12-chat)
13. [Admin endpoints](#13-admin-endpoints)
14. [Legacy `/api` endpoints](#14-legacy-api-endpoints)
15. [Request status lifecycle](#15-request-status-lifecycle)
16. [Dev-only / server-only endpoints](#16-dev-only--server-only-endpoints)

---

## 1. Conventions (read first)

### 1.1 Authentication

Every `/v1/*` call needs:

```
Authorization: Bearer <Firebase ID token>
```

- Sign in with **Google** through Firebase using a college email (the domain must be on the server's allowed-college list; the Firebase token must have `email_verified = true`).
- Get a fresh ID token before calls (Firebase SDK `getIdToken()`); a `401 TOKEN_EXPIRED` means refresh and retry.
- **Public** (no token): `GET /v1/config/app`, `/v1/webhooks/*`, `/v1/uploads/local/*`, `/v1/dev/*`.

### 1.2 Idempotency-Key (required on writes)

**Every `POST`, `PATCH` and `DELETE` under `/v1` (except public ones) must send:**

```
Idempotency-Key: <fresh UUID/ULID, max 64 chars>
```

- Generate **one key per user action** and **reuse the same key when retrying** that action (network timeout, etc.).
- Same key + same body → server replays the original response (header `Idempotent-Replayed: true`).
- Same key + different body/endpoint → `422 IDEMPOTENCY_MISMATCH`.
- Original still running → `409 REQUEST_IN_PROGRESS` (retry in a second).
- Missing → `400 IDEMPOTENCY_KEY_REQUIRED`.
- 5xx responses are not stored, so retrying with the same key is safe.

### 1.3 Standard headers

```
Authorization: Bearer <token>
Idempotency-Key: <uuid>          (POST/PATCH/DELETE)
Content-Type: application/json   (when sending a body)
```

### 1.4 Gates (the order the server enforces)

For any `/v1` path **outside** `/v1/me*`, the user must have a row created via `POST /v1/me/bootstrap` → else `403 BOOTSTRAP_REQUIRED`.

Banned/deleted → `403 USER_BANNED`; suspended → `403 USER_SUSPENDED`.

### 1.5 Rate limits (per user, 429 `RATE_LIMITED` with a `Retry-After` header in seconds)

| Endpoint | Limit |
|---|---|
| `POST /v1/quotes` | 30 / min |
| `POST /v1/requests` | 10 / hour |
| `POST /v1/requests/{id}/accept` | 30 / min |
| `POST /v1/requests/{id}/handover` | 10 / min |
| `GET /v1/requests/{id}/otp` | 10 / min |
| `POST /v1/payments/verify` | 20 / min |
| `POST /v1/chats/{id}/messages` | 20 / min |
| `PUT /v1/chats/{id}/images/{id}`, `PUT /v1/requests/{id}/attachments/{id}` | 10 / min |
| every other `GET` (reads, polling) | 300 / min |
| every other write | 60 / min |
| signed-out calls | 60 / min per client IP |

Clients should poll only the screen in view and pause for `Retry-After` after a 429 (see PLANS/17).

### 1.6 Enums

- `category`: `FOOD`, `PARCEL`, `ESSENTIALS`, `OTHER`. `FOOD` and `ESSENTIALS` carry an item cost (estimate, hold, bill photo at pickup).
- `sizeClass`: `SMALL`, `MEDIUM`, `BULKY`.
- Request `status`: see [section 15](#15-request-status-lifecycle).

---

## 2. Onboarding sequence (what the app does after login)

```
1. Google sign-in (Firebase)                       → ID token
2. POST /v1/me/bootstrap                           → creates/loads user + gates
3. GET  /v1/campus/locations                       → pick default drop
4. PATCH /v1/me { displayName, defaultDropLocationId, phone } → profileComplete = true
```

Use the gate flags returned by bootstrap / `GET /v1/me` to decide which screen to show:

```json
{
  "user": { "id": "uuid", "email": "a@college.edu", "phone": "+919876543210",
            "displayName": "Asha K", "photoUrl": "https://...",
            "defaultDropLocationId": "uuid|null", "ratingAvg": 4.8, "ratingCount": 12,
            "status": "ACTIVE" },
  "profileComplete": true,
  "admin": false,
  "agentStatus": "NOT_STARTED"
}
```

`agentStatus` is the agent KYC status: `NOT_STARTED` or whatever KYC status the payment provider returns (an agent can go online only when it is `ACTIVATED`).

> **No mobile OTP.** The app does not verify phone numbers. There is no SMS OTP step and no phone-sync endpoint. The user types their number and it is saved with `PATCH /v1/me` (`phone`). `user.phone` is `null` until they do, and the number is unverified.

---

## 3. Errors

All `/v1` errors are `application/problem+json`:

```json
{
  "type": "https://docs.campusdelivery.app/errors/INVALID_STATE",
  "title": "Conflict",
  "status": 409,
  "code": "INVALID_STATE",
  "detail": "You can only cancel before pickup",
  "traceId": "c0a8..."
}
```

**Switch on `code`** (stable), show `detail` where friendly. Log `traceId` for support.

| HTTP | `code` | Meaning / what to do |
|---|---|---|
| 400 | `VALIDATION_FAILED` | Bad body/params. `detail` lists `field: message; ...` |
| 400 | `IDEMPOTENCY_KEY_REQUIRED` | Add the header |
| 400 | `SIGNATURE_INVALID` / `PAYMENT_MISMATCH` | Payment verification failed |
| 401 | `UNAUTHENTICATED` | Missing/invalid token → sign in again |
| 401 | `TOKEN_EXPIRED` | Refresh Firebase token, retry |
| 403 | `DOMAIN_NOT_ALLOWED` | Not a college Google account |
| 403 | `BOOTSTRAP_REQUIRED` | Call `/v1/me/bootstrap` |
| 403 | `USER_BANNED` / `USER_SUSPENDED` | Block the app |
| 403 | `KYC_REQUIRED` | Agent must finish onboarding / activation |
| 403 | `AGENT_SUSPENDED` | Agent mode paused until the date in `detail` |
| 403 | `FORBIDDEN` | Admin-only endpoint |
| 404 | `NOT_FOUND` | Doesn't exist **or you aren't a participant** (no info leak) |
| 405 | `METHOD_NOT_ALLOWED` | |
| 409 | `INVALID_STATE` | Action not allowed in the request's current status |
| 409 | `TOO_MANY_ACTIVE` | Max 3 active requests |
| 409 | `ALREADY_TAKEN` | Agent lost the race / already cancelled this one |
| 409 | `AGENT_OFFLINE` / `AGENT_BUSY` / `SELF_ACCEPT` | Accept preconditions |
| 409 | `ACTIVE_ORDER` | Can't delete account with active orders |
| 409 | `ALREADY_RATED` / `ALREADY_ONBOARDED` / `CHAT_CLOSED` | |
| 409 | `REQUEST_IN_PROGRESS` | Idempotent original still running |
| 410 | `QUOTE_EXPIRED` | Quote > 5 min old or already used; fetch a new one |
| 422 | `ROUTE_NOT_SUPPORTED` | No delivery between those points |
| 422 | `BILL_TOO_HIGH` | Bill above allowed top-up |
| 422 | `NOT_AT_PICKUP` | The agent's position is clearly away from the pickup point. Go there, then confirm pickup |
| 422 | `OTP_INVALID` | Wrong handover code |
| 422 | `UNDERAGE` | Agent < 18 |
| 422 | `IDEMPOTENCY_MISMATCH` | Same key, different request |
| 423 | `OTP_LOCKED` | Too many wrong codes (5); order goes to DISPUTED |
| 429 | `RATE_LIMITED` | Back off per `Retry-After` |
| 503 | `STORAGE_NOT_CONFIGURED` / `OTP_UNAVAILABLE` | Server-side issue |
| 500 | `INTERNAL` | Retry; report `traceId` |

Payment verify can also return **`202 PAYMENT_PENDING`** (see [section 8](#8-payments)).

---

## 4. Config

### `GET /v1/config/app`  (public)

Call at launch; block the app if its version is older than `minSupportedVersion`.

Response `200`:
```json
{ "minSupportedVersion": "1.0.0" }
```

---

## 5. Me / profile / devices

### `POST /v1/me/bootstrap`
Create-or-load the user from the token. Safe to call on every launch (idempotent). No body.

Response `200`: the gates object from [section 2](#2-onboarding-sequence-what-the-app-does-after-login).
Errors: `403 USER_BANNED`.

### `GET /v1/me`
Current gates + profile. Response: gates object.

### `PATCH /v1/me`
Update profile. Send any subset.

Request:
```json
{ "displayName": "Asha K", "defaultDropLocationId": "uuid", "phone": "9876543210", "gender": "FEMALE" }
```
| Field | Type | Rules |
|---|---|---|
| `displayName` | string | 1–60 chars |
| `defaultDropLocationId` | uuid | must be an active campus location usable as drop |
| `phone` | string | Indian mobile: 10 digits starting 6–9, optionally prefixed `+91`. Stored as `+91XXXXXXXXXX` (returned as `user.phone`). Not OTP-verified. Omit to keep the current number |
| `gender` | string | `FEMALE`, `MALE`, `OTHER` or `UNDISCLOSED`. Returned as `user.gender` (`null` until set). Omit to keep the current value |

Response `200`: gates object. Errors: `400 VALIDATION_FAILED`, `409 PHONE_IN_USE` (number already linked to another account).

### `DELETE /v1/me`
Delete account (anonymises PII). No body. Response `204`.
Error: `409 ACTIVE_ORDER` if any active/disputed order exists.

### `POST /v1/devices`  (register push token)
Request:
```json
{ "platform": "ios", "token": "<FCM token>", "appVersion": "1.2.0" }
```
| Field | Rules |
|---|---|
| `platform` | `ios` or `android` (required) |
| `token` | required, ≤ 4096 chars |
| `appVersion` | optional, ≤ 32 chars |

Response `204`. Call on login and whenever the FCM token refreshes.

Pushes carry string `data`: `type` (`REQUEST_UPDATE`, `CHAT`, `RATE_AGENT` or `KYC`), and for all but `KYC` also `requestId`, `status`, `version` and `role` (`REQUESTER` or `AGENT`, the recipient's side of the order). `RATE_AGENT` goes to the requester 10 min after handover, unless they have already rated. Chat pushes include `chatMessageId` and go to the other participant’s devices. The app suppresses the in-app banner only while the matching conversation is open. The server only logs pushes until `FIREBASE_SERVICE_ACCOUNT_FILE` is set.

### `GET /v1/notifications`
The pushes sent to the caller, newest first, for the list behind the Home bell. `?limit=` 1–100, default 50.
```json
{ "items": [ { "id": "uuid", "title": "Agent assigned", "body": "Ravi is picking up your order",
               "data": { "type": "REQUEST_UPDATE", "requestId": "uuid", "status": "ACCEPTED", "role": "REQUESTER" },
               "createdAt": "2026-12-19T08:00:00Z", "read": false } ],
  "unread": 1 }
```
`data` is the push's own `data`, so a tap opens the same page as tapping the push. `createdAt` is when the event happened, so a retried push keeps its place. Each push is listed when it is sent (a rating reminder only if it is still sent). Agent topic broadcasts (new request, taken) are not listed. Rows are removed after 90 days and when the account is deleted.

### `POST /v1/notifications/read`
Marks all of the caller's notifications read. Response `204`.

### `DELETE /v1/devices/{token}`
Unregister on logout. `{token}` = the FCM token (URL-encode it). Response `204`.

### `POST /v1/live-activities`  (iOS Live Activity / Android equivalent push tokens)
Request:
```json
{ "requestId": "uuid", "platform": "ios", "kind": "UPDATE", "token": "<push token>", "deviceToken": "<FCM token>" }
```
| Field | Rules |
|---|---|
| `requestId` | required for `UPDATE`; optional for `START` |
| `platform` | `ios` / `android` |
| `kind` | `UPDATE` or `START` |
| `token` | ≤ 4096 chars |
| `deviceToken` | the phone's FCM registration token (≤ 4096 chars). FCM needs it next to the ActivityKit token, so iOS cards are only pushed when it is sent. A new `START` token replaces the phone's old one. |

The requester's order card starts when an agent accepts (push-to-start on iOS 17.2+, a data message on Android), follows each stage, and ends on delivery, cancellation or expiry. Agents never get a card.

Response `204`. Errors: `404 NOT_FOUND` if you're not on that request.

### `DELETE /v1/live-activities/{token}`
Response `204`.

---

## 6. Campus & quotes

### `GET /v1/campus/locations`
Campus points grouped by zone. Cacheable (5 min, ETag). No params.

Response `200`:
```json
{
  "zones": [
    { "zone": "Main Gate",
      "locations": [
        { "id": "uuid", "name": "Gate 1 Canteen", "type": "CANTEEN",
          "isPickup": true, "isDrop": false, "lat": 10.123, "lng": 78.456 }
      ] }
  ]
}
```
Use `isPickup` locations in the pickup picker and `isDrop` in the drop picker.

### `POST /v1/quotes`
Get a price. The returned `quoteId` is **single-use and valid 5 minutes**, and is required to create a request.

Request:
```json
{
  "pickupId": "uuid",
  "dropId": "uuid",
  "category": "FOOD",
  "sizeClass": "SMALL",
  "itemEstimatePaise": 25000
}
```
| Field | Rules |
|---|---|
| `pickupId` | required, active pickup point |
| `dropId` | active drop point, different from pickup. Send this or `dropCoordinates` |
| `dropCoordinates` | `{"lat":10.7286,"lng":79.0188}` from the requester's current location. Must be within 150 m of an active campus drop point. Send this or `dropId` |
| `category` | required, enum |
| `sizeClass` | required, enum |
| `itemEstimatePaise` | **required for FOOD/ESSENTIALS** (> 0, ≤ server max); **must be omitted/0 for PARCEL/OTHER** |

Response `200`:
```json
{
  "quoteId": "uuid",
  "expiresAt": "2026-12-06T10:20:00Z",
  "distanceM": 850,
  "pricingVersion": 3,
  "breakdown": {
    "deliveryFeePaise": 3000,
    "convenienceFeePaise": 500,
    "itemHoldPaise": 27500,
    "totalPaise": 31000,
    "lines": [ { "label": "Delivery fee (850 m)", "paise": 3000 },
               { "label": "Convenience fee", "paise": 500 } ]
  }
}
```
Render `lines` as the fare breakdown; `totalPaise` is what the user will pay. (`itemHoldPaise` = item estimate + buffer, held until the real bill.)

For GPS quotes, `dropArea` names the nearby campus point used for pricing and access restrictions. The quote locks the exact pin for order creation. `GET /v1/requests/{id}` returns `dropCoordinates` to the requester and, once picked up, to the assigned agent. The feed, order lists, and mutation responses carry only the nearby campus point and `dropUsesCurrentLocation`.

Errors: `400 VALIDATION_FAILED`, `422 ROUTE_NOT_SUPPORTED`, `422 DROP_OUTSIDE_CAMPUS`.

---

## 7. Requests (requester side)

### `POST /v1/requests`  (create + start payment)
Request:
```json
{
  "quoteId": "uuid",
  "title": "2 veg biryani",
  "description": "Less spicy please",
  "quantity": 1,
  "notes": "Call at the gate",
  "deliverBy": "2026-12-06T12:00:00Z",
  "dropDetail": "Hostel B, Room 214",
  "parcel": { "courier": "Amazon", "nameOnLabel": "Asha K", "trackingLast4": "A1B2" }
}
```
| Field | Rules |
|---|---|
| `quoteId` | required, unexpired, yours, unused |
| `title` | required, ≤ 80 |
| `description` | optional ≤ 500 |
| `quantity` | optional 1–50 (default 1) |
| `notes` | optional ≤ 300 |
| `deliverBy` | optional, ≥ 15 min from now |
| `dropDetail` | optional ≤ 120 (room/hostel; shown to agent only after pickup) |
| `parcel` | **required for category PARCEL** (courier, nameOnLabel, trackingLast4 = exactly 4 alphanumerics) |

Response `201`:
```json
{
  "request": { "...request object (see 7.3)...": "", "status": "PAYMENT_PENDING" },
  "payment": {
    "razorpayOrderId": "order_Abc123",
    "keyId": "rzp_test_xxx",
    "amountPaise": 31000,
    "currency": "INR",
    "prefill": { "email": "a@college.edu", "contact": null }
  }
}
```
Next step: open Razorpay Checkout with `keyId`, `razorpayOrderId`, `amountPaise`, `prefill`, then call `POST /v1/payments/verify` ([section 8](#8-payments)). The request stays `PAYMENT_PENDING` for 15 minutes.

Errors: `410 QUOTE_EXPIRED`, `409 TOO_MANY_ACTIVE`, `400 VALIDATION_FAILED`.

### `GET /v1/requests`
Query params:

| Param | Values | Default |
|---|---|---|
| `role` | `requester` or `agent` | `requester` |
| `status` | `active` or `past` | `active` |

`past` = `DELIVERED, CANCELLED, EXPIRED, REFUNDED`; `active` = everything else. Max 50, newest first.

Response `200`: `{ "items": [ <request object>, ... ] }` (requester objects for `role=requester`, agent objects for `role=agent`).

### `GET /v1/requests/{id}`
Returns the request in the shape for **your role on that request** (requester or assigned agent). Anyone else gets `404`.

#### 7.3 Request object: requester view
```json
{
  "id": "uuid", "shortId": "A7K2", "status": "OPEN", "version": 3,
  "category": "FOOD", "title": "2 veg biryani", "quantity": 1, "sizeClass": "SMALL",
  "pickup": { "id": "uuid", "name": "Gate 1 Canteen", "zone": "Main Gate" },
  "drop":   { "id": "uuid", "name": "Hostel B", "zone": "Hostels" },
  "distanceM": 850, "notes": "...", "deliverBy": "2026-12-06T12:00:00Z",
  "createdAt": "...", "openSince": "...", "acceptedAt": null, "pickedUpAt": null,
  "arrivedAt": null, "deliveredAt": null, "cancelledAt": null,
  "description": "...", "dropDetail": "Hostel B, Room 214",
  "parcel": { "courier": "Amazon", "nameOnLabel": "Asha K", "trackingLast4": "A1B2" },
  "fare": {
    "deliveryFeePaise": 3000, "convenienceFeePaise": 500, "itemEstimatePaise": 25000,
    "itemHoldPaise": 27500, "totalPaise": 31000, "topupPaise": 0, "topupPaid": false,
    "cancelFeePaise": 1000
  },
  "actualBillPaise": null, "hasBillPhoto": false,
  "otpAvailable": false,
  "agent": { "firstName": "Ravi", "photoUrl": "...", "maskedPhone": "+91 ******3210",
             "registerNo": "127000001", "ratingAvg": 4.9, "deliveriesCount": 42 },
  "cancelReason": null, "cancelledBy": null
}
```
`agent` appears once an agent is assigned. `agent.registerNo` is the number before the @ in their college email, or `null` if that part is not a number. `parcel` is `null` for non-parcels. `version` increments on every change (use it to ignore stale pushes).

#### Request object: agent view
Same base fields (`id, shortId, status, version, category, title, quantity, sizeClass, pickup, drop, distanceM, notes, deliverBy`, timestamps) plus:
```json
{
  "description": "...", "parcel": null,
  "requesterFirstName": "Asha",
  "dropDetail": null,
  "earnPaise": 2500,
  "itemEstimatePaise": 25000, "itemBudgetPaise": 27500,
  "actualBillPaise": null, "topupPaise": 0, "topupPaid": false
}
```
`dropDetail` is `null` until the order is `PICKED_UP` (then room/hostel is revealed). The agent never sees the OTP or the requester's phone.

### `GET /v1/requests/{id}/cancel-preview`  (requester)
Call before showing the "Cancel order?" dialog.

Response `200`:
```json
{ "allowed": true, "refundPaise": 30000, "cancelFeePaise": 1000, "reason": "An agent already accepted: the cancellation fee goes to them" }
```
`allowed: false` after pickup (use *report an issue* instead).

### `POST /v1/requests/{id}/cancel`  (requester)
Request (body optional):
```json
{ "reason": "Changed my mind" }
```
`reason` ≤ 200 chars.

Response `200`:
```json
{ "status": "CANCELLED", "refundPaise": 30000 }
```
Errors: `409 INVALID_STATE` (after pickup).

### `GET /v1/requests/{id}/otp`  (requester)
Reveals the 4-digit **handover code** to show the delivery agent at handover. Only while status is `ACCEPTED`, `AWAITING_TOPUP`, or `PICKED_UP` (`otpAvailable: true` on the request tells you when to show the button).

Response `200`:
```json
{ "otp": "4821" }
```
Errors: `409 INVALID_STATE`, `503 OTP_UNAVAILABLE`.

### `POST /v1/requests/{id}/topup/accept`  (requester)
When the status is `AWAITING_TOPUP` (agent's real bill exceeded the hold), approve the extra amount. No body.

Response `200`:
```json
{ "payment": { "razorpayOrderId": "order_xyz", "keyId": "rzp_...", "amountPaise": 4500, "currency": "INR",
               "prefill": { "email": "...", "contact": "+91..." } } }
```
Open Razorpay Checkout with this, then call `POST /v1/payments/verify`. Repeating the call reuses the same unpaid order.

### `POST /v1/requests/{id}/topup/decline`  (requester)
Decline; the order is cancelled with a full refund. No body.

Response `200`: `{ "status": "CANCELLED", "refundPaise": 31000 }`

### `POST /v1/requests/{id}/rating`  (requester, after DELIVERED)
Request:
```json
{ "stars": 5, "review": "Quick and polite" }
```
`stars` 1–5 required; `review` ≤ 500 optional. Response `204`.
Errors: `409 INVALID_STATE` (not delivered yet), `409 ALREADY_RATED`.

### `POST /v1/requests/{id}/issues`  (requester)
Report a problem. If raised on a `DELIVERED` order inside the hold window, the order moves to `DISPUTED`.

Request:
```json
{ "category": "WRONG_ITEM", "description": "Got paneer instead of chicken", "attachmentKeys": ["uploads/.../photo.jpg"] }
```
| Field | Rules |
|---|---|
| `category` | one of `NOT_DELIVERED`, `WRONG_ITEM`, `DAMAGED`, `OVERCHARGED`, `BEHAVIOUR`, `PAYMENT` |
| `description` | optional ≤ 1000 |
| `attachmentKeys` | optional, up to 5 keys, each ≤ 200 chars |

Response `201`:
```json
{ "issueId": "uuid", "requestStatus": "DISPUTED" }
```

### `GET /v1/me/issues`
The reports the caller raised (as requester or agent), newest first, up to 50.
```json
[{ "id": "uuid", "requestId": "uuid", "title": "Parcel", "requestStatus": "REFUNDED", "role": "REQUESTER",
   "category": "DAMAGED", "description": "It broke", "status": "RESOLVED", "outcome": "REQUESTER",
   "reply": "Sorry about that", "createdAt": "ISO time", "resolvedAt": "ISO time|null" }]
```
`status` is `OPEN`, `RESOLVED` or `REJECTED`. `outcome` is who a settled dispute went to (`AGENT` or `REQUESTER`), otherwise `null`. `reply` is the admin's `note`, so write notes for the reporter to read.

---

## 8. Payments

### Flow
1. `POST /v1/requests` (or `/topup/accept`) returns the `payment` object.
2. Open **Razorpay Checkout** with it.
3. On checkout success, Razorpay gives `razorpay_order_id`, `razorpay_payment_id`, `razorpay_signature`. Send them to `POST /v1/payments/verify`.
4. Poll `GET /v1/requests/{id}` (or wait for the push) until `status` becomes `OPEN`.

### `POST /v1/payments/verify`
Request:
```json
{
  "razorpayOrderId": "order_Abc123",
  "razorpayPaymentId": "pay_Xyz789",
  "razorpaySignature": "9ef4dffbfd84..."
}
```
All three required (order/payment ≤ 64 chars, signature ≤ 256).

Response `200`:
```json
{ "status": "OPEN" }
```
`status` is the request's new status (e.g. `OPEN` after the main payment).

Special cases:
- `202` `code: PAYMENT_PENDING`: payment not captured yet; the server will confirm shortly. Poll the request.
- `400 SIGNATURE_INVALID` / `PAYMENT_MISMATCH`: payment couldn't be verified.
- `404 NOT_FOUND`: not your order.

### `GET /v1/payments/{requestId}`  (requester only)
Progress screen data.

Response `200`:
```json
{
  "requestStatus": "OPEN",
  "payments": [
    { "purpose": "ORDER", "razorpayOrderId": "order_Abc123", "amountPaise": 31000, "status": "CAPTURED", "attempts": 1 }
  ],
  "refunds": [
    { "kind": "CANCEL", "amountPaise": 30000, "status": "PROCESSED", "razorpayRefundId": "rfnd_1", "createdAt": "..." }
  ]
}
```
`purpose` is `ORDER` or `TOPUP`.

---

## 9. Agent onboarding & presence

An **agent** is a regular user who delivers other people's requests. They must finish KYC (payout account) first.

### `POST /v1/agent/onboarding`
Request:
```json
{
  "legalName": "Ravi Kumar",
  "pan": "ABCDE1234F",
  "dob": "2003-04-15",
  "bankAccount": "123456789012",
  "ifsc": "SBIN0001234"
}
```
| Field | Rules |
|---|---|
| `legalName` | required, ≤ 100 |
| `pan` | exactly 10 chars, format `AAAAA9999A` (uppercased server-side) |
| `dob` | past date, age ≥ 18 (`YYYY-MM-DD`) |
| `bankAccount` | 9–18 digits |
| `ifsc` | 11 chars, format `SBIN0001234` |

Response `200`: the agent profile (see `GET /v1/agent/me`).
Errors: `400 VALIDATION_FAILED`, `422 UNDERAGE`, `409 ALREADY_ONBOARDED`.

Only the bank's last 4 digits are kept for display afterwards. Poll `GET /v1/agent/me` until `kycStatus` is `ACTIVATED`.

### `GET /v1/agent/me`
Response `200`:
```json
{
  "kycStatus": "ACTIVATED",
  "online": false,
  "onlineSince": null,
  "nearLocationId": "uuid|null",
  "suspendedUntil": null,
  "bankLast4": "9012",
  "ifsc": "SBIN0001234",
  "legalName": "Ravi Kumar",
  "deliveriesCount": 42,
  "ratingAvg": 4.9,
  "ratingCount": 40,
  "strikes7d": 0,
  "strikes30d": 1
}
```
If the user never onboarded: `{ "kycStatus": "NOT_STARTED", "online": false }`.

### `POST /v1/agent/online`
Go online to see the feed. Body optional:
```json
{ "nearLocationId": "uuid" }
```
`nearLocationId` (optional) = where the agent currently is; the feed is sorted nearest-pickup first.

Response `200`: agent profile. Errors: `403 KYC_REQUIRED`, `403 AGENT_SUSPENDED`.

### `POST /v1/agent/offline`
No body. Response `200`: agent profile.

### `POST /v1/agent/heartbeat`
Call periodically (e.g. every 5 minutes, your choice) while the agent is online. Response `204`.
Optional body `{"lat": 10.7286, "lng": 79.0188}` reports the agent's position (the app sends it about every 15 s while a
delivery is open). The requester's view of that request then includes `agentLocation: {lat, lng, ageSeconds}` while it
is ACCEPTED, AWAITING_TOPUP or PICKED_UP and the position is under 2 minutes old. Nobody else receives it.
The server auto-sets the agent offline after 15 min without a heartbeat, or 2 h online with no delivery.

### `GET /v1/agent/feed`
Open requests the agent can accept (excludes their own requests and ones they already cancelled).

| Param | Default | Notes |
|---|---|---|
| `cursor` | – | pass `nextCursor` from the previous page |
| `limit` | 20 | 1–50 |

Response `200`:
```json
{
  "items": [
    { "id": "uuid", "shortId": "A7K2", "category": "FOOD", "title": "2 veg biryani", "sizeClass": "SMALL",
      "pickup": { "id": "uuid", "name": "Gate 1 Canteen", "zone": "Main Gate" },
      "drop":   { "id": "uuid", "name": "Hostel B", "zone": "Hostels" },
      "distanceM": 850, "earnPaise": 2500, "ageSeconds": 95 }
  ],
  "nextCursor": "bzoyMA|null"
}
```
Also counts as a heartbeat. Errors: `403 KYC_REQUIRED`, `400 VALIDATION_FAILED` (bad cursor).

### `GET /v1/agent/earnings`
| Param | Values | Default |
|---|---|---|
| `period` | `today`, `week`, `month`, `all` | `all` |

Response `200`:
```json
{
  "period": "week",
  "totalPaise": 15000,
  "onHoldPaise": 2500,
  "settledPaise": 12500,
  "deliveries": 6,
  "items": [
    { "requestId": "uuid", "title": "2 veg biryani", "category": "FOOD", "kind": "DELIVERY_PAYOUT",
      "amountPaise": 2500, "transferStatus": "PROCESSED",
      "settlement": "on_hold", "createdAt": "..." }
  ]
}
```
`settlement` is `settled`, `on_hold` (still in the dispute hold window), or `pending_settlement`. Up to 200 items.

---

## 10. Agent job actions

All take the request `{id}` in the path and require the caller to be the **assigned agent** (except `accept`). Agent must be KYC-activated.

Typical happy path: `accept` → `pickup` → `arrived` → (requester shows OTP) → `handover`.

All of these (except `accept`, `pickup`, and `pickup-delay`) return the small object:
```json
{ "id": "uuid", "status": "PICKED_UP", "version": 7 }
```
`accept` and `pickup` return the full **agent view** request object (section 7.3).

### `POST /v1/requests/{id}/accept`
Claim an `OPEN` request. No body. Agent must be online and have no other active job.
Errors: `409 AGENT_OFFLINE`, `409 AGENT_BUSY`, `409 ALREADY_TAKEN`, `409 SELF_ACCEPT`, `403 KYC_REQUIRED/AGENT_SUSPENDED`.

### `POST /v1/requests/{id}/agent-cancel`
Agent gives up before pickup (`ACCEPTED` or `AWAITING_TOPUP`). The request is re-opened for other agents (after too many re-opens it is cancelled and refunded). Body optional:
```json
{ "reason": "PRICE_MISMATCH" }
```
`reason` ∈ `PRICE_MISMATCH`, `REQUESTER_ASKED`, `CANT_REACH`, `EMERGENCY`, `OTHER` (default `OTHER`). `PRICE_MISMATCH` and `REQUESTER_ASKED` carry no strike; the others add a strike to the agent. Use `PRICE_MISMATCH` when the bill is too high.
Errors: `409 INVALID_STATE`.

### `POST /v1/requests/{id}/pickup-delay`

While `ACCEPTED`, the assigned agent can report a delay before the pickup deadline. Send `{"reason":"PICKUP_NOT_READY"}` with `PICKUP_NOT_READY`, `QUEUE`, or `OTHER`. The first report adds five minutes and notifies the requester. Repeated reports during the same pickup window return the same deadline in `pickupDeadlineAt`.

The agent view includes `pickupDeadlineAt`, `pickupReminderSent`, and `pickupDelayed` while the pickup timer is running. A report after expiry or outside the pickup window returns `409 PICKUP_DELAY_UNAVAILABLE`.

### `POST /v1/requests/{id}/pickup`
Mark the item as picked up.

- **Every category:** send the phone's position (`lat`, `lng`, `accuracyM`). The server compares it with the pickup point (see *Location check* below).
- **PARCEL / OTHER:** no other fields needed.
- **FOOD / ESSENTIALS:** the bill photo and amount are **required**.

Request:
```json
{ "billPhotoKey": "bills/<userId>/xxxx.jpg", "actualBillPaise": 26000, "lat": 10.7292, "lng": 79.0196, "accuracyM": 8 }
```
| Field | Rules |
|---|---|
| `billPhotoKey` | key from `POST /v1/uploads/bill` that this agent uploaded |
| `actualBillPaise` | positive integer |
| `lat`, `lng` | optional; the phone's latest reading. Without them the server uses the last heartbeat from the past 2 minutes |
| `accuracyM` | optional, ≥ 0: the reading's accuracy radius in metres |

Location check: the server refuses with `422 NOT_AT_PICKUP` only when the reading puts the agent more than 150 m from the pickup point even after allowing for its accuracy. A heartbeat counts as at least ±100 m and can never confirm presence. When GPS can't tell (no reading, accuracy worse than ±100 m, or a point without coordinates), pickup goes ahead and the order's timeline notes "location unverified", for support to review. The note, e.g. `at pickup: 34 m from pickup (±8 m)`, is the `reason` of the `PICKED_UP` event in the admin timeline.

Outcomes:
- Bill ≤ item budget → status `PICKED_UP`.
- Bill above the hold → status `AWAITING_TOPUP` (requester is asked to pay the difference; they have ~10 min to accept or the order is cancelled and refunded).
- Bill way too high → `422 BILL_TOO_HIGH`: cancel with `PRICE_MISMATCH`.

Response `200`: agent-view request. Errors: `400 VALIDATION_FAILED`, `409 INVALID_STATE`, `422 BILL_TOO_HIGH`, `422 NOT_AT_PICKUP`.

### `POST /v1/requests/{id}/arrived`
"I've reached the drop point." Status must be `PICKED_UP`. No body. Response: `{ id, status, version }`. Notifies the requester.

### `POST /v1/requests/{id}/handover`
Complete the delivery with the code the requester shows.

Request:
```json
{ "otp": "4821" }
```
`otp` = exactly 4 digits.

Response `200`: `{ "id": "...", "status": "DELIVERED", "version": 9 }`.
Errors: `422 OTP_INVALID` (wrong code, can retry), `423 OTP_LOCKED` (5 wrong codes → order `DISPUTED`, support notified), `409 INVALID_STATE`.

### `POST /v1/requests/{id}/no-show`
Requester didn't come to collect. Allowed only after `arrived` **and** a 10 minute wait; moves the order to `DISPUTED`. No body.
Errors: `409 INVALID_STATE` (tap arrived first / wait N minutes, message says how long).

---

## 11. Uploads (bill photo)

Two-step: get a presigned URL, upload the JPEG, then send the `key` with `/pickup`.

### `POST /v1/uploads/bill`
No body. Response `200`:
```json
{
  "key": "bills/<userId>/<random>.jpg",
  "putUrl": "https://.../v1/uploads/local/...?exp=...&sig=...",
  "expiresAt": "2026-12-06T10:30:00Z",
  "contentType": "image/jpeg",
  "maxBytes": 2097152
}
```
Errors: `503 STORAGE_NOT_CONFIGURED`.

### `PUT {putUrl}`  (direct upload; **no** Authorization header)
- Header: `Content-Type: image/jpeg`
- Body: raw JPEG bytes, **≤ 2 MB**
- Response `204` (local) or `200` (s3). Treat any 2xx as success.
- Errors, `local` provider: `403 UPLOAD_URL_INVALID` (expired/bad signature), `400 VALIDATION_FAILED` (not a JPEG / too big).
- Errors, `s3` provider (e.g. Backblaze B2): the bucket answers directly, `403` with an XML body for an expired URL or a
  wrong `Content-Type`. The bucket can't check size or format, so a photo over 2 MB or not a JPEG is deleted and
  refused at `/pickup` with `400 VALIDATION_FAILED` ("Photo must be at most 2 MB" / "Not a JPEG image"): upload again.

Compress the photo on the device before upload. Then call `POST /v1/requests/{id}/pickup` with the `key`.

#### Viewing the agent’s pickup bill

After the agent submits the bill, both participant views include the actual item cost in `actualBillPaise` and,
while the receipt is available, an opaque `billPhotoId`. These fields are available during top-up approval.

- `GET /v1/requests/{id}/bill-photo/{photoId}/url` returns a private, short-lived download grant. S3 clients
  download directly using `getUrl`. For `local: true`, use the authenticated route without `/url` to read the JPEG.
- Both endpoints require the requester or the current assigned agent. They return `404` for a mismatched
  photo ID or an unrelated user. The receipt expires 30 days after the delivery ends; the actual amount stays
  on the order.

### Bill and receipt photos (requester attachments)

The requester can attach up to **3** photos to a delivery (a shop bill, an order receipt) to help the agent.
Order of calls in the app: `POST /v1/requests` → upload each photo → payment. Photos can also be added later
from the order screen until pickup.

`GET /v1/campus/locations` includes `"requestAttachmentsEnabled": true|false`; offer photos only when `true`.
Request views add:
- requester: `attachments: [{id, contentType, createdAt}]` and `canAddAttachment` (show the add button only then);
- assigned agent: `attachments` (same shape);
- open-request feed card: only `hasAttachments` (receipts carry names, phone numbers and order ids, so the photos
  open after accepting).

#### `PUT /v1/requests/{id}/attachments/{clientId}`
`multipart/form-data` with one part named **`photo`**: JPEG or PNG, **≤ 4 MB** (checked by its bytes).
Requester only, while the status is `PAYMENT_PENDING`, `OPEN`, `ACCEPTED` or `AWAITING_TOPUP`.
`clientId` (1–64 letters, digits, `-`, `_`; a UUID is fine) makes retries safe: the same id returns the photo already
stored. Rate limit 10 per minute. Files go to object storage under `requests/<requestId>/`.

Response `200`: `{ "id": "uuid", "contentType": "image/jpeg", "createdAt": "..." }`.
Errors: `400 ATTACHMENT_INVALID`, `413 ATTACHMENT_SIZE`, `409 ATTACHMENT_LIMIT`, `409 ATTACHMENT_LOCKED` (after
pickup), `404 NOT_FOUND` (not your request), `503 STORAGE_NOT_CONFIGURED`.

#### `GET /v1/requests/{id}/attachments/{attachmentId}`
For the requester and the current agent (a re-assigned agent loses access). Response `200`: the image bytes,
`Cache-Control: no-store, private`. Errors: `404 NOT_FOUND`, `410 ATTACHMENT_EXPIRED` (30 days after the delivery ends).

**Clean-up:** the server's hourly cleanup job deletes the files 180 days after the delivery ends
(`RETENTION_REQUEST_ATTACHMENTS`, default `180d`), unless an issue report on it is still open. The rows stay for the
admin view. The agent's bill photo (`bills/`) is deleted on the same schedule.
Admins see each request's attachment rows (`attachments`) in `GET /v1/admin/requests/{id}`.

---

## 12. Chat

Chat between requester and assigned agent. Opens once an agent accepts; closes to new messages when the order finishes. Contact details (phone numbers) in messages are masked by the server.

### `GET /v1/chats/{requestId}/messages`
| Param | Default | Notes |
|---|---|---|
| `after` | – | message `id`; return only messages after it (use for polling/catch-up) |
| `before` | – | message `id`; return the page just before it (use for "load older") |
| `latest` | `false` | `true` returns the newest page (use when opening the chat). Without `after`/`before`/`latest` you get the oldest page |
| `limit` | 50 | 1–100 |

Response `200`:
```json
{
  "items": [
    { "id": "uuid", "clientMsgId": "c-123", "senderId": "uuid", "body": "On my way",
      "masked": false, "createdAt": "...", "readAt": null }
  ]
}
```
`imageUploadEnabled` (boolean) is also in the response: `true` when the server has storage for photos
(`STORAGE_PROVIDER=s3` or `local`). Show the photo button only then.
A photo message has `"body": "Photo"` and an `image` object: `{ "id": "<clientMsgId>", "expiresAt": "..." }`.

Messages are in ascending `id` order. Fetching marks the other person's messages as read.
Errors: `404 NOT_FOUND` (not a participant), `409 INVALID_STATE` (no agent yet).

### `POST /v1/chats/{requestId}/messages`
Request:
```json
{ "clientMsgId": "c-123", "body": "On my way" }
```
| Field | Rules |
|---|---|
| `clientMsgId` | required, ≤ 64 chars, **unique per message you send** (client-generated). Resending the same one returns the existing message (no duplicate). |
| `body` | 1–500 chars |

Response `200`: the message object. If a phone number was hidden, `masked: true` and a `hint` string is included: show it to the user.
Errors: `409 CHAT_CLOSED`, `409 INVALID_STATE`, `400 VALIDATION_FAILED`.

### `PUT /v1/chats/{requestId}/images/{clientMsgId}`  (send a photo)
`multipart/form-data` with one part named **`photo`**: a JPEG or PNG, **≤ 4 MB** (checked by its bytes, not the file name).
`clientMsgId` (1–64 letters, digits, `-`, `_`; a UUID is fine) is also the photo's id. Retrying with the same id returns
the message already stored. The photo goes through the API into object storage (the B2 bucket, under
`chats/<requestId>/`); the other person gets a push saying "Photo". Up to 20 photos per person per delivery; rate
limit 10 per minute.

Response `200`: the message object with `image`.
Errors: `400 CHAT_IMAGE_INVALID` (no `photo` part, or not a JPEG/PNG), `413 CHAT_IMAGE_SIZE`,
`409 CHAT_IMAGE_CONFLICT` (that id is already a text message), `409 CHAT_IMAGE_LIMIT`, `409 CHAT_CLOSED`,
`503 STORAGE_NOT_CONFIGURED`.

### `GET /v1/chats/{requestId}/images/{imageId}`  (show a photo)
With the normal `Authorization` header. Only the requester and the current agent can load it.
Response `200`: the image bytes (`image/jpeg` or `image/png`, `Cache-Control: no-store, private`).
Errors: `404 NOT_FOUND`, `410 CHAT_IMAGE_EXPIRED` (7 days after sending, or the file was deleted from the bucket).

**Retention:** the API stops serving a photo after 7 days, and the server's hourly cleanup job deletes the file from
the bucket about an hour later. The message stays (the app shows the photo as expired, and the GET answers 410).
Chat messages themselves are deleted 180 days after they were sent (`RETENTION_CHAT_MESSAGES`, default `180d`), once
the delivery is finished and no issue report on it is open.

**B2 bucket settings for retention:**
- B2 keeps old versions: a delete through the S3 API only *hides* the file. Set the bucket's lifecycle to
  **"Keep only the last version"** (hidden files are removed a day later) so the server's deletes free the space.
- The application key needs the `deleteFiles` capability, or every delete fails (the job logs a warning and retries).
- Bill photos uploaded but never used at `/pickup`, or dropped when a request reopens, aren't tracked in the
  database: add a custom lifecycle rule for the prefix `bills/` (e.g. hide after 200 days, delete 1 day after hiding).

---

## 13. Admin endpoints

All under `/v1/admin/**`. Requires a team Google account listed in `ADMIN_EMAILS`, or the Firebase **custom claim `role=admin`** (`403 FORBIDDEN` otherwise). Team accounts need no college address, act for the college in `ADMIN_COLLEGE` (default `SASTRA`), and can use only `/v1/me` and `/v1/admin`. The app shows its admin page when bootstrap returns `"admin": true`. All writes need `Idempotency-Key`.

| Method & path | Body / params | Response |
|---|---|---|
| `GET /v1/admin/locations` | – | array of locations (incl. inactive) |
| `POST /v1/admin/locations` | `{name, zone, type, lat, lng, isPickup, isDrop, active, sortOrder}`: `name`, `zone`, `type` required | `201` the location |
| `PATCH /v1/admin/locations/{id}` | any subset of the above | location |
| `GET /v1/admin/distances` | – | array of distance edges |
| `POST /v1/admin/distances` | `{ "edges": [ ... ] }` (1–500 edges) | `{ "upserted": n }` |
| `POST /v1/admin/distances/estimate` | – | `{ "inserted": n }` (fills missing edges with estimates) |
| `POST /v1/admin/distances/recompute` | – | `{ "computed": n }` (shortest paths) |
| `GET /v1/admin/pricing` | – | pricing version history |
| `POST /v1/admin/pricing` | `{ "config": {...PricingConfig}, "effectiveFrom": "ISO time (optional)" }` | `201 { "version": n }` |
| `GET /v1/admin/requests` | `?status=DISPUTED` (default) | array of requests |
| `GET /v1/admin/requests/{id}` | – | full request detail |
| `POST /v1/admin/requests/{id}/resolve` | `{ "outcome": "AGENT"\|"REQUESTER", "refundPaise": long?, "note": "≤500" }` | resolution result |
| `GET /v1/admin/issues` | `?status=OPEN` (default), `RESOLVED` or `REJECTED` | array of problem reports, oldest first |
| `POST /v1/admin/issues/{id}/close` | `{ "status": "RESOLVED"\|"REJECTED", "note": "≤500" }` | `{ "issueId", "status" }`. Moves no money. `409` if already closed, or if the order is `DISPUTED` (use `/resolve`) |
| `GET /v1/admin/users` | `?q=` (name/email/phone search) | array of users |
| `POST /v1/admin/users/{id}/ban` | `{ "reason": "≤300" }` (optional) | updated user |
| `POST /v1/admin/users/{id}/unban` | – | updated user |
| `GET /v1/admin/refunds` | – | array of refunds |
| `GET /v1/admin/reports/reconciliation` | `?days=1` (1–90) | reconciliation report |

Location `type` values and the exact `PricingConfig` fields are defined server-side (`pricing/PricingConfig.java`); ask backend before building the pricing editor.

---

## 14. Legacy `/api` endpoints

These do **not** use Firebase or the `/v1` conventions (no `Idempotency-Key`, no Bearer token). They use a different error format (below). The main app should use the `/v1` flow instead.

### Error format for `/api/*`
```json
{
  "timestamp": "2026-12-06T10:15:30Z", "status": 400, "error": "Bad Request",
  "message": "Validation failed", "path": "/api/auth/signup",
  "validationErrors": { "email": "Only @sastra.ac.in email addresses are allowed" }
}
```

### `POST /api/auth/signup`
Request:
```json
{ "name": "Asha K", "email": "asha@sastra.ac.in", "password": "secret123" }
```
| Field | Rules |
|---|---|
| `name` | required, ≤ 100 |
| `email` | valid email, **must end with `@sastra.ac.in`** (case-insensitive) |
| `password` | 8–72 chars |

Response `201`:
```json
{ "id": "uuid", "name": "Asha K", "email": "asha@sastra.ac.in", "message": "Signup successful" }
```
Errors: `400` validation, `409` "An account with this email already exists", `403` non-SASTRA domain.

### `POST /api/auth/login`
Request:
```json
{ "email": "asha@sastra.ac.in", "password": "secret123" }
```
Response `200`: same shape as signup with `"message": "Login successful"`.
Errors: `401` "Invalid email or password", `400` validation, `403` non-SASTRA domain.

> Note: this returns **no token/session**. It only confirms credentials.

### `GET /api/health`
Response `200`:
```json
{ "status": "UP", "message": "Delivery Backend is running" }
```

### `POST /api/records`  (test data)
Request: `{ "name": "test", "description": "optional" }` (`name` required ≤ 100).
Response `201`:
```json
{ "id": "uuid", "name": "test", "description": "optional", "createdAt": "...", "updatedAt": "..." }
```

### `GET /api/records`
Response `200`: array of the record objects above.

---

## 15. Request status lifecycle

```
PAYMENT_PENDING ──(paid)──────────────▶ OPEN ──(agent accepts)──▶ ACCEPTED
      │                                  │                          │
      │ (15 min unpaid)                  │ (20 min no taker)        ├─(bill > hold)─▶ AWAITING_TOPUP ─(paid)─▶ ACCEPTED
      ▼                                  ▼                          │                    └(decline/10 min)─▶ CANCELLED
  CANCELLED / EXPIRED                 EXPIRED (refund)              ▼
                                                                 PICKED_UP ──(correct OTP)──▶ DELIVERED
                                                                    │                            │
                                          (5 wrong OTPs / no-show)  ▼                            │(issue in hold window)
                                                                 DISPUTED ◀─────────────────────┘
                                                                    │ (admin resolves)
                                                                    ▼
                                                            DELIVERED / REFUNDED
```

- **Active** statuses: `PAYMENT_PENDING, OPEN, ACCEPTED, AWAITING_TOPUP, PICKED_UP, DISPUTED`.
- **Past** statuses: `DELIVERED, CANCELLED, EXPIRED, REFUNDED`.
- Requester can cancel in `PAYMENT_PENDING`, `OPEN`, `ACCEPTED`, `AWAITING_TOPUP` (not after pickup). Cancelling after an agent accepted costs the request's `cancelFeePaise`, which goes to the agent.
- Rating only after `DELIVERED`.
- Chat is available from `ACCEPTED` onwards, until the order reaches a final state.

Timers (current defaults): payment 15 min, open expiry 20 min, top-up approval 10 min, payout hold window 2 h, agent presence timeout 15 min, no-show wait 10 min. Max 3 active requests per user, max 5 OTP attempts.

---

## 16. Dev-only / server-only endpoints

Frontend does **not** call these in production.

| Endpoint | Purpose |
|---|---|
| `POST /v1/webhooks/razorpay` | Razorpay → server webhook (signature-checked, no Bearer). |
| `PUT /v1/uploads/local/**?exp=&sig=` | Target of the presigned `putUrl` when storage provider is `local` (dev). |
| `POST /v1/dev/fake-pay` | Only exists when `PAYMENTS_PROVIDER=fake`. Body `{ "razorpayOrderId": "order_..." }` → returns `{ razorpayOrderId, razorpayPaymentId, razorpaySignature }`, which is exactly the body for `/v1/payments/verify`, without Razorpay. |
| Dev auth tokens | With `AUTH_MODE=dev` the server accepts unsigned tokens `dev.<base64url JSON>` with fields `uid, email, phone, name, admin`. Local testing only. |

### Quick local test (dev mode + fake payments)
```bash
TOKEN="dev.$(echo -n '{"uid":"u1","email":"asha@college.edu","name":"Asha"}' | base64 | tr '+/' '-_' | tr -d '=')"
curl -X POST localhost:8081/v1/me/bootstrap -H "Authorization: Bearer $TOKEN" -H "Idempotency-Key: $(uuidgen)"
```
(The email domain must be in the server's allowed domains, or set `AUTH_EXTRA_TEST_DOMAINS`.)

## Hostel entry rule

`campus_location.entry_gender` (`FEMALE`, `MALE` or null for anyone). A request
collected from or delivered to a marked location is left out of the agent feed
for other agents, and `POST /v1/requests/{id}/accept` answers them with
`403 ENTRY_RESTRICTED`. Once a profile's gender is `FEMALE` or `MALE`,
`PATCH /v1/me` answers a different value with `409 GENDER_LOCKED`.

## Recent deliveries banner

`GET /v1/deliveries/recent` (any signed-in student) returns up to 10 deliveries
completed in the last 7 days in the caller's college, newest first:
`{"items":[{"name":"C*l*i*","earnedPaise":3145,"deliveredAt":"..."}]}`. The name
is masked by the server.

## Sharing a phone number

`POST /v1/requests` accepts `sharePhone` (default `false`). When true, the
assigned agent's view of the request carries `requesterPhone` while its status is
`ACCEPTED`, `AWAITING_TOPUP` or `PICKED_UP`. It is never in the feed.

## Xerox / Print PDFs

The requester can attach one optional PDF (up to 10 MiB and 999 pages) to an Essentials print request. The client falls back to file handoff instructions when the user skips the PDF. The capability flag `printPdfEnabled` in `GET /v1/campus/locations` lets the app roll out independently of the API.

1. `PUT /v1/print-uploads/{uploadId}` accepts raw `application/pdf` using a UUID scoped to the authenticated requester. Optional `X-File-Name` contains a percent-encoded filename. The server returns `204` once the private object is ready. A retry uses the same UUID for the same file. The server bounds input size and concurrent parsing, validates PDF structure, and rejects encrypted documents and common forms of active or embedded content.
2. `POST /v1/requests` accepts optional `printPdfId`. It checks ownership and expiry and attaches the ready upload in the same PostgreSQL transaction that creates the request and its payment record. A file can be claimed once. An unclaimed upload expires after one hour. Existing create idempotency handles a lost response after checkout creation.
3. `GET /v1/requests/{id}` returns `printPdf: {fileName, sizeBytes}` only to authorized participants while the file is available. The open feed and request lists omit file metadata. `GET /v1/requests/{id}/print-pdf` rechecks authorization and streams the file with private, no-store caching and an attachment disposition. The requester sees it before and during delivery. Only the currently assigned agent can see it after accepting and while the delivery is in progress.
4. The retention job removes unclaimed uploads past expiry and deletes files for completed, cancelled, expired or refunded orders. Access ends with the delivery state change. The app uses private temporary files for preview and the OS save dialog for an explicit download. Exported copies are managed by the device user.

Deploy Flyway V20 before releasing the native clients. In production, the existing S3-compatible bucket stays private. Grant the backend credentials read, write and delete permissions on `print-pdfs/`, enable encryption at rest, and configure prompt removal of noncurrent versions if the bucket keeps versions. Keep HTTPS at the API edge and allow 10 MiB bodies on the PDF upload route. This API proxies PDF bytes so each download gets a fresh assignment check. Watch PDF route latency, storage errors, and the `print-pdf-retention` job when rolling out.
