package com.example.delivery_backend.admin;

import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.college.Location;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.delivery.AgentFlowService;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.payment.MoneyService;
import com.example.delivery_backend.payment.PaymentRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Admin operations (PLANS/01 FR-M1..M4, PLANS/10 admin). Every change is audit-logged. */
@Service
public class AdminService {

    public record LocationInput(String name, String zone, String type, BigDecimal lat, BigDecimal lng, Boolean isPickup,
                                Boolean isDrop, Boolean active, Integer sortOrder) {
    }

    public record DistanceInput(UUID fromId, UUID toId, int walkingM, String source) {
    }

    private final JdbcClient jdbc;
    private final CampusService campus;
    private final RequestRepository requests;
    private final MoneyService money;
    private final AgentFlowService agentFlow;
    private final Notifier notifier;

    public AdminService(JdbcClient jdbc, CampusService campus, RequestRepository requests, MoneyService money,
                        AgentFlowService agentFlow, Notifier notifier) {
        this.jdbc = jdbc;
        this.campus = campus;
        this.requests = requests;
        this.money = money;
        this.agentFlow = agentFlow;
        this.notifier = notifier;
    }

    // ------------------------------------------------------------------ campus points

    @Transactional
    public Location createLocation(UUID collegeId, UUID adminId, LocationInput in) {
        validateType(in.type());
        UUID id = Ids.newId();
        jdbc.sql("""
                INSERT INTO campus_location (id, college_id, name, zone, type, lat, lng, is_pickup, is_drop, active, sort_order)
                VALUES (:id, :c, :name, :zone, :type, :lat, :lng, :pickup, :drop, :active, :sort)""")
                .param("id", id).param("c", collegeId).param("name", in.name().trim()).param("zone", in.zone().trim())
                .param("type", in.type()).param("lat", in.lat()).param("lng", in.lng())
                .param("pickup", in.isPickup() == null || in.isPickup()).param("drop", in.isDrop() == null || in.isDrop())
                .param("active", in.active() == null || in.active()).param("sort", in.sortOrder() == null ? 0 : in.sortOrder())
                .update();
        audit(adminId, "LOCATION_CREATE", "campus_location", id.toString(), null, in);
        campus.locationsChanged(collegeId);
        return campus.location(id).orElseThrow();
    }

    @Transactional
    public Location updateLocation(UUID collegeId, UUID adminId, UUID id, LocationInput in) {
        Location before = campus.location(id).filter(l -> l.collegeId().equals(collegeId)).orElseThrow(ApiException::notFound);
        if (in.type() != null) {
            validateType(in.type());
        }
        jdbc.sql("""
                UPDATE campus_location SET name = coalesce(:name, name), zone = coalesce(:zone, zone), type = coalesce(:type, type),
                       lat = coalesce(:lat, lat), lng = coalesce(:lng, lng), is_pickup = coalesce(:pickup, is_pickup),
                       is_drop = coalesce(:drop, is_drop), active = coalesce(:active, active),
                       sort_order = coalesce(:sort, sort_order), updated_at = now() WHERE id = :id""")
                .param("name", in.name()).param("zone", in.zone()).param("type", in.type()).param("lat", in.lat())
                .param("lng", in.lng()).param("pickup", in.isPickup()).param("drop", in.isDrop()).param("active", in.active())
                .param("sort", in.sortOrder()).param("id", id).update();
        audit(adminId, "LOCATION_UPDATE", "campus_location", id.toString(), before, in);
        campus.invalidateDistances(collegeId);
        campus.locationsChanged(collegeId);
        return campus.location(id).orElseThrow();
    }

    private static void validateType(String type) {
        if (!List.of("GATE", "CANTEEN", "HOSTEL", "ACADEMIC", "PARCEL_HUB", "SHOP", "OTHER").contains(type)) {
            throw ApiException.validation("type must be GATE, CANTEEN, HOSTEL, ACADEMIC, PARCEL_HUB, SHOP or OTHER");
        }
    }

    // ------------------------------------------------------------------ distances

    public List<Map<String, Object>> distances(UUID collegeId) {
        return jdbc.sql("""
                SELECT d.from_id, f.name AS from_name, d.to_id, t.name AS to_name, d.walking_m, d.source, d.updated_at
                FROM location_distance d JOIN campus_location f ON f.id = d.from_id JOIN campus_location t ON t.id = d.to_id
                WHERE f.college_id = :c ORDER BY f.name, t.name""").param("c", collegeId).query().listOfRows();
    }

