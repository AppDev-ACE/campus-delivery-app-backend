package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.CryptoService;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory stand-in for Razorpay (app.payments.provider=fake), for local development and tests.
 * Signatures use the fixed secrets below, so {@code POST /v1/dev/fake-pay} can "pay" an order.
 * State is lost on restart.
 */
public class FakeGateway implements PaymentGateway {

    public static final String KEY_SECRET = "fake_key_secret";
    public static final String WEBHOOK_SECRET = "fake_webhook_secret";

    private record Order(String id, long amount) {
    }

    private final Map<String, Order> orders = new ConcurrentHashMap<>();
    private final Map<String, GatewayPayment> payments = new ConcurrentHashMap<>();
    private final Map<String, List<GatewayTransfer>> transfers = new ConcurrentHashMap<>();

    @Override
    public String keyId() {
        return "rzp_test_fake";
    }

    @Override
    public String createOrder(long amountPaise, String receipt, Map<String, String> notes) {
        String id = "order_fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        orders.put(id, new Order(id, amountPaise));
        return id;
    }

    /** Simulates a successful checkout: captures the order and returns {paymentId, signature}. */
    public Map<String, String> pay(String orderId) {
        Order order = orders.get(orderId);
        if (order == null) {
            throw new IllegalArgumentException("Unknown fake order (the app restarted?): " + orderId);
        }
        String paymentId = "pay_fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        payments.put(paymentId, new GatewayPayment(paymentId, orderId, "captured", order.amount(), "upi", null));
        return Map.of("razorpayOrderId", orderId, "razorpayPaymentId", paymentId,
                "razorpaySignature", CryptoService.hmacHex(KEY_SECRET, orderId + "|" + paymentId));
    }

    @Override
    public boolean verifyPaymentSignature(String orderId, String paymentId, String signature) {
        return CryptoService.constantTimeEquals(CryptoService.hmacHex(KEY_SECRET, orderId + "|" + paymentId), signature);
    }

    @Override
    public boolean verifyWebhookSignature(byte[] rawBody, String signature) {
        return CryptoService.constantTimeEquals(
                CryptoService.hmacHex(WEBHOOK_SECRET, new String(rawBody, StandardCharsets.UTF_8)), signature);
    }

    @Override
    public GatewayPayment fetchPayment(String paymentId) {
        GatewayPayment p = payments.get(paymentId);
        if (p == null) {
            throw new GatewayException("Unknown payment " + paymentId, null);
        }
        return p;
    }

    @Override
    public List<GatewayPayment> fetchOrderPayments(String orderId) {
        return payments.values().stream().filter(p -> orderId.equals(p.orderId())).toList();
    }

    @Override
    public String createTransfer(String paymentId, String accountId, long amountPaise, boolean onHold,
                                 Long onHoldUntilEpoch, Map<String, String> notes) {
        String id = "trf_fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        transfers.computeIfAbsent(paymentId, k -> new ArrayList<>()).add(new GatewayTransfer(id, Map.copyOf(notes)));
        return id;
    }

    @Override
    public List<GatewayTransfer> fetchPaymentTransfers(String paymentId) {
        return List.copyOf(transfers.getOrDefault(paymentId, List.of()));
    }

    @Override
    public void setTransferHold(String transferId, boolean onHold) {
    }

    @Override
    public void reverseTransfer(String transferId, long amountPaise) {
    }

    @Override
    public String refund(String paymentId, long amountPaise, String receipt, Map<String, String> notes) {
        return "rfnd_fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    @Override
    public LinkedAccount createLinkedAccount(LinkedAccountRequest request) {
        return new LinkedAccount("acc_fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                "acc_prd_fake", "ACTIVATED");
    }

    @Override
    public String fetchLinkedAccountStatus(String accountId, String productId) {
        return "ACTIVATED";
    }
}
