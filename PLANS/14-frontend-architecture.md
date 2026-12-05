# 14 · Frontend Architecture (React Native CLI)

Current state: RN **0.88.1**, React 19.3, New Architecture (default), `@react-navigation` v7 tabs, `lucide-react-native`, one screen (`src/screens/home/HomeScreen.tsx`), `App.tsx` with tabs and placeholders.

## 1. Folder structure (feature-first, mirrors the backend)

```
src/
├── app/
│   ├── App.tsx                 # providers: SafeArea, QueryClient, Theme, Navigation
│   ├── navigation/
│   │   ├── RootNavigator.tsx   # AuthGate → OnboardingStack | AuthStack | MainTabs
│   │   ├── MainTabs.tsx        # Home · Deliver · Activity · Profile (from current App.tsx)
│   │   └── linking.ts          # campusdelivery://requests/:id, push deep links
│   └── providers/
├── features/
│   ├── onboarding/   screens/, components/
│   ├── auth/         screens/ (SignIn, WrongDomain, Phone, Otp, ProfileSetup, Permissions), hooks/useAuthGate.ts, api.ts
│   ├── home/         screens/HomeScreen.tsx   ← moved from src/screens/home, wired to data
│   ├── delivery/     screens/ (CreateRequest, Tracking, OrderDetail), components/ (LocationPicker, FareBreakdown, Stepper), api.ts, hooks/
│   ├── payment/      usePaymentFlow.ts (client state machine), PaymentProgressScreen.tsx, razorpay.ts
│   ├── agent/        screens/ (Feed, ActiveJob, Pickup, Handover, Earnings, Kyc*), api.ts
│   ├── chat/         screens/ChatScreen.tsx, stomp.ts
│   ├── notification/ fcm.ts, channels.ts, liveActivity.ts (JS wrapper of native modules)
│   └── profile/
├── shared/
│   ├── ui/           Button, Card, BottomSheet, OtpInput, SlideToConfirm, Skeleton, Banner, ...
│   ├── theme/        tokens.ts (doc 13), useTheme.ts
│   ├── api/          client.ts (fetch wrapper: token, App Check, Idempotency-Key, retry), generated/ (OpenAPI types)
│   ├── storage/      mmkv.ts (encrypted instance)
│   ├── utils/        money.ts (paise ↔ ₹ formatting), time.ts (IST)
│   └── hooks/        useNetInfo, useAppState
└── native/           TS specs for TurboModules (LiveActivity, LiveUpdate)
ios/DeliveryLiveActivity/   # Widget extension (SwiftUI)
ios/CampusDeliveryApp/LiveActivityModule.swift
android/app/src/main/java/.../liveupdate/  # LiveUpdateModule.kt, DeliveryMessagingService.kt
```

## 2. Libraries

| Need | Library | Notes |
|---|---|---|
| Firebase core/auth/messaging/app-check | `@react-native-firebase/app`, `/auth`, `/messaging`, `/app-check` | Check New Architecture support for the installed RN 0.88 before pinning |
| Google sign-in | `@react-native-google-signin/google-signin` | `hostedDomain` hint |
| Payments | `react-native-razorpay` | Check it builds under the New Architecture (interop layer); otherwise wrap Razorpay's native SDKs in a small TurboModule |
| Server state | `@tanstack/react-query` + persister on MMKV | Cache-first, retries, background refetch |
| Client state | `zustand` | Auth gate, payment flow, online status |
| Forms | `react-hook-form` + `zod` | Shared schemas for validation |
| Storage | `react-native-mmkv` (encrypted) | Never AsyncStorage for anything sensitive |
| Network status | `@react-native-community/netinfo` | Offline banner, pause mutations |
| Animations / gestures | `react-native-reanimated`, `react-native-gesture-handler` | SlideToConfirm, sheets |
| Bottom sheets | `@gorhom/bottom-sheet` | |
| Camera (bill) | `react-native-vision-camera` | Camera-only capture, compress with `react-native-compressor` |
| WebSocket STOMP | `@stomp/stompjs` | Built-in RN WebSocket |
| Errors | `@sentry/react-native` | Scrub PII |
| Icons | `lucide-react-native` (existing) | |

