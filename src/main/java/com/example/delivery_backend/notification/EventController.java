package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@V1Api
@RestController
public class EventController {
    private final EventStreams streams;

    public EventController(EventStreams streams) {
        this.streams = streams;
    }

    @GetMapping(path = "/v1/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> subscribe(AuthPrincipal principal) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .cacheControl(CacheControl.noStore().cachePrivate().noTransform())
                .header("X-Accel-Buffering", "no")
                .body(streams.open(principal.userId(), principal.collegeId(), principal.token().expiresAt()));
    }
}
