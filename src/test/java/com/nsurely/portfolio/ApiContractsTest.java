package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.audit.evidence.EvidenceChain;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Round 2 of the pending work, with the §10 command contracts switched on as in an installation: claim approval and
 * issue need If-Match and (issue) an Idempotency-Key; the claim Evidence Pending stage; application withdrawal and
 * expiry; and audit evidence that records role, channel and the state before and after (NS-DAT-004).
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-api-contracts",
        "nsurely.api.require-expected-version=true"})
@AutoConfigureMockMvc
class ApiContractsTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ApplicationWorkflow applications;

    @Autowired
    private EvidenceChain evidence;

    private static final String EVIDENCE = "\"evidenceOverrideReason\":\"Certificate seen at the branch; copy to follow\"";

    /** Evidence is waived on payouts of any size here; the waiver ceiling (NS-24) is tested in ClaimSegregationApiTest. */
    @org.junit.jupiter.api.BeforeEach
    void waiveEvidenceOnAnyPayout() {
        jdbc.update("update operational_control set numeric_value = 1000000"
                + " where control_key = 'claim.evidence_waiver_ceiling'");
    }

    @Test
    void issueWithoutAnIdempotencyKeyIsRefusedAndARepeatIssuesOnce() throws Exception {
        String customer = customer("Tebogo Contract", "tebogocontract");
        String issue = "{\"customerRef\":\"" + customer + "\",\"product\":\"Term Life\",\"amount\":20000,\"premium\":50}";
        mockMvc.perform(json(post("/portfolio/policies"), "admin", issue))
                .andExpect(status().isPreconditionRequired())
                .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("Idempotency-Key"));
        String key = UUID.randomUUID().toString();
        String first = mockMvc.perform(json(post("/portfolio/policies"), "admin", issue).header("Idempotency-Key", key))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(json(post("/portfolio/policies"), "admin", issue).header("Idempotency-Key", key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value((String) JsonPath.read(first, "$.id")));
    }

    @Test
    void approvingAClaimNeedsTheVersionReadAndAReason() throws Exception {
        String claim = assessedClaim("Kabelo Contract", "kabelocontract");
        String approve = "{\"payoutAmount\":45000,\"payeeAccountRef\":\"62004567\"," + EVIDENCE + "}";
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approve))
                .andExpect(status().isPreconditionRequired())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("If-Match"));
        long version = version(claim);
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approve)
                        .header("If-Match", String.valueOf(version + 5)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STALE_VERSION"));
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin", approve)
                        .header("If-Match", String.valueOf(version)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("reason"));
        // The payee must be named, and must be the claim's current payee.
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin",
                        "{\"payoutAmount\":45000,\"reason\":\"Assessed in full\"," + EVIDENCE + "}")
                        .header("If-Match", String.valueOf(version)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("payeeAccountRef"));
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin",
                        "{\"payoutAmount\":45000,\"payeeAccountRef\":\"99999999\",\"reason\":\"Assessed in full\"," + EVIDENCE + "}")
                        .header("If-Match", String.valueOf(version)))
                .andExpect(status().isConflict());
        // The amount is the server's: more than the eligible amount is refused whatever the client sends.
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin",
                        "{\"payoutAmount\":60000,\"payeeAccountRef\":\"62004567\",\"reason\":\"Assessed in full\"," + EVIDENCE + "}")
                        .header("If-Match", String.valueOf(version)))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/approve"), "admin",
                        "{\"payoutAmount\":45000,\"payeeAccountRef\":\"62004567\",\"reason\":\"Partial payout agreed with the claimant\"," + EVIDENCE + "}")
                        .header("If-Match", String.valueOf(version)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Approved"));
    }

    @Test
    void aClaimWaitsInEvidencePendingUntilTheEvidenceArrives() throws Exception {
        String claim = lodgedClaim("Mpho Evidence", "mphoevidence");
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/request-evidence"), "assessor", "{}").header("If-Match", String.valueOf(version(claim))))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/request-evidence"), "onboarding",
                        "{\"reason\":\"Certified death certificate\"}").header("If-Match", String.valueOf(version(claim))))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/request-evidence"), "assessor",
                        "{\"reason\":\"Certified death certificate\"}").header("If-Match", String.valueOf(version(claim))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Evidence Pending"))
                .andExpect(jsonPath("$.actions[0]").value("evidence-received"));
        // Nothing is assessed while the claim waits for its evidence.
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/assess"), "assessor", "{\"note\":\"" + com.nsurely.testsupport.Claims.NOTE + "\",\"recommendedAmount\":1000}").header("If-Match", String.valueOf(version(claim))))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/evidence-received"), "assessor",
                        "{\"note\":\"Certified copy received at the branch\"}").header("If-Match", String.valueOf(version(claim))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Under Review"));

        // NS-DAT-004: the move is evidence with the actor's role, the channel and the states before and after.
        List<com.nsurely.audit.evidence.AuditEvidence> rows = evidence.search("Claim", claim, "assessor", 20);
        com.nsurely.audit.evidence.AuditEvidence requested = rows.stream()
                .filter(e -> e.getAction().equals("Claim: Evidence requested")).findFirst().orElseThrow();
        assertThat(requested.getBeforeState()).isEqualTo("Under Review");
        assertThat(requested.getAfterState()).isEqualTo("Evidence Pending");
        assertThat(requested.getChannel()).isEqualTo(EvidenceChain.STAFF);
        assertThat(requested.getActorRole()).isNotBlank();
        assertThat(evidence.verify().intact()).isTrue();
    }

    @Test
    void aWithdrawalNeedsAReasonAndAnIdleApplicationExpires() throws Exception {
        String customer = customer("Lorato Withdraw", "loratowithdraw");
        String withdrawn = application(customer);
        mockMvc.perform(json(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/portfolio/applications/" + withdrawn), "admin", "{\"status\":\"Withdrawn\"}").header("If-Match", String.valueOf(appVersion(withdrawn))))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/portfolio/applications/" + withdrawn), "admin",
                        "{\"status\":\"Withdrawn\",\"reason\":\"Applicant bought cover elsewhere\"}").header("If-Match", String.valueOf(appVersion(withdrawn))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Withdrawn"));
        // Withdrawn is final: nothing moves it again.
        mockMvc.perform(json(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/portfolio/applications/" + withdrawn), "admin", "{\"status\":\"Ready to issue\"}").header("If-Match", String.valueOf(appVersion(withdrawn))))
                .andExpect(status().is4xxClientError());

        String idle = application(customer);
        jdbc.update("update ins_application set status_changed_at = ? where record_ref = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusDays(applications.validityDays() + 1)), idle);
        assertThat(applications.expireIdle()).contains(idle).doesNotContain(withdrawn);
        assertThat(jdbc.queryForObject("select status from ins_application where record_ref = ?", String.class, idle))
                .isEqualTo("Expired");
        mockMvc.perform(json(post("/portfolio/policies"), "admin",
                        "{\"applicationRef\":\"" + idle + "\"}").header("Idempotency-Key", UUID.randomUUID().toString())
                        .header("If-Match", "0"))
                .andExpect(status().is4xxClientError());
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private String customer(String name, String username) throws Exception {
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                        + "\",\"email\":\"" + username + "@example.com\",\"phone\":\"+267 71 700 000\",\"username\":\""
                        + username + "\",\"password\":\"password1\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/customers/" + ref + "/kyc"), "admin", "{}").header("If-Match", "0")).andExpect(status().isOk());
        return ref;
    }

    /** An application waiting for underwriting (a saved draft would also be open). */
    private String application(String customer) throws Exception {
        return JsonPath.read(mockMvc.perform(json(post("/portfolio/applications"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"Term Life\",\"tier\":\"Bronze\",\"status\":\"Draft\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    }

    /** A claim over the straight-through ceiling, lodged by staff and waiting in Under Review. */
    private String lodgedClaim(String name, String username) throws Exception {
        String customer = customer(name, username);
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"Term Life\",\"amount\":50000,\"premium\":50}")
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", com.nsurely.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT")).header(com.nsurely.testsupport.Payments.KEY, com.nsurely.testsupport.Payments.key()))
                .andExpect(status().isOk());
        jdbc.update("update ins_policy set cover_start_date = ? where record_ref = ?", LocalDate.now().minusDays(60),
                policy);
        String claimant = name.split(" ")[0] + " Kin";
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/beneficiaries"), "admin",
                        "{\"fullName\":\"" + claimant + "\",\"relationship\":\"Spouse\",\"mobile\":\"+267 72 000 000\","
                                + "\"payoutMethod\":\"Bank Account\",\"accountRef\":\"62004567\"}"))
                .andExpect(status().isOk());
        jdbc.update("update ins_policy_beneficiary set effective_from = ? where full_name = ?",
                LocalDate.now().minusDays(60), claimant);
        String body = mockMvc.perform(json(post("/portfolio/claims"), "assessor", "{\"policy\":\"" + policy
                        + "\",\"claimantName\":\"" + claimant + "\",\"claimantMobile\":\"+267 72 000 000\","
                        + "\"claimantRelationship\":\"Spouse\",\"eventDate\":\"" + LocalDate.now().minusDays(1)
                        + "\",\"description\":\"Passed away at home.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Under Review"))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private String assessedClaim(String name, String username) throws Exception {
        String claim = lodgedClaim(name, username);
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/assess"), "assessor", "{\"note\":\""
                        + com.nsurely.testsupport.Claims.NOTE + "\",\"recommendedAmount\":"
                        + com.nsurely.testsupport.Claims.mostPayable(mockMvc, claim) + "}")
                        .header("If-Match", String.valueOf(version(claim))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Recommended"));
        // NS-23: admin entered the beneficiary's account; someone else verifies it before approval.
        com.nsurely.testsupport.Claims.verifyPayee(mockMvc, claim, "assessor2").andExpect(status().isOk());
        return claim;
    }

    private long appVersion(String application) {
        return jdbc.queryForObject("select row_version from ins_application where record_ref = ?", Long.class, application);
    }

    private long version(String claim) {
        Map<String, Object> row = jdbc.queryForMap("select row_version from ins_claim where record_ref = ?", claim);
        return ((Number) row.values().iterator().next()).longValue();
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
