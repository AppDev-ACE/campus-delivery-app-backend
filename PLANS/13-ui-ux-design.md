# 13 · UI/UX Design

## 1. Design principles
1. **Two taps to the thing you came for.** Requesters open the app to request or track. Agents open it to go online or accept. Home puts those first.
2. **Money is always explicit.** Every rupee has a labelled line before payment, and every refund has a visible status.
3. **The app tells you what happens next.** Every screen in a flow shows the current step, the next step and how long it should take.
4. **Built for bad networks.** UI comes from the cache first, a clear offline banner appears, no action is lost (idempotent retries) and nothing gets submitted twice.
5. **Safety by design.** No phone numbers anywhere, the OTP sits behind "tap to reveal", and handover is confirmed both ways.

## 2. Design system (evolves the existing `HomeScreen.tsx` look)

### 2.1 Color tokens
| Token | Value | Use |
|---|---|---|
| `brand.500` | `#FF6B35` (existing) | Brand surfaces, illustrations, icons, banner backgrounds, tab active tint |
| `brand.600` | `#E8551F` | **Primary button fill** (white 18 px bold text → 3.6:1, passes AA for large text) |
| `brand.700` | `#C2410C` | Text links and small orange text on white (5.2:1, passes AA) |
| `brand.50` | `#FFF0E9` (existing) | Tinted cards, icon chips |
| `ink.900` | `#1A1A1A` | Primary text |
| `ink.600` | `#5C5C5C` | Secondary text (≥ 4.5:1 on white) |
| `ink.400` | `#8A8A8A` | Placeholder/disabled only (existing `#999` → replace for contrast) |
| `surface` | `#FFFFFF` / `bg` `#FAFAFA` (existing) | |
| `line` | `#EEEEEE` (existing) | Borders |
| `success` | `#15803D` | Delivered, payment success |
| `warning` | `#B45309` | Pending, awaiting top-up |
| `danger` | `#B91C1C` | Errors, cancel |
| `info` | `#1D4ED8` | Info banners |
Dark mode: same token names mapped to a dark palette (`bg #0F0F10`, `surface #1A1A1C`, `brand.500` stays).

> Accessibility note: white text on `#FF6B35` is only 2.8:1 and fails WCAG. Keep `#FF6B35` for surfaces/icons and use `brand.600` behind white button text.

### 2.2 Type, spacing, shape
- Font: system (SF Pro / Roboto) for performance and Dynamic Type support. Scale: 28/34 display, 22/28 title, 18/24 headline, 16/22 body, 14/20 callout, 12/16 caption. Supports OS font scaling up to 200% (layouts wrap, never truncate prices).
- Spacing: 4-pt base, 8-pt rhythm (4, 8, 12, 16, 20, 24, 32). Screen padding 20 (existing).
- Radius: 12 (inputs, buttons, existing), 16 (cards), 24 (bottom sheets).
- Elevation: border-first (existing style); shadows only on sheets/FAB.
- Icons: `lucide-react-native` (already installed), 20/24 px, stroke 2.
- Motion: 200 ms ease-out standard, 300 ms sheets; respect "Reduce Motion".
- Haptics: success (payment confirmed, delivered), warning (OTP wrong), selection (slide-to-accept).

### 2.3 Components
`Button` (primary/secondary/ghost/destructive, loading state, disabled), `SlideToConfirm` (accept, handover), `Card`, `ListItem`, `LocationPicker` (searchable, grouped by zone, recent first), `MoneyRow` / `FareBreakdown`, `Stepper` (4-step delivery progress, same steps as the Live Activity), `StatusPill`, `Banner` (offline/info/error), `OtpInput` (4 and 6 digits, auto-fill), `Avatar` + `RatingBadge`, `BottomSheet`, `EmptyState`, `Skeleton`, `Toast`, `ChatBubble`, `Toggle` (online).

## 3. Information architecture

```mermaid
flowchart TD
  subgraph Gate[Auth gate]
    OB[Onboarding] --> SI[Sign in] --> PH[Phone] --> OTP[OTP] --> PR[Profile setup] --> PERM[Permissions]
  end
  PERM --> Tabs
  subgraph Tabs[Bottom tabs]
    H[Home]
    D[Deliver<br/>agent mode]
    A[Activity<br/>orders history]
    P[Profile]
  end
  H --> CR[Create request flow] --> PAY[Payment] --> TR[Tracking]
  TR --> CH[Chat]
  TR --> OTPR[Handover code]
  TR --> RT[Rate & review]
  D --> KYC[Become an agent / KYC]
  D --> FEED[Request feed] --> JOB[Active job] --> PU[Pickup + bill] --> HO[Handover OTP entry]
  D --> ERN[Earnings]
  A --> DET[Order details] --> ISS[Report issue]
  P --> SET[Settings / Notifications / Privacy / Help]
```
The existing tabs `Home · Deliveries · Activity · Profile` are kept, with **"Deliveries" renamed "Deliver"** (agent mode) to make the dual role clear. A floating "Active order" pill sits above the tab bar on every tab while an order is in progress.

