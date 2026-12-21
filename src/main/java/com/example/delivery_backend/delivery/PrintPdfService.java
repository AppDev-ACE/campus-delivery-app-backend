package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.storage.StorageService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

@Service
public class PrintPdfService {
    static final int MAX_BYTES = 10 * 1024 * 1024;
    public static final String CONTENT_TYPE = "application/pdf";
    private static final Set<String> REQUESTER_VISIBLE = Set.of("PAYMENT_PENDING", "OPEN", "ACCEPTED", "AWAITING_TOPUP", "PICKED_UP");

    public record Metadata(String fileName, int sizeBytes) {
    }

    record Upload(UUID owner, UUID id, UUID request, String fileName, int size, Instant createdAt) {
        String key() {
            return "print-pdfs/" + owner + "/" + id + ".pdf";
        }

        Metadata metadata() {
            return new Metadata(fileName, size);
        }
    }

    private static final RowMapper<Upload> MAPPER = (rs, n) -> new Upload(
            Db.uuid(rs, "requester_id"), Db.uuid(rs, "id"), Db.uuid(rs, "request_id"),
            rs.getString("file_name"), rs.getInt("size_bytes"), Db.instant(rs, "created_at"));

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StorageService storage;
    private final Semaphore uploads = new Semaphore(4);

    public PrintPdfService(JdbcClient jdbc, TransactionTemplate tx, StorageService storage) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.storage = storage;
    }

    public void upload(UUID owner, UUID id, String encodedName, long length, InputStream body) throws IOException {
        if (!storage.enabled()) throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "PDF uploads are unavailable");
        if (length > MAX_BYTES) throw tooLarge();
        if (find(owner, id, false).filter(row -> row.size() > 0).isPresent()) return;
        if (!uploads.tryAcquire()) throw ApiException.unavailable("PRINT_PDF_BUSY", "PDF uploads are busy. Try again shortly");
        try {
            byte[] bytes = body.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw tooLarge();
            PrintPdf.validate(bytes);
            String name = fileName(encodedName);

            // Commit the reservation before writing the object, so cleanup can recover after a crash.
            jdbc.sql("""
                    INSERT INTO print_pdf (requester_id, id) VALUES (:owner, :id) ON CONFLICT DO NOTHING
                    """).param("owner", owner).param("id", id).update();
            tx.executeWithoutResult(status -> {
                Upload row = find(owner, id, true).orElseThrow(PrintPdfService::unavailable);
                if (row.size() > 0) return;
                try {
                    storage.putPrintPdf(row.key(), bytes);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                jdbc.sql("""
                        UPDATE print_pdf SET file_name = :name, size_bytes = :size
                        WHERE requester_id = :owner AND id = :id
                        """).param("name", name).param("size", bytes.length).param("owner", owner).param("id", id).update();
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            uploads.release();
        }
    }

    // Rechecked in the same transaction that creates the order and its payment record.
    void requireAvailable(UUID owner, UUID id, boolean lock) {
        String sql = """
                SELECT 1 FROM print_pdf WHERE requester_id = :owner AND id = :id AND request_id IS NULL
                  AND size_bytes IS NOT NULL AND created_at > now() - interval '1 hour'
                """;
        if (jdbc.sql(sql + (lock ? " FOR UPDATE" : "")).param("owner", owner).param("id", id)
                .query(Integer.class).optional().isEmpty()) throw unavailable();
    }

    void link(UUID owner, UUID id, UUID request) {
        jdbc.sql("UPDATE print_pdf SET request_id = :request WHERE requester_id = :owner AND id = :id")
                .param("request", request).param("owner", owner).param("id", id).update();
    }

    Optional<Metadata> metadata(RequestRow request, UUID viewer) {
        return visible(request, viewer).map(Upload::metadata);
    }

    Upload forDownload(RequestRow request, UUID viewer) {
        return visible(request, viewer).orElseThrow(ApiException::notFound);
    }

    InputStream open(Upload row) throws IOException {
        return storage.openPrintPdf(row.key());
    }

    private Optional<Upload> visible(RequestRow request, UUID viewer) {
        boolean allowed = viewer.equals(request.requesterId())
                ? REQUESTER_VISIBLE.contains(request.status())
                : viewer.equals(request.agentId()) && RequestRow.AGENT_ACTIVE.contains(request.status());
        if (!allowed) return Optional.empty();
        return jdbc.sql("SELECT * FROM print_pdf WHERE request_id = :request")
                .param("request", request.id()).query(MAPPER).optional();
    }

    private Optional<Upload> find(UUID owner, UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM print_pdf WHERE requester_id = :owner AND id = :id" + (lock ? " FOR UPDATE" : ""))
                .param("owner", owner).param("id", id).query(MAPPER).optional();
    }

    public int purgeExpired() {
        int count = 0;
        while (count < 200 && Boolean.TRUE.equals(tx.execute(status -> {
            var due = jdbc.sql("""
                    SELECT p.* FROM print_pdf p LEFT JOIN delivery_request d ON d.id = p.request_id
                    WHERE (p.request_id IS NULL AND p.created_at <= now() - interval '1 hour')
                       OR d.status IN ('DELIVERED', 'CANCELLED', 'EXPIRED', 'REFUNDED')
                    ORDER BY p.created_at LIMIT 1 FOR UPDATE OF p SKIP LOCKED
                    """).query(MAPPER).optional();
            if (due.isEmpty()) return false;
            Upload row = due.get();
            try {
                storage.deletePrintPdf(row.key());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            jdbc.sql("DELETE FROM print_pdf WHERE requester_id = :owner AND id = :id")
                    .param("owner", row.owner()).param("id", row.id()).update();
            return true;
        }))) {
            count++;
        }
        return count;
    }

    private static String fileName(String encoded) {
        String name;
        try {
            name = URLDecoder.decode(encoded, StandardCharsets.UTF_8).strip();
        } catch (IllegalArgumentException e) {
            return "Print.pdf";
        }
        name = name.replaceAll("[\\p{C}/\\\\:*?\"<>|]", "_");
        if (name.length() > 120 || name.length() <= 4
                || !name.regionMatches(true, name.length() - 4, ".pdf", 0, 4)) return "Print.pdf";
        return name;
    }

    private static ApiException tooLarge() {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PRINT_PDF_SIZE", "PDFs can be up to 10 MB");
    }

    private static ApiException unavailable() {
        return ApiException.conflict("PRINT_PDF_UNAVAILABLE", "Select and upload the PDF again");
    }
}
