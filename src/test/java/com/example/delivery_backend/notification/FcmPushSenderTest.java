package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class FcmPushSenderTest {

    private static final String SEND = "https://fcm.googleapis.com/v1/projects/demo/messages:send";
    private static final PushSender.Device PHONE = new PushSender.Device("android", "phone-1");
    private static final PushSender.Device TABLET = new PushSender.Device("ios", "phone-2");

    private final List<String> forgotten = new ArrayList<>();
    private String pem;

    private String account() {
        return Json.write(Map.of("project_id", "demo", "client_email", "push@demo.test",
                "token_uri", "https://oauth2.test/token", "private_key", pem));
    }
    private MockRestServiceServer google;
    private FcmPushSender sender;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(rsa.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        RestClient.Builder http = RestClient.builder();
        google = MockRestServiceServer.bindTo(http).build();
        this.pem = pem;
        sender = new FcmPushSender(account(), http.build(), Clock.systemUTC(), forgotten::add);
        google.expect(ExpectedCount.once(), requestTo("https://oauth2.test/token"))
                .andRespond(withSuccess("{\"access_token\":\"google-token\",\"expires_in\":3599}", MediaType.APPLICATION_JSON));
    }

    private void fcmAnswers(HttpStatus status, String body) {
        google.expect(requestTo(SEND)).andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    private void send(PushSender.Device... devices) {
        sender.sendToDevices(List.of(devices), "order_updates", "Order delivered", "Ravi delivered your order", "req_1",
                Map.of("type", "REQUEST_UPDATE", "version", 3));
    }

    @Test
    void sendsToEachPhoneWithOneSignIn() {
        google.expect(requestTo(SEND)).andExpect(header("Authorization", "Bearer google-token"))
                .andExpect(jsonPath("$.message.token").value("phone-1"))
                .andExpect(jsonPath("$.message.notification.title").value("Order delivered"))
                .andExpect(jsonPath("$.message.data.version").value("3"))
                .andExpect(jsonPath("$.message.android.notification.channel_id").value("order_updates"))
                .andExpect(jsonPath("$.message.apns.headers['apns-collapse-id']").value("req_1"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        fcmAnswers(HttpStatus.OK, "{}");

        send(PHONE, TABLET);
        google.verify();
        assertEquals(List.of(), forgotten);
    }

    @Test
    void chatPushIsAnAlertWithItsOwnNotificationTag() {
        google.expect(requestTo(SEND))
                .andExpect(jsonPath("$.message.notification.title").value("Asha"))
                .andExpect(jsonPath("$.message.data.chatMessageId").value("message-1"))
                .andExpect(jsonPath("$.message.android.notification.channel_id").value("chat"))
                .andExpect(jsonPath("$.message.android.notification.tag").value("chat_message-1"))
                .andExpect(jsonPath("$.message.apns.headers['apns-collapse-id']").value("chat_message-1"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        sender.sendToDevices(List.of(PHONE), "chat", "Asha", "I am here", "chat_message-1",
                Map.of("type", "CHAT", "chatMessageId", "message-1"));
        google.verify();
    }

    @Test
    void forgetsAnUninstalledPhoneAndStillReachesTheOther() {
        fcmAnswers(HttpStatus.NOT_FOUND, "{\"error\":{\"details\":[{\"errorCode\":\"UNREGISTERED\"}]}}");
        fcmAnswers(HttpStatus.OK, "{}");

        send(PHONE, TABLET);
        google.verify();
        assertEquals(List.of("phone-1"), forgotten);
    }

    @Test
    void aBadMessageIsNotRetriedAndCostsNoTokens() {
        fcmAnswers(HttpStatus.BAD_REQUEST, "{\"error\":{\"details\":[{\"errorCode\":\"INVALID_ARGUMENT\"},"
                + "{\"fieldViolations\":[{\"field\":\"message.data\"}]}]}}");

        assertDoesNotThrow(() -> send(PHONE));
        assertEquals(List.of(), forgotten);
    }

    @Test
    void anOutageReachesTheOutboxSoItRetries() {
        fcmAnswers(HttpStatus.SERVICE_UNAVAILABLE, "not json");
        fcmAnswers(HttpStatus.OK, "{}");

        assertThrows(IllegalStateException.class, () -> send(PHONE, TABLET));
        google.verify();
        assertEquals(List.of(), forgotten);
    }

    private static final LiveActivity PICKED_UP = new LiveActivity("req-1", "#A7F3", 3, "On the way", "Ravi",
            "Canteen A", "Hostel II", false, false, 1_764_830_000L, "Order picked up", "Ravi is on the way to Hostel II", 5);

    @Test
    void iosCardUpdateGoesThroughFcmWithBothTokens() {
        google.expect(requestTo(SEND))
                .andExpect(jsonPath("$.message.token").value("asha-iphone"))
                .andExpect(jsonPath("$.message.apns.live_activity_token").value("card-1"))
                .andExpect(jsonPath("$.message.apns.headers['apns-priority']").value("10"))
                .andExpect(jsonPath("$.message.apns.payload.aps.event").value("update"))
                .andExpect(jsonPath("$.message.apns.payload.aps.timestamp").value(1_764_830_000L))
                .andExpect(jsonPath("$.message.apns.payload.aps['stale-date']").value(1_764_833_600L))
                .andExpect(jsonPath("$.message.apns.payload.aps['content-state'].stage").value(3))
                .andExpect(jsonPath("$.message.apns.payload.aps['content-state'].agentFirstName").value("Ravi"))
                .andExpect(jsonPath("$.message.apns.payload.aps['content-state'].updatedAt").value(1_764_830_000L))
                .andExpect(jsonPath("$.message.apns.payload.aps.alert.title").value("Order picked up"))
                .andExpect(jsonPath("$.message.apns.payload.aps.attributes").doesNotExist())
                .andExpect(jsonPath("$.message.notification").doesNotExist())
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        sender.sendIosLiveActivity(PICKED_UP, List.of(new PushSender.ActivityToken("card-1", "asha-iphone")),
                PushSender.ActivityEvent.UPDATE);
        google.verify();
    }

    @Test
    void iosStartCarriesAttributesAndAsksForTheNewCardsToken() {
        google.expect(requestTo(SEND))
                .andExpect(jsonPath("$.message.apns.live_activity_token").value("start-1"))
                .andExpect(jsonPath("$.message.apns.payload.aps.event").value("start"))
                .andExpect(jsonPath("$.message.apns.payload.aps['attributes-type']").value("DeliveryAttributes"))
                .andExpect(jsonPath("$.message.apns.payload.aps.attributes.requestId").value("req-1"))
                .andExpect(jsonPath("$.message.apns.payload.aps.attributes.pickupName").value("Canteen A"))
                .andExpect(jsonPath("$.message.apns.payload.aps['input-push-token']").value(1))
                .andExpect(jsonPath("$.message.apns.payload.aps.alert.title").exists())
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        sender.sendIosLiveActivity(PICKED_UP, List.of(new PushSender.ActivityToken("start-1", "asha-iphone")),
                PushSender.ActivityEvent.START);
        google.verify();
    }

    @Test
    void endingADeliveredCardLetsItLingerButACancelledOneGoesAtOnce() {
        LiveActivity delivered = new LiveActivity("req-1", "#A7F3", 4, "Delivered", "Ravi", "Canteen A", "Hostel II",
                false, true, 1000, null, null, 5);
        LiveActivity cancelled = new LiveActivity("req-1", "#A7F3", 0, "Cancelled", null, "Canteen A", "Hostel II",
                false, true, 1000, null, null, 5);
        google.expect(requestTo(SEND))
                .andExpect(jsonPath("$.message.apns.payload.aps.event").value("end"))
                .andExpect(jsonPath("$.message.apns.payload.aps['dismissal-date']").value(1900))
                .andExpect(jsonPath("$.message.apns.payload.aps.alert").doesNotExist())
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        google.expect(requestTo(SEND))
                .andExpect(jsonPath("$.message.apns.payload.aps['dismissal-date']").value(1000))
                .andExpect(jsonPath("$.message.apns.payload.aps['content-state'].agentFirstName").doesNotExist())
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        List<PushSender.ActivityToken> card = List.of(new PushSender.ActivityToken("card-1", "asha-iphone"));
        sender.sendIosLiveActivity(delivered, card, PushSender.ActivityEvent.END);
        sender.sendIosLiveActivity(cancelled, card, PushSender.ActivityEvent.END);
        google.verify();
    }

    @Test
    void iosCardWithoutItsPhoneIsSkippedAndADeadOneIsForgotten() {
        List<String> deadCards = new ArrayList<>();
        RestClient.Builder http = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
        FcmPushSender cards = new FcmPushSender(account(), http.build(), Clock.systemUTC(), forgotten::add, deadCards::add);
        server.expect(ExpectedCount.once(), requestTo("https://oauth2.test/token"))
                .andRespond(withSuccess("{\"access_token\":\"t\",\"expires_in\":3599}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(SEND)).andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"details\":[{\"errorCode\":\"UNREGISTERED\"}]}}"));

        cards.sendIosLiveActivity(PICKED_UP, List.of(new PushSender.ActivityToken("orphan", null),
                new PushSender.ActivityToken("card-1", "asha-iphone")), PushSender.ActivityEvent.UPDATE);
        server.verify();
        assertEquals(List.of("card-1"), deadCards);
        assertEquals(List.of(), forgotten);
    }

    @Test
    void androidCardIsADataOnlyHighPriorityMessage() {
        google.expect(requestTo(SEND))
                .andExpect(jsonPath("$.message.token").value("phone-1"))
                .andExpect(jsonPath("$.message.notification").doesNotExist())
                .andExpect(jsonPath("$.message.android.priority").value("HIGH"))
                .andExpect(jsonPath("$.message.android.collapse_key").value("la_req-1"))
                .andExpect(jsonPath("$.message.android.notification").doesNotExist())
                .andExpect(jsonPath("$.message.data.type").value("LIVE_ACTIVITY"))
                .andExpect(jsonPath("$.message.data.stage").value("3"))
                .andExpect(jsonPath("$.message.data.start").value("false"))
                .andExpect(jsonPath("$.message.data.ts").value("1764830000"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        sender.sendAndroidLiveActivity(PICKED_UP, List.of(PHONE));
        google.verify();
    }
}
