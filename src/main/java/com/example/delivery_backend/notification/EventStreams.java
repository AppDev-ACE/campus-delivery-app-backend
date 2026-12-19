package com.example.delivery_backend.notification;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.Json;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * One foreground stream per account. Only the small public fields below go on the
 * wire. Never forward the outbox payload or allow the client to select a channel.
 */
@Component
public class EventStreams {
    private static final Duration MAX_SESSION = Duration.ofMinutes(10);
    private static final Event END = new Event("", Map.of());
    private static final Event REPLACED = new Event("stream.replaced", Map.of());
    private final Map<UUID, Subscription> open = new ConcurrentHashMap<>();
    private final Clock clock;

    private record Event(String name, Map<String, ?> data) {
    }

    public EventStreams(Clock clock) {
        this.clock = clock;
    }

    public SseEmitter open(UUID user, UUID college, Instant tokenExpiry) {
        Instant end = clock.instant().plus(MAX_SESSION);
        if (tokenExpiry != null && tokenExpiry.isBefore(end)) {
            end = tokenExpiry;
        }
        if (!end.isAfter(clock.instant())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "TOKEN_EXPIRED", "Refresh the sign-in token");
        }
        Subscription next = new Subscription(user, college, end);
        Subscription previous = open.put(user, next);
        if (previous != null) {
            previous.close(REPLACED);
        }
        Thread.ofVirtual().name("sse-writer").start(next::write);
        return next.emitter;
    }

    // A slow phone cannot block the PostgreSQL listener or grow an unbounded queue.
    private final class Subscription {
        final UUID user;
        final UUID college;
        final Instant end;
        final ArrayBlockingQueue<Event> pending = new ArrayBlockingQueue<>(32);
        final SseEmitter emitter = new SseEmitter(MAX_SESSION.plusSeconds(10).toMillis());

        Subscription(UUID user, UUID college, Instant end) {
            this.user = user;
            this.college = college;
            this.end = end;
            emitter.onCompletion(() -> close(END));
            emitter.onTimeout(() -> close(END));
            emitter.onError(error -> close(END));
        }

        void close(Event reason) {
            open.remove(user, this);
            pending.clear();
            pending.offer(reason);
        }

        void offer(Event event) {
            if (!pending.offer(event)) {
                close(END); // reconnecting clients resync their visible resource
            }
        }

        void write() {
            try {
                emitter.send(SseEmitter.event().comment("connected"));
                while (true) {
                    long left = Duration.between(clock.instant(), end).toMillis();
                    if (left <= 0) break;
                    Event event = pending.poll(Math.min(15_000, left), TimeUnit.MILLISECONDS);
                    if (event == END || !clock.instant().isBefore(end)) break;
                    if (event == null) {
                        emitter.send(SseEmitter.event().comment("keepalive"));
                    } else {
                        emitter.send(SseEmitter.event().name(event.name()).data(event.data()));
                        if (event == REPLACED) break;
                    }
                }
                emitter.complete();
            } catch (IOException | IllegalStateException disconnected) {
                // The servlet container completes the async request on a disconnected client.
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                emitter.complete();
            } finally {
                open.remove(user, this);
            }
        }
    }

    void closeAll() {
        open.values().forEach(stream -> stream.close(END));
    }

    private void to(Object id, Event event) {
        if (id == null) return;
        Subscription stream = open.get(UUID.fromString(id.toString()));
        if (stream != null) {
            if (event == END) stream.close(END);
            else stream.offer(event);
        }
    }

    void receive(String payload) {
        Map<String, Object> p = Json.map(payload);
        switch (String.valueOf(p.get("kind"))) {
            case "order.updated" -> {
                Object id = p.get("id");
                Object version = p.get("version");
                boolean position = Boolean.TRUE.equals(p.get("locationOnly"));
                to(p.get("requesterId"), new Event("order.updated", Map.of(
                        "id", id, "version", version, "role", "REQUESTER", "locationOnly", position)));
                Event job = new Event("order.updated", Map.of("id", id, "version", version, "role", "AGENT"));
                to(p.get("agentId"), job);
                to(p.get("formerAgentId"), job);
                if (p.get("feedCollege") != null) {
                    UUID college = UUID.fromString(p.get("feedCollege").toString());
                    Event refresh = new Event("feed.changed", Map.of());
                    open.values().forEach(stream -> {
                        if (college.equals(stream.college)) stream.offer(refresh);
                    });
                }
            }
            case "chat.message" -> {
                Event message = new Event("chat.message", Map.of("requestId", p.get("requestId"), "id", p.get("id")));
                to(p.get("requesterId"), message);
                to(p.get("agentId"), message);
            }
            case "notification.new" -> to(p.get("userId"), new Event("notification.new", Map.of()));
            case "access.revoked" -> to(p.get("userId"), END);
            default -> { /* Ignore unknown messages during a rolling deployment. */ }
        }
    }
}
