package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.integration.OutboxDispatcher;
import com.nsurely.support.ModuleTestUsers;
import jakarta.persistence.EntityManager;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The engineering gaps still open after the 28 Nov 2026 audit: organisation parties, policy and claim migration,
 * billing frequency, portfolio scope, claim benefit lines, a rider endorsement, commission splits, cover episodes
 * and a group-scheme cession.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-round13")
@AutoConfigureMockMvc
class RoundThirteenGapsApiTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    Outbox outbox;
    @Autowired
    OutboxDispatcher dispatcher;
    @Autowired
    EntityManager em;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void provisionModuleUsers() {
        ModuleTestUsers.provision(jdbc);
    }

    @Test
    void anOrganisationIsAPartyAndAPersonCannotUseItsRegistration() throws Exception {
        mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Acme Life Ltd\",\"email\":\"acme-life@example.com\",\"phone\":\"+267 71 200 001\","
                                + "\"partyKind\":\"ORGANISATION\",\"poiType\":\"Registration\",\"poiNumber\":\"BW2024CO12345\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.partyKind").value("ORGANISATION"))
                .andExpect(jsonPath("$.poiType").value("Registration"));
        mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Not A Company\",\"email\":\"not-a-company@example.com\",\"phone\":\"+267 71 200 002\","
                                + "\"poiType\":\"Registration\",\"poiNumber\":\"BW2024CO99999\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void legacyPoliciesAndClaimsLoadAfterTheirCustomerAndOpenACoverEpisode() throws Exception {
        String customerBatch = stage("admin", "CUSTOMER", "CUST-R13",
                "[{\"legacyId\":\"R13-C\",\"name\":\"Legacy Holder\",\"email\":\"r13-holder@example.com\","
                        + "\"phone\":\"+267 71 300 001\"}]");
        mockMvc.perform(post("/migration/batches/" + customerBatch + "/commit").with(signedIn("secadmin", "password")))
                .andExpect(jsonPath("$.reconciliation.loaded").value(1));
        String policyBatch = stage("admin", "POLICY", "POL-R13",
                "[{\"legacyId\":\"R13-P\",\"customerLegacyId\":\"R13-C\",\"product\":\"Tap Cover\",\"sumAssured\":\"10000\","
                        + "\"premium\":\"50\",\"status\":\"Active\",\"inceptionDate\":\"2024-01-01\"}]");
        String policy = JsonPath.read(mockMvc.perform(post("/migration/batches/" + policyBatch + "/commit")
                        .with(signedIn("secadmin", "password")))
                .andExpect(jsonPath("$.reconciliation.loaded").value(1))
                .andReturn().getResponse().getContentAsString(), "$.rows[0].targetRef");
        mockMvc.perform(get("/portfolio/policies/" + policy + "/cover-episodes").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].coverStatus").value("IN_COVER"))
                .andExpect(jsonPath("$[0].contractStatus").value("Active"));
        String claimBatch = stage("admin", "CLAIM", "CLM-R13",
                "[{\"legacyId\":\"R13-CL\",\"policyLegacyId\":\"R13-P\",\"claimType\":\"Death\",\"amount\":\"8000\","
                        + "\"status\":\"Closed\"}]");
        String claim = JsonPath.read(mockMvc.perform(post("/migration/batches/" + claimBatch + "/commit")
                        .with(signedIn("secadmin", "password")))
                .andExpect(jsonPath("$.reconciliation.loaded").value(1))
                .andReturn().getResponse().getContentAsString(), "$.rows[0].targetRef");
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/benefit-lines"), "admin",
                        "{\"benefit\":\"Funeral\",\"amount\":\"5000\",\"payeeName\":\"Legacy Holder\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].benefit").value("Funeral"))
                .andExpect(jsonPath("$[0].payeeName").value("Legacy Holder"));
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/benefit-lines"), "admin",
                        "{\"benefit\":\"Extra\",\"amount\":\"4000\"}"))
                .andExpect(status().isUnprocessableEntity());

        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements/preview"), "admin",
                        "{\"type\":\"RIDER\",\"riderCode\":\"ADB\",\"monthlyPremium\":\"15.00\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("RIDER"))
                .andExpect(jsonPath("$.route").value("UNDERWRITING"));
        String customer = JsonPath.read(mockMvc.perform(get("/migration/external-ids")
                        .param("system", "LEGACY-R13").param("externalId", "R13-C").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString(), "$[0].entityRef");
        mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"), "admin",
                        "{\"type\":\"BENEFICIARY\",\"fullName\":\"Legacy Holder\",\"relationship\":\"Self\","
                                + "\"partyRef\":\"" + customer + "\",\"reason\":\"Link the beneficiary to the party\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"));
    }

    @Test
    void aScopedAssessorSeesOnlyThatCustomersClaims() throws Exception {
        String kept = customer("Scoped Kept", "scoped-kept@example.com");
        String hidden = customer("Scoped Hidden", "scoped-hidden@example.com");
        String keptPolicy = migratedPolicy("SCOPE-K", kept, "SCOPE-PK");
        String hiddenPolicy = migratedPolicy("SCOPE-H", hidden, "SCOPE-PH");
        String keptClaim = migratedClaim("SCOPE-CK", keptPolicy, "SCOPE-CLK");
        String hiddenClaim = migratedClaim("SCOPE-CH", hiddenPolicy, "SCOPE-CLH");
        mockMvc.perform(json(post("/portfolio-scopes"), "admin",
                        "{\"username\":\"assessor\",\"kind\":\"CUSTOMER\",\"ref\":\"" + kept + "\"}"))
                .andExpect(status().isOk());
        String visible = mockMvc.perform(get("/portfolio/claims").with(signedIn("assessor", "password")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(visible).contains(keptClaim).doesNotContain(hiddenClaim);
        mockMvc.perform(get("/portfolio/claims/" + keptClaim + "/financials").with(signedIn("assessor", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/claims/" + hiddenClaim + "/financials").with(signedIn("assessor", "password")))
                .andExpect(status().isNotFound());
        // NS-SH11-002: a desk user with no portfolio row sees nothing. Existing roles keep an explicit ALL grant.
        jdbc.update("insert into app_user (username, password, enabled) "
                + "select 'noscope', password, TRUE from app_user where username = 'assessor' "
                + "and not exists (select 1 from app_user x where x.username = 'noscope')");
        jdbc.update("insert into app_user_role (user_id, role_id) "
                + "select noscope.id, ar.role_id from app_user noscope "
                + "join app_user assessor on assessor.username = 'assessor' "
                + "join app_user_role ar on ar.user_id = assessor.id "
                + "where noscope.username = 'noscope' "
                + "and not exists (select 1 from app_user_role x where x.user_id = noscope.id)");
        mockMvc.perform(get("/portfolio/claims").with(signedIn("noscope", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(get("/portfolio/claims/" + keptClaim + "/financials").with(signedIn("noscope", "password")))
                .andExpect(status().isNotFound());
        String all = mockMvc.perform(get("/portfolio/claims").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        assertThat(all).contains(keptClaim).contains(hiddenClaim);
    }

    @Test
    void quarterlyBillingIsAcceptedAndAGroupInvoiceIsCededWhenATreatyCoversIt() throws Exception {
        mockMvc.perform(json(post("/group/schemes"), "admin",
                        "{\"name\":\"Quarterly Audit Scheme\",\"sector\":\"Mining\",\"inceptionDate\":\"2026-01-01\","
                                + "\"renewalDate\":\"2027-01-01\",\"billingFrequency\":\"QUARTERLY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scheme.billingFrequency").value("QUARTERLY"));
        mockMvc.perform(get("/group/member-arrears").with(signedIn("admin", "password")))
                .andExpect(status().isOk());

        String treaty = JsonPath.read(mockMvc.perform(json(post("/reinsurance/treaties"), "reinsurance",
                        "{\"name\":\"Group Life QS round 13\",\"reinsurer\":\"Test Re\",\"treatyType\":\"QUOTA_SHARE\","
                                + "\"products\":\"Group Life\",\"cededPercent\":25,\"effectiveFrom\":\"2020-01-01\","
                                + "\"effectiveTo\":\"2035-12-31\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/reinsurance/treaties/" + treaty + "/approve").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        tx.executeWithoutResult(status -> outbox.publish(Events.SCHEME_INVOICE_ISSUED, "GIN-R13",
                Map.of("schemeRef", "SCH-R13", "product", "Group Life", "invoiceRef", "GIN-R13", "amount", "100.00",
                        "period", "2026-01"), "admin"));
        dispatcher.dispatch();
        Long cessions = tx.execute(status -> em.createQuery(
                "select count(c) from Cession c where c.policyRef = 'SCH-R13'", Long.class).getSingleResult());
        assertThat(cessions).isEqualTo(1);
    }

    @Test
    void commissionSharesMustAddToOneHundred() throws Exception {
        String customer = customer("Split Holder", "split-holder@example.com");
        String policy = migratedPolicy("SPLIT-C", customer, "SPLIT-P");
        mockMvc.perform(json(post("/distribution/commission-splits"), "admin",
                        "{\"policyRef\":\"" + policy + "\",\"effectiveFrom\":\"2024-01-01\",\"shares\":["
                                + "{\"intermediaryRef\":\"INT-00001\",\"percent\":60},"
                                + "{\"intermediaryRef\":\"INT-00002\",\"percent\":30}]}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/distribution/commission-splits"), "admin",
                        "{\"policyRef\":\"" + policy + "\",\"effectiveFrom\":\"2024-01-01\",\"shares\":["
                                + "{\"intermediaryRef\":\"INT-00001\",\"percent\":60},"
                                + "{\"intermediaryRef\":\"INT-00002\",\"percent\":40}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    private String customer(String name, String email) throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"" + name + "\",\"email\":\"" + email + "\",\"phone\":\"+267 71 400 010\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.id");
    }

    private String migratedPolicy(String legacyCustomer, String customerRef, String legacyPolicy) throws Exception {
        // The customer already exists: map it, then load the policy against that legacy id.
        mockMvc.perform(json(post("/migration/external-ids"), "admin",
                        "{\"system\":\"LEGACY-R13\",\"entityType\":\"CUSTOMER\",\"externalId\":\"" + legacyCustomer
                                + "\",\"entityRef\":\"" + customerRef + "\"}"))
                .andExpect(status().isOk());
        String batch = stage("admin", "POLICY", legacyPolicy,
                "[{\"legacyId\":\"" + legacyPolicy + "\",\"customerLegacyId\":\"" + legacyCustomer
                        + "\",\"product\":\"Tap Cover\",\"sumAssured\":\"5000\",\"premium\":\"25\",\"status\":\"Active\","
                        + "\"inceptionDate\":\"2024-06-01\"}]");
        return JsonPath.read(mockMvc.perform(post("/migration/batches/" + batch + "/commit")
                        .with(signedIn("secadmin", "password")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.rows[0].targetRef");
    }

    private String migratedClaim(String legacyClaim, String policyRef, String batchId) throws Exception {
        String batch = stage("admin", "CLAIM", batchId,
                "[{\"legacyId\":\"" + legacyClaim + "\",\"policyRef\":\"" + policyRef
                        + "\",\"claimType\":\"Death\",\"amount\":\"1000\",\"status\":\"Closed\"}]");
        return JsonPath.read(mockMvc.perform(post("/migration/batches/" + batch + "/commit")
                        .with(signedIn("secadmin", "password")))
                .andReturn().getResponse().getContentAsString(), "$.rows[0].targetRef");
    }

    private String stage(String user, String type, String batchId, String rows) throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/migration/batches"), user,
                        "{\"entityType\":\"" + type + "\",\"sourceSystem\":\"LEGACY-R13\",\"externalBatchId\":\""
                                + batchId + "\",\"rows\":" + rows + "}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.ref");
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
