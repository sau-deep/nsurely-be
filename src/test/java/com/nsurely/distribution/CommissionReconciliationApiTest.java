package com.nsurely.distribution;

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
import java.math.BigDecimal;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SCRUM-63: commission reconciles to the subledger and the bank. A clawback reduces the subledger total, a statement
 * paid on its own counts as paid, a real difference names its record, and an empty period says it is empty.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-commission-reconciliation")
@AutoConfigureMockMvc
class CommissionReconciliationApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TransactionTemplate tx;
    @Autowired
    private Outbox outbox;
    @Autowired
    private OutboxDispatcher dispatcher;

    @BeforeEach
    void users() {
        ModuleTestUsers.provision(jdbc);
    }

    @Test
    void clawbacksAndSinglePaymentsAgreeWithTheSubledgerAndARealDifferenceNamesItsRecord() throws Exception {
        String before = reconciliation("");

        // One policy's commission is earned and clawed back; another's is kept and paid on its own, without a batch.
        String cancelled = policySoldBy(appoint());
        pay(cancelled);
        dispatcher.dispatch();
        tx.executeWithoutResult(s -> outbox.publish(Events.POLICY_CANCELLED, cancelled, Map.of("policyRef", cancelled,
                "customerName", "Recon Client", "product", "Term Life", "reason", "Customer cancelled"), "admin"));
        dispatcher.dispatch();
        String agent = appoint();
        String kept = policySoldBy(agent);
        pay(kept);
        dispatcher.dispatch();
        BigDecimal commission = jdbc.queryForObject("select sum(amount) from dist_commission where policy_ref = ?",
                BigDecimal.class, kept);
        assertThat(commission).isPositive();
        assertThat(jdbc.queryForObject("select count(*) from dist_commission where policy_ref = ? and line_kind ="
                + " 'CLAWBACK'", Integer.class, cancelled)).isEqualTo(1);

        String statement = JsonPath.read(mockMvc.perform(json(post("/distribution/statements"), "distribution",
                        "{\"intermediaryRef\":\"" + agent + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/distribution/statements/" + statement + "/approve").with(signedIn("finance", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/distribution/statements/" + statement + "/pay"), "finance2",
                "{\"paymentReference\":\"EFT-" + statement + "\"}")).andExpect(status().isOk());
        dispatcher.dispatch();

        String after = reconciliation("");
        assertThat(amount(after, "accruedCommission").subtract(amount(before, "accruedCommission")))
                .isEqualByComparingTo(commission);
        assertThat(amount(after, "subledgerAccrued")).isEqualByComparingTo(amount(after, "accruedCommission"));
        assertThat(amount(after, "accrualDifference")).isEqualByComparingTo("0");
        assertThat(amount(after, "paidCommission").subtract(amount(before, "paidCommission")))
                .isEqualByComparingTo(commission);
        assertThat(amount(after, "paidIndividually").subtract(amount(before, "paidIndividually")))
                .isEqualByComparingTo(commission);
        assertThat(amount(after, "subledgerPaid")).isEqualByComparingTo(amount(after, "paidCommission"));
        assertThat(amount(after, "paymentDifference")).isEqualByComparingTo("0");
        assertThat(JsonPath.<Integer>read(after, "$.unmatchedCount")).isZero();
        assertThat(JsonPath.<Boolean>read(after, "$.empty")).isFalse();

        // A commission line whose journal is missing from the period is a real difference, and is named.
        String line = jdbc.queryForObject("select record_ref from dist_commission where policy_ref = ?", String.class,
                kept);
        jdbc.update("update fin_journal set accounting_date = ? where source_ref = ? and event_type = ?",
                LocalDate.now().plusMonths(2), line, Events.COMMISSION_ACCRUED);
        try {
            String broken = reconciliation("");
            assertThat(amount(broken, "accrualDifference")).isEqualByComparingTo(commission);
            assertThat(JsonPath.<Integer>read(broken, "$.unmatchedCount")).isEqualTo(1);
            assertThat(JsonPath.<String>read(broken, "$.unmatched[0].ref")).isEqualTo(line);
            assertThat(JsonPath.<String>read(broken, "$.unmatched[0].reason")).isEqualTo("NO_JOURNAL_IN_PERIOD");
        } finally {
            jdbc.update("update fin_journal set accounting_date = event_date where source_ref = ?", line);
        }
    }

    @Test
    void aReversedJournalComesOffTheSubledgerTotal() throws Exception {
        insertJournal("JNL-R1", "COM-R1", Events.COMMISSION_ACCRUED, null);
        insertJournal("JNL-R2", "COM-R1", Events.COMMISSION_ACCRUED, "JNL-R1");
        insertJournal("JNL-R3", "COM-R2", Events.COMMISSION_REVERSED, null);
        insertJournal("JNL-R4", "CST-R1", Events.COMMISSION_PAID, null);

        String body = reconciliation("?from=1998-01-01&to=1998-01-31");
        assertThat(amount(body, "subledgerAccrued")).isEqualByComparingTo("-10");
        assertThat(amount(body, "accrualDifference")).isEqualByComparingTo("10");
        assertThat(amount(body, "subledgerPaid")).isEqualByComparingTo("10");
        assertThat(JsonPath.<List<String>>read(body, "$.unmatched[*].reason"))
                .containsExactly("NO_RECORD_IN_PERIOD", "NO_RECORD_IN_PERIOD");
    }

    @Test
    void batchesOfThePeriodAreMatchedToTheBankAndUnreleasedOnesAreLeftOut() throws Exception {
        batch("CPB-REC-1", "RELEASED", "100.00", "1997-03-05 10:00:00");
        batch("CPB-REC-2", "RELEASED", "50.00", "1997-03-31 23:30:00");
        batch("CPB-REC-3", "RELEASED", "70.00", "1997-04-01 00:30:00");
        batch("CPB-REC-4", "PREPARED", "90.00", null);
        confirm("CPB-REC-1", "100");
        confirm("CPB-REC-2", "45");

        String body = reconciliation("?from=1997-03-01&to=1997-03-31");
        assertThat(JsonPath.<List<String>>read(body, "$.batches[*].batchRef"))
                .containsExactly("CPB-REC-2", "CPB-REC-1");
        assertThat(JsonPath.<List<String>>read(body, "$.batches[*].status")).containsExactly("DIFFERENCE", "MATCHED");
        assertThat(amount(body, "paidBatches")).isEqualByComparingTo("150");
        assertThat(amount(body, "bankConfirmed")).isEqualByComparingTo("145");
        assertThat(amount(body, "bankDifference")).isEqualByComparingTo("5");
        assertThat(JsonPath.<Boolean>read(body, "$.empty")).isFalse();
    }

    @Test
    void aStatementPaidAloneWhileItsBatchIsPreparedIsNeverCountedInTheBatchToo() throws Exception {
        batch("CPB-REC-5", "PREPARED", "30.00", null);
        // INT-00001 holds the seeded agreement with a bank account, so only the payment itself can stop the release.
        jdbc.update("insert into dist_statement (record_ref, intermediary_id, net_amount, line_count, status, issued_by,"
                + " issued_at, approved_by, paid_by, paid_at, payment_reference, batch_ref, row_version) select"
                + " 'CST-REC-5', id, 30, 1, 'PAID', 'test', '1996-05-01 09:00:00', 'test2', 'test3',"
                + " '1996-05-02 09:00:00', 'EFT-REC-5', 'CPB-REC-5', 0 from dist_intermediary where record_ref ="
                + " 'INT-00001'");

        // Paid alone, so it counts as paid alone although it still names the batch.
        String period = "?from=1996-05-01&to=1996-05-31";
        assertThat(amount(reconciliation(period), "paidIndividually")).isEqualByComparingTo("30");

        // The batch can no longer be released, so the payment cannot also become a batch payment.
        mockMvc.perform(json(post("/distribution/payment-batches/CPB-REC-5/release"), "finance",
                        "{\"paymentReference\":\"BATCH-REC-5\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("already paid")));
        assertThat(jdbc.queryForObject("select status from dist_payment_batch where record_ref = 'CPB-REC-5'",
                String.class)).isEqualTo("PREPARED");
        String after = reconciliation(period);
        assertThat(amount(after, "paidCommission")).isEqualByComparingTo("30");
        assertThat(amount(after, "paidIndividually")).isEqualByComparingTo("30");
        assertThat(amount(after, "paidBatches")).isEqualByComparingTo("0");
    }

    @Test
    void anEmptyPeriodSucceedsAsEmptyAndABadPeriodIsRefused() throws Exception {
        for (String who : List.of("admin", "secadmin")) {
            mockMvc.perform(get("/distribution/reconciliation?from=1999-01-01&to=1999-01-31")
                            .with(signedIn(who, "password")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.empty").value(true))
                    .andExpect(jsonPath("$.accrualDifference").value(0.0))
                    .andExpect(jsonPath("$.paymentDifference").value(0.0))
                    .andExpect(jsonPath("$.batches").isEmpty())
                    .andExpect(jsonPath("$.unmatched").isEmpty());
        }
        for (String period : List.of("?from=2026-02-01&to=2026-01-01", "?from=yesterday", "?to=2026-02-30")) {
            mockMvc.perform(get("/distribution/reconciliation" + period).with(signedIn("finance", "password")))
                    .andExpect(status().isBadRequest());
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private String reconciliation(String query) throws Exception {
        return mockMvc.perform(get("/distribution/reconciliation" + query).with(signedIn("finance", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static BigDecimal amount(String body, String field) {
        return new BigDecimal(JsonPath.read(body, "$." + field).toString());
    }

    private void insertJournal(String ref, String source, String type, String reverses) {
        jdbc.update("insert into fin_journal (record_ref, event_key, event_type, source_ref, business_domain, event_date,"
                + " accounting_date, period_code, currency, amount, description, status, reverses_ref, created_by,"
                + " created_at) values (?, ?, ?, ?, 'SHARED', '1998-01-10', '1998-01-10', '1998-01', 'BWP', 10, 'Test',"
                + " 'POSTED', ?, 'test', current_timestamp)", ref, "KEY-" + ref, type, source, reverses);
    }

    private void batch(String ref, String status, String total, String releasedAt) {
        jdbc.update("insert into dist_payment_batch (record_ref, status, statement_count, total_amount, provider,"
                + " prepared_by, prepared_at, released_at) values (?, ?, 1, ?, 'MANUAL', 'test', current_timestamp, ?)",
                ref, status, new BigDecimal(total), releasedAt == null ? null : java.sql.Timestamp.valueOf(releasedAt));
    }

    private void confirm(String batch, String amount) throws Exception {
        mockMvc.perform(json(post("/distribution/bank-confirmations"), "finance", "{\"batchRef\":\"" + batch
                        + "\",\"bankReference\":\"BANK-" + batch + "\",\"amount\":\"" + amount
                        + "\",\"valueDate\":\"1997-04-02\"}"))
                .andExpect(status().isOk());
    }

    private String appoint() throws Exception {
        int n = SEQ.incrementAndGet();
        return JsonPath.read(mockMvc.perform(json(post("/distribution/intermediaries"), "distribution",
                        "{\"name\":\"Recon Agent " + n + "\",\"type\":\"AGENT\",\"licenceNumber\":\"REC-" + n
                                + "\",\"appointmentExpiry\":\"" + LocalDate.now().plusYears(2) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
    }

    private String policySoldBy(String agent) throws Exception {
        int n = SEQ.incrementAndGet();
        String username = "reccust" + n;
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Recon Client " + n + "\",\"email\":\"" + username + "@example.com\","
                                + "\"phone\":\"+267 72 000 0" + (10 + n) + "\",\"dateOfBirth\":\"1990-03-03\","
                                + "\"username\":\"" + username + "\",\"password\":\"password1\",\"pep\":false}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String policy = JsonPath.read(mockMvc.perform(post("/portfolio/shop").with(signedIn(username, "password1"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"product\":\"Term Life\",\"tier\":\"Silver\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.requests[0].id");
        mockMvc.perform(json(post("/distribution/assignments"), "distribution",
                        "{\"policyRef\":\"" + policy + "\",\"intermediaryRef\":\"" + agent + "\"}"))
                .andExpect(status().isOk());
        return policy;
    }

    private void pay(String policy) throws Exception {
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin",
                        com.nsurely.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT"))
                        .header(com.nsurely.testsupport.Payments.KEY, com.nsurely.testsupport.Payments.key()))
                .andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
