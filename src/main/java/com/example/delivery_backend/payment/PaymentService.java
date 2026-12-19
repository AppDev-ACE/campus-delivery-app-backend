package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.notification.Notifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Razorpay order lifecycle (PLANS/06 §2): create, verify, markCaptured (shared by the app callback, the webhook
 * and reconciliation), late captures and failures.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final JdbcClient jdbc;
    private final PaymentGateway gateway;
    private final RequestRepository requests;
    private final MoneyService money;
    private final Notifier notifier;
    private final TransactionTemplate tx;

    public PaymentService(JdbcClient jdbc, PaymentGateway gateway, RequestRepository requests, MoneyService money,
                          Notifier notifier, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.gateway = gateway;
        this.requests = requests;
        this.money = money;
        this.notifier = notifier;
        this.tx = tx;
    }

    public String keyId() {
        return gateway.keyId();
    }

    /** Creates the Razorpay order. Call outside a DB transaction; then {@link #insertPayment} inside one. */
    public String createGatewayOrder(UUID requestId, String purpose, long amountPaise) {
        return gateway.createOrder(amountPaise, (purpose.equals("ORDER") ? "req_" : "top_") + requestId,
                Map.of("request_id", requestId.toString(), "purpose", purpose));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID insertPayment(UUID requestId, String purpose, String orderId, long amountPaise) {
        UUID id = Ids.newId();
        jdbc.sql("""
                INSERT INTO payment (id, request_id, purpose, razorpay_order_id, amount_paise, status)
                VALUES (:id, :r, :p, :o, :a, 'CREATED')""")
                .param("id", id).param("r", requestId).param("p", purpose).param("o", orderId).param("a", amountPaise)
                .update();
        return id;
    }

    public Optional<PaymentRow> byOrderId(String orderId) {
        return jdbc.sql("SELECT * FROM payment WHERE razorpay_order_id = :o").param("o", orderId)
                .query(PaymentRow.MAPPER).optional();
    }

    /**
     * POST /payments/verify. Never trusts the client: checks the signature, then asks Razorpay that the payment is
     * captured, for this order, for the expected amount (PLANS/06 §2.1, L11).
     */
    public String verify(UUID userId, String orderId, String paymentId, String signature) {
        PaymentRow payment = byOrderId(orderId).orElseThrow(ApiException::notFound);
        RequestRow request = requests.find(payment.requestId()).orElseThrow(ApiException::notFound);
        if (!request.requesterId().equals(userId)) {
            throw ApiException.notFound();
        }
        if (!gateway.verifyPaymentSignature(orderId, paymentId, signature)) {
            log.warn("Payment signature mismatch for order {}", orderId);
            throw new ApiException(HttpStatus.BAD_REQUEST, "SIGNATURE_INVALID", "Payment could not be verified");
        }
        PaymentGateway.GatewayPayment p = gateway.fetchPayment(paymentId);
        if (!orderId.equals(p.orderId()) || p.amountPaise() != payment.amountPaise()) {
            log.warn("Payment {} does not match order {} / amount {}", paymentId, orderId, payment.amountPaise());
            throw new ApiException(HttpStatus.BAD_REQUEST, "PAYMENT_MISMATCH", "Payment does not match this order");
        }
        if (!p.captured()) {
            throw new ApiException(HttpStatus.ACCEPTED, "PAYMENT_PENDING", "Payment not captured yet; we'll confirm it shortly");
        }
        markCaptured(orderId, paymentId, p.amountPaise(), p.method());
        return requests.find(payment.requestId()).map(RequestRow::status).orElseThrow();
    }

    /**
     * Idempotent capture transition. Safe to call any number of times from the app, webhooks and reconciliation.
     */
    public void markCaptured(String orderId, String paymentId, long amountPaise, String method) {
        // Verification and reconciliation also call this method from within this service.
        tx.executeWithoutResult(s -> capture(orderId, paymentId, amountPaise, method));
    }

    private void capture(String orderId, String paymentId, long amountPaise, String method) {
        PaymentRow payment = jdbc.sql("SELECT * FROM payment WHERE razorpay_order_id = :o FOR UPDATE")
                .param("o", orderId).query(PaymentRow.MAPPER).optional().orElse(null);
        if (payment == null) {
            log.warn("Capture for unknown order {}", orderId);
            return;
        }
        if (!"CREATED".equals(payment.status()) && !"ATTEMPTED".equals(payment.status())
                && !"FAILED".equals(payment.status())) {
            return; // already processed
        }
        if (amountPaise != payment.amountPaise()) {
            log.error("Captured amount {} != expected {} for order {}: not opening the request", amountPaise,
                    payment.amountPaise(), orderId);
            notifier.opsAlert(payment.requestId(), "Captured amount mismatch on " + orderId);
            return;
        }
        jdbc.sql("""
                UPDATE payment SET status = 'CAPTURED', razorpay_payment_id = :pid, method = :m, captured_at = now(),
                       updated_at = now() WHERE id = :id""")
                .param("pid", paymentId).param("m", method).param("id", payment.id()).update();
        money.ledger(payment.requestId(), "REQUESTER", "DEBIT", amountPaise, "PAYMENT", payment.id());
        money.ledger(payment.requestId(), "PLATFORM", "CREDIT", amountPaise, "PAYMENT", payment.id());

        RequestRow r = requests.lock(payment.requestId());
        if ("ORDER".equals(payment.purpose())) {
            if ("PAYMENT_PENDING".equals(r.status())) {
                jdbc.sql("""
                        UPDATE delivery_request SET status = 'OPEN', open_since = now(), version = version + 1,
                               updated_at = now() WHERE id = :id""")
                        .param("id", r.id()).update();
                requests.event(r.id(), "PAYMENT_PENDING", "OPEN", null, "SYSTEM", "payment captured");
                notifier.opened(requests.find(r.id()).orElseThrow());
            } else {
                lateCapture(r, payment, amountPaise);
            }
        } else if ("AWAITING_TOPUP".equals(r.status())) {
            jdbc.sql("""
                    UPDATE delivery_request SET status = 'ACCEPTED', topup_paid = true, version = version + 1,
                           updated_at = now() WHERE id = :id""")
                    .param("id", r.id()).update();
            requests.startPickupWindow(r.id());
            requests.event(r.id(), "AWAITING_TOPUP", "ACCEPTED", r.requesterId(), "SYSTEM", "top-up paid");
            notifier.topupPaid(requests.find(r.id()).orElseThrow());
        } else {
            lateCapture(r, payment, amountPaise);
        }
    }

    /** L15: money arrived after the user gave up (or the top-up timed out): refund it in full automatically. */
    private void lateCapture(RequestRow r, PaymentRow payment, long amountPaise) {
        log.info("Late capture on {} request {} in status {}: refunding", payment.purpose(), r.id(), r.status());
        money.planRefund(r.id(), payment.id(), "LATE_CAPTURE", amountPaise, true);
        notifier.lateCaptureRefunded(r, amountPaise);
    }

    @Transactional
    public void markFailed(String orderId, String errorCode) {
        jdbc.sql("""
                UPDATE payment SET attempts = attempts + 1, last_error_code = :e,
                       status = CASE WHEN status IN ('CREATED','ATTEMPTED') THEN 'ATTEMPTED' ELSE status END,
                       updated_at = now() WHERE razorpay_order_id = :o""")
                .param("e", errorCode).param("o", orderId).update();
    }

    /** L14: payments stuck in CREATED/ATTEMPTED (lost webhook, app killed after paying): ask Razorpay. */
    public int reconcilePending() {
        List<String> orders = jdbc.sql("""
                SELECT razorpay_order_id FROM payment
                WHERE status IN ('CREATED','ATTEMPTED') AND created_at < now() - interval '3 minutes'
                  AND created_at > now() - interval '2 days'
                ORDER BY created_at LIMIT 100""").query(String.class).list();
        int fixed = 0;
        for (String orderId : orders) {
            try {
                for (PaymentGateway.GatewayPayment p : gateway.fetchOrderPayments(orderId)) {
                    if (p.captured()) {
                        markCaptured(orderId, p.id(), p.amountPaise(), p.method());
                        fixed++;
                        break;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Reconciliation of {} failed: {}", orderId, e.getMessage());
            }
        }
        return fixed;
    }
}
