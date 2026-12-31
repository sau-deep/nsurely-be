package com.nsurely.payment;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;
import com.nsurely.common.BusinessTime;
import com.nsurely.testsupport.Payments;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * nsurely 07 (UI test report 2026-12-07): NS-20 staff 'Record payment' and NS-32 portal 'Pay premium'. A premium is
 * collected only by a confirmed command with an Idempotency-Key; two clicks or a concurrent replay write one receipt,
 * one ledger allocation and one PremiumReceived event, a separate intentional payment still works, the advance limit
 * holds in the API and the portal, a mandate is never overridden silently, and reconciliation never settles without
 * the provider. Each test uses its own policies.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsurely-premium-collection-ns07",
        "nsurely.payments.card-gateway=SIMULATOR",
        "nsurely.payments.public-base-url=http://localhost/api",
        "nsurely.payments.ui-base-url=http://localhost/#",
        "nsurely.integration.dispatch-delay-ms=3600000",
        "nsurely.payments.sweep.max-attempts=3"})
@AutoConfigureMockMvc
class PremiumCollectionApiTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PaymentSweep sweep;

    @Autowired
    private PremiumCollectionService collection;

    @Autowired
    private jakarta.persistence.EntityManager em;

    @Autowired
    private org.springframework.transaction.support.TransactionTemplate tx;

    @org.junit.jupiter.api.BeforeEach
    void users() {
        com.nsurely.support.ModuleTestUsers.provision(jdbc);
        // The finance desk approves payment exceptions (migration 265 grants it to journal approvers).
        jdbc.update("INSERT INTO app_role_permission (role_id, permission_id) SELECT r.id, p.id FROM app_role r"
                + " JOIN app_permission p ON p.code = 'APPROVE_PAYMENT_EXCEPTION' WHERE r.name = 'Test module role finance'"
                + " AND NOT EXISTS (SELECT 1 FROM app_role_permission x WHERE x.role_id = r.id AND x.permission_id = p.id)");
    }

    // ── NS-20: what a confirmation must carry ──────────────────────────────────────────────────────

    @Test
    void staffMustConfirmAmountMethodAndReferenceWithAKey() throws Exception {
        String policy = staffPolicy("Thato Confirm", "+267 71 700 001");
        JsonNode quote = quote(policy, "admin");
        assertThat(quote.get("payable").asBoolean()).isTrue();
        assertThat(quote.get("amountDue").decimalValue()).isEqualByComparingTo("50.00");
        assertThat(quote.get("periodStart").asText()).isEqualTo(BusinessTime.today().toString());
        assertThat(quote.get("paidToNow").isNull()).isTrue();
        assertThat(quote.get("referenceRequired").asBoolean()).isTrue();
        assertThat(quote.get("suggestedMethod").isNull()).isTrue(); // no mandate: no default method

        // The old one-click request is refused, and so is every incomplete confirmation: nothing is collected.
        mockMvc.perform(staff(policy, "admin", "{\"method\":\"Bank EFT\"}", null))
                .andExpect(status().is(428))
                .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"));
        mockMvc.perform(staff(policy, "admin", "{\"method\":\"Bank EFT\",\"reference\":\"EFT-0001\"}", Payments.key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("amount"));
        mockMvc.perform(staff(policy, "admin", "{\"amount\":50,\"reference\":\"EFT-0001\"}", Payments.key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("method"));
        mockMvc.perform(staff(policy, "admin", "{\"amount\":50,\"method\":\"Bank EFT\"}", Payments.key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("reference"));
        mockMvc.perform(staff(policy, "admin", "{\"amount\":45,\"method\":\"Bank EFT\",\"reference\":\"EFT-0001\"}",
                        Payments.key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("amount"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("50.00")));
        assertThat(receipts(policy)).isZero();

        String body = confirmation(quote, "Bank EFT", "EFT-NS20-" + suffix());
        mockMvc.perform(staff(policy, "admin", body, Payments.key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));
        assertThat(receipts(policy)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select channel from payment_transaction where policy_ref = ?", String.class,
                policy)).isEqualTo("STAFF");
    }

    @Test
    void twoClicksAndAReplayAfterTheKeyStoreIsPurgedWriteOneReceipt() throws Exception {
        String policy = staffPolicy("Kagiso Twice", "+267 71 700 002");
        String key = Payments.key();
        String body = confirmation(quote(policy, "admin"), "Bank EFT", "EFT-TWICE-" + suffix());
        mockMvc.perform(staff(policy, "admin", body, key)).andExpect(status().isOk());
        // The second click sends the same key and request: the first answer, not a second premium.
        mockMvc.perform(staff(policy, "admin", body, key))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotency-Replayed", "true"));
        // Even once the request-level key store is purged, the key on the payment itself answers the replay.
        jdbc.update("delete from int_idempotency_record");
        mockMvc.perform(staff(policy, "admin", body, key)).andExpect(status().isOk());
        assertOneCollection(policy, 1);
    }

    @Test
    void theSameKeyWithADifferentRequestIsAConflict() throws Exception {
        String policy = staffPolicy("Lesego Changed", "+267 71 700 003");
        String key = Payments.key();
        JsonNode quote = quote(policy, "admin");
        mockMvc.perform(staff(policy, "admin", confirmation(quote, "Bank EFT", "EFT-A-" + suffix()), key))
                .andExpect(status().isOk());
        jdbc.update("delete from int_idempotency_record");
        mockMvc.perform(staff(policy, "admin", confirmation(quote, "Bank EFT", "EFT-B-" + suffix()), key))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertOneCollection(policy, 1);
    }

    @Test
    void aSecondClickWithANewKeyOnTheSameScreenCannotPayTheNextPeriod() throws Exception {
        String policy = staffPolicy("Mpho Stale", "+267 71 700 004");
        JsonNode quote = quote(policy, "admin");
        mockMvc.perform(staff(policy, "admin", confirmation(quote, "Bank EFT", "EFT-S1-" + suffix()), Payments.key()))
                .andExpect(status().isOk());
        // Same screen (same period), a fresh key: refused, the period confirmed is already paid.
        mockMvc.perform(staff(policy, "admin", confirmation(quote, "Bank EFT", "EFT-S2-" + suffix()), Payments.key()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("Nothing was collected")));
        assertOneCollection(policy, 1);

        // A separate, intentional payment: a new quote for the next period, confirmed with its own key.
        JsonNode next = quote(policy, "admin");
        assertThat(next.get("periodStart").asText()).isEqualTo(BusinessTime.today().plusMonths(1).toString());
        assertThat(next.get("paidToNow").asText()).isEqualTo(BusinessTime.today().plusMonths(1).minusDays(1).toString());
        mockMvc.perform(staff(policy, "admin", confirmation(next, "Bank EFT", "EFT-S3-" + suffix()), Payments.key()))
                .andExpect(status().isOk());
        assertOneCollection(policy, 2);
    }

    @Test
    void concurrentClicksAndReplaysWriteExactlyOneReceipt() throws Exception {
        String policy = staffPolicy("Neo Racing", "+267 71 700 005");
        JsonNode quote = quote(policy, "admin");
        String key = Payments.key();
        String same = confirmation(quote, "Bank EFT", "EFT-RACE-" + suffix());
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            calls.add(() -> {
                start.await();
                return mockMvc.perform(staff(policy, "admin", same, key)).andReturn().getResponse().getStatus();
            });
            String other = confirmation(quote, "Bank EFT", "EFT-RACE-" + i + "-" + suffix());
            calls.add(() -> {
                start.await();
                return mockMvc.perform(staff(policy, "admin", other, Payments.key())).andReturn().getResponse()
                        .getStatus();
            });
        }
        List<Future<Integer>> results = new ArrayList<>();
        for (Callable<Integer> call : calls) {
            results.add(pool.submit(call));
        }
        start.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : results) {
            statuses.add(f.get());
        }
        pool.shutdown();
        assertThat(statuses).contains(200).allMatch(s -> s == 200 || s == 409);
        assertOneCollection(policy, 1);
    }

    @Test
    void anExternalReferenceIsUsedOncePerMethod() throws Exception {
        String first = staffPolicy("Onalenna Ref", "+267 71 700 006");
        String second = staffPolicy("Boitumelo Ref", "+267 71 700 007");
        String reference = "EFT-DUP-" + suffix();
        mockMvc.perform(staff(first, "admin", confirmation(quote(first, "admin"), "Bank EFT", reference),
                Payments.key())).andExpect(status().isOk());
        mockMvc.perform(staff(second, "admin", confirmation(quote(second, "admin"), "Bank EFT", reference),
                        Payments.key()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("already used")));
        assertThat(receipts(second)).isZero();
    }

    // ── NS-20: advance limit and exceptions ────────────────────────────────────────────────────────

    @Test
    void beyondTheAdvanceLimitStaffNeedAnExceptionApprovedBySomeoneElse() throws Exception {
        String policy = staffPolicy("Refilwe Ahead", "+267 71 700 008");
        payNext(policy); // first premium, cover from today
        payNext(policy); // next month: within the 1-month limit
        JsonNode beyond = quote(policy, "admin");
        // Two single-month steps, as periods run: from 31 January that is 28 March, not 31 March.
        assertThat(beyond.get("periodStart").asText()).isEqualTo(BusinessTime.today().plusMonths(1).plusMonths(1).toString());
        assertThat(beyond.get("advanceLimitMonths").asInt()).isEqualTo(1);
        assertThat(beyond.get("needsException").asBoolean()).isTrue();
        mockMvc.perform(staff(policy, "admin", confirmation(beyond, "Bank EFT", "EFT-ADV-" + suffix()), Payments.key()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("advance exception")));
        assertOneCollection(policy, 2);

        // Staff ask; the requester cannot decide it; a finance approver can; a reason is required to reject.
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payment-exceptions"), "admin",
                        "{\"reason\":\"short\"}"))
                .andExpect(status().isBadRequest());
        String requested = mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payment-exceptions"), "admin",
                        "{\"periodStart\":\"" + beyond.get("periodStart").asText() + "\",\"reason\":\"Customer"
                                + " travelling abroad for three months; pays ahead at the branch\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REQUESTED"))
                .andExpect(jsonPath("$.amount").value(50.0))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(requested, "$.ref");
        assertThat(ref).startsWith("PAX-");
        mockMvc.perform(json(post("/portfolio/payment-exceptions/" + ref + "/decision"), "admin", "{\"approve\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/portfolio/payment-exceptions/" + ref + "/decision"), "onboarding",
                        "{\"approve\":true}"))
                .andExpect(status().isForbidden());
        // Requested is not approved: still refused.
        ObjectNode withException = (ObjectNode) JSON.readTree(confirmation(beyond, "Bank EFT", "EFT-ADV2-" + suffix()));
        withException.put("exceptionRef", ref);
        mockMvc.perform(staff(policy, "admin", withException.toString(), Payments.key()))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/portfolio/payment-exceptions/" + ref + "/decision"), "finance",
                        "{\"approve\":true,\"note\":\"Travel letter on file\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.decidedBy").value("finance"));
        assertThat(quote(policy, "admin").get("needsException").asBoolean()).isFalse();
        // Approval collected nothing; the confirmed payment that names the exception does, once.
        assertOneCollection(policy, 2);
        mockMvc.perform(staff(policy, "admin", withException.toString(), Payments.key()))
                .andExpect(status().isOk());
        assertOneCollection(policy, 3);
        assertThat(jdbc.queryForObject("select status from payment_advance_exception where record_ref = ?",
                String.class, ref)).isEqualTo("USED");
        // Used by the attempt that settled, at settlement: an attempt that never settles leaves it approved.
        assertThat(jdbc.queryForObject("select x.used_by_transaction_id from payment_advance_exception x where"
                + " x.record_ref = ?", Long.class, ref)).isEqualTo(jdbc.queryForObject("select id from payment_transaction"
                + " where advance_exception_id = (select id from payment_advance_exception where record_ref = ?)"
                + " and status = 'SETTLED'", Long.class, ref));
        // The used exception does not open the following period.
        JsonNode after = quote(policy, "admin");
        ObjectNode reuse = (ObjectNode) JSON.readTree(confirmation(after, "Bank EFT", "EFT-ADV3-" + suffix()));
        reuse.put("exceptionRef", ref);
        mockMvc.perform(staff(policy, "admin", reuse.toString(), Payments.key()))
                .andExpect(status().isUnprocessableEntity());
        assertOneCollection(policy, 3);
        assertThat(jdbc.queryForObject("select count(*) from workflow_log where entity_ref = ? and action_name like"
                + " 'Advance Exception%'", Long.class, policy)).isEqualTo(2);
    }

    @Test
    void aProductRuleSetsItsOwnAdvanceLimit() throws Exception {
        String policy = staffPolicy("Tumelo Product", "+267 71 700 009");
        jdbc.update("update prod_servicing_rule set max_advance_months = 3 where product = 'Term Life'");
        try {
            payNext(policy);
            payNext(policy);
            payNext(policy);
            payNext(policy); // the period starting in three months is still within the product's limit
            assertThat(quote(policy, "admin").get("needsException").asBoolean()).isTrue();
        } finally {
            jdbc.update("update prod_servicing_rule set max_advance_months = null where product = 'Term Life'");
        }
    }

    // ── the quoted payable-from date is the first day the payment is accepted ───────────────────────

    /** Every start date over 13 months, so each month end (and 28 Feb) is a start and a payable-from date. */
    @Test
    void thePremiumIsPayableFromTheQuotedDateAndNotTheDayBefore() throws Exception {
        String policy = staffPolicy("Neo Sweep", "+267 71 700 021");
        onDate(FIRST_PAID, () -> payNext(policy));
        List<String> wrong = new ArrayList<>();
        try {
            for (int limit : new int[] {0, 1, 3}) {
                jdbc.update("update prod_servicing_rule set max_advance_months = ? where product = 'Term Life'", limit);
                for (LocalDate start = LocalDate.of(2026, 12, 1); start.isBefore(LocalDate.of(2028, 1, 1));
                        start = start.plusDays(1)) {
                    nextPremiumDue(policy, start);
                    LocalDate from = collection.quote(policy, PremiumCollectionService.PORTAL).payableFrom();
                    assertThat(from).isEqualTo(start.minusMonths(limit));
                    boolean[] onTheDay = payableOn(from, policy);
                    boolean[] dayBefore = payableOn(from.minusDays(1), policy);
                    if (!onTheDay[0] || !onTheDay[1] || dayBefore[0] || dayBefore[1]) {
                        wrong.add("limit " + limit + ", start " + start + ", payable from " + from);
                    }
                }
            }
        } finally {
            jdbc.update("update prod_servicing_rule set max_advance_months = null where product = 'Term Life'");
        }
        assertThat(wrong).isEmpty();
    }

    /** Every request the limit gates, at a one-month limit: refused the day before the quoted date, accepted on it. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-12-31", "2027-03-29", "2027-03-30", "2027-03-31", "2027-05-31", "2027-06-15",
            "2027-07-31", "2027-10-31"})
    void everyPaymentRouteOpensOnTheQuotedDate(LocalDate start) throws Exception {
        String byStaff = staffPolicy("Neo Route", "+267 71 700 022");
        onDate(FIRST_PAID, () -> payNext(byStaff));
        String username = "ns32" + suffix().toLowerCase();
        String byPortal = portalPolicy("Neo Portal", username);
        onDate(FIRST_PAID, () -> mockMvc.perform(portal(byPortal, username,
                portalConfirmation(portalQuote(byPortal, username), "Orange Money"), Payments.key()))
                .andExpect(status().isOk()));
        nextPremiumDue(byStaff, start);
        nextPremiumDue(byPortal, start);
        LocalDate from = start.minusMonths(1);
        String exceptions = "/portfolio/policies/" + byStaff + "/payment-exceptions";
        String reason = "{\"reason\":\"Customer travelling abroad for three months\"}";

        onDate(from.minusDays(1), () -> {
            JsonNode quote = portalQuote(byPortal, username);
            assertThat(quote.get("payable").asBoolean()).isFalse();
            assertThat(quote.get("payableFrom").asText()).isEqualTo(from.toString());
            assertThat(quote.get("blockedReason").asText()).contains("can be paid from " + from + ".");
            mockMvc.perform(portal(byPortal, username, portalConfirmation(quote, "Orange Money"), Payments.key()))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(Matchers.containsString("can be paid from " + from + ".")));
            mockMvc.perform(json(post("/checkout/" + byPortal + "/pay"), username, "{\"method\":\"Card\"}"))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(Matchers.containsString("can be paid from " + from + ".")));
            mockMvc.perform(staff(byStaff, "admin", confirmation(quote(byStaff, "admin"), "Bank EFT",
                            "EFT-" + suffix()), Payments.key()))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(Matchers.containsString("advance exception")));
            mockMvc.perform(json(post(exceptions), "admin", reason)).andExpect(status().isOk());
        });
        assertOneCollection(byPortal, 1);
        assertOneCollection(byStaff, 1);

        onDate(from, () -> {
            mockMvc.perform(json(post(exceptions), "admin", reason))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(Matchers.containsString("within the advance limit")));
            // The card checkout's own check; starting one would leave an attempt open at the provider.
            collection.assertPortalCheckout(byPortal, JSON.createObjectNode());
            mockMvc.perform(portal(byPortal, username, portalConfirmation(portalQuote(byPortal, username),
                    "Orange Money"), Payments.key())).andExpect(status().isOk());
            mockMvc.perform(staff(byStaff, "admin", confirmation(quote(byStaff, "admin"), "Bank EFT",
                    "EFT-" + suffix()), Payments.key())).andExpect(status().isOk());
        });
        assertOneCollection(byPortal, 2);
        assertOneCollection(byStaff, 2);
    }

    // ── NS-20: mandate ─────────────────────────────────────────────────────────────────────────────

    @Test
    void aDebitOrderPolicyIsNotRecordedAsOrangeMoneyWithoutAReason() throws Exception {
        String policy = staffPolicy("Kabo Mandate", "+267 71 700 010");
        payNext(policy);
        mockMvc.perform(json(post("/collections/mandates"), "finance", "{\"policyRef\":\"" + policy + "\","
                        + "\"channel\":\"DEBIT_ORDER\",\"institution\":\"First National Bank Botswana\","
                        + "\"accountNumber\":\"62001234999\",\"debitDay\":5}"))
                .andExpect(status().isOk());
        JsonNode quote = quote(policy, "admin");
        assertThat(quote.at("/mandate/channel").asText()).isEqualTo("DEBIT_ORDER");
        assertThat(quote.get("suggestedMethod").asText()).isEqualTo("Bank EFT");
        mockMvc.perform(staff(policy, "admin", confirmation(quote, "Orange Money", "OM-" + suffix()), Payments.key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("offMandateReason"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("debit order")));
        assertOneCollection(policy, 1);
        ObjectNode explained = (ObjectNode) JSON.readTree(confirmation(quote, "Orange Money", "OM-" + suffix()));
        explained.put("offMandateReason", "Customer paid at the branch by Orange Money; debit order paused");
        mockMvc.perform(staff(policy, "admin", explained.toString(), Payments.key())).andExpect(status().isOk());
        assertOneCollection(policy, 2);
        assertThat(jdbc.queryForObject("select count(*) from workflow_log where entity_ref = ?"
                + " and action_name = 'Premium Off Mandate'", Long.class, policy)).isEqualTo(1);
        // The screen keeps proposing the mandate's own method, which needs no reason.
        assertThat(quote(policy, "admin").get("suggestedMethod").asText()).isEqualTo("Bank EFT");
    }

    // ── NS-32: the customer portal ─────────────────────────────────────────────────────────────────

    @Test
    void thePortalConfirmsTheAmountUsesAKeyAndCapsPayingAhead() throws Exception {
        String username = "ns32" + suffix().toLowerCase();
        String policy = portalPolicy("Lorato Portal", username);
        JsonNode quote = portalQuote(policy, username);
        assertThat(quote.get("payable").asBoolean()).isTrue();
        assertThat(quote.get("channel").asText()).isEqualTo("PORTAL");
        assertThat(quote.get("referenceRequired").asBoolean()).isFalse();
        // One click with no confirmation is refused.
        mockMvc.perform(portal(policy, username, "{\"method\":\"Orange Money\"}", null)).andExpect(status().is(428));
        mockMvc.perform(portal(policy, username, "{\"method\":\"Orange Money\"}", Payments.key()))
                .andExpect(status().isBadRequest());
        String key = Payments.key();
        String body = portalConfirmation(quote, "Orange Money");
        mockMvc.perform(portal(policy, username, body, key)).andExpect(status().isOk());
        mockMvc.perform(portal(policy, username, body, key)).andExpect(status().isOk());
        assertOneCollection(policy, 1);

        JsonNode second = portalQuote(policy, username);
        mockMvc.perform(portal(policy, username, portalConfirmation(second, "MyZaka"), Payments.key()))
                .andExpect(status().isOk());
        assertOneCollection(policy, 2);
        // Two months ahead is beyond the portal's one-month limit: the quote says so and the API refuses.
        JsonNode capped = portalQuote(policy, username);
        assertThat(capped.get("payable").asBoolean()).isFalse();
        assertThat(capped.get("blockedReason").asText()).contains("at most 1 month");
        // Each period starts a month after the one before, so a month-end day can move earlier (30 Dec, 30 Jan, 28 Feb),
        // and the premium is payable a month before its own period starts (28 Jan), not a month from today.
        LocalDate thirdStart = BusinessTime.today().plusMonths(1).plusMonths(1);
        assertThat(capped.get("periodStart").asText()).isEqualTo(thirdStart.toString());
        assertThat(capped.get("payableFrom").asText()).isEqualTo(thirdStart.minusMonths(1).toString());
        mockMvc.perform(portal(policy, username, portalConfirmation(capped, "Orange Money"), Payments.key()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("at most 1 month")));
        // The card checkout is held to the same limit, so the cap cannot be avoided by choosing Card.
        mockMvc.perform(json(post("/checkout/" + policy + "/pay"), username, "{\"method\":\"Card\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("at most 1 month")));
        assertThat(jdbc.queryForObject("select count(*) from payment_transaction where policy_ref = ? and status <>"
                + " 'SETTLED'", Long.class, policy)).isZero();
        assertOneCollection(policy, 2);
        // A customer cannot use an advance exception.
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payment-exceptions"), username,
                "{\"reason\":\"Please let me pay ahead\"}")).andExpect(status().isForbidden());
    }

    // ── reconciliation ─────────────────────────────────────────────────────────────────────────────

    @Test
    void theSweepRetriesABoundedNumberOfTimesThenHandsTheTransactionToFinance() throws Exception {
        String username = "ns07sw" + suffix().toLowerCase();
        String policy = portalPolicy("Kgosi Sweep", username);
        long id = cardCheckout(policy, username);
        // The provider cannot be reached for this attempt.
        atTimes(id, "t.provider = 'UNREACHABLE', t.createdAt = :a", LocalDateTime.now().minusMinutes(10), null);
        for (int pass = 1; pass <= 3; pass++) {
            sweep.sweep(LocalDateTime.now());
            assertThat(jdbc.queryForObject("select sweep_attempts from payment_transaction where id = ?",
                    Integer.class, id)).isEqualTo(pass);
            atTimes(id, "t.nextSweepAt = :a", LocalDateTime.now().minusMinutes(1), null);
        }
        assertThat(jdbc.queryForObject("select reconciliation_state from payment_transaction where id = ?",
                String.class, id)).isEqualTo("EXCEPTION");
        assertThat(jdbc.queryForObject("select count(*) from staff_alert where dedup_key = ?", Long.class,
                "reconcile:" + id)).isEqualTo(1);
        // The alert names the final attempt count, the last pass included.
        assertThat(jdbc.queryForObject("select body from staff_alert where dedup_key = ?", String.class,
                "reconcile:" + id)).contains("after 3 attempts");
        // Never settled by the passage of time, never retried again, and no receipt.
        sweep.sweep(LocalDateTime.now());
        assertThat(jdbc.queryForObject("select sweep_attempts from payment_transaction where id = ?",
                Integer.class, id)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select status from payment_transaction where id = ?", String.class, id))
                .isNotEqualTo("SETTLED");
        assertOneCollection(policy, 0);
    }

    @Test
    void aProviderConfirmationAfterExpiryGoesToFinanceWithoutAReceipt() throws Exception {
        String username = "ns07late" + suffix().toLowerCase();
        String policy = portalPolicy("Masego Late", username);
        long id = cardCheckout(policy, username);
        String token = jdbc.queryForObject("select provider_token from payment_transaction where id = ?",
                String.class, id);
        // The session runs out with the provider still pending: expired, unpaid, no receipt.
        atTimes(id, "t.expiresAt = :a, t.createdAt = :b", LocalDateTime.now().minusMinutes(5), LocalDateTime.now().minusMinutes(70));
        sweep.sweep(LocalDateTime.now());
        assertThat(jdbc.queryForObject("select status from payment_transaction where id = ?", String.class, id))
                .isEqualTo("EXPIRED");
        assertOneCollection(policy, 0);
        // Then the customer completes it at the provider and the provider calls back.
        mockMvc.perform(post("/payment/simulator/" + token).param("decision", "pay"));
        mockMvc.perform(post("/payment/callback").param("TransactionToken", token)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select reconciliation_state from payment_transaction where id = ?",
                String.class, id)).isEqualTo("EXCEPTION");
        assertThat(jdbc.queryForObject("select count(*) from staff_alert where dedup_key = ?", Long.class,
                "reconcile:" + id)).isEqualTo(1);
        assertOneCollection(policy, 0);
    }

    // ── reversals ──────────────────────────────────────────────────────────────────────────────────

    @Test
    void aReversalReconcilesWithoutSuppressingASeparatePayment() throws Exception {
        String policy = staffPolicy("Dineo Reverse", "+267 71 700 011");
        String firstKey = Payments.key();
        String firstBody = confirmation(quote(policy, "admin"), "Bank EFT", "EFT-R1-" + suffix());
        mockMvc.perform(staff(policy, "admin", firstBody, firstKey)).andExpect(status().isOk());
        payNext(policy);
        List<String> receipts = jdbc.queryForList("select receipt_ref from premium_payment where policy_ref = ?"
                + " order by period_start", String.class, policy);
        assertThat(receipts).hasSize(2);

        String request = mockMvc.perform(json(post("/collections/receipts/" + receipts.get(1) + "/reverse"), "finance",
                        "{\"kind\":\"REVERSED\",\"reason\":\"Bank recalled the EFT credit\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(json(post("/collections/reversal-requests/" + JsonPath.read(request, "$.ref") + "/approve"),
                "admin", "{}")).andExpect(status().isOk());

        // The first, separate payment stands; paid-to is recalculated from the ledger; one compensating event.
        assertThat(jdbc.queryForObject("select status from premium_payment where receipt_ref = ?", String.class,
                receipts.get(0))).isEqualTo("SUCCESSFUL");
        assertThat(jdbc.queryForObject("select status from premium_payment where receipt_ref = ?", String.class,
                receipts.get(1))).isEqualTo("REVERSED");
        JsonNode quote = quote(policy, "admin");
        assertThat(quote.get("periodStart").asText()).isEqualTo(BusinessTime.today().plusMonths(1).toString());
        assertThat(quote.get("paidToNow").asText()).isEqualTo(BusinessTime.today().plusMonths(1).minusDays(1).toString());
        assertThat(events("PaymentReturned", policy)).isEqualTo(1);
        assertThat(events("PremiumReceived", policy)).isEqualTo(2);

        // Replaying the first payment's key after the reversal answers it again and collects nothing new.
        jdbc.update("delete from int_idempotency_record");
        mockMvc.perform(staff(policy, "admin", firstBody, firstKey)).andExpect(status().isOk());
        assertThat(events("PremiumReceived", policy)).isEqualTo(2);
        // The reversed period can be paid again by a new, intentional payment.
        payNext(policy);
        assertThat(jdbc.queryForObject("select count(*) from premium_payment where policy_ref = ? and status ="
                + " 'SUCCESSFUL'", Long.class, policy)).isEqualTo(2);
        assertThat(events("PremiumReceived", policy)).isEqualTo(3);
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────────

    /** When the date tests pay the first premium: before every period they try, whatever the real date is. */
    private static final LocalDate FIRST_PAID = LocalDate.of(2026, 6, 1);

    private interface Step {
        void run() throws Exception;
    }

    /** Runs a step with the business date fixed. Only this thread sees it; MockMvc handles requests on this thread. */
    private static void onDate(LocalDate today, Step step) throws Exception {
        try (MockedStatic<BusinessTime> time = Mockito.mockStatic(BusinessTime.class, Mockito.CALLS_REAL_METHODS)) {
            time.when(BusinessTime::today).thenReturn(today);
            step.run();
        }
    }

    /** Whether the portal quote is payable, and whether the staff quote needs no exception, on a business date. */
    private boolean[] payableOn(LocalDate today, String policy) throws Exception {
        boolean[] payable = new boolean[2];
        onDate(today, () -> {
            payable[0] = collection.quote(policy, PremiumCollectionService.PORTAL).payable();
            payable[1] = !collection.quote(policy, PremiumCollectionService.STAFF).needsException();
        });
        return payable;
    }

    /** Moves an active policy's next premium to the period starting on this date. */
    private void nextPremiumDue(String policy, LocalDate start) {
        tx.executeWithoutResult(s -> em.createQuery("update InsurancePolicy p set p.nextPremiumDue = :d"
                + " where p.ref = :ref").setParameter("d", start).setParameter("ref", policy).executeUpdate());
    }

    /** Sets a transaction's times through JPA, so they are stored in the same (UTC) basis the application uses. */
    private void atTimes(long id, String assignments, LocalDateTime a, LocalDateTime b) {
        tx.executeWithoutResult(s -> {
            jakarta.persistence.Query q = em.createQuery("update PaymentTransaction t set " + assignments
                    + " where t.id = :id").setParameter("id", id).setParameter("a", a);
            if (b != null) {
                q.setParameter("b", b);
            }
            q.executeUpdate();
        });
    }

    /** One receipt, allocation and PremiumReceived event per collected period, and nothing more. */
    private void assertOneCollection(String policy, int periods) {
        assertThat(receipts(policy)).isEqualTo(periods);
        assertThat(jdbc.queryForObject("select count(distinct period_start) from premium_payment where policy_ref = ?",
                Long.class, policy)).isEqualTo(periods);
        assertThat(events("PremiumReceived", policy)).isEqualTo(periods);
        assertThat(jdbc.queryForObject("select count(*) from payment_transaction where policy_ref = ? and status ="
                + " 'SETTLED'", Long.class, policy)).isEqualTo(periods);
    }

    private long receipts(String policy) {
        return jdbc.queryForObject("select count(*) from premium_payment where policy_ref = ?", Long.class, policy);
    }

    private long events(String type, String policy) {
        return jdbc.queryForObject("select count(*) from int_outbox_event where event_type = ? and aggregate_ref = ?",
                Long.class, type, policy);
    }

    private void payNext(String policy) throws Exception {
        mockMvc.perform(staff(policy, "admin", confirmation(quote(policy, "admin"), "Bank EFT", "EFT-" + suffix()),
                Payments.key())).andExpect(status().isOk());
    }

    private JsonNode quote(String policy, String user) throws Exception {
        return JSON.readTree(mockMvc.perform(get("/portfolio/policies/" + policy + "/payment-quote")
                        .with(signedIn(user, "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode portalQuote(String policy, String username) throws Exception {
        return JSON.readTree(mockMvc.perform(get("/portfolio/shop/policies/" + policy + "/payment-quote")
                        .with(signedIn(username, "password1")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static String confirmation(JsonNode quote, String method, String reference) {
        ObjectNode body = JSON.createObjectNode();
        body.put("amount", quote.get("amountDue").decimalValue().toPlainString());
        body.put("method", method);
        body.put("reference", reference);
        body.put("periodStart", quote.get("periodStart").asText());
        return body.toString();
    }

    private static String portalConfirmation(JsonNode quote, String method) {
        ObjectNode body = JSON.createObjectNode();
        body.put("amount", quote.get("amountDue").decimalValue().toPlainString());
        body.put("method", method);
        body.put("periodStart", quote.get("periodStart").asText());
        return body.toString();
    }

    private MockHttpServletRequestBuilder staff(String policy, String user, String body, String key) {
        MockHttpServletRequestBuilder request = json(post("/portfolio/policies/" + policy + "/payments"), user, body);
        return key == null ? request : request.header(Payments.KEY, key);
    }

    private MockHttpServletRequestBuilder portal(String policy, String username, String body, String key) {
        MockHttpServletRequestBuilder request = post("/portfolio/shop/policies/" + policy + "/pay")
                .with(signedIn(username, "password1")).contentType(MediaType.APPLICATION_JSON).content(body);
        return key == null ? request : request.header(Payments.KEY, key);
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        String password = user.startsWith("ns") ? "password1" : "password";
        return request.with(signedIn(user, password)).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    /** A staff-issued Term Life policy (premium 50) awaiting its first premium, for a verified customer. */
    private String staffPolicy(String name, String phone) throws Exception {
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                                "{\"name\":\"" + name + "\",\"email\":\"" + phone.replaceAll("\\D", "") + "@example.com\","
                                        + "\"phone\":\"" + phone + "\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                                + customer + "\",\"product\":\"Term Life\",\"amount\":20000,\"premium\":50}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    /** A customer (password1) who bought Term Life Silver in the portal and gave the declaration. */
    private String portalPolicy(String name, String username) throws Exception {
        String customer = mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"" + name + "\",\"email\":\"" + username + "@example.com\",\"phone\":\"+267 71 000 009\","
                                + "\"username\":\"" + username + "\",\"password\":\"password1\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(post("/portfolio/customers/" + JsonPath.read(customer, "$.id") + "/kyc")
                .with(signedIn("admin", "password"))).andExpect(status().isOk());
        String shop = mockMvc.perform(json(post("/portfolio/shop"), username, "{\"product\":\"Term Life\",\"tier\":\"Silver\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String policy = JsonPath.read(shop, "$.requests[0].id");
        String sent = mockMvc.perform(json(post("/portfolio/shop/policies/" + policy + "/declaration/otp"), username, "{}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(json(post("/portfolio/shop/policies/" + policy + "/declaration"), username,
                        "{\"code\":\"" + JsonPath.read(sent, "$.devCode") + "\",\"accuracy\":true,\"terms\":true,"
                                + "\"dataProtection\":true,\"falseInformation\":true}"))
                .andExpect(status().isOk());
        return policy;
    }

    /** Starts a hosted card checkout (REDIRECTED, with a provider token) and returns its transaction id. */
    private long cardCheckout(String policy, String username) throws Exception {
        String started = mockMvc.perform(json(post("/checkout/" + policy + "/pay"), username, "{\"method\":\"Card\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("REDIRECT"))
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(started, "$.transactionId")).longValue();
    }
}
