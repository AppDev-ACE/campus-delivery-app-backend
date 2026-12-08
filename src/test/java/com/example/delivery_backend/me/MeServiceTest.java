package com.example.delivery_backend.me;

import com.example.delivery_backend.agent.AgentRepository;
import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.security.AuthPrincipal;
import com.example.delivery_backend.security.VerifiedToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MeServiceTest {

    private JdbcClient jdbc;
    private UserRepository users;
    private AgentRepository agents;
    private MeService service;
    private AuthPrincipal principal;
    private UserRow user;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcClient.class);
        users = mock(UserRepository.class);
        agents = mock(AgentRepository.class);
        CampusService campus = mock(CampusService.class);
        service = new MeService(jdbc, users, agents, campus, Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC));

        UUID collegeId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        user = new UserRow(userId, collegeId, "uid-1", "asha@sastra.ac.in", null, false, null,
                "Asha K", null, null, "ACTIVE", null, 0, Instant.now());
        principal = new AuthPrincipal(
                new VerifiedToken("uid-1", "asha@sastra.ac.in", true, true, null, "Asha K", null, false),
                collegeId, user);
        when(agents.find(userId)).thenReturn(Optional.empty());
    }

    @Test
    void updateProfileNormalizes10DigitPhoneToE164() {
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        when(jdbc.sql(anyString())).thenReturn(spec);
        when(spec.param(anyString(), any())).thenReturn(spec);
        when(spec.update()).thenReturn(1);

        UserRow updated = new UserRow(user.id(), user.collegeId(), user.firebaseUid(), user.email(),
                "+919876543210", false, Instant.now(), user.displayName(), null, null,
                "ACTIVE", null, 0, user.createdAt());
        when(users.byId(user.id())).thenReturn(Optional.of(updated));

        var result = service.updateProfile(principal, null, null, "9876543210");

        verify(spec).param("p", "+919876543210");
        assertThat(result).containsKey("user");
        @SuppressWarnings("unchecked")
        var userMap = (java.util.Map<String, Object>) result.get("user");
        assertThat(userMap.get("phone")).isEqualTo("+919876543210");
    }

    @Test
    void updateProfileRejectsInvalidPhone() {
        assertThatThrownBy(() -> service.updateProfile(principal, null, null, "12345"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(api.code()).isEqualTo("VALIDATION_FAILED");
                });
    }

    @Test
    void updateProfileMapsDuplicatePhoneToPhoneInUseConflict() {
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        when(jdbc.sql(anyString())).thenReturn(spec);
        when(spec.param(anyString(), any())).thenReturn(spec);
        when(spec.update()).thenThrow(new DuplicateKeyException("duplicate phone_e164"));

        assertThatThrownBy(() -> service.updateProfile(principal, null, null, "+919876543210"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.code()).isEqualTo("PHONE_IN_USE");
                });
    }
}
