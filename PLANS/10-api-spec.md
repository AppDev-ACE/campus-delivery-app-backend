# 10 · API Specification (v1)

Base URL: `https://api.<domain>/v1`. JSON, UTF-8, camelCase. Money is always `…Paise` (integer). Times are ISO-8601 UTC.

## 1. Cross-cutting

| Header | Required | Purpose |
|---|---|---|
| `Authorization: Bearer <Firebase ID token>` | all except webhooks/health | identity |
| `X-Firebase-AppCheck` | sensitive POSTs (doc 03) | genuine app |
| `Idempotency-Key: <ULID>` | **every POST/PATCH that changes state** | safe retries on weak networks |
| `X-App-Version`, `X-Platform` | all | force-update + analytics |

**Idempotency:** `(user_id, key)` is stored with a hash of the request body and the response for 24 hours. Same key + same body → the stored response is replayed. Same key + a different body → `422 IDEMPOTENCY_MISMATCH`. A request still in progress → `409 REQUEST_IN_PROGRESS` (the client retries after 1 s).

**Errors** (RFC 9457 problem+json):
```json
{ "type": "https://docs.<domain>/errors/ALREADY_TAKEN", "title": "Request already accepted",
  "status": 409, "code": "ALREADY_TAKEN", "detail": "...", "traceId": "..." }
```
Common codes: `UNAUTHENTICATED`, `TOKEN_EXPIRED`, `USER_BANNED`, `DOMAIN_NOT_ALLOWED`, `PHONE_REQUIRED`, `PHONE_IN_USE`, `VALIDATION_FAILED`, `QUOTE_EXPIRED`, `ROUTE_NOT_SUPPORTED`, `TOO_MANY_ACTIVE`, `ALREADY_TAKEN`, `AGENT_BUSY`, `KYC_REQUIRED`, `INVALID_STATE`, `OTP_INVALID`, `OTP_LOCKED`, `RATE_LIMITED`, `UPGRADE_REQUIRED`.

**Rate limits** (Redis token bucket, per user unless noted): default 60/min; `/quotes` 30/min; `POST /requests` 10/hour; `/accept` 30/min; `/handover` 10/min; `/otp` 10/min; `/payments/verify` 20/min; unauthenticated per-IP 30/min.

**Pagination:** cursor based: `?limit=20&cursor=<opaque>` → `{ items, nextCursor }`.

**Versioning:** `/v1` in the path; `GET /config/app` returns `minSupportedVersion` → the app shows a blocking update screen if it's below.

## 2. Endpoints

### Me & auth
| Method | Path | Notes |
|---|---|---|
| POST | `/me/bootstrap` | Upsert user from the token; returns gates |
| POST | `/me/phone/sync` | Takes the phone from the token claim |
| GET / PATCH | `/me` | Profile (name, defaultDropLocationId) |
| DELETE | `/me` | Account deletion request |
| POST / DELETE | `/devices` · `/devices/{token}` | FCM token register/unregister |

### Campus & pricing
| GET | `/campus/locations?updatedSince=` | Cacheable (ETag), grouped by zone |
| POST | `/quotes` | `{pickupId, dropId, category, sizeClass, itemEstimatePaise?}` → `{quoteId, expiresAt, distanceM, breakdown:{deliveryFeePaise, convenienceFeePaise, itemHoldPaise, totalPaise, lines:[{label, paise}]}}` |

### Requests (requester)
| POST | `/requests` | `{quoteId, title, description, quantity, notes, deliverBy?, parcel?, dropDetail?}` → `{request, payment:{razorpayOrderId, keyId, amountPaise, prefill}}` |
| GET | `/requests?role=requester&status=active|past` | list |
| GET | `/requests/{id}` | Snapshot (fields filtered by the caller's role) |
| POST | `/requests/{id}/cancel` | `{reason}` → shows refund preview first via `GET /requests/{id}/cancel-preview` |
| GET | `/requests/{id}/otp` | Requester only |
| POST | `/requests/{id}/topup/accept` · `/topup/decline` | Returns a Razorpay order for the top-up |
| POST | `/requests/{id}/rating` | `{stars, review}` |
| POST | `/requests/{id}/issues` | `{category, description, attachmentKeys[]}` |

### Payments
| POST | `/payments/verify` | `{razorpayOrderId, razorpayPaymentId, razorpaySignature}` |
| GET | `/payments/{requestId}` | payment, refunds, transfers status for the UI |
| POST | `/webhooks/razorpay` | Signature-verified, no auth |

### Agent
| POST | `/agent/onboarding` | `{legalName, pan, dob, bankAccount, ifsc}` → creates a Route linked account |
| GET | `/agent/me` | KYC status, online, strikes, stats |
| POST | `/agent/online` · `/agent/offline` | `{nearLocationId}` |
| POST | `/agent/heartbeat` | every 5 min while online (also sent with any agent API call) |
| GET | `/agent/feed?cursor=` | OPEN requests in college (agent-safe fields only) |
| POST | `/requests/{id}/accept` | atomic |
| POST | `/requests/{id}/agent-cancel` | `{reason}` |
| POST | `/uploads/bill` | → `{key, putUrl, expiresAt}` presigned, `image/jpeg`, ≤ 2 MB |
| POST | `/requests/{id}/pickup` | `{billPhotoKey?, actualBillPaise?}` |
| POST | `/requests/{id}/arrived` | — |
| POST | `/requests/{id}/handover` | `{otp}` |
| POST | `/requests/{id}/no-show` | after a 10-minute wait |
| GET | `/agent/earnings?period=` | totals + per order + settlement status |

### Live Activities
| POST | `/live-activities` | `{requestId?, platform, kind: UPDATE|START, token}` |
| DELETE | `/live-activities/{token}` | |

### Chat
| GET | `/chats/{requestId}/messages?after=&limit=` | polling fallback / history |
| POST | `/chats/{requestId}/messages` | `{clientMsgId, body}` (REST fallback for STOMP) |

### Admin (role `ADMIN`, separate audience claim set through Firebase custom claims, plus IP allow-list)
`/admin/locations`, `/admin/distances`, `/admin/pricing`, `/admin/requests?status=DISPUTED`, `/admin/requests/{id}/resolve`, `/admin/users/{id}/ban`, `/admin/refunds`, `/admin/reports/reconciliation`.

## 3. Response shaping by role (IDOR prevention)
`GET /requests/{id}`:
- **Requester**: everything they own + agent public card + OTP availability flag.
- **Assigned agent**: item, points, notes, requester first name, `dropDetail` only after PICKED_UP. **No** OTP, no requester phone/email.
- **Any other agent** (feed): category, points, distance, earn amount, item title, age. Nothing else.
- Anyone else → `404` (not 403, so ids can't be enumerated).

## 4. WebSocket
See doc 08. STOMP over `wss://api.<domain>/ws`, headers `Authorization`, `X-Firebase-AppCheck`.
