package com.example.delivery_backend.me;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@V1Api
@RestController
public class MeController {

    public record ProfilePatch(@Size(min = 1, max = 60) String displayName, UUID defaultDropLocationId,
                               @Pattern(regexp = "^(\\+91)?[6-9]\\d{9}$", message = "phone must be a 10-digit Indian mobile number") String phone,
                               @Pattern(regexp = "FEMALE|MALE|OTHER|UNDISCLOSED", message = "gender must be FEMALE, MALE, OTHER or UNDISCLOSED") String gender) {
    }

    public record DeviceRegistration(@NotBlank @Pattern(regexp = "ios|android") String platform,
                                     @NotBlank @Size(max = 4096) String token,
                                     @Size(max = 32) String appVersion) {
    }

    public record LiveActivityRegistration(UUID requestId,
                                           @NotBlank @Pattern(regexp = "ios|android") String platform,
                                           @NotBlank @Pattern(regexp = "UPDATE|START") String kind,
                                           @NotBlank @Size(max = 4096) String token,
                                           @Size(max = 4096) String deviceToken,
                                           Integer version) {
    }

    private final MeService me;

    public MeController(MeService me) {
        this.me = me;
    }

    @PostMapping("/v1/me/bootstrap")
    public Map<String, Object> bootstrap(AuthPrincipal principal) {
        return me.bootstrap(principal);
    }

    @GetMapping("/v1/me")
    public Map<String, Object> get(AuthPrincipal principal) {
        return me.gates(principal.requireUser(), principal.token());
    }

    @PatchMapping("/v1/me")
    public Map<String, Object> patch(AuthPrincipal principal, @Valid @RequestBody ProfilePatch body) {
        return me.updateProfile(principal, body.displayName(), body.defaultDropLocationId(), body.phone(), body.gender());
    }

    @DeleteMapping("/v1/me")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(AuthPrincipal principal) {
        me.delete(principal);
    }

    @PostMapping("/v1/devices")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void registerDevice(AuthPrincipal principal, @Valid @RequestBody DeviceRegistration body) {
        me.registerDevice(principal.userId(), body.platform(), body.token(), body.appVersion());
    }

    @DeleteMapping("/v1/devices/{token}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unregisterDevice(AuthPrincipal principal, @PathVariable String token) {
        me.unregisterDevice(principal.userId(), token);
    }

    @PostMapping("/v1/live-activities")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void registerLiveActivity(AuthPrincipal principal, @Valid @RequestBody LiveActivityRegistration body) {
        me.registerLiveActivity(principal.userId(), body.requestId(), body.platform(), body.kind(), body.token(),
                body.deviceToken(), body.version());
    }

    @DeleteMapping("/v1/live-activities/{token}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unregisterLiveActivity(AuthPrincipal principal, @PathVariable String token) {
        me.unregisterLiveActivity(principal.userId(), token);
    }
}
