package com.example.delivery_backend.agent;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

@V1Api
@RestController
public class AgentController {

    public record OnboardingBody(@NotBlank @Size(max = 100) String legalName,
                                 @NotBlank @Size(min = 10, max = 10) String pan,
                                 @NotNull @Past LocalDate dob,
                                 @NotBlank @Size(max = 18) String bankAccount,
                                 @NotBlank @Size(min = 11, max = 11) String ifsc) {
    }

    public record OnlineBody(UUID nearLocationId) {
    }

    public record HeartbeatBody(@DecimalMin("-90") @DecimalMax("90") Double lat,
                                @DecimalMin("-180") @DecimalMax("180") Double lng) {
    }

    private final AgentService agents;

    public AgentController(AgentService agents) {
        this.agents = agents;
    }

    @PostMapping("/v1/agent/onboarding")
    public Map<String, Object> onboard(AuthPrincipal principal, @Valid @RequestBody OnboardingBody body) {
        return agents.onboard(principal.requireUser(), new AgentService.OnboardingCommand(body.legalName(),
                body.pan().toUpperCase(), body.dob(), body.bankAccount(), body.ifsc().toUpperCase()));
    }

    /** Open to every signed-in student of the college, agent or not. */
    @GetMapping("/v1/deliveries/recent")
    public Map<String, Object> recentDeliveries(AuthPrincipal principal) {
        return agents.recentDeliveries(principal.collegeId());
    }

    @GetMapping("/v1/agent/me")
    public Map<String, Object> me(AuthPrincipal principal) {
        return agents.me(principal.userId());
    }

    @PostMapping("/v1/agent/online")
    public Map<String, Object> online(AuthPrincipal principal, @RequestBody(required = false) OnlineBody body) {
        return agents.goOnline(principal.requireUser(), body == null ? null : body.nearLocationId());
    }

    @PostMapping("/v1/agent/offline")
    public Map<String, Object> offline(AuthPrincipal principal) {
        return agents.goOffline(principal.userId());
    }

    @PostMapping("/v1/agent/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void heartbeat(AuthPrincipal principal, @Valid @RequestBody(required = false) HeartbeatBody body) {
        agents.heartbeat(principal.userId(), body == null ? null : body.lat(), body == null ? null : body.lng());
    }

    @GetMapping("/v1/agent/feed")
    public Map<String, Object> feed(AuthPrincipal principal, @RequestParam(required = false) String cursor,
                                    @RequestParam(defaultValue = "20") int limit) {
        return agents.feed(principal.requireUser(), cursor, limit);
    }

    @GetMapping("/v1/agent/earnings")
    public Map<String, Object> earnings(AuthPrincipal principal, @RequestParam(defaultValue = "all") String period) {
        return agents.earnings(principal.userId(), period);
    }
}
