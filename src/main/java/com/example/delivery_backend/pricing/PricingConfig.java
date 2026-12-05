package com.example.delivery_backend.pricing;

import com.example.delivery_backend.common.ApiException;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.Map;

/** One versioned pricing_config.config document (PLANS/04 §3). All money in paise. */
public record PricingConfig(
        long baseFeePaise,
        long per100mPaise,
        long minFeePaise,
        long maxFeePaise,
        Map<String, BigDecimal> categoryMult,
        Map<String, Long> sizeSurchargePaise,
        long nightSurchargePaise,
        String nightStart,
        String nightEnd,
        long peakSurchargePaise,
        long convenienceFlatPaise,
        BigDecimal convenienceItemsPct,
        long convenienceCapPaise,
        BigDecimal commissionPct,
        BigDecimal itemBufferPct,
        long itemEstimateMaxPaise,
        long cancelFeeMaxPaise,
        BigDecimal cancelFeeDeliveryPct,
        BigDecimal topupMaxPct,
        long feeRoundUnitPaise
) {

    /** Rejects configs an admin could save that would break the calculator. */
    public void validate() {
        require(baseFeePaise >= 0 && per100mPaise >= 0, "fees must be >= 0");
        require(minFeePaise > 0 && maxFeePaise >= minFeePaise, "need 0 < minFee <= maxFee");
        require(categoryMult != null && categoryMult.keySet().containsAll(Category.NAMES), "categoryMult needs every category");
        require(sizeSurchargePaise != null && sizeSurchargePaise.keySet().containsAll(SizeClass.NAMES), "sizeSurchargePaise needs every size");
        categoryMult.values().forEach(m -> require(m.signum() > 0, "categoryMult must be > 0"));
        sizeSurchargePaise.values().forEach(v -> require(v >= 0, "size surcharge must be >= 0"));
        require(nightSurchargePaise >= 0 && peakSurchargePaise >= 0, "surcharges must be >= 0");
        try {
            LocalTime.parse(nightStart);
            LocalTime.parse(nightEnd);
        } catch (RuntimeException e) {
            throw ApiException.validation("nightStart/nightEnd must be HH:mm");
        }
        require(convenienceFlatPaise >= 0 && convenienceCapPaise >= convenienceFlatPaise, "convenience cap must be >= flat fee");
        requirePct(convenienceItemsPct, "convenienceItemsPct");
        requirePct(commissionPct, "commissionPct");
        requirePct(itemBufferPct, "itemBufferPct");
        requirePct(cancelFeeDeliveryPct, "cancelFeeDeliveryPct");
        requirePct(topupMaxPct, "topupMaxPct");
        require(itemEstimateMaxPaise > 0, "itemEstimateMaxPaise must be > 0");
        require(cancelFeeMaxPaise >= 0, "cancelFeeMaxPaise must be >= 0");
        require(feeRoundUnitPaise >= 1 && feeRoundUnitPaise <= 100, "feeRoundUnitPaise must be 1..100");
    }

    private static void requirePct(BigDecimal value, String name) {
        require(value != null && value.signum() >= 0 && value.compareTo(BigDecimal.valueOf(100)) <= 0, name + " must be 0..100");
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw ApiException.validation("Invalid pricing config: " + message);
        }
    }
}
