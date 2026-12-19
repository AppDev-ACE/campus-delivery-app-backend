package com.example.delivery_backend.delivery;

import com.example.delivery_backend.college.Coordinates;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.payment.FakeGateway;
import com.example.delivery_backend.payment.PaymentGateway;
import com.example.delivery_backend.payment.PaymentService;
import com.example.delivery_backend.pricing.Category;
import com.example.delivery_backend.pricing.QuoteService;
import com.example.delivery_backend.pricing.SizeClass;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "app.payments.provider=fake")
@Transactional
class CurrentLocationDeliveryTest {

    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID MAIN_GATE = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID SCHOOL_OF_COMPUTING = UUID.fromString("01938000-0000-7000-8000-100000000000");
    private static final Coordinates PIN = new Coordinates(new BigDecimal("10.730090"), new BigDecimal("79.018763"));

    @Autowired private JdbcClient jdbc;
    @Autowired private UserRepository users;
    @Autowired private QuoteService quotes;
    @Autowired private RequestService requests;
    @Autowired private RequestViews views;
    @Autowired private AgentFlowService agents;
    @Autowired private PaymentGateway gateway;
    @Autowired private PaymentService payments;

    @Test
    void exactPinSurvivesQuoteAndPaymentAndIsRevealedToTheAssignedAgentAfterPickup() {
        UserRow requester = createUser();
        UserRow agent = createUser();
        jdbc.sql("INSERT INTO agent_profile (user_id, kyc_status, is_online) VALUES (:id, 'ACTIVATED', true)")
                .param("id", agent.id()).update();

        var quote = quotes.create(requester.id(), COLLEGE, MAIN_GATE, null, Category.OTHER, SizeClass.SMALL, null, PIN);
        assertThat(quote.payload().dropId()).isEqualTo(MAIN_GATE);
        assertThat(quote.payload().breakdown().distanceM()).isPositive();
        assertThat(quote.dropArea()).isEqualTo("SASTRA Main Gate (NH83)");

        var created = requests.create(requester,
                new RequestService.CreateCommand(quote.quoteId(), "Pick up a notebook", null, 1, null,
                        null, null, null, false));
        var request = (Map<?, ?>) created.get("request");
        UUID id = (UUID) request.get("id");
        assertThat(request.containsKey("dropCoordinates")).isFalse();
        assertThat(requests.detail(id, requester.id())).containsEntry("dropCoordinates", PIN);

        String gatewayOrder = (String) ((Map<?, ?>) created.get("payment")).get("razorpayOrderId");
        var proof = ((FakeGateway) gateway).pay(gatewayOrder);
        payments.verify(requester.id(), gatewayOrder, proof.get("razorpayPaymentId"), proof.get("razorpaySignature"));

        var feed = views.feedCard(requests.visible(id, requester.id()), Instant.now());
        assertThat(feed).containsEntry("dropUsesCurrentLocation", true).doesNotContainKey("dropCoordinates");
        agents.accept(id, agent.id(), COLLEGE);
        assertThat(requests.detail(id, agent.id())).doesNotContainKey("dropCoordinates");

        agents.pickup(id, agent.id(), null, null, null);
        assertThat(requests.view(id, agent.id())).doesNotContainKey("dropCoordinates");
        assertThat(requests.detail(id, agent.id())).containsEntry("dropCoordinates", PIN);
        assertThatThrownBy(() -> requests.detail(id, createUser().id()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("NOT_FOUND"));
    }

    @Test
    void listedPointsStillUseTheExistingQuoteAndUnsupportedPinsAreRejected() {
        var requester = createUser();
        var listed = quotes.create(requester.id(), COLLEGE, MAIN_GATE, SCHOOL_OF_COMPUTING,
                Category.OTHER, SizeClass.SMALL, null, null);

        jdbc.sql("UPDATE quote SET payload = payload - 'dropPinEncrypted' WHERE id = :id")
                .param("id", listed.quoteId()).update();
        assertThat(quotes.consume(listed.quoteId(), requester.id()).dropPinEncrypted()).isNull();
        assertThatThrownBy(() -> quotes.create(requester.id(), COLLEGE, MAIN_GATE, SCHOOL_OF_COMPUTING,
                Category.OTHER, SizeClass.SMALL, null, PIN))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        Coordinates offCampus = new Coordinates(BigDecimal.ZERO, BigDecimal.ZERO);
        assertThatThrownBy(() -> quotes.create(requester.id(), COLLEGE, MAIN_GATE, null,
                Category.OTHER, SizeClass.SMALL, null, offCampus))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("DROP_OUTSIDE_CAMPUS"));
    }

    private UserRow createUser() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, college_id, firebase_uid, email) VALUES (:id, :college, :uid, :email)")
                .param("id", id).param("college", COLLEGE).param("uid", id.toString())
                .param("email", id + "@sastra.ac.in").update();
        return users.byId(id).orElseThrow();
    }
}
