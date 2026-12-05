package com.example.delivery_backend.payment;

import com.example.delivery_backend.agent.AgentService;
import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.notification.Notifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Razorpay webhooks (PLANS/06 §3): verify the signature on the raw body, store once (event id PK), answer 200 fast;
 * the worker processes stored events idempotently with retries and a dead-letter after 10 failures.
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);
    private static final int MAX_ATTEMPTS = 10;

    private final JdbcClient jdbc;
    private final PaymentGateway gateway;
    private final PaymentService payments;
    private final AgentService agents;
    private final RequestRepository requests;
    private final MoneyService money;
    private final Notifier notifier;
    private final TransactionTemplate tx;

    public WebhookService(JdbcClient jdbc, PaymentGateway gateway, PaymentService payments, AgentService agents,
                          RequestRepository requests, MoneyService money, Notifier notifier, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.gateway = gateway;
        this.payments = payments;
        this.agents = agents;
        this.requests = requests;
        this.money = money;
        this.notifier = notifier;
        this.tx = tx;
    }

    /** @return false if the signature is invalid (→ 400). Duplicates are accepted and ignored. */
    public boolean ingest(byte[] rawBody, String signature, String eventIdHeader) {
        if (signature == null || !gateway.verifyWebhookSignature(rawBody, signature)) {
            log.warn("SECURITY: Razorpay webhook with an invalid signature rejected");
            return false;
        }
        JsonNode event = Json.tree(new String(rawBody, StandardCharsets.UTF_8));
        String eventId = eventIdHeader != null && !eventIdHeader.isBlank() ? eventIdHeader
                : "sha256:" + CryptoService.sha256Hex(rawBody);
        jdbc.sql("""
                INSERT INTO webhook_event (event_id, source, type, payload) VALUES (:id, 'razorpay', :type, CAST(:p AS jsonb))
                ON CONFLICT (event_id) DO NOTHING""")
                .param("id", eventId).param("type", event.path("event").asText("unknown"))
                .param("p", new String(rawBody, StandardCharsets.UTF_8)).update();
        return true;
    }

    /** Worker: process pending events, oldest first. */
    public int processPending() {
        List<String> ids = jdbc.sql("""
                SELECT event_id FROM webhook_event WHERE processed_at IS NULL AND attempts < :max
                ORDER BY received_at LIMIT 50""").param("max", MAX_ATTEMPTS).query(String.class).list();
        int done = 0;
        for (String id : ids) {
            try {
                tx.executeWithoutResult(s -> {
                    Map<String, Object> row = jdbc.sql("""
                            SELECT type, payload::text AS payload FROM webhook_event
                            WHERE event_id = :id AND processed_at IS NULL FOR UPDATE SKIP LOCKED""")
                            .param("id", id).query().listOfRows().stream().findFirst().orElse(null);
                    if (row == null) {
                        return;
                    }
                    handle((String) row.get("type"), Json.tree((String) row.get("payload")).path("payload"));
                    jdbc.sql("UPDATE webhook_event SET processed_at = now(), attempts = attempts + 1, last_error = NULL WHERE event_id = :id")
                            .param("id", id).update();
                });
                done++;
            } catch (RuntimeException e) {
                jdbc.sql("UPDATE webhook_event SET attempts = attempts + 1, last_error = :e WHERE event_id = :id")
                        .param("e", String.valueOf(e.getMessage())).param("id", id).update();
                log.warn("Webhook {} failed: {}", id, e.getMessage());
            }
        }
        return done;
    }

    private void handle(String type, JsonNode payload) {
        JsonNode payment = payload.path("payment").path("entity");
        switch (type) {
            case "payment.captured", "order.paid" -> {
                if ("captured".equals(payment.path("status").asText())) {
                    payments.markCaptured(payment.path("order_id").asText(), payment.path("id").asText(),
                            payment.path("amount").asLong(), payment.path("method").asText(null));
                }
            }
            case "payment.failed" -> payments.markFailed(payment.path("order_id").asText(), payment.path("error_code").asText(null));
            case "refund.processed", "refund.failed" -> {
                JsonNode refund = payload.path("refund").path("entity");
                String status = type.equals("refund.processed") ? "PROCESSED" : "FAILED";
                int n = jdbc.sql("UPDATE refund SET status = :s, updated_at = now() WHERE razorpay_refund_id = :id")
                        .param("s", status).param("id", refund.path("id").asText()).update();
                if (n == 0) {
                    throw new IllegalStateException("Refund " + refund.path("id").asText() + " not recorded yet; will retry");
                }
                if ("FAILED".equals(status)) {
                    notifier.opsAlert(requestForRefund(refund.path("id").asText()), "Refund failed: " + refund.path("id").asText());
                }
            }
            case "transfer.processed", "transfer.failed" -> {
                JsonNode transfer = payload.path("transfer").path("entity");
                String status = type.equals("transfer.processed") ? "PROCESSED" : "FAILED";
                int n = jdbc.sql("UPDATE transfer SET status = :s, updated_at = now() WHERE razorpay_transfer_id = :id AND status <> 'REVERSED'")
                        .param("s", status).param("id", transfer.path("id").asText()).update();
                if (n == 0) {
                    throw new IllegalStateException("Transfer " + transfer.path("id").asText() + " not recorded yet; will retry");
                }
                if ("FAILED".equals(status)) {
                    UUID requestId = jdbc.sql("SELECT request_id FROM transfer WHERE razorpay_transfer_id = :id")
                            .param("id", transfer.path("id").asText()).query(UUID.class).single();
                    notifier.opsAlert(requestId, "Transfer failed: " + transfer.path("id").asText());
                }
            }
            case "transfer.settled", "settlement.processed" -> {
                JsonNode transfer = payload.path("transfer").path("entity");
                if (!transfer.isMissingNode()) {
                    jdbc.sql("UPDATE transfer SET settlement_status = 'SETTLED', updated_at = now() WHERE razorpay_transfer_id = :id")
                            .param("id", transfer.path("id").asText()).update();
                }
            }
            case "account.activated" -> agents.updateKyc(payload.path("account").path("entity").path("id").asText(), "ACTIVATED");
            case "account.needs_clarification" ->
                    agents.updateKyc(payload.path("account").path("entity").path("id").asText(), "NEEDS_CLARIFICATION");
            case "account.rejected" -> agents.updateKyc(payload.path("account").path("entity").path("id").asText(), "REJECTED");
            case "account.under_review" -> agents.updateKyc(payload.path("account").path("entity").path("id").asText(), "UNDER_REVIEW");
            case "payment.dispute.created" -> {
                String paymentId = payload.path("dispute").path("entity").path("payment_id").asText(payment.path("id").asText());
                jdbc.sql("SELECT request_id FROM payment WHERE razorpay_payment_id = :p").param("p", paymentId)
                        .query(UUID.class).optional().ifPresent(requestId -> {
                            RequestRow r = requests.lock(requestId);
                            money.holdTransfers(r.id(), true);
                            notifier.opsAlert(r.id(), "Chargeback opened on payment " + paymentId + ": transfers frozen");
                        });
            }
            default -> log.debug("Ignoring Razorpay webhook {}", type);
        }
    }

    private UUID requestForRefund(String razorpayRefundId) {
        return jdbc.sql("SELECT request_id FROM refund WHERE razorpay_refund_id = :id").param("id", razorpayRefundId)
                .query(UUID.class).single();
    }
}
