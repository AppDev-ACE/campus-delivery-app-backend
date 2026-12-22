package com.example.delivery_backend.delivery;

import com.example.delivery_backend.admin.AdminService;
import com.example.delivery_backend.common.Json;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.notification.OutboxDispatcher;
import com.example.delivery_backend.notification.PushSender;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.time.Instant;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.auth.mode=dev", "app.payments.provider=fake", "app.jobs.enabled=false",
        "app.pickup-location-check-enabled=true",
        "app.storage.provider=local", "app.storage.local-dir=${java.io.tmpdir}/foreground-reads"})
class ForegroundReadsTest {
    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID PICKUP = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID DROP = UUID.fromString("01938000-0000-7000-8000-100000000000");
    private static final byte[] JPEG = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 1, 2, 3};

    @Autowired private JdbcClient jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private LockProvider lockProvider;
    @Autowired private RequestRepository requests;
    @Autowired private AdminService admin;
    @Autowired private OutboxDispatcher dispatcher;
    @Autowired private RequestAttachmentService attachments;
    @Autowired private UserRepository users;
    @MockitoBean private PushSender pushes;
    @LocalServerPort private int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void orderValidatorsArePrivateAndCoverChangesOutsideTheStatus() throws Exception {
        UUID requester = student();
        UUID agent = student();
        UUID id = delivery(requester, agent);
        String path = "/v1/requests/" + id;
        String list = "/v1/requests?role=agent&status=active";
        var order = get(requester, path, null);
        assertThat(order.statusCode()).isEqualTo(200);
        assertThat(order.headers().firstValue("Cache-Control").orElseThrow()).contains("private", "no-cache");
        String baseline = tag(order);
        assertThat(baseline).contains("order-v0-");
        unchanged(requester, path, baseline);
        unchanged(requester, path, "\"old\", " + baseline);
        assertThat(get(student(), path, baseline).statusCode()).isEqualTo(404);
        assertThat(get(agent, path, baseline).statusCode()).isEqualTo(200);
        String jobs = tag(get(agent, list, null));
        unchanged(agent, list, jobs);

        attachments.add(id, users.byId(requester).orElseThrow(), "bill", JPEG);
        var withPhoto = get(requester, path, baseline);
        assertThat(withPhoto.statusCode()).isEqualTo(200);
        assertThat(Json.tree(withPhoto.body()).path("attachments").size()).isEqualTo(1);
        assertThat(get(agent, list, jobs).statusCode()).isEqualTo(200);
        String photos = tag(withPhoto);
        jdbc.sql("UPDATE app_user SET display_name = 'New name' WHERE id = :a").param("a", agent).update();
        var renamed = get(requester, path, photos);
        assertThat(renamed.body()).contains("New");
        jdbc.sql("INSERT INTO agent_profile (user_id, lat, lng, located_at) VALUES (:a, 10.7, 79.01, now())")
                .param("a", agent).update();
        var moved = get(requester, path, tag(renamed));
        assertThat(moved.body()).contains("agentLocation");
        jdbc.sql("UPDATE agent_profile SET located_at = now() - interval '3 minutes' WHERE user_id = :a")
                .param("a", agent).update();
        assertThat(get(requester, path, tag(moved)).body()).doesNotContain("agentLocation").isNotEmpty();
        jdbc.sql("UPDATE delivery_request SET agent_id = null, status = 'OPEN', version = version + 1 WHERE id = :id")
                .param("id", id).update();
        assertThat(get(agent, path, "*").statusCode()).isEqualTo(404);
        assertThat(get(agent, list, jobs).body()).isEqualTo("{\"items\":[]}");
    }

    @Test
    void deliveredFareUsesCapturedPaymentsAndRefundsInTheRequesterDetail() throws Exception {
        UUID requester = student();
        UUID agent = student();
        UUID id = delivery(requester, agent);
        String path = "/v1/requests/" + id;
        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() WHERE id = :id")
                .param("id", id).update();
        var legacy = get(requester, path, null);
        assertThat(Json.tree(legacy.body()).has("paymentSummary")).isFalse();

        UUID payment = farePayment(id, "ORDER", 13000, "CAPTURED");
        farePayment(id, "TOPUP", 2000, "CAPTURED");
        farePayment(id, "TOPUP", 5000, "FAILED");
        UUID refund = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO refund (id, payment_id, request_id, kind, amount_paise, status)
                VALUES (:id, :payment, :r, 'BUFFER', 500, 'REQUESTED')""")
                .param("id", refund).param("payment", payment).param("r", id).update();

        var pending = get(requester, path, tag(legacy));
        assertThat(pending.statusCode()).isEqualTo(200);
        var pendingSummary = Json.tree(pending.body()).path("paymentSummary");
        assertThat(pendingSummary.path("chargedPaise").asLong()).isEqualTo(15000);
        assertThat(pendingSummary.path("topupChargedPaise").asLong()).isEqualTo(2000);
        assertThat(pendingSummary.path("pendingRefundPaise").asLong()).isEqualTo(500);
        assertThat(pendingSummary.path("netPaidPaise").asLong()).isEqualTo(15000);
        unchanged(requester, path, tag(pending));
        assertThat(Json.tree(get(agent, path, tag(pending)).body()).has("paymentSummary")).isFalse();
        assertThat(get(student(), path, tag(pending)).statusCode()).isEqualTo(404);
        assertThat(get(requester, "/v1/requests?role=requester&status=past", null).body())
                .doesNotContain("paymentSummary");

        jdbc.sql("UPDATE refund SET status = 'PROCESSED' WHERE id = :id").param("id", refund).update();
        var settled = get(requester, path, tag(pending));
        assertThat(settled.statusCode()).isEqualTo(200);
        var settledSummary = Json.tree(settled.body()).path("paymentSummary");
        assertThat(settledSummary.path("refundedPaise").asLong()).isEqualTo(500);
        assertThat(settledSummary.path("pendingRefundPaise").asLong()).isZero();
        assertThat(settledSummary.path("netPaidPaise").asLong()).isEqualTo(14500);

        jdbc.sql("UPDATE refund SET status = 'FAILED' WHERE id = :id").param("id", refund).update();
        var failedSummary = Json.tree(get(requester, path, tag(settled)).body()).path("paymentSummary");
        assertThat(failedSummary.path("failedRefundPaise").asLong()).isEqualTo(500);
        assertThat(failedSummary.path("netPaidPaise").asLong()).isEqualTo(15000);
    }

    private UUID farePayment(UUID request, String purpose, long amount, String status) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, request_id, purpose, razorpay_order_id, amount_paise, status)
                VALUES (:id, :r, :purpose, :gatewayOrder, :amount, :status)""")
                .param("id", id).param("r", request).param("purpose", purpose)
                .param("gatewayOrder", "history_test_" + id).param("amount", amount).param("status", status).update();
        return id;
    }

    @Test
    void submittedPickupBillIsVisibleToBothParticipantsBeforeTopupApproval() throws Exception {
        UUID requester = student();
        UUID agent = student();
        UUID outsider = student();
        UUID id = delivery(requester, agent);
        String path = "/v1/requests/" + id;
        jdbc.sql("""
                UPDATE delivery_request SET category = 'FOOD', item_hold_paise = 10000,
                       item_estimate_paise = 10000, total_paise = 13000 WHERE id = :id""").param("id", id).update();
        jdbc.sql("INSERT INTO agent_profile (user_id, kyc_status, is_online) VALUES (:agent, 'ACTIVATED', true)")
                .param("agent", agent).update();
        String before = tag(get(requester, path, null));

        var uploadGrant = post(agent, "/v1/uploads/bill", Map.of());
        assertThat(uploadGrant.statusCode()).isEqualTo(200);
        var upload = Json.tree(uploadGrant.body());
        String storageKey = upload.path("key").asText();
        URI put = URI.create(upload.path("putUrl").asText());
        var uploaded = http.send(request(null, put.getRawPath() + "?" + put.getRawQuery())
                .header("Content-Type", "image/jpeg").PUT(HttpRequest.BodyPublishers.ofByteArray(JPEG)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(uploaded.statusCode()).isEqualTo(204);

        var submitted = post(agent, path + "/pickup", Map.of("billPhotoKey", storageKey, "actualBillPaise", 12050));
        assertThat(submitted.statusCode()).as(submitted.body()).isEqualTo(200);
        var agentView = Json.tree(submitted.body());
        assertThat(agentView.path("status").asText()).isEqualTo("AWAITING_TOPUP");
        assertThat(agentView.path("actualBillPaise").asInt()).isEqualTo(12050);
        String photoId = agentView.path("billPhotoId").asText();
        assertThat(photoId).isNotBlank();
        var changed = get(requester, path, before);
        assertThat(changed.statusCode()).isEqualTo(200);
        assertThat(changed.body()).doesNotContain(storageKey);
        var requesterView = Json.tree(changed.body());
        assertThat(requesterView.path("billPhotoId").asText()).isEqualTo(photoId);
        assertThat(requesterView.path("actualBillPaise").asInt()).isEqualTo(12050);
        assertThat(requesterView.path("fare").path("topupPaise").asInt()).isEqualTo(2050);

        String photo = path + "/bill-photo/" + photoId;
        for (UUID participant : new UUID[]{requester, agent}) {
            var grant = get(participant, photo + "/url", null);
            assertThat(grant.statusCode()).isEqualTo(200);
            assertThat(grant.headers().firstValue("Cache-Control").orElseThrow()).contains("private", "no-store");
            assertThat(Json.tree(grant.body()).path("local").asBoolean()).isTrue();
            var bytes = http.send(request(participant, photo).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(bytes.statusCode()).isEqualTo(200);
            assertThat(bytes.body()).isEqualTo(JPEG);
        }
        assertThat(get(outsider, photo + "/url", null).statusCode()).isEqualTo(404);
        assertThat(get(outsider, photo, null).statusCode()).isEqualTo(404);
        assertThat(get(null, photo + "/url", null).statusCode()).isEqualTo(401);
        assertThat(get(requester, path + "/bill-photo/wrong-id/url", null).statusCode()).isEqualTo(404);

        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() - interval '31 days' WHERE id = :id")
                .param("id", id).update();
        assertThat(get(requester, photo + "/url", null).statusCode()).isEqualTo(410);
        var expired = Json.tree(get(requester, path, null).body());
        assertThat(expired.has("billPhotoId")).isFalse();
        assertThat(expired.path("actualBillPaise").asInt()).isEqualTo(12050);
    }

    @Test
    void staticReadsAndHomeRespectScope() throws Exception {
        UUID requester = student();
        UUID agent = student();
        UUID order = delivery(requester, agent);
        for (String path : new String[]{"/v1/campus/locations", "/v1/config/app"}) {
            var response = get(requester, path, null);
            assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("max-age=600");
            unchanged(requester, path, tag(response));
        }
        var home = Json.tree(get(requester, "/v1/home", null).body());
        assertThat(home.path("orders").path("items").get(0).path("id").asText()).isEqualTo(order.toString());
        assertThat(home.path("jobs").path("items").size()).isZero();
        assertThat(home.path("feed").path("code").asText()).isEqualTo("KYC_REQUIRED");
        assertThat(home.path("recent").path("items").isArray()).isTrue();
        assertThat(home.path("notifications").path("unread").asInt()).isZero();
        assertThat(home.toString()).doesNotContain("dropCoordinates");
        var other = Json.tree(get(agent, "/v1/home?agentMode=false", null).body());
        assertThat(other.path("jobs").path("items").size()).isEqualTo(1);
        assertThat(other.path("feed").has("code")).isFalse();

        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() WHERE id = :id")
                .param("id", order).update();
        assertThat(get(agent, "/v1/home", null).body()).contains("\"earnedPaise\":2000");
        assertThat(get(requester, "/v1/home", null).body()).contains("\"amountPaidPaise\":3000");
        String history = "/v1/requests?status=past&role=requester";
        unchanged(requester, history, tag(get(requester, history, null)));
    }

    @Test
    void committedEventsReachOnlyTheirAudienceOverHttp() throws Exception {
        UUID requester = student();
        UUID agent = student();
        UUID outsider = student();
        UUID id = delivery(requester, agent);
        assertThat(get(null, "/v1/events", null).statusCode()).isEqualTo(401);
        try (var worker = dataSource.getConnection(); var sql = worker.createStatement();
             var mine = stream(requester); var other = stream(outsider); var assigned = stream(agent)) {
            // Hold older events on another connection. The dispatcher must skip them,
            // without marking unrelated work complete or waiting on the other worker.
            worker.setAutoCommit(false);
            sql.executeQuery("SELECT id FROM outbox_event WHERE processed_at IS NULL FOR UPDATE").close();
            String secret = "private-message-body";
            var message = http.send(request(requester, "/v1/chats/" + id + "/messages")
                    .header("Content-Type", "application/json").header("Idempotency-Key", UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(Map.of("clientMsgId", "m1", "body", secret)))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(message.statusCode()).isEqualTo(200);
            dispatcher.dispatchRealtimeBatch();
            String chat = next(assigned);
            assertThat(chat).contains("event:chat.message", id.toString(), Json.tree(message.body()).path("id").asText())
                    .doesNotContain(secret, "agentId", "requesterId");
            assertThat(next(mine)).contains("event:chat.message");
            dispatcher.dispatchBatch();
            assertThat(next(assigned)).contains("event:notification.new").doesNotContain(secret);
            jdbc.sql("UPDATE delivery_request SET agent_id = null, status = 'OPEN', version = version + 1 WHERE id = :r")
                    .param("r", id).update();
            dispatcher.dispatchRealtimeBatch();
            assertThat(next(mine)).contains("event:order.updated", id.toString(), "\"version\":1");
            assertThat(next(assigned)).contains("event:order.updated", id.toString());
            // The outsider's first event is a generic college feed refresh, with no request identifier.
            assertThat(next(other)).contains("event:feed.changed").doesNotContain(id.toString(), secret);
            assertThat(get(agent, "/v1/requests/" + id, null).statusCode()).isEqualTo(404);
            worker.rollback();
        }
    }

    @Test
    void aNewSessionTakesOverTheAccountStream() throws Exception {
        UUID user = student();
        try (var previous = stream(user); var current = stream(user)) {
            assertThat(next(previous)).contains("event:stream.replaced");
            jdbc.sql("SELECT pg_notify('uniearn_events', json_build_object('kind','notification.new','userId',:u)::text)")
                    .param("u", user).query().listOfRows();
            assertThat(next(current)).contains("event:notification.new");
        }
    }

    @Test
    void lockedOrdersAreSkippedAndTheSameJobCannotBeClaimedTwice() throws Exception {
        UUID id = delivery(student(), student());
        try (var connection = dataSource.getConnection();
             var lock = connection.prepareStatement("SELECT id FROM delivery_request WHERE id = ? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, id);
            lock.executeQuery().close();
            assertThat(requests.claim(id)).isEmpty();
            connection.rollback();
            assertThat(requests.claim(id)).isPresent();
        }
        var config = new LockConfiguration(Instant.now(), "test-" + id, Duration.ofMinutes(1), Duration.ZERO);
        var acquired = lockProvider.lock(config).orElseThrow();
        try {
            assertThat(lockProvider.lock(config)).isEmpty();
        } finally {
            acquired.unlock();
        }
    }

    @Test
    void campusEditsInvalidateCachedResponsesOnCommit() throws Exception {
        UUID user = student();
        String path = "/v1/campus/locations";
        String old = tag(get(user, path, null));
        String name = "Test point " + user;
        var point = admin.createLocation(COLLEGE, user, new AdminService.LocationInput(
                name, "Main", "OTHER", null, null, true, true, true, 0));
        var created = get(user, path, old);
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(created.body()).contains(name);
        admin.updateLocation(COLLEGE, user, point.id(), new AdminService.LocationInput(
                null, null, null, null, null, null, null, false, null));
        var hidden = get(user, path, tag(created));
        assertThat(hidden.statusCode()).isEqualTo(200);
        assertThat(hidden.body()).doesNotContain(name);
    }

    @Test
    void homeFeedShowsPhotoPresenceAndCampusPointsButKeepsTheReceiptPrivate() throws Exception {
        UUID requester = student();
        UUID agent = student();
        UUID id = delivery(requester, agent);
        jdbc.sql("INSERT INTO agent_profile (user_id) VALUES (:id)").param("id", agent).update();
        var attachment = attachments.add(id, users.byId(requester).orElseThrow(), "private-receipt", JPEG);
        jdbc.sql("UPDATE delivery_request SET agent_id = NULL, status = 'OPEN', open_since = now() WHERE id = :id")
                .param("id", id).update();
        var items = Json.tree(get(agent, "/v1/home", null).body()).path("feed").path("items");
        assertThat(items.isArray()).isTrue();
        var card = java.util.stream.StreamSupport.stream(items.spliterator(), false)
                .filter(row -> row.path("id").asText().equals(id.toString())).findFirst().orElseThrow();
        assertThat(card.path("pickup").path("name").asText()).isNotBlank();
        assertThat(card.path("drop").path("name").asText()).isNotBlank();
        assertThat(card.path("hasAttachments").asBoolean()).isTrue();
        assertThat(card.toString()).doesNotContain(attachment.get("id").toString(), "attachments", "dropCoordinates");
    }

    private BufferedReader stream(UUID user) throws Exception {
        var response = http.send(request(user, "/v1/events").header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
        var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        assertThat(next(reader)).contains(":connected");
        return reader;
    }

    private static String next(BufferedReader reader) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            StringBuilder event = new StringBuilder();
            try {
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    event.append(line).append('\n');
                }
                return event.toString();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }).get(5, TimeUnit.SECONDS);
    }

    private void unchanged(UUID user, String path, String etag) throws Exception {
        var second = get(user, path, etag);
        assertThat(second.statusCode()).isEqualTo(304);
        assertThat(second.body()).isEmpty();
        assertThat(etag).endsWith(tag(second));
    }

    private static String tag(HttpResponse<String> response) {
        return response.headers().firstValue("ETag").orElseThrow();
    }

    private HttpRequest.Builder request(UUID user, String path) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(6));
        if (user == null) return builder;
        String token = Json.write(Map.of("uid", user.toString(), "email", user + "@sastra.ac.in"));
        return builder.header("Authorization", "Bearer dev." +
                Base64.getUrlEncoder().withoutPadding().encodeToString(token.getBytes(StandardCharsets.UTF_8)));
    }

    private HttpResponse<String> get(UUID user, String path, String etag) throws Exception {
        var builder = request(user, path);
        if (etag != null) builder.header("If-None-Match", etag);
        return http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(UUID user, String path, Map<String, Object> data) throws Exception {
        return http.send(request(user, path).header("Content-Type", "application/json")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(data))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private UUID student() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, college_id, firebase_uid, email) VALUES (:id, :c, :uid, :email)")
                .param("id", id).param("c", COLLEGE).param("uid", id.toString()).param("email", id + "@sastra.ac.in").update();
        return id;
    }

    private UUID delivery(UUID requester, UUID agent) {
        UUID delivery = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, agent_id, status, category, title,
                    size_class, pickup_location_id, drop_location_id, distance_m, pricing_version,
                    delivery_fee_paise, convenience_fee_paise, commission_paise, agent_share_paise,
                    cancel_fee_paise, total_paise, accepted_at)
                VALUES (:id, :college, :requester, :agent, 'ACCEPTED', 'OTHER', 'Notebook',
                    'SMALL', :pickup, :drop, 100, 1, 2500, 500, 500, 2000, 0, 3000, now())""")
                .param("id", delivery).param("college", COLLEGE).param("requester", requester)
                .param("agent", agent).param("pickup", PICKUP).param("drop", DROP).update();
        return delivery;
    }
}
