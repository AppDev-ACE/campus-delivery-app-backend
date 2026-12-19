package com.example.delivery_backend.agent;

import com.example.delivery_backend.common.Db;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class AgentRepository {

    private final JdbcClient jdbc;

    public AgentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AgentProfile> find(UUID userId) {
        return jdbc.sql("SELECT * FROM agent_profile WHERE user_id = :u").param("u", userId)
                .query(AgentProfile.MAPPER).optional();
    }

    public void saveLocation(UUID userId, double lat, double lng) {
        // Location is ephemeral. Wake only the current requester, without storing a
        // second location history or sending coordinates over the event stream.
        jdbc.sql("""
                WITH moved AS (
                    UPDATE agent_profile SET lat = :lat, lng = :lng, located_at = now()
                    WHERE user_id = :u RETURNING user_id
                )
                SELECT pg_notify('uniearn_events', json_build_object('kind', 'order.updated',
                       'id', d.id, 'version', d.version, 'requesterId', d.requester_id, 'locationOnly', true)::text)
                FROM delivery_request d JOIN moved m ON m.user_id = d.agent_id
                WHERE d.status IN ('ACCEPTED','AWAITING_TOPUP','PICKED_UP')""")
                .param("lat", lat).param("lng", lng).param("u", userId).query().listOfRows();
    }

    /** The reported position, if it arrived after {@code since} and is under two minutes old. */
    public Optional<Map<String, Object>> recentLocation(UUID userId, Instant since) {
        return jdbc.sql("""
                SELECT lat, lng, extract(epoch FROM now() - located_at)::int AS age FROM agent_profile
                WHERE user_id = :u AND located_at >= :since AND located_at > now() - interval '2 minutes'""")
                .param("u", userId).param("since", Db.ts(since))
                .query((rs, n) -> Map.<String, Object>of("lat", rs.getDouble("lat"), "lng", rs.getDouble("lng"),
                        "ageSeconds", Math.max(0, rs.getInt("age"))))
                .optional();
    }

    /** Every agent API call counts as a heartbeat (PLANS/10: also sent with any agent API call). */
    public void touch(UUID userId) {
        jdbc.sql("UPDATE agent_profile SET last_heartbeat_at = now() WHERE user_id = :u AND is_online")
                .param("u", userId).update();
    }
}
