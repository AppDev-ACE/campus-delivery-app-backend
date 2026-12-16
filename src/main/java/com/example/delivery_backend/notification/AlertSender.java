package com.example.delivery_backend.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/**
 * Emails the team when an order needs a person to look at it. With ALERT_EMAIL_TO empty it only logs.
 * A failed send throws, so the outbox retries it.
 */
@Component
public class AlertSender {

    private static final Logger log = LoggerFactory.getLogger(AlertSender.class);

    private final JavaMailSender mail;
    private final String from;
    private final String to;

    public AlertSender(JavaMailSender mail, @Value("${spring.mail.username:}") String from,
                       @Value("${app.alerts.email-to:}") String to) {
        this.mail = mail;
        this.from = from.trim();
        this.to = to.trim();
        if (this.to.isEmpty()) {
            log.warn("ALERT_EMAIL_TO is empty: problem reports are logged but nobody is emailed.");
        }
    }

    /** The email leaves out what the student wrote; that stays behind the admin login. */
    public void send(String requestId, String reason) {
        log.warn("ALERT ops: request {}: {}", requestId, reason);
        if (to.isEmpty()) {
            return;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(to);
        message.setSubject("UniEarn: an order needs attention");
        message.setText(reason + "\n\nOrder ID: " + requestId);
        mail.send(message);
    }
}
