package com.nsurely.investment;

import com.nsurely.integration.DomainEvent;
import com.nsurely.integration.DomainEventHandler;
import com.nsurely.integration.Events;
import java.util.Set;
import org.springframework.stereotype.Component;

/** FR-226..235: a premium received for a policy with an investment allocation buys units (idempotent per receipt). */
@Component
public class InvestmentPremiumHandler implements DomainEventHandler {

    private final InvestmentService investments;

    public InvestmentPremiumHandler(InvestmentService investments) {
        this.investments = investments;
    }

    @Override
    public String name() {
        return "investment.premium-allocation";
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(Events.PREMIUM_RECEIVED);
    }

    @Override
    public void handle(DomainEvent event) {
        String policyRef = event.text("policyRef");
        if (policyRef == null || event.amount("amount") == null) {
            return;
        }
        String receipt = event.text("receiptRef") == null ? event.eventId() : event.text("receiptRef");
        investments.allocatePremium(policyRef, event.amount("amount"), event.occurredAt().toLocalDate(), receipt,
                "system");
    }
}
