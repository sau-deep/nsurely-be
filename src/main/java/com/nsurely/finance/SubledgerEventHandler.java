package com.nsurely.finance;

import com.nsurely.integration.DomainEvent;
import com.nsurely.integration.DomainEventHandler;
import com.nsurely.integration.Events;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Posts every monetary business event to the subledger. Non-monetary events (issue, cancel, cases) are skipped. */
@Component
public class SubledgerEventHandler implements DomainEventHandler {

    static final Set<String> MONETARY = Set.of(
            Events.PREMIUM_RECEIVED, Events.UNMATCHED_RECEIPT, Events.CLAIM_PAID, Events.CREDIT_CLAIM_PAID,
            Events.SCHEME_INVOICE_ISSUED, Events.SPONSOR_RECEIPT_ALLOCATED,
            Events.COMMISSION_ACCRUED, Events.COMMISSION_REVERSED, Events.COMMISSION_PAID,
            Events.RISK_CEDED, Events.RECOVERY_RECOGNISED, Events.SUSPENSE_CLEARED, Events.PAYMENT_RETURNED,
            Events.BENEFIT_PAID, Events.PREMIUM_REFUNDED, Events.GROUP_PREMIUM_REFUNDED, Events.GROUP_CLAIM_PAID,
            // NS-SH04-005: a premium refund paid through the refund controls (ledgerAmount; zero when posted elsewhere).
            Events.REFUND_SETTLED,
            // NS-SH08-002 / NS-SH07-005: cash from the reinsurer, and an approved write-off of a recovery.
            Events.RECOVERY_RECEIVED, Events.RECOVERY_WRITTEN_OFF,
            // NS-SH08-002: billed-basis receivables and liability-basis claims; seeded NOT_POSTED (cash basis).
            Events.INVOICE_ISSUED, Events.RECEIPT_ALLOCATED, Events.CLAIM_APPROVED,
            Events.IFRS17_BEL_RECOGNISED, Events.IFRS17_RA_RECOGNISED, Events.IFRS17_CSM_RECOGNISED);

    private final Subledger subledger;

    public SubledgerEventHandler(Subledger subledger) {
        this.subledger = subledger;
    }

    @Override
    public String name() {
        return "finance.subledger";
    }

    @Override
    public Set<String> eventTypes() {
        return MONETARY;
    }

    @Override
    public void handle(DomainEvent event) {
        subledger.post(event, Subledger.SYSTEM);
    }

    /** NS-SH08-003: an event type Finance set to BLOCK refuses the business action when it could not post. */
    @Override
    public void beforePublish(String eventType, String aggregateRef, java.util.Map<String, ?> data) {
        subledger.preflight(eventType, data);
    }
}