## 4. Screens

### 4.1 Onboarding (3 slides, skippable)
```
┌──────────────────────────────┐
│                       Skip   │
│                              │
│        [illustration]        │
│   🛵  Get it delivered       │
│   across campus              │
│   Canteen food, parcels,     │
│   essentials, brought by     │
│   fellow SASTRA students.    │
│                              │
│          ● ○ ○               │
│  [        Next         ]     │
└──────────────────────────────┘
```
Slides: (1) Get it delivered · (2) Earn in your free hours · (3) Safe & verified: "Only @sastra.ac.in students. OTP handover. Payments protected by Razorpay." The last slide's CTA is "Get started" → Sign in.

### 4.2 Sign in
```
┌──────────────────────────────┐
│   [logo]  Campus Delivery    │
│                              │
│   Sign in with your SASTRA   │
│   Google account             │
│                              │
│  [ G  Continue with Google ] │
│                              │
│  Only @sastra.ac.in accounts │
│  can sign in.                │
│                              │
│  By continuing you agree to  │
│  Terms · Privacy             │
└──────────────────────────────┘
```
**Wrong domain screen:** illustration, "That's not a SASTRA account", shows the email used, buttons "Use another account" (signs out of Google and re-prompts) and "Why?" (explains the community-only policy).

### 4.3 Phone & OTP
```
┌──────────────────────────────┐
│ ←  Step 1 of 3               │
│ Add your mobile number       │
│ Used for delivery safety and │
│ never shown to other users.  │
│ ┌────┬─────────────────────┐ │
│ │+91 │ 98765 43210         │ │
│ └────┴─────────────────────┘ │
│ [        Send OTP       ]    │
└──────────────────────────────┘
┌──────────────────────────────┐
│ ←  Step 2 of 3               │
│ Enter the 6-digit code sent  │
│ to +91 98765 43210  (Edit)   │
│   [ 4 ][ 8 ][ 1 ][ _ ][ _ ][ _ ] │
│ Resend in 0:24               │
│ [        Verify         ]    │
└──────────────────────────────┘
```
Auto-fill: Android SMS Retriever, iOS `textContentType="oneTimeCode"`. Wrong code → shake + "That code didn't match" with the input kept.

### 4.4 Profile setup (Step 3 of 3)
Name (prefilled from Google), "Where should we usually deliver to?" → LocationPicker (drop points only), optional room/wing (encrypted, shown to the agent only after pickup). CTA "Finish".

### 4.5 Permissions priming
Two cards with a toggle-like CTA each: "Order updates" (notifications) and "Live progress on lock screen" (Live Activities / Live Updates). "Not now" is always available.

### 4.6 Home (requester-first, evolves the current HomeScreen)
```
┌──────────────────────────────┐
│ Hello, Priya 👋        🔔(2) │
│ 📍 Hostel II  ▾              │
│ ┌──────────────────────────┐ │
│ │ ● Order on the way        │ │  ← Active order card (only if any)
│ │ Ravi · Canteen A → Hostel │ │
│ │ ███████████░░░░  On way   │ │
│ └──────────────────────────┘ │
│ What do you need?            │
│ [🍽 Food] [📦 Parcel] [🛍 Essentials] │
│ [   Request a delivery  →  ] │
│ Recent                       │
│  Parcel · Main Gate · ₹33 ✓  │
│ ┌──────────────────────────┐ │
│ │ Earn in your free hours   │ │
│ │ Become a delivery agent → │ │
│ └──────────────────────────┘ │
├──────────────────────────────┤
│ Home  Deliver  Activity  Me  │
└──────────────────────────────┘
```
The search box from the current Home is replaced by category chips (search had no backing). The location chip changes the default drop point.

