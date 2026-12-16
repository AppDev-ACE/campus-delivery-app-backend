package com.example.delivery_backend.security;

import com.example.delivery_backend.college.CollegeDirectory;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthFilterTest {

    private static final String TEAM = "team@gmail.com";
    private static final String STUDENT = "1@sastra.ac.in";
    private static final UUID COLLEGE = UUID.randomUUID();

    private final TokenVerifier verifier = mock(TokenVerifier.class);
    private final CollegeDirectory colleges = mock(CollegeDirectory.class);
    private final UserRepository users = mock(UserRepository.class);
    private MockHttpServletRequest request;

    @BeforeEach
    void setUp() {
        when(colleges.isTeamEmail(TEAM)).thenReturn(true);
        when(colleges.teamCollege()).thenReturn(Optional.of(COLLEGE));
        when(colleges.collegeForEmail(anyString())).thenReturn(Optional.empty());
        when(colleges.collegeForEmail(STUDENT)).thenReturn(Optional.of(COLLEGE));
        when(users.byFirebaseUid("uid")).thenReturn(Optional.of(new UserRow(UUID.randomUUID(), COLLEGE, "uid", TEAM, null,
                false, null, "Team", null, null, "ACTIVE", null, 0, Instant.now(), null)));
    }

    private int call(String path, String email, boolean verified, boolean google) throws Exception {
        when(verifier.verify("t")).thenReturn(new VerifiedToken("uid", email, verified, google, null, null, null, false));
        request = new MockHttpServletRequest("GET", path);
        request.addHeader("Authorization", "Bearer t");
        MockHttpServletResponse response = new MockHttpServletResponse();
        new AuthFilter(verifier, colleges, users).doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void aTeamAccountIsAnAdmin() throws Exception {
        assertEquals(200, call("/v1/admin/issues", TEAM, true, true));
        AuthPrincipal principal = (AuthPrincipal) request.getAttribute(AuthPrincipal.ATTRIBUTE);
        assertTrue(principal.token().admin());
        assertEquals(COLLEGE, principal.collegeId());
    }

    @Test
    void theAddressMustBeProvenByGoogle() throws Exception {
        assertEquals(403, call("/v1/admin/issues", TEAM, false, true));
        assertEquals(403, call("/v1/admin/issues", TEAM, true, false));
    }

    @Test
    void aTeamAccountCannotOrderOrDeliver() throws Exception {
        assertEquals(403, call("/v1/requests", TEAM, true, true));
        assertEquals(200, call("/v1/me", TEAM, true, true));
    }

    @Test
    void nobodyElseGetsIn() throws Exception {
        assertEquals(403, call("/v1/me", "someone@gmail.com", true, true));
        assertEquals(403, call("/v1/admin/issues", STUDENT, true, true));
        assertEquals(200, call("/v1/requests", STUDENT, true, true));
    }

    @Test
    void aMissingTeamCollegeLocksTheTeamOut() throws Exception {
        when(colleges.teamCollege()).thenReturn(Optional.empty());
        assertEquals(403, call("/v1/admin/issues", TEAM, true, true));
    }
}
