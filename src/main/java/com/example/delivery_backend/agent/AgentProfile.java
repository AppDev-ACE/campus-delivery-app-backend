package com.example.delivery_backend.agent;

import com.example.delivery_backend.common.Db;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record AgentProfile(
        UUID userId,
        String routeAccountId,
        String routeProductId,
        String kycStatus,
        String bankLast4,
        String ifsc,
        String legalName,
        boolean online,
        Instant onlineSince,
        Instant lastHeartbeatAt,
        UUID nearLocationId,
        Instant suspendedUntil,
        int deliveriesCount,
        BigDecimal ratingAvg,
        int ratingCount
) {
    public static final RowMapper<AgentProfile> MAPPER = (rs, n) -> new AgentProfile(
            Db.uuid(rs, "user_id"), rs.getString("route_account_id"), rs.getString("route_product_id"),
            rs.getString("kyc_status"), rs.getString("bank_last4"), rs.getString("ifsc"), rs.getString("legal_name"),
            rs.getBoolean("is_online"), Db.instant(rs, "online_since"), Db.instant(rs, "last_heartbeat_at"),
            Db.uuid(rs, "near_location_id"), Db.instant(rs, "suspended_until"), rs.getInt("deliveries_count"),
            rs.getBigDecimal("rating_avg"), rs.getInt("rating_count"));

    public boolean suspended(Instant now) {
        return suspendedUntil != null && suspendedUntil.isAfter(now);
    }
}
