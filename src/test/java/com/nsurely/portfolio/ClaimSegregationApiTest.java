package com.nsurely.portfolio;

import static com.nsurely.portfolio.PolicyWorkflowApiTest.json;
import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.testsupport.Claims;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * nsurely 09 (NS-23 to NS-26, nsurely_UI_Test_Report_2026-12-07): claims assessment, payee verification and payout
 * segregation, enforced on the API whatever the screen offers and whoever calls it (admin included).
 *
 * <ul>
 *   <li>NS-23: the payee is verified by someone other than whoever entered it; recommending never verifies it.</li>
 *   <li>NS-24: above the evidence waiver ceiling a claim with 0 of 2 documents is neither recommended nor approved, a
 *       reason notwithstanding; the approver (and the recommender, and the payee's enterer) cannot release the payout.</li>
 *   <li>NS-25: a recommendation needs a note and an amount; a claim that can only be rejected is never offered it.</li>
 *   <li>NS-26: the approval limit is known before approving; a referral is recorded and reaches the higher-authority
 *       queue, for an approver whose limit covers it.</li>
 * </ul>
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-claim-segregation")
@AutoConfigureMockMvc
class ClaimSegregationApiTest {

    private static final String CEILING = "/admin/controls/claim.evidence_waiver_ceiling";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private EntityManager em;

    @Autowired
    private TransactionTemplate tx;

    /** CLM-0844: a BWP 750,000 death claim with 0 of 2 documents, the payee entered by the assessor. */
    @Test
    void aLargeClaimWithoutItsDocumentsIsBlockedAndItsApproverCannotPayIt() throws Exception {
        String policy = policy("Kago Segregate", "kagosegregate", 750000, "Mpho Segregate");
        String claim = lodge(policy, "Mpho Segregate");
        mockMvc.perform(get("/portfolio/claims").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.id == '" + claim + "')].evidenceWaiverCeiling").value(hasItem(10000.0)));

        // NS-23: the assessor enters the payee and ticks "I checked these details": the details are kept, unverified.
        String payee = "{\"name\":\"Mpho Segregate\",\"relationship\":\"Spouse\",\"payoutMethod\":\"Bank Account\","
                + "\"accountRef\":\"62007777\",\"verified\":true}";
        mockMvc.perform(json(put("/portfolio/claims/" + claim + "/payee"), "assessor", payee))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payee.verified").value(false))
                .andExpect(jsonPath("$.payee.verifiedBy").value(""))
                .andExpect(jsonPath("$.payeeChangedBy").value("assessor"));
        // ...and cannot verify them afterwards either.
        mockMvc.perform(json(put("/portfolio/claims/" + claim + "/payee"), "assessor", payee))
                .andExpect(status().isForbidden());

        // NS-25: a recommendation needs a note and an amount, no more than the most payable.
        BigDecimal most = Claims.mostPayable(mockMvc, claim);
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/assess"), "assessor", "{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("note"));
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/assess"), "assessor", "{\"note\":\"" + Claims.NOTE + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("recommendedAmount"));
        Claims.assess(mockMvc, claim, "assessor", most.add(BigDecimal.ONE))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("recommendedAmount"));
        // NS-24: 750,000 with 0 of 2 documents cannot be recommended (the ceiling is 10,000).
        Claims.assess(mockMvc, claim, "assessor", most)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("Death certificate, Identity document")));
        // Within the ceiling it is recommended; the payee is still not verified by recommending it.
        Claims.assess(mockMvc, claim, "assessor", new BigDecimal("10000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Recommended"))
                .andExpect(jsonPath("$.recommendedAmount").value(10000))
                .andExpect(jsonPath("$.assessmentNote").value(Claims.NOTE))
                .andExpect(jsonPath("$.payee.verified").value(false))
                .andExpect(jsonPath("$.fourEyesApplied").value(false));

        // Nobody approves an unverified payee; admin sees why before trying.
        mockMvc.perform(get("/portfolio/claims").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.myActions[*]").value(not(hasItem("approve"))))
                .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.blocked.approve").value(
                        hasItem(containsString("not verified"))));
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approval(null, true)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("verify")));
        Claims.verifyPayee(mockMvc, claim, "assessor2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payee.verified").value(true))
                .andExpect(jsonPath("$.payee.verifiedBy").value("assessor2"));

        // NS-24 by direct API: admin asks for the full 750,000 with a waiver reason; the evidence is still required.
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approval(most, true)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("evidence waiver ceiling")));
        // The recommended 10,000 is within the ceiling: approved with the waiver reason recorded.
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approval(null, true)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Approved"))
                .andExpect(jsonPath("$.payoutAmount").value(10000))
                .andExpect(jsonPath("$.fourEyesApplied").value(true))
                .andExpect(jsonPath("$.authority.myActions[*]").value(not(hasItem("pay"))))
                .andExpect(jsonPath("$.authority.blocked.pay").value(containsString("You approved")));

        // NS-24: recommendation, approval and payout release are three people, for admin too.
        mockMvc.perform(post("/portfolio/claims/" + claim + "/pay").with(signedIn("admin", "password")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("You approved")));
        mockMvc.perform(post("/portfolio/claims/" + claim + "/pay").with(signedIn("assessor", "password")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(containsString("You recommended")));
        mockMvc.perform(post("/portfolio/claims/" + claim + "/pay").with(signedIn("assessor2", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Payout Sent"))
                .andExpect(jsonPath("$.payoutAmount").value(10000));
    }

    /** CLM-0843: a claim whose hard checks failed can only be rejected; recommending it is not offered or accepted. */
    @Test
    void aClaimThatCanOnlyBeRejectedIsNeverOfferedForRecommendation() throws Exception {
        String policy = policy("Neo Rejectonly", "neorejectonly", 25000, "Kabo Rejectonly");
        // The event is before cover started: Policy Active and Premiums Paid fail.
        tx.executeWithoutResult(s -> em.createQuery("update InsurancePolicy p set p.coverStartDate = :start where p.ref = :ref")
                .setParameter("start", LocalDate.now()).setParameter("ref", policy).executeUpdate());
        String body = mockMvc.perform(json(post("/portfolio/claims"), "assessor", lodgement(policy, "Kabo Rejectonly", 3)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Under Review"))
                .andExpect(jsonPath("$.checks[?(@.name == 'Policy Active')].result").value(hasItem("Fail")))
                .andExpect(jsonPath("$.actions[*]").value(not(hasItem("assess"))))
                .andExpect(jsonPath("$.actions[*]").value(hasItem("reject")))
                .andExpect(jsonPath("$.authority.myActions[*]").value(not(hasItem("assess"))))
                .andReturn().getResponse().getContentAsString();
        String claim = JsonPath.read(body, "$.id");
        Claims.assess(mockMvc, claim, "assessor", new BigDecimal("1000"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("can only be rejected")));
    }

    /** The approval limit is known before approving, and a referral reaches the higher-authority queue. */
    @Test
    void aClaimAboveTheApproversLimitIsReferredAndWaitsForAHigherAuthority() throws Exception {
        // Evidence is waived here so the referral itself is under test. On the API the ceiling moves only through
        // break-glass access (see the four-eyes test below), so the test sets it directly.
        ceiling(1000000);
        try {
            String policy = policy("Lesedi Refer", "lesedirefer", 750000, "Tau Refer");
            String claim = lodge(policy, "Tau Refer");
            Claims.recommend(mockMvc, claim, "assessor", "assessor2");

            // assessor2 (Claims Assessor, limit 50,000) sees the limit and the referral before trying to approve.
            mockMvc.perform(get("/portfolio/claims").with(signedIn("assessor2", "password")))
                    .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.approvalLimit").value(hasItem(50000.0)))
                    .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.decisionAmount").value(hasItem(750000.0)))
                    .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.myActions[*]").value(hasItem("refer-up")))
                    .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.myActions[*]").value(not(hasItem("approve"))))
                    .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.blocked.approve").value(
                            hasItem(containsString("above your approval limit"))));
            mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "assessor2", approval(null, true)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(containsString("refer it up")));
            // Nor is it approved for less to fit within the limit (no partial approval).
            mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "assessor2",
                            approval(new BigDecimal("40000"), true)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(containsString("not approved for less")));
            // An approver within their own limit is not offered a referral.
            mockMvc.perform(json(post("/portfolio/claims/" + claim + "/refer-up"), "admin", "{\"reason\":\"Not mine\"}"))
                    .andExpect(status().isUnprocessableEntity());

            mockMvc.perform(json(post("/portfolio/claims/" + claim + "/refer-up"), "assessor2",
                            "{\"reason\":\"Above my BWP 50,000 limit; for the claims manager\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("Recommended"))
                    .andExpect(jsonPath("$.referredLimit").value(750000.0))
                    .andExpect(jsonPath("$.referredBy").value("assessor2"))
                    .andExpect(jsonPath("$.referredAt").isNotEmpty());
            // The referral stands until it is decided: it is not re-sent or overwritten, and no longer offered.
            mockMvc.perform(json(post("/portfolio/claims/" + claim + "/refer-up"), "assessor2", "{\"reason\":\"Again, louder\"}"))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(containsString("already referred")));
            mockMvc.perform(get("/portfolio/claims").with(signedIn("assessor2", "password")))
                    .andExpect(jsonPath("$[?(@.id == '" + claim + "')].authority.myActions[*]").value(not(hasItem("refer-up"))));
            assertThat(events("ClaimReferred", claim)).isEqualTo(1L);
            mockMvc.perform(get("/portfolio/history/claim/" + claim).with(signedIn("admin", "password")))
                    .andExpect(jsonPath("$[?(@.action == 'Referred to a higher authority')].performedBy").value(
                            hasItem("assessor2")));

            // It leaves the ordinary approval queue for the higher-authority queue: admin (unlimited) may act on it,
            // assessor2 (who referred it, and whose limit is too low) may not.
            List<Map<String, Object>> adminQueue = queue("admin");
            assertThat(adminQueue).anySatisfy(item -> {
                assertThat(item.get("key")).isEqualTo("CLAIM_REFERRAL:" + claim);
                assertThat(item.get("canAct")).isEqualTo(true);
            });
            assertThat(adminQueue).noneSatisfy(item -> assertThat(item.get("key")).isEqualTo("CLAIM_DECISION:" + claim));
            assertThat(queue("assessor2")).noneSatisfy(item -> {
                assertThat(item.get("key")).isEqualTo("CLAIM_REFERRAL:" + claim);
                assertThat(item.get("canAct")).isEqualTo(true);
            });

            // The higher authority decides it; the referral is cleared with the decision.
            mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approval(null, true)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("Approved"))
                    .andExpect(jsonPath("$.payoutAmount").value(750000))
                    .andExpect(jsonPath("$.referredLimit").value(org.hamcrest.Matchers.nullValue()));
        } finally {
            ceiling(10000);
        }
    }

    /** The demo baseline has claim four-eyes on; switching it off, or raising the waiver ceiling, is break-glass only. */
    @Test
    void claimFourEyesAndTheWaiverCeilingChangeOnlyThroughBreakGlass() throws Exception {
        mockMvc.perform(get("/admin/controls").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.key == 'claim.four_eyes')].enabled").value(hasItem(true)))
                .andExpect(jsonPath("$[?(@.key == 'claim.evidence_waiver_ceiling')].failMode").value(hasItem("CLOSED")));
        // No role holds UPDATE_CONTROL, the administrator included: it comes only through time-limited, reviewed
        // emergency access (EmergencyAccessApiTest), and each change needs a reason and is kept in the history.
        mockMvc.perform(json(put("/admin/controls/claim.four_eyes"), "assessor", "{\"enabled\":false,\"reason\":\"Demo\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(put("/admin/controls/claim.four_eyes"), "admin", "{\"enabled\":false,\"reason\":\"Demo\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(put(CEILING), "admin", "{\"numericValue\":1000000,\"reason\":\"Waive everything\"}"))
                .andExpect(status().isForbidden());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────────────────

    private void ceiling(int amount) {
        tx.executeWithoutResult(s -> em.createNativeQuery("update operational_control set numeric_value = :value"
                        + " where control_key = 'claim.evidence_waiver_ceiling'")
                .setParameter("value", amount).executeUpdate());
    }

    /** The approve body: a reason, optionally an amount, and optionally a reason for approving without evidence. */
    private static String approval(BigDecimal amount, boolean waiveEvidence) {
        return "{\"reason\":\"Cover confirmed on the event date; payee verified\""
                + (amount == null ? "" : ",\"payoutAmount\":" + amount.toPlainString())
                + (waiveEvidence ? ",\"evidenceOverrideReason\":\"Certificates to follow\"" : "") + "}";
    }

    /** A paid-up Term Life policy whose cover started 60 days ago, with a beneficiary entered by admin. */
    private String policy(String name, String username, int cover, String beneficiary) throws Exception {
        String customer = mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"" + name + "\",\"email\":\"" + username + "@example.com\",\"phone\":\"+267 71 000 001\","
                                + "\"username\":\"" + username + "\",\"password\":\"password1\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(post("/portfolio/customers/" + JsonPath.read(customer, "$.id") + "/kyc")
                .with(signedIn("admin", "password"))).andExpect(status().isOk());
        String body = mockMvc.perform(json(post("/portfolio/policies"), "admin",
                        "{\"name\":\"" + name + "\",\"product\":\"Term Life\",\"amount\":" + cover + ",\"premium\":50}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(body, "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + ref + "/payments"), "admin",
                        com.nsurely.testsupport.Payments.staff(mockMvc, ref, "admin", "Bank EFT"))
                        .header(com.nsurely.testsupport.Payments.KEY, com.nsurely.testsupport.Payments.key()))
                .andExpect(status().isOk());
        tx.executeWithoutResult(s -> em.createQuery("update InsurancePolicy p set p.coverStartDate = :start where p.ref = :ref")
                .setParameter("start", LocalDate.now().minusDays(60)).setParameter("ref", ref).executeUpdate());
        mockMvc.perform(json(post("/portfolio/policies/" + ref + "/beneficiaries"), "admin",
                        "{\"fullName\":\"" + beneficiary + "\",\"relationship\":\"Spouse\",\"mobile\":\"+267 72 000 000\","
                                + "\"payoutMethod\":\"Bank Account\",\"accountRef\":\"62004567\"}"))
                .andExpect(status().isOk());
        tx.executeWithoutResult(s -> em.createQuery("update PolicyBeneficiary b set b.effectiveFrom ="
                        + " (select p.coverStartDate from InsurancePolicy p where p.ref = :ref)"
                        + " where b.fullName = :name and b.policy.ref = :ref")
                .setParameter("ref", ref).setParameter("name", beneficiary).executeUpdate());
        return ref;
    }

    private String lodge(String policy, String claimant) throws Exception {
        String body = mockMvc.perform(json(post("/portfolio/claims"), "assessor", lodgement(policy, claimant, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Under Review"))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private static String lodgement(String policy, String claimant, int daysAgo) {
        return "{\"policy\":\"" + policy + "\",\"claimantName\":\"" + claimant + "\",\"claimantMobile\":\"+267 72 000 000\","
                + "\"claimantRelationship\":\"Spouse\",\"eventDate\":\"" + LocalDate.now().minusDays(daysAgo)
                + "\",\"description\":\"Passed away at home.\"}";
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> queue(String user) throws Exception {
        String body = mockMvc.perform(get("/ops/queue").with(signedIn(user, "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(body, List.class);
    }

    private long events(String type, String aggregate) {
        return tx.execute(s -> em.createQuery("select count(e) from OutboxEvent e where e.eventType = :t"
                        + " and e.aggregateRef = :a", Long.class).setParameter("t", type).setParameter("a", aggregate)
                .getSingleResult());
    }
}
