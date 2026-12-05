# 06 · Payments with Razorpay

> Products used: **Orders API**, **Standard Checkout** (`react-native-razorpay`), **Webhooks**, **Route** (Linked Accounts + Transfers with settlement hold), **Refunds**.
> All amounts are in paise. Razorpay account region: India.

## 1. Money flow

```mermaid
flowchart LR
  R[Requester] -- pays TOTAL via UPI/card --> P[(Platform Razorpay account)]
  P -- at handover: transfer agentShare + reimbursement<br/>on_hold until +2h --> L[(Agent linked account)]
  L -- settlement T+2 after hold ends --> B[Agent bank]
  P -- unused item buffer / cancellations --> R
  P -- commission + convenience --> PB[Platform bank]
```
- The platform never holds money in a custom wallet. Agent money is moved to Razorpay Route linked accounts and settled by Razorpay directly to the agent's bank.
- Because the agent is unknown when the requester pays, **the transfer is created from the payment** (`POST /v1/payments/{id}/transfers`) at handover, not at order creation.

## 2. Checkout sequence

```mermaid
sequenceDiagram
  participant App
  participant API
  participant RZP as Razorpay
  App->>API: POST /requests {quote_id,...} (Idempotency-Key K)
  API->>RZP: POST /v1/orders {amount, currency:INR, receipt:req_id, notes:{request_id, env}}
  RZP-->>API: order_id
  API-->>App: {request_id, order_id, key_id, amount, prefill}
  App->>App: UI "Awaiting payment"
  App->>RZP: RazorpayCheckout.open({order_id, key, amount, prefill:{email, contact}, theme})
  alt success callback
    RZP-->>App: {razorpay_payment_id, razorpay_order_id, razorpay_signature}
    App->>API: POST /payments/verify (UI "Verifying")
    API->>API: HMAC_SHA256(order_id|payment_id, key_secret) == signature?
    API->>RZP: GET /v1/payments/{id} (confirm status=captured, amount, order_id)
    API->>API: tx: payment CAPTURED, request OPEN, outbox
    API-->>App: 200 {status: OPEN} (UI "Confirmed")
  else failure / dismissed
    RZP-->>App: error {code, description}
    App->>App: UI "Payment failed · Retry" (same order_id reused)
  end
  RZP-->>API: webhook payment.captured / order.paid (async, idempotent)
```

### 2.1 Rules
- **Auto-capture ON** (Dashboard → Payment capture → automatic). This avoids the "authorized but not captured" state that auto-refunds after 5 days.
- `/payments/verify` never trusts the client: it checks the signature **and** fetches the payment from Razorpay to confirm `status=captured`, `order_id` and `amount == expected`.
- The client callback and the webhook both call the same `PaymentService.markCaptured(orderId, paymentId)`:
  ```sql
  UPDATE payment SET status='CAPTURED', razorpay_payment_id=:pid, captured_at=now()
   WHERE razorpay_order_id=:oid AND status IN ('CREATED','ATTEMPTED');
  -- rowsAffected 0 → already processed, return current state (idempotent)
  ```
  followed by the request transition `PAYMENT_PENDING → OPEN` in the same transaction.
- If a capture arrives for a request that is already `CANCELLED` (the user gave up, then the bank finally succeeded) → **automatic full refund**, push "Payment received late, refunded".
- Retry uses the same `order_id` (Razorpay allows many attempts on one order; once one is captured the order becomes `paid` and later attempts fail). This makes double charging impossible.
- Checkout `prefill.contact` comes from the verified phone and `prefill.email` from the token; `readonly` for both.
- Allowed methods: UPI (intent + collect), cards, netbanking, wallets. EMI/pay-later are disabled (small amounts).

## 3. Webhooks

Endpoint: `POST /webhooks/razorpay` (no Firebase auth; IP allow-list at the WAF is optional).

