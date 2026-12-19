package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.ImageFiles;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Photos the requester attaches to a delivery (a bill, an order receipt) to help the agent.
 * <ul>
 *   <li>Only the requester adds them, up to {@link #MAX_PER_REQUEST}, until the item is picked up.</li>
 *   <li>Only the requester and the CURRENT agent can see them (a re-assigned agent loses access); the open-request
 *       feed shows just that there are some, because receipts carry names, phone numbers and order ids.</li>
 *   <li>The API serves them until {@link #RETENTION_AFTER_FINAL} after the delivery ends (disputes need them);
 *       the hourly cleanup job deletes the files app.retention.request-attachments (180 days) after it ends.</li>
 * </ul>
 */
@Service
public class RequestAttachmentService {

    private static final Logger log = LoggerFactory.getLogger(RequestAttachmentService.class);
    public static final int MAX_PER_REQUEST = 3;
    static final Duration RETENTION_AFTER_FINAL = Duration.ofDays(30);
    private static final Set<String> EDITABLE = Set.of("PAYMENT_PENDING", "OPEN", "ACCEPTED", "AWAITING_TOPUP");
    private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    public record Attachment(UUID id, String clientId, String objectKey, String contentType, int sizeBytes, Instant createdAt) {
        Map<String, Object> view() {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", id);
            v.put("contentType", contentType);
            v.put("createdAt", createdAt);
            return v;
        }
    }

    public record Image(byte[] bytes, String contentType) {
    }

    private static final RowMapper<Attachment> MAPPER = (rs, n) -> new Attachment(Db.uuid(rs, "id"),
            rs.getString("client_id"), rs.getString("object_key"), rs.getString("content_type"),
            rs.getInt("size_bytes"), Db.instant(rs, "created_at"));

    private final JdbcClient jdbc;
    private final RequestRepository requests;
    private final StorageService storage;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final AppProperties props;

    public RequestAttachmentService(JdbcClient jdbc, RequestRepository requests, StorageService storage,
                                    TransactionTemplate tx, Clock clock, AppProperties props) {
        this.props = props;
        this.jdbc = jdbc;
        this.requests = requests;
        this.storage = storage;
        this.tx = tx;
        this.clock = clock;
    }

    public boolean enabled() {
        return storage.enabled();
    }

    public List<Attachment> list(UUID requestId) {
        return jdbc.sql("SELECT * FROM request_attachment WHERE request_id = :r ORDER BY created_at, id")
                .param("r", requestId).query(MAPPER).list();
    }

    public int count(UUID requestId) {
        return jdbc.sql("SELECT count(*) FROM request_attachment WHERE request_id = :r")
                .param("r", requestId).query(Integer.class).single();
    }

    /** What the requester and the agent see in the request: ids to load, newest last. Empty once they expire. */
    public List<Map<String, Object>> views(RequestRow r) {
        if (expired(r)) {
            return List.of();
        }
        return list(r.id()).stream().map(Attachment::view).toList();
    }

    /** Whether the requester can still add a photo (the app shows the add button only then). */
    public boolean canAdd(RequestRow r, int count) {
        return storage.enabled() && EDITABLE.contains(r.status()) && count < MAX_PER_REQUEST;
    }

    /**
     * Stores one photo for the requester's delivery. The clientId (from the URL) makes a retry return the photo
     * already stored instead of adding a second one.
     */
    public Map<String, Object> add(UUID requestId, UserRow user, String clientId, byte[] bytes) throws IOException {
        RequestRow r = requests.find(requestId).orElseThrow(ApiException::notFound);
        if (!user.id().equals(r.requesterId())) {
            throw ApiException.notFound(); // agents and strangers can't add; don't reveal the request exists
        }
        if (clientId == null || !CLIENT_ID.matcher(clientId).matches()) {
            throw invalid("The photo id must be 1 to 64 letters, digits, - or _");
        }
        Optional<Attachment> existing = byClientId(r.id(), clientId);
        if (existing.isPresent()) {
            return existing.get().view();
        }
        if (!EDITABLE.contains(r.status())) {
            throw ApiException.conflict("ATTACHMENT_LOCKED", "Photos can't be added after pickup");
        }
        if (!storage.enabled()) {
            throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "Photo uploads are not configured on this server");
        }
        if (bytes == null || bytes.length == 0) {
            throw invalid("Attach a JPEG or PNG photo");
        }
        if (bytes.length > ImageFiles.MAX_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "ATTACHMENT_SIZE", "Photo must be at most 4 MB");
        }
        String type = ImageFiles.type(bytes);
        if (type == null) {
            throw invalid("Only JPEG and PNG photos are accepted");
        }
        if (count(r.id()) >= MAX_PER_REQUEST) {
            throw limit();
        }

        // File first, then the row: a row never points at a missing file.
        String key = "requests/" + r.id() + "/" + clientId + ImageFiles.extension(type);
        storage.put(key, bytes, type);
        UUID id = Ids.newId();
        tx.executeWithoutResult(status -> {
            // Lock the request so two parallel uploads can't both pass the limit, and re-check its state.
            String current = jdbc.sql("SELECT status FROM delivery_request WHERE id = :r FOR UPDATE")
                    .param("r", r.id()).query(String.class).single();
            if (byClientId(r.id(), clientId).isPresent()) {
                return;
            }
            if (!EDITABLE.contains(current)) {
                throw ApiException.conflict("ATTACHMENT_LOCKED", "Photos can't be added after pickup");
            }
            if (count(r.id()) >= MAX_PER_REQUEST) {
                throw limit();
            }
            jdbc.sql("""
                    INSERT INTO request_attachment (id, request_id, client_id, object_key, content_type, size_bytes)
                    VALUES (:id, :r, :c, :k, :t, :s)""")
                    .param("id", id).param("r", r.id()).param("c", clientId).param("k", key)
                    .param("t", type).param("s", bytes.length).update();
        });
        return byClientId(r.id(), clientId).orElseThrow().view();
    }

    /** The photo for the requester or the current agent; 410 once the retention window has passed. */
    public Image image(RequestRow r, UUID attachmentId) throws IOException {
        Attachment a = jdbc.sql("SELECT * FROM request_attachment WHERE request_id = :r AND id = :id")
                .param("r", r.id()).param("id", attachmentId).query(MAPPER).optional()
                .orElseThrow(ApiException::notFound);
        if (expired(r)) {
            throw expiredError();
        }
        byte[] bytes = storage.get(a.objectKey()).orElseThrow(this::expiredError);
        return new Image(bytes, a.contentType());
    }

    private boolean expired(RequestRow r) {
        Instant finalAt = r.finalAt();
        return finalAt != null && finalAt.plus(RETENTION_AFTER_FINAL).isBefore(clock.instant());
    }

    private Optional<Attachment> byClientId(UUID requestId, String clientId) {
        return jdbc.sql("SELECT * FROM request_attachment WHERE request_id = :r AND client_id = :c")
                .param("r", requestId).param("c", clientId).query(MAPPER).optional();
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "ATTACHMENT_INVALID", detail);
    }

    private static ApiException limit() {
        return ApiException.conflict("ATTACHMENT_LIMIT", "You can attach up to " + MAX_PER_REQUEST + " photos");
    }

    private ApiException expiredError() {
        return new ApiException(HttpStatus.GONE, "ATTACHMENT_EXPIRED", "This photo is no longer available");
    }

    /**
     * Deletes attachment files app.retention.request-attachments after the delivery ended, unless an issue report on
     * it is still open. The row stays for the admin view; file_deleted_at stops the job from trying again.
     */
    public int purgeExpired() {
        java.sql.Timestamp before = java.sql.Timestamp.from(clock.instant().minus(props.retention().requestAttachments()));
        record Due(UUID id, String key) {
        }
        List<Due> due = jdbc.sql("""
                SELECT a.id, a.object_key FROM request_attachment a JOIN delivery_request d ON d.id = a.request_id
                WHERE a.file_deleted_at IS NULL AND (%s) < :before
                  AND NOT EXISTS (SELECT 1 FROM issue_report i WHERE i.request_id = d.id AND i.status = 'OPEN')
                LIMIT 200""".formatted(RequestRow.FINAL_AT_SQL))
                .param("before", before)
                .query((rs, n) -> new Due(Db.uuid(rs, "id"), rs.getString("object_key"))).list();
        int done = 0;
        for (Due d : due) {
            try {
                storage.delete(d.key());
                jdbc.sql("UPDATE request_attachment SET file_deleted_at = now() WHERE id = :id").param("id", d.id()).update();
                done++;
            } catch (IOException | RuntimeException e) {
                log.warn("Could not delete attachment {}", d.key(), e);
            }
        }
        return done;
    }

    /**
     * Deletes the agent's bill photo (bills/...) on the same schedule as the attachments. bill_photo_key stays for the
     * admin view; bill_photo_deleted_at stops the job from trying again. Photos uploaded but never used at /pickup
     * (or dropped when a request reopens) aren't in any row: a bucket lifecycle rule on bills/ removes those.
     */
    public int purgeBillPhotos() {
        java.sql.Timestamp before = java.sql.Timestamp.from(clock.instant().minus(props.retention().requestAttachments()));
        record Due(UUID id, String key) {
        }
        List<Due> due = jdbc.sql("""
                SELECT d.id, d.bill_photo_key FROM delivery_request d
                WHERE d.bill_photo_key IS NOT NULL AND d.bill_photo_deleted_at IS NULL AND (%s) < :before
                  AND NOT EXISTS (SELECT 1 FROM issue_report i WHERE i.request_id = d.id AND i.status = 'OPEN')
                LIMIT 200""".formatted(RequestRow.FINAL_AT_SQL))
                .param("before", before)
                .query((rs, n) -> new Due(Db.uuid(rs, "id"), rs.getString("bill_photo_key"))).list();
        int done = 0;
        for (Due d : due) {
            try {
                storage.delete(d.key());
                jdbc.sql("UPDATE delivery_request SET bill_photo_deleted_at = now() WHERE id = :id").param("id", d.id()).update();
                done++;
            } catch (IOException | RuntimeException e) {
                log.warn("Could not delete bill photo {}", d.key(), e);
            }
        }
        return done;
    }
}
