package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Json;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Sends pushes to a user's phones through FCM HTTP v1, for Android and (through APNs) iOS, including the order card:
 * ActivityKit pushes through FCM's {@code apns.live_activity_token} on iOS, and data-only high-priority messages that
 * the Android app turns into its Live Update. Topic broadcasts are still only logged: no app version subscribes to
 * them yet. Never logs tokens.
 */
public class FcmPushSender extends LoggingPushSender {

    private static final Logger log = LoggerFactory.getLogger(FcmPushSender.class);
    private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";

    private enum Outcome { SENT, DEAD_TOKEN, REJECTED, RETRY }

    private final RestClient http;
    private final Clock clock;
    private final Consumer<String> forgetToken;
    private final Consumer<String> forgetActivityToken;
    private final String sendUrl;
    private final String clientEmail;
    private final String tokenUri;
    private final PrivateKey key;

    private String accessToken;
    private Instant accessTokenExpiry = Instant.EPOCH;

    /**
     * @param serviceAccountJson the key file from Firebase console → Project settings → Service accounts
     * @param forgetToken        removes a device token that FCM says no longer exists
     */
    public FcmPushSender(String serviceAccountJson, RestClient http, Clock clock, Consumer<String> forgetToken) {
        this(serviceAccountJson, http, clock, forgetToken, token -> {
        });
    }

    /** @param forgetActivityToken removes an ActivityKit token whose card or phone no longer exists */
    public FcmPushSender(String serviceAccountJson, RestClient http, Clock clock, Consumer<String> forgetToken,
                         Consumer<String> forgetActivityToken) {
        JsonNode account = Json.tree(serviceAccountJson);
        this.http = http;
        this.clock = clock;
        this.forgetToken = forgetToken;
        this.forgetActivityToken = forgetActivityToken;
        this.sendUrl = "https://fcm.googleapis.com/v1/projects/" + field(account, "project_id") + "/messages:send";
        this.clientEmail = field(account, "client_email");
        this.tokenUri = field(account, "token_uri");
        this.key = privateKey(field(account, "private_key"));
    }

    /** Tries every phone, then throws if any should be retried. The collapse key hides a repeat on the others. */
    @Override
    public void sendToDevices(List<Device> devices, String channel, String title, String body, String collapseKey,
                              Map<String, Object> data) {
        int retry = 0;
        for (Device device : devices) {
            switch (send(message(device.token(), channel, title, body, collapseKey, data))) {
                case DEAD_TOKEN -> forgetToken.accept(device.token());
                case RETRY -> retry++;
                default -> {
                }
            }
        }
        if (retry > 0) {
            throw new IllegalStateException("FCM could not take " + retry + " of " + devices.size() + " push(es)");
        }
    }

    private static Map<String, Object> message(String token, String channel, String title, String body,
                                               String collapseKey, Map<String, Object> data) {
        Map<String, String> strings = new LinkedHashMap<>(); // FCM accepts only string values
        data.forEach((k, v) -> strings.put(k, String.valueOf(v)));

        Map<String, Object> android = new LinkedHashMap<>();
        Map<String, Object> androidNotification = new LinkedHashMap<>();
        Map<String, String> apnsHeaders = new LinkedHashMap<>();
        android.put("priority", "HIGH");
        androidNotification.put("channel_id", channel);
        apnsHeaders.put("apns-priority", "10");
        if (collapseKey != null) {
            // Chat tags identify individual messages. FCM ignores collapse_key on notification messages.
            if (!"CHAT".equals(strings.get("type"))) {
                android.put("collapse_key", collapseKey);
            }
            androidNotification.put("tag", collapseKey);
            apnsHeaders.put("apns-collapse-id", collapseKey);
        }
        android.put("notification", androidNotification);

        return Map.of("message", Map.of(
                "token", token,
                "notification", Map.of("title", title, "body", body),
                "data", strings,
                "android", android,
                "apns", Map.of("headers", apnsHeaders, "payload", Map.of("aps", Map.of("sound", "default")))));
    }

    /**
     * ActivityKit through FCM (firebase.google.com/docs/cloud-messaging/customize-messages/live-activity): the
     * message carries the phone's FCM token and, under apns, the ActivityKit token. A start creates the card from the
     * push-to-start token and asks iOS for the new card's own update token (input-push-token).
     */
    @Override
    public void sendIosLiveActivity(LiveActivity activity, List<ActivityToken> tokens, ActivityEvent event) {
        int retry = 0;
        for (ActivityToken token : tokens) {
            if (token.deviceToken() == null || token.deviceToken().isBlank()) {
                continue; // FCM can't route an ActivityKit token without its phone
            }
            switch (send(iosLiveActivity(activity, token, event))) {
                case DEAD_TOKEN -> forgetActivityToken.accept(token.token());
                case RETRY -> retry++;
                default -> {
                }
            }
        }
        if (retry > 0) {
            throw new IllegalStateException("FCM could not take " + retry + " Live Activity push(es)");
        }
    }

