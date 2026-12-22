package com.example.delivery_backend.notification;

import com.example.delivery_backend.college.CampusService;
import com.example.delivery_backend.college.Location;
import com.example.delivery_backend.common.Ids;
import com.example.delivery_backend.delivery.RequestRow;
import com.example.delivery_backend.me.UserRepository;
import com.example.delivery_backend.me.UserRow;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Turns lifecycle events into outbox rows: pushes, Live Activity stages and agent broadcasts (PLANS/07 §3).
 * Payloads carry first names and campus point names only, never phone, email, room or the handover OTP.
 */
@Component
public class Notifier {

    private final Outbox outbox;
    private final CampusService campus;
    private final UserRepository users;

    public Notifier(Outbox outbox, CampusService campus, UserRepository users) {
        this.outbox = outbox;
        this.campus = campus;
        this.users = users;
    }

    public void opened(RequestRow r) {
        opened(r, "Looking for an agent…", "We've told agents near " + pickup(r));
    }

    public void pickupReopened(RequestRow r) {
        opened(r, "Finding another agent", "Pickup wasn't confirmed in time. Your order is open to other agents.");
    }

    private void opened(RequestRow r, String title, String body) {
        push(r.requesterId(), r, "order_updates", title, body);
        liveActivity(r, 1, r.reopenCount() > 0 ? "Finding another agent" : "Finding an agent",
                null, false, false, null, null);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("requestId", r.id());
        summary.put("category", r.category().name());
        summary.put("pickup", pickup(r));
        summary.put("drop", drop(r));
        summary.put("earnPaise", r.agentSharePaise());
        summary.put("title", "New " + r.category().name().toLowerCase() + " request");
        summary.put("body", pickup(r) + " → " + drop(r) + " · earn " + rupees(r.agentSharePaise()));
        outbox.add(Outbox.BROADCAST_NEW_REQUEST, "request", r.id(),
                Map.of("collegeId", r.collegeId(), "excludeUserIds", r.excludedAgentIds(), "requester", r.requesterId(),
                        "summary", summary));
    }

    public void accepted(RequestRow r) {
        String agent = firstName(r.agentId());
        push(r.requesterId(), r, "order_updates", agent + " is picking up your order", pickup(r) + " → " + drop(r));
        // The one event that may put the card up: the requester sees it from the moment an agent takes the order.
        liveActivity(r, 2, "Agent assigned", agent, true, false, agent + " is picking up your order",
                pickup(r) + " → " + drop(r));
        outbox.add(Outbox.BROADCAST_TAKEN, "request", r.id(), Map.of("collegeId", r.collegeId(), "requestId", r.id()));
    }

    public void topupRequested(RequestRow r) {
        push(r.requesterId(), r, "order_updates", "Bill is " + rupees(r.topupPaise()) + " higher",
                "Approve the extra amount so " + firstName(r.agentId()) + " can buy your order");
        push(r.agentId(), r, "order_updates", "Waiting for approval", "The requester has been asked to approve the bill");
        liveActivity(r, 2, "Approve the bill", firstName(r.agentId()), false, false, "Bill needs your approval",
                "Open the app to approve or decline");
    }

    /** The requester paid the higher bill: the order is back with the same agent, who can now buy it. */
    public void topupPaid(RequestRow r) {
        String agent = firstName(r.agentId());
        push(r.requesterId(), r, "order_updates", "Extra amount paid", agent + " is buying your order at " + pickup(r));
        push(r.agentId(), r, "order_updates", "Bill approved", "Buy the order, then confirm pickup");
        // Same card, same stage: never a second start, and the order was never open to other agents.
        liveActivity(r, 2, "Agent assigned", agent, false, false, "Extra amount paid", agent + " is buying your order");
    }

    public void pickupReminder(RequestRow r) {
        push(r.agentId(), r, "order_updates", "Pickup reminder",
                "Open the delivery to confirm pickup or tell the requester you're delayed.");
    }

    public void pickupDelayed(RequestRow r) {
        push(r.requesterId(), r, "order_updates", "Pickup is delayed",
                "Your agent has asked for five more minutes to pick up your order.");
        liveActivity(r, 2, "Pickup delayed", firstName(r.agentId()), false, false, null, null);
    }

    public void pickupAssignmentEnded(RequestRow r, UUID formerAgent) {
        push(formerAgent, r, "order_updates", "Pickup window ended",
                "Your assignment ended because pickup wasn't confirmed in time.");
    }

