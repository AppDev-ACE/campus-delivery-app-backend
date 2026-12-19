package com.example.delivery_backend.chat;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.Notifier;
import com.example.delivery_backend.storage.StorageService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Masked requester ↔ agent chat (PLANS/08 §3), REST version (the plan's polling fallback). Open from ACCEPTED until
 * 24 h after a final state; only the requester and the CURRENT agent can read or write (a re-assigned agent loses
 * access immediately).
 * Photos (PUT/GET /v1/chats/{id}/images/{clientMsgId}) go through this API, which checks them and keeps the file in
 * object storage (the B2 bucket under chats/{requestId}/, or local disk in dev); the row only holds the key.
 */
@Service
public class ChatService {

    public static final long MAX_IMAGE_BYTES = 4 * 1024 * 1024;
    static final int MAX_IMAGES_PER_SENDER = 20;
    static final Duration IMAGE_TTL = Duration.ofDays(7);
    private static final Pattern IMAGE_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String PHOTO_BODY = "Photo";

    public record Image(byte[] bytes, String contentType) {
    }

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

    public ChatService(JdbcClient jdbc, RequestRepository requests, Notifier notifier, AppProperties props, Clock clock,
                       StorageService storage) {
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
        RequestRow r = requests.find(requestId).orElseThrow(ApiException::notFound);
        if (!userId.equals(r.requesterId()) && !userId.equals(r.agentId())) {
            throw ApiException.notFound();
        }
        if (r.agentId() == null) {
            throw ApiException.invalidState("Chat opens once an agent accepts");
        }
        return r;
    }

    public List<Map<String, Object>> list(UUID requestId, UUID userId, UUID after, int limit) {
        RequestRow r = participant(requestId, userId);
        jdbc.sql("UPDATE chat_message SET read_at = now() WHERE request_id = :r AND sender_id <> :u AND read_at IS NULL")
                .param("r", r.id()).param("u", userId).update();
        return jdbc.sql("""
                SELECT * FROM chat_message WHERE request_id = :r AND (CAST(:after AS uuid) IS NULL OR id > :after)
                ORDER BY id LIMIT :limit""")
                .param("r", r.id()).param("after", after).param("limit", Math.max(1, Math.min(limit, 100)))
                .query(MESSAGE).list();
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

    /**
     * Stores a chat photo and its message. The clientMsgId in the URL is the photo's id: a retry with the same id
     * returns the message already stored instead of a second photo.
     */
    public Map<String, Object> sendImage(UUID requestId, UserRow sender, String clientMsgId, byte[] bytes) throws IOException {
        RequestRow r = participant(requestId, sender.id());
        if (clientMsgId == null || !IMAGE_ID.matcher(clientMsgId).matches()) {
            throw ApiException.validation("The photo id must be 1 to 64 letters, digits, - or _");
        }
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
        if (bytes == null || bytes.length == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CHAT_IMAGE_INVALID", "Attach a JPEG or PNG photo");
        }
        if (bytes.length > MAX_IMAGE_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "CHAT_IMAGE_SIZE", "Photo must be at most 4 MB");
        }
        String type = imageType(bytes);
        if (type == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "CHAT_IMAGE_INVALID", "Only JPEG and PNG photos are accepted");
        }
        Integer sent = jdbc.sql("SELECT count(*) FROM chat_message WHERE request_id = :r AND sender_id = :s AND image_key IS NOT NULL")
                .param("r", r.id()).param("s", sender.id()).query(Integer.class).single();
        if (sent >= MAX_IMAGES_PER_SENDER) {
            throw ApiException.conflict("CHAT_IMAGE_LIMIT", "You can send up to " + MAX_IMAGES_PER_SENDER + " photos per delivery");
        }

        // File first, then the row: a message never points at a missing file.
        String key = "chats/" + r.id() + "/" + clientMsgId + ("image/png".equals(type) ? ".png" : ".jpg");
        storage.put(key, bytes, type);
        int inserted = jdbc.sql("""
                INSERT INTO chat_message (id, request_id, sender_id, client_msg_id, body, masked, image_key, image_type,
                                          image_expires_at)
                VALUES (:id, :r, :s, :c, :b, false, :k, :t, :e) ON CONFLICT (request_id, client_msg_id) DO NOTHING""")
                .param("id", Ids.newId()).param("r", r.id()).param("s", sender.id()).param("c", clientMsgId)
                .param("b", PHOTO_BODY).param("k", key).param("t", type)
                .param("e", java.sql.Timestamp.from(clock.instant().plus(IMAGE_TTL))).update();
        Map<String, Object> message = jdbc.sql("SELECT * FROM chat_message WHERE request_id = :r AND client_msg_id = :c")
                .param("r", r.id()).param("c", clientMsgId).query(MESSAGE).single();
        if (inserted == 1) {
            UUID recipient = sender.id().equals(r.requesterId()) ? r.agentId() : r.requesterId();
            notifier.chatMessage(r, recipient, (UUID) message.get("id"), sender.firstName(), PHOTO_BODY);
        } else if (!message.containsKey("image")) {
            throw ApiException.conflict("CHAT_IMAGE_CONFLICT", "This photo id was already used for another message");
        }
        return message;
    }

    /** The photo for the requester or the current agent; 410 once it has expired. */
    public Image image(UUID requestId, UUID userId, String imageId) throws IOException {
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
        byte[] bytes = storage.get(row.key())
                .orElseThrow(() -> new ApiException(HttpStatus.GONE, "CHAT_IMAGE_EXPIRED", "This photo has expired"));
        return new Image(bytes, row.type());
    }

    static String imageType(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        if (b.length >= png.length && java.util.Arrays.equals(java.util.Arrays.copyOf(b, png.length), png)) {
            return "image/png";
        }
        return null;
    }
}
