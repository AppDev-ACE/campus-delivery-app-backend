package com.example.delivery_backend.security;

import com.example.delivery_backend.common.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Fixed-window rate limits from PLANS/10 §1, per user (or per IP when unauthenticated).
 * In-memory per instance: the plan uses Redis token buckets; swap the store when Redis is added.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private record Rule(String method, Pattern path, String bucket, int limit, Duration window) {
    }

    private static final List<Rule> RULES = List.of(
            new Rule("POST", Pattern.compile("^/v1/quotes$"), "quotes", 30, Duration.ofMinutes(1)),
            new Rule("POST", Pattern.compile("^/v1/requests$"), "create", 10, Duration.ofHours(1)),
            new Rule("POST", Pattern.compile("^/v1/requests/[^/]+/accept$"), "accept", 30, Duration.ofMinutes(1)),
            new Rule("POST", Pattern.compile("^/v1/requests/[^/]+/handover$"), "handover", 10, Duration.ofMinutes(1)),
            new Rule("GET", Pattern.compile("^/v1/requests/[^/]+/otp$"), "otp", 10, Duration.ofMinutes(1)),
            new Rule("POST", Pattern.compile("^/v1/payments/verify$"), "verify", 20, Duration.ofMinutes(1)),
            new Rule("POST", Pattern.compile("^/v1/chats/[^/]+/messages$"), "chat", 20, Duration.ofMinutes(1)),
            new Rule("PUT", Pattern.compile("^/v1/chats/[^/]+/images/[^/]+$"), "chat-image", 10, Duration.ofMinutes(1)),
            new Rule("PUT", Pattern.compile("^/v1/requests/[^/]+/attachments/[^/]+$"), "request-photo", 10, Duration.ofMinutes(1)));

    private static final Rule DEFAULT = new Rule("*", null, "default", 60, Duration.ofMinutes(1));
    private static final Rule ANON = new Rule("*", null, "anon", 30, Duration.ofMinutes(1));

    private static final class Window {
        long start;
        int count;
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        // Razorpay webhooks arrive in bursts from Razorpay's IPs; they are signature-checked instead.
        return !path.startsWith("/v1/") || path.startsWith("/v1/webhooks/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        AuthPrincipal principal = (AuthPrincipal) request.getAttribute(AuthPrincipal.ATTRIBUTE);
        String who = principal != null ? "u:" + principal.token().uid() : "ip:" + request.getRemoteAddr();
        String path = request.getRequestURI();

        if (principal == null) {
            if (!allow(who, ANON)) {
                Problems.write(response, 429, "RATE_LIMITED", "Too many requests, slow down");
                return;
            }
        } else {
            for (Rule rule : RULES) {
                if (rule.method().equals(request.getMethod()) && rule.path().matcher(path).matches() && !allow(who, rule)) {
                    response.setHeader("Retry-After", String.valueOf(rule.window().toSeconds()));
                    Problems.write(response, 429, "RATE_LIMITED", "Too many requests, slow down");
                    return;
                }
            }
            if (!allow(who, DEFAULT)) {
                Problems.write(response, 429, "RATE_LIMITED", "Too many requests, slow down");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private boolean allow(String who, Rule rule) {
        long now = System.currentTimeMillis();
        long windowMs = rule.window().toMillis();
        if (windows.size() > 100_000) {
            windows.values().removeIf(w -> now - w.start > Duration.ofHours(1).toMillis());
        }
        Window w = windows.computeIfAbsent(who + "|" + rule.bucket(), k -> new Window());
        synchronized (w) {
            if (now - w.start >= windowMs) {
                w.start = now;
                w.count = 0;
            }
            if (w.count >= rule.limit()) {
                return false;
            }
            w.count++;
            return true;
        }
    }
}
