package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/** Print files of an order: staged one by one, attached together at checkout, deleted on expiry (PLANS/18). */
@Service
public class PrintPdfService {
    public static final int MAX_FILES = 5;
    /** All files of one order together, so a single file can be this big too. */
    public static final int MAX_TOTAL_BYTES = 10 * 1024 * 1024;
    /** What one student can have uploaded but not yet ordered: room to replace files, not to fill the bucket. */
    static final int MAX_STAGED_FILES = 3 * MAX_FILES;
    static final long MAX_STAGED_BYTES = 3L * MAX_TOTAL_BYTES;
    public static final String CONTENT_TYPE = "application/pdf";
    private static final Logger log = LoggerFactory.getLogger(PrintPdfService.class);
    private static final Set<String> REQUESTER_VISIBLE = Set.of("PAYMENT_PENDING", "OPEN", "ACCEPTED", "AWAITING_TOPUP", "PICKED_UP");

    public record Metadata(UUID id, String fileName, int sizeBytes, Integer pageCount) {
    }

    record Upload(UUID owner, UUID id, UUID request, String fileName, int size, Integer pages) {
        String key() {
            return "print-pdfs/" + owner + "/" + id + ".pdf";
        }

        Metadata metadata() {
            return new Metadata(id, fileName, size, pages);
        }
    }

    private static final RowMapper<Upload> MAPPER = (rs, n) -> new Upload(
            Db.uuid(rs, "requester_id"), Db.uuid(rs, "id"), Db.uuid(rs, "request_id"),
            rs.getString("file_name"), rs.getInt("size_bytes"), rs.getObject("page_count", Integer.class));

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StorageService storage;
    // Each upload holds up to 10 MB in memory while it is parsed.
    private final Semaphore uploads = new Semaphore(4);

