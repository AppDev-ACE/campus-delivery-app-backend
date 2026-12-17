package com.example.delivery_backend.pricing;

import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.college.CollegeDirectory;
import com.example.delivery_backend.college.Coordinates;
import com.example.delivery_backend.college.Location;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Json;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.UUID;

/**
 * Server-signed quotes (ADR-06, PLANS/04 §4): the client only ever sends back a quote id, never a price.
 * Random id, bound to the user, 5 minute TTL, single use (deleted on consumption).
 */
@Service
public class QuoteService {

    public static final Duration TTL = Duration.ofMinutes(5);

    /** What the quote locked in; persisted as jsonb and copied into the delivery_request on create. */
    public record QuotePayload(UUID pickupId, UUID dropId, Category category, SizeClass sizeClass,
                               int pricingVersion, FareCalculator.Breakdown breakdown, byte[] dropPinEncrypted) {
    }

    public record Quote(UUID quoteId, Instant expiresAt, QuotePayload payload, String dropArea) {
    }

    private final JdbcClient jdbc;
    private final CampusService campus;
    private final PricingService pricing;
    private final CollegeDirectory colleges;
    private final Clock clock;
    private final CryptoService crypto;

    public QuoteService(JdbcClient jdbc, CampusService campus, PricingService pricing, CollegeDirectory colleges,
                        Clock clock, CryptoService crypto) {
        this.jdbc = jdbc;
        this.campus = campus;
        this.pricing = pricing;
        this.colleges = colleges;
        this.clock = clock;
        this.crypto = crypto;
    }

    public Quote create(UUID userId, UUID collegeId, UUID pickupId, UUID dropId, Category category, SizeClass size,
                        Long itemEstimatePaise, Coordinates dropCoordinates) {
        if ((dropId == null) == (dropCoordinates == null)) {
            throw ApiException.validation("Choose either a campus drop point or current location");
        }
        Location pickup = campus.requireUsable(collegeId, pickupId, true);
        Location drop = dropCoordinates == null
                ? campus.requireUsable(collegeId, dropId, false)
                : campus.requireNearbyDrop(collegeId, dropCoordinates);
        if (pickupId.equals(drop.id()) && (dropCoordinates == null || dropCoordinates.metersTo(drop) < 10)) {
            throw ApiException.validation("Pickup and drop must be different");
        }

        int distance = pickup.id().equals(drop.id()) ? 0 : campus.distance(collegeId, pickup.id(), drop.id())
                .orElseThrow(() -> ApiException.unprocessable("ROUTE_NOT_SUPPORTED", "We don't deliver between these points yet"));
        if (dropCoordinates != null) {
            // The matrix covers the walk to the campus point. Estimate the last stretch to the saved pin.
            distance += (int) Math.ceil(dropCoordinates.metersTo(drop));
        }

        PricingService.Versioned current = pricing.current(collegeId);
        long estimate = 0;
        if (category.hasItemCost()) {
            if (itemEstimatePaise == null || itemEstimatePaise <= 0) {
                throw ApiException.validation("itemEstimatePaise is required for " + category);
            }
            if (itemEstimatePaise > current.config().itemEstimateMaxPaise()) {
                throw ApiException.validation("itemEstimatePaise can be at most " + current.config().itemEstimateMaxPaise());
            }
            estimate = itemEstimatePaise;
        } else if (itemEstimatePaise != null && itemEstimatePaise != 0) {
            throw ApiException.validation("itemEstimatePaise is only allowed for FOOD and ESSENTIALS");
        }

        Instant now = clock.instant();
        LocalTime local = LocalTime.ofInstant(now, colleges.zone(collegeId));
        FareCalculator.Breakdown breakdown = FareCalculator.quote(current.config(), distance, category, size, estimate, local);
        byte[] dropPinEncrypted = dropCoordinates == null ? null : crypto.encrypt(Json.write(dropCoordinates));
        QuotePayload payload = new QuotePayload(pickupId, drop.id(), category, size, current.version(),
                breakdown, dropPinEncrypted);

        UUID id = UUID.randomUUID(); // 122 random bits, not guessable
        Instant expires = now.plus(TTL);
        jdbc.sql("""
                INSERT INTO quote (id, user_id, college_id, payload, expires_at)
                VALUES (:id, :u, :c, CAST(:p AS jsonb), :e)""")
                .param("id", id).param("u", userId).param("c", collegeId).param("p", Json.write(payload))
                .param("e", com.example.delivery_backend.common.Db.ts(expires))
                .update();
        return new Quote(id, expires, payload, dropCoordinates == null ? null : drop.name());
    }

    /** Single use: the row is deleted as it is read, so two concurrent creates can't both use it. */
    public QuotePayload consume(UUID quoteId, UUID userId) {
        return jdbc.sql("DELETE FROM quote WHERE id = :id AND user_id = :u AND expires_at > now() RETURNING payload::text")
                .param("id", quoteId).param("u", userId)
                .query((rs, n) -> Json.read(rs.getString(1), QuotePayload.class))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.GONE, "QUOTE_EXPIRED", "This price quote expired; get a new one"));
    }

    public int deleteExpired() {
        return jdbc.sql("DELETE FROM quote WHERE expires_at < now() - interval '1 hour'").update();
    }
}
