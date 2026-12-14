package com.example.delivery_backend.agent;

import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.delivery.RequestViews;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.payment.PaymentGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Agent onboarding (Route linked account), presence, feed and earnings (PLANS/06 §4, PLANS/01 FR-G1..G8). */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    public record OnboardingCommand(String legalName, String pan, LocalDate dob, String bankAccount, String ifsc) {
    }

    private final JdbcClient jdbc;
    private final AgentRepository agents;
    private final PaymentGateway gateway;
    private final CampusService campus;
    private final RequestViews views;
    private final Notifier notifier;
    private final AppProperties props;
    private final Clock clock;

    public AgentService(JdbcClient jdbc, AgentRepository agents, PaymentGateway gateway, CampusService campus,
                        RequestViews views, Notifier notifier, AppProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.gateway = gateway;
        this.campus = campus;
        this.views = views;
        this.notifier = notifier;
        this.props = props;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ onboarding

    /**
     * Creates the Razorpay Route linked account. PAN and the bank account number go to Razorpay and are NOT stored:
     * we keep only the last 4 digits + IFSC for display (PLANS/06 §4.4).
     */
    public Map<String, Object> onboard(UserRow user, OnboardingCommand cmd) {
        if (!cmd.pan().matches("[A-Z]{5}[0-9]{4}[A-Z]")) {
            throw ApiException.validation("PAN must look like ABCDE1234F");
        }
        if (!cmd.ifsc().matches("[A-Z]{4}0[A-Z0-9]{6}")) {
            throw ApiException.validation("IFSC must look like SBIN0001234");
        }
        if (!cmd.bankAccount().matches("\\d{9,18}")) {
            throw ApiException.validation("Bank account number must be 9 to 18 digits");
        }
        if (Period.between(cmd.dob(), LocalDate.now(IST)).getYears() < 18) {
            throw ApiException.unprocessable("UNDERAGE", "You need to be 18 or older to deliver and receive payouts");
        }
        AgentProfile existing = agents.find(user.id()).orElse(null);
        if (existing != null && existing.routeAccountId() != null && !"REJECTED".equals(existing.kycStatus())) {
            throw ApiException.conflict("ALREADY_ONBOARDED", "You already have an agent account (" + existing.kycStatus() + ")");
        }
        PaymentGateway.LinkedAccount account = gateway.createLinkedAccount(new PaymentGateway.LinkedAccountRequest(
                user.id().toString().replace("-", ""), user.email(), user.phoneE164(), cmd.legalName().trim(),
                cmd.pan(), cmd.bankAccount(), cmd.ifsc()));
        String last4 = cmd.bankAccount().substring(cmd.bankAccount().length() - 4);
        jdbc.sql("""
                INSERT INTO agent_profile (user_id, route_account_id, route_product_id, kyc_status, bank_last4, ifsc, legal_name)
                VALUES (:u, :acc, :prd, :kyc, :last4, :ifsc, :name)
                ON CONFLICT (user_id) DO UPDATE SET route_account_id = :acc, route_product_id = :prd, kyc_status = :kyc,
                    bank_last4 = :last4, ifsc = :ifsc, legal_name = :name, updated_at = now()""")
                .param("u", user.id()).param("acc", account.accountId()).param("prd", account.productId())
                .param("kyc", account.kycStatus()).param("last4", last4).param("ifsc", cmd.ifsc())
                .param("name", cmd.legalName().trim())
                .update();
        log.info("Agent {} onboarded to Route account {} ({})", user.id(), account.accountId(), account.kycStatus());
        return me(user.id());
    }

    public Map<String, Object> me(UUID userId) {
        AgentProfile a = agents.find(userId).orElse(null);
        Map<String, Object> v = new LinkedHashMap<>();
        if (a == null) {
            v.put("kycStatus", "NOT_STARTED");
            v.put("online", false);
            return v;
        }
        v.put("kycStatus", a.kycStatus());
        v.put("online", a.online());
        v.put("onlineSince", a.onlineSince());
        v.put("nearLocationId", a.nearLocationId());
        v.put("suspendedUntil", a.suspended(clock.instant()) ? a.suspendedUntil() : null);
        v.put("bankLast4", a.bankLast4());
        v.put("ifsc", a.ifsc());
        v.put("legalName", a.legalName());
        v.put("deliveriesCount", a.deliveriesCount());
        v.put("ratingAvg", a.ratingAvg());
        v.put("ratingCount", a.ratingCount());
        v.put("strikes7d", jdbc.sql("SELECT count(*) FROM strike WHERE user_id = :u AND created_at > now() - interval '7 days'")
                .param("u", userId).query(Integer.class).single());
        v.put("strikes30d", jdbc.sql("SELECT count(*) FROM strike WHERE user_id = :u AND created_at > now() - interval '30 days'")
                .param("u", userId).query(Integer.class).single());
        return v;
    }

    /** Called by the KYC webhook and the polling job. */
    public void updateKyc(String routeAccountId, String kycStatus) {
        jdbc.sql("UPDATE agent_profile SET kyc_status = :k, updated_at = now() WHERE route_account_id = :acc AND kyc_status <> :k "
                        + "RETURNING user_id")
                .param("k", kycStatus).param("acc", routeAccountId)
                .query(UUID.class).optional()
                .ifPresent(userId -> notifier.kycChanged(userId, kycStatus));
    }

    public int pollKyc() {
        List<Map<String, Object>> pending = jdbc.sql("""
                SELECT route_account_id, route_product_id FROM agent_profile
                WHERE kyc_status IN ('CREATED','UNDER_REVIEW','NEEDS_CLARIFICATION') AND route_account_id IS NOT NULL
                  AND updated_at < now() - interval '30 minutes' LIMIT 50""").query().listOfRows();
        int changed = 0;
        for (Map<String, Object> row : pending) {
            try {
                String status = gateway.fetchLinkedAccountStatus((String) row.get("route_account_id"), (String) row.get("route_product_id"));
                updateKyc((String) row.get("route_account_id"), status);
                jdbc.sql("UPDATE agent_profile SET updated_at = now() WHERE route_account_id = :a")
                        .param("a", row.get("route_account_id")).update();
                changed++;
            } catch (RuntimeException e) {
                log.warn("KYC poll failed for {}: {}", row.get("route_account_id"), e.getMessage());
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------ presence (FR-G2)

    public Map<String, Object> goOnline(UserRow user, UUID nearLocationId) {
        AgentProfile a = agents.find(user.id())
                .orElseThrow(() -> ApiException.forbidden("KYC_REQUIRED", "Finish agent onboarding first"));
        if (!"ACTIVATED".equals(a.kycStatus())) {
            throw ApiException.forbidden("KYC_REQUIRED", "Your agent account isn't activated yet");
        }
        if (a.suspended(clock.instant())) {
            throw ApiException.forbidden("AGENT_SUSPENDED", "Agent mode is paused until " + a.suspendedUntil());
        }
        if (nearLocationId != null) {
            campus.requireUsable(user.collegeId(), nearLocationId, true);
        }
        jdbc.sql("""
                UPDATE agent_profile SET is_online = true, online_since = CASE WHEN is_online THEN online_since ELSE now() END,
                       last_heartbeat_at = now(), near_location_id = coalesce(:near, near_location_id), updated_at = now()
                WHERE user_id = :u""")
                .param("near", nearLocationId).param("u", user.id()).update();
        return me(user.id());
    }

    public Map<String, Object> goOffline(UUID userId) {
        jdbc.sql("UPDATE agent_profile SET is_online = false, online_since = NULL, updated_at = now() WHERE user_id = :u")
                .param("u", userId).update();
        return me(userId);
    }

    public void heartbeat(UUID userId, Double lat, Double lng) {
        agents.touch(userId);
        if (lat != null && lng != null) {
            agents.saveLocation(userId, lat, lng);
        }
    }

    /** No heartbeat for 15 minutes, or online for 2 hours without a delivery → offline (FR-G2). */
    public int expirePresence() {
        return jdbc.sql("""
                UPDATE agent_profile a SET is_online = false, online_since = NULL, updated_at = now()
                WHERE is_online AND (last_heartbeat_at < now() - make_interval(secs => :timeout)
                   OR (online_since < now() - interval '2 hours' AND NOT EXISTS (
                        SELECT 1 FROM delivery_request r WHERE r.agent_id = a.user_id
                          AND (r.accepted_at > now() - interval '2 hours' OR r.status IN ('ACCEPTED','AWAITING_TOPUP','PICKED_UP')))))""")
                .param("timeout", props.timers().presenceTimeout().toSeconds()).update();
    }

    // ------------------------------------------------------------------ recent earnings banner

    /** The latest completed deliveries. Names are masked here, so full names never leave the server. */
    public Map<String, Object> recentDeliveries(UUID collegeId) {
        List<Map<String, Object>> items = jdbc.sql("""
                SELECT u.display_name, r.agent_share_paise, r.delivered_at
                FROM delivery_request r JOIN app_user u ON u.id = r.agent_id
                WHERE r.college_id = :c AND r.status = 'DELIVERED' AND u.status <> 'DELETED'
                  AND r.delivered_at > now() - interval '7 days'
                ORDER BY r.delivered_at DESC LIMIT 10""")
                .param("c", collegeId)
                .query((rs, n) -> Map.<String, Object>of(
                        "name", maskName(rs.getString("display_name")),
                        "earnedPaise", rs.getLong("agent_share_paise"),
                        "deliveredAt", rs.getTimestamp("delivered_at").toInstant().toString()))
                .list();
        return Map.of("items", items);
    }

    /** First name with every second letter hidden: Calvin becomes C*l*i*. */
    static String maskName(String displayName) {
        String first = displayName == null || displayName.isBlank() ? "Student" : displayName.trim().split("\\s+")[0];
        StringBuilder masked = new StringBuilder(first);
        for (int i = 1; i < masked.length(); i += 2) {
            masked.setCharAt(i, '*');
        }
        return masked.toString();
    }

    // ------------------------------------------------------------------ feed (FR-G3)

    public Map<String, Object> feed(UserRow agent, String cursor, int limit) {
        AgentProfile a = agents.find(agent.id())
                .orElseThrow(() -> ApiException.forbidden("KYC_REQUIRED", "Finish agent onboarding first"));
        agents.touch(agent.id());
        List<RequestRow> open = jdbc.sql("""
                SELECT * FROM delivery_request
                WHERE college_id = :c AND status = 'OPEN' AND requester_id <> :me AND NOT (:me = ANY(excluded_agent_ids))
                  AND NOT EXISTS (SELECT 1 FROM campus_location l
                                  WHERE l.id IN (pickup_location_id, drop_location_id)
                                    AND l.entry_gender IS DISTINCT FROM NULL
                                    AND l.entry_gender IS DISTINCT FROM :gender::text)
                ORDER BY open_since LIMIT 500""")
                .param("c", agent.collegeId()).param("me", agent.id()).param("gender", agent.gender()).query(RequestRow.MAPPER).list();
        UUID near = a.nearLocationId();
        List<RequestRow> sorted = new ArrayList<>(open);
        if (near != null) {
            sorted.sort(Comparator.comparingInt((RequestRow r) -> near.equals(r.pickupLocationId()) ? 0
                            : campus.distance(agent.collegeId(), near, r.pickupLocationId()).orElse(Integer.MAX_VALUE))
                    .thenComparing(RequestRow::openSince));
        }
        int offset = decodeCursor(cursor);
        int size = Math.max(1, Math.min(limit, 50));
        Instant now = clock.instant();
        List<Map<String, Object>> items = sorted.stream().skip(offset).limit(size).map(r -> views.feedCard(r, now)).toList();
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("items", items);
        page.put("nextCursor", offset + size < sorted.size() ? encodeCursor(offset + size) : null);
        return page;
    }

    private static String encodeCursor(int offset) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(("o:" + offset).getBytes(StandardCharsets.UTF_8));
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            String s = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            return Math.max(0, Integer.parseInt(s.substring(2)));
        } catch (RuntimeException e) {
            throw ApiException.validation("Invalid cursor");
        }
    }

    // ------------------------------------------------------------------ earnings (FR-G8)

    public Map<String, Object> earnings(UUID agentId, String period) {
        Instant from = switch (period == null ? "all" : period) {
            case "today" -> LocalDate.now(IST).atStartOfDay(IST).toInstant();
            case "week" -> LocalDate.now(IST).minusDays(6).atStartOfDay(IST).toInstant();
            case "month" -> LocalDate.now(IST).minusDays(29).atStartOfDay(IST).toInstant();
            default -> Instant.EPOCH;
        };
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT t.request_id, t.kind, t.amount_paise, t.status, t.on_hold, t.on_hold_until, t.settlement_status,
                       t.created_at, r.title, r.category
                FROM transfer t JOIN delivery_request r ON r.id = t.request_id
                WHERE t.agent_id = :a AND t.created_at >= :from AND t.status <> 'REVERSED'
                ORDER BY t.created_at DESC LIMIT 200""")
                .param("a", agentId).param("from", com.example.delivery_backend.common.Db.ts(from))
                .query().listOfRows();
        long total = 0;
        long onHold = 0;
        long settled = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        Instant now = clock.instant();
        for (Map<String, Object> row : rows) {
            long amount = ((Number) row.get("amount_paise")).longValue();
            total += amount;
            Object until = row.get("on_hold_until");
            boolean held = Boolean.TRUE.equals(row.get("on_hold"))
                    && (until == null || ((java.sql.Timestamp) until).toInstant().isAfter(now));
            if ("SETTLED".equals(row.get("settlement_status"))) {
                settled += amount;
            } else if (held) {
                onHold += amount;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("requestId", row.get("request_id"));
            item.put("title", row.get("title"));
            item.put("category", row.get("category"));
            item.put("kind", row.get("kind"));
            item.put("amountPaise", amount);
            item.put("transferStatus", row.get("status"));
            item.put("settlement", "SETTLED".equals(row.get("settlement_status")) ? "settled" : held ? "on_hold" : "pending_settlement");
            item.put("createdAt", ((java.sql.Timestamp) row.get("created_at")).toInstant());
            items.add(item);
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("period", period == null ? "all" : period);
        v.put("totalPaise", total);
        v.put("onHoldPaise", onHold);
        v.put("settledPaise", settled);
        v.put("deliveries", rows.stream().filter(r -> "DELIVERY_PAYOUT".equals(r.get("kind"))).count());
        v.put("items", items);
        return v;
    }

    static long daysBetween(Instant a, Instant b) {
        return ChronoUnit.DAYS.between(a, b);
    }
}
