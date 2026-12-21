package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.payment.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** The requester hears about every step of their order: accepted, picked up, arrived, delivered. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.auth.mode=dev", "app.payments.provider=fake", "app.rate-limits.enabled=false"
})
class RequesterOrderPushesTest {
    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID NEW_CANOPY = UUID.fromString("01938000-0000-7000-8000-100000000032");
    private static final UUID SOUTHERN_CANOPY = UUID.fromString("01938000-0000-7000-8000-100000000033");

    private record Push(String token, String title, Map<String, Object> data) {
    }

    @MockitoBean(name = "taskScheduler") private TaskScheduler scheduler;
    @MockitoBean private PushSender pushes;
    @LocalServerPort private int port;
    @Autowired private JdbcClient jdbc;
    @Autowired private OutboxDispatcher outbox;
    @Autowired private PaymentService payments;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void onlyThisTestsEvents() {
        jdbc.sql("UPDATE outbox_event SET processed_at = now() WHERE processed_at IS NULL").update();
    }

    @Test
    void notifiesTheRequesterAtEachStepInOrderAndListsEachStep() throws Exception {
        UUID requester = user("Asha", false);
        UUID agent = user("Ravi", true);
        UUID order = order(requester, "OTHER");

        step(agent, order, "/accept", "{}");
        step(agent, order, "/pickup", "{\"lat\":10.72920,\"lng\":79.01960,\"accuracyM\":8}");
        step(agent, order, "/arrived", "{}");
        String otp = Json.tree(call(requester, "/v1/requests/" + order + "/otp", null).body()).path("otp").asText();
        step(agent, order, "/handover", "{\"otp\":\"" + otp + "\"}");
        outbox.dispatchBatch();

        List<Push> toRequester = sent().stream().filter(p -> p.token().equals(requester.toString())).toList();
        assertThat(toRequester).extracting(Push::title).containsExactly(
                "Ravi is picking up your order", "Order picked up", "Ravi has arrived", "Order delivered");
        assertThat(toRequester).extracting(p -> p.data().get("status"))
                .containsExactly("ACCEPTED", "PICKED_UP", "PICKED_UP", "DELIVERED");
        assertThat(toRequester).allSatisfy(p -> {
            assertThat(p.data()).containsEntry("type", "REQUEST_UPDATE").containsEntry("role", "REQUESTER")
                    .containsEntry("requestId", order.toString());
            assertThat(p.data()).containsKey("version");
        });

        var inbox = Json.tree(call(requester, "/v1/notifications", null).body());
        List<String> listed = new ArrayList<>();
        inbox.path("items").forEach(item -> listed.add(item.path("title").asText()));
        assertThat(listed).containsExactly(
                "Order delivered", "Ravi has arrived", "Order picked up", "Ravi is picking up your order");
        assertThat(inbox.path("unread").asInt()).isEqualTo(4);
    }

    @Test
    void sendsOnePickupDelayToTheRequesterEvenIfTheAcceptanceHasALaterTimestamp() throws Exception {
        UUID requester = user("Asha", false);
        UUID agent = user("Ravi", true);
        UUID order = order(requester, "OTHER");
        step(agent, order, "/accept", "{}");
        // Transaction start times can disagree with the order in which mutations acquire the row lock.
        jdbc.sql("""
                UPDATE outbox_event SET created_at = now() + interval '1 minute'
                WHERE aggregate_id = :r AND type = 'PUSH'""").param("r", order).update();
        outbox.dispatchBatch();

        step(agent, order, "/pickup-delay", "{\"reason\":\"PICKUP_NOT_READY\"}");
        step(agent, order, "/pickup-delay", "{\"reason\":\"OTHER\"}");
        outbox.dispatchBatch();

        int version = jdbc.sql("SELECT version FROM delivery_request WHERE id = :r")
                .param("r", order).query(Integer.class).single();
        assertThat(sent()).filteredOn(p -> p.title().equals("Pickup is delayed")).singleElement()
                .satisfies(p -> {
                    assertThat(p.token()).isEqualTo(requester.toString());
                    assertThat(p.data()).containsEntry("type", "REQUEST_UPDATE")
                            .containsEntry("role", "REQUESTER").containsEntry("requestId", order.toString())
                            .containsEntry("status", "ACCEPTED").containsEntry("version", version);
                });
        assertThat(jdbc.sql("SELECT user_id FROM user_notification WHERE data ->> 'requestId' = :r AND title = :t")
                .param("r", order.toString()).param("t", "Pickup is delayed").query(UUID.class).list())
                .containsExactly(requester);
    }

