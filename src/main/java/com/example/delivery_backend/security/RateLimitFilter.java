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
            new Rule("PUT", Pattern.compile("^/v1/chats/[^/]+/images/[^/]+/upload$"), "chat-presign", 10, Duration.ofMinutes(1)),
            new Rule("PUT", Pattern.compile("^/v1/print-uploads/[^/]+$"), "print-upload", 15, Duration.ofMinutes(1)),
            new Rule("DELETE", Pattern.compile("^/v1/print-uploads/[^/]+$"), "print-discard", 30, Duration.ofMinutes(1)),
            new Rule("GET", Pattern.compile("^/v1/requests/[^/]+/print-pdfs/[^/]+$"), "print-download", 30, Duration.ofMinutes(1)),
            new Rule("PUT", Pattern.compile("^/v1/requests/[^/]+/attachments/[^/]+/upload$"), "attachment-presign", 10, Duration.ofMinutes(1)),
            new Rule("PUT", Pattern.compile("^/v1/chats/[^/]+/images/[^/]+(?:/complete)?$"), "chat-image", 10, Duration.ofMinutes(1)),
            new Rule("PUT", Pattern.compile("^/v1/requests/[^/]+/attachments/[^/]+(?:/complete)?$"), "request-photo", 10, Duration.ofMinutes(1)));

    /**
     * Reads and writes have separate budgets. The app polls a few screens at once while a delivery is moving
     * (order, chat, home); reads are cheap indexed queries, so they get room for that, while writes stay tight.
     */
    private static final Rule READS = new Rule("GET", null, "reads", 300, Duration.ofMinutes(1));
    private static final Rule DEFAULT = new Rule("*", null, "default", 60, Duration.ofMinutes(1));
    /** Per client IP; behind Caddy the IP comes from X-Forwarded-For (server.forward-headers-strategy=native). */
    private static final Rule ANON = new Rule("*", null, "anon", 60, Duration.ofMinutes(1));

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
            if (refused(who, ANON, response)) {
                return;
            }
        } else {
            for (Rule rule : RULES) {
                if (rule.method().equals(request.getMethod()) && rule.path().matcher(path).matches()
                        && refused(who, rule, response)) {
                    return;
                }
            }
            Rule general = "GET".equals(request.getMethod()) ? READS : DEFAULT;
            if (refused(who, general, response)) {
                return;
            }
        }
        chain.doFilter(request, response);
    }

    /** Writes the 429 (with Retry-After: seconds until this window resets) when the rule's budget is spent. */
    private boolean refused(String who, Rule rule, HttpServletResponse response) throws IOException {
        long waitMs = allow(who, rule);
        if (waitMs == 0) {
            return false;
        }
        response.setHeader("Retry-After", String.valueOf(Math.max(1, (waitMs + 999) / 1000)));
        Problems.write(response, 429, "RATE_LIMITED", "Too many requests, slow down");
        return true;
    }

    /** 0 when allowed, otherwise how many ms until the window resets. */
    private long allow(String who, Rule rule) {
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
                return Math.max(1, windowMs - (now - w.start));
            }
            w.count++;
            return 0;
        }
    }
}
