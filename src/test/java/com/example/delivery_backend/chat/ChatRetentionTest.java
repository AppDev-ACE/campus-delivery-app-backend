package com.example.delivery_backend.chat;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.delivery.RequestAttachmentService;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.PushSender;
import com.example.delivery_backend.storage.StorageService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Retention (PLANS/09 §3): expired chat photo files, 180-day-old chat rows and old attachment files are deleted. */
@SpringBootTest(properties = {"app.payments.provider=fake", "app.storage.provider=local", "app.jobs.enabled=false",
        "app.storage.local-dir=${java.io.tmpdir}/chat-retention-test"})
@Transactional
class ChatRetentionTest {

    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID PICKUP = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID DROP = UUID.fromString("01938000-0000-7000-8000-100000000000");
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3};

    @Autowired private ChatService chat;
    @Autowired private RequestAttachmentService attachments;
    @Autowired private StorageService storage;
    @Autowired private UserRepository users;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private PushSender pushes;

    @Test
    void deletesExpiredPhotoFilesButKeepsTheMessage() throws Exception {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UUID delivery = createDelivery(requester, agent, "ACCEPTED");
        String expired = UUID.randomUUID().toString();
        String fresh = UUID.randomUUID().toString();
        chat.sendImage(delivery, requester, expired, JPEG);
        chat.sendImage(delivery, requester, fresh, JPEG);
        String expiredKey = imageKey(expired);
        String freshKey = imageKey(fresh);

        // Expired, but still inside the grace period: the file stays.
        jdbc.sql("UPDATE chat_message SET image_expires_at = now() - interval '1 minute' WHERE client_msg_id = :c")
                .param("c", expired).update();
        chat.purgeExpiredImages();
        assertThat(storage.get(expiredKey)).isPresent();

        jdbc.sql("UPDATE chat_message SET image_expires_at = now() - interval '2 hours' WHERE client_msg_id = :c")
                .param("c", expired).update();
        assertThat(chat.purgeExpiredImages()).isGreaterThanOrEqualTo(1);

        assertThat(storage.get(expiredKey)).isEmpty();
        assertThat(storage.get(freshKey)).isPresent();
        // The message is still listed as a photo, and loading it answers 410 (not 404).
        assertThat(chat.list(delivery, agent.id(), null, 50)).hasSize(2)
                .allSatisfy(m -> assertThat(m).containsKey("image"));
        assertThatThrownBy(() -> chat.image(delivery, agent.id(), expired))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CHAT_IMAGE_EXPIRED"));
        assertThat(jdbc.sql("SELECT image_deleted_at IS NOT NULL FROM chat_message WHERE client_msg_id = :c")
                .param("c", expired).query(Boolean.class).single()).isTrue();
    }

    @Test
    void deletesOldMessagesOfFinishedDeliveriesWithoutAnOpenIssue() throws Exception {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UserRow agent2 = createUser("Meena");
        UserRow agent3 = createUser("Arun");
        UUID done = createDelivery(requester, agent, "ACCEPTED");
        UUID disputed = createDelivery(requester, agent2, "ACCEPTED");
        UUID active = createDelivery(requester, agent3, "ACCEPTED");
        chat.send(done, agent, "old", "On my way");
        chat.sendImage(done, agent, "old-photo", JPEG);
        String photoKey = imageKey("old-photo");
        chat.send(done, agent, "new", "Here");
        chat.send(disputed, agent2, "disputed", "Hello");
        chat.send(active, agent3, "active", "Hello");

        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() - interval '200 days' WHERE id IN (:a, :b)")
                .param("a", done).param("b", disputed).update();
        jdbc.sql("UPDATE chat_message SET created_at = now() - interval '181 days' WHERE client_msg_id IN ('old', 'old-photo', 'disputed', 'active')")
                .update();
        jdbc.sql("""
                INSERT INTO issue_report (id, request_id, reporter_id, category)
                VALUES (:id, :r, :u, 'NOT_DELIVERED')""")
                .param("id", UUID.randomUUID()).param("r", disputed).param("u", requester.id()).update();

        chat.purgeOldMessages();

        assertThat(msgIds(done)).containsExactly("new");
        assertThat(storage.get(photoKey)).isEmpty();
        assertThat(msgIds(disputed)).containsExactly("disputed");
        assertThat(msgIds(active)).containsExactly("active");
    }

    @Test
    void deletesAttachmentAndBillPhotosLongAfterTheDeliveryEnds() throws Exception {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UUID oldDelivery = createDelivery(requester, agent, "ACCEPTED");
        UUID recent = createDelivery(requester, createUser("Meena"), "ACCEPTED");
        UUID oldAttachment = attach(oldDelivery);
        UUID recentAttachment = attach(recent);
        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() - interval '181 days' WHERE id = :id")
                .param("id", oldDelivery).update();
        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() - interval '10 days' WHERE id = :id")
                .param("id", recent).update();

        String oldBill = "bills/" + agent.id() + "/" + UUID.randomUUID() + ".jpg";
        String recentBill = "bills/" + agent.id() + "/" + UUID.randomUUID() + ".jpg";
        storage.put(oldBill, JPEG, "image/jpeg");
        storage.put(recentBill, JPEG, "image/jpeg");
        jdbc.sql("UPDATE delivery_request SET bill_photo_key = :k WHERE id = :id").param("k", oldBill).param("id", oldDelivery).update();
        jdbc.sql("UPDATE delivery_request SET bill_photo_key = :k WHERE id = :id").param("k", recentBill).param("id", recent).update();

        attachments.purgeExpired();
        attachments.purgeBillPhotos();

        assertThat(storage.get(oldBill)).isEmpty();
        assertThat(storage.get(recentBill)).isPresent();

        assertThat(storage.get(attachmentKey(oldAttachment))).isEmpty();
        assertThat(storage.get(attachmentKey(recentAttachment))).isPresent();
        assertThat(jdbc.sql("SELECT file_deleted_at IS NOT NULL FROM request_attachment WHERE id = :id")
                .param("id", oldAttachment).query(Boolean.class).single()).isTrue();
    }

    private UUID attach(UUID delivery) throws Exception {
        UUID id = UUID.randomUUID();
        String key = "requests/" + delivery + "/" + id + ".jpg";
        storage.put(key, JPEG, "image/jpeg");
        jdbc.sql("""
                INSERT INTO request_attachment (id, request_id, client_id, object_key, content_type, size_bytes)
                VALUES (:id, :r, :c, :k, 'image/jpeg', :s)""")
                .param("id", id).param("r", delivery).param("c", id.toString()).param("k", key)
                .param("s", JPEG.length).update();
        return id;
    }

    private String attachmentKey(UUID id) {
        return jdbc.sql("SELECT object_key FROM request_attachment WHERE id = :id").param("id", id)
                .query(String.class).single();
    }

    private String imageKey(String clientMsgId) {
        return jdbc.sql("SELECT image_key FROM chat_message WHERE client_msg_id = :c").param("c", clientMsgId)
                .query(String.class).single();
    }

    private java.util.List<String> msgIds(UUID delivery) {
        return jdbc.sql("SELECT client_msg_id FROM chat_message WHERE request_id = :r ORDER BY client_msg_id")
                .param("r", delivery).query(String.class).list();
    }

    private UUID createDelivery(UserRow requester, UserRow agent, String status) {
        UUID delivery = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, agent_id, status, category, title,
                    size_class, pickup_location_id, drop_location_id, distance_m, pricing_version,
                    delivery_fee_paise, convenience_fee_paise, commission_paise, agent_share_paise,
                    cancel_fee_paise, total_paise, accepted_at)
                VALUES (:id, :college, :requester, :agent, :status, 'OTHER', 'Notebook',
                    'SMALL', :pickup, :drop, 100, 1, 2500, 500, 500, 2000, 0, 3000, now())""")
                .param("id", delivery).param("college", COLLEGE).param("requester", requester.id())
                .param("agent", agent.id()).param("status", status).param("pickup", PICKUP).param("drop", DROP).update();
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