    /** Upsert edges. Stored once per unordered pair (from < to), so symmetry holds by construction. */
    @Transactional
    public int upsertDistances(UUID collegeId, UUID adminId, List<DistanceInput> edges) {
        int n = 0;
        for (DistanceInput e : edges) {
            if (e.walkingM() <= 0) {
                throw ApiException.validation("walkingM must be > 0");
            }
            String source = e.source() == null ? "MEASURED" : e.source();
            if (!List.of("ESTIMATE", "MEASURED").contains(source)) {
                throw ApiException.validation("source must be ESTIMATE or MEASURED");
            }
            for (UUID id : List.of(e.fromId(), e.toId())) {
                campus.location(id).filter(l -> l.collegeId().equals(collegeId)).orElseThrow(
                        () -> ApiException.validation("Unknown location " + id));
            }
            if (e.fromId().equals(e.toId())) {
                throw ApiException.validation("fromId and toId must differ");
            }
            UUID[] pair = CampusService.ordered(e.fromId(), e.toId());
            n += upsert(pair[0], pair[1], e.walkingM(), source, adminId);
        }
        audit(adminId, "DISTANCES_UPSERT", "college", collegeId.toString(), null, Map.of("edges", edges.size()));
        campus.invalidateDistances(collegeId);
        return n;
    }

    private int upsert(UUID from, UUID to, int metres, String source, UUID adminId) {
        return jdbc.sql("""
                INSERT INTO location_distance (from_id, to_id, walking_m, source, updated_by) VALUES (:f, :t, :m, :s, :by)
                ON CONFLICT (from_id, to_id) DO UPDATE SET walking_m = :m, source = :s, updated_by = :by, updated_at = now()""")
                .param("f", from).param("t", to).param("m", metres).param("s", source).param("by", adminId).update();
    }

    /** Seed: haversine distance × 1.3 detour factor for every pair that has no value yet (PLANS/04 §2.2 step 2). */
    @Transactional
    public int estimateMissing(UUID collegeId, UUID adminId) {
        List<Location> points = campus.locations(collegeId, true).stream().filter(l -> l.lat() != null && l.lng() != null).toList();
        int n = 0;
        for (int i = 0; i < points.size(); i++) {
            for (int j = i + 1; j < points.size(); j++) {
                Location a = points.get(i);
                Location b = points.get(j);
                if (campus.distance(collegeId, a.id(), b.id()).isPresent()) {
                    continue;
                }
                int metres = (int) Math.max(1, Math.round(haversineM(a, b) * 1.3));
                UUID[] pair = CampusService.ordered(a.id(), b.id());
                n += jdbc.sql("""
                        INSERT INTO location_distance (from_id, to_id, walking_m, source, updated_by)
                        VALUES (:f, :t, :m, 'ESTIMATE', :by) ON CONFLICT DO NOTHING""")
                        .param("f", pair[0]).param("t", pair[1]).param("m", metres).param("by", adminId).update();
            }
        }
        audit(adminId, "DISTANCES_ESTIMATE", "college", collegeId.toString(), null, Map.of("inserted", n));
        campus.invalidateDistances(collegeId);
        return n;
    }