    public void pickedUp(RequestRow r) {
        String agent = firstName(r.agentId());
        push(r.requesterId(), r, "order_updates", "Order picked up", agent + " is on the way from " + pickup(r));
        liveActivity(r, 3, "On the way", agent, false, false, "Order picked up", agent + " is on the way to " + drop(r));
    }

    public void arrived(RequestRow r) {
        String agent = firstName(r.agentId());
        push(r.requesterId(), r, "order_updates", agent + " has arrived", agent + " is at " + drop(r)
                + ". Open the app for your code");
        liveActivity(r, 4, "Arrived", agent, false, false, agent + " has arrived", "Open the app for your code");
    }

    public void delivered(RequestRow r, long agentEarnedPaise) {
        String agent = firstName(r.agentId());
        push(r.requesterId(), r, "order_updates", "Order delivered", agent + " delivered your order to " + drop(r));
        push(r.agentId(), r, "order_updates", rupees(agentEarnedPaise) + " earned", "Settles after the hold window");
        liveActivity(r, 4, "Delivered", agent, false, true, "Order delivered", agent + " delivered your order");
    }

    /** Separate from the delivered push, and later, so the requester has had time to open what they ordered. */
    public void askForRating(RequestRow r, Instant at) {
        outbox.addAt(Outbox.RATING_REMINDER, "request", r.id(), payload(r.requesterId(), r, "order_updates", "RATE_AGENT",
                "How was your delivery?", firstName(r.agentId()) + " brought your order. Tap to rate them and leave feedback.",
                "rate_" + r.id(), null), at);
    }

    public void reopened(RequestRow r) {
        push(r.requesterId(), r, "order_updates", "Agent couldn't make it", "Finding another agent");
        liveActivity(r, 1, "Finding another agent", null, false, false, "Agent couldn't make it", "Finding another agent");
    }

    public void cancelled(RequestRow r, long refundPaise, boolean byRequester) {
        String body = refundPaise > 0 ? rupees(refundPaise) + " refund initiated" : "No payment was taken";
        if (!byRequester) {
            push(r.requesterId(), r, "order_updates", "Order cancelled", body);
        }
        if (r.agentId() != null && byRequester) {
            push(r.agentId(), r, "order_updates", "Request cancelled by requester", pickup(r) + " → " + drop(r));
        }
        liveActivity(r, 0, "Cancelled", null, false, true, null, null);
        outbox.add(Outbox.BROADCAST_TAKEN, "request", r.id(), Map.of("collegeId", r.collegeId(), "requestId", r.id()));
    }

    public void expired(RequestRow r) {
        push(r.requesterId(), r, "order_updates", "No agent found", "Full refund of " + rupees(r.totalPaise()) + " initiated");
        liveActivity(r, 0, "No agent found", null, false, true, null, null);
        outbox.add(Outbox.BROADCAST_TAKEN, "request", r.id(), Map.of("collegeId", r.collegeId(), "requestId", r.id()));
    }

    public void disputed(RequestRow r, String reason) {
        push(r.requesterId(), r, "order_updates", "Support is looking into your order", reason);
        if (r.agentId() != null) {
            push(r.agentId(), r, "order_updates", "Support is looking into this order", reason);
        }
        liveActivity(r, 0, "Closed", null, false, true, null, null);
        opsAlert(r.id(), reason);
    }

    public void resolved(RequestRow r, String outcome) {
        push(r.requesterId(), r, "order_updates", "Your issue was resolved", outcome);
        if (r.agentId() != null) {
            push(r.agentId(), r, "order_updates", "Order issue resolved", outcome);
        }
        liveActivity(r, 0, "Closed", null, false, true, null, null);
    }

    public void lateCaptureRefunded(RequestRow r, long amountPaise) {
        push(r.requesterId(), r, "order_updates", "Payment received late, refunded", rupees(amountPaise) + " refund initiated");
    }

    public void chatMessage(RequestRow r, UUID recipientId, UUID messageId, String senderFirstName, String body) {
        outbox.add(Outbox.REALTIME, "request", r.id(), Map.of(
                "kind", "chat.message", "requestId", r.id(), "id", messageId,
                "requesterId", r.requesterId(), "agentId", r.agentId()));
        int characters = body.codePointCount(0, body.length());
        String preview = characters > 80 ? body.substring(0, body.offsetByCodePoints(0, 80)) + "…" : body;
        outbox.add(Outbox.PUSH, "request", r.id(),
                payload(recipientId, r, "chat", "CHAT", senderFirstName, preview, "chat_" + messageId, messageId));
    }

