package com.example.delivery_backend.notification;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class AlertSenderTest {

    private final JavaMailSender mail = mock(JavaMailSender.class);

    @Test
    void emailsTheTeam() {
        new AlertSender(mail, "from@example.com", "team@example.com").send("order-1", "Issue DAMAGED reported");

        ArgumentCaptor<SimpleMailMessage> sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mail).send(sent.capture());
        assertArrayEquals(new String[]{"team@example.com"}, sent.getValue().getTo());
        assertTrue(sent.getValue().getText().contains("Issue DAMAGED reported"));
        assertTrue(sent.getValue().getText().contains("order-1"));
    }

    @Test
    void onlyLogsWithoutAnAddress() {
        new AlertSender(mail, "", "").send("order-1", "reason");
        verifyNoInteractions(mail);
    }

    @Test
    void aFailedSendReachesTheOutboxSoItRetries() {
        doThrow(new MailSendException("down")).when(mail).send(any(SimpleMailMessage.class));
        AlertSender alerts = new AlertSender(mail, "from@example.com", "team@example.com");
        assertThrows(MailSendException.class, () -> alerts.send("order-1", "reason"));
    }
}
