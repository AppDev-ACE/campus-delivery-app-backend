# 03 · Auth & Onboarding

## 1. Goals
1. Only real SASTRA students (`@sastra.ac.in` Google Workspace accounts) can use the app.
2. Every account has **one verified** Indian mobile number.
3. No passwords. Sessions survive weak networks and app restarts.
4. A ban takes effect within 1 minute.

## 2. Flow

```mermaid
flowchart TD
  A[App launch] --> B{Seen onboarding?}
  B -- no --> C[Onboarding slides 1-3] --> D
  B -- yes --> E{Firebase user cached?}
  E -- no --> D[Sign in with Google]
  D --> F[Google account picker<br/>hostedDomain=sastra.ac.in hint]
  F --> G[Firebase signInWithCredential]
  G -- blocked by beforeUserCreated --> X[Wrong-domain screen<br/>Use another account]
  G --> H[POST /me/bootstrap with ID token]
  H -- 403 DOMAIN_NOT_ALLOWED --> X
  H -- 200 phoneVerified=false --> P[Enter phone +91]
  E -- yes --> H
  P --> Q[Firebase verifyPhoneNumber → SMS OTP]
  Q --> R[linkWithCredential to Google user]
  R -- credential-already-in-use --> P2[This number is linked to another account]
  R --> S[getIdToken forceRefresh=true]
  S --> T[POST /me/phone/sync]
  T --> U{Profile complete?}
  H -- 200 phoneVerified=true --> U
  U -- no --> V[Profile setup: name, default drop point]
  V --> W[Permission priming: notifications, Live Activities]
  U -- yes --> HOME[Home]
  W --> HOME
```

## 3. Client side

### 3.1 Google sign-in
- Library: `@react-native-google-signin/google-signin`, configured with `webClientId` (from Firebase), `hostedDomain: 'sastra.ac.in'`, `offlineAccess: false`.
- `hostedDomain` only filters the account picker. **Treat it as a UX hint, never as security.**
- `GoogleAuthProvider.credential(idToken)` → `auth().signInWithCredential()` (`@react-native-firebase/auth`).

### 3.2 Phone OTP
- `auth().verifyPhoneNumber('+91XXXXXXXXXX')` → on code → `PhoneAuthProvider.credential(verificationId, code)` → `currentUser.linkWithCredential(cred)`.
- Android: auto-retrieval (SMS Retriever) means the user often doesn't type the code.
- iOS: silent APNs verification first, then a reCAPTCHA fallback (needs the `REVERSED_CLIENT_ID` URL scheme).
- Resend is allowed after 30 s, with a maximum of 5 per hour (Firebase also enforces quotas).
- Input validation: `^[6-9]\d{9}$` before calling Firebase (Indian mobile).
- Error handling:
  - `auth/credential-already-in-use` → "This number is already linked to another SASTRA account."
  - `auth/invalid-verification-code` → inline error, keep the input.
  - `auth/too-many-requests` → "Try again later", disable for 15 minutes.

### 3.3 Session
- Firebase keeps the refresh token in the Keychain / Keystore-backed storage. The ID token (1-hour lifetime) is fetched with `getIdToken()` before every API call; it refreshes automatically.
- The API client adds `Authorization: Bearer <idToken>` + `X-Firebase-AppCheck: <token>`.
- On `401 TOKEN_EXPIRED` → force a refresh once and retry. On `401 TOKEN_REVOKED` / `403 USER_BANNED` → sign out locally and show the reason.

## 4. Server side

### 4.1 Firebase blocking function (layer 1)
Cloud Function `beforeUserCreated` (needs **Firebase Authentication with Identity Platform**, free up to 50k MAU on the Spark/Blaze tier):
```js
exports.beforecreated = beforeUserCreated((event) => {
  const email = (event.data.email || '').toLowerCase();
  const allowed = ['sastra.ac.in']; // mirrored from college_domain via config
  if (!event.data.emailVerified || !allowed.some(d => email.endsWith('@' + d))) {
    throw new HttpsError('permission-denied', 'DOMAIN_NOT_ALLOWED');
  }
});
```
This stops disallowed accounts from ever being created, which keeps the Firebase user table clean.

