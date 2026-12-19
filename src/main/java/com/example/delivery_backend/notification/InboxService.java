package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.common.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class InboxService {
    private final JdbcClient jdbc;

    public InboxService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> list(UUID user, int limit) {
        List<Map<String, Object>> items = jdbc.sql("""
                        SELECT id, title, body, data::text AS data, created_at, read_at FROM user_notification
                        WHERE user_id = :u ORDER BY created_at DESC, id DESC LIMIT :limit""")
                .param("u", user).param("limit", Math.max(1, Math.min(limit, 100)))
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("title", rs.getString("title"));
                    m.put("body", rs.getString("body"));
                    m.put("data", Json.map(rs.getString("data")));
                    m.put("createdAt", Db.instant(rs, "created_at"));
                    m.put("read", rs.getTimestamp("read_at") != null);
                    return m;
                }).list();
        int unread = jdbc.sql("SELECT count(*) FROM user_notification WHERE user_id = :u AND read_at IS NULL")
                .param("u", user).query(Integer.class).single();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("items", items);
        v.put("unread", unread);
        return v;
    }
}
