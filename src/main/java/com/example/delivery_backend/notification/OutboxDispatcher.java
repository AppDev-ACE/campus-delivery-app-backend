package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Db;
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

    private record Event(UUID id, String type, String payload, int attempts, java.time.Instant createdAt) {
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

    /**
     * One atomic statement publishes a bounded batch on commit. Never wait for FCM,
     * mail or the payment gateway before telling the foreground app to refresh.
     */
    public int dispatchRealtimeBatch() {
        return jdbc.sql("""
                WITH due AS (
                    SELECT id FROM outbox_event
                    WHERE type = 'REALTIME' AND processed_at IS NULL AND NOT dead AND available_at <= now()
                    ORDER BY created_at, id LIMIT 200 FOR UPDATE SKIP LOCKED
                ), sent AS (
                    UPDATE outbox_event e SET processed_at = now(), attempts = attempts + 1
                    FROM due WHERE e.id = due.id
                    RETURNING pg_notify('uniearn_events', e.payload::text)
                )
                SELECT count(*) FROM sent""").query(Integer.class).single();
    }

    /** Dispatches up to one batch. Returns how many events were handled. */
    public int dispatchBatch() {
        int handled = 0;
        for (int i = 0; i < 100; i++) {
            Boolean any = tx.execute(s -> {
                Event e = jdbc.sql("""
                        SELECT id, type, payload::text, attempts, created_at FROM outbox_event
                        WHERE type <> 'REALTIME' AND processed_at IS NULL AND NOT dead AND available_at <= now()
                        ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED""")
                        .query((rs, n) -> new Event(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                                rs.getInt(4), Db.instant(rs, "created_at")))
                        .optional().orElse(null);
                if (e == null) {
                    return false;
                }
                try {
                    dispatch(e, Json.map(e.payload()));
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
    private void dispatch(Event e, Map<String, Object> p) {
        switch (e.type()) {
            case Outbox.PUSH -> sendPush(e, p);
            case Outbox.RATING_REMINDER -> {
                Map<String, Object> data = (Map<String, Object>) p.get("data");
                if (awaitsRating(UUID.fromString((String) data.get("requestId")))) {
                    sendPush(e, p);
                }
            }
            case Outbox.BROADCAST_NEW_REQUEST -> {
                Map<String, Object> summary = (Map<String, Object>) p.get("summary");
                push.sendToTopic("college_" + p.get("collegeId") + "_agents_online", (String) summary.get("title"),
                        (String) summary.get("body"), Map.of("type", "NEW_REQUEST", "requestId", String.valueOf(summary.get("requestId"))));
            }
            case Outbox.BROADCAST_TAKEN -> push.sendToTopic("college_" + p.get("collegeId") + "_agents_online", null, null,
                    Map.of("type", "TAKEN", "requestId", String.valueOf(p.get("requestId"))));
            case Outbox.LIVE_ACTIVITY -> sendLiveActivity(p);
            case Outbox.REFUND_EXECUTE -> money.executeRefund(UUID.fromString((String) p.get("refundId")));
            case Outbox.TRANSFER_EXECUTE -> money.executeTransfer(UUID.fromString((String) p.get("transferId")),
                    p.get("thenRefundId") == null ? null : UUID.fromString((String) p.get("thenRefundId")));
            case Outbox.TRANSFER_HOLD -> money.executeHold(UUID.fromString((String) p.get("transferId")),
                    Boolean.TRUE.equals(p.get("hold")));
            case Outbox.TRANSFER_REVERSE -> money.executeReverse(UUID.fromString((String) p.get("transferId")),
                    ((Number) p.get("amountPaise")).longValue());
            case Outbox.OPS_ALERT -> alerts.send(String.valueOf(p.get("requestId")), String.valueOf(p.get("reason")));
            default -> throw new IllegalStateException("Unknown outbox event type " + e.type());
        }
    }

    @SuppressWarnings("unchecked")
    private void sendPush(Event e, Map<String, Object> p) {
        UUID userId = UUID.fromString((String) p.get("userId"));
        Map<String, Object> data = (Map<String, Object>) p.getOrDefault("data", Map.of());
        // Listed under the Home bell too, in the order things happened. Keyed by the event, so a retry after a
        // failed send adds nothing.
        jdbc.sql("""
                INSERT INTO user_notification (id, user_id, title, body, data, created_at)
                VALUES (:id, :u, :title, :body, cast(:data AS jsonb), :at) ON CONFLICT (id) DO NOTHING""")
                .param("id", e.id()).param("u", userId).param("title", String.valueOf(p.get("title")))
                .param("body", (String) p.get("body")).param("data", Json.write(data)).param("at", Db.ts(e.createdAt()))
                .update();
        if (superseded(e, userId, data)) {
            log.info("Outbox event {} skipped on devices: a newer update for this order was already sent", e.id());
            return;
        }
        push.sendToDevices(devices(userId), (String) p.get("channel"), (String) p.get("title"), (String) p.get("body"),
                (String) p.get("collapseKey"), data);
    }

    /**
     * Order updates share one collapse key per order, so each replaces the last on the phone. A retried older update
     * must not replace a newer one that got through while it waited: "Picked up" arriving after "Delivered".
     * Newer means a higher order version first: it is bumped under the row lock, so it orders the steps even when
     * two transactions overlap and created_at (each transaction's start) does not. created_at, then id, break ties
     * between pushes of one version and order pushes queued before version was sent (-1).
     */
    private boolean superseded(Event e, UUID userId, Map<String, Object> data) {
        if (!"REQUEST_UPDATE".equals(data.get("type")) || data.get("requestId") == null) {
            return false;
        }
        return Boolean.TRUE.equals(jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM outbox_event
                    WHERE aggregate_id = :r AND type = 'PUSH' AND processed_at IS NOT NULL
                      AND payload ->> 'userId' = :u AND payload -> 'data' ->> 'type' = 'REQUEST_UPDATE'
                      AND (coalesce((payload -> 'data' ->> 'version')::int, -1), created_at, id) > (:v, :at, :id))""")
                .param("r", UUID.fromString(String.valueOf(data.get("requestId")))).param("u", userId.toString())
                .param("v", version(data)).param("at", Db.ts(e.createdAt())).param("id", e.id())
                .query(Boolean.class).single());
    }

    private static int version(Map<String, Object> data) {
        Object v = data.get("version");
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? -1 : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException ex) {
            return -1;
        }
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

    /**
     * The requester's order card (PLANS/07 §4–5). iOS: update the card that has filed its token, or, only when an
     * agent has just taken the order and no card exists, start one with the push-to-start token (iOS 17.2+).
     * Android: a data message to each of the requester's phones; the app decides whether a card may be drawn.
     */
    private void sendLiveActivity(Map<String, Object> p) {
        LiveActivity activity = LiveActivity.from(p);
        UUID requestId = UUID.fromString(activity.requestId());
        UUID requester = p.get("userId") != null ? UUID.fromString((String) p.get("userId"))
                : jdbc.sql("SELECT requester_id FROM delivery_request WHERE id = :r").param("r", requestId)
                        .query(UUID.class).optional().orElse(null);
        if (requester == null) {
            return;
        }
        if (p.get("updateTokenId") instanceof String tokenId) {
            var targets = jdbc.sql("""
                    SELECT t.token, t.device_fcm_token FROM live_activity_token t
                    JOIN device_token d ON d.fcm_token = t.device_fcm_token AND d.user_id = t.user_id
                    WHERE t.id = :id AND t.request_id = :r AND t.user_id = :u AND t.kind = 'UPDATE' AND t.platform = 'ios'""")
                    .param("id", UUID.fromString(tokenId)).param("r", requestId).param("u", requester)
                    .query((rs, n) -> new PushSender.ActivityToken(rs.getString(1), rs.getString(2))).list();
            if (!targets.isEmpty()) {
                push.sendIosLiveActivity(activity, targets,
                        activity.end() ? PushSender.ActivityEvent.END : PushSender.ActivityEvent.UPDATE);
            }
            if (activity.end()) {
                jdbc.sql("DELETE FROM live_activity_token WHERE id = :id").param("id", UUID.fromString(tokenId)).update();
            }
            return;
        }
        List<PushSender.ActivityToken> cards = activityTokens("""
                SELECT t.token, coalesce(t.device_fcm_token, (SELECT d.fcm_token FROM device_token d
                         WHERE d.user_id = t.user_id AND d.platform = 'ios' ORDER BY d.last_seen_at DESC LIMIT 1))
                FROM live_activity_token t
                WHERE t.request_id = :r AND t.user_id = :u AND t.kind = 'UPDATE' AND t.platform = 'ios'
                  AND (t.device_fcm_token IS NULL OR EXISTS (SELECT 1 FROM device_token d
                       WHERE d.user_id = t.user_id AND d.fcm_token = t.device_fcm_token))""", requestId, requester);
        try {
            if (!cards.isEmpty()) {
                push.sendIosLiveActivity(activity, cards,
                        activity.end() ? PushSender.ActivityEvent.END : PushSender.ActivityEvent.UPDATE);
            }
            // An acceptance can be retried after cancellation or reassignment. Do not use it to create a card
            // for an order that is no longer assigned.
            if (activity.start() && !activity.end() && orderIsAssigned(requestId)) {
                List<PushSender.ActivityToken> starts = activityTokens("""
                        SELECT t.token, t.device_fcm_token FROM live_activity_token t
                        WHERE t.user_id = :u AND t.kind = 'START' AND t.platform = 'ios' AND t.device_fcm_token IS NOT NULL
                          AND EXISTS (SELECT 1 FROM device_token d WHERE d.user_id = t.user_id AND d.fcm_token = t.device_fcm_token)
                          AND NOT EXISTS (SELECT 1 FROM live_activity_token c
                               WHERE c.request_id = :r AND c.user_id = :u AND c.kind = 'UPDATE'
                                 AND c.device_fcm_token = t.device_fcm_token)""", requestId, requester);
                if (!starts.isEmpty()) {
                    push.sendIosLiveActivity(activity, starts, PushSender.ActivityEvent.START);
                }
            }
        } finally {
            // A retryable error on one platform cannot prevent the other from seeing this stage.
            List<PushSender.Device> androids = devices(requester).stream().filter(d -> "android".equals(d.platform())).toList();
            if (!androids.isEmpty()) {
                push.sendAndroidLiveActivity(activity, androids);
            }
        }
        if (activity.end() && !cards.isEmpty()) {
            // A token registered during delivery of this push still needs its targeted catch-up event.
            jdbc.sql("DELETE FROM live_activity_token WHERE request_id = :r AND token IN (:tokens)")
                    .param("r", requestId).param("tokens", cards.stream().map(PushSender.ActivityToken::token).toList()).update();
        }
    }

    private boolean orderIsAssigned(UUID requestId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM delivery_request
                        WHERE id = :r AND status IN ('ACCEPTED', 'AWAITING_TOPUP', 'PICKED_UP'))""")
                .param("r", requestId).query(Boolean.class).single();
    }

    private List<PushSender.ActivityToken> activityTokens(String sql, UUID requestId, UUID userId) {
        var statement = jdbc.sql(sql).param("u", userId);
        if (requestId != null) {
            statement = statement.param("r", requestId);
        }
        return statement.query((rs, n) -> new PushSender.ActivityToken(rs.getString(1), rs.getString(2))).list();
    }
}
