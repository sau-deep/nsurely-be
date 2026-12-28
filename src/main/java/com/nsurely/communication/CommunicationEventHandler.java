package com.nsurely.communication;

import com.nsurely.integration.DomainEvent;
import com.nsurely.integration.DomainEventHandler;
import com.nsurely.integration.Events;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Turns business events into customer messages after the business transaction has committed (NS-SH09B-004).
 * Idempotent through the message dedup key, so a redelivered or replayed event creates nothing new.
 */
@Component
public class CommunicationEventHandler implements DomainEventHandler {

    private final CommunicationService communications;

    public CommunicationEventHandler(CommunicationService communications) {
        this.communications = communications;
    }

    @Override
    public String name() {
        return "communications.notify";
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(Events.POLICY_ISSUED, Events.PREMIUM_RECEIVED, Events.CLAIM_PAID, Events.SERVICE_CASE_OPENED,
                Events.CLAIM_RECEIVED, Events.CLAIM_APPROVED, Events.CLAIM_REJECTED, Events.PREMIUM_DUE_REMINDER,
                Events.EVIDENCE_REQUESTED, Events.COMMISSION_PAID, Events.LOAN_DISBURSED,
                // NS-SH09B-001: lapse and renewal notices.
                Events.COVER_LAPSED, Events.SCHEME_RENEWED,
                // SCRUM-83: an agent or broker about its own expiries.
                Events.INTERMEDIARY_EXPIRY_REMINDER, Events.INTERMEDIARY_SUSPENDED);
    }

    @Override
    public void handle(DomainEvent event) {
        communications.notifyFor(event);
    }
}
