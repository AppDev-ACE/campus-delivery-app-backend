# 07 · Notifications & Live Activities

## 1. Channels

| Need | Mechanism | Works when app is killed? |
|---|---|---|
| New request broadcast to agents | FCM **topic** `college_{collegeId}_agents_online` (notification + data) | Yes |
| Status change to a specific user | FCM to the user's device tokens (both platforms; APNs through FCM on iOS) | Yes |
| iOS Live Activity updates | **APNs directly**, `apns-push-type: liveactivity`, per-activity push token | Yes |
| Android Live Update | FCM **data-only, high priority** → native `FirebaseMessagingService` rebuilds the ongoing notification | Yes |
| In-app instant updates | WebSocket (doc 08) | Foreground only |

Every side effect is produced by the **outbox dispatcher** (doc 12), never inside the request thread.

## 2. Push content rules
- **No PII** in payloads: no phone, no email, no room number, **never the handover OTP**. Use first names + campus point names only.
- Broadcast shows: category icon, "Canteen A → Hostel II · ₹28.90 earn", no requester name.
- `collapse_key` / `apns-collapse-id` = `req_{id}`, so updates replace older ones.
- Android channels (user-controllable): `new_requests` (high), `order_updates` (high), `chat` (default), `live_updates` (low importance, silent updates), `promos` (low, off by default).
- iOS: `interruption-level: time-sensitive` for "Agent arrived" only (needs the Time Sensitive capability); others `active`.

## 3. Status → notification matrix

| Event | Requester | Agent | Live Activity stage |
|---|---|---|---|
| OPEN (paid) | "Looking for an agent…" | broadcast to online agents | 1 · Finding agent |
| ACCEPTED | "Ravi is picking up your order" | — | 2 · Agent assigned |
| AWAITING_TOPUP | "Bill is ₹20 higher. Approve?" (actionable) | "Waiting for requester approval" | 2 (sub-state) |
| PICKED_UP | "Order picked up from Canteen A" | — | 3 · On the way |
| Agent taps "I've arrived" | "Ravi has arrived at Hostel II. Open app for your code" | — | 4 · Arrived |
| DELIVERED | "Order delivered", then 10 min later "How was your delivery?" unless already rated | "₹156.90 earned, settles after hold" | end (dismiss after 15 min) |
| CANCELLED / EXPIRED | "Cancelled · ₹X refund initiated" | "Request cancelled by requester" (if assigned) | end immediately |
| Agent cancelled (re-open) | "Agent couldn't make it, finding another" | — | back to 1 |
| Chat message | "Ravi: I'm at the counter" (chat channel) | same | — |

## 4. iOS Live Activities (ActivityKit)

### 4.1 Building blocks
- **Widget Extension** target `DeliveryLiveActivity` (SwiftUI, iOS 16.2+), App Group shared with the app.
- `ActivityAttributes`:
  ```swift
  struct DeliveryAttributes: ActivityAttributes {
    public struct ContentState: Codable, Hashable {
      var stage: Int            // 1..4
      var stageTitle: String    // "On the way"
      var agentFirstName: String?
      var etaText: String?      // "~6 min" (static estimate from distance; Phase 2 GPS)
      var updatedAt: Date
    }
    var requestShortId: String  // "#A7F3"
    var pickupName: String
    var dropName: String
    var role: String            // "requester" | "agent"
  }
  ```
- Views: Lock Screen banner (4-step progress bar, pickup → drop, agent name), Dynamic Island compact (icon + stage glyph), minimal (glyph), expanded (route + stage + "Open" deep link `campusdelivery://requests/{id}`).
- `NSSupportsLiveActivities = YES` in Info.plist; `NSSupportsLiveActivitiesFrequentUpdates = NO` (we update ≤ 6 times per order).

### 4.2 React Native bridge (`LiveActivityModule`, Swift, New Architecture TurboModule)
| JS method | Native |
|---|---|
| `start(requestId, attrs, state)` → `activityId` | `Activity.request(attributes:content:pushType: .token)`; observes `pushTokenUpdates` → emits `onPushToken(requestId, token)` |
| `update(activityId, state)` | `activity.update(...)` (used for foreground updates) |
| `end(activityId, finalState, dismissAfter)` | `activity.end(..., dismissalPolicy: .after(date))` |
| `areEnabled()` | `ActivityAuthorizationInfo().areActivitiesEnabled` |
| `getPushToStartToken()` (iOS 17.2+) | `Activity<DeliveryAttributes>.pushToStartTokenUpdates` → emitted to JS |

Alternative to a custom module: evaluate `react-native-live-activity-kit` (new, MIT). **Recommendation: write the small custom module** (≈ 200 lines Swift), because the library is young, and we need push-to-start + token rotation handled exactly.

### 4.3 Lifecycle
1. **Requester**: on `Confirmed` payment (app in foreground) → `start()` → token → `POST /live-activities {requestId, platform:"ios", token, kind:"update"}`.
2. **Agent**: the agent accepts in-app → `start()` locally. If the app is backgrounded later, updates come via APNs.
3. **Push-to-start** (iOS 17.2+): the app registers its push-to-start token at login (`kind:"start"`). It is used when the activity must begin while the app is not running (e.g. the requester force-quit before payment confirmation arrived; the backend starts the activity when the webhook captures payment). Fallback for < 17.2: normal push.
4. Backend sends via **Pushy** (Java APNs client), token-based `.p8` auth:
   ```json
   headers: apns-push-type: liveactivity, apns-topic: <bundleId>.push-type.liveactivity, apns-priority: 10 (stage change) / 5 (minor)
   { "aps": { "timestamp": 1764830000, "event": "update",
              "content-state": { "stage": 3, "stageTitle": "On the way", "agentFirstName": "Ravi", "etaText": "~6 min", "updatedAt": 1764830000 },
              "stale-date": 1764833600,
              "alert": { "title": "Picked up", "body": "Ravi is on the way to Hostel II" } } }
   ```
   End: `"event": "end", "dismissal-date": now+900`.
