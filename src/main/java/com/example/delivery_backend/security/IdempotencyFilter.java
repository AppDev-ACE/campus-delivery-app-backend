package com.example.delivery_backend.security;

import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Problems;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Idempotency-Key handling (PLANS/10 §1). Required on every state-changing /v1 call.
 * Same key + same body → the stored response is replayed. Same key + different body → 422 IDEMPOTENCY_MISMATCH.
 * Still running → 409 REQUEST_IN_PROGRESS. 5xx responses are not stored, so the client can retry.
 */
public class IdempotencyFilter extends OncePerRequestFilter {

    private static final int MAX_BODY = 64 * 1024;

    private final JdbcClient jdbc;

    public IdempotencyFilter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private record Stored(String requestHash, Integer status, String body) {
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String method = request.getMethod();
        boolean mutating = method.equals("POST") || method.equals("PATCH") || method.equals("DELETE");
        String path = request.getRequestURI();
        return !mutating || !path.startsWith("/v1/") || AuthFilter.isPublic(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader("Idempotency-Key");
        if (key == null || key.isBlank() || key.length() > 64) {
            Problems.write(response, 400, "IDEMPOTENCY_KEY_REQUIRED",
                    "Send an Idempotency-Key header (a fresh ULID/UUID per action, reused on retries)");
            return;
        }
        AuthPrincipal principal = (AuthPrincipal) request.getAttribute(AuthPrincipal.ATTRIBUTE);
        String who = principal.token().uid();

        CachedBodyRequest cached;
        try {
            cached = new CachedBodyRequest(request, MAX_BODY);
        } catch (IOException e) {
            Problems.write(response, 413, "PAYLOAD_TOO_LARGE", "Request body too large");
            return;
        }
        String endpoint = request.getMethod() + " " + request.getRequestURI();
        String hash = CryptoService.sha256Hex((endpoint + "\n").getBytes(StandardCharsets.UTF_8))
                + CryptoService.sha256Hex(cached.body()).substring(0, 32);

        int inserted = jdbc.sql("""
                INSERT INTO idempotency_key (principal, key, endpoint, request_hash)
                VALUES (:p, :k, :e, :h) ON CONFLICT DO NOTHING""")
                .param("p", who).param("k", key).param("e", endpoint).param("h", hash).update();
        if (inserted == 0) {
            Optional<Stored> stored = jdbc.sql(
                    "SELECT request_hash, response_status, response_body FROM idempotency_key WHERE principal = :p AND key = :k")
                    .param("p", who).param("k", key)
                    .query((rs, n) -> new Stored(rs.getString(1), (Integer) rs.getObject(2), rs.getString(3)))
                    .optional();
            if (stored.isEmpty()) {
                // Deleted between our insert attempt and this read (a 5xx cleanup): ask the client to retry.
                Problems.write(response, 409, "REQUEST_IN_PROGRESS", "Retry in a second");
                return;
            }
            Stored s = stored.get();
            if (!s.requestHash().equals(hash)) {
                Problems.write(response, 422, "IDEMPOTENCY_MISMATCH", "This Idempotency-Key was used for a different request");
                return;
            }
            if (s.status() == null) {
                Problems.write(response, 409, "REQUEST_IN_PROGRESS", "The original request is still running; retry in a second");
                return;
            }
            response.setStatus(s.status());
            response.setHeader("Idempotent-Replayed", "true");
            if (s.body() != null && !s.body().isEmpty()) {
                response.setContentType(s.status() >= 400 ? Problems.MEDIA_TYPE : "application/json");
                response.setCharacterEncoding("UTF-8");
                response.getWriter().write(s.body());
            }
            return;
        }

        ContentCachingResponseWrapper wrapped = new ContentCachingResponseWrapper(response);
        boolean stored = false;
        try {
            chain.doFilter(cached, wrapped);
            int status = wrapped.getStatus();
            if (status < 500) {
                String body = new String(wrapped.getContentAsByteArray(), StandardCharsets.UTF_8);
                jdbc.sql("UPDATE idempotency_key SET response_status = :s, response_body = :b WHERE principal = :p AND key = :k")
                        .param("s", status).param("b", body).param("p", who).param("k", key).update();
                stored = true;
            }
        } finally {
            if (!stored) {
                jdbc.sql("DELETE FROM idempotency_key WHERE principal = :p AND key = :k")
                        .param("p", who).param("k", key).update();
            }
            wrapped.copyBodyToResponse();
        }
    }
}
