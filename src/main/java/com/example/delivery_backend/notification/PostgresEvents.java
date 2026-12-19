package com.example.delivery_backend.notification;

import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** A single LISTEN connection per API instance, never a database connection per phone. */
@Component
public class PostgresEvents {
    private static final Logger log = LoggerFactory.getLogger(PostgresEvents.class);
    private final DataSource dataSource;
    private final EventStreams streams;
    private volatile boolean stopped;
    private Thread listener;

    public PostgresEvents(DataSource dataSource, EventStreams streams) {
        this.dataSource = dataSource;
        this.streams = streams;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        listener = Thread.ofVirtual().name("postgres-events").start(this::listen);
    }

    @EventListener(ContextClosedEvent.class)
    public void stop() {
        stopped = true;
        streams.closeAll();
        if (listener != null) listener.interrupt();
    }

    private void listen() {
        while (!stopped) {
            try (Connection connection = dataSource.getConnection();
                 Statement sql = connection.createStatement()) {
                PGConnection pg = connection.unwrap(PGConnection.class);
                sql.execute("LISTEN uniearn_events");
                try {
                    while (!stopped) {
                        PGNotification[] notifications = pg.getNotifications(1000);
                        if (notifications == null) continue;
                        for (PGNotification notification : notifications) {
                            try {
                                streams.receive(notification.getParameter());
                            } catch (RuntimeException malformed) {
                                log.warn("Ignoring a malformed foreground event");
                            }
                        }
                    }
                } finally {
                    sql.execute("UNLISTEN uniearn_events");
                }
            } catch (SQLException ex) {
                if (stopped) return;
                log.warn("Lost foreground event listener, reconnecting", ex);
                streams.closeAll();
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }
}
