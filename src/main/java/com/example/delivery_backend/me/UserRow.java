package com.example.delivery_backend.me;

import com.example.delivery_backend.common.Db;
import org.springframework.jdbc.core.RowMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record UserRow(
        UUID id,
        UUID collegeId,
        String firebaseUid,
        String email,
        String phoneE164,
        boolean phoneVerified,
        Instant phoneChangedAt,
        String displayName,
        String photoUrl,
        UUID defaultDropLocationId,
        String status,
        BigDecimal ratingAvg,
        int ratingCount,
        Instant createdAt,
        String gender
) {

    public static final RowMapper<UserRow> MAPPER = (rs, n) -> new UserRow(
            Db.uuid(rs, "id"),
            Db.uuid(rs, "college_id"),
            rs.getString("firebase_uid"),
            rs.getString("email"),
            rs.getString("phone_e164"),
            rs.getBoolean("phone_verified"),
            Db.instant(rs, "phone_changed_at"),
            rs.getString("display_name"),
            rs.getString("photo_url"),
            Db.uuid(rs, "default_drop_location_id"),
            rs.getString("status"),
            rs.getBigDecimal("rating_avg"),
            rs.getInt("rating_count"),
            Db.instant(rs, "created_at"),
            rs.getString("gender"));

    public String firstName() {
        if (displayName == null || displayName.isBlank()) {
            return "Student";
        }
        return displayName.trim().split("\\s+")[0];
    }

    /**
     * The register number is the part of a student's college email before the @. Null for any other address
     * (staff, test and deleted accounts), so a name or placeholder is never passed off as one.
     */
    public String registerNo() {
        if (email == null) {
            return null;
        }
        String local = email.split("@", 2)[0];
        return local.matches("[0-9]+") ? local : null;
    }

    /** "+91 ••••••43 10" style mask: never the full number (PLANS/05 §6). */
    public String maskedPhone() {
        if (phoneE164 == null || phoneE164.length() < 4) {
            return null;
        }
        return "••••••" + phoneE164.substring(phoneE164.length() - 4);
    }
}
