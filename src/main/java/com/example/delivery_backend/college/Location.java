package com.example.delivery_backend.college;

import com.example.delivery_backend.common.Db;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record Location(
        UUID id,
        UUID collegeId,
        String name,
        String zone,
        String type,
        BigDecimal lat,
        BigDecimal lng,
        boolean isPickup,
        boolean isDrop,
        boolean active,
        int sortOrder,
        Instant updatedAt
) {
    public static final RowMapper<Location> MAPPER = (rs, n) -> new Location(
            Db.uuid(rs, "id"), Db.uuid(rs, "college_id"), rs.getString("name"), rs.getString("zone"),
            rs.getString("type"), rs.getBigDecimal("lat"), rs.getBigDecimal("lng"), rs.getBoolean("is_pickup"),
            rs.getBoolean("is_drop"), rs.getBoolean("active"), rs.getInt("sort_order"), Db.instant(rs, "updated_at"));
}
