package com.example.delivery_backend.notification;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One stage of the requester's order card (PLANS/07 §3–5): the iOS Live Activity and Dynamic Island, and the Android
 * Live Update / HyperOS island. Only first names and campus point names, never the OTP, phone or price (§4.4).
 *
 * @param start whether this event may create a card that does not exist yet: true only when an agent takes the order
 * @param end   whether this event closes the card
 */
public record LiveActivity(String requestId, String shortId, int stage, String stageTitle, String agentFirstName,
                           String pickupName, String dropName, boolean start, boolean end, long ts,
                           String alertTitle, String alertBody, Integer version) {

    /** Seconds a card may sit without an update before iOS greys it out. Orders move well within this. */
    public static final long STALE_AFTER_S = 3600;
    /** A delivered card stays on the Lock Screen this long so the requester sees it arrived (PLANS/07 §3). */
    public static final long DELIVERED_DISMISS_AFTER_S = 900;

    /** Reads an outbox LIVE_ACTIVITY payload written by {@link Notifier}. */
    public static LiveActivity from(Map<String, Object> p) {
        return new LiveActivity(String.valueOf(p.get("requestId")), str(p.get("shortId")), (int) num(p.get("stage")),
                str(p.get("stageTitle")), str(p.get("agentFirstName")), str(p.get("pickupName")), str(p.get("dropName")),
                Boolean.TRUE.equals(p.get("start")), Boolean.TRUE.equals(p.get("end")), num(p.get("ts")),
                str(p.get("alertTitle")), str(p.get("alertBody")), p.get("version") instanceof Number n ? n.intValue() : null);
    }

    /** ActivityKit ContentState: keys must match DeliveryAttributes.ContentState in the iOS widget. */
    public Map<String, Object> contentState() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("stage", stage);
        state.put("stageTitle", stageTitle == null ? "" : stageTitle);
        if (agentFirstName != null) {
            state.put("agentFirstName", agentFirstName);
        }
        state.put("updatedAt", ts);
        if (version != null) state.put("version", version);
        return state;
    }

    /** ActivityKit static attributes: keys must match DeliveryAttributes in the iOS widget. */
    public Map<String, Object> attributes() {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("requestId", requestId);
        attrs.put("shortId", shortId == null ? "" : shortId);
        attrs.put("pickupName", pickupName == null ? "" : pickupName);
        attrs.put("dropName", dropName == null ? "" : dropName);
        return attrs;
    }

    /** The Android data message: FCM data values must all be strings. */
    public Map<String, String> androidData() {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("type", "LIVE_ACTIVITY");
        data.put("requestId", requestId);
        data.put("shortId", shortId == null ? "" : shortId);
        data.put("stage", String.valueOf(stage));
        data.put("stageTitle", stageTitle == null ? "" : stageTitle);
        if (agentFirstName != null) {
            data.put("agentFirstName", agentFirstName);
        }
        data.put("pickupName", pickupName == null ? "" : pickupName);
        data.put("dropName", dropName == null ? "" : dropName);
        data.put("start", String.valueOf(start));
        data.put("end", String.valueOf(end));
        data.put("ts", String.valueOf(ts));
        if (version != null) data.put("version", version.toString());
        return data;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : o == null ? 0 : Long.parseLong(String.valueOf(o));
    }
}
