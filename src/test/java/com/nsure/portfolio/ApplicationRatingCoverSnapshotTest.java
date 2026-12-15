package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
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
 * Nsure 06: application rating, underwriting and a consistent cover snapshot (UI test report 2026-12-07, NS-16,
 * NS-17, NS-18, NS-19). Each test reproduces the finding as reported, then checks the server now refuses or
 * corrects it.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-ns06;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class ApplicationRatingCoverSnapshotTest {

    private static final String DISCLOSED = "\"declarationAccepted\":true,\"disclosures\":{\"TOBACCO\":\"NO\",\"TREATMENT\":\"NO\"}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private EntityManager em;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private ClaimFinancials financials;

    // ── NS-16: the product's "Manual review" approach ────────────────────────────────────────────────

    @Test
    void ns16_aManualReviewPlanIsReferredAndAnApplicationTheRulesAcceptedEarlierIsNotIssued() throws Exception {
        // Before the plan is released as manual review, the rules accept a Family Funeral Silver application.
        String early = customer("Lorato Early", 32);
        String accepted = application(early, "Family Funeral", "Silver", DISCLOSED);
        mockMvc.perform(get("/portfolio/applications").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.id == '" + accepted + "')].status").value("Ready to issue"));

        // APP-2049: the released configuration of the plan says "Manual review", with its own evidence limit.
        jdbc.update("update ins_product_config set catalogue_product = 'Family Funeral', plan_name = 'Silver',"
                + " status = 'Active', underwriting = 'Manual review', rules = '{\"maxCoverWithoutEvidence\":40000}',"
                + " published_tier_id = (select t.id from ins_cover_tier t join ins_product p on p.id = t.product_id"
                + " where p.name = 'Family Funeral' and t.name = 'Silver') where record_ref = 'CFG-001'");

        // The same cover is now referred to an underwriter with the evidence the product asks for, never accepted by
        // the rules, and cannot be issued.
        String customer = customer("Kabo Manual", 32);
        String app = application(customer, "Family Funeral", "Silver", DISCLOSED);
        mockMvc.perform(get("/portfolio/applications").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.id == '" + app + "')].status").value(hasItem(not("Ready to issue"))));
        String detail = mockMvc.perform(get("/underwriting/applications/" + app).with(signedIn("underwriter", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.underwritingCase.approach").value("MANUAL_REVIEW"))
                .andExpect(jsonPath("$.underwritingCase.configRef").value("CFG-001 v1"))
                .andExpect(jsonPath("$.underwritingCase.decision").doesNotExist())
                .andExpect(jsonPath("$.underwritingCase.status").value("EVIDENCE_PENDING"))
                .andExpect(jsonPath("$.evidence[*].requirement").value(hasItem("Medical examination report")))
                .andReturn().getResponse().getContentAsString();
        List<String> reasons = JsonPath.read(detail, "$.underwritingCase.referralReasons");
        assertThat(reasons).anySatisfy(r -> assertThat(r).contains("Manual review").contains("CFG-001 v1"));
        assertThat(reasons).anySatisfy(r -> assertThat(r).contains("without evidence"));
        mockMvc.perform(json(post("/portfolio/policies"), "admin", issue(app)))
                .andExpect(status().isUnprocessableEntity());

        // The application the rules accepted before is refused at issue, not rewritten, and listed for review.
        mockMvc.perform(json(post("/portfolio/policies"), "admin", issue(accepted)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("accepted by the rules")));
        mockMvc.perform(get("/portfolio/reconciliation/cover").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.kind == 'MANUAL_REVIEW_ACCEPTED_BY_RULES')].ref").value(hasItem(accepted)))
                .andExpect(jsonPath("$.items[?(@.kind == 'MANUAL_REVIEW_ACCEPTED_BY_RULES')].ref").value(not(hasItem(app))));

        // An underwriter reopens and decides it; then it issues.
        String caseRef = JsonPath.read(mockMvc.perform(get("/underwriting/applications/" + accepted)
                .with(signedIn("underwriter", "password"))).andReturn().getResponse().getContentAsString(),
                "$.underwritingCase.ref");
        mockMvc.perform(json(post("/underwriting/cases/" + caseRef + "/reopen"), "underwriter",
                        "{\"reason\":\"Plan is set to manual review; decide by hand\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/underwriting/cases/" + caseRef + "/decision"), "underwriter",
                        "{\"decision\":\"ACCEPT_STANDARD\",\"reason\":\"Reviewed by hand: standard risk.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.underwritingCase.decidedBy").value("underwriter"));
        mockMvc.perform(json(post("/portfolio/policies"), "admin", issue(accepted)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Pending Payment"));
    }

    // ── NS-17/NS-19: the accepted quote, named by version, is what is reviewed, submitted and issued ──────

    @Test
    void ns19_theApplicationNamesTheQuoteVersionReviewedAndAStaleOrDifferentOfferIsRefused() throws Exception {
        String customer = customer("Neo Quote", 32);
        String v1 = mockMvc.perform(json(post("/portfolio/quotes"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Family Funeral\",\"tier\":\"Bronze\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                // The product's own benefit, never a generic "Death benefit"; the plan's text is kept apart.
                .andExpect(jsonPath("$.trace.benefits").value(hasItem("Funeral benefit")))
                .andExpect(jsonPath("$.trace.benefits").value(not(hasItem("Death benefit"))))
                .andExpect(jsonPath("$.trace.planDescription").value("Essential funeral cover"))
                .andExpect(jsonPath("$.trace.plan.name").value("Bronze"))
                .andExpect(jsonPath("$.trace.plan.cover").value("25000.00"))
                .andReturn().getResponse().getContentAsString();
        String quote = JsonPath.read(v1, "$.ref");
        BigDecimal reviewed = new BigDecimal(JsonPath.read(v1, "$.premium").toString());
        mockMvc.perform(post("/portfolio/quotes/" + quote + "/requote").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.version").value(2));

        String base = "{\"customerRef\":\"" + customer + "\",\"product\":\"Family Funeral\",\"tier\":\"Bronze\","
                + "\"quoteRef\":\"" + quote + "\"," + DISCLOSED;
        // A stale version (the screen still showed v1) is refused, not swapped for v2.
        mockMvc.perform(json(post("/portfolio/applications"), "admin", base + ",\"quoteVersion\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("replaced by version 2")));
        // The version must be named.
        mockMvc.perform(json(post("/portfolio/applications"), "admin", base + "}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("quoteVersion")));
        // NS-19 as reported: the wizard sent the plan's "from" premium (15) while the review showed the quote.
        mockMvc.perform(json(post("/portfolio/applications"), "admin", base + ",\"quoteVersion\":2,\"premium\":15}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("premium 15")));
        mockMvc.perform(json(post("/portfolio/applications"), "admin", base.replace("\"tier\":\"Bronze\"",
                        "\"tier\":\"Silver\"") + ",\"quoteVersion\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("plan Silver")));

        // Submitted on v2 as quoted: the declaration accepts it, and review, submission and issue carry one price.
        String app = JsonPath.read(mockMvc.perform(json(post("/portfolio/applications"), "admin",
                        base + ",\"quoteVersion\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Ready to issue"))
                .andExpect(jsonPath("$.quoteRef").value(quote))
                .andExpect(jsonPath("$.quoteVersion").value(2))
                .andExpect(jsonPath("$.premium").value(reviewed.doubleValue()))
                .andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(get("/portfolio/quotes/" + quote).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].version").value(2))
                .andExpect(jsonPath("$[0].status").value("ACCEPTED"))
                .andExpect(jsonPath("$[0].applicationRef").value(app));
        mockMvc.perform(json(post("/portfolio/applications"), "admin", base + ",\"quoteVersion\":2}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("already taken up")));

        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", issue(app)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.quoteVersion").value(2))
                .andExpect(jsonPath("$.premium").value(reviewed.doubleValue()))
                .andReturn().getResponse().getContentAsString(), "$.id");
        assertOneSumAssured(policy, new BigDecimal("25000"));
    }

    @Test
    void ns17_aThirtyTwoYearOldsBronzeIssuesAtTheReviewedPriceWithTheFiftyPercentLoadingKept() throws Exception {
        String customer = customer("Mpho Loaded", 32);
        String quoted = mockMvc.perform(json(post("/portfolio/quotes"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Term Life\",\"tier\":\"Bronze\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String quote = JsonPath.read(quoted, "$.ref");
        BigDecimal reviewed = new BigDecimal(JsonPath.read(quoted, "$.premium").toString());
        String app = JsonPath.read(mockMvc.perform(json(post("/portfolio/applications"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"Term Life\",\"tier\":\"Bronze\",\"quoteRef\":\"" + quote
                        + "\",\"quoteVersion\":1,\"declarationAccepted\":true,\"disclosures\":{\"TOBACCO\":\"YES\","
                        + "\"TREATMENT\":\"NO\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(reviewed.doubleValue()))
                .andReturn().getResponse().getContentAsString(), "$.id");
        String caseRef = JsonPath.read(mockMvc.perform(get("/underwriting/applications/" + app)
                .with(signedIn("underwriter", "password"))).andReturn().getResponse().getContentAsString(),
                "$.underwritingCase.ref");
        BigDecimal loaded = reviewed.multiply(new BigDecimal("1.5")).setScale(2, java.math.RoundingMode.HALF_UP);
        mockMvc.perform(json(post("/underwriting/cases/" + caseRef + "/decision"), "underwriter",
                        "{\"decision\":\"ACCEPT_WITH_TERMS\",\"loadingPercent\":50,\"reason\":\"Smoker: 50% loading.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.underwritingCase.offerPremium").value(loaded.doubleValue()));
        mockMvc.perform(json(post("/underwriting/cases/" + caseRef + "/offer"), "admin",
                        "{\"accept\":true,\"note\":\"Signed revised offer received\"}"))
                .andExpect(status().isOk());

        // The revised offer is a new accepted quote version; issue takes it with the loading, never the base price.
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", issue(app)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(loaded.doubleValue()))
                .andExpect(jsonPath("$.quoteVersion").value(2))
                .andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(get("/portfolio/quotes/" + quote + "/replay").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.reproduced").value(true));
        assertThat(jdbc.queryForObject("select uw_terms from ins_policy where record_ref = ?", String.class, policy))
                .contains("50%");
    }

    @Test
    void ns18_aPlanWhoseRatesArePricedForAnotherCoverIsNotQuotedOrIssued() throws Exception {
        // NS-02 shape: the Gold plan is on sale for more cover than its rates are priced for.
        String customer = customer("Tumo Mismatch", 40);
        jdbc.update("update ins_cover_tier set cover_amount = 300000 where name = 'Gold' and product_id ="
                + " (select id from ins_product where name = 'Family Funeral')");
        try {
            mockMvc.perform(json(post("/portfolio/quotes"), "admin", "{\"customerRef\":\"" + customer
                            + "\",\"product\":\"Family Funeral\",\"tier\":\"Gold\"}"))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(containsString("cannot be quoted until the plan's cover")));
            mockMvc.perform(json(post("/portfolio/applications"), "admin", "{\"customerRef\":\"" + customer
                            + "\",\"product\":\"Family Funeral\",\"tier\":\"Gold\"," + DISCLOSED + "}"))
                    .andExpect(status().isUnprocessableEntity());
            mockMvc.perform(get("/portfolio/reconciliation/cover").with(signedIn("admin", "password")))
                    .andExpect(jsonPath("$.items[?(@.kind == 'PLAN_RATE_COVER')].product").value(hasItem("Family Funeral")));
        } finally {
            jdbc.update("update ins_cover_tier set cover_amount = 100000 where name = 'Gold' and product_id ="
                    + " (select id from ins_product where name = 'Family Funeral')");
        }
    }

    // ── NS-18: claim cover and reserve follow the insured life on the event date ──────────────────────

    @Test
    void ns18_clm0843_aFuneralClaimIsHeldToTheInsuredLifesCoverAndItsReserveToThePayable() throws Exception {
        String policy = activePolicy("Lesego Funeral", 32, "Family Funeral", "Bronze");
        // POL-10843 as reported: issued with a policy amount of 300,000 while its main insured is covered for 25,000.
        jdbc.update("update ins_policy set amount = 300000 where record_ref = ?", policy);

        String claim = JsonPath.read(mockMvc.perform(json(post("/portfolio/claims"), "admin", "{\"policy\":\"" + policy
                        + "\",\"claimantName\":\"Mpho Funeral\",\"claimantMobile\":\"+267 71 400 801\","
                        + "\"claimantRelationship\":\"Spouse\",\"description\":\"Funeral\",\"claimType\":\"Funeral benefit\","
                        + "\"eventDate\":\"" + LocalDate.now() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.amount").value(25000.0))
                .andReturn().getResponse().getContentAsString(), "$.id");
        String financialsJson = mockMvc.perform(get("/portfolio/claims/" + claim + "/financials")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reserve").value(25000.0))
                .andExpect(jsonPath("$.lifeLimit").value(25000.0))
                .andExpect(jsonPath("$.calculation.sumAssured").value(25000.0))
                .andExpect(jsonPath("$.calculation.mostPayable").value(25000.0))
                .andExpect(jsonPath("$.calculation.lines[*].label").value(not(hasItem("Limit cap"))))
                .andExpect(jsonPath("$.calculation.lines[*].label").value(hasItem("Cover mismatch")))
                .andReturn().getResponse().getContentAsString();
        assertThat(financialsJson).doesNotContain("-25000");

        // The contract is not rewritten; the mismatch is reported for its own correction.
        assertThat(jdbc.queryForObject("select amount from ins_policy where record_ref = ?", BigDecimal.class, policy))
                .isEqualByComparingTo("300000");
        mockMvc.perform(get("/portfolio/reconciliation/cover").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.kind == 'POLICY_LIFE_COVER')].ref").value(hasItem(policy)))
                .andExpect(jsonPath("$.items[?(@.kind == 'CLAIM_RESERVE_ABOVE_PAYABLE')].ref").value(not(hasItem(claim))));

        // A reserve above the cover is refused wherever it is attempted.
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            InsuranceClaim row = em.createQuery("select c from InsuranceClaim c where c.ref = :ref", InsuranceClaim.class)
                    .setParameter("ref", claim).getSingleResult();
            financials.reserve(row, new BigDecimal("50000"), "Test", "admin");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("more than its cover");

        // Review (PR #12): the report lists contracts still in force; an ended one cannot be endorsed, so it drops out.
        jdbc.update("update ins_policy set status = 'Cancelled' where record_ref = ?", policy);
        mockMvc.perform(get("/portfolio/reconciliation/cover").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.kind == 'POLICY_LIFE_COVER')].ref").value(not(hasItem(policy))));
    }

    @Test
    void ns18_aRateTableQuoteThatPricesNoMainInsuredIsNotIssued() throws Exception {
        // Review (PR #12): the issue check fails closed. A stored rate-table quote whose lives lost the main insured
        // has no cover to compare with its sum assured, so it is refused rather than issued unchecked.
        String customer = customer("Boitumelo Trace", 33);
        String quoted = mockMvc.perform(json(post("/portfolio/quotes"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Family Funeral\",\"tier\":\"Bronze\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pricingMethod").value("RATE_TABLE"))
                .andReturn().getResponse().getContentAsString();
        String quote = JsonPath.read(quoted, "$.ref");
        String app = JsonPath.read(mockMvc.perform(json(post("/portfolio/applications"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"Family Funeral\",\"tier\":\"Bronze\",\"quoteRef\":\"" + quote
                        + "\",\"quoteVersion\":1," + DISCLOSED + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Ready to issue"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        jdbc.update("update nb_quote set trace_json = replace(trace_json, '\"relationship\":\"Main Insured\"',"
                + " '\"relationship\":\"Spouse\"') where record_ref = ?", quote);
        mockMvc.perform(json(post("/portfolio/policies"), "admin", issue(app)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("prices no main insured")));
    }

    @Test
    void ns18_aClaimForAnEventBeforeASumAssuredChangeUsesTheEventDateCoverForItsLimitAndReserve() throws Exception {
        String policy = activePolicy("Kagiso Endorsed", 36, "Family Funeral", "Bronze");
        LocalDate start = LocalDate.now().minusMonths(3);
        tx.executeWithoutResult(s -> em.createQuery("update InsurancePolicy p set p.coverStartDate = :start"
                + " where p.ref = :ref").setParameter("start", start).setParameter("ref", policy).executeUpdate());
        String endorsement = JsonPath.read(mockMvc.perform(json(post("/servicing/policies/" + policy + "/endorsements"),
                        "admin", "{\"type\":\"SUM_ASSURED\",\"tier\":\"Silver\",\"reason\":\"More cover\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/servicing/endorsements/" + endorsement + "/decision"), "underwriter",
                        "{\"approve\":true,\"note\":\"Evidence seen\"}"))
                .andExpect(jsonPath("$.status").value("APPLIED"));
        assertThat(jdbc.queryForObject("select amount from ins_policy where record_ref = ?", BigDecimal.class, policy))
                .isEqualByComparingTo("50000");

        // The death happened before the change took effect: Bronze's 25,000 is the cover, the limit and the reserve.
        String before = JsonPath.read(mockMvc.perform(json(post("/portfolio/claims"), "admin", "{\"policy\":\"" + policy
                        + "\",\"claimantName\":\"Neo Endorsed\",\"claimantMobile\":\"+267 71 400 802\","
                        + "\"claimantRelationship\":\"Spouse\",\"description\":\"Funeral\",\"claimType\":\"Funeral benefit\","
                        + "\"eventDate\":\"" + LocalDate.now().minusDays(10) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.amount").value(25000.0))
                .andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(get("/portfolio/claims/" + before + "/financials").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.reserve").value(25000.0))
                .andExpect(jsonPath("$.lifeLimit").value(25000.0))
                .andExpect(jsonPath("$.calculation.mostPayable").value(25000.0))
                .andExpect(jsonPath("$.calculation.lines[*].label").value(not(hasItem("Cover mismatch"))));
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private void assertOneSumAssured(String policy, BigDecimal expected) {
        assertThat(jdbc.queryForObject("select amount from ins_policy where record_ref = ?", BigDecimal.class, policy))
                .isEqualByComparingTo(expected);
        assertThat(jdbc.queryForObject("select l.cover_amount from ins_policy_life_cover l join ins_policy p"
                        + " on p.id = l.policy_id join relationship_type r on r.id = l.relationship_type_id"
                        + " where p.record_ref = ? and r.is_self_relationship = true", BigDecimal.class, policy))
                .isEqualByComparingTo(expected);
    }

    private String application(String customer, String product, String tier, String extra) throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/applications"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"," + extra + "}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    private static String issue(String app) {
        return "{\"applicationRef\":\"" + app + "\"}";
    }

    private String activePolicy(String name, int age, String product, String tier) throws Exception {
        String customer = customer(name, age);
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        // Nsure 07: a staff payment confirms the amount, period and reference, under one Idempotency-Key.
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin",
                        com.nsure.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT"))
                        .header(com.nsure.testsupport.Payments.KEY, com.nsure.testsupport.Payments.key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));
        return policy;
    }

    private String customer(String name, int age) throws Exception {
        String body = mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                        + "\",\"email\":\"" + name.replace(" ", "").toLowerCase() + "@example.com\",\"phone\":\"+267 71 6"
                        + Math.abs(name.hashCode() % 100000) + "\",\"dateOfBirth\":\""
                        + LocalDate.now().minusYears(age).minusDays(10) + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(body, "$.id");
        mockMvc.perform(post("/portfolio/customers/" + ref + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return ref;
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
