# 04 · Fare & Pricing

## 1. Principles
1. **The server is the only place a price is calculated.** The client shows a quote and sends back only `quote_id`.
2. **Deterministic**: the same inputs and the same `pricing_config.version` always give the same output. The calculator is a pure function and is unit-tested.
3. **Integer paise everywhere** (`long`). Rounding happens only at defined points, always `HALF_UP` to whole paise, and fee amounts are rounded *up* to the nearest ₹0.10 (or whatever unit is configured) for display neatness.
4. **Every value is configurable and versioned.** Each order stores the `pricing_version` it was quoted with.

## 2. Distance: campus point graph

### 2.1 Data
- `campus_location(id, college_id, name, zone, type[GATE|CANTEEN|HOSTEL|ACADEMIC|PARCEL_HUB|SHOP|OTHER], lat, lng, is_pickup, is_drop, active)`
- `location_distance(from_id, to_id, walking_m, updated_by, updated_at)`, stored for each **unordered** pair once (`from_id < to_id` CHECK), so it is symmetric by construction.

### 2.2 How the distances get filled in
1. Admin adds the points (lat/lng captured on-site with the admin console's "drop pin at my location").
2. A seed script computes the haversine distance × **1.3 detour factor** as an initial value for every pair.
3. Ops walk the ~20 most frequent pairs with a phone (Strava/Google Fit) and overwrite them with measured values.
4. **Shortest-path fill:** admins may enter only *adjacent* edges. A nightly job runs Floyd–Warshall (n ≤ 200 points → trivial) to fill the full matrix. Pairs with no path are marked unreachable and the UI hides them.
5. The matrix per college is cached in Redis (`dist:{college}:{version}`) and in the API's memory (it's ~40k ints).

### 2.3 Lookup
`distance(pickup, drop)` = matrix value. If it's missing → `422 ROUTE_NOT_SUPPORTED` (it never falls back to a guess).

## 3. Fee formulas

Config (`pricing_config` row, JSON, versioned, effective-from timestamp):

