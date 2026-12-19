# 17 · Traffic, caching and resilience (production design)

Why screens showed "Could not load…" while the server was up, what changed, and the rules every new screen
and endpoint follows from now on.

## 1. What was wrong (measured 2026-12-19)

| Finding | Evidence | Effect |
|---|---|---|
| Every mounted screen polled, even when covered by another screen or with the app in the background | Simulator log: **~60–71 requests/min** from one agent, while just browsing | Hit the per-user limit of **60/min** (one shared bucket for reads and writes) |
| The limiter refused the next call with `429 RATE_LIMITED` | `GET /v1/campus/locations → 429` exactly when "Could not load campus points" showed | Random screens failed "most of the time"; a fixed window means up to a minute of failures |
| Error notices said "Check your connection" for every error | `InboxScreen`, admin, help, reports screens | A 429 looked like a network outage |
| Screens started empty on every visit | Job/Order/Chat waited for a round trip (3 in a row for chat) | "Loads for some time" when opening the current delivery or chat |
| Chat paging params `latest`/`before` were missing on the live backend | Only the stale nested copy had them | Long chats loaded oldest-first, 40 per 4 s poll |
| Anonymous limits keyed by `getRemoteAddr()` behind Caddy | `via: 1.1 Caddy` | Every signed-out phone shared one 30/min bucket |

The same per-account budget is also spent by requests the app log doesn't show: photo loads (`AuthPhoto`
fetches images natively with the token) and any other phone signed in to the same account.

After the fix: **~19 requests/min** for the same agent while actively chatting (≈ 70 % less), and the
current delivery and chat draw instantly from memory.

## 2. Architecture

```
 Phone (React Native)                         VPS
 ┌───────────────────────────────┐           ┌──────────────────────────────────────────────┐
 │ Screen ──► useLiveInterval    │   HTTPS   │ Caddy (TLS, HTTP/2, access log)               │
 │   (only focused + foreground, │ ────────► │   │  X-Forwarded-For / -Proto                 │
 │    paused after 429)          │           │   ▼                                           │
 │ API module ──► memoryCache    │ ◄──────── │ Spring Boot :8081 (target: 127.0.0.1 only)    │
 │   (stale-while-revalidate,    │  JSON     │   AuthFilter → RateLimitFilter → controllers  │
 │    per account, 100 entries)  │           │   reads 300/min · writes 60/min · named rules │
 │ backendRequest                │           │   Postgres (indexed reads)                    │
 │   (10 s timeout, 1 retry,     │           │   Outbox ──► FCM pushes ──► phone             │
 │    honours Retry-After)       │ ◄──────── │                                               │
 └───────────────────────────────┘   push    └──────────────────────────────────────────────┘
```

## 3. Rules for the app

1. **Poll only what the user can see.** Use `useLiveInterval(tick, ms, {navigation})`: it runs only while the
   screen is on top and the app is in the foreground, refreshes on return, and skips ticks while the server
   has asked to slow down. Never use a bare `setInterval` for network calls.
2. **Draw first, refresh second.** Detail screens start from `memoryCache` (filled by the list that led there
   and by the last visit), then refresh in the background. Lists pre-fill detail entries (`getMyJobs` →
   `job:<id>`, `getActiveOrders` → `order:<id>`). Cache is in memory only, keyed by Firebase uid.
3. **Static data is fetched once.** Campus points: 10-minute TTL, concurrent callers share one request.
4. **Push beats polling.** A status push (`onPushArrived`) refreshes at once; intervals are a fallback.
5. **Errors say what happened.** Notices use `userErrorMessage(error, fallback)` so a 429, 401 or network
   failure each show their own text. Keep showing old data on a failed refresh (useResource already does).
6. **Back off.** After a 429 the app pauses background polling for `Retry-After` (≤ 60 s).

### Request budget per screen (agent with a delivery in progress)

| Visible screen | Calls/min |
|---|---|
| Home (active orders 10 s, feed + jobs 15 s, earnings 60 s) | ~15 |
| Current delivery (8 s) + location heartbeat (15 s) | ~11.5 |
| Chat (4 s, + order status every 3rd poll) | ~20 |

Only the visible screen counts, plus the heartbeat. The worst case (~24/min) stays far below the read budget.

## 4. Rules for the server

1. **Separate budgets.** Per user and minute: `GET` 300, other methods 60, plus the named rules (quotes,
   accept, OTP, chat, uploads). Anonymous: 60 per client IP.
2. **Every 429 carries `Retry-After`** = seconds until that window resets.
3. **Real client IPs.** `server.forward-headers-strategy=native` trusts `X-Forwarded-For` only from
   loopback/private proxies (Caddy).
4. **Reads stay cheap.** Detail and list endpoints are single indexed queries; anything slow goes to a job.
5. **Next step at scale:** the limiter is in-memory per instance. With more than one instance, move the
   windows to Redis (token bucket), as PLANS/10 already says.

## 5. Deployment checklist

- [ ] Deploy the backend (chat paging, read/write budgets, forward headers) **before** shipping the app build.
- [ ] Make sure every app build uses the HTTPS origin on port 443. Builds without a `.env` (it isn't committed),
      and the code pushed before 2026-12-19, call `http://163.61.38.144:8081` directly: no TLS, and a
      non-standard port that restrictive networks (campus Wi-Fi, some mobile carriers) may block. The
      "Could not reach UniEarn" seen on the Android emulator is a network-level failure (not a 429), and this
      is its most likely cause; the server answered 25/25 on both routes when tested from another network.
- [ ] Then close port 8081 to the internet: it serves the API over plain HTTP, bypassing Caddy and TLS
      (`ufw deny 8081`, or `SERVER_ADDRESS=127.0.0.1` if Caddy runs on the same host).
- [ ] Caddy access log on (`log { output file /var/log/caddy/access.log }`) to see 429/5xx rates and latency.
- [ ] Use a real domain instead of `*.sslip.io` (a third party's DNS is in the request path today).
- [ ] If iPhones show sporadic failures that Android doesn't: check UDP 443 is open, or turn off HTTP/3 in
      Caddy (`servers { protocols h1 h2 }`); Caddy advertises `h3` and iOS will try it.

## 6. Observability

- Server: log each 429 with user, bucket and path (sampled), and expose counts per bucket.
- App: report `ApiError` status/code (not message) to crash reporting, so "could not load" can be traced to
  429 vs 401 vs network.
- Alert when 429s exceed 1 % of requests or p95 latency exceeds 1 s.

## 7. Next (when traffic grows)

Replace order/chat polling with one Server-Sent Events stream per signed-in user (`/v1/events`), fed by the
existing outbox (PLANS/08). Polling then drops to a 60 s safety net, and chat messages arrive in < 1 s.