5. Token hygiene: tokens rotate → upsert on each `pushTokenUpdates` event; APNs `410 Unregistered` / `400 BadDeviceToken` → delete the token. All tokens for a request are deleted when it reaches a final state.
6. Budget: priority-10 updates are throttled by iOS; we send at most ~6 per order, so we stay well inside the budget.
7. Live Activities last at most 8 hours (12 h on the lock screen); orders are much shorter, and we set `stale-date` to 1 h after the last update.

### 4.4 Security
- Content is visible on a locked screen → only first name + campus points + stage. **No OTP. No price.**

## 5. Android Live Updates (Android 16+) & fallback

### 5.1 Android 16 QPR1+ (API 36.1): promoted ongoing notification
- Built in a native Kotlin module `LiveUpdateModule` using `NotificationCompat.Builder` + **`NotificationCompat.ProgressStyle`** (AndroidX Core 1.17+):
  - 4 segments (Finding · Assigned · On the way · Arrived), `setProgress(stageIndex)`, points at each boundary, tracker icon = scooter.
  - `setOngoing(true)`, `setRequestPromotedOngoing(true)`, `setShortCriticalText("3 min")` or stage label for the status bar chip, `setWhen()` = expected time.
  - Must **not** use a custom RemoteViews / colorized style (these disqualify promotion); must have a title.
  - Manifest: `android.permission.POST_PROMOTED_NOTIFICATIONS`.
  - Check `NotificationManagerCompat.canPostPromotedNotifications()`; if false, we still post (it shows as a normal ongoing notification) and offer the settings deep link once.
- Guidance from the docs we follow: only for user-initiated, ongoing, time-sensitive work; do not repost if the user dismissed it (we track `deleteIntent`).

### 5.2 Android 8–15 fallback
Same builder, `NotificationCompat.Builder.setProgress(4, stage, false)` + `setOngoing(true)` + `setOnlyAlertOnce(true)` on the `live_updates` channel. Same native code path; only the style differs.

### 5.3 Update path when the app is killed
- Backend sends **FCM data-only, `priority: high`** `{type:"LA_UPDATE", requestId, stage, stageTitle, agentFirstName, etaText, ts}`.
- A native `FirebaseMessagingService` subclass (registered before the RN one, delegates other types to RN) rebuilds the notification **without starting the JS runtime**, so it's fast and reliable on low-end phones.
- Out-of-order protection: each payload carries `ts`; native code keeps the last `ts` per request in SharedPreferences and ignores older ones (the same rule exists on iOS via `timestamp`).
- High-priority FCM quota: only stage changes are high priority (≤ 6 per order), which keeps us well within Android's standby-bucket limits.

### 5.4 Agent foreground service?
Not needed in the MVP (no continuous GPS). In Phase 2 with opt-in GPS, use a `foregroundServiceType="location"` service with its own ongoing notification merged with the Live Update.

## 6. Broadcast to agents (scale + fairness)
- Agent toggles **Online** → app subscribes to topic `college_{id}_agents_online` (FCM client SDK) and backend records `presence:{college}` in a Redis sorted set (score = last heartbeat). Offline → unsubscribe + remove.
- Server-side topic publishing is **one FCM call per request**, no matter how many agents (O(1)).
- For fairness and to avoid notifying 2,000 agents for one ₹25 order (Phase 2): use targeted multicast to the N nearest online agents (based on the "I'm near" point), widening every 2 minutes. The MVP uses the topic.
- An agent who is busy (has an active job) is unsubscribed automatically until delivery ends.
- Quiet hours: agents can set "Don't notify 23:00–07:00".

## 7. Device token registry
- `device_token(user_id, platform, fcm_token, app_version, last_seen_at)`, upserted at launch and on `onTokenRefresh`.
- FCM errors `UNREGISTERED` / `INVALID_ARGUMENT` → delete. Tokens unseen for 60 days → delete.
- Sign-out → `DELETE /devices/{token}` + topic unsubscribe + end all local Live Activities.

## 8. As built (2026-12-19)
- Only the requester gets a card, and only from `ACCEPTED` on: `Notifier.accepted` is the one event with `start: true`. Stage 1 events only update a card that already exists, e.g. after an agent drops out.
- iOS goes **through FCM**, not direct APNs/Pushy: `message.token` is the phone's FCM token and `apns.live_activity_token` is the ActivityKit token, so the APNs key already uploaded to Firebase is used. `live_activity_token.device_fcm_token` (V12) pairs the two. Start pushes carry `input-push-token: 1`; the app files the new card's token natively, without JavaScript.
- Push-to-start goes out only when the order has no `UPDATE` token yet. The app withdraws a dead card's token on its next launch, so a later acceptance can start a card again.
- Android gets a data-only `LIVE_ACTIVITY` message (`priority HIGH`, `ttl 900s`, `collapse_key la_{id}`). `OrderCardMessagingService` replaces React Native Firebase's service and draws that type natively. React Native Firebase's receiver still boots its (no-op) headless JS handler for background data pushes; the card doesn't depend on it.
- Android holds one card at a time: a new acceptance takes the slot, and the app's sync keeps the card already shown.
- A swipe from Recents ends the card on both platforms (see the app README). The server keeps sending; a card that is gone just ignores updates.
