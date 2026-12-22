package com.example.delivery_backend.pricing;

import com.example.delivery_backend.common.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Version 1 (seeded config): the original worked examples and PLANS/04 §8 boundaries. Version 2: PricingV2Test. */
class FareCalculatorTest {

    static final PricingConfig DEFAULT = loadSeededConfig();

    /** Reads the exact JSON seeded by V4__seed_sastra.sql, so the test and the database can't drift apart. */
    static PricingConfig loadSeededConfig() {
        try (InputStream in = FareCalculatorTest.class.getResourceAsStream("/db/migration/V4__seed_sastra.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("'(\\{.*?})'::jsonb", Pattern.DOTALL).matcher(sql);
            assertThat(m.find()).isTrue();
            PricingConfig config = Json.read(m.group(1), PricingConfig.class);
            config.validate();
            return config;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void exampleA_parcelMainGateToHostel850mSmallAfternoon() {
        var b = FareCalculator.quote(DEFAULT, 850, Category.PARCEL, SizeClass.SMALL, 0, LocalTime.of(14, 0));
        assertThat(b.deliveryFeePaise()).isEqualTo(2800);
        assertThat(b.convenienceFeePaise()).isEqualTo(500);
        assertThat(b.itemHoldPaise()).isZero();
        assertThat(b.totalPaise()).isEqualTo(3300);
        assertThat(b.commissionPaise()).isEqualTo(420);
        assertThat(b.agentSharePaise()).isEqualTo(2380);
    }

    @Test
    void exampleB_foodWithEstimateAndBufferRefundAtHandover() {
        var b = FareCalculator.quote(DEFAULT, 1200, Category.FOOD, SizeClass.SMALL, 12000, LocalTime.of(13, 0));
        assertThat(b.deliveryFeePaise()).isEqualTo(3400);
        assertThat(b.convenienceFeePaise()).isEqualTo(740);
        assertThat(b.itemHoldPaise()).isEqualTo(13800);
        assertThat(b.totalPaise()).isEqualTo(17940);
        assertThat(b.commissionPaise()).isEqualTo(510);

        var s = FareCalculator.settle(b.agentSharePaise(), b.commissionPaise(), b.convenienceFeePaise(),
                b.itemHoldPaise(), 12800, 0);
        assertThat(s.agentTransferPaise()).isEqualTo(15690);
        assertThat(s.bufferRefundPaise()).isEqualTo(1000);
        assertThat(s.platformKeepsPaise()).isEqualTo(1250);
        assertThat(s.agentTransferPaise() + s.bufferRefundPaise() + s.platformKeepsPaise()).isEqualTo(b.totalPaise());
    }

    @Test
    void exampleC_bulkyParcelAtNightHitsTheCapPlusSurcharges() {
        var b = FareCalculator.quote(DEFAULT, 2500, Category.PARCEL, SizeClass.BULKY, 0, LocalTime.of(22, 30));
        assertThat(b.deliveryFeePaise()).isEqualTo(8500);
        assertThat(b.convenienceFeePaise()).isEqualTo(500);
        assertThat(b.totalPaise()).isEqualTo(9000);
        assertThat(b.night()).isTrue();
    }

    @Test
    void exampleD_billOverCapIsCoveredByTopUp() {
        var b = FareCalculator.quote(DEFAULT, 1000, Category.FOOD, SizeClass.SMALL, 20000, LocalTime.NOON);
        assertThat(b.itemHoldPaise()).isEqualTo(23000);
        long topup = 25000 - b.itemHoldPaise();
        assertThat(topup).isEqualTo(2000).isLessThanOrEqualTo(20000 / 4);

        var s = FareCalculator.settle(b.agentSharePaise(), b.commissionPaise(), b.convenienceFeePaise(),
                b.itemHoldPaise(), 25000, topup);
        assertThat(s.agentTransferPaise() + s.topupReimbursePaise() - b.agentSharePaise()).isEqualTo(25000);
        assertThat(s.bufferRefundPaise()).isZero();
        assertThat(s.agentTransferPaise() + s.topupReimbursePaise() + s.bufferRefundPaise() + s.platformKeepsPaise())
                .isEqualTo(b.totalPaise() + topup);
    }

    @ParameterizedTest(name = "{0} m -> {1} paise")
    @CsvSource({
            "1, 1500",     // 10 + 1x2 = 12 -> min 15
            "100, 1500",   // 10 + 2 = 12 -> min 15
            "101, 1500",   // 10 + 2x2 = 14 -> min 15
            "300, 1600",   // 10 + 3x2 = 16
            "2500, 6000",  // 10 + 25x2 = 60 = max
            "2501, 6000",  // 10 + 26x2 = 62 -> max 60
    })
    void distanceBoundariesAndClamps(int metres, long expectedDeliveryFee) {
        var b = FareCalculator.quote(DEFAULT, metres, Category.PARCEL, SizeClass.SMALL, 0, LocalTime.NOON);
        assertThat(b.deliveryFeePaise()).isEqualTo(expectedDeliveryFee);
    }

    @Test
    void zeroDistanceIsRejected() {
        assertThatThrownBy(() -> FareCalculator.quote(DEFAULT, 0, Category.PARCEL, SizeClass.SMALL, 0, LocalTime.NOON))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{0} night={1}")
    @CsvSource({"21:29, false", "21:30, true", "00:00, true", "05:59, true", "06:00, false", "12:00, false"})
    void nightWindowEdgesInLocalTime(String time, boolean night) {
        var b = FareCalculator.quote(DEFAULT, 850, Category.PARCEL, SizeClass.SMALL, 0, LocalTime.parse(time));
        assertThat(b.night()).isEqualTo(night);
        assertThat(b.deliveryFeePaise()).isEqualTo(night ? 3800 : 2800);
    }

    @Test
    void convenienceFeeIsCapped() {
        var b = FareCalculator.quote(DEFAULT, 500, Category.FOOD, SizeClass.SMALL, 150000, LocalTime.NOON);
        assertThat(b.convenienceFeePaise()).isEqualTo(3000);
    }

    @Test
    void cancelFeeIsLowerOfTenRupeesAndHalfTheDeliveryFee() {
        assertThat(FareCalculator.quote(DEFAULT, 850, Category.PARCEL, SizeClass.SMALL, 0, LocalTime.NOON).cancelFeePaise())
                .isEqualTo(1000);
        assertThat(FareCalculator.quote(DEFAULT, 50, Category.PARCEL, SizeClass.SMALL, 0, LocalTime.NOON).cancelFeePaise())
                .isEqualTo(750);
    }

    @Test
    void parcelIgnoresAnyItemEstimate() {
        var b = FareCalculator.quote(DEFAULT, 850, Category.PARCEL, SizeClass.SMALL, 99999, LocalTime.NOON);
        assertThat(b.itemHoldPaise()).isZero();
        assertThat(b.convenienceFeePaise()).isEqualTo(500);
    }

    /** Property from PLANS/04 §8: agentTransfer + refund + platformKeeps == totalCharged (+ top-up). */
    @Test
    void moneyInvariantHoldsForRandomOrders() {
        Random random = new Random(42);
        for (int i = 0; i < 10_000; i++) {
            Category category = Category.values()[random.nextInt(4)];
            SizeClass size = SizeClass.values()[random.nextInt(3)];
            int metres = 1 + random.nextInt(4000);
            long estimate = category.hasItemCost() ? 100 + random.nextInt(150_000) : 0;
            LocalTime time = LocalTime.of(random.nextInt(24), random.nextInt(60));
            var b = FareCalculator.quote(DEFAULT, metres, category, size, estimate, time);

            assertThat(b.totalPaise()).isEqualTo(b.deliveryFeePaise() + b.convenienceFeePaise() + b.itemHoldPaise());
            assertThat(b.agentSharePaise() + b.commissionPaise()).isEqualTo(b.deliveryFeePaise());

            long bill = category.hasItemCost() ? random.nextLong(1, b.itemHoldPaise() + estimate / 4 + 1) : 0;
            long topup = Math.max(0, bill - b.itemHoldPaise());
            var s = FareCalculator.settle(b.agentSharePaise(), b.commissionPaise(), b.convenienceFeePaise(),
                    b.itemHoldPaise(), bill, topup);
            assertThat(s.agentTransferPaise() + s.topupReimbursePaise() + s.bufferRefundPaise() + s.platformKeepsPaise())
                    .as("order %d", i)
                    .isEqualTo(b.totalPaise() + topup);
            assertThat(s.bufferRefundPaise()).isNotNegative();
        }
    }
}
