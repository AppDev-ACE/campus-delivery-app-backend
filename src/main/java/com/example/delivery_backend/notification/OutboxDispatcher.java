package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.payment.MoneyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Drains outbox_event (PLANS/12 §3): oldest first, FOR UPDATE SKIP LOCKED so several workers never pick the same
 * event, at-least-once with exponential backoff (2^n s, max 10 min) and a dead-letter after 12 attempts.
 */
@Component
public class OutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
    private static final int MAX_ATTEMPTS = 12;

    private record Event(UUID id, String type, String payload, int attempts) {
    }

    private final JdbcClient jdbc;
    private final PushSender push;
    private final AlertSender alerts;
    private final MoneyService money;
    private final TransactionTemplate tx;

    public OutboxDispatcher(JdbcClient jdbc, PushSender push, AlertSender alerts, MoneyService money, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.push = push;
        this.alerts = alerts;
        this.money = money;
        this.tx = tx;
    }

    /** Dispatches up to one batch. Returns how many events were handled. */
    public int dispatchBatch() {
        int handled = 0;
        for (int i = 0; i < 100; i++) {
            Boolean any = tx.execute(s -> {
                Event e = jdbc.sql("""
                        SELECT id, type, payload::text, attempts FROM outbox_event
                        WHERE processed_at IS NULL AND NOT dead AND available_at <= now()
                        ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED""")
                        .query((rs, n) -> new Event(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4)))
                        .optional().orElse(null);
                if (e == null) {
                    return false;
                }
                try {
                    dispatch(e.type(), Json.map(e.payload()));
                    jdbc.sql("UPDATE outbox_event SET processed_at = now(), attempts = attempts + 1, last_error = NULL WHERE id = :id")
                            .param("id", e.id()).update();
                } catch (RuntimeException ex) {
                    int attempts = e.attempts() + 1;
                    boolean dead = attempts >= MAX_ATTEMPTS;
                    long backoff = Math.min(600, 1L << Math.min(attempts, 10));
                    jdbc.sql("""
                            UPDATE outbox_event SET attempts = :a, last_error = :err, dead = :dead,
                                   available_at = now() + make_interval(secs => :backoff) WHERE id = :id""")
                            .param("a", attempts).param("err", String.valueOf(ex.getMessage())).param("dead", dead)
                            .param("backoff", backoff).param("id", e.id()).update();
                    if (dead) {
                        log.error("ALERT outbox event {} ({}) dead after {} attempts: {}", e.id(), e.type(), attempts, ex.getMessage());
                    } else {
                        log.warn("Outbox event {} ({}) failed, retry in {}s: {}", e.id(), e.type(), backoff, ex.getMessage());
                    }
                }
                return true;
            });
            if (!Boolean.TRUE.equals(any)) {
                break;
            }
            handled++;
        }
        return handled;
    }

    @SuppressWarnings("unchecked")
    private void dispatch(String type, Map<String, Object> p) {
        switch (type) {
            case Outbox.PUSH -> sendPush(p);
            case Outbox.RATING_REMINDER -> {
                Map<String, Object> data = (Map<String, Object>) p.get("data");
                if (awaitsRating(UUID.fromString((String) data.get("requestId")))) {
                    sendPush(p);
                }
            }
            case Outbox.BROADCAST_NEW_REQUEST -> {
                Map<String, Object> summary = (Map<String, Object>) p.get("summary");
                push.sendToTopic("college_" + p.get("collegeId") + "_agents_online", (String) summary.get("title"),
                        (String) summary.get("body"), Map.of("type", "NEW_REQUEST", "requestId", String.valueOf(summary.get("requestId"))));
            }
            case Outbox.BROADCAST_TAKEN -> push.sendToTopic("college_" + p.get("collegeId") + "_agents_online", null, null,
                    Map.of("type", "TAKEN", "requestId", String.valueOf(p.get("requestId"))));
            case Outbox.LIVE_ACTIVITY -> {
                UUID requestId = UUID.fromString((String) p.get("requestId"));
                boolean end = Boolean.TRUE.equals(p.get("end"));
                push.sendLiveActivity(liveActivityTokens(requestId), p, end);
                if (end) {
                    jdbc.sql("DELETE FROM live_activity_token WHERE request_id = :r").param("r", requestId).update();
                }
            }
            case Outbox.REFUND_EXECUTE -> money.executeRefund(UUID.fromString((String) p.get("refundId")));
            case Outbox.TRANSFER_EXECUTE -> money.executeTransfer(UUID.fromString((String) p.get("transferId")),
                    p.get("thenRefundId") == null ? null : UUID.fromString((String) p.get("thenRefundId")));
            case Outbox.TRANSFER_HOLD -> money.executeHold(UUID.fromString((String) p.get("transferId")),
                    Boolean.TRUE.equals(p.get("hold")));
            case Outbox.TRANSFER_REVERSE -> money.executeReverse(UUID.fromString((String) p.get("transferId")),
                    ((Number) p.get("amountPaise")).longValue());
            case Outbox.OPS_ALERT -> alerts.send(String.valueOf(p.get("requestId")), String.valueOf(p.get("reason")));
            default -> throw new IllegalStateException("Unknown outbox event type " + type);
        }
    }

    @SuppressWarnings("unchecked")
    private void sendPush(Map<String, Object> p) {
        UUID userId = UUID.fromString((String) p.get("userId"));
        push.sendToDevices(devices(userId), (String) p.get("channel"), (String) p.get("title"), (String) p.get("body"),
                (String) p.get("collapseKey"), (Map<String, Object>) p.getOrDefault("data", Map.of()));
    }

    /** Same rule as TrustService.rate: only a DELIVERED order can be rated, and only once. */
    private boolean awaitsRating(UUID requestId) {
        return jdbc.sql("""
                SELECT count(*) FROM delivery_request r WHERE r.id = :r AND r.status = 'DELIVERED'
                  AND NOT EXISTS (SELECT 1 FROM rating WHERE request_id = r.id AND rater_id = r.requester_id)""")
                .param("r", requestId).query(Integer.class).single() > 0;
    }

    private List<PushSender.Device> devices(UUID userId) {
        return jdbc.sql("SELECT platform, fcm_token FROM device_token WHERE user_id = :u")
                .param("u", userId).query((rs, n) -> new PushSender.Device(rs.getString(1), rs.getString(2))).list();
    }

    private List<PushSender.Device> liveActivityTokens(UUID requestId) {
        return jdbc.sql("SELECT platform, token FROM live_activity_token WHERE request_id = :r AND kind = 'UPDATE'")
                .param("r", requestId).query((rs, n) -> new PushSender.Device(rs.getString(1), rs.getString(2))).list();
    }
}
