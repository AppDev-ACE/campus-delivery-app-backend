package com.example.delivery_backend.notification;

import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.me.MeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** The requester's order card (PLANS/07 §4–5): when it may start, where updates go, and that it ends cleanly. */
@SpringBootTest(properties = "app.payments.provider=fake")
@Transactional
class LiveActivityDispatchTest {

    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID PICKUP = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID DROP = UUID.fromString("01938000-0000-7000-8000-100000000000");

    @Autowired private Notifier notifier;
    @Autowired private OutboxDispatcher outbox;
    @Autowired private RequestRepository requests;
    @Autowired private MeService me;
    @Autowired private JdbcClient jdbc;
    @MockitoBean private PushSender pushes;

    private UUID requester;
    private UUID agent;
    private UUID order;

    @BeforeEach
    void setUp() {
        requester = user("Asha");
        agent = user("Ravi");
        device(requester, "ios", "asha-iphone");
        device(requester, "android", "asha-pixel");
        device(agent, "android", "ravi-phone");
        order = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO delivery_request (id, college_id, requester_id, agent_id, status, category, title,
                    size_class, pickup_location_id, drop_location_id, distance_m, pricing_version,
                    delivery_fee_paise, convenience_fee_paise, commission_paise, agent_share_paise,
                    cancel_fee_paise, total_paise, accepted_at)
                VALUES (:id, :college, :requester, :agent, 'ACCEPTED', 'OTHER', 'Notebook',
                    'SMALL', :pickup, :drop, 100, 1, 2500, 500, 500, 2000, 0, 3000, now())""")
                .param("id", order).param("college", COLLEGE).param("requester", requester)
                .param("agent", agent).param("pickup", PICKUP).param("drop", DROP).update();
        outbox.dispatchBatch(); // nothing queued yet, but keeps each test's batch its own
    }

    @Test
    void acceptingStartsTheRequestersCardOnBothPlatformsAndNeverTheAgents() {
        me.registerLiveActivity(requester, null, "ios", "START", "asha-start", "asha-iphone", null);

        notifier.accepted(row());
        outbox.dispatchBatch();

        verify(pushes).sendIosLiveActivity(argThat(a -> a.start() && a.stage() == 2 && "Ravi".equals(a.agentFirstName())
                        && userIsNotInPayload(a)),
                eq(List.of(new PushSender.ActivityToken("asha-start", "asha-iphone"))), eq(PushSender.ActivityEvent.START));
        verify(pushes).sendAndroidLiveActivity(argThat(a -> a.start() && a.stage() == 2),
                eq(List.of(new PushSender.Device("android", "asha-pixel"))));
        verify(pushes, never()).sendAndroidLiveActivity(any(), eq(List.of(new PushSender.Device("android", "ravi-phone"))));
    }

    @Test
    void aCardThatFiledItsTokenIsUpdatedInsteadOfStartedAgain() {
        me.registerLiveActivity(requester, null, "ios", "START", "asha-start", "asha-iphone", null);
        me.registerLiveActivity(requester, order, "ios", "UPDATE", "asha-card", "asha-iphone", null);

        notifier.accepted(row());
        notifier.pickedUp(row());
        outbox.dispatchBatch();

        List<PushSender.ActivityToken> card = List.of(new PushSender.ActivityToken("asha-card", "asha-iphone"));
        verify(pushes).sendIosLiveActivity(argThat(a -> a.stage() == 2), eq(card), eq(PushSender.ActivityEvent.UPDATE));
        verify(pushes).sendIosLiveActivity(argThat(a -> a.stage() == 3 && !a.start()), eq(card),
                eq(PushSender.ActivityEvent.UPDATE));
        verify(pushes, never()).sendIosLiveActivity(any(), any(), eq(PushSender.ActivityEvent.START));
    }

    @Test
    void stagesBeforeAnAgentNeverStartACard() {
        me.registerLiveActivity(requester, null, "ios", "START", "asha-start", "asha-iphone", null);

        notifier.opened(row());
        outbox.dispatchBatch();

        verify(pushes, never()).sendIosLiveActivity(any(), any(), any());
        verify(pushes).sendAndroidLiveActivity(argThat(a -> !a.start() && a.stage() == 1), any());
    }

    @Test
    void deliveryEndsTheCardAndForgetsItsTokens() {
        me.registerLiveActivity(requester, order, "ios", "UPDATE", "asha-card", "asha-iphone", null);
        clearInvocations(pushes);

        notifier.delivered(row(), 2000);
        outbox.dispatchBatch();

        verify(pushes).sendIosLiveActivity(argThat(a -> a.end() && "Delivered".equals(a.stageTitle())),
                eq(List.of(new PushSender.ActivityToken("asha-card", "asha-iphone"))), eq(PushSender.ActivityEvent.END));
        assertThat(jdbc.sql("SELECT count(*) FROM live_activity_token WHERE request_id = :r").param("r", order)
                .query(Integer.class).single()).isZero();
    }

    @Test
    void aPhoneTheRequesterSignedOutOfNeverGetsTheirCard() {
        me.registerLiveActivity(requester, null, "ios", "START", "asha-start", "asha-iphone", null);
        me.unregisterDevice(requester, "asha-iphone");

        notifier.accepted(row());
        outbox.dispatchBatch();

        verify(pushes, never()).sendIosLiveActivity(any(), any(), any());
        assertThat(jdbc.sql("SELECT count(*) FROM live_activity_token WHERE user_id = :u").param("u", requester)
                .query(Integer.class).single()).isZero();
    }

    @Test
    void aStartTokenWhosePhoneMovedToAnotherAccountIsNotUsed() {
        me.registerLiveActivity(requester, null, "ios", "START", "asha-start", "asha-iphone", null);
        // The phone's FCM token now belongs to someone else, without a sign-out reaching the server.
        jdbc.sql("UPDATE device_token SET user_id = :other WHERE fcm_token = 'asha-iphone'").param("other", agent).update();

        notifier.accepted(row());
        outbox.dispatchBatch();

        verify(pushes, never()).sendIosLiveActivity(any(), any(), any());
    }

    @Test
    void aRotatedStartTokenReplacesTheOldOneForThatPhone() {
        me.registerLiveActivity(requester, null, "ios", "START", "old-start", "asha-iphone", null);
        me.registerLiveActivity(requester, null, "ios", "START", "new-start", "asha-iphone", null);

        assertThat(jdbc.sql("SELECT token FROM live_activity_token WHERE user_id = :u AND kind = 'START'")
                .param("u", requester).query(String.class).list()).containsExactly("new-start");
    }

    @Test
    void aLateUpdateTokenGetsTheCurrentStageOnItsOwnDevice() {
        jdbc.sql("UPDATE delivery_request SET status = 'PICKED_UP', version = 6 WHERE id = :id")
                .param("id", order).update();

        me.registerLiveActivity(requester, order, "ios", "UPDATE", "asha-card", "asha-iphone", 5);
        outbox.dispatchBatch();

        verify(pushes).sendIosLiveActivity(argThat(a -> a.stage() == 3 && a.version() == 6),
                eq(List.of(new PushSender.ActivityToken("asha-card", "asha-iphone"))),
                eq(PushSender.ActivityEvent.UPDATE));
        verify(pushes, never()).sendAndroidLiveActivity(any(), any());
    }

    @Test
    void pickupDelayUpdatesTheExistingCard() {
        me.registerLiveActivity(requester, order, "ios", "UPDATE", "asha-card", "asha-iphone", null);
        notifier.pickupDelayed(row());
        outbox.dispatchBatch();

        verify(pushes).sendIosLiveActivity(argThat(a -> a.stage() == 2 && "Pickup delayed".equals(a.stageTitle())
                        && a.version().equals(row().version())),
                eq(List.of(new PushSender.ActivityToken("asha-card", "asha-iphone"))),
                eq(PushSender.ActivityEvent.UPDATE));
        verify(pushes).sendAndroidLiveActivity(argThat(a -> "Pickup delayed".equals(a.stageTitle())), any());
    }

    @Test
    void aRetriedAcceptanceDoesNotStartACardAfterCancellation() {
        me.registerLiveActivity(requester, null, "ios", "START", "asha-start", "asha-iphone", null);
        notifier.accepted(row());
        jdbc.sql("UPDATE delivery_request SET status = 'CANCELLED', version = version + 1 WHERE id = :id")
                .param("id", order).update();

        outbox.dispatchBatch();

        verify(pushes, never()).sendIosLiveActivity(any(), any(), eq(PushSender.ActivityEvent.START));
    }

    private static boolean userIsNotInPayload(LiveActivity a) {
        return !a.androidData().toString().contains("@") && !a.contentState().containsKey("otp");
    }

    private RequestRow row() {
        return requests.find(order).orElseThrow();
    }

    private UUID user(String name) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO app_user (id, college_id, firebase_uid, email, display_name)
                VALUES (:id, :college, :uid, :email, :name)""")
                .param("id", id).param("college", COLLEGE).param("uid", id.toString())
                .param("email", id + "@sastra.ac.in").param("name", name).update();
        return id;
    }

    private void device(UUID user, String platform, String token) {
        jdbc.sql("INSERT INTO device_token (id, user_id, platform, fcm_token) VALUES (:id, :u, :p, :t)")
                .param("id", UUID.randomUUID()).param("u", user).param("p", platform).param("t", token).update();
    }
}
