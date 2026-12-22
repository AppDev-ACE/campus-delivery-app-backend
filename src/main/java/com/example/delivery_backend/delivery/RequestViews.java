package com.example.delivery_backend.delivery;

import com.example.delivery_backend.agent.AgentRepository;
import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.college.Coordinates;
import com.example.delivery_backend.college.Location;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.CryptoService;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.common.Json;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Response shaping by role (PLANS/10 §3, IDOR prevention L29). Callers who are neither the requester nor the
 * assigned agent never get here: they get 404.
 */
@Component
public class RequestViews {

    private final CampusService campus;
    private final UserRepository users;
    private final AgentRepository agents;
    private final CryptoService crypto;
    private final RequestAttachmentService attachments;
    private final AppProperties props;

    public RequestViews(CampusService campus, UserRepository users, AgentRepository agents, CryptoService crypto,
                        RequestAttachmentService attachments, AppProperties props) {
        this.campus = campus;
        this.users = users;
        this.agents = agents;
        this.crypto = crypto;
        this.attachments = attachments;
        this.props = props;
    }

    public Map<String, Object> forRequester(RequestRow r) {
        Map<String, Object> v = base(r);
        v.put("description", r.description());
        v.put("dropDetail", crypto.decrypt(r.dropDetailEncrypted()));
        v.put("parcel", parcel(r));
        v.put("fare", Map.of(
                "deliveryFeePaise", r.deliveryFeePaise(),
                "convenienceFeePaise", r.convenienceFeePaise(),
                "itemEstimatePaise", r.itemEstimatePaise(),
                "itemHoldPaise", r.itemHoldPaise(),
                "totalPaise", r.totalPaise(),
                "topupPaise", r.topupPaise(),
                "topupPaid", r.topupPaid(),
                "cancelFeePaise", r.cancelFeePaise()));
        includePickupBill(r, v);
        v.put("hasBillPhoto", v.containsKey("billPhotoId"));
        var photos = attachments.views(r);
        v.put("attachments", photos);
        v.put("canAddAttachment", attachments.canAdd(r, photos.size()));
        v.put("otpAvailable", r.otpCipher() != null && Set.of("ACCEPTED", "AWAITING_TOPUP", "PICKED_UP").contains(r.status()));
        if (r.agentId() != null) {
            v.put("agent", agentCard(r.agentId()));
            if ("PICKED_UP".equals(r.status())
                    || (props.checksPickupLocation() && RequestRow.AGENT_ACTIVE.contains(r.status()))) {
                agents.recentLocation(r.agentId(), r.acceptedAt()).ifPresent(at -> v.put("agentLocation", at));
            }
        }
        v.put("cancelReason", r.cancelReason());
        v.put("cancelledBy", r.cancelledBy());
        if ("ACCEPTED".equals(r.status()) && r.pickupDelayReason() != null) {
            v.put("pickupDelayed", true);
        } else if ("OPEN".equals(r.status()) && r.reopenCount() > 0) {
            v.put("findingReplacement", true);
        }
        return v;
    }

    /** The assigned agent: what they need for the job, the room only after pickup, never the OTP. */
    public Map<String, Object> forAgent(RequestRow r) {
        Map<String, Object> v = base(r);
        v.put("description", r.description());
        v.put("parcel", parcel(r));
        var requester = users.byId(r.requesterId());
        v.put("requesterFirstName", requester.map(UserRow::firstName).orElse("Student"));
        v.put("attachments", attachments.views(r));
        boolean afterPickup = Set.of("PICKED_UP", "DELIVERED", "DISPUTED").contains(r.status());
        v.put("dropDetail", afterPickup ? crypto.decrypt(r.dropDetailEncrypted()) : null);
        // Only if the requester chose to share it for this order, and only while it is being delivered.
        if (r.sharePhone() && RequestRow.AGENT_ACTIVE.contains(r.status())) {
            requester.ifPresent(u -> v.put("requesterPhone", u.phoneE164()));
        }
        v.put("earnPaise", r.agentSharePaise());
        v.put("itemEstimatePaise", r.itemEstimatePaise());
        v.put("itemBudgetPaise", r.itemHoldPaise() + (r.topupPaid() ? r.topupPaise() : 0));
        includePickupBill(r, v);
        v.put("topupPaise", r.topupPaise());
        v.put("topupPaid", r.topupPaid());
        v.put("pickupLocationCheckEnabled", props.checksPickupLocation());
        if ("ACCEPTED".equals(r.status()) && r.pickupDeadlineAt() != null) {
            v.put("pickupDeadlineAt", r.pickupDeadlineAt());
            v.put("pickupDelayed", r.pickupDelayReason() != null);
            v.put("pickupReminderSent", r.pickupReminderAt() == null);
        }
        return v;
    }

    private void includePickupBill(RequestRow r, Map<String, Object> view) {
        view.put("actualBillPaise", r.actualBillPaise());
        String photoId = attachments.billPhotoId(r);
        if (photoId != null) view.put("billPhotoId", photoId);
    }