| Key | Default | Meaning |
|---|---|---|
| `base_fee` | ₹10.00 | Fixed component |
| `per_100m` | ₹2.00 | Per started 100 m |
| `min_fee` | ₹15.00 | Floor (before surcharges) |
| `max_fee` | ₹60.00 | Cap (before surcharges) |
| `category_mult` | FOOD 1.0, PARCEL 1.0, ESSENTIALS 1.0, OTHER 1.0 | Lets ops tune by category later |
| `size_surcharge` | SMALL 0, MEDIUM ₹5, BULKY ₹15 | Heavy or awkward items |
| `night_surcharge` | ₹10 for 21:30–06:00 | Night hours |
| `peak_surcharge` | ₹0 (off at launch) | Lunch rush, controlled by ops (not automatic surge, so it can't be gamed) |
| `convenience_flat` | ₹5.00 | Requester-paid platform fee |
| `convenience_pct_items` | 2% of item estimate | Only FOOD/ESSENTIALS |
| `convenience_cap` | ₹30.00 | |
| `commission_pct` | 15% of the delivery fee | Kept by the platform |
| `item_buffer_pct` | 15% | Item hold on top of the estimate |
| `item_estimate_max` | ₹1,500 | Limits the agent's out-of-pocket risk |
| `cancel_fee_after_accept` | ₹10 (or 50% of the delivery fee, whichever is lower) | Paid to the agent |

### 3.1 Formulas

```
d               = walking_m(pickup, drop)
distanceFee     = clamp(base_fee + ceil(d / 100) * per_100m, min_fee, max_fee)
deliveryFee     = round(distanceFee * category_mult) + size_surcharge + night_surcharge + peak_surcharge
convenienceFee  = min(convenience_flat + convenience_pct_items * itemEstimate, convenience_cap)   // itemEstimate = 0 for PARCEL/OTHER
itemHold        = ceilToRupee(itemEstimate * (1 + item_buffer_pct))                               // 0 for PARCEL/OTHER
TOTAL_CHARGED   = deliveryFee + convenienceFee + itemHold

platformCommission = round(deliveryFee * commission_pct)
agentDeliveryShare = deliveryFee - platformCommission

-- at handover (food/essentials) --
reimbursement   = min(actualBill, itemHold)
buffer_refund   = itemHold - reimbursement
agentTransfer   = agentDeliveryShare + reimbursement
platformKeeps   = platformCommission + convenienceFee
```

Invariant (checked in code and in the reconciliation report):
`agentTransfer + buffer_refund + platformKeeps == TOTAL_CHARGED` (+ any top-up).

### 3.2 Bill over the cap
If `actualBill > itemHold`, the agent can't finish pickup until one of these happens:
- the requester approves a **top-up** (`top_up = actualBill − itemHold`, max 25% of the estimate). This creates a second Razorpay order paid in-app, and the transfer includes it. Or
- the agent declines to buy (cancel before pickup, *no strike*, reason `PRICE_MISMATCH`).
The top-up prompt has a 10-minute timeout. If it lapses, the request is cancelled with a full refund and no strike.

## 4. Quote lifecycle
1. `POST /quotes` → validates the inputs and the points (same college, active, pickup ≠ drop) → computes → stores `quote:{id}` in Redis (TTL 300 s) with the full breakdown + `user_id` + `pricing_version`.
2. The quote id is a random 128-bit id (not guessable). The Redis value is bound to the user.
3. `POST /requests {quote_id}` → `GETDEL` (single-use) → checks the user matches → persists the breakdown into `delivery_request` columns.
4. Expired or used quote → `410 QUOTE_EXPIRED`. The app silently requests a new quote and, **if the total changed**, shows a "Price updated" sheet before payment.

Item estimate entry: the client sends `itemEstimatePaise`. The server checks it is > 0 and ≤ `item_estimate_max` for FOOD/ESSENTIALS, and that it is absent for the others.

## 5. Worked examples (default config)

**A. Parcel: Main Gate → Hostel V, 850 m, SMALL, 14:00**
- distanceFee = clamp(10 + 9×2, 15, 60) = ₹28 → deliveryFee ₹28
- convenience = ₹5 → **total ₹33.00**
- commission ₹4.20 → agent ₹23.80; platform gross ₹9.20; Razorpay MDR ≈ 2% × 33 + 18% GST ≈ ₹0.78 → platform net ≈ ₹8.42

**B. Food: Canteen A → Hostel II, 1.2 km, estimate ₹120, SMALL, 13:00**
- deliveryFee = 10 + 12×2 = ₹34
- convenience = 5 + 2.40 = ₹7.40
- itemHold = ceil(120 × 1.15) = ₹138
- **total ₹179.40**
- Actual bill ₹128 → reimbursement ₹128, buffer refund ₹10
- commission ₹5.10 → agentTransfer = 28.90 + 128 = **₹156.90**
- platformKeeps = 5.10 + 7.40 = ₹12.50 (check: 156.90 + 10 + 12.50 = 179.40 ✓)
- MDR ≈ 2% × 179.40 = 3.59 + GST 0.65 = ₹4.24 (Razorpay does **not** return the MDR on refunds) → platform net ≈ ₹8.26 before its own GST

**C. Bulky parcel at night: Parcel Hub → Hostel X, 2.5 km, BULKY, 22:30**
- distanceFee = clamp(10 + 25×2 = 60, 15, 60) = ₹60; + bulky ₹15 + night ₹10 = **deliveryFee ₹85**
- convenience ₹5 → **total ₹90**

**D. Food bill over cap**: estimate ₹200, itemHold ₹230, actual bill ₹250 → top-up request ₹20 (≤ 25% of 200 ✓). The requester pays → the transfer includes ₹250 reimbursement.

## 6. Why the platform doesn't lose money on small orders
The worst-case MDR is ~2.36% (incl. GST) on UPI-card/credit card; UPI P2M is often 0% for small amounts, but we must not depend on that. On a ₹33 order the platform keeps ₹9.20 gross; the MDR is ₹0.78. On a ₹1,700 food order the convenience fee caps at ₹30; the MDR is ≈ ₹40 → **loss**. To fix this:
- `convenience_pct_items` must be ≥ the MDR percentage; the cap is raised to ₹45, **or**
- the item hold is charged as a separate Razorpay order line with "pass-through" fee handling (Razorpay "Customer Fee Bearer" model can be enabled so the payer bears the gateway fee, shown as a line in the breakdown).
**Recommendation:** enable *Customer Fee Bearer* for orders above ₹500 total, and show "Payment gateway fee ₹X" in the breakdown. Confirm with Razorpay that Fee Bearer works together with Route on our account.

## 7. Tax & compliance notes (confirm with a CA before launch)
- The platform's revenue (commission + convenience fee) is a taxable service → GST at 18% once over the threshold; prices shown are **GST-inclusive**.
- As an e-commerce operator, check whether GST TCS (§52) or §9(5) applies to agent services; students are unregistered and below the threshold, but get a written opinion.
- Agents' earnings may be income for them; the earnings screen offers a downloadable annual statement.
- Route linked accounts need PAN; Razorpay handles the KYC.

## 8. Tests that must exist
- Table-driven tests for every example above + boundaries (d = 0 rejected, 100, 101, 2,500, 2,501 m; min/max clamps; night window edges 21:29/21:30/05:59/06:00 IST).
- Property test: `agentTransfer + refund + platformKeeps == totalCharged` for random inputs.
- Quote single use: two concurrent `POST /requests` with the same quote → exactly one succeeds.