    public PrintPdfService(JdbcClient jdbc, TransactionTemplate tx, StorageService storage) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.storage = storage;
    }

    public void upload(UUID owner, UUID id, String encodedName, long length, InputStream body) throws IOException {
        if (!storage.enabled()) throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "PDF uploads are unavailable");
        if (length > MAX_TOTAL_BYTES) throw tooLarge();
        if (find(owner, id, false).filter(row -> row.size() > 0).isPresent()) return;
        if (!uploads.tryAcquire()) throw ApiException.unavailable("PRINT_PDF_BUSY", "PDF uploads are busy. Try again shortly");
        try {
            byte[] bytes = body.readNBytes(MAX_TOTAL_BYTES + 1);
            if (bytes.length > MAX_TOTAL_BYTES) throw tooLarge();
            int pages = PrintPdf.validate(bytes);
            String name = fileName(encodedName);

            // Commit the reservation before writing the object, so cleanup can recover after a crash.
            jdbc.sql("""
                    INSERT INTO print_pdf (requester_id, id) VALUES (:owner, :id) ON CONFLICT DO NOTHING
                    """).param("owner", owner).param("id", id).update();
            tx.executeWithoutResult(status -> {
                // One student's uploads take turns, so two of them can't both slip under the quota.
                jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                        .param("key", "print-pdf:" + owner).query((rs, n) -> 0).single();
                Upload row = find(owner, id, true).orElseThrow(PrintPdfService::unavailable);
                if (row.size() > 0) return;
                requireQuota(owner, bytes.length);
                try {
                    storage.putPrintPdf(row.key(), bytes);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                jdbc.sql("""
                        UPDATE print_pdf SET file_name = :name, size_bytes = :size, page_count = :pages
                        WHERE requester_id = :owner AND id = :id
                        """).param("name", name).param("size", bytes.length).param("pages", pages)
                        .param("owner", owner).param("id", id).update();
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            uploads.release();
        }
    }

    private void requireQuota(UUID owner, int incoming) {
        boolean full = jdbc.sql("""
                SELECT count(*) >= :files OR coalesce(sum(size_bytes), 0) + :incoming > :bytes FROM print_pdf
                WHERE requester_id = :owner AND request_id IS NULL AND size_bytes IS NOT NULL AND expires_at > now()
                """).param("files", MAX_STAGED_FILES).param("incoming", incoming).param("bytes", MAX_STAGED_BYTES)
                .param("owner", owner).query(Boolean.class).single();
        if (full) {
            throw ApiException.conflict("PRINT_PDF_QUOTA", "Too many unused PDF uploads. Try again in an hour");
        }
    }

    /** The student removed a file before ordering: free it now instead of waiting for the expiry. */
    public void discard(UUID owner, UUID id) {
        tx.executeWithoutResult(status -> find(owner, id, true)
                .filter(row -> row.request() == null)
                .ifPresent(row -> {
                    try {
                        remove(row);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }));
    }

    // Rechecked, with row locks, in the same transaction that creates the order and its payment record.
    void requireAvailable(UUID owner, List<UUID> ids, boolean lock) {
        if (ids.size() > MAX_FILES || new HashSet<>(ids).size() != ids.size()) {
            throw ApiException.validation("Attach up to " + MAX_FILES + " different PDFs");
        }
        // Locked in id order, so two checkouts naming the same files can't deadlock.
        List<Integer> sizes = jdbc.sql("""
                SELECT size_bytes FROM print_pdf WHERE requester_id = :owner AND id IN (:ids) AND request_id IS NULL
                  AND size_bytes IS NOT NULL AND expires_at > now() ORDER BY id
                """ + (lock ? " FOR UPDATE" : ""))
                .param("owner", owner).param("ids", ids).query(Integer.class).list();
        if (sizes.size() != ids.size()) throw unavailable();
        if (sizes.stream().mapToLong(Integer::longValue).sum() > MAX_TOTAL_BYTES) throw tooLarge();
    }

    void link(UUID owner, List<UUID> ids, UUID request) {
        for (int position = 0; position < ids.size(); position++) {
            // Seven days is a ceiling for an order that never finishes; finishing deletes the file much sooner.
            jdbc.sql("""
                    UPDATE print_pdf SET request_id = :request, position = :position, expires_at = now() + interval '7 days'
                    WHERE requester_id = :owner AND id = :id
                    """).param("request", request).param("position", position)
                    .param("owner", owner).param("id", ids.get(position)).update();
        }
    }

    List<Metadata> metadata(RequestRow request, UUID viewer) {
        return visible(request, viewer).stream().map(Upload::metadata).toList();
    }

    Upload forDownload(RequestRow request, UUID viewer, UUID id) {
        return visible(request, viewer).stream().filter(row -> row.id().equals(id)).findFirst()
                .orElseThrow(ApiException::notFound);
    }

    InputStream open(Upload row) throws IOException {
        return storage.openPrintPdf(row.key());
    }

    private List<Upload> visible(RequestRow request, UUID viewer) {
        boolean allowed = viewer.equals(request.requesterId())
                ? REQUESTER_VISIBLE.contains(request.status())
                : viewer.equals(request.agentId()) && RequestRow.AGENT_ACTIVE.contains(request.status());
        if (!allowed) return List.of();
        return jdbc.sql("SELECT * FROM print_pdf WHERE request_id = :request AND expires_at > now() ORDER BY position, id")
                .param("request", request.id()).query(MAPPER).list();
    }

    private Optional<Upload> find(UUID owner, UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM print_pdf WHERE requester_id = :owner AND id = :id" + (lock ? " FOR UPDATE" : ""))
                .param("owner", owner).param("id", id).query(MAPPER).optional();
    }

    private void remove(Upload row) throws IOException {
        storage.delete(row.key());
        jdbc.sql("DELETE FROM print_pdf WHERE requester_id = :owner AND id = :id")
                .param("owner", row.owner()).param("id", row.id()).update();
    }

    /** Deletes expired files and those of finished orders. A file that fails waits, so it can't block the rest. */
    public int purgeExpired() {
        int count = 0;
        for (int i = 0; i < 500; i++) {
            Boolean deleted = tx.execute(status -> {
                var due = jdbc.sql("""
                        SELECT p.* FROM print_pdf p LEFT JOIN delivery_request d ON d.id = p.request_id
                        WHERE (p.expires_at <= now()
                               OR d.status IN ('DELIVERED', 'CANCELLED', 'EXPIRED', 'REFUNDED', 'DISPUTED'))
                          AND (p.retry_after IS NULL OR p.retry_after <= now())
                        ORDER BY p.expires_at LIMIT 1 FOR UPDATE OF p SKIP LOCKED
                        """).query(MAPPER).optional();
                if (due.isEmpty()) return null;
                Upload row = due.get();
                try {
                    remove(row);
                    return true;
                } catch (IOException | RuntimeException e) {
                    log.warn("Could not delete print PDF {}", row.key(), e);
                    jdbc.sql("""
                            UPDATE print_pdf SET retry_after = now() + interval '15 minutes'
                            WHERE requester_id = :owner AND id = :id
                            """).param("owner", row.owner()).param("id", row.id()).update();
                    return false;
                }
            });
            if (deleted == null) break;
            if (deleted) count++;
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
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PRINT_PDF_SIZE", "The PDFs of an order can total up to 10 MB");
    }

    private static ApiException unavailable() {
        return ApiException.conflict("PRINT_PDF_UNAVAILABLE", "Select and upload the PDF again");
    }
}