| Event | Action |
|---|---|
| `payment.captured` | `markCaptured` (idempotent) |
| `payment.failed` | `payment.attempts++`, store the error code; no state change (the user can retry) |
| `order.paid` | Same as captured (backup) |
| `refund.processed` / `refund.failed` | Update `refund.status`; on failure → ops alert + retry |
| `transfer.processed` | `transfer.status=PROCESSED` |
| `transfer.failed` | ops alert; retry via job |
| `settlement.processed` (linked account) | `transfer.settlement_status=SETTLED` (shown on agent earnings) |
| `account.activated` / `account.needs_clarification` / `account.rejected` (Route linked account) | Update `agent_profile.kyc_status` + push to the agent |
| `payment.dispute.created` (chargeback) | Freeze the related transfer (if still on hold); ops ticket |

Processing pipeline:
1. Read the **raw body**; verify `X-Razorpay-Signature = HMAC_SHA256(raw_body, webhook_secret)` (constant-time compare). Invalid → 400 + security log.
2. `INSERT INTO webhook_event(event_id, type, payload, received_at) ON CONFLICT (event_id) DO NOTHING`. If the row already exists → 200 (duplicate). The event id is taken from the `x-razorpay-event-id` header.
3. Return **200 within < 1 s**. The worker processes `webhook_event` rows where `processed_at IS NULL` (`FOR UPDATE SKIP LOCKED`), retries with backoff, and moves them to a dead-letter queue after 10 failures.
4. Handlers are idempotent and order-independent (e.g. `refund.processed` before our own refund row commit → upsert by `razorpay_refund_id`).

## 4. Route: agent onboarding (linked accounts)

1. The agent fills in: legal name (as on PAN), PAN, bank account number + IFSC, address (hostel), date of birth. Validation is done on the client and server (PAN regex `[A-Z]{5}[0-9]{4}[A-Z]`, IFSC regex).
2. Backend calls Route Linked Account APIs (v2):
   - `POST /v2/accounts` (`type: route`, `email`, `phone`, `legal_business_name`, `business_type: individual`, `reference_id: user_id`)
   - `POST /v2/accounts/{acc}/stakeholders` (name, PAN)
   - `POST /v2/accounts/{acc}/products` (`product_name: route`, `tnc_accepted: true`) → `PATCH …/products/{prd}` with `settlements: {account_number, ifsc_code, beneficiary_name}`
3. `kyc_status`: `CREATED → UNDER_REVIEW → ACTIVATED` (or `NEEDS_CLARIFICATION` / `REJECTED`) through webhooks, with a polling fallback job every 30 minutes.
4. PAN and bank numbers are **sent to Razorpay and not stored by us** (we store only the last 4 digits + IFSC for display). That cuts our PCI/PII risk.
5. One linked account per user; a unique constraint on `agent_profile.route_account_id`.
6. A minor (< 18) can't open a linked account; we ask for the date of birth and block onboarding with a friendly message.

## 5. Transfers (agent payout) at handover

In the same transaction as `PICKED_UP → DELIVERED`, write `settlement_plan` rows and an outbox event. The worker then:

```http
POST /v1/payments/{payment_id}/transfers
{
  "transfers": [{
    "account": "acc_XXXX",
    "amount": 15690,                       // agentDeliveryShare + reimbursement
    "currency": "INR",
    "notes": { "request_id": "...", "kind": "delivery_payout" },
    "on_hold": true,
    "on_hold_until": <delivered_at + 2h epoch>
  }]
}
```
- After `on_hold_until`, Razorpay settles automatically on the linked account's schedule (T+2 default).
- On a dispute inside the window → `PATCH /v1/transfers/{id} {on_hold: true}` (remove `on_hold_until`) so it is held indefinitely.
- Dispute resolved for the agent → `PATCH {on_hold: false}`.
- Dispute resolved for the requester → `POST /v1/transfers/{id}/reversals` (full/partial) then refund the requester.
- If there was a top-up payment, a second transfer is created from that payment for the reimbursement part.
- **Idempotency:** before calling, the worker checks `transfer` rows for `(request_id, kind)` (unique). The Razorpay call carries `notes.idempotency = request_id:kind`. On a network timeout → `GET /v1/payments/{id}/transfers` and match on notes before retrying (Razorpay transfers are not idempotent by header).
- Cancel fee to agent (requester cancelled after accept): same API, `kind=cancel_fee`, no hold.

## 6. Refunds

