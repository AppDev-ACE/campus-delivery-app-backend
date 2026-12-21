package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.pricing.Category;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** One delivery_request row. */
public record RequestRow(
        UUID id,
        UUID collegeId,
        UUID requesterId,
        UUID agentId,
        String status,
        Category category,
        String title,
        String description,
        int quantity,
        String sizeClass,
        UUID pickupLocationId,
        UUID dropLocationId,
        byte[] dropDetailEncrypted,
        String parcelCourier,
        String parcelNameOnLabel,
        String parcelTrackingLast4,
        Instant deliverBy,
        String notes,
        int distanceM,
        int pricingVersion,
        long deliveryFeePaise,
        long convenienceFeePaise,
        long itemEstimatePaise,
        long itemHoldPaise,
        long commissionPaise,
        long agentSharePaise,
        long cancelFeePaise,
        long totalPaise,
        Long actualBillPaise,
        String billPhotoKey,
        Instant billPhotoDeletedAt,
        long topupPaise,
        boolean topupPaid,
        Instant topupRequestedAt,
        List<UUID> excludedAgentIds,
        int reopenCount,
        byte[] otpHash,
        byte[] otpCipher,
        int otpAttempts,
        Instant openSince,
        Instant acceptedAt,
        Instant pickedUpAt,
        Instant arrivedAt,
        Instant deliveredAt,
        Instant cancelledAt,
        String cancelReason,
        String cancelledBy,
        int version,
        Instant createdAt,
        Instant updatedAt,
        boolean sharePhone,
        byte[] dropPinEncrypted,
        Instant pickupReminderAt,
        Instant pickupDeadlineAt,
        String pickupDelayReason
) {

    public static final Set<String> ACTIVE = Set.of("PAYMENT_PENDING", "OPEN", "ACCEPTED", "AWAITING_TOPUP", "PICKED_UP", "DISPUTED");
    public static final Set<String> FINAL = Set.of("DELIVERED", "CANCELLED", "EXPIRED", "REFUNDED");

    /** {@link #finalAt()} as SQL over delivery_request (alias d): NULL while the request is not final. */
    public static final String FINAL_AT_SQL = """
            CASE d.status WHEN 'DELIVERED' THEN d.delivered_at
                          WHEN 'CANCELLED' THEN COALESCE(d.cancelled_at, d.updated_at)
                          WHEN 'EXPIRED' THEN COALESCE(d.cancelled_at, d.updated_at)
                          WHEN 'REFUNDED' THEN d.updated_at END""";
    public static final Set<String> AGENT_ACTIVE = Set.of("ACCEPTED", "AWAITING_TOPUP", "PICKED_UP");

    public static final RowMapper<RequestRow> MAPPER = (rs, n) -> new RequestRow(
            Db.uuid(rs, "id"),
            Db.uuid(rs, "college_id"),
            Db.uuid(rs, "requester_id"),
            Db.uuid(rs, "agent_id"),
            rs.getString("status"),
            Category.valueOf(rs.getString("category")),
            rs.getString("title"),
            rs.getString("description"),
            rs.getInt("quantity"),
            rs.getString("size_class"),
            Db.uuid(rs, "pickup_location_id"),
            Db.uuid(rs, "drop_location_id"),
            rs.getBytes("drop_detail_encrypted"),
            rs.getString("parcel_courier"),
            rs.getString("parcel_name_on_label"),
            rs.getString("parcel_tracking_last4"),
            Db.instant(rs, "deliver_by"),
            rs.getString("notes"),
            rs.getInt("distance_m"),
            rs.getInt("pricing_version"),
            rs.getLong("delivery_fee_paise"),
            rs.getLong("convenience_fee_paise"),
            rs.getLong("item_estimate_paise"),
            rs.getLong("item_hold_paise"),
            rs.getLong("commission_paise"),
            rs.getLong("agent_share_paise"),
            rs.getLong("cancel_fee_paise"),
            rs.getLong("total_paise"),
            Db.longOrNull(rs, "actual_bill_paise"),
            rs.getString("bill_photo_key"),
            Db.instant(rs, "bill_photo_deleted_at"),
            rs.getLong("topup_paise"),
            rs.getBoolean("topup_paid"),
            Db.instant(rs, "topup_requested_at"),
            Db.uuids(rs, "excluded_agent_ids"),
            rs.getInt("reopen_count"),
            rs.getBytes("otp_hash"),
            rs.getBytes("otp_cipher"),
            rs.getInt("otp_attempts"),
            Db.instant(rs, "open_since"),
            Db.instant(rs, "accepted_at"),
            Db.instant(rs, "picked_up_at"),
            Db.instant(rs, "arrived_at"),
            Db.instant(rs, "delivered_at"),
            Db.instant(rs, "cancelled_at"),
            rs.getString("cancel_reason"),
            rs.getString("cancelled_by"),
            rs.getInt("version"),
            Db.instant(rs, "created_at"),
            Db.instant(rs, "updated_at"),
            rs.getBoolean("share_phone"),
            rs.getBytes("drop_pin_encrypted"),
            Db.instant(rs, "pickup_reminder_at"),
            Db.instant(rs, "pickup_deadline_at"),
            rs.getString("pickup_delay_reason"));

    public boolean isFinal() {
        return FINAL.contains(status);
    }

    /** When the request reached a final state (for the chat read-only window). */
    public Instant finalAt() {
        return switch (status) {
            case "DELIVERED" -> deliveredAt;
            case "CANCELLED", "EXPIRED" -> cancelledAt != null ? cancelledAt : updatedAt;
            case "REFUNDED" -> updatedAt;
            default -> null;
        };
    }
}
