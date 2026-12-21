package com.example.delivery_backend.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/** All app.* settings (see application.properties). */
@ConfigurationProperties("app")
public record AppProperties(
        Auth auth,
        Payments payments,
        Crypto crypto,
        Storage storage,
        String publicBaseUrl,
        String minSupportedVersion,
        Timers timers,
        Limits limits,
        Retention retention,
        Boolean pickupLocationCheckEnabled
) {

    public boolean checksPickupLocation() {
        return pickupLocationCheckEnabled != null ? pickupLocationCheckEnabled : !auth.devMode();
    }

    public record Auth(String mode, String firebaseProjectId, List<String> extraTestDomains, List<String> adminEmails,
                       String adminCollege) {
        public boolean devMode() {
            return "dev".equalsIgnoreCase(mode);
        }
    }

    public record Payments(String provider, Razorpay razorpay) {
        public boolean fake() {
            return "fake".equalsIgnoreCase(provider);
        }
    }

    public record Razorpay(String keyId, String keySecret, String webhookSecret) {
    }

    public record Crypto(String dataKey, String otpPepper) {
    }

    public record Storage(String provider, String localDir, String signingKey, S3 s3) {
    }

    /** Any S3-compatible bucket (Backblaze B2, R2, Garage, AWS); endpoint empty means AWS itself. */
    public record S3(String endpoint, String region, String bucket, String accessKey, String secretKey) {
    }

    public record Timers(Duration paymentTimeout, Duration openExpiry, Duration topupTimeout, Duration holdWindow,
                         Duration presenceTimeout, Duration noShowWait, Duration chatOpenAfterFinal,
                         Duration ratingReminder) {
    }

    /**
     * How long data is kept before the cleanup job deletes it (PLANS/09 §3). Chat photos have their own, shorter
     * window ({@code ChatService.IMAGE_TTL}); these cover the chat rows and the requester's attachments.
     */
    public record Retention(Duration chatMessages, Duration requestAttachments) {
        public Retention {
            chatMessages = chatMessages == null ? Duration.ofDays(180) : chatMessages;
            requestAttachments = requestAttachments == null ? Duration.ofDays(180) : requestAttachments;
        }
    }

    public record Limits(int maxActiveRequests, int maxReopens, int otpMaxAttempts) {
    }
}
