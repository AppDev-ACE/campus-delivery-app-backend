package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;

/** Every push sent to a person is also listed under the Home bell. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.auth.mode=dev", "app.payments.provider=fake", "app.rate-limits.enabled=false"
})
class NotificationInboxTest {
    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");

    @MockitoBean(name = "taskScheduler") private TaskScheduler scheduler;
    @MockitoBean private PushSender pushes;
    @LocalServerPort private int port;
    @Autowired private JdbcClient jdbc;
    @Autowired private OutboxDispatcher outbox;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void onlyThisTestsEvents() {
        // Other tests leave events behind; they are not what this one checks.
        jdbc.sql("UPDATE outbox_event SET processed_at = now() WHERE processed_at IS NULL").update();
    }

    @Test
    void recordsEachSentPushOnceAndOnlyForItsRecipient() throws Exception {
        UUID requester = user();
        UUID someoneElse = user();
        UUID order = UUID.randomUUID();
        doThrow(new IllegalStateException("FCM down")).doNothing().when(pushes)
                .sendToDevices(any(), any(), any(), any(), any(), any());
        event("PUSH", requester, "Agent assigned", "Ravi is picking up your order", order);

        outbox.dispatchBatch();
        jdbc.sql("UPDATE outbox_event SET available_at = now() WHERE processed_at IS NULL").update();
        outbox.dispatchBatch();
        assertThat(jdbc.sql("SELECT count(*) FROM user_notification WHERE user_id = :u")
                .param("u", requester).query(Integer.class).single()).isEqualTo(1);

        var mine = Json.tree(get(requester).body());
        assertThat(mine.path("unread").asInt()).isEqualTo(1);
        var item = mine.path("items").get(0);
        assertThat(item.path("title").asText()).isEqualTo("Agent assigned");
        assertThat(item.path("body").asText()).isEqualTo("Ravi is picking up your order");
        assertThat(item.path("data").path("role").asText()).isEqualTo("REQUESTER");
        assertThat(item.path("data").path("requestId").asText()).isEqualTo(order.toString());
        assertThat(item.path("read").asBoolean()).isFalse();
        assertThat(Json.tree(get(someoneElse).body()).path("items").size()).isZero();

        assertThat(markRead(requester).statusCode()).isEqualTo(204);
        var after = Json.tree(get(requester).body());
        assertThat(after.path("unread").asInt()).isZero();
        assertThat(after.path("items").get(0).path("read").asBoolean()).isTrue();
    }

    @Test
    void clearsOneOrAllOfOnlyTheCallersNotifications() throws Exception {
        doNothing().when(pushes).sendToDevices(any(), any(), any(), any(), any(), any());
        UUID requester = user();
        UUID someoneElse = user();
        event("PUSH", requester, "Agent assigned", "Ravi is picking up your order", UUID.randomUUID());
        event("PUSH", requester, "Picked up", "On the way", UUID.randomUUID());
        event("PUSH", someoneElse, "Delivered", "Enjoy", UUID.randomUUID());
        outbox.dispatchBatch();
        String first = Json.tree(get(requester).body()).path("items").get(0).path("id").asText();

        assertThat(delete(someoneElse, "/v1/notifications/" + first).statusCode()).isEqualTo(204);
        assertThat(Json.tree(get(requester).body()).path("items").size()).isEqualTo(2);

        assertThat(delete(requester, "/v1/notifications/" + first).statusCode()).isEqualTo(204);
        var left = Json.tree(get(requester).body());
        assertThat(left.path("items").size()).isEqualTo(1);
        assertThat(left.path("unread").asInt()).isEqualTo(1);

        assertThat(delete(requester, "/v1/notifications").statusCode()).isEqualTo(204);
        assertThat(Json.tree(get(requester).body()).path("items").size()).isZero();
        assertThat(Json.tree(get(someoneElse).body()).path("items").size()).isEqualTo(1);
    }

    @Test
    void aRatingReminderThatIsNoLongerNeededIsNotListed() {
        doNothing().when(pushes).sendToDevices(any(), any(), any(), any(), any(), any());
        UUID requester = user();
        // No delivered order with this id, so there is nothing to rate.
        event("RATING_REMINDER", requester, "Rate your delivery", "How did it go?", UUID.randomUUID());
        outbox.dispatchBatch();
        assertThat(jdbc.sql("SELECT count(*) FROM user_notification WHERE user_id = :u")
                .param("u", requester).query(Integer.class).single()).isZero();
    }

    private void event(String type, UUID user, String title, String body, UUID order) {
        Map<String, Object> payload = Map.of("userId", user.toString(), "channel", "order_updates", "title", title,
                "body", body, "collapseKey", "req_" + order,
                "data", Map.of("type", "REQUEST_UPDATE", "requestId", order.toString(), "role", "REQUESTER"));
        jdbc.sql("""
                INSERT INTO outbox_event (id, aggregate_type, aggregate_id, type, payload)
                VALUES (:id, 'request', :r, :type, cast(:p AS jsonb))""")
                .param("id", UUID.randomUUID()).param("r", order).param("type", type)
                .param("p", Json.write(payload)).update();
    }

    private UUID user() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, college_id, firebase_uid, email) VALUES (:i, :c, :uid, :email)")
                .param("i", id).param("c", COLLEGE).param("uid", id.toString()).param("email", id + "@sastra.ac.in").update();
        return id;
    }

    private HttpResponse<String> get(UUID user) throws Exception {
        return client.send(request(user, "/v1/notifications").build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> markRead(UUID user) throws Exception {
        return client.send(request(user, "/v1/notifications/read")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(UUID user, String path) throws Exception {
        return client.send(request(user, path).header("Idempotency-Key", UUID.randomUUID().toString()).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(UUID user, String path) {
        String claims = "{\"uid\":\"%s\",\"email\":\"%s@sastra.ac.in\"}".formatted(user, user);
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer dev." + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(claims.getBytes(StandardCharsets.UTF_8)));
    }
}
