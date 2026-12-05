package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Json;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thin typed client over the Razorpay REST API (basic auth key_id:key_secret). Timeouts 5 s connect / 15 s read.
 * Endpoints per PLANS/06: Orders, Payments, Transfers (Route), Refunds, Linked Accounts v2.
 */
public class RazorpayGateway implements PaymentGateway {

    private final String keyId;
    private final String keySecret;
    private final String webhookSecret;
    private final RestClient http;

    public RazorpayGateway(String keyId, String keySecret, String webhookSecret) {
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.webhookSecret = webhookSecret;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(15));
        String basic = Base64.getEncoder().encodeToString((keyId + ":" + keySecret).getBytes(StandardCharsets.UTF_8));
        this.http = RestClient.builder()
                .baseUrl("https://api.razorpay.com")
                .requestFactory(factory)
                .defaultHeader("Authorization", "Basic " + basic)
                .build();
    }

    @Override
    public String keyId() {
        return keyId;
    }

    @Override
    public String createOrder(long amountPaise, String receipt, Map<String, String> notes) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountPaise);
        body.put("currency", "INR");
        body.put("receipt", receipt.length() > 40 ? receipt.substring(0, 40) : receipt);
        body.put("notes", notes);
        return post("/v1/orders", body).path("id").asText();
    }

    @Override
    public boolean verifyPaymentSignature(String orderId, String paymentId, String signature) {
        String expected = CryptoService.hmacHex(keySecret, orderId + "|" + paymentId);
        return CryptoService.constantTimeEquals(expected, signature);
    }

    @Override
    public boolean verifyWebhookSignature(byte[] rawBody, String signature) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            return false;
        }
        String expected = java.util.HexFormat.of().formatHex(
                CryptoService.hmac(webhookSecret.getBytes(StandardCharsets.UTF_8), new String(rawBody, StandardCharsets.UTF_8)));
        return CryptoService.constantTimeEquals(expected, signature);
    }

    @Override
    public GatewayPayment fetchPayment(String paymentId) {
        return toPayment(get("/v1/payments/" + paymentId));
    }

    @Override
    public List<GatewayPayment> fetchOrderPayments(String orderId) {
        List<GatewayPayment> list = new ArrayList<>();
        for (JsonNode item : get("/v1/orders/" + orderId + "/payments").path("items")) {
            list.add(toPayment(item));
        }
        return list;
    }

    @Override
    public String createTransfer(String paymentId, String accountId, long amountPaise, boolean onHold,
                                 Long onHoldUntilEpoch, Map<String, String> notes) {
        Map<String, Object> transfer = new LinkedHashMap<>();
        transfer.put("account", accountId);
        transfer.put("amount", amountPaise);
        transfer.put("currency", "INR");
        transfer.put("notes", notes);
        transfer.put("on_hold", onHold);
        if (onHold && onHoldUntilEpoch != null) {
            transfer.put("on_hold_until", onHoldUntilEpoch);
        }
        JsonNode response = post("/v1/payments/" + paymentId + "/transfers", Map.of("transfers", List.of(transfer)));
        JsonNode first = response.path("items").path(0);
        return first.isMissingNode() ? response.path("id").asText() : first.path("id").asText();
    }

    @Override
    public List<GatewayTransfer> fetchPaymentTransfers(String paymentId) {
        List<GatewayTransfer> list = new ArrayList<>();
        for (JsonNode item : get("/v1/payments/" + paymentId + "/transfers").path("items")) {
            Map<String, Object> notes = new HashMap<>();
            item.path("notes").properties().forEach(e -> notes.put(e.getKey(), e.getValue().asText()));
            list.add(new GatewayTransfer(item.path("id").asText(), notes));
        }
        return list;
    }

    @Override
    public void setTransferHold(String transferId, boolean onHold) {
        call(() -> http.patch().uri("/v1/transfers/" + transferId).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("on_hold", onHold)).retrieve().body(String.class));
    }

    @Override
    public void reverseTransfer(String transferId, long amountPaise) {
        post("/v1/transfers/" + transferId + "/reversals", Map.of("amount", amountPaise));
    }

    @Override
    public String refund(String paymentId, long amountPaise, String receipt, Map<String, String> notes) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amountPaise);
        body.put("speed", "normal");
        body.put("receipt", receipt.length() > 40 ? receipt.substring(0, 40) : receipt);
        body.put("notes", notes);
        return post("/v1/payments/" + paymentId + "/refund", body).path("id").asText();
    }

    @Override
    public LinkedAccount createLinkedAccount(LinkedAccountRequest r) {
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("email", r.email());
        account.put("phone", r.phone() == null ? null : r.phone().replace("+91", ""));
        account.put("type", "route");
        account.put("reference_id", r.referenceId().substring(0, Math.min(20, r.referenceId().length())));
        account.put("legal_business_name", r.legalName());
        account.put("business_type", "individual");
        account.put("contact_name", r.legalName());
        account.put("profile", Map.of("category", "others", "subcategory", "others",
                "addresses", Map.of("registered", Map.of("street1", "Campus", "street2", "SASTRA",
                        "city", "Thanjavur", "state", "TAMIL NADU", "postal_code", "613401", "country", "IN"))));
        String accountId = post("/v2/accounts", account).path("id").asText();

        post("/v2/accounts/" + accountId + "/stakeholders",
                Map.of("name", r.legalName(), "email", r.email(), "kyc", Map.of("pan", r.pan())));

        JsonNode product = post("/v2/accounts/" + accountId + "/products",
                Map.of("product_name", "route", "tnc_accepted", true));
        String productId = product.path("id").asText();

        JsonNode updated = call(() -> Json.tree(http.patch().uri("/v2/accounts/" + accountId + "/products/" + productId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Json.write(Map.of(
                        "settlements", Map.of("account_number", r.bankAccountNumber(), "ifsc_code", r.ifsc(),
                                "beneficiary_name", r.legalName()),
                        "tnc_accepted", true)))
                .retrieve().body(String.class)));
        return new LinkedAccount(accountId, productId, mapKyc(updated.path("activation_status").asText("under_review")));
    }

    @Override
    public String fetchLinkedAccountStatus(String accountId, String productId) {
        return mapKyc(get("/v2/accounts/" + accountId + "/products/" + productId).path("activation_status").asText());
    }

    static String mapKyc(String razorpayStatus) {
        return switch (razorpayStatus) {
            case "activated" -> "ACTIVATED";
            case "needs_clarification" -> "NEEDS_CLARIFICATION";
            case "rejected" -> "REJECTED";
            case "suspended" -> "SUSPENDED";
            case "requested", "created" -> "CREATED";
            default -> "UNDER_REVIEW";
        };
    }

    private static GatewayPayment toPayment(JsonNode p) {
        return new GatewayPayment(p.path("id").asText(), p.path("order_id").asText(null), p.path("status").asText(),
                p.path("amount").asLong(), p.path("method").asText(null), p.path("error_code").asText(null));
    }

    private JsonNode get(String path) {
        return call(() -> Json.tree(http.get().uri(path).retrieve().body(String.class)));
    }

    private JsonNode post(String path, Object body) {
        return call(() -> Json.tree(http.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(Json.write(body))
                .retrieve()
                .onStatus(HttpStatusCode::isError, (req, res) -> {
                    throw new GatewayException("Razorpay " + res.getStatusCode().value() + " on " + path + ": "
                            + new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8), null);
                })
                .body(String.class)));
    }

    private static <T> T call(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (GatewayException e) {
            throw e;
        } catch (RestClientException e) {
            throw new GatewayException("Razorpay call failed: " + e.getMessage(), e);
        }
    }
}
