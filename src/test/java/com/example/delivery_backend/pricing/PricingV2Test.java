package com.example.delivery_backend.pricing;

import com.example.delivery_backend.common.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pricing version 2 (resources/pricing/v2.json, published through POST /v1/admin/pricing): requesters pay less,
 * the platform takes the whole cut, and agents never earn less than under the seeded version 1.
 */
class PricingV2Test {

    private static final PricingConfig V1 = FareCalculatorTest.DEFAULT;
    private static final PricingConfig V2 = load();

    private static PricingConfig load() {
        try (InputStream in = PricingV2Test.class.getResourceAsStream("/pricing/v2.json")) {
            PricingConfig config = Json.read(new String(in.readAllBytes(), StandardCharsets.UTF_8), PricingConfig.class);
            config.validate();
            return config;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest(name = "{0} {1} m {2} at {3}, items {4}")
    @CsvSource({
            // category, metres, size, time, estimate, total, agent share, platform keeps
            "PARCEL,  300, SMALL, 14:00,      0,   1740,  1368,  372",
            "PARCEL,  850, SMALL, 14:00,      0,   2820,  2394,  426",
            "PARCEL, 2500, BULKY, 22:30,      0,   7950,  7267,  683",
            "FOOD,   1200, SMALL, 13:00,  12000,  16800,  2907,  693",
            "FOOD,   1200, SMALL, 13:00,  50000,  59360,  2907, 1453",
            "FOOD,   1200, SMALL, 13:00, 150000, 171060,  2907, 3153",
    })
    void workedExamples(Category category, int metres, SizeClass size, LocalTime time, long estimate,
                        long total, long agentShare, long platformKeeps) {
        var b = FareCalculator.quote(V2, metres, category, size, estimate, time);
        assertThat(b.totalPaise()).isEqualTo(total);
        assertThat(b.agentSharePaise()).isEqualTo(agentShare);
        assertThat(b.commissionPaise() + b.convenienceFeePaise()).isEqualTo(platformKeeps);
        assertThat(b.totalPaise()).isEqualTo(b.deliveryFeePaise() + b.convenienceFeePaise() + b.itemHoldPaise());

        var s = FareCalculator.settle(b.agentSharePaise(), b.commissionPaise(), b.convenienceFeePaise(),
                b.itemHoldPaise(), estimate, 0);
        assertThat(s.agentTransferPaise() + s.bufferRefundPaise() + s.platformKeepsPaise()).isEqualTo(b.totalPaise());
    }

    @Test
    void agentsNeverEarnLessAndRequestersNeverPayMoreThanUnderVersion1() {
        for (int metres = 1; metres <= 4000; metres++) {
            for (SizeClass size : SizeClass.values()) {
                for (LocalTime time : new LocalTime[]{LocalTime.NOON, LocalTime.of(23, 0)}) {
                    var old = FareCalculator.quote(V1, metres, Category.PARCEL, size, 0, time);
                    var now = FareCalculator.quote(V2, metres, Category.PARCEL, size, 0, time);
                    String order = metres + " m " + size + " " + time;
                    assertThat(now.agentSharePaise()).as(order).isGreaterThanOrEqualTo(old.agentSharePaise());
                    assertThat(now.cancelFeePaise()).as(order).isGreaterThanOrEqualTo(old.cancelFeePaise());
                    assertThat(now.totalPaise()).as(order).isLessThan(old.totalPaise());
                }
            }
        }
    }
}
