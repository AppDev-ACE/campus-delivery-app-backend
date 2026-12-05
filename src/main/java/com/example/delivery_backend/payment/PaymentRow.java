package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.Db;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.util.UUID;

public record PaymentRow(
        UUID id,
        UUID requestId,
        String purpose,
        String razorpayOrderId,
        String razorpayPaymentId,
        long amountPaise,
        String status,
        String method,
        int attempts,
        String lastErrorCode,
        Instant capturedAt,
        Instant createdAt
) {
    public static final RowMapper<PaymentRow> MAPPER = (rs, n) -> new PaymentRow(
            Db.uuid(rs, "id"), Db.uuid(rs, "request_id"), rs.getString("purpose"), rs.getString("razorpay_order_id"),
            rs.getString("razorpay_payment_id"), rs.getLong("amount_paise"), rs.getString("status"),
            rs.getString("method"), rs.getInt("attempts"), rs.getString("last_error_code"),
            Db.instant(rs, "captured_at"), Db.instant(rs, "created_at"));
}
