package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.common.Db;
import com.example.delivery_backend.security.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The notifications sent to the signed-in person, newest first, for the list behind the Home bell. */
@V1Api
@RestController
public class InboxController {

    private final JdbcClient jdbc;

    public InboxController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/v1/notifications")
    public Map<String, Object> list(AuthPrincipal principal, @RequestParam(defaultValue = "50") int limit) {
        UUID user = principal.requireUser().id();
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

    /** Marks all of them read: the app calls this when the list is opened. */
    @PostMapping("/v1/notifications/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(AuthPrincipal principal) {
        jdbc.sql("UPDATE user_notification SET read_at = now() WHERE user_id = :u AND read_at IS NULL")
                .param("u", principal.requireUser().id()).update();
    }
}