    /**
     * Shortest-path fill (PLANS/04 §2.2 step 4): Floyd–Warshall over the entered (MEASURED/ESTIMATE) edges; writes
     * COMPUTED values for pairs without a direct entry. Unreachable pairs stay missing → ROUTE_NOT_SUPPORTED.
     */
    @Transactional
    public int recomputeShortestPaths(UUID collegeId, UUID adminId) {
        List<Location> points = campus.locations(collegeId, false);
        int n = points.size();
        Map<UUID, Integer> index = new HashMap<>();
        for (int i = 0; i < n; i++) {
            index.put(points.get(i).id(), i);
        }
        long inf = Long.MAX_VALUE / 4;
        long[][] d = new long[n][n];
        boolean[][] direct = new boolean[n][n];
        for (int i = 0; i < n; i++) {
            java.util.Arrays.fill(d[i], inf);
            d[i][i] = 0;
        }
        jdbc.sql("""
                SELECT d.from_id, d.to_id, d.walking_m FROM location_distance d JOIN campus_location f ON f.id = d.from_id
                WHERE f.college_id = :c AND d.source IN ('MEASURED','ESTIMATE')""")
                .param("c", collegeId)
                .query(rs -> {
                    Integer i = index.get(rs.getObject(1, UUID.class));
                    Integer j = index.get(rs.getObject(2, UUID.class));
                    if (i != null && j != null) {
                        d[i][j] = d[j][i] = Math.min(d[i][j], rs.getInt(3));
                        direct[i][j] = direct[j][i] = true;
                    }
                });
        for (int k = 0; k < n; k++) {
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    if (d[i][k] + d[k][j] < d[i][j]) {
                        d[i][j] = d[i][k] + d[k][j];
                    }
                }
            }
        }
        jdbc.sql("""
                DELETE FROM location_distance d USING campus_location f
                WHERE f.id = d.from_id AND f.college_id = :c AND d.source = 'COMPUTED'""").param("c", collegeId).update();
        int written = 0;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (!direct[i][j] && d[i][j] < inf) {
                    UUID[] pair = CampusService.ordered(points.get(i).id(), points.get(j).id());
                    written += upsert(pair[0], pair[1], (int) d[i][j], "COMPUTED", adminId);
                }
            }
        }
        audit(adminId, "DISTANCES_RECOMPUTE", "college", collegeId.toString(), null, Map.of("computed", written));
        campus.invalidateDistances(collegeId);
        return written;
    }

    static double haversineM(Location a, Location b) {
        double r = 6_371_000;
        double lat1 = Math.toRadians(a.lat().doubleValue());
        double lat2 = Math.toRadians(b.lat().doubleValue());
        double dLat = lat2 - lat1;
        double dLng = Math.toRadians(b.lng().doubleValue() - a.lng().doubleValue());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.sqrt(h));
    }

    // ------------------------------------------------------------------ requests & disputes

    public List<Map<String, Object>> requestsByStatus(UUID collegeId, String status) {
        return jdbc.sql("""
                SELECT r.id, r.status, r.category, r.title, r.total_paise, r.requester_id, r.agent_id, r.created_at,
                       r.delivered_at, r.otp_attempts,
                       (SELECT json_agg(json_build_object('category', i.category, 'description', i.description, 'status', i.status,
                               'createdAt', i.created_at)) FROM issue_report i WHERE i.request_id = r.id)::text AS issues
                FROM delivery_request r WHERE r.college_id = :c AND r.status = :s ORDER BY r.updated_at DESC LIMIT 200""")
                .param("c", collegeId).param("s", status).query().listOfRows();
    }

    public Map<String, Object> requestDetail(UUID collegeId, UUID requestId) {
        RequestRow r = requests.find(requestId).filter(x -> x.collegeId().equals(collegeId)).orElseThrow(ApiException::notFound);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("request", Map.of("id", r.id(), "status", r.status(), "category", r.category(), "title", r.title(),
                "totalPaise", r.totalPaise(), "actualBillPaise", r.actualBillPaise() == null ? 0 : r.actualBillPaise(),
                "billPhotoKey", r.billPhotoKey() == null ? "" : r.billPhotoKey(), "requesterId", r.requesterId(),
                "agentId", r.agentId() == null ? "" : r.agentId().toString()));
        v.put("requester", person(r.requesterId()));
        v.put("agent", r.agentId() == null ? null : person(r.agentId()));
        v.put("timeline", jdbc.sql("SELECT from_status, to_status, actor_role, reason, created_at FROM status_event "
                + "WHERE request_id = :r ORDER BY created_at").param("r", requestId).query().listOfRows());
        v.put("attachments", jdbc.sql("SELECT id, object_key, content_type, size_bytes, created_at FROM request_attachment "
                + "WHERE request_id = :r ORDER BY created_at").param("r", requestId).query().listOfRows());
        v.put("chat", jdbc.sql("SELECT sender_id, body, masked, created_at FROM chat_message WHERE request_id = :r ORDER BY id")
                .param("r", requestId).query().listOfRows());
        v.put("issues", jdbc.sql("""
                SELECT id, reporter_id, category, description, status, resolution, created_at, resolved_at,
                       array_to_string(attachment_keys, ',') AS attachment_keys
                FROM issue_report WHERE request_id = :r ORDER BY created_at""").param("r", requestId).query().listOfRows());
        v.put("payments", money.payments(requestId));
        v.put("refunds", jdbc.sql("SELECT id, kind, amount_paise, status, razorpay_refund_id FROM refund WHERE request_id = :r")
                .param("r", requestId).query().listOfRows());
        v.put("transfers", jdbc.sql("SELECT id, kind, amount_paise, status, on_hold, on_hold_until FROM transfer WHERE request_id = :r")
                .param("r", requestId).query().listOfRows());
        return v;
    }

    private Map<String, Object> person(UUID userId) {
        return jdbc.sql("SELECT id, display_name AS name, email, phone_e164 AS phone FROM app_user WHERE id = :u")
                .param("u", userId).query().singleRow();
    }

    /**
     * Resolve a DISPUTED order (FR-M3). AGENT: release held transfers (or settle now if none exist yet) → DELIVERED.
     * REQUESTER: reverse the agent's transfers and refund (refundPaise, default everything left) → REFUNDED.
     */
    @Transactional
    public Map<String, Object> resolve(UUID collegeId, UUID adminId, UUID requestId, String outcome, Long refundPaise, String note) {
        RequestRow r = requests.lock(requestId);
        if (!r.collegeId().equals(collegeId)) {
            throw ApiException.notFound();
        }
        if (!"DISPUTED".equals(r.status())) {
            throw ApiException.invalidState("Only DISPUTED requests can be resolved");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        if ("AGENT".equals(outcome)) {
            int transfers = jdbc.sql("SELECT count(*) FROM transfer WHERE request_id = :r AND status <> 'REVERSED'")
                    .param("r", requestId).query(Integer.class).single();
            jdbc.sql("""
                    UPDATE delivery_request SET status = 'DELIVERED', delivered_at = coalesce(delivered_at, now()),
                           otp_hash = NULL, otp_cipher = NULL, version = version + 1, updated_at = now() WHERE id = :id""")
                    .param("id", requestId).update();
            if (transfers == 0) {
                agentFlow.settle(requests.find(requestId).orElseThrow());
            } else {
                money.holdTransfers(requestId, false);
            }
            requests.event(requestId, "DISPUTED", "DELIVERED", adminId, "ADMIN", note);
            result.put("status", "DELIVERED");
        } else if ("REQUESTER".equals(outcome)) {
            long reversed = money.reverseTransfers(requestId);
            long refunded = 0;
            long wanted = refundPaise == null ? Long.MAX_VALUE : refundPaise;
            for (PaymentRow p : money.payments(requestId)) {
                if (!"CAPTURED".equals(p.status()) || wanted <= 0) {
                    continue;
                }
                long amount = Math.min(wanted, money.remaining(p.id()));
                if (money.planRefund(requestId, p.id(), "DISPUTE", amount, true).isPresent()) {
                    refunded += amount;
                    wanted -= amount;
                }
            }
            jdbc.sql("""
                    UPDATE delivery_request SET status = 'REFUNDED', otp_hash = NULL, otp_cipher = NULL,
                           version = version + 1, updated_at = now() WHERE id = :id""")
                    .param("id", requestId).update();
            requests.event(requestId, "DISPUTED", "REFUNDED", adminId, "ADMIN", note);
            result.put("status", "REFUNDED");
            result.put("reversedPaise", reversed);
            result.put("refundedPaise", refunded);
        } else {
            throw ApiException.validation("outcome must be AGENT or REQUESTER");
        }
        jdbc.sql("""
                UPDATE issue_report SET status = 'RESOLVED', resolution = :res, resolved_by = :a, resolved_at = now()
                WHERE request_id = :r AND status = 'OPEN'""")
                .param("res", outcome + (note == null ? "" : ": " + note)).param("a", adminId).param("r", requestId).update();
        audit(adminId, "DISPUTE_RESOLVE", "delivery_request", requestId.toString(), null, Map.of("outcome", outcome));
        notifier.resolved(requests.find(requestId).orElseThrow(), "AGENT".equals(outcome)
                ? "Resolved in the agent's favour" : "Refund initiated");
        return result;
    }

    /** Problem reports by their own status, whatever state the order is in. Oldest first. */
    public List<Map<String, Object>> issuesByStatus(UUID collegeId, String status) {
        return jdbc.sql("""
                SELECT i.id, i.request_id, r.title, r.status AS request_status, i.reporter_id, u.display_name AS reporter_name,
                       CASE WHEN i.reporter_id = r.requester_id THEN 'REQUESTER' ELSE 'AGENT' END AS reporter_role,
                       i.category, i.description, i.status, i.resolution, i.created_at, i.resolved_at
                FROM issue_report i
                JOIN delivery_request r ON r.id = i.request_id
                JOIN app_user u ON u.id = i.reporter_id
                WHERE r.college_id = :c AND i.status = :s ORDER BY i.created_at LIMIT 200""")
                .param("c", collegeId).param("s", status).query().listOfRows();
    }

    /**
     * Close one report without moving money. Reports on a DISPUTED order are closed by {@link #resolve} instead, so
     * the agent's payment can't be left on hold with nothing open.
     */
    @Transactional
    public Map<String, Object> closeIssue(UUID collegeId, UUID adminId, UUID issueId, String status, String note) {
        UUID requestId = jdbc.sql("SELECT request_id FROM issue_report WHERE id = :i").param("i", issueId)
                .query(UUID.class).optional().orElseThrow(ApiException::notFound);
        RequestRow r = requests.lock(requestId);
        if (!r.collegeId().equals(collegeId)) {
            throw ApiException.notFound();
        }
        if ("DISPUTED".equals(r.status())) {
            throw ApiException.invalidState("This order is disputed; resolve the order instead");
        }
        int closed = jdbc.sql("""
                UPDATE issue_report SET status = :s, resolution = :note, resolved_by = :a, resolved_at = now()
                WHERE id = :i AND status = 'OPEN'""")
                .param("s", status).param("note", note).param("a", adminId).param("i", issueId).update();
        if (closed == 0) {
            throw ApiException.invalidState("This report is already closed");
        }
        audit(adminId, "ISSUE_CLOSE", "issue_report", issueId.toString(), null, Map.of("status", status));
        return Map.of("issueId", issueId, "status", status);
    }

    // ------------------------------------------------------------------ users

    /** Ban (PLANS/03 §4.5): blocks every API call, takes the agent offline, cancels + refunds not-yet-accepted requests. */
    @Transactional
    public Map<String, Object> setBanned(UUID collegeId, UUID adminId, UUID userId, boolean banned, String reason) {
        int n = jdbc.sql("UPDATE app_user SET status = :s, updated_at = now() WHERE id = :id AND college_id = :c")
                .param("s", banned ? "BANNED" : "ACTIVE").param("id", userId).param("c", collegeId).update();
        if (n == 0) {
            throw ApiException.notFound();
        }
        int cancelled = 0;
        if (banned) {
            jdbc.sql("UPDATE agent_profile SET is_online = false WHERE user_id = :u").param("u", userId).update();
            List<UUID> open = jdbc.sql("SELECT id FROM delivery_request WHERE requester_id = :u AND status IN ('PAYMENT_PENDING','OPEN')")
                    .param("u", userId).query(UUID.class).list();
            for (UUID id : open) {
                RequestRow r = requests.lock(id);
                if (!List.of("PAYMENT_PENDING", "OPEN").contains(r.status())) {
                    continue;
                }
                jdbc.sql("""
                        UPDATE delivery_request SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = 'USER_BANNED',
                               cancelled_by = 'ADMIN', version = version + 1, updated_at = now() WHERE id = :id""")
                        .param("id", id).update();
                requests.event(id, r.status(), "CANCELLED", adminId, "ADMIN", "user banned");
                long refunded = money.refundAllRemaining(id, "CANCEL");
                notifier.cancelled(requests.find(id).orElseThrow(), refunded, false);
                cancelled++;
            }
        }
        audit(adminId, banned ? "USER_BAN" : "USER_UNBAN", "app_user", userId.toString(), null,
                Map.of("reason", reason == null ? "" : reason));
        return Map.of("userId", userId, "status", banned ? "BANNED" : "ACTIVE", "cancelledRequests", cancelled);
    }

    public List<Map<String, Object>> searchUsers(UUID collegeId, String q) {
        String like = "%" + (q == null ? "" : q.trim().toLowerCase()) + "%";
        return jdbc.sql("""
                SELECT id, email, display_name, phone_e164, status, rating_avg, rating_count, created_at FROM app_user
                WHERE college_id = :c AND (lower(email) LIKE :q OR lower(coalesce(display_name, '')) LIKE :q
                   OR coalesce(phone_e164, '') LIKE :q)
                ORDER BY created_at DESC LIMIT 50""").param("c", collegeId).param("q", like).query().listOfRows();
    }

    public List<Map<String, Object>> refunds(UUID collegeId) {
        return jdbc.sql("""
                SELECT f.id, f.request_id, f.kind, f.amount_paise, f.status, f.razorpay_refund_id, f.created_at
                FROM refund f JOIN delivery_request r ON r.id = f.request_id
                WHERE r.college_id = :c ORDER BY f.created_at DESC LIMIT 200""").param("c", collegeId).query().listOfRows();
    }

    // ------------------------------------------------------------------ reconciliation (PLANS/06 §7)

    /**
     * Per-request money check for the last {@code days} days. For final orders the platform must keep exactly
     * commission + convenience fee when DELIVERED, and nothing otherwise (cancel fee goes to the agent). The ledger
     * must balance (credits == debits) for every order.
     */
    public Map<String, Object> reconciliation(UUID collegeId, int days) {
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT r.id, r.status, r.commission_paise, r.convenience_fee_paise,
                  coalesce((SELECT sum(amount_paise) FROM payment p WHERE p.request_id = r.id AND p.status = 'CAPTURED'), 0) AS captured,
                  coalesce((SELECT sum(amount_paise) FROM refund f WHERE f.request_id = r.id AND f.status <> 'FAILED'), 0) AS refunded,
                  coalesce((SELECT sum(amount_paise) FROM transfer t WHERE t.request_id = r.id AND t.status NOT IN ('FAILED','REVERSED')), 0) AS transferred,
                  coalesce((SELECT sum(CASE WHEN direction = 'CREDIT' THEN amount_paise ELSE -amount_paise END)
                            FROM ledger_entry l WHERE l.request_id = r.id), 0) AS ledger_net,
                  (SELECT count(*) FROM refund f WHERE f.request_id = r.id AND f.status IN ('PENDING','FAILED')) +
                  (SELECT count(*) FROM transfer t WHERE t.request_id = r.id AND t.status IN ('PENDING','FAILED')) AS stuck
                FROM delivery_request r
                WHERE r.college_id = :c AND r.status IN ('DELIVERED','CANCELLED','EXPIRED','REFUNDED')
                  AND r.updated_at > now() - make_interval(days => :d)""")
                .param("c", collegeId).param("d", days).query().listOfRows();
        List<Map<String, Object>> mismatches = new ArrayList<>();
        long platformRevenue = 0;
        for (Map<String, Object> row : rows) {
            long captured = num(row, "captured");
            long kept = captured - num(row, "refunded") - num(row, "transferred");
            long expected = "DELIVERED".equals(row.get("status")) ? num(row, "commission_paise") + num(row, "convenience_fee_paise") : 0;
            platformRevenue += kept;
            List<String> problems = new ArrayList<>();
            if (kept != expected) {
                problems.add("platform keeps " + kept + " but expected " + expected);
            }
            if (num(row, "ledger_net") != 0) {
                problems.add("ledger does not balance by " + num(row, "ledger_net"));
            }
            if (num(row, "stuck") > 0) {
                problems.add(num(row, "stuck") + " refund/transfer pending or failed");
            }
            if (!problems.isEmpty()) {
                Map<String, Object> m = new LinkedHashMap<>(row);
                m.put("problems", problems);
                mismatches.add(m);
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("days", days);
        report.put("ordersChecked", rows.size());
        report.put("platformRevenuePaise", platformRevenue);
        report.put("mismatches", mismatches);
        return report;
    }

    private static long num(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? 0 : ((Number) v).longValue();
    }

    private void audit(UUID adminId, String action, String targetType, String targetId, Object before, Object after) {
        jdbc.sql("""
                INSERT INTO audit_log (id, actor_id, action, target_type, target_id, before, after)
                VALUES (:id, :a, :action, :tt, :tid, CAST(:b AS jsonb), CAST(:af AS jsonb))""")
                .param("id", Ids.newId()).param("a", adminId).param("action", action).param("tt", targetType)
                .param("tid", targetId).param("b", before == null ? null : Json.write(before))
                .param("af", after == null ? null : Json.write(after)).update();
    }
}
