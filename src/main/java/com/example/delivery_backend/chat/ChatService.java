package com.example.delivery_backend.chat;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.ImageFiles;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.storage.PhotoTransfer;
import com.example.delivery_backend.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Masked requester ↔ agent chat (PLANS/08 §3), REST version (the plan's polling fallback). Open from ACCEPTED until
 * 24 h after a final state; only the requester and the CURRENT agent can read or write (a re-assigned agent loses
 * access immediately).
 * The app transfers photos directly to object storage. This API authorizes each transfer, validates uploads
 * and stores the key on the chat row. Older clients and local development can still use multipart.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    /** Files are deleted this long after a photo expires, so a GET that just passed the expiry check still finds it. */
    static final Duration IMAGE_DELETE_GRACE = Duration.ofHours(1);
    private static final int PURGE_BATCH = 200;

    public static final long MAX_IMAGE_BYTES = ImageFiles.MAX_BYTES;
    static final int MAX_IMAGES_PER_SENDER = 20;
    static final Duration IMAGE_TTL = Duration.ofDays(7);
    private static final String PHOTO_BODY = "Photo";

    private static final RowMapper<Map<String, Object>> MESSAGE = (rs, n) -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", Db.uuid(rs, "id"));
        m.put("clientMsgId", rs.getString("client_msg_id"));
        m.put("senderId", Db.uuid(rs, "sender_id"));
        m.put("body", rs.getString("body"));
        m.put("masked", rs.getBoolean("masked"));
        m.put("createdAt", Db.instant(rs, "created_at"));
        m.put("readAt", Db.instant(rs, "read_at"));
        if (rs.getString("image_key") != null) {
            m.put("image", Map.of("id", rs.getString("client_msg_id"), "expiresAt", Db.instant(rs, "image_expires_at")));
        }
        return m;
    };

    private final JdbcClient jdbc;
    private final RequestRepository requests;
    private final Notifier notifier;
    private final AppProperties props;
    private final Clock clock;
    private final StorageService storage;
    private final TransactionTemplate tx;

    public ChatService(JdbcClient jdbc, RequestRepository requests, Notifier notifier, AppProperties props, Clock clock,
                       StorageService storage, TransactionTemplate tx) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.requests = requests;
        this.notifier = notifier;
        this.props = props;
        this.clock = clock;
        this.storage = storage;
    }

    public boolean imageUploadEnabled() {
        return storage.enabled();
    }

    private void requireOpen(RequestRow r) {
        Instant finalAt = r.finalAt();
        if (finalAt != null && finalAt.plus(props.timers().chatOpenAfterFinal()).isBefore(clock.instant())) {
            throw ApiException.conflict("CHAT_CLOSED", "This chat is closed");
        }
    }

    private RequestRow participant(UUID requestId, UUID userId) {
        return participant(requests.find(requestId).orElseThrow(ApiException::notFound), userId);
    }

    private RequestRow participant(RequestRow r, UUID userId) {
        if (!userId.equals(r.requesterId()) && !userId.equals(r.agentId())) {
            throw ApiException.notFound();
        }
        if (r.agentId() == null) {
            throw ApiException.invalidState("Chat opens once an agent accepts");
        }
        return r;
    }

    public List<Map<String, Object>> list(UUID requestId, UUID userId, UUID after, int limit) {
        return list(requestId, userId, after, null, false, limit);
    }

    /**
     * One page of messages, always in ascending id (= time, ids are UUIDv7) order.
     * <ul>
     *   <li>{@code after}: the next messages after that id (polling).</li>
     *   <li>{@code before}: the page just before that id ("load older").</li>
     *   <li>{@code latest}: the newest page, so opening a long chat needs one request instead of paging forward.</li>
     *   <li>none: the oldest page.</li>
     * </ul>
     */
    public List<Map<String, Object>> list(UUID requestId, UUID userId, UUID after, UUID before, boolean latest, int limit) {
        RequestRow r = participant(requestId, userId);
        // Probe the partial unread index. Empty refreshes never issue an UPDATE.
        boolean unread = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM chat_message
                    WHERE request_id = :r AND sender_id <> :u AND read_at IS NULL)""")
                .param("r", r.id()).param("u", userId).query(Boolean.class).single();
        if (unread) {
            jdbc.sql("UPDATE chat_message SET read_at = now() WHERE request_id = :r AND sender_id <> :u AND read_at IS NULL")
                    .param("r", r.id()).param("u", userId).update();
        }
        boolean backwards = after == null && (latest || before != null);
        List<Map<String, Object>> page = jdbc.sql("""
                SELECT * FROM chat_message WHERE request_id = :r
                  AND (CAST(:after AS uuid) IS NULL OR id > :after)
                  AND (CAST(:before AS uuid) IS NULL OR id < :before)
                ORDER BY id""" + (backwards ? " DESC" : "") + " LIMIT :limit")
                .param("r", r.id()).param("after", after).param("before", before)
                .param("limit", Math.max(1, Math.min(limit, 100)))
                .query(MESSAGE).list();
        if (!backwards) {
            return page;
        }
        List<Map<String, Object>> ascending = new java.util.ArrayList<>(page);
        java.util.Collections.reverse(ascending);
        return ascending;
    }

    @Transactional
    public Map<String, Object> send(UUID requestId, UserRow sender, String clientMsgId, String body) {
        RequestRow r = participant(requestId, sender.id());
        requireOpen(r);
        String text = body == null ? "" : body.strip();
        if (text.isEmpty() || text.length() > 500) {
            throw ApiException.validation("Message must be 1 to 500 characters");
        }
        ChatMasker.Result masked = ChatMasker.mask(text);
        int inserted = jdbc.sql("""
                INSERT INTO chat_message (id, request_id, sender_id, client_msg_id, body, masked)
                VALUES (:id, :r, :s, :c, :b, :m) ON CONFLICT (request_id, client_msg_id) DO NOTHING""")
                .param("id", Ids.newId()).param("r", r.id()).param("s", sender.id()).param("c", clientMsgId)
                .param("b", masked.body()).param("m", masked.masked()).update();
        Map<String, Object> message = jdbc.sql("SELECT * FROM chat_message WHERE request_id = :r AND client_msg_id = :c")
                .param("r", r.id()).param("c", clientMsgId).query(MESSAGE).single();
        if (inserted == 1) {
            UUID recipient = sender.id().equals(r.requesterId()) ? r.agentId() : r.requesterId();
            notifier.chatMessage(r, recipient, (UUID) message.get("id"), sender.firstName(), masked.body());
        }
        if (masked.masked()) {
            message.put("hint", "For your safety, contact details are hidden. Stay in chat.");
        }
        return message;
    }

    public Map<String, Object> startImage(UUID requestId, UserRow sender, String clientId, String type) {
        RequestRow request = participant(requestId, sender.id());
        var target = new PhotoTransfer.Target(PhotoTransfer.Kind.CHAT, requestId, sender.id(), clientId);
        var existing = checkImage(request, sender, clientId);
        return existing == null ? storage.beginPhoto(target, type) : Map.of("existing", existing);
    }

    public Map<String, Object> finishImage(UUID requestId, UserRow sender, String clientId, PhotoTransfer.Finish finish)
            throws IOException {
        return saveImage(requestId, sender, clientId, finish, null);
    }

    public Map<String, Object> sendImage(UUID requestId, UserRow sender, String clientId, byte[] bytes) throws IOException {
        return saveImage(requestId, sender, clientId, null, bytes);
    }

    /** A matching retry succeeds even when the original send filled the quota. */
    private Map<String, Object> checkImage(RequestRow r, UserRow sender, String clientMsgId) {
        var existing = jdbc.sql("SELECT * FROM chat_message WHERE request_id = :r AND client_msg_id = :c")
                .param("r", r.id()).param("c", clientMsgId).query(MESSAGE).optional();
        if (existing.isPresent()) {
            if (existing.get().containsKey("image") && sender.id().equals(existing.get().get("senderId"))) {
                return existing.get();
            }
            throw ApiException.conflict("CHAT_IMAGE_CONFLICT", "This photo id was already used for another message");
        }
        requireOpen(r);
        if (!storage.enabled()) {
            throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "Photo uploads are not configured on this server");
        }
        Integer sent = jdbc.sql("SELECT count(*) FROM chat_message WHERE request_id = :r AND sender_id = :s AND image_key IS NOT NULL")
                .param("r", r.id()).param("s", sender.id()).query(Integer.class).single();
        if (sent >= MAX_IMAGES_PER_SENDER) {
            throw ApiException.conflict("CHAT_IMAGE_LIMIT", "You can send up to " + MAX_IMAGES_PER_SENDER + " photos per delivery");
        }

        return null;
    }

    private Map<String, Object> saveImage(UUID requestId, UserRow sender, String clientId, PhotoTransfer.Finish finish,
                                           byte[] bytes) throws IOException {
        RequestRow request = participant(requestId, sender.id());
        var target = new PhotoTransfer.Target(PhotoTransfer.Kind.CHAT, requestId, sender.id(), clientId);
        var existing = checkImage(request, sender, clientId);
        if (existing != null) return existing;

        // Do the bucket I/O before taking the row lock. Recheck membership, state,
        // uniqueness and the quota after the upload, in the message/outbox transaction.
        var file = finish == null ? storage.storePhoto(target, bytes) : storage.finishPhoto(target, finish);
        Map<String, Object> saved = null;
        try {
            saved = tx.execute(status -> {
                RequestRow r = participant(requests.lock(requestId), sender.id());
                if (checkImage(r, sender, clientId) != null) return null;
                UUID id = Ids.newId();
                int inserted = jdbc.sql("""
                        INSERT INTO chat_message (id, request_id, sender_id, client_msg_id, body, masked, image_key,
                                                  image_type, image_expires_at)
                        VALUES (:id, :r, :s, :c, :b, false, :k, :t, :e)
                        ON CONFLICT (request_id, client_msg_id) DO NOTHING""")
                        .param("id", id).param("r", r.id()).param("s", sender.id()).param("c", clientId)
                        .param("b", PHOTO_BODY).param("k", file.key()).param("t", file.contentType())
                        .param("e", Db.ts(clock.instant().plus(IMAGE_TTL))).update();
                if (inserted == 0) return null;
                UUID recipient = sender.id().equals(r.requesterId()) ? r.agentId() : r.requesterId();
                notifier.chatMessage(r, recipient, id, sender.firstName(), PHOTO_BODY);
                return jdbc.sql("SELECT * FROM chat_message WHERE id = :id").param("id", id).query(MESSAGE).single();
            });
        } finally {
            if (saved == null) storage.discard(file.key());
        }
        return saved != null ? saved : checkImage(participant(requestId, sender.id()), sender, clientId);
    }

    /** The photo for the requester or the current agent; 410 once it has expired. */
    public PhotoTransfer.Download image(UUID requestId, UUID userId, String imageId) {
        RequestRow r = participant(requestId, userId);
        record Row(String key, String type, Instant expiresAt) {
        }
        Row row = jdbc.sql("""
                SELECT image_key, image_type, image_expires_at FROM chat_message
                WHERE request_id = :r AND client_msg_id = :c AND image_key IS NOT NULL""")
                .param("r", r.id()).param("c", imageId)
                .query((rs, n) -> new Row(rs.getString(1), rs.getString(2), Db.instant(rs, "image_expires_at")))
                .optional().orElseThrow(ApiException::notFound);
        if (row.expiresAt() == null || !row.expiresAt().isAfter(clock.instant())) {
            throw new ApiException(HttpStatus.GONE, "CHAT_IMAGE_EXPIRED", "This photo has expired");
        }
        return storage.download(row.key(), row.type(), row.expiresAt())
                .orElseThrow(() -> new ApiException(HttpStatus.GONE, "CHAT_IMAGE_EXPIRED", "This photo has expired"));
    }

    // ------------------------------------------------------------------ retention (PLANS/09 §3)

    /**
     * Deletes the files of chat photos that expired (7 days after sending). The row stays, so the app still shows
     * "photo expired" and the GET still answers 410; image_deleted_at stops the job from trying again.
     */
    public int purgeExpiredImages() {
        record Due(UUID id, String key) {
        }
        List<Due> due = jdbc.sql("""
                SELECT id, image_key FROM chat_message
                WHERE image_key IS NOT NULL AND image_deleted_at IS NULL AND image_expires_at < :before
                ORDER BY image_expires_at LIMIT :n""")
                .param("before", java.sql.Timestamp.from(clock.instant().minus(IMAGE_DELETE_GRACE)))
                .param("n", PURGE_BATCH)
                .query((rs, n) -> new Due(Db.uuid(rs, "id"), rs.getString("image_key"))).list();
        int done = 0;
        for (Due d : due) {
            try {
                storage.delete(d.key());
                jdbc.sql("UPDATE chat_message SET image_deleted_at = now() WHERE id = :id").param("id", d.id()).update();
                done++;
            } catch (IOException | RuntimeException e) {
                log.warn("Could not delete chat photo {}", d.key(), e);
            }
        }
        return done;
    }

    /**
     * Deletes chat messages older than app.retention.chat-messages (180 days), only for finished deliveries with no
     * open issue report (admins read the chat when they review one). A photo's file is deleted before its row.
     */
    public int purgeOldMessages() {
        java.sql.Timestamp before = java.sql.Timestamp.from(clock.instant().minus(props.retention().chatMessages()));
        record Old(UUID id, String key) {
        }
        List<Old> old = jdbc.sql("""
                SELECT m.id, CASE WHEN m.image_deleted_at IS NULL THEN m.image_key END AS key
                FROM chat_message m JOIN delivery_request d ON d.id = m.request_id
                WHERE m.created_at < :before
                  AND d.status IN ('DELIVERED', 'CANCELLED', 'EXPIRED', 'REFUNDED')
                  AND NOT EXISTS (SELECT 1 FROM issue_report i WHERE i.request_id = d.id AND i.status = 'OPEN')
                ORDER BY m.created_at LIMIT :n""")
                .param("before", before).param("n", PURGE_BATCH)
                .query((rs, n) -> new Old(Db.uuid(rs, "id"), rs.getString("key"))).list();
        int done = 0;
        for (Old m : old) {
            try {
                if (m.key() != null) {
                    storage.delete(m.key());
                }
                done += jdbc.sql("DELETE FROM chat_message WHERE id = :id").param("id", m.id()).update();
            } catch (IOException | RuntimeException e) {
                log.warn("Could not delete chat message {}", m.id(), e);
            }
        }
        return done;
    }
}
