package com.example.delivery_backend.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Logs pushes instead of sending them, until FCM/APNs credentials are configured. Never logs tokens. */
@Component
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
    public void sendLiveActivity(List<Device> tokens, Map<String, Object> contentState, boolean end) {
        log.info("[live-activity] {} token(s) stage={} \"{}\" end={}", tokens.size(), contentState.get("stage"),
                contentState.get("stageTitle"), end);
    }
}
