package com.nsurely.distribution;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.nsurely.integration.DomainEvent;
import com.nsurely.integration.Events;
import com.nsurely.integration.OutboxDispatcher;
import com.nsurely.integration.OutboxEvent;
import com.nsurely.support.ModuleTestUsers;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.Matchers;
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
 * nsurely 04 (UI test report 2026-12-07): NS-01, NS-12, NS-21, NS-22.
 *
 * <ul>
 *   <li>NS-01: a broker-portal product that is not released yet gets its commission rule by configuration reference;
 *       the release checklist accepts the approved rule and the rule activates in the release.</li>
 *   <li>NS-12: no unilateral or back-dated rate: a proposal is approved by someone else, never starts before today,
 *       one waits at a time, and the previous rate keeps its range.</li>
 *   <li>NS-21: a product not sold through intermediaries is assigned to a broker only as an approved exception, and
 *       earns no commission otherwise (an unchecked assignment raises a commission exception).</li>
 *   <li>NS-22: the issuer neither approves nor pays, the top role does not pay, a payment needs a reference, the
 *       same payment repeated posts once, a reference is used once, and a receipt accrues commission once.</li>
 * </ul>
 */
@SuppressWarnings("unchecked")
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-commission-controls")
@AutoConfigureMockMvc
class CommissionDistributionControlsApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String RULES = """
            {"ageBasis":"LAST_BIRTHDAY","cessationAge":70,"lapseAfterMissedPremiums":2,"coolingOffDays":30,
             "refundOnCancellation":"FULL_WITHIN_COOLING_OFF","maxBeneficiaries":3}""";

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

    @Autowired
    private CommissionEventHandler handler;

    @Autowired
    private CommissionRuleService ruleService;

    @Autowired
    private ObjectMapper mapper;

    @BeforeEach
    void users() {
        ModuleTestUsers.provision(jdbc);
    }

    // ── NS-01 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns01_aBrokerProductBeingReleasedGetsAnApprovedDraftRuleThatActivatesWithTheRelease() throws Exception {
        int n = SEQ.incrementAndGet();
        String name = "QA Term Shield " + n;
        String config = create(name, "QA-TS" + n, "Broker portal");
        submit(config);
        checklist(config).andExpect(jsonPath("$.items[?(@.key == 'commission')].ok").value(false));

        // The product does not exist yet: naming it is refused, its configuration is offered instead.
        mockMvc.perform(json(post("/distribution/commission-rules"), "admin", rule("\"product\":\"" + name + "\"",
                        "BROKER", LocalDate.now())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("configuration")));
        mockMvc.perform(get("/distribution/commission-rules/products").with(signedIn("distribution", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.configRef == '" + config + "')].kind").value(Matchers.hasItem("DRAFT")))
                .andExpect(jsonPath("$[?(@.configRef == '" + config + "')].intermediated").value(Matchers.hasItem(true)));

        String proposed = mockMvc.perform(json(post("/distribution/commission-rules"), "admin",
                        rule("\"configRef\":\"" + config + "\"", "BROKER", LocalDate.now())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andExpect(jsonPath("$.awaitingRelease").value(true))
                .andExpect(jsonPath("$.product").value(name))
                .andReturn().getResponse().getContentAsString();
        int id = JsonPath.read(proposed, "$.id");
        // A rule still waiting for approval does not satisfy the checklist.
        checklist(config).andExpect(jsonPath("$.items[?(@.key == 'commission')].ok").value(false))
                .andExpect(jsonPath("$.items[?(@.key == 'commission')].detail")
                        .value(Matchers.hasItem(Matchers.containsString("waiting for approval"))));
        // NS-12 maker-checker: the maker cannot approve their own rule.
        mockMvc.perform(json(post("/distribution/commission-rules/" + id + "/approve"), "admin", "{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/distribution/commission-rules/" + id + "/approve"), "finance", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.awaitingRelease").value(true))
                .andExpect(jsonPath("$.current").value(false))
                .andExpect(jsonPath("$.approvedBy").value("finance"));
        checklist(config).andExpect(jsonPath("$.items[?(@.key == 'commission')].ok").value(true));

        // No deadlock: the release goes through and the rule is in force in the same transaction.
        approveGoldenAndRelease(config);
        mockMvc.perform(get("/distribution/commission-rules").with(signedIn("distribution", "password")))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].status").value(Matchers.hasItem("ACTIVE")))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].awaitingRelease").value(Matchers.hasItem(false)))
                .andExpect(jsonPath("$[?(@.id == " + id + ")].current").value(Matchers.hasItem(true)));
    }

    // ── NS-12 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns12_aRateIsNeverChangedByOnePersonOrBackDated() throws Exception {
        // Back-dated, as in the report (effective 2026-01-01): refused.
        mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        rule("\"product\":\"Term Life\"", "BROKER", LocalDate.now().minusDays(30))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("before today")));

        // A future rate waits for approval and changes nothing until then; one proposal at a time.
        LocalDate later = LocalDate.now().plusDays(10);
        int future = JsonPath.read(mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        rule("\"product\":\"Term Life\"", "BROKER", later)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        rule("\"product\":\"Term Life\"", "BROKER", later.plusDays(1))))
                .andExpect(status().isConflict());
        // Proposing does not give the right to approve.
        mockMvc.perform(json(post("/distribution/commission-rules/" + future + "/approve"), "distribution", "{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/distribution/commission-rules/" + future + "/approve"), "finance", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.current").value(false));
        Long inForce = tx.execute(s -> CommissionEventHandler.ruleInForce(em, "Term Life", "BROKER", LocalDate.now())
                .map(CommissionRule::getId).orElse(null));
        assertThat(inForce).isNotEqualTo((long) future);

        // A rejected date can be proposed again; a rejection needs a note.
        int rejected = JsonPath.read(mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        rule("\"product\":\"Family Funeral\"", "AGENT", LocalDate.now())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/distribution/commission-rules/" + rejected + "/reject"), "finance2", "{}"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(json(post("/distribution/commission-rules/" + rejected + "/reject"), "finance2",
                        "{\"note\":\"Rate not agreed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        int retry = JsonPath.read(mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        rule("\"product\":\"Family Funeral\"", "AGENT", LocalDate.now())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");

        // Approving after the start date passed would back-date it: refused, and the daily job reports it.
        jdbc.update("update dist_commission_rule set effective_from = ?, live_key = null where id = ?",
                LocalDate.now().minusDays(1), retry);
        mockMvc.perform(json(post("/distribution/commission-rules/" + retry + "/approve"), "finance", "{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("back-date")));
        Map<String, Object> job = ruleService.activateDue();
        assertThat((List<String>) job.get("exceptions")).anyMatch(x -> x.contains("#" + retry));

        // A rate approved for today is in force at once, and the previous rate keeps its range up to yesterday.
        Long previous = tx.execute(s -> CommissionEventHandler.ruleInForce(em, "Individual Credit", "BROKER",
                LocalDate.now()).map(CommissionRule::getId).orElseThrow());
        int today = JsonPath.read(mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        rule("\"product\":\"Individual Credit\"", "BROKER", LocalDate.now())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/distribution/commission-rules/" + today + "/approve"), "finance", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.current").value(true));
        mockMvc.perform(get("/distribution/commission-rules").with(signedIn("distribution", "password")))
                .andExpect(jsonPath("$[?(@.id == " + previous + ")].effectiveTo")
                        .value(Matchers.hasItem(LocalDate.now().minusDays(1).toString())))
                .andExpect(jsonPath("$[?(@.id == " + previous + ")].initialRatePercent").isNotEmpty());
    }

    // ── NS-21 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns21_aDirectOnlyProductIsAssignedToABrokerOnlyAsAnApprovedExceptionAndEarnsNothingOtherwise()
            throws Exception {
        int n = SEQ.incrementAndGet();
        String name = "QA Direct Shield " + n;
        String config = create(name, "QA-DS" + n, "Customer portal");
        submit(config);
        approveGoldenAndRelease(config);
        // A broker rule exists, so a missing rule is not why nothing accrues.
        int id = JsonPath.read(mockMvc.perform(json(post("/distribution/commission-rules"), "distribution",
                        rule("\"product\":\"" + name + "\"", "BROKER", LocalDate.now())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/distribution/commission-rules/" + id + "/approve"), "finance", "{}"))
                .andExpect(status().isOk());
        String broker = appoint("BROKER");

        // As in the report (POL-10844 to Mokolodi): refused, naming the channels.
        String policy = pendingPolicy(name);
        assign(policy, broker, null)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("not sold through intermediaries")));
        // As an exception it waits for a second person; nothing accrues meanwhile.
        String pending = assign(policy, broker, "Broker arranged the sale before the channel change")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.channelCheck").value("EXCEPTION"))
                .andReturn().getResponse().getContentAsString();
        pay(policy);
        dispatcher.dispatch();
        assertThat(commissions(policy)).isEmpty();
        mockMvc.perform(post("/distribution/assignments/" + JsonPath.read(pending, "$.id") + "/approve")
                        .with(signedIn("distribution", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/distribution/assignments/" + JsonPath.read(pending, "$.id") + "/approve")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.open").value(true));
        pay(policy);
        dispatcher.dispatch();
        assertThat(commissions(policy)).hasSize(1);

        // An assignment recorded before the check (no channel check) earns nothing: an exception is raised instead.
        String legacy = pendingPolicy(name);
        jdbc.update("insert into dist_policy_assignment (policy_ref, open_policy_ref, intermediary_id, effective_from,"
                + " assigned_by, assigned_at, status) select ?, ?, id, ?, 'legacy', current_timestamp, 'APPLIED'"
                + " from dist_intermediary where record_ref = ?", legacy, legacy, LocalDate.now(), broker);
        pay(legacy);
        dispatcher.dispatch();
        assertThat(commissions(legacy)).isEmpty();
        mockMvc.perform(get("/distribution/exceptions").with(signedIn("distribution", "password")))
                .andExpect(jsonPath("$[?(@.policyRef == '" + legacy + "')].reasonCode")
                        .value(Matchers.hasItem("CHANNEL_NOT_ELIGIBLE")));
    }

    // ── NS-22 ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void ns22_issuerApproverAndPayerAreThreePeopleAndAPaymentIsPostedOnce() throws Exception {
        String agent = appoint("AGENT");
        String policy = pendingPolicy("Term Life");
        assign(policy, agent, null).andExpect(status().isOk());
        pay(policy);
        dispatcher.dispatch();
        assertThat(commissions(policy)).hasSize(1);

        // A receipt accrues once even when it arrives again under a new event id.
        OutboxEvent first = tx.execute(s -> em.createQuery("select e from OutboxEvent e where e.eventType = :type"
                        + " and e.aggregateRef = :ref order by e.id asc", OutboxEvent.class)
                .setParameter("type", Events.PREMIUM_RECEIVED).setParameter("ref", policy).setMaxResults(1)
                .getSingleResult());
        DomainEvent copy = new DomainEvent(UUID.randomUUID().toString(), first.getEventType(), first.getAggregateRef(),
                first.getCorrelationId(), first.getOccurredAt(), mapper.readTree(first.getPayload()));
        tx.executeWithoutResult(s -> handler.handle(copy));
        assertThat(commissions(policy)).hasSize(1);

        // The top role takes no part in the money flow: it cannot even issue.
        mockMvc.perform(json(post("/distribution/statements"), "admin", "{\"intermediaryRef\":\"" + agent + "\"}"))
                .andExpect(status().isForbidden());
        String statement = JsonPath.read(mockMvc.perform(json(post("/distribution/statements"), "finance",
                        "{\"intermediaryRef\":\"" + agent + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/distribution/statements/" + statement + "/approve").with(signedIn("finance", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/distribution/statements/" + statement + "/approve").with(signedIn("admin", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/distribution/statements/" + statement + "/approve").with(signedIn("finance2", "password")))
                .andExpect(status().isOk());
        // The issuer cannot pay (the report: admin issued and paid); nor can the approver or the top role.
        for (String who : List.of("finance", "finance2", "admin")) {
            mockMvc.perform(json(post("/distribution/statements/" + statement + "/pay"), who,
                            "{\"paymentReference\":\"EFT-" + statement + "\"}"))
                    .andExpect(status().isForbidden());
        }
        // A third finance person pays; the reference is required, used once, and a repeat posts nothing more.
        grant("finance3");
        mockMvc.perform(json(post("/distribution/statements/" + statement + "/pay"), "finance3", "{}"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(json(post("/distribution/statements/" + statement + "/pay"), "finance3",
                        "{\"paymentReference\":\"EFT-" + statement + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.paymentReference").value("EFT-" + statement));
        mockMvc.perform(json(post("/distribution/statements/" + statement + "/pay"), "finance3",
                        "{\"paymentReference\":\"EFT-" + statement + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/distribution/statements/" + statement + "/pay"), "finance3",
                        "{\"paymentReference\":\"EFT-OTHER-" + statement + "\"}"))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select count(*) from int_outbox_event where event_type = ? and aggregate_ref = ?",
                Long.class, Events.COMMISSION_PAID, statement)).isEqualTo(1L);

        // The same reference cannot settle a second statement.
        String agent2 = appoint("AGENT");
        String policy2 = pendingPolicy("Term Life");
        assign(policy2, agent2, null).andExpect(status().isOk());
        pay(policy2);
        dispatcher.dispatch();
        String second = JsonPath.read(mockMvc.perform(json(post("/distribution/statements"), "distribution",
                        "{\"intermediaryRef\":\"" + agent2 + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/distribution/statements/" + second + "/approve").with(signedIn("finance", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/distribution/statements/" + second + "/pay"), "finance2",
                        "{\"paymentReference\":\"EFT-" + statement + "\"}"))
                .andExpect(status().isConflict());

        // Reconciliation reports the controls and never pays anything.
        mockMvc.perform(get("/distribution/reconciliation").with(signedIn("finance", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.controls.duplicateAccruals").isArray())
                .andExpect(jsonPath("$.controls.paidWithoutReference").isArray());
        mockMvc.perform(get("/distribution/statements").with(signedIn("distribution", "password")))
                .andExpect(jsonPath("$[?(@.ref == '" + second + "')].status").value(Matchers.hasItem("APPROVED")));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private static String rule(String product, String type, LocalDate from) {
        return "{" + product + ",\"intermediaryType\":\"" + type + "\",\"initialRatePercent\":\"15\","
                + "\"renewalRatePercent\":\"5\",\"effectiveFrom\":\"" + from + "\"}";
    }

    private String create(String name, String code, String channel) throws Exception {
        String created = mockMvc.perform(json(post("/portfolio/product-configs"), "configurator",
                        "{\"name\":\"" + name + "\",\"code\":\"" + code + "\",\"status\":\"Draft\",\"premium\":300,"
                                + "\"cover\":500000,\"minAge\":18,\"maxAge\":65,\"waiting\":3,\"grace\":30,"
                                + "\"underwriting\":\"Rules-based referral\","
                                + "\"benefits\":[\"Death benefit\"],\"channels\":[\"" + channel + "\"],\"rules\":"
                                + RULES + "}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(created, "$.id");
    }

    private void submit(String config) throws Exception {
        mockMvc.perform(post("/portfolio/product-configs/" + config + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
    }

    private ResultActions checklist(String config) throws Exception {
        return mockMvc.perform(get("/portfolio/product-configs/" + config + "/checklist")
                .with(signedIn("admin", "password"))).andExpect(status().isOk());
    }

    private void approveGoldenAndRelease(String config) throws Exception {
        String golden = mockMvc.perform(json(post("/portfolio/product-configs/" + config + "/golden-cases"),
                        "configurator", "{\"label\":\"Age 30\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(30)
                                + "\",\"expectedPremium\":\"300.00\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(post("/portfolio/product-configs/" + config + "/golden-cases/" + JsonPath.read(golden, "$.id")
                        + "/approve").with(signedIn("actuary", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/product-configs/" + config + "/approve"), "admin", "{\"note\":\"ok\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/product-configs/" + config + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));
    }

    private void grant(String username) {
        jdbc.update("INSERT INTO app_user (username, password, enabled) SELECT ?, (SELECT password FROM app_user WHERE"
                + " username = 'finance2'), TRUE WHERE NOT EXISTS (SELECT 1 FROM app_user WHERE username = ?)",
                username, username);
        jdbc.update("INSERT INTO app_user_role (user_id, role_id) SELECT u.id, r.id FROM app_user u JOIN app_role r"
                + " ON r.name = 'Commission Finance' WHERE u.username = ? AND NOT EXISTS (SELECT 1 FROM app_user_role x"
                + " WHERE x.user_id = u.id AND x.role_id = r.id)", username);
        jdbc.update("INSERT INTO sec_staff_scope (username, scope_kind, scope_ref, recorded_by, recorded_at)"
                + " SELECT ?, 'ALL', 'ALL', 'test', CURRENT_TIMESTAMP WHERE NOT EXISTS (SELECT 1 FROM sec_staff_scope s"
                + " WHERE LOWER(s.username) = LOWER(?))", username, username);
    }

    private String appoint(String type) throws Exception {
        int n = SEQ.incrementAndGet();
        String body = mockMvc.perform(json(post("/distribution/intermediaries"), "distribution",
                        "{\"name\":\"Controls " + type + " " + n + "\",\"type\":\"" + type + "\",\"licenceNumber\":\"CTL-"
                                + n + "\",\"appointmentExpiry\":\"" + LocalDate.now().plusYears(2) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.ref");
    }

    private ResultActions assign(String policy, String intermediary, String exceptionReason) throws Exception {
        return mockMvc.perform(json(post("/distribution/assignments"), "distribution",
                "{\"policyRef\":\"" + policy + "\",\"intermediaryRef\":\"" + intermediary + "\""
                        + (exceptionReason == null ? "" : ",\"exceptionReason\":\"" + exceptionReason + "\"") + "}"));
    }

    private String pendingPolicy(String product) throws Exception {
        int n = SEQ.incrementAndGet();
        String username = "ctlcust" + n;
        String body = mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Controls Client " + n + "\",\"email\":\"" + username + "@example.com\","
                                + "\"phone\":\"+267 72 000 0" + (10 + n) + "\",\"dateOfBirth\":\"1990-03-03\",\"username\":\"" + username
                                + "\",\"password\":\"password1\",\"pep\":false}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String customer = JsonPath.read(body, "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String tier = "Term Life".equals(product) ? "Silver" : "Standard";
        String shop = mockMvc.perform(post("/portfolio/shop").with(signedIn(username, "password1"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(shop, "$.requests[0].id");
    }

    private void pay(String policy) throws Exception {
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin",
                        com.nsurely.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT"))
                        .header(com.nsurely.testsupport.Payments.KEY, com.nsurely.testsupport.Payments.key()))
                .andExpect(status().isOk());
    }

    private List<Map<String, Object>> commissions(String policy) throws Exception {
        String body = mockMvc.perform(get("/distribution/commissions?policyRef=" + policy)
                        .with(signedIn("distribution", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$");
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
