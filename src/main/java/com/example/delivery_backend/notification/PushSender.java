package com.example.delivery_backend.notification;

import java.util.List;
import java.util.Map;

/**
 * Delivery channel for pushes and Live Activity updates (PLANS/07). {@link PushConfig} picks FCM or log-only.
 */
public interface PushSender {

    record Device(String platform, String token) {
    }

    /** An ActivityKit token (push-to-start or per-activity) and the FCM token of the phone it belongs to. */
    record ActivityToken(String token, String deviceToken) {
    }

    /** ActivityKit push event names. */
    enum ActivityEvent {
        START("start"), UPDATE("update"), END("end");

        public final String wire;

        ActivityEvent(String wire) {
            this.wire = wire;
        }
    }

    /** Status/chat push to the given devices of one user. */
    void sendToDevices(List<Device> devices, String channel, String title, String body, String collapseKey,
                       Map<String, Object> data);

    /** One send to the college's online-agents topic (O(1) fan-out by FCM). */
    void sendToTopic(String topic, String title, String body, Map<String, Object> data);

    /** iOS Live Activity through FCM's ActivityKit support: start, update or end one card. */
    void sendIosLiveActivity(LiveActivity activity, List<ActivityToken> tokens, ActivityEvent event);

    /** Android Live Update: an FCM data-only, high-priority message the app's native service turns into the card. */
    void sendAndroidLiveActivity(LiveActivity activity, List<Device> devices);
}
