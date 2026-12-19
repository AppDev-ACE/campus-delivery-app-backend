package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.PushSender;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// add()'s own transaction joins the test's, so everything rolls back.
@SpringBootTest(properties = {"app.payments.provider=fake", "app.storage.provider=local",
        "app.storage.local-dir=${java.io.tmpdir}/request-attachment-test"})
@Transactional
class RequestAttachmentTest {

    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID PICKUP = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID DROP = UUID.fromString("01938000-0000-7000-8000-100000000000");
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 9, 9};
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0};

    @Autowired private RequestAttachmentService attachments;
    @Autowired private RequestService requestService;
    @Autowired private RequestViews views;
    @Autowired private RequestRepository requests;
    @Autowired private UserRepository users;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private PushSender pushes;

    @Test
    @SuppressWarnings("unchecked")
    void requesterAttachesPhotosThatOnlyTheRequesterAndAgentCanOpen() throws Exception {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UserRow stranger = createUser("Kiran");
        UUID delivery = createDelivery(requester, null, "OPEN");

        Map<String, Object> first = attachments.add(delivery, requester, "receipt-1", JPEG);
        assertThat(first.get("contentType")).isEqualTo("image/jpeg");
        // A retry with the same client id returns the same photo.
        assertThat(attachments.add(delivery, requester, "receipt-1", JPEG).get("id")).isEqualTo(first.get("id"));
        attachments.add(delivery, requester, "bill-2", PNG);

        // Open feed: only that photos exist.
        assertThat(views.feedCard(row(delivery), Instant.now())).containsEntry("hasAttachments", true)
                .doesNotContainKey("attachments");
        assertThat(views.forRequester(row(delivery))).containsEntry("canAddAttachment", true);
        assertThat((List<Map<String, Object>>) views.forRequester(row(delivery)).get("attachments")).hasSize(2);

        // Nobody but the requester adds photos.
        jdbc.sql("UPDATE delivery_request SET agent_id = :a, status = 'ACCEPTED', accepted_at = now() WHERE id = :id")
                .param("a", agent.id()).param("id", delivery).update();
        assertThatThrownBy(() -> attachments.add(delivery, agent, "agent-photo", JPEG))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("NOT_FOUND"));

        // The assigned agent sees and opens them; a stranger gets 404.
        List<Map<String, Object>> forAgent = (List<Map<String, Object>>) views.forAgent(row(delivery)).get("attachments");
        assertThat(forAgent).hasSize(2);
        UUID firstId = (UUID) first.get("id");
        assertThat(attachments.image(requestService.visible(delivery, agent.id()), firstId).bytes()).isEqualTo(JPEG);
        assertThat(attachments.image(requestService.visible(delivery, requester.id()), firstId).contentType())
                .isEqualTo("image/jpeg");
        assertThatThrownBy(() -> requestService.visible(delivery, stranger.id()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("NOT_FOUND"));

        // Bad files and the limit.
        assertThatThrownBy(() -> attachments.add(delivery, requester, "text", "hello".getBytes()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ATTACHMENT_INVALID"));
        assertThatThrownBy(() -> attachments.add(delivery, requester, "huge", new byte[4 * 1024 * 1024 + 1]))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ATTACHMENT_SIZE"));
        assertThatThrownBy(() -> attachments.add(delivery, requester, "bad id!", JPEG))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ATTACHMENT_INVALID"));
        attachments.add(delivery, requester, "third", JPEG);
        assertThat(views.forRequester(row(delivery))).containsEntry("canAddAttachment", false);
        assertThatThrownBy(() -> attachments.add(delivery, requester, "fourth", JPEG))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ATTACHMENT_LIMIT"));
    }

    @Test
    void photosLockAtPickupAndExpireThirtyDaysAfterTheEnd() throws Exception {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UUID delivery = createDelivery(requester, agent, "ACCEPTED");
        UUID photo = (UUID) attachments.add(delivery, requester, "receipt", JPEG).get("id");

        jdbc.sql("UPDATE delivery_request SET status = 'PICKED_UP', picked_up_at = now() WHERE id = :id")
                .param("id", delivery).update();
        assertThatThrownBy(() -> attachments.add(delivery, requester, "late", JPEG))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ATTACHMENT_LOCKED"));
        // The same id is still a safe retry after pickup.
        assertThat(attachments.add(delivery, requester, "receipt", JPEG).get("id")).isEqualTo(photo);

        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() - interval '31 days' WHERE id = :id")
                .param("id", delivery).update();
        assertThat(views.forAgent(row(delivery)).get("attachments")).isEqualTo(List.of());
        assertThatThrownBy(() -> attachments.image(row(delivery), photo))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("ATTACHMENT_EXPIRED"));
    }

    private RequestRow row(UUID id) {
        return requests.find(id).orElseThrow();
    }

    private UUID createDelivery(UserRow requester, UserRow agent, String status) {
        UUID delivery = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, agent_id, status, category, title,
                    size_class, pickup_location_id, drop_location_id, distance_m, pricing_version,
                    delivery_fee_paise, convenience_fee_paise, commission_paise, agent_share_paise,
                    cancel_fee_paise, total_paise, accepted_at, open_since)
                VALUES (:id, :college, :requester, :agent, :status, 'FOOD', 'Biryani',
                    'SMALL', :pickup, :drop, 100, 1, 2500, 500, 500, 2000, 0, 3000,
                    CASE WHEN CAST(:agent AS uuid) IS NULL THEN NULL ELSE now() END, now())""")
                .param("id", delivery).param("college", COLLEGE).param("requester", requester.id())
                .param("agent", agent == null ? null : agent.id()).param("status", status)
                .param("pickup", PICKUP).param("drop", DROP).update();
        return delivery;
    }

    private UserRow createUser(String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO app_user (id, college_id, firebase_uid, email, display_name)
                VALUES (:id, :college, :uid, :email, :name)""")
                .param("id", id).param("college", COLLEGE).param("uid", id.toString())
                .param("email", id + "@sastra.ac.in").param("name", name).update();
        return users.byId(id).orElseThrow();
    }
}
