package com.example.delivery_backend.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;

@Configuration
public class PushConfig {

    private static final Logger log = LoggerFactory.getLogger(PushConfig.class);

    @Bean
    PushSender pushSender(@Value("${app.push.service-account-file:}") String file, JdbcClient jdbc, Clock clock) {
        if (file.isBlank()) {
            log.warn("FIREBASE_SERVICE_ACCOUNT_FILE is empty: notifications are logged but no phone receives them.");
            return new LoggingPushSender();
        }
        String json;
        try {
            json = Files.readString(Path.of(file.trim()));
        } catch (IOException e) {
            throw new IllegalStateException("Could not read FIREBASE_SERVICE_ACCOUNT_FILE " + file, e);
        }
        // Short timeouts: the same queue also sends refunds.
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(5));
        return new FcmPushSender(json, RestClient.builder().requestFactory(factory).build(), clock,
                token -> jdbc.sql("DELETE FROM device_token WHERE fcm_token = :t").param("t", token).update(),
                token -> jdbc.sql("DELETE FROM live_activity_token WHERE token = :t").param("t", token).update());
    }
}
