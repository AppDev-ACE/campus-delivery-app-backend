-- SASTRA pilot college, its email domain and the default pricing (PLANS/04-fare-and-pricing.md §3).
INSERT INTO college (id, name, code, timezone)
VALUES ('01938000-0000-7000-8000-000000000001', 'SASTRA Deemed University', 'SASTRA', 'Asia/Kolkata');

INSERT INTO college_domain (domain, college_id)
VALUES ('sastra.ac.in', '01938000-0000-7000-8000-000000000001');

INSERT INTO pricing_config (id, college_id, version, effective_from, config)
VALUES ('01938000-0000-7000-8000-000000000002', '01938000-0000-7000-8000-000000000001', 1, '2026-01-01T00:00:00Z',
'{
  "baseFeePaise": 1000,
  "per100mPaise": 200,
  "minFeePaise": 1500,
  "maxFeePaise": 6000,
  "categoryMult": {"FOOD": 1.0, "PARCEL": 1.0, "ESSENTIALS": 1.0, "OTHER": 1.0},
  "sizeSurchargePaise": {"SMALL": 0, "MEDIUM": 500, "BULKY": 1500},
  "nightSurchargePaise": 1000,
  "nightStart": "21:30",
  "nightEnd": "06:00",
  "peakSurchargePaise": 0,
  "convenienceFlatPaise": 500,
  "convenienceItemsPct": 2.0,
  "convenienceCapPaise": 3000,
  "commissionPct": 15.0,
  "itemBufferPct": 15.0,
  "itemEstimateMaxPaise": 150000,
  "cancelFeeMaxPaise": 1000,
  "cancelFeeDeliveryPct": 50.0,
  "topupMaxPct": 25.0,
  "feeRoundUnitPaise": 10
}'::jsonb);
