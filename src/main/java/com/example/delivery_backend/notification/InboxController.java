package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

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
}
