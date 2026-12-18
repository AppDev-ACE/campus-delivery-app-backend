package com.example.delivery_backend.jobs;

import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.payment.PaymentService;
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
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.auth.mode=dev", "app.payments.provider=fake", "app.rate-limits.enabled=false"
})
class PickupTimersTest {
    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");

    // Run timer passes explicitly so a background tick can't consume the test events.
    @MockitoBean(name = "taskScheduler") private TaskScheduler scheduler;
    @LocalServerPort private int port;
    @Autowired private JdbcClient jdbc;
    @Autowired private LifecycleJobs jobs;
    @Autowired private RequestRepository requests;
    @Autowired private PaymentService payments;
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void remindsOnceExtendsOnceReopensAndRotatesAssignment() throws Exception {
        UUID requester = user(false);
        UUID agent = user(true);
        UUID order = accept(requester, agent);
        var accepted = requests.find(order).orElseThrow();
        assertThat(Duration.between(accepted.acceptedAt(), accepted.pickupReminderAt())).isEqualTo(Duration.ofMinutes(5));
        assertThat(Duration.between(accepted.acceptedAt(), accepted.pickupDeadlineAt())).isEqualTo(Duration.ofMinutes(12));
        jobs.pickupTimers();
        assertThat(pushes(order, "Pickup reminder")).isZero();

        jdbc.sql("UPDATE delivery_request SET pickup_reminder_at = now() - interval '1 second' WHERE id = :r")
                .param("r", order).update();
        jobs.pickupTimers();
        jobs.pickupTimers();
        assertThat(pushes(order, "Pickup reminder")).isEqualTo(1);
        assertThat(pushRole(order, "Pickup reminder")).containsExactly("AGENT");
        assertThat(Json.tree(call(agent, order, "", null).body()).path("pickupReminderSent").asBoolean()).isTrue();

        String delay = "{\"reason\":\"PICKUP_NOT_READY\"}";
        assertThat(call(requester, order, "/pickup-delay", delay).statusCode()).isEqualTo(404);
        var extension = call(agent, order, "/pickup-delay", delay);
        assertThat(extension.statusCode()).as(extension.body()).isEqualTo(200);
        assertThat(Instant.parse(Json.tree(extension.body()).path("pickupDeadlineAt").asText()))
                .isEqualTo(accepted.pickupDeadlineAt().plus(Duration.ofMinutes(5)));
        assertThat(call(agent, order, "/pickup-delay", delay).body()).isEqualTo(extension.body());
        assertThat(pushes(order, "Pickup is delayed")).isEqualTo(1);
        assertThat(Json.tree(call(requester, order, "", null).body()).path("pickupDelayed").asBoolean()).isTrue();

        jdbc.sql("UPDATE delivery_request SET pickup_deadline_at = now() + interval '1 minute' WHERE id = :r")
                .param("r", order).update();
        jobs.pickupTimers();
        assertThat(requests.find(order).orElseThrow().status()).isEqualTo("ACCEPTED");
        makeDue(order);
        assertThat(call(agent, order, "/pickup-delay", delay).statusCode()).isEqualTo(409);
        jobs.pickupTimers();
        jobs.pickupTimers();
        var reopened = requests.find(order).orElseThrow();
        assertThat(reopened.status()).isEqualTo("OPEN");
        assertThat(reopened.agentId()).isNull();
        assertThat(reopened.otpHash()).isNull();
        assertThat(reopened.excludedAgentIds()).containsExactly(agent);
        assertThat(reopened.pickupDeadlineAt()).isNull();
        assertThat(pushes(order, "Finding another agent")).isEqualTo(1);
        assertThat(pushRole(order, "Finding another agent")).containsExactly("REQUESTER");
        assertThat(pushRole(order, "Pickup window ended")).containsExactly((String) null);
        assertThat(pushes(order, "Pickup window ended")).isEqualTo(1);
        assertThat(call(agent, order, "", null).statusCode()).isEqualTo(404);
        assertThat(call(agent, order, "/accept", "{}").statusCode()).isEqualTo(409);
        assertThat(jdbc.sql("SELECT end_reason FROM assignment_history WHERE request_id = :r AND agent_id = :a")
                .param("r", order).param("a", agent).query(String.class).single()).isEqualTo("PICKUP_TIMEOUT");

        UUID replacement = user(true);
        assertThat(call(replacement, order, "/accept", "{}").statusCode()).isEqualTo(200);
        var reassigned = requests.find(order).orElseThrow();
        assertThat(reassigned.agentId()).isEqualTo(replacement);
        assertThat(reassigned.pickupDelayReason()).isNull();
        assertThat(reassigned.pickupDeadlineAt()).isAfter(reopened.openSince());
        assertThat(reassigned.otpCipher()).isNotEqualTo(accepted.otpCipher());

        assertThat(call(replacement, order, "/pickup", "{}").statusCode()).isEqualTo(200);
        makeDue(order);
        jobs.pickupTimers();
        assertThat(requests.find(order).orElseThrow().status()).isEqualTo("PICKED_UP");
    }

    @Test
    void expiresReopenedOrderAndRefundsOnceIfNoReplacementAccepts() throws Exception {
        UUID order = accept(user(false), user(true));
        payment(order, "ORDER", "CAPTURED");
        makeDue(order);
        jobs.pickupTimers();
        jdbc.sql("UPDATE delivery_request SET open_since = now() - interval '21 minutes' WHERE id = :r")
                .param("r", order).update();
        jobs.openExpiry();
        jobs.openExpiry();
        assertThat(requests.find(order).orElseThrow().status()).isEqualTo("EXPIRED");
        assertRefund(order, "EXPIRE");
    }

