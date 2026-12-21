package com.example.delivery_backend.delivery;

import com.example.delivery_backend.agent.AgentProfile;
import com.example.delivery_backend.agent.AgentRepository;
import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.college.Coordinates;
import com.example.delivery_backend.college.Location;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.payment.MoneyService;
import com.example.delivery_backend.payment.PaymentRow;
import com.example.delivery_backend.pricing.FareCalculator;
import com.example.delivery_backend.pricing.PricingService;
import com.example.delivery_backend.trust.StrikeService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Agent-side lifecycle (PLANS/05): accept, agent-cancel, pickup, arrived, handover, no-show. */
@Service
public class AgentFlowService {

    public enum HandoverResult { DELIVERED, WRONG_CODE, LOCKED }
    public enum PickupDelayReason { PICKUP_NOT_READY, QUEUE, OTHER }

    private static final Set<String> NO_STRIKE_REASONS = Set.of("PRICE_MISMATCH", "REQUESTER_ASKED");
    private static final Duration PICKUP_EXTENSION = Duration.ofMinutes(5);
    private static final String PICKUP_TIMEOUT = "PICKUP_TIMEOUT";
    /** How far from the pickup pin counts as there. Pins are building centres and GPS drifts indoors. */
    static final int PICKUP_RADIUS_M = 150;
    /** A fix vaguer than this can't confirm the agent is there, only that they are far away. */
    static final int USABLE_ACCURACY_M = 100;
    /** A heartbeat position may be up to two minutes old: allow for walking since then. */
    private static final double WALKING_M_PER_S = 1.5;

    /** Where the phone says the agent is when they confirm pickup; accuracy is the radius reported by the OS. */
    public record PickupPosition(double lat, double lng, Double accuracyM) {
    }

