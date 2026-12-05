package com.example.delivery_backend.pricing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure, deterministic fare maths (PLANS/04 §3.1). Same inputs + same config → same output.
 * Integer paise throughout; rounding only at the documented points.
 */
public final class FareCalculator {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private FareCalculator() {
    }

    public record Line(String label, long paise) {
    }

    public record Breakdown(
            int distanceM,
            long deliveryFeePaise,
            long convenienceFeePaise,
            long itemEstimatePaise,
            long itemHoldPaise,
            long commissionPaise,
            long agentSharePaise,
            long cancelFeePaise,
            long totalPaise,
            boolean night,
            List<Line> lines
    ) {
    }

    /** Money split at handover (PLANS/04 §3.1 "at handover"). */
    public record Settlement(
            long agentTransferPaise,       // from the main payment: agent share + reimbursement up to the hold
            long topupReimbursePaise,      // from the top-up payment
            long bufferRefundPaise,        // unused item hold back to the requester
            long platformKeepsPaise
    ) {
    }

    public static Breakdown quote(PricingConfig c, int distanceM, Category category, SizeClass size,
                                  long itemEstimatePaise, LocalTime localTime) {
        if (distanceM <= 0) {
            throw new IllegalArgumentException("distance must be > 0");
        }
        long estimate = category.hasItemCost() ? itemEstimatePaise : 0;

        long steps = (distanceM + 99) / 100; // ceil(d / 100)
        long distanceFee = clamp(c.baseFeePaise() + steps * c.per100mPaise(), c.minFeePaise(), c.maxFeePaise());
        long multiplied = BigDecimal.valueOf(distanceFee).multiply(c.categoryMult().get(category.name()))
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
        long sizeFee = c.sizeSurchargePaise().get(size.name());
        boolean night = isNight(localTime, LocalTime.parse(c.nightStart()), LocalTime.parse(c.nightEnd()));
        long nightFee = night ? c.nightSurchargePaise() : 0;
        long deliveryFee = ceilTo(multiplied, c.feeRoundUnitPaise()) + sizeFee + nightFee + c.peakSurchargePaise();

        long pctOfItems = pct(estimate, c.convenienceItemsPct());
        long convenience = Math.min(ceilTo(c.convenienceFlatPaise() + pctOfItems, c.feeRoundUnitPaise()), c.convenienceCapPaise());

        long itemHold = estimate == 0 ? 0
                : ceilTo(BigDecimal.valueOf(estimate).multiply(BigDecimal.ONE.add(c.itemBufferPct().divide(HUNDRED)))
                        .setScale(0, RoundingMode.CEILING).longValueExact(), 100);

        long commission = pct(deliveryFee, c.commissionPct());
        long agentShare = deliveryFee - commission;
        long cancelFee = Math.min(c.cancelFeeMaxPaise(), pct(deliveryFee, c.cancelFeeDeliveryPct()));
        long total = deliveryFee + convenience + itemHold;

        List<Line> lines = new ArrayList<>();
        lines.add(new Line("Delivery fee (" + distanceM + " m)", ceilTo(multiplied, c.feeRoundUnitPaise())));
        if (sizeFee > 0) {
            lines.add(new Line(size.name().charAt(0) + size.name().substring(1).toLowerCase() + " item surcharge", sizeFee));
        }
        if (nightFee > 0) {
            lines.add(new Line("Night surcharge", nightFee));
        }
        if (c.peakSurchargePaise() > 0) {
            lines.add(new Line("Peak hours surcharge", c.peakSurchargePaise()));
        }
        lines.add(new Line("Convenience fee", convenience));
        if (itemHold > 0) {
            lines.add(new Line("Item amount (estimate + " + c.itemBufferPct().stripTrailingZeros().toPlainString()
                    + "% buffer, unused part refunded)", itemHold));
        }
        return new Breakdown(distanceM, deliveryFee, convenience, estimate, itemHold, commission, agentShare, cancelFee,
                total, night, List.copyOf(lines));
    }

    /**
     * @param actualBillPaise bill entered at pickup (0 for PARCEL/OTHER)
     * @param topupPaidPaise  captured top-up amount, 0 if none
     */
    public static Settlement settle(long agentSharePaise, long commissionPaise, long convenienceFeePaise,
                                    long itemHoldPaise, long actualBillPaise, long topupPaidPaise) {
        long reimbursementMain = Math.min(actualBillPaise, itemHoldPaise);
        long topupReimburse = Math.min(Math.max(actualBillPaise - itemHoldPaise, 0), topupPaidPaise);
        long bufferRefund = itemHoldPaise - reimbursementMain;
        return new Settlement(agentSharePaise + reimbursementMain, topupReimburse, bufferRefund,
                commissionPaise + convenienceFeePaise);
    }

    /** Night window that may wrap midnight: [start, end). 21:30–06:00 → 21:30 and 05:59 are night, 06:00 is not. */
    static boolean isNight(LocalTime t, LocalTime start, LocalTime end) {
        if (start.equals(end)) {
            return false;
        }
        if (start.isBefore(end)) {
            return !t.isBefore(start) && t.isBefore(end);
        }
        return !t.isBefore(start) || t.isBefore(end);
    }

    static long pct(long amount, BigDecimal percent) {
        return BigDecimal.valueOf(amount).multiply(percent).divide(HUNDRED, 0, RoundingMode.HALF_UP).longValueExact();
    }

    static long ceilTo(long amount, long unit) {
        return ((amount + unit - 1) / unit) * unit;
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }
}
