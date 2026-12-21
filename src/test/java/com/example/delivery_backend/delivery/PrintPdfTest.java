package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.pricing.Category;
import com.example.delivery_backend.pricing.QuoteService;
import com.example.delivery_backend.pricing.SizeClass;
import com.example.delivery_backend.security.AuthPrincipal;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionJavaScript;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {"app.payments.provider=fake", "app.storage.provider=local",
        "app.storage.local-dir=${java.io.tmpdir}/print-pdf-test"})
@Transactional
class PrintPdfTest {
    private static final UUID COLLEGE = UUID.fromString("01938000-0000-7000-8000-000000000001");
    private static final UUID PICKUP = UUID.fromString("01938000-0000-7000-8000-100000000045");
    private static final UUID DROP = UUID.fromString("01938000-0000-7000-8000-100000000000");

    @Autowired private PrintPdfService pdfs;
    @Autowired private PrintPdfController controller;
    @Autowired private RequestService requests;
    @Autowired private RequestViews views;
    @Autowired private JdbcClient jdbc;
    @Autowired private UserRepository users;
    @Autowired private QuoteService quotes;

    @Test
    void linksOnePrivatePdfAtCheckoutAndRevokesAccessWhenTheAgentChanges() throws Exception {
        UserRow requester = user();
        UserRow first = user();
        UserRow replacement = user();
        UUID uploadId = UUID.randomUUID();
        byte[] pdf = document(false);
        pdfs.upload(requester.id(), uploadId, "Poetry%20notes.pdf", pdf.length, new ByteArrayInputStream(pdf));
        pdfs.upload(requester.id(), uploadId, "ignored.pdf", 0, new ByteArrayInputStream(new byte[0]));

        assertUnavailable(() -> create(first, uploadId, Category.ESSENTIALS));
        assertThatThrownBy(() -> create(requester, uploadId, Category.OTHER)).isInstanceOf(ApiException.class);
        UUID delivery = create(requester, uploadId, Category.ESSENTIALS);
        assertUnavailable(() -> create(requester, uploadId, Category.ESSENTIALS));

        var metadata = List.of(new PrintPdfService.Metadata(uploadId, "Poetry notes.pdf", pdf.length, 1));
        assertThat(requests.detail(delivery, requester.id())).containsEntry("printPdfs", metadata);
        assertThat(views.feedCard(requests.visible(delivery, requester.id()), Instant.now())).doesNotContainKey("printPdfs");
        assertThatThrownBy(() -> controller.download(principal(first), delivery, uploadId)).isInstanceOf(ApiException.class);

        assign(delivery, first);
        assertThat(requests.detail(delivery, first.id())).containsEntry("printPdfs", metadata);
        var response = controller.download(principal(first), delivery, uploadId);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        assertThat(response.getHeaders().getContentType().toString()).isEqualTo("application/pdf");
        assertThat(response.getHeaders().getContentDisposition().getFilename()).isEqualTo("Poetry notes.pdf");
        try (var stream = response.getBody().getInputStream()) {
            assertThat(stream.readAllBytes()).isEqualTo(pdf);
        }

        assign(delivery, replacement);
        assertThatThrownBy(() -> controller.download(principal(first), delivery, uploadId)).isInstanceOf(ApiException.class);
        assertThat(requests.detail(delivery, replacement.id())).containsEntry("printPdfs", metadata);
        jdbc.sql("UPDATE delivery_request SET status = 'DELIVERED', delivered_at = now() WHERE id = :id")
                .param("id", delivery).update();
        assertThat(requests.detail(delivery, requester.id())).doesNotContainKey("printPdfs");
        assertThatThrownBy(() -> controller.download(principal(replacement), delivery, uploadId)).isInstanceOf(ApiException.class);
        assertThat(pdfs.purgeExpired()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM print_pdf WHERE request_id = :id")
                .param("id", delivery).query(Integer.class).single()).isZero();
    }