### 4.7 Create request (single scrolling form with a sticky price bar; ≤ 6 taps for repeat users)
```
┌──────────────────────────────┐
│ ←  New request         Food  │
│ PICKUP                        │
│ ○ Canteen A           change │
│ DROP                          │
│ ● Hostel II (default) change │
│ ─────────────────────────────│
│ What should they get?        │
│ [ 2 × Veg fried rice       ] │
│ Estimated item cost          │
│ [ ₹ 120                    ] │
│ Size  (•) Small ( ) Medium ( ) Bulky │
│ Notes for agent (optional)   │
│ [ Less spicy, extra sauce  ] │
├──────────────────────────────┤
│ 1.2 km · ₹179.40   [Review ▸]│ ← sticky, live re-quote (debounced 400 ms)
└──────────────────────────────┘
```
- Parcel variant: courier (Amazon/Flipkart/Myntra/Other), name on parcel, last 4 of tracking ID, no item cost.
- Smart defaults: last pickup for this category, default drop, last size.
- Validation is inline; the price bar shows a skeleton while quoting, and "Can't deliver between these points" if the route is unsupported.

### 4.8 Fare breakdown (bottom sheet) → Pay
```
┌──────────────────────────────┐
│ Review & pay                 │
│ Canteen A → Hostel II · 1.2km│
│ Delivery fee           ₹34.00│
│ Convenience fee         ₹7.40│
│ Item cost (est. ₹120 + 15%   │
│  buffer, unused refunded)  ₹138.00 │
│ ─────────────────────────────│
│ Total                 ₹179.40│
│ ⓘ Agent gets the delivery fee│
│   minus a small platform cut.│
│ Cancel free until accepted.  │
│ [   Pay ₹179.40 securely   ] │
│  🔒 Razorpay · UPI · Cards    │
└──────────────────────────────┘
```

### 4.9 Payment progress (see doc 06 §8 for the state machine)
```
┌──────────────────────────────┐
│                              │
│     ✓  Paid                  │
│     ◌  Confirming payment…   │
│     ○  Finding an agent      │
│                              │
│  Don't close the app or pay  │
│  again, this takes seconds.  │
└──────────────────────────────┘
```
Failure state: red icon, mapped message, `[Try again]` `[Change method]` `[Cancel request]`. Pending state: amber, "Your bank is taking a moment…".

### 4.10 Tracking (requester)
```
┌──────────────────────────────┐
│ ←  Order #A7F3        Help   │
│  ●───●───◐───○               │
│ Finding  Assigned  On way  Arrived│
│ Ravi is on the way 🛵         │
│ ┌──────────────────────────┐ │
│ │ (R) Ravi K  ★4.8 · 52 del │ │
│ │ [💬 Chat]                 │ │
│ └──────────────────────────┘ │
│ ┌──────────────────────────┐ │
│ │ Handover code             │ │
│ │ ••••   [Tap to reveal]    │ │
│ │ Share only when you have  │ │
│ │ your item.                │ │
│ └──────────────────────────┘ │
│ Canteen A → Hostel II        │
│ 2 × Veg fried rice · ₹138 hold│
│ Bill: ₹128 [view photo]      │
│ [ Cancel request ]  (state-aware) │
└──────────────────────────────┘
```
- "Finding" state: a pulsing radar animation, "Notified N agents nearby", countdown "We'll refund automatically if no one accepts in 18:42".
- Cancel shows a preview sheet with the exact refund amount before confirming.
- Top-up sheet (actionable push lands here): "Bill is ₹250 (₹20 over the hold). Approve ₹20?" `[Pay ₹20]` `[Decline & cancel]`, with the bill photo.
- Delivered: confetti-lite, refund line "₹10 unused buffer refunded", rating sheet.

### 4.11 Deliver tab (agent mode)
States:
1. **Not an agent** → marketing card + "Become an agent" → KYC flow (4 steps: About you → PAN → Bank → Review), then the status screen "Under review (usually < 24 h)".
2. **KYC activated, offline:** a big toggle "Go online", a "I'm near: [Library ▾]" picker, today's earnings.
3. **Online:** feed.
```
┌──────────────────────────────┐
│ ● Online · near Library  [⏻] │
│ Today ₹186 · 6 deliveries    │
│ ┌──────────────────────────┐ │
│ │ 🍽 Food · 2 min ago        │ │
│ │ Canteen A → Hostel II     │ │
│ │ 1.2 km · Earn ₹28.90      │ │
│ │ + ₹138 reimbursed (bill)  │ │
│ │ [ ⟶ Slide to accept     ] │ │
│ └──────────────────────────┘ │
│ ┌──────────────────────────┐ │
│ │ 📦 Parcel · just now       │ │
│ │ Main Gate → Hostel V ...  │ │
└──────────────────────────────┘
```
- Slide-to-accept prevents accidental taps. On `ALREADY_TAKEN` the card collapses with "Taken by another agent" (no error dialog).
- Food cards clearly say "You pay at the counter, reimbursed up to ₹138".
4. **Active job** (replaces the feed): stepper + checklist:
   - "Go to Canteen A" → `[I've picked it up]` → (food) camera for the bill + amount input → if over the cap, a top-up request is sent automatically and the agent sees "Waiting for Priya to approve ₹20".
   - "Deliver to Hostel II, Room 214 (revealed now)" → `[I've arrived]` → `[Enter handover code]`.
   - Chat button, "Can't complete? Cancel" (before pickup; shows the strike warning).