    @Test
    void aRetriedOlderUpdateDoesNotReplaceANewerOneButIsStillListed() {
        UUID requester = user("Asha", false);
        UUID order = UUID.randomUUID();
        doThrow(new IllegalStateException("FCM down")).doNothing().when(pushes).sendToDevices(anyList(), any(),
                eq("Order picked up"), any(), any(), any());
        event(requester, order, "Order picked up", "PICKED_UP", 3, "1 second");
        event(requester, order, "Order delivered", "DELIVERED", 5, "0 seconds");

        outbox.dispatchBatch(); // picked up fails, delivered goes out
        jdbc.sql("UPDATE outbox_event SET available_at = now() WHERE processed_at IS NULL").update();
        outbox.dispatchBatch(); // the retry finds delivered already sent

        verify(pushes, times(1)).sendToDevices(anyList(), any(), eq("Order picked up"), any(), any(), any());
        verify(pushes, times(1)).sendToDevices(anyList(), any(), eq("Order delivered"), any(), any(), any());
        assertThat(jdbc.sql("SELECT processed_at IS NOT NULL FROM outbox_event WHERE aggregate_id = :r ORDER BY created_at")
                .param("r", order).query(Boolean.class).list()).containsExactly(true, true);
        assertThat(jdbc.sql("SELECT title FROM user_notification WHERE user_id = :u ORDER BY created_at DESC")
                .param("u", requester).query(String.class).list()).containsExactly("Order delivered", "Order picked up");
    }

