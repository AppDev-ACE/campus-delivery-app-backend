package com.example.delivery_backend.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/** Logs pushes instead of sending them, until a Firebase service account is configured. Never logs tokens. */
public class LoggingPushSender implements PushSender {

    private static final Logger log = LoggerFactory.getLogger(LoggingPushSender.class);

    @Override
    public void sendToDevices(List<Device> devices, String channel, String title, String body, String collapseKey,
                              Map<String, Object> data) {
        log.info("[push] {} device(s) channel={} title=\"{}\" body=\"{}\" collapse={}", devices.size(), channel, title, body,
                collapseKey);
    }

    @Override
    public void sendToTopic(String topic, String title, String body, Map<String, Object> data) {
        log.info("[push] topic={} title=\"{}\" body=\"{}\"", topic, title, body);
    }

    @Override
    public void sendIosLiveActivity(LiveActivity activity, List<ActivityToken> tokens, ActivityEvent event) {
        log.info("[live-activity] ios {} token(s) event={} stage={} \"{}\"", tokens.size(), event.wire, activity.stage(),
                activity.stageTitle());
    }

    @Override
    public void sendAndroidLiveActivity(LiveActivity activity, List<Device> devices) {
        log.info("[live-activity] android {} device(s) stage={} \"{}\" end={}", devices.size(), activity.stage(),
                activity.stageTitle(), activity.end());
    }
}