    @Test
    void cancelsWithFullRefundWhenReopenLimitIsReached() throws Exception {
        UUID order = accept(user(false), user(true));
        payment(order, "ORDER", "CAPTURED");
        jdbc.sql("UPDATE delivery_request SET reopen_count = 3 WHERE id = :r").param("r", order).update();
        makeDue(order);
        jobs.pickupTimers();
        var cancelled = requests.find(order).orElseThrow();
        assertThat(cancelled.status()).isEqualTo("CANCELLED");
        assertThat(cancelled.cancelReason()).isEqualTo("PICKUP_TIMEOUT");
        assertRefund(order, "CANCEL");
    }

    @Test
    void pausesForTopupRestartsAfterPaymentAndRoutesAStallToSupport() throws Exception {
        UUID order = accept(user(false), user(true));
        makeDue(order);
        jdbc.sql("UPDATE delivery_request SET status = 'AWAITING_TOPUP' WHERE id = :r").param("r", order).update();
        jobs.pickupTimers();
        assertThat(requests.find(order).orElseThrow().status()).isEqualTo("AWAITING_TOPUP");

        String payment = payment(order, "TOPUP", "CREATED");
        payments.markCaptured(payment, "pay_" + payment, 100, "test");
        jobs.pickupTimers();
        var resumed = requests.find(order).orElseThrow();
        assertThat(resumed.topupPaid()).isTrue();
        assertThat(Duration.between(resumed.pickupReminderAt(), resumed.pickupDeadlineAt())).isEqualTo(Duration.ofMinutes(7));
        assertThat(resumed.status()).isEqualTo("ACCEPTED");

        makeDue(order);
        jobs.pickupTimers();
        assertThat(requests.find(order).orElseThrow().status()).isEqualTo("DISPUTED");
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_event WHERE aggregate_id = :r AND type = 'OPS_ALERT'")
                .param("r", order).query(Integer.class).single()).isEqualTo(1);
    }

    private UUID accept(UUID requester, UUID agent) throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, status, category, title, size_class,
                    pickup_location_id, drop_location_id, distance_m, pricing_version, delivery_fee_paise,
                    convenience_fee_paise, commission_paise, agent_share_paise, cancel_fee_paise, total_paise, open_since)
                VALUES (:i, :c, :r, 'OPEN', 'OTHER', 'Notebook', 'SMALL',
                    (SELECT id FROM campus_location WHERE college_id = :c AND entry_gender IS NULL ORDER BY id LIMIT 1),
                    (SELECT id FROM campus_location WHERE college_id = :c AND entry_gender IS NULL ORDER BY id OFFSET 1 LIMIT 1),
                    100, 1, 100, 0, 0, 100, 0, 100, now())
                """).param("i", id).param("c", COLLEGE).param("r", requester).update();
        var response = call(agent, id, "/accept", "{}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return id;
    }

    private UUID user(boolean agent) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, college_id, firebase_uid, email) VALUES (:i, :c, :uid, :email)")
                .param("i", id).param("c", COLLEGE).param("uid", id.toString()).param("email", id + "@sastra.ac.in").update();
        if (agent) {
            jdbc.sql("INSERT INTO agent_profile (user_id, kyc_status, is_online) VALUES (:i, 'ACTIVATED', true)")
                    .param("i", id).update();
        }
        return id;
    }

    private HttpResponse<String> call(UUID user, UUID order, String path, String body) throws Exception {
        String claims = "{\"uid\":\"%s\",\"email\":\"%s@sastra.ac.in\"}".formatted(user, user);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/requests/" + order + path))
                .header("Authorization", "Bearer dev." + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(claims.getBytes(StandardCharsets.UTF_8)));
        if (body != null) {
            request.header("Idempotency-Key", UUID.randomUUID().toString())
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void makeDue(UUID order) {
        jdbc.sql("UPDATE delivery_request SET pickup_deadline_at = now() - interval '1 second' WHERE id = :r")
                .param("r", order).update();
    }

    private int pushes(UUID order, String title) {
        return jdbc.sql("SELECT count(*) FROM outbox_event WHERE aggregate_id = :r AND payload ->> 'title' = :t")
                .param("r", order).param("t", title).query(Integer.class).single();
    }

    private List<String> pushRole(UUID order, String title) {
        return jdbc.sql("""
                SELECT payload -> 'data' ->> 'role' FROM outbox_event
                WHERE aggregate_id = :r AND payload ->> 'title' = :t
                """).param("r", order).param("t", title).query(String.class).list();
    }

    private String payment(UUID order, String purpose, String status) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, request_id, purpose, razorpay_order_id, amount_paise, status)
                VALUES (:id, :r, :purpose, :order, 100, :status)
                """).param("id", id).param("r", order).param("purpose", purpose).param("order", id.toString())
                .param("status", status).update();
        return id.toString();
    }

    private void assertRefund(UUID order, String kind) {
        assertThat(jdbc.sql("SELECT amount_paise FROM refund WHERE request_id = :r AND kind = :k")
                .param("r", order).param("k", kind).query(Long.class).list()).containsExactly(100L);
    }
}
