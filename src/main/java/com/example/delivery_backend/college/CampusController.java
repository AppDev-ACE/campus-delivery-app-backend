package com.example.delivery_backend.college;

import com.example.delivery_backend.delivery.PrintPdfService;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.ReadResponse;
import com.example.delivery_backend.common.V1Api;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.example.delivery_backend.pricing.Category;
import com.example.delivery_backend.pricing.QuoteService;
import com.example.delivery_backend.pricing.SizeClass;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@V1Api
@RestController
public class CampusController {

    public record QuoteRequest(@NotNull UUID pickupId, UUID dropId, @NotNull Category category,
                               @NotNull SizeClass sizeClass, Long itemEstimatePaise, @Valid Coordinates dropCoordinates) {
    }

    private static final Duration TTL = Duration.ofMinutes(10);
    private final Cache<UUID, ResponseEntity<Map<String, Object>>> locations = Caffeine.newBuilder()
            .maximumSize(128).expireAfterWrite(TTL).build();
    private final Cache<String, ResponseEntity<Map<String, Object>>> config = Caffeine.newBuilder()
            .maximumSize(1).expireAfterWrite(TTL).build();

    private final CampusService campus;
    private final QuoteService quotes;
    private final AppProperties props;
    private final com.example.delivery_backend.storage.StorageService storage;

    public CampusController(CampusService campus, QuoteService quotes, AppProperties props,
                            com.example.delivery_backend.storage.StorageService storage) {
        this.campus = campus;
        this.quotes = quotes;
        this.props = props;
        this.storage = storage;
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void evict(CampusService.LocationsChanged event) {
        locations.invalidate(event.collegeId());
    }

    /** Cache the complete response per campus. Spring handles If-None-Match on the returned entity. */
    @GetMapping("/v1/campus/locations")
    public ResponseEntity<Map<String, Object>> locations(AuthPrincipal principal) {
        return locations.get(principal.collegeId(), this::locationResponse);
    }

    private ResponseEntity<Map<String, Object>> locationResponse(UUID collegeId) {
        List<Location> all = campus.locations(collegeId, true);
        Map<String, List<Map<String, Object>>> zones = all.stream().collect(Collectors.groupingBy(Location::zone,
                LinkedHashMap::new, Collectors.mapping(l -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", l.id());
                    m.put("name", l.name());
                    m.put("type", l.type());
                    m.put("isPickup", l.isPickup());
                    m.put("isDrop", l.isDrop());
                    m.put("lat", l.lat());
                    m.put("lng", l.lng());
                    return m;
                }, Collectors.toList())));
        List<Map<String, Object>> grouped = zones.entrySet().stream()
                .map(e -> Map.<String, Object>of("zone", e.getKey(), "locations", e.getValue())).toList();
        // printPdfMaxFiles is absent when PDFs can't be taken; apps read the limits from here.
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zones", grouped);
        body.put("requestAttachmentsEnabled", storage.enabled());
        if (storage.enabled()) {
            body.put("printPdfMaxFiles", PrintPdfService.MAX_FILES);
            body.put("printPdfMaxTotalBytes", PrintPdfService.MAX_TOTAL_BYTES);
        }
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(TTL).cachePrivate())
                .varyBy(HttpHeaders.AUTHORIZATION).eTag(ReadResponse.tag("campus-" + collegeId, body)).body(body);
    }

    @PostMapping("/v1/quotes")
    public Map<String, Object> quote(AuthPrincipal principal, @Valid @RequestBody QuoteRequest body) {
        QuoteService.Quote q = quotes.create(principal.userId(), principal.collegeId(), body.pickupId(), body.dropId(),
                body.category(), body.sizeClass(), body.itemEstimatePaise(), body.dropCoordinates());
        var b = q.payload().breakdown();
        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("deliveryFeePaise", b.deliveryFeePaise());
        breakdown.put("convenienceFeePaise", b.convenienceFeePaise());
        breakdown.put("itemHoldPaise", b.itemHoldPaise());
        breakdown.put("totalPaise", b.totalPaise());
        breakdown.put("lines", b.lines());
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("quoteId", q.quoteId());
        v.put("expiresAt", q.expiresAt());
        v.put("distanceM", b.distanceM());
        v.put("pricingVersion", q.payload().pricingVersion());
        v.put("breakdown", breakdown);
        if (q.dropArea() != null) {
            v.put("dropArea", q.dropArea());
        }
        return v;
    }

    /** Public: the app checks this at launch and blocks if it is older than minSupportedVersion. */
    @GetMapping("/v1/config/app")
    public ResponseEntity<Map<String, Object>> appConfig() {
        return config.get("app", key -> {
            Map<String, Object> body = Map.of("minSupportedVersion", props.minSupportedVersion());
            return ResponseEntity.ok().cacheControl(CacheControl.maxAge(TTL).cachePublic())
                    .eTag(ReadResponse.tag(key, body)).body(body);
        });
    }
}