    public void kycChanged(UUID agentUserId, String kycStatus) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", agentUserId);
        p.put("channel", "order_updates");
        p.put("title", "ACTIVATED".equals(kycStatus) ? "You're ready to deliver" : "Agent verification update");
        p.put("body", "Status: " + kycStatus.toLowerCase().replace('_', ' '));
        p.put("data", Map.of("type", "KYC", "kycStatus", kycStatus));
        outbox.add(Outbox.PUSH, "user", agentUserId, p);
    }

    public void opsAlert(UUID requestId, String reason) {
        outbox.add(Outbox.OPS_ALERT, "request", requestId, Map.of("requestId", requestId, "reason", reason));
    }

    private void push(UUID userId, RequestRow r, String channel, String title, String body) {
        if (userId == null) {
            return;
        }
        outbox.add(Outbox.PUSH, "request", r.id(),
                payload(userId, r, channel, "REQUEST_UPDATE", title, body, "req_" + r.id(), null));
    }

    /** type and role tell the app which screen a tap opens: the same order is a different page for each side. */
    private static Map<String, Object> payload(UUID userId, RequestRow r, String channel, String type, String title,
                                               String body, String collapseKey, UUID chatMessageId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", userId);
        p.put("channel", channel);
        p.put("title", title);
        p.put("body", body);
        p.put("collapseKey", collapseKey);
        Map<String, Object> data = new LinkedHashMap<>(Map.of("type", type, "requestId", r.id().toString(),
                "status", r.status(), "version", r.version()));
        if (userId.equals(r.requesterId())) {
            data.put("role", "REQUESTER");
        } else if (userId.equals(r.agentId())) {
            data.put("role", "AGENT");
        }
        if (chatMessageId != null) {
            data.put("chatMessageId", chatMessageId.toString());
        }
        p.put("data", data);
        return p;
    }

    /**
     * The requester's order card (iOS Live Activity, Android Live Update). Agents never get one.
     *
     * @param start whether this event may create the card; only an agent taking the order does
     */
    private void liveActivity(RequestRow r, int stage, String stageTitle, String agentFirstName, boolean start,
                              boolean end, String alertTitle, String alertBody) {
        outbox.add(Outbox.LIVE_ACTIVITY, "request", r.id(),
                activityPayload(r, stage, stageTitle, agentFirstName, start, end, alertTitle, alertBody));
    }

    /** A newly filed update token may have missed a transition while the device obtained the token. */
    public void catchUpActivity(RequestRow r, UUID tokenId) {
        int stage;
        String title;
        boolean end = false;
        switch (r.status()) {
            case "OPEN" -> { stage = 1; title = "Finding another agent"; }
            case "ACCEPTED" -> { stage = 2; title = r.pickupDelayReason() == null ? "Agent assigned" : "Pickup delayed"; }
            case "AWAITING_TOPUP" -> { stage = 2; title = "Approve the bill"; }
            case "PICKED_UP" -> { stage = r.arrivedAt() == null ? 3 : 4; title = stage == 3 ? "On the way" : "Arrived"; }
            case "DELIVERED" -> { stage = 4; title = "Delivered"; end = true; }
            default -> { stage = 0; title = "Closed"; end = true; }
        }
        var payload = activityPayload(r, stage, title, r.agentId() == null ? null : firstName(r.agentId()),
                false, end, null, null);
        payload.put("updateTokenId", tokenId);
        outbox.add(Outbox.LIVE_ACTIVITY, "request", r.id(), payload);
    }

    private Map<String, Object> activityPayload(RequestRow r, int stage, String stageTitle, String agentFirstName,
                                                boolean start, boolean end, String alertTitle, String alertBody) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("requestId", r.id());
        p.put("userId", r.requesterId());
        p.put("shortId", Ids.shortId(r.id()));
        p.put("stage", stage);
        p.put("stageTitle", stageTitle);
        p.put("agentFirstName", agentFirstName);
        p.put("pickupName", pickup(r));
        p.put("dropName", drop(r));
        p.put("start", start);
        p.put("end", end);
        p.put("alertTitle", alertTitle);
        p.put("alertBody", alertBody);
        p.put("ts", r.updatedAt().getEpochSecond());
        p.put("version", r.version());
        return p;
    }

    private String pickup(RequestRow r) {
        return campus.location(r.pickupLocationId()).map(Location::name).orElse("pickup");
    }

    private String drop(RequestRow r) {
        return campus.location(r.dropLocationId()).map(Location::name).orElse("drop");
    }

    private String firstName(UUID userId) {
        return userId == null ? "Your agent" : users.byId(userId).map(UserRow::firstName).orElse("Your agent");
    }

    public static String rupees(long paise) {
        return String.format("₹%d.%02d", paise / 100, paise % 100);
    }
}