### 4.2 Spring Boot verification (layer 2, authoritative)
`FirebaseTokenFilter` (runs on every request except `/webhooks/**` and `/health`):
1. `FirebaseAuth.verifyIdToken(token, checkRevoked=false)`. Public keys are cached by the SDK.
2. Claims checks:
   - `email_verified == true`
   - `firebase.sign_in_provider == "google.com"` or the token has a `google.com` identity in `firebase.identities`
   - `lower(email)` ends with a domain in `college_domain` (cached in memory, refreshed every 5 minutes) → this gives `college_id`
3. Redis `denylist:uid:{uid}` exists → `403 USER_BANNED`. (Checking revocation on every call costs an RPC to Firebase, so we use our own denylist + `revokeRefreshTokens` instead. The worst case is that a banned user keeps access for < 1 minute, because the denylist write is synchronous.)
4. Phone gate: every endpoint except `/me/**` requires `phone_number` in the token **and** `user.phone_verified = true`. Otherwise `403 PHONE_REQUIRED`.
5. App Check: `X-Firebase-AppCheck` is verified (Admin SDK `appCheck().verifyToken`). Enforced on `/me/bootstrap`, `/quotes`, `/requests` POST and `/requests/*/accept`; monitor-only elsewhere at first.

### 4.3 `/me/bootstrap` (idempotent upsert)
- Upsert `app_user` by `firebase_uid`, set `email`, `college_id`, `display_name`, `photo_url`.
- If the email exists with a *different* uid (e.g. the Firebase user was deleted and recreated) → reattach to the existing row after re-checking the email, and write an audit log.
- Returns `{ user, phoneVerified, profileComplete, agentStatus }`.

### 4.4 `/me/phone/sync`
- Reads **only** `phone_number` from the verified token (never from the body).
- `UPDATE app_user SET phone_e164=?, phone_verified=true`. A unique index on `phone_e164` means `23505` → `409 PHONE_IN_USE` (this covers the race where Firebase allowed it in two projects/environments).
- Phone change later = repeat the OTP flow with `updatePhoneNumber`, then sync. Limit: one change per 30 days.

### 4.5 Bans & graduation
- Admin ban: `user.status=BANNED`, Redis denylist (no TTL), `FirebaseAuth.revokeRefreshTokens(uid)`, end their active Live Activities, auto-cancel their open requests (with refunds).
- Graduation / Workspace account deleted: the Google account no longer signs in, so Firebase refresh fails → natural logout. A nightly job flags users inactive for more than 180 days.

## 5. Permissions priming (after profile)
A single screen with two cards, each explaining **why** before the OS prompt:
1. **Notifications** (Android 13+ `POST_NOTIFICATIONS`, iOS `UNUserNotificationCenter`): "Know the moment an agent accepts your order."
2. **Live updates on lock screen**:
   - iOS: Live Activities are on by default; we check `ActivityAuthorizationInfo().areActivitiesEnabled` and deep-link to Settings if it's off.
   - Android 16+: if `NotificationManager.canPostPromotedNotifications()` is false, show "Allow Live Updates" → `Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS`.
Both are skippable; we ask again in context (on the first order tracking screen).

## 6. Edge cases

| Case | Handling |
|---|---|
| User has several Google accounts | The picker shows them all; only SASTRA ones get through layers 1 and 2 |
| Personal Gmail tries to sign in | Blocking function rejects it → "Please use your @sastra.ac.in account" |
| User signs in on a new phone | Same Firebase uid; the old device's push and Live Activity tokens are kept until they fail, then cleaned up |
| SMS doesn't arrive | Resend timer + "Change number" + "Having trouble?" help sheet; WhatsApp OTP is a later option (Firebase doesn't support it, would need MSG91) |
| User force-quits during OTP | `verificationId` is persisted in MMKV for 10 minutes, so the OTP screen comes back |
| Offline at launch with a cached user | Show cached Home read-only with an offline banner; block create/accept |
