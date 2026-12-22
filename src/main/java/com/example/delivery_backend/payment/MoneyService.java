package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.notification.Outbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Plans refunds and transfers inside the caller's transaction (row + ledger + outbox), and executes them
 * against Razorpay from the outbox worker (PLANS/06 §5–7). Unique (payment_id, kind) / (request_id, kind)
 * constraints and the fn_money_cap trigger make double refunds and over-payment impossible.
 */
@Service
public class MoneyService {

    private static final Logger log = LoggerFactory.getLogger(MoneyService.class);

    private final JdbcClient jdbc;
    private final Outbox outbox;
    private final PaymentGateway gateway;

    public MoneyService(JdbcClient jdbc, Outbox outbox, PaymentGateway gateway) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.gateway = gateway;
    }

    // ------------------------------------------------------------------ queries

    public List<PaymentRow> payments(UUID requestId) {
        return jdbc.sql("SELECT * FROM payment WHERE request_id = :r ORDER BY created_at")
                .param("r", requestId).query(PaymentRow.MAPPER).list();
    }

    public Optional<PaymentRow> capturedPayment(UUID requestId, String purpose) {
        return jdbc.sql("""
                SELECT * FROM payment WHERE request_id = :r AND purpose = :p AND status = 'CAPTURED'
                ORDER BY created_at DESC LIMIT 1""")
                .param("r", requestId).param("p", purpose).query(PaymentRow.MAPPER).optional();
    }

    public record PaymentSummary(long chargedPaise, long topupChargedPaise, long refundedPaise,
                                 long pendingRefundPaise, long failedRefundPaise, long netPaidPaise) {
    }

    /** Captures and refunds for the owner of a delivered request. A missing base capture means the summary is unavailable. */
    public Optional<PaymentSummary> completedPaymentSummary(UUID requestId, UUID requesterId) {
        return jdbc.sql("""
                WITH captured AS (
                    SELECT p.id, p.purpose, p.amount_paise
                    FROM delivery_request d
                    JOIN payment p ON p.request_id = d.id
                    WHERE d.id = :r AND d.requester_id = :u AND d.status = 'DELIVERED'
                      AND p.status IN ('CAPTURED', 'REFUNDED_FULL')
                ), charges AS (
                    SELECT coalesce(sum(amount_paise), 0) AS charged,
                           coalesce(sum(amount_paise) FILTER (WHERE purpose = 'TOPUP'), 0) AS topup
                    FROM captured
                    HAVING count(*) FILTER (WHERE purpose = 'ORDER') > 0
                ), refunds AS (
                    SELECT coalesce(sum(f.amount_paise) FILTER (WHERE f.status = 'PROCESSED'), 0) AS processed,
                           coalesce(sum(f.amount_paise) FILTER (WHERE f.status IN ('PENDING', 'REQUESTED')), 0) AS pending,
                           coalesce(sum(f.amount_paise) FILTER (WHERE f.status = 'FAILED'), 0) AS failed
                    FROM refund f JOIN captured p ON p.id = f.payment_id
                    WHERE f.request_id = :r
                )
                SELECT charged, topup, processed, pending, failed, charged - processed AS net
                FROM charges CROSS JOIN refunds""")
                .param("r", requestId).param("u", requesterId)
                .query((rs, n) -> new PaymentSummary(rs.getLong("charged"), rs.getLong("topup"),
                        rs.getLong("processed"), rs.getLong("pending"), rs.getLong("failed"), rs.getLong("net")))
                .optional();
    }

    /** What is left of a payment after its live refunds and transfers. */
    public long remaining(UUID paymentId) {
        return jdbc.sql("""
                SELECT p.amount_paise
                     - coalesce((SELECT sum(amount_paise) FROM refund WHERE payment_id = p.id AND status <> 'FAILED'), 0)
                     - coalesce((SELECT sum(amount_paise) FROM transfer WHERE payment_id = p.id AND status NOT IN ('FAILED','REVERSED')), 0)
                FROM payment p WHERE p.id = :id""")
                .param("id", paymentId).query(Long.class).single();
    }

    // ------------------------------------------------------------------ planning (inside domain transactions)

    public void ledger(UUID requestId, String account, String direction, long amount, String refType, UUID refId) {
        if (amount <= 0) {
            return;
        }
        jdbc.sql("""
                INSERT INTO ledger_entry (id, request_id, account, direction, amount_paise, ref_type, ref_id)
                VALUES (:id, :r, :a, :d, :amt, :t, :ref)""")
                .param("id", Ids.newId()).param("r", requestId).param("a", account).param("d", direction)
                .param("amt", amount).param("t", refType).param("ref", refId)
                .update();
    }

    /** Plans a refund. Returns its id, or empty if amount is 0 or a refund of this kind already exists for the payment. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> planRefund(UUID requestId, UUID paymentId, String kind, long amount, boolean executeNow) {
        if (amount <= 0) {
            return Optional.empty();
        }
        UUID id = Ids.newId();
        int inserted = jdbc.sql("""
                INSERT INTO refund (id, payment_id, request_id, kind, amount_paise, status)
                VALUES (:id, :p, :r, :k, :a, 'PENDING') ON CONFLICT (payment_id, kind) DO NOTHING""")
                .param("id", id).param("p", paymentId).param("r", requestId).param("k", kind).param("a", amount)
                .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        ledger(requestId, "PLATFORM", "DEBIT", amount, "REFUND", id);
        ledger(requestId, "REQUESTER", "CREDIT", amount, "REFUND", id);
        if (executeNow) {
            outbox.add(Outbox.REFUND_EXECUTE, "refund", id, Map.of("refundId", id));
        }
        return Optional.of(id);
    }

    /** Refunds everything still left on every captured payment of the request (cancel / expire / timeout). */
    @Transactional(propagation = Propagation.MANDATORY)
    public long refundAllRemaining(UUID requestId, String kind) {
        long total = 0;
        for (PaymentRow p : payments(requestId)) {
            if (!"CAPTURED".equals(p.status())) {
                continue;
            }
            long left = remaining(p.id());
            if (planRefund(requestId, p.id(), kind, left, true).isPresent()) {
                total += left;
            }
        }
        return total;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> planTransfer(UUID requestId, UUID paymentId, UUID agentId, String kind, long amount,
                                       Instant onHoldUntil, UUID thenRefundId) {
        if (amount <= 0) {
            return Optional.empty();
        }
        UUID id = Ids.newId();
        int inserted = jdbc.sql("""
                INSERT INTO transfer (id, payment_id, request_id, agent_id, kind, amount_paise, on_hold, on_hold_until, status)
                VALUES (:id, :p, :r, :ag, :k, :a, :hold, :until, 'PENDING') ON CONFLICT (request_id, kind) DO NOTHING""")
                .param("id", id).param("p", paymentId).param("r", requestId).param("ag", agentId).param("k", kind)
                .param("a", amount).param("hold", onHoldUntil != null).param("until", Db.ts(onHoldUntil))
                .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        ledger(requestId, "PLATFORM", "DEBIT", amount, "TRANSFER", id);
        ledger(requestId, "AGENT", "CREDIT", amount, "TRANSFER", id);
        Map<String, Object> payload = new HashMap<>();
        payload.put("transferId", id);
        if (thenRefundId != null) {
            payload.put("thenRefundId", thenRefundId);
        }
        outbox.add(Outbox.TRANSFER_EXECUTE, "transfer", id, payload);
        return Optional.of(id);
    }

    /** Dispute: keep every transfer of the request on hold indefinitely. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void holdTransfers(UUID requestId, boolean hold) {
        jdbc.sql("UPDATE transfer SET on_hold = :h, on_hold_until = CASE WHEN :h THEN NULL ELSE on_hold_until END, "
                        + "updated_at = now() WHERE request_id = :r AND status IN ('PENDING','REQUESTED','PROCESSED')")
                .param("h", hold).param("r", requestId).update();
        for (UUID id : transferIds(requestId)) {
            outbox.add(Outbox.TRANSFER_HOLD, "transfer", id, Map.of("transferId", id, "hold", hold));
        }
    }

    /** Dispute lost by the agent: reverse transfers (money returns to the platform, then refunded). */
    @Transactional(propagation = Propagation.MANDATORY)
    public long reverseTransfers(UUID requestId) {
        long total = 0;
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT id, amount_paise FROM transfer WHERE request_id = :r AND status IN ('PENDING','REQUESTED','PROCESSED')""")
                .param("r", requestId).query().listOfRows();
        for (Map<String, Object> row : rows) {
            UUID id = (UUID) row.get("id");
            long amount = ((Number) row.get("amount_paise")).longValue();
            jdbc.sql("UPDATE transfer SET status = 'REVERSED', updated_at = now() WHERE id = :id").param("id", id).update();
            ledger(requestId, "AGENT", "DEBIT", amount, "REVERSAL", id);
            ledger(requestId, "PLATFORM", "CREDIT", amount, "REVERSAL", id);
            outbox.add(Outbox.TRANSFER_REVERSE, "transfer", id, Map.of("transferId", id, "amountPaise", amount));
            total += amount;
        }
        return total;
    }

    private List<UUID> transferIds(UUID requestId) {
        return jdbc.sql("SELECT id FROM transfer WHERE request_id = :r AND status <> 'REVERSED'")
                .param("r", requestId).query(UUID.class).list();
    }

    // ------------------------------------------------------------------ execution (outbox worker)

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void executeRefund(UUID refundId) {
        Map<String, Object> r = jdbc.sql("""
                SELECT f.id, f.kind, f.amount_paise, f.status, f.request_id, p.razorpay_payment_id
                FROM refund f JOIN payment p ON p.id = f.payment_id WHERE f.id = :id FOR UPDATE OF f""")
                .param("id", refundId).query().singleRow();
        if (!"PENDING".equals(r.get("status"))) {
            return;
        }
        String rzpRefundId = gateway.refund((String) r.get("razorpay_payment_id"), ((Number) r.get("amount_paise")).longValue(),
                "rf_" + refundId, Map.of("request_id", r.get("request_id").toString(), "kind", (String) r.get("kind")));
        String status = gateway instanceof FakeGateway ? "PROCESSED" : "REQUESTED";
        jdbc.sql("UPDATE refund SET status = :s, razorpay_refund_id = :rid, updated_at = now() WHERE id = :id")
                .param("s", status).param("rid", rzpRefundId).param("id", refundId).update();
        log.info("Refund {} requested at Razorpay as {}", refundId, rzpRefundId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void executeTransfer(UUID transferId, UUID thenRefundId) {
        Map<String, Object> t = jdbc.sql("""
                SELECT t.id, t.kind, t.amount_paise, t.status, t.request_id, t.on_hold, t.on_hold_until,
                       p.razorpay_payment_id, a.route_account_id
                FROM transfer t JOIN payment p ON p.id = t.payment_id
                LEFT JOIN agent_profile a ON a.user_id = t.agent_id
                WHERE t.id = :id FOR UPDATE OF t""")
                .param("id", transferId).query().singleRow();
        if ("PENDING".equals(t.get("status"))) {
            String accountId = (String) t.get("route_account_id");
            if (accountId == null) {
                throw new IllegalStateException("Agent has no Route linked account for transfer " + transferId);
            }
            String paymentId = (String) t.get("razorpay_payment_id");
            String idempotency = t.get("request_id") + ":" + t.get("kind");
            // Razorpay transfers are not idempotent: look for one we already created before retrying (PLANS/06 §5).
            String rzpTransferId = gateway.fetchPaymentTransfers(paymentId).stream()
                    .filter(x -> idempotency.equals(x.notes().get("idempotency")))
                    .map(PaymentGateway.GatewayTransfer::id).findFirst()
                    .orElse(null);
            if (rzpTransferId == null) {
                Object until = t.get("on_hold_until");
                Long untilEpoch = until == null ? null : ((java.sql.Timestamp) until).toInstant().getEpochSecond();
                rzpTransferId = gateway.createTransfer(paymentId, accountId, ((Number) t.get("amount_paise")).longValue(),
                        Boolean.TRUE.equals(t.get("on_hold")), untilEpoch,
                        Map.of("request_id", t.get("request_id").toString(), "kind", ((String) t.get("kind")).toLowerCase(),
                                "idempotency", idempotency));
            }
            String status = gateway instanceof FakeGateway ? "PROCESSED" : "REQUESTED";
            jdbc.sql("UPDATE transfer SET status = :s, razorpay_transfer_id = :tid, updated_at = now() WHERE id = :id")
                    .param("s", status).param("tid", rzpTransferId).param("id", transferId).update();
            log.info("Transfer {} created at Razorpay as {}", transferId, rzpTransferId);
        }
        // Order at handover: transfer first, then the buffer refund (PLANS/06 §6).
        if (thenRefundId != null) {
            outbox.add(Outbox.REFUND_EXECUTE, "refund", thenRefundId, Map.of("refundId", thenRefundId));
        }
    }

    public void executeHold(UUID transferId, boolean hold) {
        String rzpId = rzpTransferId(transferId);
        if (rzpId != null) {
            gateway.setTransferHold(rzpId, hold);
        } else {
            throw new IllegalStateException("Transfer " + transferId + " not created at Razorpay yet; retrying hold later");
        }
    }

    public void executeReverse(UUID transferId, long amountPaise) {
        String rzpId = rzpTransferId(transferId);
        if (rzpId != null) {
            gateway.reverseTransfer(rzpId, amountPaise);
        }
        // Not yet created at Razorpay: nothing to reverse. executeTransfer skips it because status is REVERSED.
    }

    private String rzpTransferId(UUID transferId) {
        return jdbc.sql("SELECT razorpay_transfer_id FROM transfer WHERE id = :id").param("id", transferId)
                .query(String.class).optional().orElse(null);
    }
}
