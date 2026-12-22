package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.ReadResponse;
import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import com.example.delivery_backend.storage.StorageService;
import com.example.delivery_backend.trust.TrustService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.bind.annotation.GetMapping;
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

/** Requests: requester actions + the agent actions on a specific request (PLANS/10 §2). */
@V1Api
@RestController
public class RequestController {

    public record ParcelInput(@Size(max = 60) String courier, @Size(max = 80) String nameOnLabel,
                              @Size(max = 4) String trackingLast4) {
    }

    public record CreateRequest(@NotNull UUID quoteId,
                                @NotBlank @Size(max = 80) String title,
                                @Size(max = 500) String description,
                                @Min(1) @Max(50) Integer quantity,
                                @Size(max = 300) String notes,
                                Instant deliverBy,
                                @Valid ParcelInput parcel,
                                @Size(max = 120) String dropDetail,
                                Boolean sharePhone,
                                @Size(max = PrintPdfService.MAX_FILES) List<UUID> printPdfIds) {
    }

    public record CancelBody(@Size(max = 200) String reason) {
    }

    public record RatingBody(@NotNull @Min(1) @Max(5) Integer stars, @Size(max = 500) String review) {
    }

    public record IssueBody(@NotBlank String category, @Size(max = 1000) String description,
                            @Size(max = 5) List<@Size(max = 200) String> attachmentKeys) {
    }

    public record AgentCancelBody(@Pattern(regexp = "PRICE_MISMATCH|REQUESTER_ASKED|CANT_REACH|EMERGENCY|OTHER") String reason) {
    }

    /** lat/lng/accuracyM: the phone's position when the agent confirms, checked against the pickup point. */
    public record PickupBody(@Size(max = 200) String billPhotoKey, @Positive Long actualBillPaise,
                             @DecimalMin("-90") @DecimalMax("90") Double lat,
                             @DecimalMin("-180") @DecimalMax("180") Double lng,
                             @PositiveOrZero Double accuracyM) {
        AgentFlowService.PickupPosition position() {
            return lat == null || lng == null ? null : new AgentFlowService.PickupPosition(lat, lng, accuracyM);
        }
    }

    public record PickupDelayBody(@NotNull AgentFlowService.PickupDelayReason reason) {
    }

    public record HandoverBody(@NotBlank @Pattern(regexp = "\\d{4}") String otp) {
    }

    private final RequestService requests;
    private final AgentFlowService agentFlow;
    private final TrustService trust;
    private final StorageService storage;

    public RequestController(RequestService requests, AgentFlowService agentFlow, TrustService trust, StorageService storage) {
        this.requests = requests;
        this.agentFlow = agentFlow;
        this.trust = trust;
        this.storage = storage;
    }

    // ------------------------------------------------------------------ requester

    @PostMapping("/v1/requests")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(AuthPrincipal principal, @Valid @RequestBody CreateRequest body) {
        RequestService.Parcel parcel = body.parcel() == null ? null
                : new RequestService.Parcel(body.parcel().courier(), body.parcel().nameOnLabel(), body.parcel().trackingLast4());
        return requests.create(principal.requireUser(), new RequestService.CreateCommand(body.quoteId(), body.title(),
                body.description(), body.quantity(), body.notes(), body.deliverBy(), parcel, body.dropDetail(),
                Boolean.TRUE.equals(body.sharePhone()), body.printPdfIds()));
    }

    @GetMapping("/v1/requests")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Map<String, Object>> list(AuthPrincipal principal, WebRequest web,
                                                     @RequestParam(defaultValue = "requester") String role,
                                                     @RequestParam(defaultValue = "active") String status) {
        UUID user = principal.userId();
        String tag = requests.validator(user, null, role, status, storage.enabled());
        return ReadResponse.conditional(web, tag, () -> Map.of("items", requests.list(user, role, status)));
    }

    @GetMapping("/v1/requests/{id}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Map<String, Object>> get(AuthPrincipal principal, @PathVariable UUID id, WebRequest web) {
        UUID user = principal.userId();
        String orderTag = requests.validator(user, id, null, null, storage.enabled());
        var summary = requests.completedPaymentSummary(id, user);
        // A refund may change after delivery without touching the request row. Use the same summary
        // for the validator and the body, in this endpoint's repeatable-read snapshot.
        String tag = summary.map(value -> ReadResponse.tag("order-payment", List.of(orderTag, value))).orElse(orderTag);
        return ReadResponse.conditional(web, tag, () -> {
            var detail = requests.detail(id, user);
            summary.ifPresent(value -> detail.put("paymentSummary", value));
            return detail;
        });
    }

