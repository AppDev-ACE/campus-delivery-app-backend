package com.example.delivery_backend.notification;

import java.util.List;
import java.util.Map;

/**
 * Delivery channel for pushes and Live Activity updates (PLANS/07). The current implementation only logs;
 * FCM HTTP v1 (Firebase service account) and APNs liveactivity pushes (.p8 key) plug in here.
 */
public interface PushSender {

    record Device(String platform, String token) {
    }

    /** Status/chat push to the given devices of one user. */
    void sendToDevices(List<Device> devices, String channel, String title, String body, String collapseKey,
                       Map<String, Object> data);

    /** One send to the college's online-agents topic (O(1) fan-out by FCM). */
    void sendToTopic(String topic, String title, String body, Map<String, Object> data);

    /** iOS Live Activity (APNs liveactivity) / Android Live Update (FCM data-only, high priority). */
    void sendLiveActivity(List<Device> tokens, Map<String, Object> contentState, boolean end);
}
