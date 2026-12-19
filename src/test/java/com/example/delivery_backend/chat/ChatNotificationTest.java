package com.example.delivery_backend.chat;

import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.OutboxDispatcher;
import com.example.delivery_backend.notification.PushSender;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

@SpringBootTest(properties = "app.payments.provider=fake")
@Transactional
class ChatNotificationTest {

    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID PICKUP = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID DROP = UUID.fromString("01938000-0000-7000-8000-100000000000");

    @Autowired private ChatService chat;
    @Autowired private OutboxDispatcher outbox;
    @Autowired private UserRepository users;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private PushSender pushes;

    @Test
    void pushesEachNewChatMessageOnlyToTheOtherParticipant() {
        // Other integration tests can leave committed work. This transaction rolls back.
        jdbc.sql("UPDATE outbox_event SET processed_at = now() WHERE processed_at IS NULL").update();
        UserRow requester = createUser("Asha", "ios");
        UserRow agent = createUser("Ravi", "android");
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

        UUID first = (UUID) chat.send(delivery, requester, "one", "Please meet by the entrance").get("id");
        UUID second = (UUID) chat.send(delivery, requester, "two", "I am here").get("id");
        UUID third = (UUID) chat.send(delivery, agent, "three", "On my way").get("id");
        assertThat(chat.send(delivery, agent, "three", "On my way").get("id")).isEqualTo(third);

        assertThat(outbox.dispatchBatch()).isEqualTo(3);
        verifyChat(agent, "android", "Asha", "Please meet by the entrance", delivery, first, "AGENT");
        verifyChat(agent, "android", "Asha", "I am here", delivery, second, "AGENT");
        verifyChat(requester, "ios", "Ravi", "On my way", delivery, third, "REQUESTER");
        verifyNoMoreInteractions(pushes);
    }

    private void verifyChat(UserRow recipient, String platform, String title, String body, UUID delivery,
                            UUID message, String role) {
        verify(pushes).sendToDevices(eq(List.of(new PushSender.Device(platform, recipient.id().toString()))),
                eq("chat"), eq(title), eq(body), eq("chat_" + message),
                argThat(data -> data.entrySet().containsAll(Map.of("type", "CHAT", "role", role,
                        "requestId", delivery.toString(), "chatMessageId", message.toString()).entrySet())));
    }

    private UserRow createUser(String name, String platform) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO app_user (id, college_id, firebase_uid, email, display_name)
                VALUES (:id, :college, :uid, :email, :name)""")
                .param("id", id).param("college", COLLEGE).param("uid", id.toString())
                .param("email", id + "@sastra.ac.in").param("name", name).update();
        jdbc.sql("INSERT INTO device_token (id, user_id, platform, fcm_token) VALUES (:id, :u, :p, :t)")
                .param("id", UUID.randomUUID()).param("u", id).param("p", platform).param("t", id.toString()).update();
        return users.byId(id).orElseThrow();
    }
}
