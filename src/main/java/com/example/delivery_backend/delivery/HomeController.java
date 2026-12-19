package com.example.delivery_backend.delivery;

import com.example.delivery_backend.agent.AgentService;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.me.UserRow;
import com.example.delivery_backend.notification.InboxService;
import com.example.delivery_backend.security.AuthPrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@V1Api
@RestController
public class HomeController {
    private final RequestService requests;
    private final AgentService agents;
    private final InboxService inbox;

    public HomeController(RequestService requests, AgentService agents, InboxService inbox) {
        this.requests = requests;
        this.agents = agents;
        this.inbox = inbox;
    }

    @GetMapping("/v1/home")
    public ResponseEntity<Map<String, Object>> home(AuthPrincipal principal,
                                                     @RequestParam(defaultValue = "true") boolean agentMode) {
        UserRow user = principal.requireUser();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate()).body(Map.of(
                "orders", Map.of("items", requests.list(user.id(), "requester", "active")),
                "jobs", Map.of("items", requests.list(user.id(), "agent", "active")),
                "feed", agentMode ? feed(user) : Map.of("items", List.of()),
                "recent", agents.recentDeliveries(principal.collegeId()),
                "notifications", inbox.list(user.id(), 50),
                "activity", Map.of("items", requests.recentActivity(user.id()))));
    }

    // A student who hasn't registered as an agent can still see the rest of Home.
    private Map<String, Object> feed(UserRow user) {
        try {
            return agents.feed(user, null, 20);
        } catch (ApiException ex) {
            if (!"KYC_REQUIRED".equals(ex.code())) {
                throw ex;
            }
            return Map.of("items", List.of(), "code", ex.code());
        }
    }
}