    static Map<String, Object> iosLiveActivity(LiveActivity a, ActivityToken token, ActivityEvent event) {
        Map<String, Object> aps = new LinkedHashMap<>();
        aps.put("timestamp", a.ts());
        aps.put("event", event.wire);
        aps.put("content-state", a.contentState());
        aps.put("stale-date", a.ts() + LiveActivity.STALE_AFTER_S);
        if (event == ActivityEvent.START) {
            aps.put("attributes-type", "DeliveryAttributes");
            aps.put("attributes", a.attributes());
            aps.put("input-push-token", 1);
        }
        if (event == ActivityEvent.END) {
            // A delivered card lingers so the requester sees it arrived; a cancelled one goes at once.
            aps.put("dismissal-date", a.stage() >= 4 ? a.ts() + LiveActivity.DELIVERED_DISMISS_AFTER_S : a.ts());
        }
        if (a.alertTitle() != null) {
            // A start must carry an alert. On an update it lights the screen and expands the island, silently:
            // the order push beside it already makes the sound.
            aps.put("alert", Map.of("title", a.alertTitle(), "body", a.alertBody() == null ? "" : a.alertBody()));
        }
        Map<String, Object> apns = new LinkedHashMap<>();
        apns.put("live_activity_token", token.token());
        apns.put("headers", Map.of("apns-priority", "10"));
        apns.put("payload", Map.of("aps", aps));
        return Map.of("message", Map.of("token", token.deviceToken(), "apns", apns));
    }

    /** Data-only so the app's own service draws the card, even when the app is not running (PLANS/07 §5.3). */
    @Override
    public void sendAndroidLiveActivity(LiveActivity activity, List<Device> devices) {
        int retry = 0;
        for (Device device : devices) {
            switch (send(androidLiveActivity(activity, device.token()))) {
                case DEAD_TOKEN -> forgetToken.accept(device.token());
                case RETRY -> retry++;
                default -> {
                }
            }
        }
        if (retry > 0) {
            throw new IllegalStateException("FCM could not take " + retry + " Live Update push(es)");
        }
    }

    static Map<String, Object> androidLiveActivity(LiveActivity a, String token) {
        Map<String, Object> android = new LinkedHashMap<>();
        android.put("priority", "HIGH");
        android.put("collapse_key", "la_" + a.requestId());
        android.put("ttl", "900s"); // an hour-old stage is worse than none; the app catches up when opened
        return Map.of("message", Map.of("token", token, "data", a.androidData(), "android", android));
    }

    private Outcome send(Map<String, Object> message) {
        String bearer = accessToken();
        try {
            return http.post().uri(sendUrl).headers(h -> h.setBearerAuth(bearer))
                    .contentType(MediaType.APPLICATION_JSON).body(Json.write(message))
                    .exchange((req, res) -> outcome(res.getStatusCode(), new String(res.getBody().readAllBytes())));
        } catch (RestClientException e) {
            log.warn("FCM is unreachable: {}", e.getClass().getSimpleName());
            return Outcome.RETRY;
        }
    }

    private Outcome outcome(HttpStatusCode status, String body) {
        if (status.is2xxSuccessful()) {
            return Outcome.SENT;
        }
        if (isDeadToken(body)) {
            return Outcome.DEAD_TOKEN;
        }
        int code = status.value();
        if (code == 401) {
            accessTokenExpiry = Instant.EPOCH; // sign in again on the retry
        }
        log.warn("FCM answered {}", code);
        // A malformed message stays malformed; anything else (auth, quota, outage) can recover.
        return code == 400 ? Outcome.REJECTED : Outcome.RETRY;
    }

    /** UNREGISTERED, or a 400 that blames the token itself. A 400 about the rest of the message must not cost us tokens. */
    private static boolean isDeadToken(String body) {
        JsonNode details;
        try {
            details = Json.tree(body).path("error").path("details");
        } catch (RuntimeException e) {
            return false;
        }
        for (JsonNode detail : details) {
            if ("UNREGISTERED".equals(detail.path("errorCode").asString(""))) {
                return true;
            }
            for (JsonNode violation : detail.path("fieldViolations")) {
                if ("message.token".equals(violation.path("field").asString(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Google's service-account sign-in: a JWT signed with our key, exchanged for a one-hour access token. */
    private synchronized String accessToken() {
        Instant now = clock.instant();
        if (now.isBefore(accessTokenExpiry)) {
            return accessToken;
        }
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder()
                .issuer(clientEmail).audience(tokenUri).claim("scope", SCOPE)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(3600))).build());
        try {
            jwt.sign(new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException("Could not sign the Firebase service account token", e);
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer");
        form.add("assertion", jwt.serialize());
        JsonNode answer = Json.tree(http.post().uri(tokenUri).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(String.class));
        accessToken = field(answer, "access_token");
        accessTokenExpiry = now.plusSeconds(answer.path("expires_in").asLong(3600) - 60);
        return accessToken;
    }

    private static String field(JsonNode node, String name) {
        String value = node.path(name).asString("");
        if (value.isBlank()) {
            throw new IllegalStateException("Firebase service account: \"" + name + "\" is missing");
        }
        return value;
    }

    private static PrivateKey privateKey(String pem) {
        String base64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Firebase service account: \"private_key\" is not valid", e);
        }
    }
}