    @Test
    void theOrdersVersionDecidesWhichUpdateIsNewerWhenTransactionsOverlap() {
        UUID requester = user("Asha", false);
        UUID order = UUID.randomUUID();
        // "Arrived" committed second but its transaction started first, so its created_at is older.
        event(requester, order, "Ravi has arrived", "PICKED_UP", 4, "2 seconds");
        event(requester, order, "Order picked up", "PICKED_UP", 3, "1 second");

        outbox.dispatchBatch();

        verify(pushes, times(1)).sendToDevices(anyList(), any(), eq("Ravi has arrived"), any(), any(), any());
        verify(pushes, times(0)).sendToDevices(anyList(), any(), eq("Order picked up"), any(), any(), any());
        assertThat(jdbc.sql("SELECT count(*) FROM user_notification WHERE user_id = :u")
                .param("u", requester).query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void aPaidTopupTellsBothSidesWithoutRestartingTheOrder() throws Exception {
        UUID requester = user("Asha", false);
        UUID agent = user("Ravi", true);
        UUID order = order(requester, "FOOD");
        step(agent, order, "/accept", "{}");
        jdbc.sql("UPDATE delivery_request SET status = 'AWAITING_TOPUP', topup_paise = 2000 WHERE id = :r")
                .param("r", order).update();
        UUID payment = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, request_id, purpose, razorpay_order_id, amount_paise, status)
                VALUES (:id, :r, 'TOPUP', :o, 2000, 'CREATED')""")
                .param("id", payment).param("r", order).param("o", payment.toString()).update();
        payments.markCaptured(payment.toString(), "pay_" + payment, 2000, "upi");
        outbox.dispatchBatch();

        List<Push> all = sent();
        assertThat(all).filteredOn(p -> p.token().equals(requester.toString())).extracting(Push::title)
                .containsExactly("Ravi is picking up your order", "Extra amount paid");
        assertThat(all).filteredOn(p -> p.token().equals(agent.toString())).extracting(Push::title)
                .containsExactly("Bill approved");
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_event WHERE aggregate_id = :r AND type = 'BROADCAST_TAKEN'")
                .param("r", order).query(Integer.class).single()).isEqualTo(1);
    }

    @SuppressWarnings("unchecked")
    private List<Push> sent() {
        ArgumentCaptor<List<PushSender.Device>> devices = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String> titles = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, Object>> data = ArgumentCaptor.forClass(Map.class);
        verify(pushes, atLeast(0)).sendToDevices(devices.capture(), any(), titles.capture(), any(), any(), data.capture());
        List<Push> out = new ArrayList<>();
        for (int i = 0; i < titles.getAllValues().size(); i++) {
            for (PushSender.Device d : devices.getAllValues().get(i)) {
                out.add(new Push(d.token(), titles.getAllValues().get(i), data.getAllValues().get(i)));
            }
        }
        return out;
    }

    private void step(UUID agent, UUID order, String path, String body) throws Exception {
        var response = call(agent, "/v1/requests/" + order + path, body);
        assertThat(response.statusCode()).as(path + " " + response.body()).isEqualTo(200);
    }

    private void event(UUID user, UUID order, String title, String status, int version, String age) {
        Map<String, Object> payload = Map.of("userId", user.toString(), "channel", "order_updates", "title", title,
                "body", "", "collapseKey", "req_" + order,
                "data", Map.of("type", "REQUEST_UPDATE", "requestId", order.toString(), "status", status,
                        "version", version, "role", "REQUESTER"));
        jdbc.sql("""
                INSERT INTO outbox_event (id, aggregate_type, aggregate_id, type, payload, created_at)
                VALUES (:id, 'request', :r, 'PUSH', cast(:p AS jsonb), now() - cast(:age AS interval))""")
                .param("id", UUID.randomUUID()).param("r", order).param("p", Json.write(payload)).param("age", age)
                .update();
    }

    private UUID order(UUID requester, String category) {
        UUID id = UUID.randomUUID();
        // Food carries an item hold, which the total must include.
        long hold = "FOOD".equals(category) ? 10000 : 0;
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, status, category, title, size_class,
                    pickup_location_id, drop_location_id, distance_m, pricing_version, delivery_fee_paise,
                    convenience_fee_paise, commission_paise, agent_share_paise, cancel_fee_paise, total_paise,
                    item_estimate_paise, item_hold_paise, open_since)
                VALUES (:i, :c, :r, 'OPEN', :cat, 'Notebook', 'SMALL', :p, :d,
                    100, 1, 100, 0, 0, 100, 0, :total, :hold, :hold, now())
                """).param("i", id).param("c", COLLEGE).param("r", requester).param("cat", category)
                .param("p", NEW_CANOPY).param("d", SOUTHERN_CANOPY).param("total", 100 + hold).param("hold", hold)
                .update();
        UUID payment = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, request_id, purpose, razorpay_order_id, amount_paise, status)
                VALUES (:id, :r, 'ORDER', :o, :amount, 'CAPTURED')""")
                .param("id", payment).param("r", id).param("o", payment.toString()).param("amount", 100 + hold)
                .update();
        return id;
    }

    private UUID user(String name, boolean agent) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO app_user (id, college_id, firebase_uid, email, display_name)
                VALUES (:i, :c, :uid, :email, :name)""")
                .param("i", id).param("c", COLLEGE).param("uid", id.toString()).param("email", id + "@sastra.ac.in")
                .param("name", name).update();
        jdbc.sql("INSERT INTO device_token (id, user_id, platform, fcm_token) VALUES (:id, :u, 'android', :t)")
                .param("id", UUID.randomUUID()).param("u", id).param("t", id.toString()).update();
        if (agent) {
            jdbc.sql("INSERT INTO agent_profile (user_id, kyc_status, is_online) VALUES (:i, 'ACTIVATED', true)")
                    .param("i", id).update();
        }
        return id;
    }

    private HttpResponse<String> call(UUID user, String path, String body) throws Exception {
        String claims = "{\"uid\":\"%s\",\"email\":\"%s@sastra.ac.in\"}".formatted(user, user);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer dev." + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(claims.getBytes(StandardCharsets.UTF_8)));
        if (body != null) {
            request.header("Idempotency-Key", UUID.randomUUID().toString())
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
