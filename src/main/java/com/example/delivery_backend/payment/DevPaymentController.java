package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.V1Api;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Exists only with PAYMENTS_PROVIDER=fake: stands in for the Razorpay checkout sheet so the full flow can be run
 * with curl. Returns what the checkout success callback would give the app.
 */
@V1Api
@RestController
@ConditionalOnProperty(name = "app.payments.provider", havingValue = "fake")
public class DevPaymentController {

    public record FakePayBody(String razorpayOrderId) {
    }

    private final PaymentGateway gateway;

    public DevPaymentController(PaymentGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/v1/dev/fake-pay")
    public Map<String, String> pay(@RequestBody FakePayBody body) {
        if (!(gateway instanceof FakeGateway fake)) {
            throw ApiException.notFound();
        }
        try {
            return fake.pay(body.razorpayOrderId());
        } catch (IllegalArgumentException e) {
            throw ApiException.validation(e.getMessage());
        }
    }
}
