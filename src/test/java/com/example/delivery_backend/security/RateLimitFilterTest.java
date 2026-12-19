package com.example.delivery_backend.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {

    private final RateLimitFilter filter = new RateLimitFilter();
    private final AuthPrincipal user = new AuthPrincipal(
            new VerifiedToken("uid-1", "a@sastra.ac.in", true, true, null, "A", null, false), UUID.randomUUID(), null);

    private int call(String method, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setAttribute(AuthPrincipal.ATTRIBUTE, user);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        if (response.getStatus() == 429) {
            assertThat(Integer.parseInt(response.getHeader("Retry-After"))).isBetween(1, 60);
        }
        return response.getStatus();
    }

    @Test
    void pollingReadsDoNotUseUpTheWriteBudget() throws Exception {
        // A minute of heavy polling (several screens) stays inside the read budget...
        for (int i = 0; i < 300; i++) {
            assertThat(call("GET", "/v1/requests/x")).isEqualTo(200);
        }
        // ...and writes still have their own budget.
        assertThat(call("POST", "/v1/agent/heartbeat")).isEqualTo(200);
        // The 301st read in the window is refused, with Retry-After.
        assertThat(call("GET", "/v1/requests/x")).isEqualTo(429);
    }

    @Test
    void writesAreLimitedSeparatelyWithRetryAfter() throws Exception {
        for (int i = 0; i < 60; i++) {
            assertThat(call("POST", "/v1/agent/heartbeat")).isEqualTo(200);
        }
        assertThat(call("POST", "/v1/agent/heartbeat")).isEqualTo(429);
        assertThat(call("GET", "/v1/requests/x")).isEqualTo(200);
    }
}
