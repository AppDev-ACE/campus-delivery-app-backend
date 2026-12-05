package com.example.delivery_backend.payment;

import java.util.List;
import java.util.Map;

/** The Razorpay operations the app needs (PLANS/06). Implemented by {@link RazorpayGateway} and {@link FakeGateway}. */
public interface PaymentGateway {

    record GatewayPayment(String id, String orderId, String status, long amountPaise, String method, String errorCode) {
        public boolean captured() {
            return "captured".equals(status);
        }
    }

    record GatewayTransfer(String id, Map<String, Object> notes) {
    }

    record LinkedAccountRequest(String referenceId, String email, String phone, String legalName,
                                String pan, String bankAccountNumber, String ifsc) {
    }

    record LinkedAccount(String accountId, String productId, String kycStatus) {
    }

    /** Public key id, sent to the app with every order so it can rotate. */
    String keyId();

    /** POST /v1/orders. Returns the order id. */
    String createOrder(long amountPaise, String receipt, Map<String, String> notes);

    /** HMAC_SHA256(order_id|payment_id, key_secret) == signature, constant time. */
    boolean verifyPaymentSignature(String orderId, String paymentId, String signature);

    /** HMAC_SHA256(raw_body, webhook_secret) == X-Razorpay-Signature, constant time. */
    boolean verifyWebhookSignature(byte[] rawBody, String signature);

    GatewayPayment fetchPayment(String paymentId);

    List<GatewayPayment> fetchOrderPayments(String orderId);

    /** POST /v1/payments/{id}/transfers. Returns the transfer id. */
    String createTransfer(String paymentId, String accountId, long amountPaise, boolean onHold, Long onHoldUntilEpoch,
                          Map<String, String> notes);

    /** GET /v1/payments/{id}/transfers, to match by notes before retrying a timed-out transfer. */
    List<GatewayTransfer> fetchPaymentTransfers(String paymentId);

    /** PATCH /v1/transfers/{id}: hold indefinitely (dispute) or release. */
    void setTransferHold(String transferId, boolean onHold);

    /** POST /v1/transfers/{id}/reversals. */
    void reverseTransfer(String transferId, long amountPaise);

    /** POST /v1/payments/{id}/refund. Returns the refund id. */
    String refund(String paymentId, long amountPaise, String receipt, Map<String, String> notes);

    /** Route linked account onboarding (accounts → stakeholders → products → settlement details). */
    LinkedAccount createLinkedAccount(LinkedAccountRequest request);

    /** Current KYC status of a linked account's Route product (polling fallback for webhooks). */
    String fetchLinkedAccountStatus(String accountId, String productId);

    class GatewayException extends RuntimeException {
        public GatewayException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
