package com.nsure.distribution;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.integration.OutboxDispatcher;
import com.nsure.support.ModuleTestUsers;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * NS-SH06-004, the override clause: an intermediary earns commission on business written below it in the hierarchy.
 * Covers an override paid in addition to the writing intermediary's own commission, a second tier configured through
 * the API, a clawback that takes back the override along with what it hangs off, the maximum permitted total
 * refusing a rate that would breach it, and redelivery not paying an override twice.
 */
@SuppressWarnings("unchecked")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsure-commission-overrides;DB_CLOSE_DELAY=-1",
        "nsure.integration.dispatch-delay-ms=3600000"})
@AutoConfigureMockMvc
class CommissionOverrideApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private EntityManager em;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private OutboxDispatcher dispatcher;

    @BeforeEach
    void users() {
        ModuleTestUsers.provision(jdbc);
    }

    @Test
    void anOverrideIsPaidToTheParentOnTopOfTheWritingIntermediarysOwnCommission() throws Exception {
        String parent = appoint(null);
        String writer = appoint(parent);
        String policy = pendingPolicy();
        assign(policy, writer).andExpect(status().isOk());
        pay(policy);
        dispatch();

        BigDecimal premium = premium(policy);
        List<Map<String, Object>> lines = commissions(policy);
        assertThat(lines).hasSize(2);

        // The writer keeps its full 20%: an override is additional entitlement, not a share taken out of it.
        Map<String, Object> written = lineOf(lines, writer);
        amount(written.get("amount"), percentOf(premium, "20"));
        assertThat(written.get("basis")).isEqualTo("INITIAL");

        // The parent earns the seeded tier-1 rate on the same premium, with a trace naming the tier and the writer.
        Map<String, Object> override = lineOf(lines, parent);
        amount(override.get("amount"), percentOf(premium, "2.50"));
        amount(override.get("basisAmount"), premium);
        assertThat((String) override.get("calcTrace")).contains("tier 1 override").contains("written by");
        assertThat(override.get("receiptRef")).isEqualTo(written.get("receiptRef"));
        assertThat((String) override.get("sourceEventId")).endsWith("#O1");
    }

    @Test
    void aSecondTierConfiguredThroughTheApiReachesTheGrandparentAndStopsThere() throws Exception {
        mockMvc.perform(json(post("/distribution/commission-override-rules"), "distribution",
                        "{\"product\":\"Term Life\",\"intermediaryType\":\"AGENT\",\"tier\":2,"
                                + "\"initialRatePercent\":\"1.00\",\"renewalRatePercent\":\"0.25\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tier").value(2))
                .andExpect(jsonPath("$.current").value(true));

        String top = appoint(null);
        String middle = appoint(top);
        String writer = appoint(middle);
        String policy = pendingPolicy();
        assign(policy, writer).andExpect(status().isOk());
        pay(policy);
        dispatch();

        BigDecimal premium = premium(policy);
        List<Map<String, Object>> lines = commissions(policy);
        assertThat(lines).hasSize(3);
        amount(lineOf(lines, writer).get("amount"), percentOf(premium, "20"));
        amount(lineOf(lines, middle).get("amount"), percentOf(premium, "2.50"));
        amount(lineOf(lines, top).get("amount"), percentOf(premium, "1.00"));
        assertThat((String) lineOf(lines, top).get("sourceEventId")).endsWith("#O2");
    }

    @Test
    void reversingTheReceiptTakesBackTheOverrideAsWellAsTheCommissionItHangsOff() throws Exception {
        String parent = appoint(null);
        String writer = appoint(parent);
        String policy = pendingPolicy();
        assign(policy, writer).andExpect(status().isOk());
        pay(policy);
        dispatch();
        BigDecimal premium = premium(policy);
        String receipt = (String) lineOf(commissions(policy), writer).get("receiptRef");

        String request = mockMvc.perform(json(post("/collections/receipts/" + receipt + "/reverse"), "finance",
                        "{\"kind\":\"RETURNED\",\"reason\":\"Debit returned: insufficient funds\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(json(post("/collections/reversal-requests/" + JsonPath.read(request, "$.ref") + "/approve"),
                "admin", "{}")).andExpect(status().isOk());
        dispatch();
        dispatch();

        List<Map<String, Object>> clawbacks = commissions(policy).stream()
                .filter(l -> "CLAWBACK".equals(l.get("kind"))).toList();
        assertThat(clawbacks).hasSize(2);
        amount(lineOf(clawbacks, writer).get("amount"), percentOf(premium, "20").negate());
        amount(lineOf(clawbacks, parent).get("amount"), percentOf(premium, "2.50").negate());
    }

    @Test
    void anOverrideThatWouldBreachTheMaximumPermittedTotalIsRefusedWhenTheRuleIsAdded() throws Exception {
        // Term Life pays an agent 20% initial and already carries a 2.50% tier-1 override: 90% more is over 100%.
        mockMvc.perform(json(post("/distribution/commission-override-rules"), "distribution",
                        "{\"product\":\"Term Life\",\"intermediaryType\":\"AGENT\",\"tier\":3,"
                                + "\"initialRatePercent\":\"90.00\",\"renewalRatePercent\":\"1.00\"}"))
                .andExpect(status().isUnprocessableEntity());

        // The same rule twice from one date is a conflict, not a silent second rate.
        mockMvc.perform(json(post("/distribution/commission-override-rules"), "distribution",
                        "{\"product\":\"Term Life\",\"intermediaryType\":\"BROKER\",\"tier\":4,"
                                + "\"initialRatePercent\":\"1.00\",\"renewalRatePercent\":\"0.50\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/distribution/commission-override-rules"), "distribution",
                        "{\"product\":\"Term Life\",\"intermediaryType\":\"BROKER\",\"tier\":4,"
                                + "\"initialRatePercent\":\"1.50\",\"renewalRatePercent\":\"0.50\"}"))
                .andExpect(status().isConflict());

        // Reading the rules needs no management right; adding one does.
        mockMvc.perform(get("/distribution/commission-override-rules").with(signedIn("distribution", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.tier == 1)]").isNotEmpty());
    }

    @Test
    void aRedeliveredPremiumDoesNotPayTheOverrideTwice() throws Exception {
        String parent = appoint(null);
        String writer = appoint(parent);
        String policy = pendingPolicy();
        assign(policy, writer).andExpect(status().isOk());
        pay(policy);
        dispatch();
        dispatch();
        dispatch();

        BigDecimal premium = premium(policy);
        List<Map<String, Object>> lines = commissions(policy);
        assertThat(lines).hasSize(2);
        amount(lineOf(lines, parent).get("amount"), percentOf(premium, "2.50"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private static Map<String, Object> lineOf(List<Map<String, Object>> lines, String intermediaryRef) {
        return lines.stream().filter(l -> intermediaryRef.equals(l.get("intermediaryRef"))).findFirst()
                .orElseThrow(() -> new AssertionError("No commission line for " + intermediaryRef + " in " + lines));
    }

    private void dispatch() {
        dispatcher.dispatch();
        dispatcher.dispatch();
    }

    private String appoint(String parentRef) throws Exception {
        int n = SEQ.incrementAndGet();
        return JsonPath.read(mockMvc.perform(json(post("/distribution/intermediaries"), "distribution",
                        "{\"name\":\"Override Agent " + n + "\",\"type\":\"AGENT\",\"licenceNumber\":\"OV-" + n
                                + "\",\"appointmentExpiry\":\"" + LocalDate.now().plusYears(2) + "\""
                                + (parentRef == null ? "" : ",\"parentRef\":\"" + parentRef + "\"") + "}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
    }

    private ResultActions assign(String policy, String intermediary) throws Exception {
        return mockMvc.perform(json(post("/distribution/assignments"), "distribution",
                "{\"policyRef\":\"" + policy + "\",\"intermediaryRef\":\"" + intermediary + "\"}"));
    }

    private String customer() throws Exception {
        int n = SEQ.incrementAndGet();
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Override Client " + n + "\",\"email\":\"ovclient" + n + "@example.com\","
                                + "\"phone\":\"+267 74 100 0" + (10 + n) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return customer;
    }

    private String pendingPolicy() throws Exception {
        String customer = customer();
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"Term Life\",\"amount\":20000,\"premium\":80}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    private void pay(String policy) throws Exception {
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", com.nsure.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT")).header(com.nsure.testsupport.Payments.KEY, com.nsure.testsupport.Payments.key()))
                .andExpect(status().isOk());
    }

    private BigDecimal premium(String policy) {
        return tx.execute(s -> em.createQuery("select p.premium from InsurancePolicy p where p.ref = :ref",
                BigDecimal.class).setParameter("ref", policy).getSingleResult());
    }

    private List<Map<String, Object>> commissions(String policy) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/distribution/commissions?policyRef=" + policy)
                        .with(signedIn("distribution", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$");
    }

    private static BigDecimal percentOf(BigDecimal amount, String percent) {
        return amount.multiply(new BigDecimal(percent)).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }

    private static void amount(Object actual, BigDecimal expected) {
        assertThat(new BigDecimal(String.valueOf(actual))).isEqualByComparingTo(expected);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
