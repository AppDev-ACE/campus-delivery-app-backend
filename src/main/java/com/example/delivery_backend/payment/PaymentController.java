package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.delivery.RequestService;
import com.example.delivery_backend.security.AuthPrincipal;
import com.example.delivery_backend.security.CachedBodyRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@V1Api
@RestController
public class PaymentController {

    public record VerifyBody(@NotBlank @Size(max = 64) String razorpayOrderId,
                             @NotBlank @Size(max = 64) String razorpayPaymentId,
                             @NotBlank @Size(max = 256) String razorpaySignature) {
    }

    private final PaymentService payments;
    private final WebhookService webhooks;
    private final RequestService requests;
    private final MoneyService money;
    private final JdbcClient jdbc;

    public PaymentController(PaymentService payments, WebhookService webhooks, RequestService requests, MoneyService money,
                             JdbcClient jdbc) {
        this.payments = payments;
        this.webhooks = webhooks;
        this.requests = requests;
        this.money = money;
        this.jdbc = jdbc;
    }

    @PostMapping("/v1/payments/verify")
    public Map<String, Object> verify(AuthPrincipal principal, @Valid @RequestBody VerifyBody body) {
        String status = payments.verify(principal.userId(), body.razorpayOrderId(), body.razorpayPaymentId(),
                body.razorpaySignature());
        return Map.of("status", status);
    }

    /** Payment, refunds and transfers of one request, for the payment progress UI (requester only). */
    @GetMapping("/v1/payments/{requestId}")
    public Map<String, Object> status(AuthPrincipal principal, @PathVariable UUID requestId) {
        var r = requests.visible(requestId, principal.userId());
        if (!principal.userId().equals(r.requesterId())) {
            throw com.example.delivery_backend.common.ApiException.notFound();
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("requestStatus", r.status());
        v.put("payments", money.payments(requestId).stream().map(p -> Map.of(
                "purpose", p.purpose(), "razorpayOrderId", p.razorpayOrderId(), "amountPaise", p.amountPaise(),
                "status", p.status(), "attempts", p.attempts())).toList());
        v.put("refunds", jdbc.sql("""
                SELECT kind, amount_paise AS "amountPaise", status, razorpay_refund_id AS "razorpayRefundId", created_at AS "createdAt"
                FROM refund WHERE request_id = :r ORDER BY created_at""").param("r", requestId).query().listOfRows());
        return v;
    }

    /** Razorpay webhook: no Firebase auth; HMAC over the raw body. Always fast. */
    @PostMapping("/v1/webhooks/razorpay")
    public ResponseEntity<Void> webhook(HttpServletRequest request) throws IOException {
        CachedBodyRequest cached = new CachedBodyRequest(request, 1024 * 1024);
        boolean ok = webhooks.ingest(cached.body(), request.getHeader("X-Razorpay-Signature"),
                request.getHeader("X-Razorpay-Event-Id"));
        return ok ? ResponseEntity.ok().build() : ResponseEntity.badRequest().build();
    }
}
