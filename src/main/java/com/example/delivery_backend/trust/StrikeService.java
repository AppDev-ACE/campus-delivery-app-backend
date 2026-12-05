package com.example.delivery_backend.trust;

import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.notification.Notifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Strike rules (PLANS/05 §3): 3 agent cancels in 7 days → 24 h agent suspension; 6 in 30 days → manual review.
 */
@Service
public class StrikeService {

    private final JdbcClient jdbc;
    private final Notifier notifier;

    public StrikeService(JdbcClient jdbc, Notifier notifier) {
        this.jdbc = jdbc;
        this.notifier = notifier;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void agentStrike(UUID agentId, UUID requestId, String reason) {
        jdbc.sql("INSERT INTO strike (id, user_id, request_id, reason) VALUES (:id, :u, :r, :reason)")
                .param("id", Ids.newId()).param("u", agentId).param("r", requestId).param("reason", reason).update();
        int week = count(agentId, 7);
        int month = count(agentId, 30);
        if (week >= 3) {
            jdbc.sql("""
                    UPDATE agent_profile SET suspended_until = greatest(coalesce(suspended_until, now()), now() + interval '24 hours'),
                           is_online = false, updated_at = now() WHERE user_id = :u""")
                    .param("u", agentId).update();
        }
        if (month >= 6) {
            notifier.opsAlert(requestId, "Agent " + agentId + " has " + month + " strikes in 30 days: review");
        }
    }

    private int count(UUID userId, int days) {
        return jdbc.sql("SELECT count(*) FROM strike WHERE user_id = :u AND created_at > now() - make_interval(days => :d)")
                .param("u", userId).param("d", days).query(Integer.class).single();
    }
}
