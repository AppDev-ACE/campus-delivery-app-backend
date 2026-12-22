package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.ReadResponse;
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
import java.util.Optional;
import java.util.UUID;

/** Requester-side lifecycle (PLANS/05): create + pay, view, cancel, OTP reveal, top-up decisions. */
@Service
public class RequestService {

    public record Parcel(String courier, String nameOnLabel, String trackingLast4) {
    }

    public record CreateCommand(UUID quoteId, String title, String description, Integer quantity, String notes,
                                Instant deliverBy, Parcel parcel, String dropDetail,
                                boolean sharePhone, List<UUID> printPdfIds) {
        public CreateCommand {
            printPdfIds = printPdfIds == null ? List.of() : printPdfIds;
        }

        public CreateCommand(UUID quoteId, String title, String description, Integer quantity, String notes,
                             Instant deliverBy, Parcel parcel, String dropDetail, boolean sharePhone) {
            this(quoteId, title, description, quantity, notes, deliverBy, parcel, dropDetail, sharePhone, List.of());
        }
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
    private final PrintPdfService printPdfs;

    public RequestService(JdbcClient jdbc, RequestRepository requests, QuoteService quotes, PaymentService payments,
                          MoneyService money, Notifier notifier, CryptoService crypto, RequestViews views,
                          AppProperties props, TransactionTemplate tx, Clock clock, PrintPdfService printPdfs) {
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
        this.printPdfs = printPdfs;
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

        if (!cmd.printPdfIds().isEmpty()) printPdfs.requireAvailable(user.id(), cmd.printPdfIds(), false);
        QuoteService.QuotePayload quote = quotes.consume(cmd.quoteId(), user.id());
        if (quote.category() == Category.PARCEL) {
            Parcel p = cmd.parcel();
            if (p == null || blank(p.courier()) || blank(p.nameOnLabel()) || p.trackingLast4() == null
                    || !p.trackingLast4().matches("[A-Za-z0-9]{4}")) {
                throw ApiException.validation("PARCEL needs parcel.courier, parcel.nameOnLabel and parcel.trackingLast4 (4 characters)");
            }
        }
        if (!cmd.printPdfIds().isEmpty() && quote.category() != Category.ESSENTIALS) {
            throw ApiException.validation("A print PDF requires an Essentials quote");
        }
        FareCalculator.Breakdown b = quote.breakdown();
        UUID requestId = Ids.newId();

        // External call outside the DB transaction; an orphan Razorpay order (if the insert fails) is harmless.
        String orderId = payments.createGatewayOrder(requestId, "ORDER", b.totalPaise());

        tx.executeWithoutResult(status -> {
            if (!cmd.printPdfIds().isEmpty()) printPdfs.requireAvailable(user.id(), cmd.printPdfIds(), true);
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
            printPdfs.link(user.id(), cmd.printPdfIds(), requestId);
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
        Map<String, Object> v = userId.equals(r.requesterId()) ? views.forRequester(r) : views.forAgent(r);
        addPrintPdfs(v, r, userId);
        return v;
    }

    private void addPrintPdfs(Map<String, Object> view, RequestRow r, UUID userId) {
        var files = printPdfs.metadata(r, userId);
        if (!files.isEmpty()) view.put("printPdfs", files);
    }

    public Map<String, Object> detail(UUID requestId, UUID userId) {
        RequestRow r = visible(requestId, userId);
        boolean asRequester = userId.equals(r.requesterId());
        Map<String, Object> v = asRequester ? views.forRequester(r) : views.forAgent(r);
        views.includeDropPin(r, v, asRequester);
        addPrintPdfs(v, r, userId);
        return v;
    }

    public Optional<MoneyService.PaymentSummary> completedPaymentSummary(UUID id, UUID userId) {
        return money.completedPaymentSummary(id, userId);
    }

    // A validator must select exactly the same rows, in the same order, as the response.
    private static String listFilter(String role, String which) {
        return ("agent".equalsIgnoreCase(role) ? "d.agent_id" : "d.requester_id") + " = :u AND d.status "
                + ("past".equalsIgnoreCase(which) ? "IN" : "NOT IN") + " ('DELIVERED','CANCELLED','EXPIRED','REFUNDED')"
                + " ORDER BY d.created_at DESC, d.id DESC LIMIT 50";
    }

    /**
     * One query on a conditional hit, without decrypting private fields or building cards.
     * Version orders the transitions. Also track profile and point edits (Postgres row
     * revisions), attachment visibility, and the requester's live position and its age.
     * The controller renders a miss in the same repeatable-read snapshot.
     */
    public String validator(UUID userId, UUID id, String role, String which, boolean uploadsEnabled) {
        String filter = id == null ? listFilter(role, which)
                : "d.id = :id AND (d.requester_id = :u OR d.agent_id = :u)";
        String sql = """
                SELECT d.version, jsonb_build_array(d.id, d.version, d.xmin::text, u.xmin::text,
                       pickup.xmin::text, destination.xmin::text, a.rating_avg, a.deliveries_count,
                       (%s) <= now() - make_interval(secs => :ttl),
                       CASE WHEN (d.status = 'PICKED_UP' OR (:pickupCheck AND d.status IN ('ACCEPTED','AWAITING_TOPUP')))
                                 AND a.located_at >= d.accepted_at AND a.located_at > now() - interval '2 minutes'
                            THEN jsonb_build_array(a.lat, a.lng, a.located_at, extract(epoch FROM now()-a.located_at)::int)
                       END)::text AS revision
                FROM delivery_request d
                JOIN campus_location pickup ON pickup.id = d.pickup_location_id
                JOIN campus_location destination ON destination.id = d.drop_location_id
                LEFT JOIN app_user u ON u.id = CASE WHEN d.requester_id = :u THEN d.agent_id ELSE d.requester_id END
                LEFT JOIN agent_profile a ON d.requester_id = :u AND a.user_id = d.agent_id
                WHERE %s""".formatted(RequestRow.FINAL_AT_SQL, filter);
        boolean pickupCheck = props.checksPickupLocation();
        var query = jdbc.sql(sql).param("u", userId).param("pickupCheck", pickupCheck)
                .param("ttl", RequestAttachmentService.RETENTION_AFTER_FINAL.toSeconds());
        if (id != null) {
            query = query.param("id", id);
        }
        record Revision(int version, String stamp) {
        }
        var rows = query.query((rs, n) -> new Revision(rs.getInt(1), rs.getString(2))).list();
        if (id != null && rows.isEmpty()) {
            throw ApiException.notFound();
        }
        String prefix = id == null ? "orders" : "order-v" + rows.getFirst().version();
        return ReadResponse.tag(prefix, List.of(userId, filter, uploadsEnabled, pickupCheck, "print-pdfs",
                rows.stream().map(Revision::stamp).toList()));
    }

    public List<Map<String, Object>> list(UUID userId, String role, String which) {
        boolean asAgent = "agent".equalsIgnoreCase(role);
        String sql = "SELECT d.* FROM delivery_request d WHERE " + listFilter(role, which);
        return jdbc.sql(sql).param("u", userId).query(RequestRow.MAPPER).list().stream()
                .map(r -> asAgent ? views.forAgent(r) : views.forRequester(r))
                .toList();
    }

    /** The Home activity rows and rating reminder, without hydrating two complete order histories. */
    public List<Map<String, Object>> recentActivity(UUID user) {
        return jdbc.sql("""
                SELECT d.id, d.agent_id, d.agent_share_paise, d.delivered_at, d.created_at, d.total_paise, d.topup_paise, d.topup_paid,
                       p.name AS pickup, dest.name AS destination
                FROM delivery_request d
                JOIN campus_location p ON p.id = d.pickup_location_id
                JOIN campus_location dest ON dest.id = d.drop_location_id
                WHERE (d.requester_id = :user OR d.agent_id = :user) AND d.status = 'DELIVERED'
                ORDER BY coalesce(d.delivered_at, d.created_at) DESC, d.id DESC LIMIT 50""")
                .param("user", user)
                .query((rs, n) -> {
                    UUID id = Db.uuid(rs, "id");
                    boolean agent = user.equals(Db.uuid(rs, "agent_id"));
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", id);
                    item.put("shortId", Ids.shortId(id));
                    item.put("status", "DELIVERED");
                    item.put("pickupLocation", rs.getString("pickup"));
                    item.put("dropLocation", rs.getString("destination"));
                    item.put("dateTimeIso", rs.getTimestamp("delivered_at") == null
                            ? Db.instant(rs, "created_at") : Db.instant(rs, "delivered_at"));
                    boolean topup = !agent && rs.getBoolean("topup_paid");
                    item.put("topupPaid", topup);
                    item.put("amountPaidPaise", agent ? 0L : rs.getLong("total_paise") + (topup ? rs.getLong("topup_paise") : 0));
                    if (agent) {
                        item.put("earnedPaise", rs.getLong("agent_share_paise"));
                    }
                    return item;
                }).list();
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
