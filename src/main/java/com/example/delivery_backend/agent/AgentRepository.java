package com.example.delivery_backend.agent;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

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

    /** Every agent API call counts as a heartbeat (PLANS/10: also sent with any agent API call). */
    public void touch(UUID userId) {
        jdbc.sql("UPDATE agent_profile SET last_heartbeat_at = now() WHERE user_id = :u AND is_online")
                .param("u", userId).update();
    }
}
