package com.example.delivery_backend.trust;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.payment.MoneyService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Ratings (FR-T4, PLANS/05 §7) and issue reports (FR-T5). */
@Service
public class TrustService {

    public static final Set<String> ISSUE_CATEGORIES =
            Set.of("NOT_DELIVERED", "WRONG_ITEM", "DAMAGED", "OVERCHARGED", "BEHAVIOUR", "PAYMENT");

    private final JdbcClient jdbc;
    private final RequestRepository requests;
    private final MoneyService money;
    private final Notifier notifier;
    private final AppProperties props;
    private final Clock clock;

    public TrustService(JdbcClient jdbc, RequestRepository requests, MoneyService money, Notifier notifier,
                        AppProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.requests = requests;
        this.money = money;
        this.notifier = notifier;
        this.props = props;
        this.clock = clock;
    }

    @Transactional
    public void rate(UUID requestId, UUID raterId, int stars, String review) {
        RequestRow r = requests.find(requestId).orElseThrow(ApiException::notFound);
        UUID ratee;
        if (raterId.equals(r.requesterId())) {
            ratee = r.agentId();
        } else if (raterId.equals(r.agentId())) {
            ratee = r.requesterId();
        } else {
            throw ApiException.notFound();
        }
        if (!"DELIVERED".equals(r.status()) || ratee == null) {
            throw ApiException.invalidState("You can rate only after delivery");
        }
        try {
            jdbc.sql("""
                    INSERT INTO rating (id, request_id, rater_id, ratee_id, stars, review)
                    VALUES (:id, :r, :rater, :ratee, :s, :review)""")
                    .param("id", Ids.newId()).param("r", requestId).param("rater", raterId).param("ratee", ratee)
                    .param("s", stars).param("review", review).update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("ALREADY_RATED", "You already rated this delivery");
        }
        String avg = """
                (SELECT round(avg(stars)::numeric, 2) FROM rating WHERE ratee_id = :u),
                rating_count = (SELECT count(*) FROM rating WHERE ratee_id = :u), updated_at = now() WHERE %s = :u""";
        jdbc.sql("UPDATE app_user SET rating_avg = " + avg.formatted("id")).param("u", ratee).update();
        if (ratee.equals(r.agentId())) {
            jdbc.sql("UPDATE agent_profile SET rating_avg = " + avg.formatted("user_id")).param("u", ratee).update();
            applyAgentRatingRules(ratee, requestId);
        }
    }

    /** Below 3.5 after ≥ 10 deliveries → review; below 3.0 → suspended until reviewed (PLANS/05 §7). */
    private void applyAgentRatingRules(UUID agentId, UUID requestId) {
        Map<String, Object> a = jdbc.sql("SELECT rating_avg, rating_count FROM agent_profile WHERE user_id = :u")
                .param("u", agentId).query().singleRow();
        BigDecimal avg = (BigDecimal) a.get("rating_avg");
        int count = ((Number) a.get("rating_count")).intValue();
        if (avg == null || count < 10) {
            return;
        }
        if (avg.compareTo(new BigDecimal("3.0")) < 0) {
            jdbc.sql("UPDATE agent_profile SET suspended_until = now() + interval '3650 days', is_online = false "
                    + "WHERE user_id = :u").param("u", agentId).update();
            notifier.opsAlert(requestId, "Agent " + agentId + " suspended: rating " + avg + " over " + count);
        } else if (avg.compareTo(new BigDecimal("3.5")) < 0) {
            notifier.opsAlert(requestId, "Agent " + agentId + " needs review: rating " + avg + " over " + count);
        }
    }

    /**
     * Report an issue. Raised by the requester on a DELIVERED order inside the hold window → DISPUTED and the agent's
     * transfer is held indefinitely until an admin resolves it (PLANS/05 §7, PLANS/06 §5).
     */
    @Transactional
    public Map<String, Object> reportIssue(UUID requestId, UUID reporterId, String category, String description,
                                           List<String> attachmentKeys) {
        RequestRow r = requests.lock(requestId);
        if (!reporterId.equals(r.requesterId()) && !reporterId.equals(r.agentId())) {
            throw ApiException.notFound();
        }
        if (!ISSUE_CATEGORIES.contains(category)) {
            throw ApiException.validation("category must be one of " + ISSUE_CATEGORIES);
        }
        UUID id = Ids.newId();
        jdbc.sql("""
                INSERT INTO issue_report (id, request_id, reporter_id, category, description, attachment_keys)
                VALUES (:id, :r, :rep, :c, :d, :keys)""")
                .param("id", id).param("r", requestId).param("rep", reporterId).param("c", category)
                .param("d", description).param("keys", attachmentKeys == null ? new String[0] : attachmentKeys.toArray(String[]::new))
                .update();

        boolean disputed = false;
        boolean insideHold = r.deliveredAt() != null
                && clock.instant().isBefore(r.deliveredAt().plus(props.timers().holdWindow()));
        if (reporterId.equals(r.requesterId()) && "DELIVERED".equals(r.status()) && insideHold) {
            requests.setStatus(r.id(), "DELIVERED", "DISPUTED");
            requests.event(r.id(), "DELIVERED", "DISPUTED", reporterId, "REQUESTER", "issue: " + category);
            money.holdTransfers(r.id(), true);
            disputed = true;
        }
        notifier.opsAlert(r.id(), "Issue " + category + " reported" + (disputed ? " (transfer held)" : ""));
        return Map.of("issueId", id, "requestStatus", disputed ? "DISPUTED" : r.status());
    }

    /** One of the caller's own reports. {@code outcome} is who a settled dispute went to; {@code reply} is the team's note. */
    public record MyIssue(UUID id, UUID requestId, String title, String requestStatus, String role, String category,
                          String description, String status, String outcome, String reply, Instant createdAt,
                          Instant resolvedAt) {
    }

    /** The reports this user raised, newest first, so they can follow them. Never who handled them. */
    public List<MyIssue> myIssues(UUID userId) {
        return jdbc.sql("""
                SELECT i.id, i.request_id, r.title, r.status AS request_status, i.category, i.description, i.status,
                       i.resolution, i.created_at, i.resolved_at,
                       CASE WHEN i.reporter_id = r.requester_id THEN 'REQUESTER' ELSE 'AGENT' END AS role
                FROM issue_report i JOIN delivery_request r ON r.id = i.request_id
                WHERE i.reporter_id = :u ORDER BY i.created_at DESC LIMIT 50""")
                .param("u", userId)
                .query((rs, n) -> {
                    String resolution = rs.getString("resolution");
                    String outcome = settledFor(rs.getString("request_status"), resolution);
                    String reply = outcome == null ? resolution
                            : resolution.length() > outcome.length() ? resolution.substring(outcome.length() + 2) : null;
                    return new MyIssue(Db.uuid(rs, "id"), Db.uuid(rs, "request_id"), rs.getString("title"),
                            rs.getString("request_status"), rs.getString("role"), rs.getString("category"),
                            rs.getString("description"), rs.getString("status"), outcome, reply,
                            Db.instant(rs, "created_at"), Db.instant(rs, "resolved_at"));
                }).list();
    }

    /** Settling a dispute stores "AGENT", "REQUESTER", or either followed by ": note" (AdminService.resolve). */
    private static String settledFor(String requestStatus, String resolution) {
        String outcome = "REFUNDED".equals(requestStatus) ? "REQUESTER" : "DELIVERED".equals(requestStatus) ? "AGENT" : null;
        return outcome != null && resolution != null
                && (resolution.equals(outcome) || resolution.startsWith(outcome + ": ")) ? outcome : null;
    }
}
