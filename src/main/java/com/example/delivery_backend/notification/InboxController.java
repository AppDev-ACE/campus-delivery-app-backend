package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/** The notifications sent to the signed-in person, newest first, for the list behind the Home bell. */
@V1Api
@RestController
public class InboxController {

    private final JdbcClient jdbc;

    private final InboxService inbox;

    public InboxController(JdbcClient jdbc, InboxService inbox) {
        this.jdbc = jdbc;
        this.inbox = inbox;
    }

    @GetMapping("/v1/notifications")
    public Map<String, Object> list(AuthPrincipal principal, @RequestParam(defaultValue = "50") int limit) {
        return inbox.list(principal.userId(), limit);
    }

    /** Marks all of them read: the app calls this when the list is opened. */
    @PostMapping("/v1/notifications/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(AuthPrincipal principal) {
        jdbc.sql("UPDATE user_notification SET read_at = now() WHERE user_id = :u AND read_at IS NULL")
                .param("u", principal.requireUser().id()).update();
    }

    @DeleteMapping("/v1/notifications")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clearAll(AuthPrincipal principal) {
        jdbc.sql("DELETE FROM user_notification WHERE user_id = :u")
                .param("u", principal.requireUser().id()).update();
    }

    /** Someone else's id, or one already cleared, removes nothing. */
    @DeleteMapping("/v1/notifications/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clear(AuthPrincipal principal, @PathVariable UUID id) {
        jdbc.sql("DELETE FROM user_notification WHERE id = :id AND user_id = :u")
                .param("id", id).param("u", principal.requireUser().id()).update();
    }
}
