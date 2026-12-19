package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Ids;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class RequestRepository {

    private final JdbcClient jdbc;

    public RequestRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<RequestRow> find(UUID id) {
        return jdbc.sql("SELECT * FROM delivery_request WHERE id = :id").param("id", id).query(RequestRow.MAPPER).optional();
    }

    /** Row lock for the rest of the transaction: serialises every transition on this request. */
    public RequestRow lock(UUID id) {
        return jdbc.sql("SELECT * FROM delivery_request WHERE id = :id FOR UPDATE").param("id", id)
                .query(RequestRow.MAPPER).optional().orElseThrow(ApiException::notFound);
    }

    /** A timer never waits behind a user or a different worker transitioning the same order. */
    public Optional<RequestRow> claim(UUID id) {
        return jdbc.sql("SELECT * FROM delivery_request WHERE id = :id FOR UPDATE SKIP LOCKED")
                .param("id", id).query(RequestRow.MAPPER).optional();
    }

    /** Starts the pickup window on acceptance or when a top-up clears. The caller holds the request lock. */
    public void startPickupWindow(UUID id) {
        jdbc.sql("""
                UPDATE delivery_request SET pickup_reminder_at = now() + interval '5 minutes',
                       pickup_deadline_at = now() + interval '12 minutes', pickup_delay_reason = NULL
                WHERE id = :id""").param("id", id).update();
    }

    /** Append-only timeline (status_event). */
    public void event(UUID requestId, String from, String to, UUID actorId, String actorRole, String reason) {
        jdbc.sql("""
                INSERT INTO status_event (id, request_id, from_status, to_status, actor_id, actor_role, reason)
                VALUES (:id, :r, :f, :t, :a, :role, :reason)""")
                .param("id", Ids.newId()).param("r", requestId).param("f", from).param("t", to)
                .param("a", actorId).param("role", actorRole).param("reason", reason)
                .update();
    }

    /** Sets status (+ bumps version/updated_at) only if the current status is the expected one. */
    public boolean setStatus(UUID id, String expected, String next) {
        return jdbc.sql("""
                UPDATE delivery_request SET status = :next, version = version + 1, updated_at = now()
                WHERE id = :id AND status = :expected""")
                .param("id", id).param("expected", expected).param("next", next).update() == 1;
    }

    /** Wipes the handover OTP once a request can no longer be handed over. */
    public void clearOtp(UUID id) {
        jdbc.sql("UPDATE delivery_request SET otp_hash = NULL, otp_cipher = NULL WHERE id = :id").param("id", id).update();
    }
}