```
┌──────────────────────────────┐
│ Enter Priya's code           │
│     [ _ ][ _ ][ _ ][ _ ]      │
│ 5 attempts left              │
│ Ask the requester to open the│
│ app and read their code.     │
└──────────────────────────────┘
```
5. **Earnings:** period switcher, total, list with status pills `On hold until 3:40 PM` → `Processing` → `Settled to ••4821`.

### 4.12 Activity tab
Segmented "Requests | Deliveries", grouped by date, filters by status. Order detail = timeline (from `status_event`), money section (paid, refunds, statuses), chat transcript (read-only after 24 h), "Report an issue".

### 4.13 Profile
Avatar, name, verified badges ("SASTRA ✓", "Phone ✓"), rating, default drop point, Agent settings (bank last 4, quiet hours), Notifications, Live updates settings link, Privacy (export / delete), Help & FAQ, Terms, Sign out.

### 4.14 Chat
Standard bubbles, quick-reply chips, masked-content hint, system messages for status changes ("Ravi picked up your order"), read receipts. Header shows the order, not a phone number.

### 4.15 Issue report & rating
Category grid → description → optional photo → submit → ticket status in the order detail. Rating: 5 stars + tags ("On time", "Friendly", "Careful with items") + optional text; one-time, skippable.

## 5. System states on every screen

| State | Pattern |
|---|---|
| Loading (first) | Skeletons matching the layout, never a blank spinner |
| Loading (refresh) | Pull-to-refresh, data stays visible |
| Empty | Illustration + one-line reason + primary action ("No deliveries yet → Request one") |
| Offline | Sticky top banner "You're offline. Showing saved info." Create/accept/pay buttons disabled with a reason |
| Error (recoverable) | Inline message + Retry; never raw error codes (traceId under "Details") |
| Force update | Blocking screen with a store link when below `minSupportedVersion` |
| Maintenance | Banner from `/config/app` ("Payments are slow right now…") |

## 6. Live Activity / Live Update visual spec
- **iOS Lock Screen (expanded banner):** left: category icon in a `brand.500` circle; centre: "On the way · Ravi", "Canteen A → Hostel II"; bottom: 4-segment progress bar (`brand.500` fill on `#FFFFFF33`). Dynamic Island compact: leading scooter glyph, trailing stage number "3/4"; minimal: scooter glyph; expanded: route + stage + "Open" button.
- **Android Live Update:** ProgressStyle with 4 coloured segments, tracker icon = scooter, title "On the way", text "Ravi · Canteen A → Hostel II", status-bar chip short text "On way" / "Arrived".
- Never shows: OTP, price, room number, phone.

## 7. Accessibility checklist
- Touch targets ≥ 44×44 pt; slide controls have a double-tap alternative for screen readers (`accessibilityActions`).
- Every icon-only button has an `accessibilityLabel`; the progress stepper announces "Step 3 of 4, on the way".
- Price changes and status changes use `accessibilityLiveRegion="polite"` / `AccessibilityInfo.announceForAccessibility`.
- Color is never the only signal (icons + text on status pills).
- Tested with TalkBack + VoiceOver, 200% font scale, and Reduce Motion.

## 8. Copy guidelines
Short, friendly and specific about money and time: "₹10 refund on its way (3–5 days, usually instant on UPI)" rather than "Refund processed". Use Indian English and the ₹ symbol, with two decimals only when there are paise.

## 9. Usability validation
- Clickable Figma prototype of flows 4.1 → 4.10 and agent 4.11. Test with 5 requesters + 5 agents from different hostels.
- Success criteria: request + pay in ≤ 45 s, 5/5 correctly explain what the item buffer means, 5/5 agents complete the handover without help.