    @Test
    void rejectsInvalidAndInteractivePdfsAndExpiresUnclaimedUploads() throws Exception {
        UserRow requester = user();
        UUID id = UUID.randomUUID();
        for (byte[] invalid : new byte[][]{"%PDF-1.7 fake".getBytes(StandardCharsets.US_ASCII), document(true)}) {
            assertThatThrownBy(() -> pdfs.upload(requester.id(), id, "Print.pdf", invalid.length, new ByteArrayInputStream(invalid)))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PRINT_PDF_INVALID"));
        }
        assertThatThrownBy(() -> pdfs.upload(requester.id(), id, "Print.pdf", PrintPdfService.MAX_TOTAL_BYTES + 1L,
                new ByteArrayInputStream(new byte[0])))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PRINT_PDF_SIZE"));
        byte[] valid = document(false);
        pdfs.upload(requester.id(), id, "Print.pdf", valid.length, new ByteArrayInputStream(valid));
        jdbc.sql("UPDATE print_pdf SET created_at = now() - interval '2 hours', expires_at = now() - interval '1 hour' WHERE requester_id = :user AND id = :id")
                .param("user", requester.id()).param("id", id).update();
        assertUnavailable(() -> create(requester, id, Category.ESSENTIALS));
        assertThat(pdfs.purgeExpired()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void attachesSeveralPdfsInOrderAndHoldsTheirTotalToTheLimit() throws Exception {
        UserRow requester = user();
        byte[] small = document(false);
        byte[] big = document(false, 6 * 1024 * 1024);
        List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID());
        List<UUID> heavy = List.of(UUID.randomUUID(), UUID.randomUUID());
        for (UUID id : ids) pdfs.upload(requester.id(), id, "a.pdf", small.length, new ByteArrayInputStream(small));
        for (UUID id : heavy) pdfs.upload(requester.id(), id, "b.pdf", big.length, new ByteArrayInputStream(big));

        assertThatThrownBy(() -> create(requester, heavy, Category.ESSENTIALS))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PRINT_PDF_SIZE"));
        assertThatThrownBy(() -> create(requester, List.of(ids.get(0), ids.get(0)), Category.ESSENTIALS))
                .isInstanceOf(ApiException.class);
        var reversed = new ArrayList<>(ids);
        Collections.reverse(reversed);
        UUID delivery = create(requester, reversed, Category.ESSENTIALS);
        assertThat((List<?>) requests.detail(delivery, requester.id()).get("printPdfs"))
                .extracting("id").containsExactlyElementsOf(reversed);

        // A removed file goes at once; a file already on an order stays.
        pdfs.discard(requester.id(), heavy.get(0));
        pdfs.discard(requester.id(), ids.get(0));
        assertThat(jdbc.sql("SELECT id FROM print_pdf WHERE requester_id = :user").param("user", requester.id())
                .query(UUID.class).list()).containsExactlyInAnyOrder(ids.get(0), ids.get(1), heavy.get(1));
    }

    @Test
    void capsWhatCanBeUploadedWithoutOrdering() throws Exception {
        UserRow requester = user();
        byte[] big = document(false, PrintPdfService.MAX_TOTAL_BYTES - 4096);
        for (int i = 0; i < 3; i++) {
            pdfs.upload(requester.id(), UUID.randomUUID(), "a.pdf", big.length, new ByteArrayInputStream(big));
        }
        assertThatThrownBy(() -> pdfs.upload(requester.id(), UUID.randomUUID(), "a.pdf", big.length,
                new ByteArrayInputStream(big)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PRINT_PDF_QUOTA"));
    }

    private UUID create(UserRow owner, UUID uploadId, Category category) {
        return create(owner, List.of(uploadId), category);
    }

    private UUID create(UserRow owner, List<UUID> uploadIds, Category category) {
        var quote = quotes.create(owner.id(), COLLEGE, PICKUP, DROP, category, SizeClass.SMALL, 1000L, null);
        var command = new RequestService.CreateCommand(quote.quoteId(), "Xerox", "Black and white", 1, null,
                null, null, null, false, uploadIds);
        return (UUID) ((Map<?, ?>) requests.create(owner, command).get("request")).get("id");
    }

    private void assign(UUID delivery, UserRow agent) {
        jdbc.sql("UPDATE delivery_request SET status = 'ACCEPTED', agent_id = :agent, accepted_at = now() WHERE id = :id")
                .param("agent", agent.id()).param("id", delivery).update();
    }

    private static void assertUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PRINT_PDF_UNAVAILABLE"));
    }

    private UserRow user() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, college_id, firebase_uid, email) VALUES (:id, :college, :uid, :email)")
                .param("id", id).param("college", COLLEGE).param("uid", id.toString())
                .param("email", id + "@sastra.ac.in").update();
        return users.byId(id).orElseThrow();
    }

    private static AuthPrincipal principal(UserRow user) {
        return new AuthPrincipal(null, COLLEGE, user);
    }

    private static byte[] document(boolean interactive) throws Exception {
        return document(interactive, 0);
    }

    private static byte[] document(boolean interactive, int padding) throws Exception {
        try (var doc = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            if (interactive) doc.getDocumentCatalog().setOpenAction(new PDActionJavaScript());
            if (padding > 0) {
                var filler = doc.getDocument().createCOSStream();
                try (var out = filler.createRawOutputStream()) {
                    out.write(new byte[padding]);
                }
                doc.getDocumentCatalog().getCOSObject().setItem("Filler", filler);
            }
            doc.save(bytes);
            return bytes.toByteArray();
        }
    }
}