    @GetMapping("/v1/requests/{id}/cancel-preview")
    public RequestService.CancelPreview cancelPreview(AuthPrincipal principal, @PathVariable UUID id) {
        return requests.cancelPreview(id, principal.userId());
    }

    @PostMapping("/v1/requests/{id}/cancel")
    public Map<String, Object> cancel(AuthPrincipal principal, @PathVariable UUID id, @Valid @RequestBody(required = false) CancelBody body) {
        return requests.cancel(id, principal.userId(), body == null ? null : body.reason());
    }

    @GetMapping("/v1/requests/{id}/otp")
    public Map<String, Object> otp(AuthPrincipal principal, @PathVariable UUID id) {
        return Map.of("otp", requests.revealOtp(id, principal.userId()));
    }

    @PostMapping("/v1/requests/{id}/topup/accept")
    public Map<String, Object> topupAccept(AuthPrincipal principal, @PathVariable UUID id) {
        return requests.acceptTopup(id, principal.requireUser());
    }

    @PostMapping("/v1/requests/{id}/topup/decline")
    public Map<String, Object> topupDecline(AuthPrincipal principal, @PathVariable UUID id) {
        return requests.declineTopup(id, principal.userId());
    }

    @PostMapping("/v1/requests/{id}/rating")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void rate(AuthPrincipal principal, @PathVariable UUID id, @Valid @RequestBody RatingBody body) {
        trust.rate(id, principal.userId(), body.stars(), body.review());
    }

    @GetMapping("/v1/me/issues")
    public List<TrustService.MyIssue> myIssues(AuthPrincipal principal) {
        return trust.myIssues(principal.userId());
    }

    @PostMapping("/v1/requests/{id}/issues")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> issue(AuthPrincipal principal, @PathVariable UUID id, @Valid @RequestBody IssueBody body) {
        return trust.reportIssue(id, principal.userId(), body.category(), body.description(), body.attachmentKeys());
    }

    // ------------------------------------------------------------------ agent

    @PostMapping("/v1/requests/{id}/accept")
    public Map<String, Object> accept(AuthPrincipal principal, @PathVariable UUID id) {
        return requests.view(agentFlow.accept(id, principal.userId(), principal.collegeId()).id(), principal.userId());
    }

    @PostMapping("/v1/requests/{id}/agent-cancel")
    public Map<String, Object> agentCancel(AuthPrincipal principal, @PathVariable UUID id,
                                           @Valid @RequestBody(required = false) AgentCancelBody body) {
        return agentFlow.ok(agentFlow.agentCancel(id, principal.userId(), body == null ? null : body.reason()));
    }

    @PostMapping("/v1/requests/{id}/pickup-delay")
    public Map<String, Instant> pickupDelay(AuthPrincipal principal, @PathVariable UUID id,
                                             @Valid @RequestBody PickupDelayBody body) {
        return Map.of("pickupDeadlineAt", agentFlow.reportPickupDelay(id, principal.userId(), body.reason()));
    }

    @PostMapping("/v1/requests/{id}/pickup")
    public Map<String, Object> pickup(AuthPrincipal principal, @PathVariable UUID id,
                                      @Valid @RequestBody(required = false) PickupBody body) {
        String key = body == null ? null : body.billPhotoKey();
        if (key != null && (!storage.ownedBy(key, principal.userId()) || !storage.exists(key))) {
            throw ApiException.validation("billPhotoKey must be a photo you uploaded via POST /v1/uploads/bill");
        }
        return requests.view(agentFlow.pickup(id, principal.userId(), key, body == null ? null : body.actualBillPaise(),
                body == null ? null : body.position()).id(), principal.userId());
    }

    @PostMapping("/v1/requests/{id}/arrived")
    public Map<String, Object> arrived(AuthPrincipal principal, @PathVariable UUID id) {
        return agentFlow.ok(agentFlow.arrived(id, principal.userId()));
    }

    @PostMapping("/v1/requests/{id}/handover")
    public Map<String, Object> handover(AuthPrincipal principal, @PathVariable UUID id, @Valid @RequestBody HandoverBody body) {
        return agentFlow.ok(agentFlow.handover(id, principal.userId(), body.otp()));
    }

    @PostMapping("/v1/requests/{id}/no-show")
    public Map<String, Object> noShow(AuthPrincipal principal, @PathVariable UUID id) {
        return agentFlow.ok(agentFlow.noShow(id, principal.userId()));
    }
}
