package com.nsurely.communication;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsurely.integration.DomainEvent;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** NS-SH09B-003, NS-UX-005: a customer's portal link opens the record the message is about, by reference only. */
class PortalDeepLinkTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static DomainEvent event(String aggregateRef, Map<String, Object> data) {
        return new DomainEvent("e-1", "ClaimPaid", aggregateRef, "c-1", LocalDateTime.now(), JSON.valueToTree(data));
    }

    @Test
    void aClaimMessageLinksToTheClaim() {
        assertThat(CommunicationService.recordLink("https://portal.example/", event("CLM-0042", Map.of())))
                .isEqualTo("https://portal.example/?open=CLM-0042");
    }

    @Test
    void anEventAboutSomethingElseLinksToThePolicyItNames() {
        assertThat(CommunicationService.recordLink("https://portal.example", event("RCP-77",
                Map.of("policyRef", "POL-10001")))).isEqualTo("https://portal.example/?open=POL-10001");
    }

    @Test
    void withoutACustomerRecordTheLinkIsThePortalHome() {
        assertThat(CommunicationService.recordLink("https://portal.example", event("BATCH-1", Map.of("note", "x"))))
                .isEqualTo("https://portal.example");
    }
}
