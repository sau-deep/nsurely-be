package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.common.InsurerCurrency;
import com.nsurely.common.Money;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Audit round 11 (28 Nov 2026 requirements audit): category maxima (NS-GL02-002), quote-time distribution scope and
 * sales authority (NS-IL01-001, NS-SH06-001), renewal checks on the lifecycle path (NS-GL05-006), lapse and renewal
 * notices and the claim decision review route (NS-SH09B-001, NS-SH05-004), the installation currency (NS-SH08-001),
 * and the OpenAPI description and metrics (NS-API-003, NS-NFR-007).
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-round-eleven")
@AutoConfigureMockMvc
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability(tracing = false)
class RoundElevenApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    MockMvc mockMvc;

    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.junit.jupiter.api.BeforeEach
    void users() {
        com.nsurely.support.ModuleTestUsers.provision(jdbc);
    }

    @Test
    void aCategorySalaryMultipleAboveTheProductMaximumIsRefused() throws Exception {
        String scheme = scheme();
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/categories"), "admin",
                        category("EXEC", "\"benefitBasis\":\"SALARY_MULTIPLE\",\"salaryMultiple\":12")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("above the product maximum of 10")));
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/categories"), "admin",
                        category("STAFF", "\"benefitBasis\":\"SALARY_MULTIPLE\",\"salaryMultiple\":3")))
                .andExpect(status().isOk());
    }

    @Test
    void aRateChangeRenewalRequestShowsTheRenewalChecks() throws Exception {
        String scheme = scheme();
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/categories"), "admin",
                        category("STAFF", "\"benefitBasis\":\"SALARY_MULTIPLE\",\"salaryMultiple\":2")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/group-life/schemes/" + scheme + "/impact").param("eventType", "RENEWAL")
                        .param("rateChangePercent", "5").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.renewalChecks.outstandingDocuments").isArray())
                .andExpect(jsonPath("$.renewalChecks.pendingClaims").isArray())
                .andExpect(jsonPath("$.renewalChecks.continuity").exists());
    }

    @Test
    void aQuoteOutsideTheProductsChannelsIsRefusedAtQuoteTime() throws Exception {
        String customer = customer();
        mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Individual Credit\",\"tier\":\"Standard\",\"channel\":\"DIRECT\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("is not distributed through the DIRECT channel")));
        mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Term Life\",\"tier\":\"Silver\",\"channel\":\"NOWHERE\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void anAgentsAgreementChannelsAreEnforcedAtQuoteTime() throws Exception {
        int n = SEQ.incrementAndGet();
        String agent = JsonPath.read(mockMvc.perform(json(post("/distribution/intermediaries"), "distribution",
                        "{\"name\":\"Channel Agent " + n + "\",\"type\":\"AGENT\",\"licenceNumber\":\"CH-" + n
                                + "\",\"appointmentExpiry\":\"" + LocalDate.now().plusYears(2) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        String agreement = JsonPath.read(mockMvc.perform(json(post("/distribution/agreements"), "distribution",
                        "{\"intermediaryRef\":\"" + agent + "\",\"channels\":\"BROKER\",\"clawbackMonths\":12}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/distribution/agreements/" + agreement + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String customer = customer();
        mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Term Life\",\"tier\":\"Silver\",\"channel\":\"AGENT\",\"intermediaryCode\":\""
                        + agent + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("does not cover the AGENT channel")));
        mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Term Life\",\"tier\":\"Silver\",\"channel\":\"BROKER\",\"intermediaryCode\":\""
                        + agent + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void lapseAndRenewalNoticesAndTheClaimReviewRouteAreApprovedTemplates() throws Exception {
        mockMvc.perform(get("/communications/templates").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'COVER_LAPSED_EMAIL')].status").value(hasItem("APPROVED")))
                .andExpect(jsonPath("$[?(@.code == 'COVER_LAPSED_AGENT_EMAIL')].audience").value(hasItem("INTERMEDIARY")))
                .andExpect(jsonPath("$[?(@.code == 'SCHEME_RENEWED_BROKER_EMAIL')].eventType").value(hasItem("SchemeRenewed")))
                .andExpect(jsonPath("$[?(@.code == 'CLAIM_REJECTED_EMAIL' && @.version == 2)].status").value(hasItem("APPROVED")))
                .andExpect(jsonPath("$[?(@.code == 'CLAIM_REJECTED_EMAIL' && @.version == 2)].body")
                        .value(hasItem(containsString("ask for a review"))))
                .andExpect(jsonPath("$[?(@.code == 'CLAIM_REJECTED_EMAIL' && @.version == 1)].status").value(hasItem("RETIRED")));
    }

    @Test
    void theOpenApiDescriptionAndMetricsAreForOperationsStaffOnly() throws Exception {
        mockMvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/v3/api-docs").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").exists())
                .andExpect(jsonPath("$.paths['/portfolio/quotes'].post").exists());
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/metrics").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.names").isArray());
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void moneyIsShownInTheInstallationCurrency() {
        assertThat(InsurerCurrency.code()).isEqualTo("BWP");
        assertThat(Money.display(new BigDecimal("350000"))).isEqualTo("BWP 350,000");
        assertThat(InsurerCurrency.isInstallation("bwp")).isTrue();
        assertThatThrownBy(() -> new InsurerCurrency("pula")).isInstanceOf(IllegalStateException.class);
        new InsurerCurrency("BWP"); // restore for the rest of the context
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private String scheme() throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/group/schemes"), "admin", "{\"name\":\"Round Eleven "
                        + System.nanoTime() + "\",\"sector\":\"Retail\",\"inceptionDate\":\"2026-01-01\","
                        + "\"renewalDate\":\"2027-01-01\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.scheme.ref");
    }

    private static String category(String code, String terms) {
        return "{\"code\":\"" + code + "\",\"name\":\"" + code + " category\"," + terms + ",\"freeCoverLimit\":500000,"
                + "\"ratePerMille\":1,\"minEntryAge\":18,\"maxEntryAge\":64}";
    }

    private String customer() throws Exception {
        int n = SEQ.incrementAndGet();
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Scope Client " + n + "\",\"email\":\"scope" + n + "@example.com\",\"phone\":\"+267 71 900 "
                                + String.format("%03d", n) + "\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(36) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + ref + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return ref;
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
