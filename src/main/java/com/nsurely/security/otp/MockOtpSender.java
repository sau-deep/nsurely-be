package com.nsurely.security.otp;

import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * NS-SH11-001: the mock SMS / e-mail provider for one-time codes, registered when {@code nsurely.otp.sender=MOCK}. It
 * stands in for the insurer's messaging provider (an external service): each code is "delivered" into the mock
 * provider's outbox ({@code int_mock_message}) with a provider message id, where an operator can read it in a test
 * installation. A real provider replaces this bean. In the dev and demo profiles the fixed demo code is used and no
 * sender is called.
 */
@Component
@ConditionalOnProperty(name = "nsurely.otp.sender", havingValue = "MOCK")
public class MockOtpSender implements OneTimeCodeSender {

    private final JdbcTemplate jdbc;

    public MockOtpSender(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void send(OneTimeCodes.Purpose purpose, String destination, String code) {
        String channel = destination.contains("@") ? "EMAIL" : "SMS";
        jdbc.update("insert into int_mock_message (provider_message_id, channel, destination, purpose, body, created_at)"
                        + " values (?, ?, ?, ?, ?, ?)", "MOCK-" + UUID.randomUUID(), channel, destination,
                purpose.name(), "Your nsurely verification code is " + code + ". It expires shortly; never share it.",
                LocalDateTime.now());
    }
}
