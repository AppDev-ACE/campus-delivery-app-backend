package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.security.DevTokenVerifier;
import com.example.delivery_backend.security.TokenVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.bean.override.convention.TestBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

/** The agent's position is compared with the pickup point when they confirm pickup. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.auth.mode=firebase", "app.payments.provider=fake", "app.rate-limits.enabled=false"
})
class PickupLocationCheckTest {
    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    // New Canopy (10.72909, 79.01956) to Southern Canopy, both seeded in V6.
    private static final UUID NEW_CANOPY = UUID.fromString("01938000-0000-7000-8000-100000000032");
    private static final UUID SOUTHERN_CANOPY = UUID.fromString("01938000-0000-7000-8000-100000000033");
    // About 12 m and about 1.1 km from New Canopy.
    private static final String NEAR = "\"lat\":10.72920,\"lng\":79.01960";
    private static final String FAR = "\"lat\":10.73900,\"lng\":79.01956";

    @MockitoBean(name = "taskScheduler") private TaskScheduler scheduler;
    @MockitoSpyBean private AppProperties props;
    @TestBean(methodName = "testTokenVerifier") private TokenVerifier tokenVerifier;
    @LocalServerPort private int port;
    @Autowired private JdbcClient jdbc;
    @Autowired private RequestRepository requests;
    private final HttpClient client = HttpClient.newHttpClient();

    static TokenVerifier testTokenVerifier() {
        return new DevTokenVerifier();
    }

    @Test
    void firebaseModeDefaultsToIgnoringPickupCoordinatesAndPriorHeartbeats() throws Exception {
        UUID requester = user(false);
        UUID agent = user(true);
        UUID order = accept(requester, agent);
        var view = Json.tree(call(agent, order, "", null).body());
        assertThat(view.path("pickupLocationCheckEnabled").isBoolean()).isTrue();
        assertThat(view.path("pickupLocationCheckEnabled").booleanValue()).isFalse();

        var confirmed = call(agent, order, "/pickup", "{" + FAR + ",\"accuracyM\":12}");
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        assertThat(note(order)).isEqualTo("pickup location check disabled");
        assertThat(jdbc.sql("SELECT located_at IS NULL FROM agent_profile WHERE user_id = :u")
                .param("u", agent).query(Boolean.class).single()).isTrue();

        UUID secondAgent = user(true);
        UUID secondOrder = accept(requester, secondAgent);
        jdbc.sql("UPDATE agent_profile SET lat = 10.739, lng = 79.01956, located_at = now() WHERE user_id = :u")
                .param("u", secondAgent).update();
        assertThat(Json.tree(call(requester, secondOrder, "", null).body()).has("agentLocation")).isFalse();
        assertThat(call(secondAgent, secondOrder, "/pickup", "{}").statusCode()).isEqualTo(200);
    }

    @Test
    void refusesAnAccurateFixFarFromThePickupPoint() throws Exception {
        doReturn(true).when(props).checksPickupLocation();
        UUID agent = user(true);
        UUID order = accept(user(false), agent);
        var refused = call(agent, order, "/pickup", "{" + FAR + ",\"accuracyM\":12}");
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(422);
        assertThat(Json.tree(refused.body()).path("code").asText()).isEqualTo("NOT_AT_PICKUP");
        assertThat(Json.tree(refused.body()).path("detail").asText()).contains("New Canopy");
        assertThat(requests.find(order).orElseThrow().status()).isEqualTo("ACCEPTED");

        var confirmed = call(agent, order, "/pickup", "{" + NEAR + ",\"accuracyM\":12}");
        assertThat(confirmed.statusCode()).as(confirmed.body()).isEqualTo(200);
        assertThat(requests.find(order).orElseThrow().status()).isEqualTo("PICKED_UP");
        assertThat(note(order)).startsWith("at pickup: ");
    }

    @Test
    void refusesAFreshHeartbeatFarAwayWhenThePhoneSendsNoPosition() throws Exception {
        doReturn(true).when(props).checksPickupLocation();
        UUID agent = user(true);
        UUID order = accept(user(false), agent);
        jdbc.sql("UPDATE agent_profile SET lat = 10.739, lng = 79.01956, located_at = now() WHERE user_id = :u")
                .param("u", agent).update();
        assertThat(call(agent, order, "/pickup", "{}").statusCode()).isEqualTo(422);
    }

    @Test
    void aHeartbeatNearbyCanFlagButNeverBlock() throws Exception {
        doReturn(true).when(props).checksPickupLocation();
        UUID agent = user(true);
        UUID order = accept(user(false), agent);
        // About 200 m north: the heartbeat may repeat an old, vague reading from an agent now in the queue.
        jdbc.sql("UPDATE agent_profile SET lat = 10.73089, lng = 79.01956, located_at = now() WHERE user_id = :u")
                .param("u", agent).update();
        assertThat(call(agent, order, "/pickup", "{}").statusCode()).isEqualTo(200);
        assertThat(note(order)).startsWith("location unverified: ").endsWith("last heartbeat)");
    }

    @Test
    void letsPickupThroughButFlagsItWhenGpsCannotTell() throws Exception {
        doReturn(true).when(props).checksPickupLocation();
        UUID agent = user(true);
        UUID noFix = accept(user(false), agent);
        assertThat(call(agent, noFix, "/pickup", "{}").statusCode()).isEqualTo(200);
        assertThat(note(noFix)).isEqualTo("location unverified: no recent position");

        UUID vague = accept(user(false), user(true));
        UUID vagueAgent = requests.find(vague).orElseThrow().agentId();
        assertThat(call(vagueAgent, vague, "/pickup", "{" + FAR + ",\"accuracyM\":2000}").statusCode()).isEqualTo(200);
        assertThat(note(vague)).startsWith("location unverified: ");
    }

    @Test
    void sendsThePickupCoordinatesToTheAgent() throws Exception {
        UUID agent = user(true);
        UUID order = accept(user(false), agent);
        var pickup = Json.tree(call(agent, order, "", null).body()).path("pickup");
        assertThat(pickup.path("lat").asDouble()).isEqualTo(10.72909);
        assertThat(pickup.path("lng").asDouble()).isEqualTo(79.01956);
    }

    private String note(UUID order) {
        return jdbc.sql("SELECT reason FROM status_event WHERE request_id = :r AND to_status = 'PICKED_UP'")
                .param("r", order).query(String.class).single();
    }

    private UUID accept(UUID requester, UUID agent) throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, status, category, title, size_class,
                    pickup_location_id, drop_location_id, distance_m, pricing_version, delivery_fee_paise,
                    convenience_fee_paise, commission_paise, agent_share_paise, cancel_fee_paise, total_paise, open_since)
                VALUES (:i, :c, :r, 'OPEN', 'OTHER', 'Notebook', 'SMALL', :p, :d,
                    100, 1, 100, 0, 0, 100, 0, 100, now())
                """).param("i", id).param("c", COLLEGE).param("r", requester)
                .param("p", NEW_CANOPY).param("d", SOUTHERN_CANOPY).update();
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
}
