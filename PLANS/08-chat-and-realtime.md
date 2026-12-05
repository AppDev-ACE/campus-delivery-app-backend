# 08 · Chat & Realtime

## 1. Transport
- **WebSocket + STOMP** at `wss://api.<domain>/ws`. The Firebase ID token is sent in the STOMP `CONNECT` header and verified with the same rules as REST (doc 03). The connection is closed when the token expires; the client reconnects with a fresh token.
- Heartbeats every 20 s (works through campus Wi-Fi NAT timeouts).
- Multi-instance fan-out: each API node subscribes to Redis pub/sub channels; a message published on any node reaches subscribers connected to any other node. **No sticky sessions needed.**
- If the WebSocket fails (captive portals, proxies) → the client falls back to **polling** `GET /requests/{id}?since=` every 5 s on the tracking screen and `GET /chats/{id}/messages?after=` every 4 s in chat.

## 2. Topics (subscribe authorisation enforced in a `ChannelInterceptor`)

| Destination | Who may subscribe | Payload |
|---|---|---|
| `/topic/college.{collegeId}.feed` | online agents of that college | `{type: NEW | TAKEN | CANCELLED, requestSummary}` |
| `/user/queue/requests` | the user (requester or agent) | full request snapshot on every transition |
| `/topic/chat.{requestId}` | the requester and assigned agent only | chat messages, typing, read receipts |

Send destinations: `/app/chat.{requestId}.send`, `/app/chat.{requestId}.read`, `/app/chat.{requestId}.typing`.

## 3. Chat rules
- Enabled from ACCEPTED until 24 hours after a final state; after that read-only, then hidden after 30 days (kept for disputes for 180 days, then purged).
- On agent re-assignment (agent cancel), the old agent loses access instantly (subscription check uses the current `agent_id`).
- Text only in the MVP; max 500 characters; 20 messages per minute per user.
- **Phone/UPI/link masking:** server-side regex masks Indian phone numbers (`(\+91[\s-]?)?[6-9]\d{9}`, also digit groups with spaces), UPI IDs (`[\w.-]+@[a-z]+`), and links → `•••`. Users see a gentle hint: "For your safety, contact details are hidden. Stay in chat." (Supports PDF 3.5 "without exposing phone numbers" + blocks off-platform deals.)
- Quick replies: "I'm at the counter", "Running 5 min late", "I'm downstairs", "Bill is higher than estimate".
- Message delivery: client generates `clientMsgId` (ULID) → server persists with a unique `(request_id, client_msg_id)` → ack. Retries never duplicate.
- Persistence: `chat_message(id, request_id, sender_id, body, masked boolean, created_at, read_at)`. Ordering by `id` (ULID = time-sortable).
- Offline recipient → FCM push on the `chat` channel, collapsed per request.
- Report a message → attaches it to an issue report.

## 4. Live order status
- Every state transition writes an outbox event → the dispatcher publishes to Redis `user.{uid}` → the node holding that user's socket pushes the snapshot.
- The client merges snapshots into the React Query cache by `version`; it ignores any snapshot with a lower `version` (no flicker from out-of-order delivery).

## 5. Capacity
- ~1 socket per active user. 20k sockets per college at peak is far above reality (expect < 2k). Each Spring node handles ~10k idle sockets comfortably with virtual threads; scale horizontally.
- The Redis pub/sub message rate is tiny (state changes + chat).