**Rule:** every new native dependency is checked against RN 0.88 + New Architecture in a spike branch before adoption (see doc 16, M0).

## 3. Navigation & auth gate
```
RootNavigator
 ├─ if !seenOnboarding → OnboardingStack
 ├─ else if !firebaseUser → AuthStack(SignIn, WrongDomain)
 ├─ else if !phoneVerified → AuthStack(Phone, Otp)
 ├─ else if !profileComplete → AuthStack(ProfileSetup, Permissions)
 └─ else → MainStack( MainTabs, CreateRequest, PaymentProgress, Tracking, Chat, Pickup, Handover, ... )
```
The gate state comes from `/me/bootstrap` (cached in MMKV so a cold start offline goes straight to MainTabs read-only).

## 4. API client behaviour
- Attaches `Authorization` (fresh `getIdToken()`), `X-Firebase-AppCheck`, `X-App-Version`, `X-Platform`.
- **Mutations:** generates an `Idempotency-Key` per user intent and keeps it in the mutation's variables, so React Query retries reuse it. Persisted mutations (`create request`, `pickup`, `handover`) resume after the app restarts.
- Retry: network errors and 5xx/409 `REQUEST_IN_PROGRESS` with exponential backoff (0.5, 1, 2, 4 s, max 4). **Never** retry 4xx business errors.
- Timeouts: 15 s default; 30 s for `/payments/verify`.
- 401 `TOKEN_EXPIRED` → force refresh once; `USER_BANNED` → global sign-out.

## 5. Weak-network strategy (PDF NFR-8)
- React Query cache persisted, so every list and the current order render instantly from cache.
- Payload budget: list endpoints ≤ 5 KB gzipped; images lazy and thumbnail-sized.
- Feed uses WebSocket deltas; it falls back to 10 s polling on failure.
- Tracking state machine is driven by the server snapshot `version`; out-of-order updates are ignored.
- Payment: the order id is persisted; relaunch resumes verification instead of creating a new order.
- Optimistic UI only for chat sends (with a retry indicator). **Never** for money or accept.

## 6. Native modules

### iOS `LiveActivityModule` (Swift, TurboModule)
Methods: `start`, `update`, `end`, `areEnabled`, `getPushToStartToken`. Events: `onPushToken`, `onPushToStartToken`, `onActivityStateChange`. Shares the `DeliveryAttributes` Swift file with the widget extension target.

### Android `LiveUpdateModule` (Kotlin)
Methods: `show(requestId, state)`, `update`, `end`, `canPostPromoted`, `openPromotionSettings`. `DeliveryMessagingService` extends `FirebaseMessagingService`: it handles `type=LA_UPDATE` natively (no JS boot) and delegates everything else to RN Firebase's handler. Uses `NotificationCompat.ProgressStyle` (AndroidX Core ≥ 1.17) with `setRequestPromotedOngoing(true)`; `targetSdk 36`.

### Push handling (JS)
- `messaging().setBackgroundMessageHandler` → updates the React Query cache for data pushes.
- Notification tap → deep link to `Tracking` / `Feed` / `Chat`.
- Android 13+ `POST_NOTIFICATIONS` prompt from the Permissions screen.

## 7. Migrating the existing code
1. Move `App.tsx` tab setup into `app/navigation/MainTabs.tsx`; keep the existing `tabBarActiveTintColor '#FF6B35'` via theme tokens.
2. Move `src/screens/home/HomeScreen.tsx` → `src/features/home/screens/HomeScreen.tsx`; replace hard-coded colours with tokens; replace the search box with category chips; wire "Request a Delivery" and categories to `CreateRequest` with a preselected category; "Become a Delivery Agent" → Deliver tab.
3. Add `RootNavigator` with the auth gate in front of the tabs.

## 8. Testing
- Unit: `money.ts`, payment flow reducer, OTP input, form schemas (Jest).
- Component: React Native Testing Library for Create Request, Payment Progress, Tracking states.
- E2E: **Maestro** flows (sign-in with a test SASTRA account on staging, create + pay with Razorpay test UPI `success@razorpay`, agent accept on a second simulator, handover).
- Device matrix: low-end Android (2 GB RAM, Android 9), Pixel on Android 16, iPhone SE (iOS 16), iPhone 15+ (iOS 18/26) with Dynamic Island.
