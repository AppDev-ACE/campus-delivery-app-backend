package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.storage.PhotoTransfer;
import com.example.delivery_backend.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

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

    public record Attachment(UUID id, String clientId, String objectKey, String contentType, int sizeBytes, Instant createdAt) {
        Map<String, Object> view() {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", id);
            v.put("contentType", contentType);
            v.put("createdAt", createdAt);
            return v;
        }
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

    /** Feed pages disclose only whether an attachment exists. */
    Set<UUID> withAttachments(List<UUID> requestIds) {
        if (requestIds.isEmpty()) return Set.of();
        return Set.copyOf(jdbc.sql("SELECT DISTINCT request_id FROM request_attachment WHERE request_id IN (:ids)")
                .param("ids", requestIds).query(UUID.class).list());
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

    public Map<String, Object> start(UUID requestId, UserRow user, String clientId, String type) {
        var target = new PhotoTransfer.Target(PhotoTransfer.Kind.ATTACHMENT, requestId, user.id(), clientId);
        var existing = check(requests.find(requestId).orElseThrow(ApiException::notFound), target);
        return existing.isPresent() ? Map.of("existing", existing.get().view()) : storage.beginPhoto(target, type);
    }

    public Map<String, Object> finish(UUID requestId, UserRow user, String clientId, PhotoTransfer.Finish finish)
            throws IOException {
        return save(requestId, user, clientId, finish, null);
    }

    public Map<String, Object> add(UUID requestId, UserRow user, String clientId, byte[] bytes) throws IOException {
        return save(requestId, user, clientId, null, bytes);
    }

    private Optional<Attachment> check(RequestRow r, PhotoTransfer.Target target) {
        if (!r.requesterId().equals(target.user())) throw ApiException.notFound();
        var existing = byClientId(r.id(), target.clientId());
        if (existing.isPresent()) return existing;
        if (!EDITABLE.contains(r.status())) {
            throw ApiException.conflict("ATTACHMENT_LOCKED", "Photos can't be added after pickup");
        }
        if (!storage.enabled()) {
            throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "Photo uploads are not configured on this server");
        }
        if (count(r.id()) >= MAX_PER_REQUEST) throw limit();
        return Optional.empty();
    }

    private Map<String, Object> save(UUID requestId, UserRow user, String clientId, PhotoTransfer.Finish finish,
                                      byte[] bytes) throws IOException {
        var target = new PhotoTransfer.Target(PhotoTransfer.Kind.ATTACHMENT, requestId, user.id(), clientId);
        var existing = check(requests.find(requestId).orElseThrow(ApiException::notFound), target);
        if (existing.isPresent()) return existing.get().view();

        var file = finish == null ? storage.storePhoto(target, bytes) : storage.finishPhoto(target, finish);
        Attachment result = null;
        try {
            result = tx.execute(status -> {
                // Uploading can race pickup, a retry or another attachment taking the last slot.
                var retry = check(requests.lock(requestId), target);
                if (retry.isPresent()) return retry.get();
                return jdbc.sql("""
                        INSERT INTO request_attachment (id, request_id, client_id, object_key, content_type, size_bytes)
                        VALUES (:id, :r, :c, :k, :t, :s) RETURNING *""")
                        .param("id", Ids.newId()).param("r", requestId).param("c", clientId).param("k", file.key())
                        .param("t", file.contentType()).param("s", file.size()).query(MAPPER).single();
            });
            return result.view();
        } finally {
            if (result == null || !result.objectKey().equals(file.key())) storage.discard(file.key());
        }
    }

    /** Authenticated participant check is performed by RequestService.visible before this call. */
    public PhotoTransfer.Download image(RequestRow r, UUID attachmentId) {
        Attachment a = jdbc.sql("SELECT * FROM request_attachment WHERE request_id = :r AND id = :id")
                .param("r", r.id()).param("id", attachmentId).query(MAPPER).optional()
                .orElseThrow(ApiException::notFound);
        if (expired(r)) throw expiredError();
        return storage.download(a.objectKey(), a.contentType(), photoExpiry(r)).orElseThrow(this::expiredError);
    }

    /** Key changes when an agent submits a replacement; the client must reload that receipt. */
    public String billPhotoId(RequestRow r) {
        if (!storage.enabled() || r.billPhotoDeletedAt() != null || expired(r)) return null;
        return billRevision(r);
    }

    public PhotoTransfer.Download billImage(RequestRow r, String photoId) {
        if (!photoId.equals(billRevision(r))) throw ApiException.notFound();
        if (r.billPhotoDeletedAt() != null || expired(r)) throw expiredError();
        return storage.download(r.billPhotoKey(), "image/jpeg", photoExpiry(r)).orElseThrow(this::expiredError);
    }

    private static String billRevision(RequestRow r) {
        String key = r.billPhotoKey();
        return key == null ? null : CryptoService.sha256Hex(key.getBytes(StandardCharsets.UTF_8));
    }

    private boolean expired(RequestRow r) {
        Instant expiry = photoExpiry(r);
        return expiry != null && !expiry.isAfter(clock.instant());
    }

    private static Instant photoExpiry(RequestRow r) {
        Instant finalAt = r.finalAt();
        return finalAt == null ? null : finalAt.plus(RETENTION_AFTER_FINAL);
    }

    private Optional<Attachment> byClientId(UUID requestId, String clientId) {
        return jdbc.sql("SELECT * FROM request_attachment WHERE request_id = :r AND client_id = :c")
                .param("r", requestId).param("c", clientId).query(MAPPER).optional();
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
