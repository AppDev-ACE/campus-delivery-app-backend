package com.example.delivery_backend.chat;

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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {"app.payments.provider=fake", "app.storage.provider=local",
        "app.storage.local-dir=${java.io.tmpdir}/chat-image-test"})
@Transactional
class ChatImageTest {

    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID PICKUP = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID DROP = UUID.fromString("01938000-0000-7000-8000-100000000000");
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3};

    @Autowired private ChatService chat;
    @Autowired private UserRepository users;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private PushSender pushes;

    @Test
    @SuppressWarnings("unchecked")
    void storesShowsAndExpiresAPhotoForTheTwoParticipantsOnly() throws Exception {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UserRow stranger = createUser("Kiran");
        UUID delivery = createDelivery(requester, agent);
        String id = UUID.randomUUID().toString();

        Map<String, Object> sent = chat.sendImage(delivery, requester, id, JPEG);
        assertThat(sent.get("body")).isEqualTo("Photo");
        assertThat((Map<String, Object>) sent.get("image")).containsEntry("id", id).containsKey("expiresAt");
        // A retry with the same id returns the same message, not a second photo.
        assertThat(chat.sendImage(delivery, requester, id, JPEG).get("id")).isEqualTo(sent.get("id"));
        assertThat(chat.list(delivery, agent.id(), null, 50)).hasSize(1).first()
                .satisfies(m -> assertThat(m).containsKey("image"));
        assertThat(chat.imageUploadEnabled()).isTrue();

        ChatService.Image image = chat.image(delivery, agent.id(), id);
        assertThat(image.bytes()).isEqualTo(JPEG);
        assertThat(image.contentType()).isEqualTo("image/jpeg");
        assertThatThrownBy(() -> chat.image(delivery, stranger.id(), id))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("NOT_FOUND"));

        chat.send(delivery, agent, "text-1", "On my way");
        assertThatThrownBy(() -> chat.sendImage(delivery, agent, "text-1", JPEG))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CHAT_IMAGE_CONFLICT"));
        assertThatThrownBy(() -> chat.sendImage(delivery, agent, "not-a-photo", new byte[]{1, 2, 3, 4}))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CHAT_IMAGE_INVALID"));
        assertThatThrownBy(() -> chat.sendImage(delivery, agent, "too-big", new byte[(int) ChatService.MAX_IMAGE_BYTES + 1]))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CHAT_IMAGE_SIZE"));

        jdbc.sql("UPDATE chat_message SET image_expires_at = now() - interval '1 minute' WHERE client_msg_id = :c")
                .param("c", id).update();
        assertThatThrownBy(() -> chat.image(delivery, agent.id(), id))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CHAT_IMAGE_EXPIRED"));
    }

    @Test
    void limitsPhotosPerSender() throws Exception {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UUID delivery = createDelivery(requester, agent);
        for (int i = 0; i < ChatService.MAX_IMAGES_PER_SENDER; i++) {
            chat.sendImage(delivery, agent, "p" + i, JPEG);
        }
        assertThatThrownBy(() -> chat.sendImage(delivery, agent, "one-more", JPEG))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("CHAT_IMAGE_LIMIT"));
        assertThat(chat.sendImage(delivery, requester, "requester-photo", JPEG)).containsKey("image");
    }

    @Test
    void pagesFromTheNewestMessagesBackwards() throws InterruptedException {
        UserRow requester = createUser("Asha");
        UserRow agent = createUser("Ravi");
        UUID delivery = createDelivery(requester, agent);
        for (int i = 0; i < 5; i++) {
            chat.send(delivery, requester, "m" + i, "Message " + i);
            Thread.sleep(2); // ids order by millisecond; within one they are random
        }
        java.util.function.Function<java.util.List<Map<String, Object>>, java.util.List<Object>> bodies =
                page -> page.stream().map(m -> m.get("body")).toList();

        var newest = chat.list(delivery, agent.id(), null, null, true, 2);
        assertThat(bodies.apply(newest)).containsExactly("Message 3", "Message 4");
        var older = chat.list(delivery, agent.id(), null, (UUID) newest.get(0).get("id"), false, 2);
        assertThat(bodies.apply(older)).containsExactly("Message 1", "Message 2");
        var after = chat.list(delivery, agent.id(), (UUID) older.get(1).get("id"), null, false, 10);
        assertThat(bodies.apply(after)).containsExactly("Message 3", "Message 4");
        assertThat(bodies.apply(chat.list(delivery, agent.id(), null, 2))).containsExactly("Message 0", "Message 1");
    }

    private UUID createDelivery(UserRow requester, UserRow agent) {
        UUID delivery = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, agent_id, status, category, title,
                    size_class, pickup_location_id, drop_location_id, distance_m, pricing_version,
                    delivery_fee_paise, convenience_fee_paise, commission_paise, agent_share_paise,
                    cancel_fee_paise, total_paise, accepted_at)
                VALUES (:id, :college, :requester, :agent, 'ACCEPTED', 'OTHER', 'Notebook',
                    'SMALL', :pickup, :drop, 100, 1, 2500, 500, 500, 2000, 0, 3000, now())""")
                .param("id", delivery).param("college", COLLEGE).param("requester", requester.id())
                .param("agent", agent.id()).param("pickup", PICKUP).param("drop", DROP).update();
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