    private final JdbcClient jdbc;
    private final RequestRepository requests;
    private final AgentRepository agents;
    private final CampusService campus;
    private final MoneyService money;
    private final Notifier notifier;
    private final CryptoService crypto;
    private final StrikeService strikes;
    private final RequestService requestService;
    private final PricingService pricing;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    public AgentFlowService(JdbcClient jdbc, RequestRepository requests, AgentRepository agents, CampusService campus,
                            MoneyService money,
                            Notifier notifier, CryptoService crypto, StrikeService strikes, RequestService requestService,
                            PricingService pricing, AppProperties props, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.requests = requests;
        this.agents = agents;
        this.campus = campus;
        this.money = money;
        this.notifier = notifier;
        this.crypto = crypto;
        this.strikes = strikes;
        this.requestService = requestService;
        this.pricing = pricing;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    private AgentProfile requireActiveAgent(UUID agentId) {
        AgentProfile a = agents.find(agentId)
                .orElseThrow(() -> ApiException.forbidden("KYC_REQUIRED", "Finish agent onboarding first"));
        if (!"ACTIVATED".equals(a.kycStatus())) {
            throw ApiException.forbidden("KYC_REQUIRED", "Your agent account isn't activated yet");
        }
        if (a.suspended(clock.instant())) {
            throw ApiException.forbidden("AGENT_SUSPENDED", "Agent mode is paused until " + a.suspendedUntil());
        }
        agents.touch(agentId);
        return a;
    }

    /** Loads a request assigned to this agent, locked; 404 for anyone else. */
    private RequestRow lockAssigned(UUID requestId, UUID agentId) {
        RequestRow r = requests.lock(requestId);
        if (!agentId.equals(r.agentId())) {
            throw ApiException.notFound();
        }
        return r;
    }

    /** Refuses a request that starts or ends somewhere this agent may not go (V8 entry_gender). */
    private void requireEntry(UUID requestId, UUID agentId) {
        boolean barred = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM delivery_request r
                  JOIN campus_location l ON l.id IN (r.pickup_location_id, r.drop_location_id)
                  WHERE r.id = :id AND l.entry_gender IS NOT NULL
                    AND l.entry_gender IS DISTINCT FROM (SELECT gender FROM app_user WHERE id = :agent))""")
                .param("id", requestId).param("agent", agentId).query(Boolean.class).single();
        if (barred) {
            throw ApiException.forbidden("ENTRY_RESTRICTED",
                    "Your profile doesn't allow deliveries to or from this hostel");
        }
    }

    // ------------------------------------------------------------------ accept: first-accept-wins (ADR-07, §2)

    public RequestRow accept(UUID requestId, UUID agentId, UUID agentCollegeId) {
        AgentProfile agent = requireActiveAgent(agentId);
        if (!agent.online()) {
            throw ApiException.conflict("AGENT_OFFLINE", "Go online to accept requests");
        }
        requireEntry(requestId, agentId);
        String otp = CryptoService.newOtp();
        try {
            Boolean won = tx.execute(s -> {
                int updated = jdbc.sql("""
                        UPDATE delivery_request
                           SET status = 'ACCEPTED', agent_id = :agent, accepted_at = now(),
                               otp_hash = :hash, otp_cipher = :cipher, otp_attempts = 0,
                               version = version + 1, updated_at = now()
                         WHERE id = :id AND status = 'OPEN' AND college_id = :college
                           AND requester_id <> :agent AND NOT (:agent = ANY(excluded_agent_ids))""")
                        .param("agent", agentId).param("id", requestId).param("college", agentCollegeId)
                        .param("hash", crypto.otpHash(requestId.toString(), otp)).param("cipher", crypto.encrypt(otp))
                        .update();
                if (updated == 0) {
                    return false;
                }
                requests.startPickupWindow(requestId);
                jdbc.sql("""
                        INSERT INTO assignment_history (id, request_id, agent_id, accepted_at)
                        VALUES (:id, :r, :a, now())""")
                        .param("id", Ids.newId()).param("r", requestId).param("a", agentId).update();
                requests.event(requestId, "OPEN", "ACCEPTED", agentId, "AGENT", null);
                notifier.accepted(requests.find(requestId).orElseThrow());
                return true;
            });
            if (Boolean.TRUE.equals(won)) {
                return requests.find(requestId).orElseThrow();
            }
        } catch (DataIntegrityViolationException e) {
            if (Db.isUniqueViolation(e, "ux_one_active_job_per_agent")) {
                throw ApiException.conflict("AGENT_BUSY", "Finish your current delivery first");
            }
            throw e;
        }
        // Lost: explain why without leaking anything about requests outside the agent's college.
        RequestRow r = requests.find(requestId).orElseThrow(ApiException::notFound);
        if (!r.collegeId().equals(agentCollegeId)) {
            throw ApiException.notFound();
        }
        if (r.requesterId().equals(agentId)) {
            throw ApiException.conflict("SELF_ACCEPT", "You can't deliver your own request");
        }
        if (r.excludedAgentIds().contains(agentId)) {
            throw ApiException.conflict("ALREADY_TAKEN", "You can no longer accept this request");
        }
        throw ApiException.conflict("ALREADY_TAKEN", "Request already accepted");
    }

    // ------------------------------------------------------------------ agent cancel before pickup (§3)

    @Transactional
    public RequestRow agentCancel(UUID requestId, UUID agentId, String reason) {
        RequestRow r = lockAssigned(requestId, agentId);
        if (!"ACCEPTED".equals(r.status()) && !"AWAITING_TOPUP".equals(r.status())) {
            throw ApiException.invalidState("You can only cancel before pickup");
        }
        if (r.topupPaid()) {
            throw ApiException.invalidState("The requester already paid the top-up; contact support to cancel");
        }
        String code = reason == null ? "OTHER" : reason.trim().toUpperCase();
        requestService.closeAssignment(r.id(), agentId, "AGENT_CANCELLED:" + code);
        if (!NO_STRIKE_REASONS.contains(code)) {
            strikes.agentStrike(agentId, r.id(), "AGENT_CANCEL");
        }
        return releaseBeforePickup(r, agentId, "AGENT", "agent cancelled: " + code);
    }

    private RequestRow releaseBeforePickup(RequestRow r, UUID actorId, String actorRole, String reason) {
        boolean timedOut = PICKUP_TIMEOUT.equals(reason);
        UUID agentId = r.agentId();
        if (r.reopenCount() + 1 > props.limits().maxReopens()) {
            jdbc.sql("""
                    UPDATE delivery_request SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = :reason,
                           cancelled_by = 'SYSTEM', otp_hash = NULL, otp_cipher = NULL, version = version + 1, updated_at = now()
                    WHERE id = :id""").param("reason", timedOut ? reason : "TOO_MANY_REOPENS").param("id", r.id()).update();
            requests.event(r.id(), r.status(), "CANCELLED", actorId, actorRole, timedOut ? reason : "too many re-opens");
            long refunded = money.refundAllRemaining(r.id(), "CANCEL");
            RequestRow cancelled = requests.find(r.id()).orElseThrow();
            notifier.cancelled(cancelled, refunded, false);
            if (timedOut) {
                notifier.pickupAssignmentEnded(cancelled, agentId);
            }
            return cancelled;
        } else {
            // Re-open the same order (payment and Live Activity stay valid), exclude this agent, restart the timer.
            jdbc.sql("""
                    UPDATE delivery_request SET status = 'OPEN', agent_id = NULL, accepted_at = NULL, open_since = now(),
                           excluded_agent_ids = array_append(excluded_agent_ids, :agent), reopen_count = reopen_count + 1,
                           otp_hash = NULL, otp_cipher = NULL, otp_attempts = 0, actual_bill_paise = NULL,
                           bill_photo_key = NULL, topup_paise = 0, topup_requested_at = NULL,
                           pickup_reminder_at = NULL, pickup_deadline_at = NULL, pickup_delay_reason = NULL,
                           version = version + 1, updated_at = now()
                    WHERE id = :id""").param("agent", agentId).param("id", r.id()).update();
            requests.event(r.id(), r.status(), "OPEN", actorId, actorRole, reason);
            RequestRow reopened = requests.find(r.id()).orElseThrow();
            if (timedOut) {
                notifier.pickupAssignmentEnded(reopened, agentId);
                notifier.pickupReopened(reopened);
            } else {
                notifier.reopened(reopened);
                notifier.opened(reopened);
            }
            return reopened;
        }
    }

    @Transactional
    public Instant reportPickupDelay(UUID requestId, UUID agentId, PickupDelayReason reason) {
        RequestRow r = lockAssigned(requestId, agentId);
        Instant deadline = r.pickupDeadlineAt();
        if (!"ACCEPTED".equals(r.status()) || deadline == null || !deadline.isAfter(clock.instant())) {
            throw ApiException.conflict("PICKUP_DELAY_UNAVAILABLE", "The pickup window has closed");
        }
        // Keep the first reason and deadline if the same action is retried.
        if (r.pickupDelayReason() != null) {
            return deadline;
        }
        Instant extended = deadline.plus(PICKUP_EXTENSION);
        jdbc.sql("""
                UPDATE delivery_request SET pickup_deadline_at = :deadline, pickup_delay_reason = :reason,
                       version = version + 1, updated_at = now() WHERE id = :id""")
                .param("deadline", Db.ts(extended)).param("reason", reason.name()).param("id", r.id()).update();
        requests.event(r.id(), "ACCEPTED", "ACCEPTED", agentId, "AGENT", "PICKUP_DELAY:" + reason.name());
        notifier.pickupDelayed(requests.find(r.id()).orElseThrow());
        return extended;
    }

    /** The timer worker has claimed this request for the duration of its transaction. */
    public void checkPickupTimer(RequestRow r) {
        if (!"ACCEPTED".equals(r.status()) || r.agentId() == null || r.pickupDeadlineAt() == null) {
            return;
        }
        Instant now = clock.instant();
        if (!r.pickupDeadlineAt().isAfter(now)) {
            if (r.topupPaid()) {
                // A paid top-up is tied to this agent's submitted bill and may already cover purchased goods.
                requests.setStatus(r.id(), "ACCEPTED", "DISPUTED");
                requests.clearOtp(r.id());
                requests.event(r.id(), "ACCEPTED", "DISPUTED", null, "SYSTEM", PICKUP_TIMEOUT);
                notifier.disputed(requests.find(r.id()).orElseThrow(), "Pickup stalled after a paid top-up.");
                return;
            }
            requestService.closeAssignment(r.id(), r.agentId(), PICKUP_TIMEOUT);
            releaseBeforePickup(r, null, "SYSTEM", PICKUP_TIMEOUT);
        } else if (r.pickupReminderAt() != null && !r.pickupReminderAt().isAfter(now)) {
            jdbc.sql("""
                    UPDATE delivery_request SET pickup_reminder_at = NULL, version = version + 1, updated_at = now()
                    WHERE id = :id""").param("id", r.id()).update();
            notifier.pickupReminder(r);
        }
    }

    // ------------------------------------------------------------------ pickup (+ bill, top-up) (§1.1)

    @Transactional
    public RequestRow pickup(UUID requestId, UUID agentId, String billPhotoKey, Long actualBillPaise,
                             PickupPosition position) {
        requireActiveAgent(agentId);
        RequestRow r = lockAssigned(requestId, agentId);
        if (!"ACCEPTED".equals(r.status())) {
            throw ApiException.invalidState("Pickup is only possible right after accepting");
        }
        String where = props.checksPickupLocation() ? checkAtPickup(r, agentId, position)
                : "pickup location check disabled";
        if (!r.category().hasItemCost()) {
            jdbc.sql("UPDATE delivery_request SET status = 'PICKED_UP', picked_up_at = now(), version = version + 1, "
                    + "updated_at = now() WHERE id = :id").param("id", r.id()).update();
            requests.event(r.id(), "ACCEPTED", "PICKED_UP", agentId, "AGENT", where);
            notifier.pickedUp(requests.find(r.id()).orElseThrow());
            return requests.find(r.id()).orElseThrow();
        }

        String key = billPhotoKey != null ? billPhotoKey : r.billPhotoKey();
        Long bill = actualBillPaise != null ? actualBillPaise : r.actualBillPaise();
        if (key == null || key.isBlank() || bill == null || bill <= 0) {
            throw ApiException.validation("A bill photo and the bill amount are required for " + r.category());
        }
        long budget = r.itemHoldPaise() + (r.topupPaid() ? r.topupPaise() : 0);
        if (bill <= budget) {
            jdbc.sql("""
                    UPDATE delivery_request SET status = 'PICKED_UP', picked_up_at = now(), actual_bill_paise = :bill,
                           bill_photo_key = :key, version = version + 1, updated_at = now() WHERE id = :id""")
                    .param("bill", bill).param("key", key).param("id", r.id()).update();
            requests.event(r.id(), "ACCEPTED", "PICKED_UP", agentId, "AGENT", where);
            notifier.pickedUp(requests.find(r.id()).orElseThrow());
            return requests.find(r.id()).orElseThrow();
        }
        if (r.topupPaid()) {
            throw ApiException.unprocessable("BILL_TOO_HIGH", "The bill is above the approved amount; cancel with PRICE_MISMATCH");
        }
        long topup = bill - r.itemHoldPaise();
        long maxTopup = topupCap(r);
        if (topup > maxTopup) {
            throw ApiException.unprocessable("BILL_TOO_HIGH", "The bill is too far above the estimate (max top-up "
                    + Notifier.rupees(maxTopup) + "); cancel with reason PRICE_MISMATCH (no strike)");
        }
        jdbc.sql("""
                UPDATE delivery_request SET status = 'AWAITING_TOPUP', actual_bill_paise = :bill, bill_photo_key = :key,
                       topup_paise = :topup, topup_requested_at = now(), version = version + 1, updated_at = now()
                WHERE id = :id""")
                .param("bill", bill).param("key", key).param("topup", topup).param("id", r.id()).update();
        requests.event(r.id(), "ACCEPTED", "AWAITING_TOPUP", agentId, "AGENT",
                "bill above item hold" + (where == null ? "" : "; " + where));
        notifier.topupRequested(requests.find(r.id()).orElseThrow());
        return requests.find(r.id()).orElseThrow();
    }

    private long topupCap(RequestRow r) {
        var config = pricing.version(r.collegeId(), r.pricingVersion());
        return java.math.BigDecimal.valueOf(r.itemEstimatePaise()).multiply(config.topupMaxPct())
                .divide(java.math.BigDecimal.valueOf(100), 0, java.math.RoundingMode.DOWN).longValueExact();
    }

    // ------------------------------------------------------------------ arrived

    /**
     * Compares the agent's position with the pickup point. Refuses only when the position is accurate enough
     * to show the agent is clearly elsewhere; when GPS can't tell (no fix, a vague fix, or a point without
     * coordinates) the pickup goes ahead and the timeline says so, for support to review. A hard block there
     * would let a dead GPS run down the pickup timer of an agent who is standing at the counter.
     *
     * @return the note for the status timeline
     */
    private String checkAtPickup(RequestRow r, UUID agentId, PickupPosition sent) {
        Location point = campus.location(r.pickupLocationId()).orElse(null);
        if (point == null || point.lat() == null || point.lng() == null) {
            return "location not checked: pickup point has no coordinates";
        }
        double lat;
        double lng;
        double accuracy;
        if (sent != null) {
            agents.saveLocation(agentId, sent.lat(), sent.lng());
            lat = sent.lat();
            lng = sent.lng();
            accuracy = sent.accuracyM() == null ? USABLE_ACCURACY_M : Math.max(0, sent.accuracyM());
        } else {
            var recent = agents.recentLocation(agentId, r.acceptedAt()).orElse(null);
            if (recent == null) {
                return "location unverified: no recent position";
            }
            lat = (double) recent.get("lat");
            lng = (double) recent.get("lng");
            // A heartbeat carries no accuracy and may repeat an old reading, so it can show the agent is far
            // away but never that they are there.
            accuracy = Math.max(USABLE_ACCURACY_M, (int) recent.get("ageSeconds") * WALKING_M_PER_S);
        }
        long metres = Math.round(new Coordinates(BigDecimal.valueOf(lat), BigDecimal.valueOf(lng)).metersTo(point));
        // The nearest the agent can be, given how vague the fix is.
        if (metres - accuracy > PICKUP_RADIUS_M) {
            throw ApiException.unprocessable("NOT_AT_PICKUP", "You're about " + metres + " m from " + point.name()
                    + ". Go to the pickup point, then confirm pickup.");
        }
        String reading = metres + " m from pickup (±" + Math.round(accuracy) + " m"
                + (sent == null ? ", last heartbeat)" : ")");
        if (accuracy > USABLE_ACCURACY_M || metres > PICKUP_RADIUS_M) {
            return "location unverified: " + reading;
        }
        return "at pickup: " + reading;
    }

    @Transactional
    public RequestRow arrived(UUID requestId, UUID agentId) {
        RequestRow r = lockAssigned(requestId, agentId);
        if (!"PICKED_UP".equals(r.status())) {
            throw ApiException.invalidState("Mark pickup first");
        }
        if (r.arrivedAt() == null) {
            jdbc.sql("UPDATE delivery_request SET arrived_at = now(), version = version + 1, updated_at = now() WHERE id = :id")
                    .param("id", r.id()).update();
            notifier.arrived(requests.find(r.id()).orElseThrow());
        }
        return requests.find(r.id()).orElseThrow();
    }

    // ------------------------------------------------------------------ handover OTP (§4)

    /** Not @Transactional as a whole: a wrong code must commit its attempt counter even though the call fails. */
    public RequestRow handover(UUID requestId, UUID agentId, String otp) {
        HandoverResult result = tx.execute(s -> handoverTx(requestId, agentId, otp));
        return switch (result) {
            case DELIVERED -> requests.find(requestId).orElseThrow();
            case WRONG_CODE -> throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "OTP_INVALID", "Wrong code");
            case LOCKED -> throw new ApiException(HttpStatus.LOCKED, "OTP_LOCKED",
                    "Too many wrong codes, support has been notified");
        };
    }

    private HandoverResult handoverTx(UUID requestId, UUID agentId, String otp) {
        RequestRow r = lockAssigned(requestId, agentId);
        if (!"PICKED_UP".equals(r.status())) {
            if ("DISPUTED".equals(r.status()) && r.otpAttempts() >= props.limits().otpMaxAttempts()) {
                return HandoverResult.LOCKED;
            }
            throw ApiException.invalidState("Handover is only possible after pickup");
        }
        boolean ok = otp != null && otp.matches("\\d{4}")
                && CryptoService.constantTimeEquals(crypto.otpHash(r.id().toString(), otp), r.otpHash());
        if (!ok) {
            int attempts = r.otpAttempts() + 1;
            jdbc.sql("UPDATE delivery_request SET otp_attempts = :a, updated_at = now() WHERE id = :id")
                    .param("a", attempts).param("id", r.id()).update();
            if (attempts >= props.limits().otpMaxAttempts()) {
                jdbc.sql("UPDATE delivery_request SET status = 'DISPUTED', version = version + 1 WHERE id = :id")
                        .param("id", r.id()).update();
                requests.event(r.id(), "PICKED_UP", "DISPUTED", null, "SYSTEM", "OTP locked after " + attempts + " attempts");
                notifier.disputed(requests.find(r.id()).orElseThrow(), "Too many wrong handover codes");
                return HandoverResult.LOCKED;
            }
            return HandoverResult.WRONG_CODE;
        }
        jdbc.sql("""
                UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now(), otp_hash = NULL, otp_cipher = NULL,
                       version = version + 1, updated_at = now() WHERE id = :id""")
                .param("id", r.id()).update();
        requests.event(r.id(), "PICKED_UP", "DELIVERED", agentId, "AGENT", null);
        RequestRow delivered = requests.find(r.id()).orElseThrow();
        settle(delivered);
        // Not in settle(): that also closes disputes, where asking for a rating would be out of place.
        notifier.askForRating(delivered, clock.instant().plus(props.timers().ratingReminder()));
        return HandoverResult.DELIVERED;
    }

    /**
     * Money at delivery (PLANS/04 §3.1, PLANS/06 §5): transfer agent share + reimbursement on hold for the hold window,
     * a second transfer from the top-up payment, then refund the unused buffer. Also used when a dispute is resolved
     * in the agent's favour before any transfer existed.
     */
    @Transactional
    public long settle(RequestRow r) {
        PaymentRow main = money.capturedPayment(r.id(), "ORDER")
                .orElseThrow(() -> new IllegalStateException("No captured payment for " + r.id()));
        long bill = r.actualBillPaise() == null ? 0 : r.actualBillPaise();
        FareCalculator.Settlement s = FareCalculator.settle(r.agentSharePaise(), r.commissionPaise(),
                r.convenienceFeePaise(), r.itemHoldPaise(), bill, r.topupPaid() ? r.topupPaise() : 0);
        Instant holdUntil = clock.instant().plus(props.timers().holdWindow());

        UUID bufferRefund = money.planRefund(r.id(), main.id(), "BUFFER", s.bufferRefundPaise(), false).orElse(null);
        money.planTransfer(r.id(), main.id(), r.agentId(), "DELIVERY_PAYOUT", s.agentTransferPaise(), holdUntil, bufferRefund);
        if (s.topupReimbursePaise() > 0) {
            money.capturedPayment(r.id(), "TOPUP").ifPresent(top ->
                    money.planTransfer(r.id(), top.id(), r.agentId(), "TOPUP_REIMBURSE", s.topupReimbursePaise(), holdUntil, null));
        }
        jdbc.sql("UPDATE agent_profile SET deliveries_count = deliveries_count + 1, updated_at = now() WHERE user_id = :a")
                .param("a", r.agentId()).update();
        requestService.closeAssignment(r.id(), r.agentId(), "DELIVERED");
        long earned = s.agentTransferPaise() + s.topupReimbursePaise();
        notifier.delivered(r, earned);
        return earned;
    }

    // ------------------------------------------------------------------ no-show (§1.1, L25)

    @Transactional
    public RequestRow noShow(UUID requestId, UUID agentId) {
        RequestRow r = lockAssigned(requestId, agentId);
        if (!"PICKED_UP".equals(r.status()) || r.arrivedAt() == null) {
            throw ApiException.invalidState("Tap \"I've arrived\" first");
        }
        if (r.arrivedAt().plus(props.timers().noShowWait()).isAfter(clock.instant())) {
            throw ApiException.invalidState("Please wait " + props.timers().noShowWait().toMinutes()
                    + " minutes after arriving before reporting a no-show");
        }
        requests.setStatus(r.id(), "PICKED_UP", "DISPUTED");
        requests.event(r.id(), "PICKED_UP", "DISPUTED", agentId, "AGENT", "requester no-show");
        notifier.disputed(requests.find(r.id()).orElseThrow(), "The agent reported that nobody came to collect the order");
        return requests.find(r.id()).orElseThrow();
    }

    public Map<String, Object> ok(RequestRow r) {
        return Map.of("id", r.id(), "status", r.status(), "version", r.version());
    }
}
