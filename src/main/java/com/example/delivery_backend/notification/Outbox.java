package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Transactional outbox (ADR-10, PLANS/12 §3): side effects are written in the same transaction as the state
 * change and dispatched later by {@link OutboxDispatcher}. Never call FCM/APNs/Razorpay inside a request thread.
 */
@Component
public class Outbox {

    public static final String PUSH = "PUSH";
    public static final String REALTIME = "REALTIME";
    /** A push asking the requester to rate their agent, dropped if they already have by the time it is due. */
    public static final String RATING_REMINDER = "RATING_REMINDER";
    public static final String BROADCAST_NEW_REQUEST = "BROADCAST_NEW_REQUEST";
    public static final String BROADCAST_TAKEN = "BROADCAST_TAKEN";
    public static final String LIVE_ACTIVITY = "LIVE_ACTIVITY";
    public static final String REFUND_EXECUTE = "REFUND_EXECUTE";
    public static final String TRANSFER_EXECUTE = "TRANSFER_EXECUTE";
    public static final String TRANSFER_HOLD = "TRANSFER_HOLD";
    public static final String TRANSFER_REVERSE = "TRANSFER_REVERSE";
    public static final String OPS_ALERT = "OPS_ALERT";

    private final JdbcClient jdbc;

    public Outbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void add(String type, String aggregateType, UUID aggregateId, Map<String, ?> payload) {
        addAt(type, aggregateType, aggregateId, payload, null);
    }

    public void addAt(String type, String aggregateType, UUID aggregateId, Map<String, ?> payload, Instant availableAt) {
        jdbc.sql("""
                INSERT INTO outbox_event (id, aggregate_type, aggregate_id, type, payload, available_at)
                VALUES (:id, :at, :aid, :type, CAST(:p AS jsonb), coalesce(:avail, now()))""")
                .param("id", Ids.newId()).param("at", aggregateType).param("aid", aggregateId).param("type", type)
                .param("p", Json.write(payload)).param("avail", Db.ts(availableAt))
                .update();
    }
}
