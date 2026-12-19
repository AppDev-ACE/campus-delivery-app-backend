package com.example.delivery_backend.college;

import com.example.delivery_backend.common.ApiException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Campus points and the walking-distance matrix (PLANS/04 §2). Distances are stored once per unordered
 * pair (from_id < to_id). The matrix is cached in memory per college and dropped whenever an admin edits it.
 */
@Service
public class CampusService {

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;
    private final Map<UUID, Map<String, Integer>> matrixCache = new ConcurrentHashMap<>();

    public CampusService(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    public record LocationsChanged(UUID collegeId) {
    }

    public void locationsChanged(UUID collegeId) {
        events.publishEvent(new LocationsChanged(collegeId));
    }

    public List<Location> locations(UUID collegeId, boolean activeOnly) {
        return jdbc.sql("SELECT * FROM campus_location WHERE college_id = :c" + (activeOnly ? " AND active" : "")
                        + " ORDER BY zone, sort_order, name")
                .param("c", collegeId).query(Location.MAPPER).list();
    }

    public Map<UUID, Location> locationsById(Set<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        return jdbc.sql("SELECT * FROM campus_location WHERE id IN (:ids)")
                .param("ids", ids).query(Location.MAPPER).list().stream()
                .collect(Collectors.toMap(Location::id, location -> location));
    }

    public Optional<Location> location(UUID id) {
        return jdbc.sql("SELECT * FROM campus_location WHERE id = :id").param("id", id).query(Location.MAPPER).optional();
    }

    /** A location of this college that is active (and usable for pickup/drop as asked), else 422. */
    public Location requireUsable(UUID collegeId, UUID locationId, boolean forPickup) {
        Location l = location(locationId).filter(x -> x.collegeId().equals(collegeId) && x.active())
                .orElseThrow(() -> ApiException.unprocessable("LOCATION_NOT_FOUND", "Unknown campus point"));
        if (forPickup ? !l.isPickup() : !l.isDrop()) {
            throw ApiException.unprocessable("LOCATION_NOT_ALLOWED",
                    l.name() + " can't be used as a " + (forPickup ? "pickup" : "drop") + " point");
        }
        return l;
    }

    /**
     * GPS destinations must be within walking reach of a configured drop point.
     * The nearest point supplies the area's entry restrictions and walking route.
     */
    public Location requireNearbyDrop(UUID collegeId, Coordinates coordinates) {
        final int maxOffsetMeters = 150;
        return locations(collegeId, true).stream()
                .filter(l -> l.isDrop() && l.lat() != null && l.lng() != null)
                .min(Comparator.comparingDouble(coordinates::metersTo))
                .filter(l -> coordinates.metersTo(l) <= maxOffsetMeters)
                .orElseThrow(() -> ApiException.unprocessable("DROP_OUTSIDE_CAMPUS",
                        "Choose a listed campus area or try again near a campus drop point"));
    }

    /** Walking metres between two points, or empty if the route isn't in the matrix (→ ROUTE_NOT_SUPPORTED). */
    public Optional<Integer> distance(UUID collegeId, UUID a, UUID b) {
        if (a.equals(b)) {
            return Optional.empty();
        }
        Map<String, Integer> matrix = matrixCache.computeIfAbsent(collegeId, this::loadMatrix);
        return Optional.ofNullable(matrix.get(key(a, b)));
    }

    public void invalidateDistances(UUID collegeId) {
        matrixCache.remove(collegeId);
    }

    private Map<String, Integer> loadMatrix(UUID collegeId) {
        Map<String, Integer> m = new HashMap<>();
        jdbc.sql("""
                SELECT d.from_id, d.to_id, d.walking_m FROM location_distance d
                JOIN campus_location f ON f.id = d.from_id
                WHERE f.college_id = :c""")
                .param("c", collegeId)
                .query(rs -> {
                    m.put(key(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), rs.getInt(3));
                });
        return Map.copyOf(m);
    }

    static String key(UUID a, UUID b) {
        return a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
    }

    /** Postgres compares uuids bytewise (unsigned); Java's UUID.compareTo is signed. Order pairs the way the CHECK does. */
    public static UUID[] ordered(UUID a, UUID b) {
        return unsignedCompare(a, b) < 0 ? new UUID[]{a, b} : new UUID[]{b, a};
    }

    static int unsignedCompare(UUID a, UUID b) {
        int c = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return c != 0 ? c : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    }
}