    /** Feed card for any online agent: category, points, distance, earn, title, age. Nothing else. */
    public Map<String, Object> feedCard(RequestRow r, Instant now) {
        return feedCards(List.of(r), now).getFirst();
    }

    /** Resolve points and attachment presence once per page, independent of its length. */
    public List<Map<String, Object>> feedCards(List<RequestRow> rows, Instant now) {
        if (rows.isEmpty()) return List.of();
        Set<UUID> ids = new HashSet<>();
        for (RequestRow r : rows) {
            ids.add(r.pickupLocationId());
            ids.add(r.dropLocationId());
        }
        var points = campus.locationsById(ids);
        var photos = attachments.withAttachments(rows.stream().map(RequestRow::id).toList());
        return rows.stream().map(r -> feedCard(r, now, points, photos.contains(r.id()))).toList();
    }

    private Map<String, Object> feedCard(RequestRow r, Instant now, Map<UUID, Location> points, boolean hasPhotos) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", r.id());
        v.put("shortId", Ids.shortId(r.id()));
        v.put("category", r.category().name());
        v.put("title", r.title());
        v.put("sizeClass", r.sizeClass());
        v.put("pickup", point(r.pickupLocationId(), points.get(r.pickupLocationId())));
        v.put("drop", point(r.dropLocationId(), points.get(r.dropLocationId())));
        if (r.dropPinEncrypted() != null) {
            v.put("dropUsesCurrentLocation", true);
        }
        v.put("distanceM", r.distanceM());
        v.put("earnPaise", r.agentSharePaise());
        // Only that photos exist: receipts carry personal details, so the photos open after accepting.
        v.put("hasAttachments", hasPhotos);
        v.put("ageSeconds", r.openSince() == null ? 0 : Duration.between(r.openSince(), now).toSeconds());
        return v;
    }

    private Map<String, Object> base(RequestRow r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", r.id());
        v.put("shortId", Ids.shortId(r.id()));
        v.put("status", r.status());
        v.put("version", r.version());
        v.put("updatedAt", r.updatedAt());
        v.put("category", r.category().name());
        v.put("title", r.title());
        v.put("quantity", r.quantity());
        v.put("sizeClass", r.sizeClass());
        v.put("pickup", point(r.pickupLocationId()));
        v.put("drop", point(r.dropLocationId()));
        if (r.dropPinEncrypted() != null) {
            v.put("dropUsesCurrentLocation", true);
        }
        v.put("distanceM", r.distanceM());
        v.put("notes", r.notes());
        v.put("deliverBy", r.deliverBy());
        v.put("createdAt", r.createdAt());
        v.put("openSince", r.openSince());
        v.put("acceptedAt", r.acceptedAt());
        v.put("pickedUpAt", r.pickedUpAt());
        v.put("arrivedAt", r.arrivedAt());
        v.put("deliveredAt", r.deliveredAt());
        v.put("cancelledAt", r.cancelledAt());
        return v;
    }

    // Only the detail GET includes the pin. POST responses are stored for idempotent retries.
    void includeDropPin(RequestRow r, Map<String, Object> v, boolean asRequester) {
        if (!asRequester && !"PICKED_UP".equals(r.status())) {
            return;
        }
        String pin = crypto.decrypt(r.dropPinEncrypted());
        if (pin != null) {
            v.put("dropCoordinates", Json.read(pin, Coordinates.class));
        }
    }

    private Map<String, Object> parcel(RequestRow r) {
        if (r.parcelCourier() == null && r.parcelNameOnLabel() == null && r.parcelTrackingLast4() == null) {
            return null;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("courier", r.parcelCourier());
        p.put("nameOnLabel", r.parcelNameOnLabel());
        p.put("trackingLast4", r.parcelTrackingLast4());
        return p;
    }

    private Map<String, Object> agentCard(UUID agentId) {
        Map<String, Object> card = new LinkedHashMap<>();
        users.byId(agentId).ifPresent(u -> {
            card.put("firstName", u.firstName());
            card.put("photoUrl", u.photoUrl());
            card.put("maskedPhone", u.maskedPhone());
            card.put("registerNo", u.registerNo());
        });
        agents.find(agentId).ifPresent(a -> {
            card.put("ratingAvg", a.ratingAvg());
            card.put("deliveriesCount", a.deliveriesCount());
        });
        return card;
    }

    private Map<String, Object> point(UUID locationId) {
        return point(locationId, campus.location(locationId).orElse(null));
    }

    private static Map<String, Object> point(UUID id, Location location) {
        if (location == null) return Map.of("id", id);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", location.id());
        p.put("name", location.name());
        p.put("zone", location.zone());
        if (location.lat() != null && location.lng() != null) {
            p.put("lat", location.lat());
            p.put("lng", location.lng());
        }
        return p;
    }

    public String locationName(UUID id) {
        return campus.location(id).map(Location::name).orElse("");
    }
}
