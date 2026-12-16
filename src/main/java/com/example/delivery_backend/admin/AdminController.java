package com.example.delivery_backend.admin;

import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.college.Location;
import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.pricing.PricingConfig;
import com.example.delivery_backend.pricing.PricingService;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** /v1/admin/**: requires a team account (ADMIN_EMAILS) or the Firebase claim role=admin (checked in AuthFilter). */
@V1Api
@RestController
public class AdminController {

    public record LocationBody(@Size(max = 80) String name, @Size(max = 60) String zone, String type,
                               java.math.BigDecimal lat, java.math.BigDecimal lng, Boolean isPickup, Boolean isDrop,
                               Boolean active, Integer sortOrder) {
        AdminService.LocationInput input() {
            return new AdminService.LocationInput(name, zone, type, lat, lng, isPickup, isDrop, active, sortOrder);
        }
    }

    public record DistancesBody(@NotEmpty @Size(max = 500) List<AdminService.DistanceInput> edges) {
    }

    public record PricingBody(@NotNull PricingConfig config, Instant effectiveFrom) {
    }

    public record ResolveBody(@NotBlank @Pattern(regexp = "AGENT|REQUESTER") String outcome, Long refundPaise,
                              @Size(max = 500) String note) {
    }

    public record CloseIssueBody(@NotBlank @Pattern(regexp = "RESOLVED|REJECTED") String status, @Size(max = 500) String note) {
    }

    public record BanBody(@Size(max = 300) String reason) {
    }

    private final AdminService admin;
    private final CampusService campus;
    private final PricingService pricing;

    public AdminController(AdminService admin, CampusService campus, PricingService pricing) {
        this.admin = admin;
        this.campus = campus;
        this.pricing = pricing;
    }

    @GetMapping("/v1/admin/locations")
    public List<Location> locations(AuthPrincipal p) {
        return campus.locations(p.collegeId(), false);
    }

    @PostMapping("/v1/admin/locations")
    @ResponseStatus(HttpStatus.CREATED)
    public Location createLocation(AuthPrincipal p, @Valid @RequestBody LocationBody body) {
        if (body.name() == null || body.name().isBlank() || body.zone() == null || body.zone().isBlank() || body.type() == null) {
            throw com.example.delivery_backend.common.ApiException.validation("name, zone and type are required");
        }
        return admin.createLocation(p.collegeId(), p.userId(), body.input());
    }

    @PatchMapping("/v1/admin/locations/{id}")
    public Location updateLocation(AuthPrincipal p, @PathVariable UUID id, @Valid @RequestBody LocationBody body) {
        return admin.updateLocation(p.collegeId(), p.userId(), id, body.input());
    }

    @GetMapping("/v1/admin/distances")
    public List<Map<String, Object>> distances(AuthPrincipal p) {
        return admin.distances(p.collegeId());
    }

    @PostMapping("/v1/admin/distances")
    public Map<String, Object> upsertDistances(AuthPrincipal p, @Valid @RequestBody DistancesBody body) {
        return Map.of("upserted", admin.upsertDistances(p.collegeId(), p.userId(), body.edges()));
    }

    @PostMapping("/v1/admin/distances/estimate")
    public Map<String, Object> estimate(AuthPrincipal p) {
        return Map.of("inserted", admin.estimateMissing(p.collegeId(), p.userId()));
    }

    @PostMapping("/v1/admin/distances/recompute")
    public Map<String, Object> recompute(AuthPrincipal p) {
        return Map.of("computed", admin.recomputeShortestPaths(p.collegeId(), p.userId()));
    }

    @GetMapping("/v1/admin/pricing")
    public List<PricingService.Versioned> pricing(AuthPrincipal p) {
        return pricing.history(p.collegeId());
    }

    @PostMapping("/v1/admin/pricing")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> publishPricing(AuthPrincipal p, @Valid @RequestBody PricingBody body) {
        int version = pricing.publish(p.collegeId(), body.config(),
                body.effectiveFrom() == null ? Instant.now() : body.effectiveFrom(), p.userId());
        return Map.of("version", version);
    }

    @GetMapping("/v1/admin/requests")
    public List<Map<String, Object>> requests(AuthPrincipal p, @RequestParam(defaultValue = "DISPUTED") String status) {
        return admin.requestsByStatus(p.collegeId(), status);
    }

    @GetMapping("/v1/admin/requests/{id}")
    public Map<String, Object> request(AuthPrincipal p, @PathVariable UUID id) {
        return admin.requestDetail(p.collegeId(), id);
    }

    @PostMapping("/v1/admin/requests/{id}/resolve")
    public Map<String, Object> resolve(AuthPrincipal p, @PathVariable UUID id, @Valid @RequestBody ResolveBody body) {
        return admin.resolve(p.collegeId(), p.userId(), id, body.outcome(), body.refundPaise(), body.note());
    }

    @GetMapping("/v1/admin/issues")
    public List<Map<String, Object>> issues(AuthPrincipal p, @RequestParam(defaultValue = "OPEN") String status) {
        return admin.issuesByStatus(p.collegeId(), status);
    }

    @PostMapping("/v1/admin/issues/{id}/close")
    public Map<String, Object> closeIssue(AuthPrincipal p, @PathVariable UUID id, @Valid @RequestBody CloseIssueBody body) {
        return admin.closeIssue(p.collegeId(), p.userId(), id, body.status(), body.note());
    }

    @GetMapping("/v1/admin/users")
    public List<Map<String, Object>> users(AuthPrincipal p, @RequestParam(required = false) String q) {
        return admin.searchUsers(p.collegeId(), q);
    }

    @PostMapping("/v1/admin/users/{id}/ban")
    public Map<String, Object> ban(AuthPrincipal p, @PathVariable UUID id, @Valid @RequestBody(required = false) BanBody body) {
        return admin.setBanned(p.collegeId(), p.userId(), id, true, body == null ? null : body.reason());
    }

    @PostMapping("/v1/admin/users/{id}/unban")
    public Map<String, Object> unban(AuthPrincipal p, @PathVariable UUID id) {
        return admin.setBanned(p.collegeId(), p.userId(), id, false, null);
    }

    @GetMapping("/v1/admin/refunds")
    public List<Map<String, Object>> refunds(AuthPrincipal p) {
        return admin.refunds(p.collegeId());
    }

    @GetMapping("/v1/admin/reports/reconciliation")
    public Map<String, Object> reconciliation(AuthPrincipal p, @RequestParam(defaultValue = "1") int days) {
        return admin.reconciliation(p.collegeId(), Math.max(1, Math.min(days, 90)));
    }
}
