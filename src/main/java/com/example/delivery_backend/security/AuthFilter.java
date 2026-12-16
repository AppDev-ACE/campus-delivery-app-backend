package com.example.delivery_backend.security;

import com.example.delivery_backend.college.CollegeDirectory;
import com.example.delivery_backend.common.Problems;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

/**
 * Authenticates every /v1 request except the public ones (PLANS/03 §4.2):
 * <ol>
 *   <li>Verify the Firebase ID token (401 TOKEN_INVALID / TOKEN_EXPIRED).</li>
 *   <li>email_verified + Google identity + email domain in college_domain (403 DOMAIN_NOT_ALLOWED).</li>
 *   <li>Banned / suspended users (403 USER_BANNED / USER_SUSPENDED).</li>
 *   <li>/v1/admin needs the admin custom claim, or a team account from ADMIN_EMAILS. Team accounts need no college
 *       address, and can use nothing but /v1/me and /v1/admin.</li>
 * </ol>
 */
public class AuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);

    private final TokenVerifier verifier;
    private final CollegeDirectory colleges;
    private final UserRepository users;

    public AuthFilter(TokenVerifier verifier, CollegeDirectory colleges, UserRepository users) {
        this.verifier = verifier;
        this.colleges = colleges;
        this.users = users;
    }

    public static boolean isPublic(String path) {
        return path.startsWith("/v1/webhooks/")
                || path.equals("/v1/config/app")
                || path.startsWith("/v1/uploads/local/")
                || path.startsWith("/v1/dev/");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/v1/") || isPublic(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7) || header.length() < 8) {
            Problems.write(response, 401, "UNAUTHENTICATED", "Missing bearer token");
            return;
        }
        VerifiedToken token;
        try {
            token = verifier.verify(header.substring(7).trim());
        } catch (TokenVerifier.InvalidTokenException e) {
            Problems.write(response, 401, e.expired() ? "TOKEN_EXPIRED" : "UNAUTHENTICATED", "Invalid or expired token");
            return;
        }

        boolean verified = token.emailVerified() && token.googleIdentity();
        boolean team = verified && colleges.isTeamEmail(token.email());
        if (team) {
            token = token.asAdmin();
        }
        Optional<UUID> college = team ? colleges.teamCollege()
                : verified ? colleges.collegeForEmail(token.email()) : Optional.empty();
        if (college.isEmpty()) {
            log.info("Rejected sign-in outside allowed college domains (uid={})", token.uid());
            Problems.write(response, 403, "DOMAIN_NOT_ALLOWED", "Please use your college Google account");
            return;
        }

        UserRow user = users.byFirebaseUid(token.uid()).orElse(null);
        if (user != null) {
            switch (user.status()) {
                case "BANNED", "DELETED" -> {
                    Problems.write(response, 403, "USER_BANNED", "This account can't use the app");
                    return;
                }
                case "SUSPENDED" -> {
                    Problems.write(response, 403, "USER_SUSPENDED", "This account is suspended");
                    return;
                }
                default -> {
                }
            }
        }

        String path = request.getRequestURI();
        boolean mePath = path.equals("/v1/me") || path.startsWith("/v1/me/");
        if (!mePath) {
            if (user == null) {
                Problems.write(response, 403, "BOOTSTRAP_REQUIRED", "Call POST /v1/me/bootstrap first");
                return;
            }
        }
        if (team && !mePath && !path.startsWith("/v1/admin/")) {
            Problems.write(response, 403, "FORBIDDEN", "Team accounts can't order or deliver");
            return;
        }
        if (path.startsWith("/v1/admin/") && !token.admin()) {
            Problems.write(response, 403, "FORBIDDEN", "Admin only");
            return;
        }

        request.setAttribute(AuthPrincipal.ATTRIBUTE, new AuthPrincipal(token, college.get(), user));
        chain.doFilter(request, response);
    }
}
