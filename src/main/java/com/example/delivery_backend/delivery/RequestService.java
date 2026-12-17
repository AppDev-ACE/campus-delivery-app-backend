package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.payment.MoneyService;
import com.example.delivery_backend.payment.PaymentRow;
import com.example.delivery_backend.payment.PaymentService;
import com.example.delivery_backend.pricing.Category;
import com.example.delivery_backend.pricing.FareCalculator;
import com.example.delivery_backend.pricing.QuoteService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Requester-side lifecycle (PLANS/05): create + pay, view, cancel, OTP reveal, top-up decisions. */
@Service
public class RequestService {

    public record Parcel(String courier, String nameOnLabel, String trackingLast4) {
    }

    public record CreateCommand(UUID quoteId, String title, String description, Integer quantity, String notes,
                                Instant deliverBy, Parcel parcel, String dropDetail,
                                boolean sharePhone) {
    }

    public record CancelPreview(boolean allowed, long refundPaise, long cancelFeePaise, String reason) {
    }

    private final JdbcClient jdbc;
    private final RequestRepository requests;
    private final QuoteService quotes;
    private final PaymentService payments;
    private final MoneyService money;
    private final Notifier notifier;
    private final CryptoService crypto;
    private final RequestViews views;
    private final AppProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    public RequestService(JdbcClient jdbc, RequestRepository requests, QuoteService quotes, PaymentService payments,
                          MoneyService money, Notifier notifier, CryptoService crypto, RequestViews views,
                          AppProperties props, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.requests = requests;
        this.quotes = quotes;
        this.payments = payments;
        this.money = money;
        this.notifier = notifier;
        this.crypto = crypto;
        this.views = views;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ create

    public Map<String, Object> create(UserRow user, CreateCommand cmd) {
        int active = jdbc.sql("SELECT count(*) FROM delivery_request WHERE requester_id = :u AND status IN "
                        + "('PAYMENT_PENDING','OPEN','ACCEPTED','AWAITING_TOPUP','PICKED_UP','DISPUTED')")
                .param("u", user.id()).query(Integer.class).single();
        if (active >= props.limits().maxActiveRequests()) {
            throw ApiException.conflict("TOO_MANY_ACTIVE", "You can have at most "
                    + props.limits().maxActiveRequests() + " active requests");
        }
        Instant now = clock.instant();
        if (cmd.deliverBy() != null && cmd.deliverBy().isBefore(now.plus(Duration.ofMinutes(15)))) {
            throw ApiException.validation("deliverBy must be at least 15 minutes from now");
        }

        QuoteService.QuotePayload quote = quotes.consume(cmd.quoteId(), user.id());
        if (quote.category() == Category.PARCEL) {
            Parcel p = cmd.parcel();
            if (p == null || blank(p.courier()) || blank(p.nameOnLabel()) || p.trackingLast4() == null
                    || !p.trackingLast4().matches("[A-Za-z0-9]{4}")) {
                throw ApiException.validation("PARCEL needs parcel.courier, parcel.nameOnLabel and parcel.trackingLast4 (4 characters)");
            }
        }
        FareCalculator.Breakdown b = quote.breakdown();
        UUID requestId = Ids.newId();

        // External call outside the DB transaction; an orphan Razorpay order (if the insert fails) is harmless.
        String orderId = payments.createGatewayOrder(requestId, "ORDER", b.totalPaise());

        tx.executeWithoutResult(status -> {
            jdbc.sql("""
                    INSERT INTO delivery_request (id, college_id, requester_id, status, category, title, description,
                        quantity, size_class, pickup_location_id, drop_location_id, drop_detail_encrypted,
                        parcel_courier, parcel_name_on_label, parcel_tracking_last4, deliver_by, notes,
                        distance_m, pricing_version, delivery_fee_paise, convenience_fee_paise, item_estimate_paise,
                        item_hold_paise, commission_paise, agent_share_paise, cancel_fee_paise, total_paise, share_phone, drop_pin_encrypted)
                    VALUES (:id, :college, :requester, 'PAYMENT_PENDING', :category, :title, :description,
                        :quantity, :size, :pickup, :drop, :dropDetail,
                        :courier, :nameOnLabel, :last4, :deliverBy, :notes,
                        :distance, :pv, :deliveryFee, :convenience, :estimate,
                        :hold, :commission, :agentShare, :cancelFee, :total, :sharePhone, :dropPin)""")
                    .param("id", requestId).param("college", user.collegeId()).param("requester", user.id())
                    .param("category", quote.category().name()).param("title", cmd.title().trim())
                    .param("description", cmd.description())
                    .param("quantity", cmd.quantity() == null ? 1 : cmd.quantity())
                    .param("size", quote.sizeClass().name()).param("pickup", quote.pickupId()).param("drop", quote.dropId())
                    .param("dropDetail", crypto.encrypt(blank(cmd.dropDetail()) ? null : cmd.dropDetail().trim()))
                    .param("courier", cmd.parcel() == null ? null : cmd.parcel().courier())
                    .param("nameOnLabel", cmd.parcel() == null ? null : cmd.parcel().nameOnLabel())
                    .param("last4", cmd.parcel() == null ? null : cmd.parcel().trackingLast4())
                    .param("deliverBy", Db.ts(cmd.deliverBy())).param("notes", cmd.notes())
                    .param("distance", b.distanceM()).param("pv", quote.pricingVersion())
                    .param("deliveryFee", b.deliveryFeePaise()).param("convenience", b.convenienceFeePaise())
                    .param("estimate", b.itemEstimatePaise()).param("hold", b.itemHoldPaise())
                    .param("commission", b.commissionPaise()).param("agentShare", b.agentSharePaise())
                    .param("cancelFee", b.cancelFeePaise()).param("total", b.totalPaise())
                    .param("sharePhone", cmd.sharePhone()).param("dropPin", quote.dropPinEncrypted())
                    .update();
            payments.insertPayment(requestId, "ORDER", orderId, b.totalPaise());
            requests.event(requestId, null, "PAYMENT_PENDING", user.id(), "REQUESTER", "created");
        });

        RequestRow r = requests.find(requestId).orElseThrow();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("request", views.forRequester(r));
        response.put("payment", paymentInstructions(user, orderId, b.totalPaise()));
        return response;
    }

    private Map<String, Object> paymentInstructions(UserRow user, String orderId, long amountPaise) {
        Map<String, Object> prefill = new LinkedHashMap<>();
        prefill.put("email", user.email());
        prefill.put("contact", user.phoneE164());
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("razorpayOrderId", orderId);
        p.put("keyId", payments.keyId());
        p.put("amountPaise", amountPaise);
        p.put("currency", "INR");
        p.put("prefill", prefill);
        return p;
    }

    // ------------------------------------------------------------------ read

    /** Loads a request the caller is part of; 404 for everyone else (L29). */
    public RequestRow visible(UUID requestId, UUID userId) {
        RequestRow r = requests.find(requestId).orElseThrow(ApiException::notFound);
        if (!userId.equals(r.requesterId()) && !userId.equals(r.agentId())) {
            throw ApiException.notFound();
        }
        return r;
    }

    public Map<String, Object> view(UUID requestId, UUID userId) {
        RequestRow r = visible(requestId, userId);
        return userId.equals(r.requesterId()) ? views.forRequester(r) : views.forAgent(r);
    }

    public Map<String, Object> detail(UUID requestId, UUID userId) {
        RequestRow r = visible(requestId, userId);
        boolean asRequester = userId.equals(r.requesterId());
        Map<String, Object> v = asRequester ? views.forRequester(r) : views.forAgent(r);
        views.includeDropPin(r, v, asRequester);
        return v;
    }

    public List<Map<String, Object>> list(UUID userId, String role, String which) {
        boolean asAgent = "agent".equalsIgnoreCase(role);
        boolean past = "past".equalsIgnoreCase(which);
        String sql = "SELECT * FROM delivery_request WHERE " + (asAgent ? "agent_id" : "requester_id") + " = :u AND status "
                + (past ? "IN ('DELIVERED','CANCELLED','EXPIRED','REFUNDED')" : "NOT IN ('DELIVERED','CANCELLED','EXPIRED','REFUNDED')")
                + " ORDER BY created_at DESC LIMIT 50";
        return jdbc.sql(sql).param("u", userId).query(RequestRow.MAPPER).list().stream()
                .map(r -> asAgent ? views.forAgent(r) : views.forRequester(r))
                .toList();
    }

    // ------------------------------------------------------------------ cancel (PLANS/05 §1.1, FR-R6)

    public CancelPreview cancelPreview(UUID requestId, UUID userId) {
        RequestRow r = visible(requestId, userId);
        if (!userId.equals(r.requesterId())) {
            throw ApiException.notFound();
        }
        return preview(r);
    }

    private CancelPreview preview(RequestRow r) {
        return switch (r.status()) {
            case "PAYMENT_PENDING" -> new CancelPreview(true, 0, 0, "Nothing was charged");
            case "OPEN" -> new CancelPreview(true, r.totalPaise(), 0, "Full refund");
            case "ACCEPTED", "AWAITING_TOPUP" -> new CancelPreview(true,
                    r.totalPaise() - r.cancelFeePaise() + (r.topupPaid() ? r.topupPaise() : 0), r.cancelFeePaise(),
                    "An agent already accepted: the cancellation fee goes to them");
            default -> new CancelPreview(false, 0, 0, "Can't cancel after pickup; report an issue instead");
        };
    }

    @Transactional
    public Map<String, Object> cancel(UUID requestId, UUID userId, String reason) {
        RequestRow r = requests.lock(requestId);
        if (!userId.equals(r.requesterId())) {
            throw ApiException.notFound();
        }
        CancelPreview p = preview(r);
        if (!p.allowed()) {
            throw ApiException.invalidState(p.reason());
        }
        String from = r.status();
        jdbc.sql("""
                UPDATE delivery_request SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = :reason,
                       cancelled_by = 'REQUESTER', otp_hash = NULL, otp_cipher = NULL, version = version + 1, updated_at = now()
                WHERE id = :id""")
                .param("reason", reason).param("id", r.id()).update();
        requests.event(r.id(), from, "CANCELLED", userId, "REQUESTER", reason);

        long refunded = 0;
        if ("OPEN".equals(from)) {
            refunded = money.refundAllRemaining(r.id(), "CANCEL");
        } else if ("ACCEPTED".equals(from) || "AWAITING_TOPUP".equals(from)) {
            PaymentRow main = money.capturedPayment(r.id(), "ORDER").orElseThrow();
            money.planTransfer(r.id(), main.id(), r.agentId(), "CANCEL_FEE", r.cancelFeePaise(), null, null);
            refunded = money.refundAllRemaining(r.id(), "CANCEL");
            closeAssignment(r.id(), r.agentId(), "REQUESTER_CANCELLED");
        }
        notifier.cancelled(requests.find(r.id()).orElseThrow(), refunded, true);
        return Map.of("status", "CANCELLED", "refundPaise", refunded);
    }

    // ------------------------------------------------------------------ OTP (PLANS/05 §4)

    public String revealOtp(UUID requestId, UUID userId) {
        RequestRow r = requests.find(requestId).orElseThrow(ApiException::notFound);
        if (!userId.equals(r.requesterId())) {
            throw ApiException.notFound();
        }
        if (r.otpCipher() == null || !List.of("ACCEPTED", "AWAITING_TOPUP", "PICKED_UP").contains(r.status())) {
            throw ApiException.invalidState("No handover code for this request right now");
        }
        String otp = crypto.decrypt(r.otpCipher());
        if (otp == null) {
            throw ApiException.unavailable("OTP_UNAVAILABLE", "Code unavailable; contact support");
        }
        return otp;
    }

    // ------------------------------------------------------------------ top-up (PLANS/04 §3.2)

    public Map<String, Object> acceptTopup(UUID requestId, UserRow user) {
        RequestRow r = requests.find(requestId).orElseThrow(ApiException::notFound);
        if (!user.id().equals(r.requesterId())) {
            throw ApiException.notFound();
        }
        if (!"AWAITING_TOPUP".equals(r.status())) {
            throw ApiException.invalidState("No top-up is waiting for approval");
        }
        // Reuse an existing unpaid top-up order so retries never create a second charge.
        PaymentRow existing = jdbc.sql("""
                SELECT * FROM payment WHERE request_id = :r AND purpose = 'TOPUP' AND amount_paise = :a
                  AND status IN ('CREATED','ATTEMPTED') ORDER BY created_at DESC LIMIT 1""")
                .param("r", r.id()).param("a", r.topupPaise()).query(PaymentRow.MAPPER).optional().orElse(null);
        String orderId;
        if (existing != null) {
            orderId = existing.razorpayOrderId();
        } else {
            orderId = payments.createGatewayOrder(r.id(), "TOPUP", r.topupPaise());
            tx.executeWithoutResult(s -> payments.insertPayment(r.id(), "TOPUP", orderId, r.topupPaise()));
        }
        return Map.of("payment", paymentInstructions(user, orderId, r.topupPaise()));
    }

    @Transactional
    public Map<String, Object> declineTopup(UUID requestId, UUID userId) {
        RequestRow r = requests.lock(requestId);
        if (!userId.equals(r.requesterId())) {
            throw ApiException.notFound();
        }
        if (!"AWAITING_TOPUP".equals(r.status())) {
            throw ApiException.invalidState("No top-up is waiting for approval");
        }
        long refunded = cancelForTopup(r, "TOPUP_DECLINED", userId, "REQUESTER");
        return Map.of("status", "CANCELLED", "refundPaise", refunded);
    }

    /** Declined or timed out: cancel with a full refund, no strike for anyone (PLANS/05 §1.1). */
    @Transactional
    public long cancelForTopup(RequestRow r, String reason, UUID actorId, String actorRole) {
        jdbc.sql("""
                UPDATE delivery_request SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = :reason,
                       cancelled_by = :by, otp_hash = NULL, otp_cipher = NULL, version = version + 1, updated_at = now()
                WHERE id = :id""")
                .param("reason", reason).param("by", actorRole).param("id", r.id()).update();
        requests.event(r.id(), r.status(), "CANCELLED", actorId, actorRole, reason);
        long refunded = money.refundAllRemaining(r.id(), "TOPUP_TIMEOUT");
        closeAssignment(r.id(), r.agentId(), reason);
        notifier.cancelled(requests.find(r.id()).orElseThrow(), refunded, false);
        return refunded;
    }

    void closeAssignment(UUID requestId, UUID agentId, String reason) {
        if (agentId == null) {
            return;
        }
        jdbc.sql("""
                UPDATE assignment_history SET ended_at = now(), end_reason = :reason
                WHERE request_id = :r AND agent_id = :a AND ended_at IS NULL""")
                .param("reason", reason).param("r", requestId).param("a", agentId).update();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
