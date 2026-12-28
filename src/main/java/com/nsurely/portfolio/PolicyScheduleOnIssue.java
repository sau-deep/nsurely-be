package com.nsurely.portfolio;

import com.nsurely.integration.DomainEvent;
import com.nsurely.integration.DomainEventHandler;
import com.nsurely.integration.Events;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Generates the policy schedule PDF once a policy is issued (spec 01 BR-60), after the payment has committed. */
@Component
public class PolicyScheduleOnIssue implements DomainEventHandler {

    private final PolicyDocumentService documents;

    public PolicyScheduleOnIssue(PolicyDocumentService documents) {
        this.documents = documents;
    }

    @Override
    public String name() {
        return "documents.policy-schedule";
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(Events.POLICY_ISSUED);
    }

    @Override
    public void handle(DomainEvent event) {
        documents.issueOnActivation(event.aggregateRef());
    }
}
