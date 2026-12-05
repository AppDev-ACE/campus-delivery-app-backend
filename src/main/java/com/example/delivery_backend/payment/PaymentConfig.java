package com.example.delivery_backend.payment;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.lang.reflect.Proxy;

@Configuration
public class PaymentConfig {

    private static final Logger log = LoggerFactory.getLogger(PaymentConfig.class);

    @Bean
    PaymentGateway paymentGateway(AppProperties props) {
        if (props.payments().fake()) {
            log.warn("PAYMENTS_PROVIDER=fake: payments are simulated in memory. LOCAL USE ONLY.");
            return new FakeGateway();
        }
        AppProperties.Razorpay rzp = props.payments().razorpay();
        if (isBlank(rzp.keyId()) || isBlank(rzp.keySecret())) {
            log.warn("Razorpay keys are not set: payment endpoints will answer 503 PAYMENTS_UNAVAILABLE. "
                    + "Set RAZORPAY_KEY_ID / RAZORPAY_KEY_SECRET / RAZORPAY_WEBHOOK_SECRET, or PAYMENTS_PROVIDER=fake locally.");
            return (PaymentGateway) Proxy.newProxyInstance(PaymentGateway.class.getClassLoader(),
                    new Class<?>[]{PaymentGateway.class}, (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            return method.invoke(this, args);
                        }
                        throw ApiException.unavailable("PAYMENTS_UNAVAILABLE", "Payments are not configured on this server");
                    });
        }
        if (isBlank(rzp.webhookSecret())) {
            log.warn("RAZORPAY_WEBHOOK_SECRET is not set: every webhook will be rejected.");
        }
        return new RazorpayGateway(rzp.keyId(), rzp.keySecret(), rzp.webhookSecret());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
