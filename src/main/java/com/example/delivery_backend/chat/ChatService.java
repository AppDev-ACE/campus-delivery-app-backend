package com.example.delivery_backend.chat;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.delivery.RequestRepository;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.Notifier;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Masked requester ↔ agent chat (PLANS/08 §3), REST version (the plan's polling fallback). Open from ACCEPTED until
 * 24 h after a final state; only the requester and the CURRENT agent can read or write (a re-assigned agent loses
 * access immediately).
 */
@Service
public class ChatService {

    private static final RowMapper<Map<String, Object>> MESSAGE = (rs, n) -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", Db.uuid(rs, "id"));
        m.put("clientMsgId", rs.getString("client_msg_id"));
        m.put("senderId", Db.uuid(rs, "sender_id"));
        m.put("body", rs.getString("body"));
        m.put("masked", rs.getBoolean("masked"));
        m.put("createdAt", Db.instant(rs, "created_at"));
        m.put("readAt", Db.instant(rs, "read_at"));
        return m;
    };

    private final JdbcClient jdbc;
    private final RequestRepository requests;
    private final Notifier notifier;
    private final AppProperties props;
    private final Clock clock;

    public ChatService(JdbcClient jdbc, RequestRepository requests, Notifier notifier, AppProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.requests = requests;
        this.notifier = notifier;
        this.props = props;
        this.clock = clock;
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
        Instant finalAt = r.finalAt();
        if (finalAt != null && finalAt.plus(props.timers().chatOpenAfterFinal()).isBefore(clock.instant())) {
            throw ApiException.conflict("CHAT_CLOSED", "This chat is closed");
        }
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
}