| Trigger | Amount | When |
|---|---|---|
| Cancel in OPEN / EXPIRED / payment late after cancel | 100% | Immediately |
| Requester cancels after accept | total − cancel fee | Immediately |
| Unused item buffer | itemHold − reimbursement | At handover (same worker job, after the transfer succeeds) |
| Dispute for requester | admin-chosen | Admin action |
| Top-up timeout / declined | 100% of the original payment | Immediately |

- API: `POST /v1/payments/{id}/refund {amount, speed:"optimum", notes:{request_id, kind}, receipt}`. `speed: optimum` uses instant refunds where possible (it costs a fee; turn it on only for disputes if we want to save cost).
- Unique `(request_id, kind)` on the `refund` table prevents double refunds; the sum of refunds plus transfers is checked against `captured_amount` **before** calling Razorpay (the DB `CHECK` uses a trigger on totals).
- Order of operations at handover: **transfer first, then the buffer refund.** Both together are ≤ captured, so Razorpay balance checks pass.

## 7. Reconciliation (zero money lost)

- **Every 5 minutes:** payments in `CREATED/ATTEMPTED` older than 3 minutes → `GET /v1/orders/{id}/payments`; if any is captured → `markCaptured` (covers lost webhooks and app crashes after paying).
- **Every 15 minutes:** outbox items of type TRANSFER/REFUND stuck > 10 minutes → retry/alert.
- **Nightly:** pull the Razorpay settlement report + payments for the day → compare with our `payment/refund/transfer` ledger → report mismatches to Slack/email. The invariant from doc 04 is checked per request.
- **Ledger:** an append-only `ledger_entry(request_id, account[REQUESTER|PLATFORM|AGENT|RAZORPAY_FEE], amount, direction, ref)` written in the same tx as each money event. It is the auditor-friendly source of truth.

## 8. Payment progress UI (client state machine)

```mermaid
stateDiagram-v2
  [*] --> CreatingOrder
  CreatingOrder --> AwaitingPayment: order created
  CreatingOrder --> Error: network / 4xx
  AwaitingPayment --> Verifying: checkout success callback
  AwaitingPayment --> Failed: checkout error
  AwaitingPayment --> Dismissed: user closed sheet
  Verifying --> Confirmed: /verify 200 OPEN
  Verifying --> PendingConfirmation: timeout / 5xx
  PendingConfirmation --> Confirmed: poll GET /requests/{id} sees OPEN (≤ 2 min)
  PendingConfirmation --> Unknown: still pending after 2 min
  Failed --> AwaitingPayment: Retry (same order)
  Dismissed --> AwaitingPayment: Pay now
  Confirmed --> [*]
```
| State | UI copy | Visual |
|---|---|---|
| CreatingOrder | "Setting up secure payment…" | Spinner on the Pay button, button disabled |
| AwaitingPayment | Razorpay sheet | — |
| Verifying | "Confirming your payment…" | Full-screen progress with 3 steps: Paid ✓ · Verifying ◌ · Finding agents ○ |
| PendingConfirmation | "Your bank is taking a moment. Don't pay again; we'll update you." | Polls every 5 s; Live Activity not started yet |
| Confirmed | "Payment successful · ₹179.40" → auto-navigate to Tracking after 1.2 s | Success animation, haptic |
| Failed | Razorpay error description mapped to friendly copy, e.g. "UPI app didn't respond" | "Try again" (primary) · "Change method" · "Cancel request" |
| Dismissed | "Payment not completed" | "Pay ₹179.40" · "Cancel" |
| Unknown | "We're checking with your bank. If money was debited, it will be confirmed or refunded automatically within 24 h." | Support link, order stays visible in Activity |
| Refund initiated / processed | In order details: "Refund of ₹10.00 initiated → processed (ref: rfnd_…)" | Timeline entry |

**Never-double-pay protection on the client:** the Pay button is disabled while state ∈ {CreatingOrder, Verifying, PendingConfirmation}; the order id is persisted in MMKV so a relaunch resumes `PendingConfirmation` instead of creating a new order.

## 9. Keys & secrets
- `key_id` is public (sent to the app per order response, so it can rotate). `key_secret` and `webhook_secret` live only in the secrets manager, injected as env vars into api/worker.
- Separate keys for test (dev/staging) and live (prod). Live keys are never on developer machines.
- PCI: card data never touches our servers (Razorpay Checkout is a hosted SDK) → SAQ-A scope.
