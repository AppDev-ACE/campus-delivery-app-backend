package com.example.delivery_backend.college;

import com.example.delivery_backend.common.AppProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Email domain → college, from the college_domain table, cached in memory and refreshed every 5 minutes
 * (PLANS/03 §4.2). This is the authoritative SASTRA-only gate.
 */
@Service
public class CollegeDirectory {

    private static final Duration TTL = Duration.ofMinutes(5);

    private final JdbcClient jdbc;
    private final List<String> extraTestDomains;
    private volatile Map<String, UUID> domains = Map.of();
    private volatile Map<UUID, ZoneId> zones = Map.of();
    private volatile Instant loadedAt = Instant.EPOCH;

    public CollegeDirectory(JdbcClient jdbc, AppProperties props) {
        this.jdbc = jdbc;
        this.extraTestDomains = props.auth().extraTestDomains() == null ? List.of()
                : props.auth().extraTestDomains().stream().map(d -> d.trim().toLowerCase(Locale.ROOT))
                    .filter(d -> !d.isEmpty()).toList();
    }

    /** The college for this email, if its domain (exactly, after the last '@') is an allowed college domain. */
    public Optional<UUID> collegeForEmail(String email) {
        if (email == null) {
            return Optional.empty();
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        int at = normalized.lastIndexOf('@');
        if (at <= 0 || at != normalized.indexOf('@') || at == normalized.length() - 1) {
            return Optional.empty();
        }
        String domain = normalized.substring(at + 1);
        refreshIfStale();
        UUID college = domains.get(domain);
        if (college == null && extraTestDomains.contains(domain) && !domains.isEmpty()) {
            college = domains.values().iterator().next();
        }
        return Optional.ofNullable(college);
    }

    public ZoneId zone(UUID collegeId) {
        refreshIfStale();
        return zones.getOrDefault(collegeId, ZoneId.of("Asia/Kolkata"));
    }

    public void invalidate() {
        loadedAt = Instant.EPOCH;
    }

    private void refreshIfStale() {
        if (Instant.now().isBefore(loadedAt.plus(TTL))) {
            return;
        }
        synchronized (this) {
            if (Instant.now().isBefore(loadedAt.plus(TTL))) {
                return;
            }
            Map<String, UUID> d = new HashMap<>();
            jdbc.sql("SELECT d.domain, d.college_id FROM college_domain d JOIN college c ON c.id = d.college_id WHERE c.active")
                    .query(rs -> {
                        d.put(rs.getString("domain"), rs.getObject("college_id", UUID.class));
                    });
            Map<UUID, ZoneId> z = new HashMap<>();
            jdbc.sql("SELECT id, timezone FROM college").query(rs -> {
                z.put(rs.getObject("id", UUID.class), ZoneId.of(rs.getString("timezone")));
            });
            domains = Map.copyOf(d);
            zones = Map.copyOf(z);
            loadedAt = Instant.now();
        }
    }
}
