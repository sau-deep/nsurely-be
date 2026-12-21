package com.nsurely.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static com.nsurely.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** IL05 Individual credit life (NS-IL05-001..006, AT-IL05-01..03). */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-credit")
@AutoConfigureMockMvc
class CreditLifeApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private com.nsurely.integration.OutboxDispatcher dispatcher;

    @Autowired
    private CreditService credit;

    @Test
    void coverNeedsBothTheDisbursementAndTheFirstPremium() throws Exception {
        String borrower = customer("Kefilwe Borrower", 40);
        String body = loan(borrower, "LSH-1001", 120000, 36, "SINGLE", "");
        String created = mockMvc.perform(json(post("/credit/loans"), "credit", body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUOTED"))
                .andExpect(jsonPath("$.monthlyPremium").value(102.0))
                .andExpect(jsonPath("$.singlePremium").value(3672.0))
                .andExpect(jsonPath("$.permanentDisability").value(true))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.ref");
        String policy = JsonPath.read(created, "$.policyRef");

        // The same loan sent again is the same loan; different terms under the same id are refused.
        mockMvc.perform(json(post("/credit/loans"), "credit", body))
                .andExpect(jsonPath("$.ref").value(ref))
                .andExpect(jsonPath("$.policyRef").value(policy));
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(borrower, "LSH-1001", 150000, 36, "SINGLE", "")))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select count(*) from crd_loan where lender_loan_id = 'LSH-1001'", Long.class))
                .isEqualTo(1);

        // AT-IL05-01: a disbursement notice without the first premium does not activate cover.
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balances"), "credit",
                        "{\"sourceReference\":\"S-0\",\"effectiveDate\":\"" + LocalDate.now() + "\",\"balance\":100000}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/credit/loans/" + ref + "/disbursement"), "credit",
                        "{\"disbursementDate\":\"" + LocalDate.now() + "\",\"reference\":\"DISB-1001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_PREMIUM"))
                .andExpect(jsonPath("$.coverStart").doesNotExist());
        assertThat(events("LoanDisbursed", ref)).isEqualTo(1);
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", com.nsurely.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT")).header(com.nsurely.testsupport.Payments.KEY, com.nsurely.testsupport.Payments.key()))
                .andExpect(status().isOk());
        mockMvc.perform(get("/credit/loans/" + ref).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.status").value("COVER_ACTIVE"))
                .andExpect(jsonPath("$.loan.coverStart").value(LocalDate.now().toString()))
                .andExpect(jsonPath("$.loan.coverEnd").value(LocalDate.now().plusMonths(36).toString()));

        // NS-IL05-002: term and cessation age come from the product rule; secured loans may run longer.
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(borrower, "LSH-1002", 50000, 72, "REGULAR", "")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("6–60 months")));
        String older = customer("Mothusi Older", 63);
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(older, "LSH-1003", 50000, 36, "REGULAR", "")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("cessation age of 65")));
        // NS-IL05-002: the exception needs the evidence it rests on.
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(older, "LSH-1003", 50000, 36, "REGULAR", ",\"secured\":true")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("exceptionEvidence"));
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(older, "LSH-1003", 50000, 36, "REGULAR",
                        ",\"secured\":true,\"exceptionEvidence\":\"Bond registration B-2026-0099\"")))
                .andExpect(status().isOk());
    }

    @Test
    void aRepeatedBalanceChangesNothingAndAConflictBlocksSettlement() throws Exception {
        String[] active = activeLoan("Oratile Balance", "LSH-2001", 120000, 36, "REGULAR", LocalDate.now().minusDays(100));
        String ref = active[0];
        String statement = "{\"sourceReference\":\"STMT-2026-10\",\"effectiveDate\":\"" + LocalDate.now().minusDays(30)
                + "\",\"balance\":110000}";
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balances"), "credit", statement))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.balance").value(110000.0))
                .andExpect(jsonPath("$.balances.length()").value(2));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balances"), "credit", statement))
                .andExpect(jsonPath("$.balances.length()").value(2));
        assertThat(events("LoanBalanceUpdated", ref)).isEqualTo(1);

        // NS-IL05-004: an older balance never replaces a newer one; it is kept as an exception.
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balances"), "credit", "{\"sourceReference\":\"STMT-2026-09\","
                        + "\"effectiveDate\":\"" + LocalDate.now().minusDays(60) + "\",\"balance\":115000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.balance").value(110000.0))
                .andExpect(jsonPath("$.loan.balanceException").value(containsString("older than the balance held")))
                .andExpect(jsonPath("$.settlementToday.blocked").value(true));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/settlement"), "credit",
                        "{\"settlementReference\":\"SET-2001\",\"settlementDate\":\"" + LocalDate.now() + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("balance exception is open")));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balance-exception/resolve"), "credit",
                        "{\"note\":\"Lender confirmed October statement is correct\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.balanceException").doesNotExist());

        // A lender file is answered row by row.
        mockMvc.perform(json(post("/credit/lenders/LND-0001/balances"), "credit", "{\"batchReference\":\"FILE-11\",\"rows\":["
                        + "{\"lenderLoanId\":\"LSH-2001\",\"effectiveDate\":\"" + LocalDate.now().minusDays(2) + "\",\"balance\":104000},"
                        + "{\"lenderLoanId\":\"LSH-9999\",\"effectiveDate\":\"" + LocalDate.now() + "\",\"balance\":1}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(1))
                .andExpect(jsonPath("$.unknown").value(1));
        mockMvc.perform(json(post("/credit/lenders/LND-0001/balances"), "credit", "{\"batchReference\":\"FILE-11\",\"rows\":["
                        + "{\"lenderLoanId\":\"LSH-2001\",\"effectiveDate\":\"" + LocalDate.now().minusDays(2) + "\",\"balance\":104000}]}"))
                .andExpect(jsonPath("$.duplicates").value(1))
                .andExpect(jsonPath("$.applied").value(0));
    }

    @Test
    void aClaimIsNotSettledOnAnAssumedBalance() throws Exception {
        String[] active = activeLoan("Tshepo Claim", "LSH-3001", 120000, 36, "REGULAR", LocalDate.now().minusDays(200));
        String ref = active[0];
        // AT-IL05-03: the only balance is 200 days old, so the claim goes to manual resolution.
        mockMvc.perform(get("/credit/loans/" + ref + "/claim-assessment").with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.manualResolution").value(true))
                .andExpect(jsonPath("$.lenderAmount").doesNotExist());
        String claim = "{\"eventDate\":\"" + LocalDate.now() + "\",\"claimRef\":\"CLM-9001\",\"payeeVerified\":true}";
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim"), "credit", claim))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("manual resolution")));
        mockMvc.perform(get("/credit/loans/" + ref).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.status").value("COVER_ACTIVE"))
                .andExpect(jsonPath("$.loan.balanceException").value(containsString("needs a confirmed balance")));

        // With a current balance from the lender, the lender is paid the balance and the estate the surplus.
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balance-exception/resolve"), "credit", "{\"note\":\"Lender sent a current statement\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balances"), "credit", "{\"sourceReference\":\"STMT-CLAIM\","
                        + "\"effectiveDate\":\"" + LocalDate.now().minusDays(2) + "\",\"balance\":90000}"))
                .andExpect(status().isOk());
        // Test C-28: cover started today, so the event is inside the product's waiting period, when only accidental
        // events are covered. The claim is refused unless the event is confirmed accidental.
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim"), "credit", claim))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("waiting period")));
        String accidental = claim.replace("}", ",\"accidental\":true}");
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim"), "credit",
                        accidental.replace("\"payeeVerified\":true", "\"payeeVerified\":false")))
                .andExpect(status().isUnprocessableEntity());
        // Only a benefit the loan carries can be claimed.
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim"), "credit",
                        accidental.replace("}", ",\"cause\":\"CRITICAL_ILLNESS\"}")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("does not cover critical illness")));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim"), "credit", accidental))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.status").value("CLAIMED"))
                .andExpect(jsonPath("$.loan.policyStatus").value("Terminated"))
                .andExpect(jsonPath("$.loan.lenderAmount").value(90000.0))
                .andExpect(jsonPath("$.loan.estateAmount").value(30000.0))
                // IL05 payee breakdown: the benefit, the event and who verified the lender's payment details.
                .andExpect(jsonPath("$.loan.claimCause").value("DEATH"))
                .andExpect(jsonPath("$.loan.claimAccidental").value(true))
                .andExpect(jsonPath("$.loan.claimEventDate").value(LocalDate.now().toString()))
                .andExpect(jsonPath("$.loan.valuationDate").value(LocalDate.now().toString()))
                .andExpect(jsonPath("$.loan.surplusPayeeName").value("Estate of Tshepo Claim"))
                // NS-IL05-005: the payee is verified by a second person, then the claim is paid.
                .andExpect(jsonPath("$.loan.claimStatus").value("PENDING_VERIFICATION"))
                .andExpect(jsonPath("$.loan.payeeVerifiedBy").doesNotExist());
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim/payment"), "admin", "{\"paymentReference\":\"EFT-CL-1\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("verified by a second person")));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim/verification"), "credit", "{\"note\":\"Called the lender\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim/verification"), "admin",
                        "{\"note\":\"Lender's settlement account confirmed on letterhead\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.claimStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.loan.payeeVerifiedBy").value("admin"))
                .andExpect(jsonPath("$.loan.payeeVerifiedAt").isNotEmpty());
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim/payment"), "credit", "{\"paymentReference\":\"EFT-CL-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.claimStatus").value("PAID"))
                .andExpect(jsonPath("$.loan.claimPaidReference").value("EFT-CL-1"));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim/payment"), "credit", "{\"paymentReference\":\"EFT-CL-2\"}"))
                .andExpect(status().isConflict());
        assertThat(events("CreditClaimPaid", ref)).isEqualTo(1);
        // The general claims route cannot pay a credit policy its sum assured.
        mockMvc.perform(json(post("/portfolio/claims"), "assessor", "{\"policy\":\"" + active[1] + "\",\"claimantName\":"
                        + "\"Tshepo Claim\",\"claimantMobile\":\"+267 72 000 000\",\"claimantRelationship\":\"Self\","
                        + "\"eventDate\":\"" + LocalDate.now() + "\",\"description\":\"Passed away.\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("credit life policy")));
        // The claim closes the credit policy, for death, so no further premium is due on it.
        mockMvc.perform(get("/servicing/policies/" + active[1]).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.contractStatus").value("Terminated"))
                .andExpect(jsonPath("$.policy.terminationReason").value("DEATH"))
                .andExpect(jsonPath("$.policy.nextPremiumDue").doesNotExist());
        assertThat(events("CreditCoverTerminated", ref)).isEqualTo(1);
        assertThat(events("PolicyTerminated", active[1])).isEqualTo(1);
        // The PolicyTerminated it raised finds the loan already closed: no second CreditCoverTerminated.
        dispatcher.dispatch();
        assertThat(events("CreditCoverTerminated", ref)).isEqualTo(1);
    }

    @Test
    void optionalBenefitsHaveTheirOwnLoadingWaitingAndAmount() throws Exception {
        // NS-IL05-003: temporary disability and critical illness load the premium (0.85 + 0.15 + 0.20 per mille).
        String borrower = customer("Kagiso Benefits", 40);
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(borrower, "LSH-8001", 120000, 24, "REGULAR",
                        ",\"temporaryDisability\":true,\"criticalIllness\":true")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.monthlyPremium").value(144.0))
                .andExpect(jsonPath("$.tdWaitingMonths").value(6))
                .andExpect(jsonPath("$.ciWaitingMonths").value(6))
                .andExpect(jsonPath("$.coverBasis").isNotEmpty());
        // NS-IL05-002: entry stops at 65 even where a secured loan may run to 80.
        String older = customer("Mma Entry", 66);
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(older, "LSH-8002", 20000, 12, "REGULAR", ",\"secured\":true")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("entry age")));

        String[] active = activeLoan("Lesego Disabled", "LSH-8003", 120000, 24, "REGULAR", LocalDate.now().minusMonths(8));
        String ref = active[0];
        jdbc.update("update crd_loan set temporary_disability = TRUE, td_waiting_months = 6, critical_illness = TRUE,"
                + " ci_waiting_months = 12 where record_ref = ?", ref);
        jdbc.update("update ins_policy set cover_start_date = ? where record_ref = ?",
                java.sql.Date.valueOf(LocalDate.now().minusMonths(8)), active[1]);
        mockMvc.perform(json(post("/credit/loans/" + ref + "/balances"), "credit", "{\"sourceReference\":\"STMT-TD\","
                        + "\"effectiveDate\":\"" + LocalDate.now().minusDays(3) + "\",\"balance\":80000}"))
                .andExpect(status().isOk());
        // Critical illness is still within its 12-month waiting period, and an accident does not shorten it.
        mockMvc.perform(get("/credit/loans/" + ref + "/claim-assessment").param("cause", "CRITICAL_ILLNESS")
                        .with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.inWaitingPeriod").value(true))
                .andExpect(jsonPath("$.lenderAmount").value(40000.0));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim"), "credit", "{\"eventDate\":\"" + LocalDate.now()
                        + "\",\"cause\":\"CRITICAL_ILLNESS\",\"accidental\":true,\"lenderAccount\":\"LSH-ACC-1\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("12-month waiting period")));
        // Temporary disability is past its 6 months: six level instalments (120,000 / 24 = 5,000) go to the lender.
        mockMvc.perform(json(post("/credit/loans/" + ref + "/claim"), "credit", "{\"eventDate\":\"" + LocalDate.now()
                        + "\",\"cause\":\"TEMPORARY_DISABILITY\",\"lenderAccount\":\"LSH-ACC-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.lenderAmount").value(30000.0))
                .andExpect(jsonPath("$.loan.estateAmount").value(0.0))
                .andExpect(jsonPath("$.loan.lenderAccount").value("LSH-ACC-1"));
    }

    @Test
    void aStaleBalanceBlocksSettlementAndARepeatedSettlementFileClosesOnce() throws Exception {
        String[] stale = activeLoan("Thato Stale", "LSH-7001", 60000, 24, "REGULAR", LocalDate.now().minusDays(120));
        // NS-IL05-004: the only balance is the disbursement 120 days ago: settlement raises an exception instead.
        mockMvc.perform(json(post("/credit/loans/" + stale[0] + "/settlement"), "credit",
                        "{\"settlementReference\":\"SET-7001\",\"settlementDate\":\"" + LocalDate.now() + "\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("no current lender balance")));
        mockMvc.perform(get("/credit/loans/" + stale[0]).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.status").value("COVER_ACTIVE"))
                .andExpect(jsonPath("$.loan.balanceException").value(containsString("needs a current balance")));

        // AT-IL05-02: a lender settlement file sent twice closes the loan once and raises at most one refund.
        String[] single = activeLoan("Pako File", "LSH-7002", 60000, 24, "SINGLE", LocalDate.now());
        String file = "{\"fileReference\":\"SETTLE-2026-11\",\"rows\":[{\"lenderLoanId\":\"LSH-7002\","
                + "\"settlementReference\":\"SET-7002\",\"settlementDate\":\"" + LocalDate.now() + "\"},"
                + "{\"lenderLoanId\":\"LSH-0000\",\"settlementReference\":\"SET-0\",\"settlementDate\":\""
                + LocalDate.now() + "\"}]}";
        mockMvc.perform(json(post("/credit/lenders/LND-0001/settlements"), "credit", file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(1))
                .andExpect(jsonPath("$.unknown").value(1));
        mockMvc.perform(json(post("/credit/lenders/LND-0001/settlements"), "credit", file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applied").value(0))
                .andExpect(jsonPath("$.duplicates").value(1));
        assertThat(jdbc.queryForObject("select count(*) from crd_refund where loan_ref = ?", Long.class, single[0]))
                .isEqualTo(1);
        assertThat(events("LoanSettled", single[0])).isEqualTo(1);
    }

    /** NS-IL05-001/006: a stored repayment schedule, the authoritative balance source and the duplicate-cover rule. */
    @Test
    void aLoanKeepsItsRepaymentScheduleAndABorrowerGetsNoDuplicateCoverWhereRefused() throws Exception {
        String borrower = customer("Onalenna Schedule", 35);
        String created = mockMvc.perform(json(post("/credit/loans"), "credit", loan(borrower, "LSH-7901", 24000, 24,
                        "REGULAR", ",\"interestRate\":12,\"balanceSource\":\"AMORTISATION_SCHEDULE\"")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.ref");
        mockMvc.perform(get("/credit/loans/" + ref + "/repayment-schedule").with(signedIn("credit", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceSource").value("AMORTISATION_SCHEDULE"))
                .andExpect(jsonPath("$.instalments.length()").value(24))
                .andExpect(jsonPath("$.instalments[0].payment").value(1129.76))
                .andExpect(jsonPath("$.instalments[23].closingBalance").value(0.0));
        // NS-IL05-004: a lender file's control totals are checked before any row is applied.
        String rowsJson = "\"rows\":[{\"lenderLoanId\":\"LSH-7901\",\"effectiveDate\":\"" + LocalDate.now()
                + "\",\"balance\":\"23000.00\"}]";
        mockMvc.perform(json(post("/credit/lenders/LND-0001/balances"), "credit",
                        "{\"batchReference\":\"CTRL-1\",\"recordCount\":2,\"controlTotal\":\"23000.00\"," + rowsJson + "}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/credit/lenders/LND-0001/balances"), "credit",
                        "{\"batchReference\":\"CTRL-1\",\"recordCount\":1,\"controlTotal\":\"23500.00\"," + rowsJson + "}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/credit/lenders/LND-0001/balances"), "credit",
                        "{\"batchReference\":\"CTRL-1\",\"recordCount\":1,\"controlTotal\":\"23000.00\"," + rowsJson + "}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/credit/loans"), "credit", loan(borrower, "LSH-7902", 1000, 12, "REGULAR",
                        ",\"balanceSource\":\"AMORTISATION_SCHEDULE\"")))
                .andExpect(status().isBadRequest());
        try {
            // NS-IL05-002: a rule change is proposed by one person and applies only once another approves it.
            mockMvc.perform(json(put("/credit/rule"), "admin", "{\"duplicateCover\":\"REFUSE_SAME_BORROWER\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.duplicateCover").value("ALLOW"))
                    .andExpect(jsonPath("$.pendingBy").value("admin"));
            mockMvc.perform(json(post("/credit/rule/decision"), "admin", "{\"approve\":true,\"note\":\"ok\"}"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(json(post("/credit/rule/decision"), "configurator",
                            "{\"approve\":true,\"note\":\"Agreed with the lender\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.duplicateCover").value("REFUSE_SAME_BORROWER"))
                    .andExpect(jsonPath("$.versionNo").value(org.hamcrest.Matchers.greaterThan(1)));
            mockMvc.perform(json(post("/credit/loans"), "credit", loan(borrower, "LSH-7903", 10000, 12, "REGULAR", "")))
                    .andExpect(status().isConflict());
        } finally {
            mockMvc.perform(json(put("/credit/rule"), "admin", "{\"duplicateCover\":\"ALLOW\"}"))
                    .andExpect(status().isOk());
            mockMvc.perform(json(post("/credit/rule/decision"), "configurator", "{\"approve\":true,\"note\":\"Back\"}"))
                    .andExpect(status().isOk());
        }
    }

    /** AT-SH10-01: whoever raised a refund by settling the loan cannot pay it, whatever roles they hold. */
    @Test
    void theMakerOfARefundCannotPayIt() throws Exception {
        String[] active = activeLoan("Kefilwe Maker", "LSH-4501", 120000, 36, "SINGLE", LocalDate.now());
        mockMvc.perform(json(post("/credit/loans/" + active[0] + "/settlement"), "admin",
                        "{\"settlementReference\":\"SET-4501\",\"settlementDate\":\"" + LocalDate.now() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refund.requestedBy").value("admin"));
        String refund = jdbc.queryForObject("select record_ref from crd_refund where loan_ref = ?", String.class,
                active[0]);
        mockMvc.perform(json(post("/credit/refunds/" + refund + "/payment"), "admin", "{\"paymentReference\":\"EFT-4501\"}"))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select status from crd_refund where record_ref = ?", String.class, refund))
                .isEqualTo("DUE");
    }

    @Test
    void anEarlySettlementClosesOnceAndRefundsOnce() throws Exception {
        String[] active = activeLoan("Lebogang Settle", "LSH-4001", 120000, 36, "SINGLE", LocalDate.now());
        String ref = active[0];
        String policy = active[1];
        mockMvc.perform(get("/credit/loans/" + ref + "/settlement-preview").with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.monthsRemaining").value(36))
                .andExpect(jsonPath("$.refund").value(3304.8));
        String settle = "{\"settlementReference\":\"SET-4001\",\"settlementDate\":\"" + LocalDate.now() + "\"}";
        mockMvc.perform(json(post("/credit/loans/" + ref + "/settlement"), "credit", settle))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.status").value("SETTLED"))
                .andExpect(jsonPath("$.loan.balance").value(0.0))
                .andExpect(jsonPath("$.refund.amount").value(3304.8))
                .andExpect(jsonPath("$.refund.status").value("DUE"));
        // AT-IL05-02: the lender's file sent again closes nothing more and raises no second refund.
        mockMvc.perform(json(post("/credit/loans/" + ref + "/settlement"), "credit", settle))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loan.status").value("SETTLED"));
        mockMvc.perform(json(post("/credit/loans/" + ref + "/settlement"), "credit", settle.replace("SET-4001", "SET-4002")))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select count(*) from crd_refund where loan_ref = ?", Long.class, ref)).isEqualTo(1);
        assertThat(events("LoanSettled", ref)).isEqualTo(1);
        assertThat(events("CreditCoverTerminated", ref)).isEqualTo(1);
        mockMvc.perform(get("/servicing/policies/" + policy).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.contractStatus").value("Terminated"))
                .andExpect(jsonPath("$.policy.terminationReason").value("LOAN_SETTLED"));

        String refund = JsonPath.read(mockMvc.perform(get("/credit/refunds").with(signedIn("credit", "password")))
                .andReturn().getResponse().getContentAsString(), "$[0].ref");
        mockMvc.perform(json(post("/credit/refunds/" + refund + "/payment"), "credit", "{\"paymentReference\":\"EFT-1\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/credit/refunds/" + refund + "/payment"), "admin", "{\"paymentReference\":\"EFT-7781\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"));
        mockMvc.perform(json(post("/credit/refunds/" + refund + "/payment"), "admin", "{\"paymentReference\":\"EFT-7782\"}"))
                .andExpect(status().isConflict());
        assertThat(events("PremiumRefunded", refund)).isEqualTo(1);

        // Refinancing settles the old loan and links the new one back to it.
        String[] old = activeLoan("Neo Refinance", "LSH-5001", 80000, 24, "REGULAR", LocalDate.now());
        mockMvc.perform(json(post("/credit/loans/" + old[0] + "/refinance"), "credit",
                        "{\"newLenderLoanId\":\"LSH-5002\",\"principal\":100000,\"termMonths\":36,\"settlementReference\":\"REFI-5001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refinancedFrom").value(old[0]))
                .andExpect(jsonPath("$.status").value("QUOTED"));
        mockMvc.perform(get("/credit/loans/" + old[0]).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.status").value("SETTLED"));
    }

    @Test
    void creditCoverEndsWhenThePolicyIsCancelledOrTheLoanTermRunsOut() throws Exception {
        // IL05 events: a cancelled credit policy ends the loan's cover, published once however often it is delivered.
        String[] cancelled = activeLoan("Boitumelo Cancel", "LSH-6001", 50000, 24, "REGULAR", LocalDate.now());
        mockMvc.perform(json(post("/portfolio/policies/" + cancelled[1] + "/cancel"), "admin",
                        "{\"reason\":\"Borrower's written request\"}"))
                .andExpect(status().isOk());
        dispatcher.dispatch();
        dispatcher.dispatch();
        assertThat(events("CreditCoverTerminated", cancelled[0])).isEqualTo(1);
        assertThat(jdbc.queryForObject("select payload from int_outbox_event where event_type = 'CreditCoverTerminated'"
                + " and aggregate_ref = ?", String.class, cancelled[0])).contains("CANCELLATION");
        mockMvc.perform(get("/credit/loans/" + cancelled[0]).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.status").value("CANCELLED"));

        // The loan term has run out with cover in force: the daily job ends the cover and the policy, for expiry.
        String[] ended = activeLoan("Lesedi Term", "LSH-6002", 50000, 12, "REGULAR", LocalDate.now().minusMonths(13));
        jdbc.update("update ins_policy set cover_start_date = ? where record_ref = ?",
                java.sql.Date.valueOf(LocalDate.now().minusMonths(13)), ended[1]);
        String[] running = activeLoan("Naledi Running", "LSH-6003", 50000, 12, "REGULAR", LocalDate.now());
        assertThat(credit.endExpiredTerms()).contains(ended[0]).doesNotContain(running[0]);
        assertThat(credit.endExpiredTerms()).doesNotContain(ended[0]);
        mockMvc.perform(get("/credit/loans/" + ended[0]).with(signedIn("credit", "password")))
                .andExpect(jsonPath("$.loan.status").value("EXPIRED"))
                .andExpect(jsonPath("$.loan.policyStatus").value("Terminated"));
        mockMvc.perform(get("/servicing/policies/" + ended[1]).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.policy.terminationReason").value("EXPIRY"));
        assertThat(events("CreditCoverTerminated", ended[0])).isEqualTo(1);
        dispatcher.dispatch();
        assertThat(events("CreditCoverTerminated", ended[0])).isEqualTo(1);
        assertThat(events("CreditCoverTerminated", running[0])).isZero();
    }

    /** A disbursed loan whose first premium has been paid: {loanRef, policyRef}. */
    private String[] activeLoan(String name, String lenderLoanId, int principal, int term, String basis,
            LocalDate disbursed) throws Exception {
        String borrower = customer(name, 40);
        String created = mockMvc.perform(json(post("/credit/loans"), "credit", loan(borrower, lenderLoanId, principal, term, basis, "")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.ref");
        String policy = JsonPath.read(created, "$.policyRef");
        mockMvc.perform(json(post("/credit/loans/" + ref + "/disbursement"), "credit",
                        "{\"disbursementDate\":\"" + disbursed + "\",\"reference\":\"DISB-" + lenderLoanId + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", com.nsurely.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT")).header(com.nsurely.testsupport.Payments.KEY, com.nsurely.testsupport.Payments.key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));
        return new String[] {ref, policy};
    }

    private static String loan(String borrower, String id, int principal, int term, String basis, String extra) {
        return "{\"lenderRef\":\"LND-0001\",\"lenderLoanId\":\"" + id + "\",\"customerRef\":\"" + borrower
                + "\",\"principal\":" + principal + ",\"termMonths\":" + term + ",\"premiumBasis\":\"" + basis + "\"" + extra + "}";
    }

    private long events(String type, String aggregate) {
        return jdbc.queryForObject("select count(*) from int_outbox_event where event_type = ? and aggregate_ref = ?",
                Long.class, type, aggregate);
    }

    private String customer(String name, int age) throws Exception {
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                                + "\",\"email\":\"c" + Math.abs(name.hashCode()) + "@example.com\",\"phone\":\"+267 71 950 001\","
                                + "\"dateOfBirth\":\"" + LocalDate.now().minusYears(age).minusDays(10) + "\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + ref + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return ref;
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
