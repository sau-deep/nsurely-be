package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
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

/** Round 4 of the pending work. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-round-four;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class RoundFourApiTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    /** §09-POLICY (owner decision): a lapsed policy is reinstated on a reasoned request decided by someone else. */
    @Test
    void aLapsedPolicyIsReinstatedOnlyOnAReasonedRequestDecidedBySomeoneElse() throws Exception {
        String policy = activePolicy("Masego Lapse", "masegolapse");
        jdbc.update("update ins_policy set status = 'Lapsed' where record_ref = ?", policy);
        String base = "/servicing/policies/" + policy;
        mockMvc.perform(json(post(base + "/reinstatement-request"), "support",
                        "{\"reason\":\"Policyholder paid the arrears at the branch\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post(base + "/reinstatement-request"), "support",
                        "{\"reason\":\"Policyholder paid the arrears at the branch\",\"healthDeclaration\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contractStatus").value("Reinstatement Pending"));
        // Refused: the policy stays lapsed.
        mockMvc.perform(json(post(base + "/reinstatement"), "admin", "{\"approve\":false,\"note\":\"Medical evidence needed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contractStatus").value("Lapsed"));
        // Asked again by the admin, who then cannot decide it; another approver reinstates it.
        mockMvc.perform(json(post(base + "/reinstatement-request"), "admin",
                        "{\"reason\":\"Medical evidence received and reviewed\",\"healthDeclaration\":true}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post(base + "/reinstatement"), "admin", "{\"approve\":true,\"note\":\"ok\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post(base + "/reinstatement"), "underwriter", "{\"approve\":true,\"note\":\"Evidence clear\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contractStatus").value("Active"));
        assertThat(jdbc.queryForObject("select next_premium_due from ins_policy where record_ref = ?", java.sql.Date.class,
                policy).toLocalDate()).isEqualTo(LocalDate.now());
    }

    /** §09-CLAIM: a notification waits as Notified (no reserve, no checks) until the claims desk registers it. */
    @Test
    void aNotifiedClaimIsRegisteredBeforeItsChecksRun() throws Exception {
        String policy = activePolicy("Boipelo Notify", "boipelonotify");
        String body = "{\"policy\":\"" + policy + "\",\"claimantName\":\"Kin Notify\",\"claimantMobile\":\"+267 72 000 000\","
                + "\"claimantRelationship\":\"Spouse\",\"eventDate\":\"" + LocalDate.now().minusDays(1)
                + "\",\"description\":\"Reported by phone.\"";
        mockMvc.perform(json(post("/portfolio/claims/notifications"), "assessor", body + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("source"));
        String claim = JsonPath.read(mockMvc.perform(json(post("/portfolio/claims/notifications"), "assessor",
                        body + ",\"source\":\"PHONE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Notified"))
                .andExpect(jsonPath("$.actions[0]").value("register"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        assertThat(jdbc.queryForObject("select count(*) from clm_reserve_movement where claim_ref = ?", Long.class, claim)).isZero();
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/assess"), "assessor", "{}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/register"), "assessor", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(org.hamcrest.Matchers.oneOf("Under Review", "Approved")))
                .andExpect(jsonPath("$.checks[0].result").value(org.hamcrest.Matchers.oneOf("Pass", "Fail")));
    }

    /** §10-ISSUE: a requested inception date and an operation reference with a status resource. */
    @Test
    void issueTakesARequestedInceptionDateAndAnswersWithAnOperation() throws Exception {
        String customer = customer("Thato Inception", "thatoinception");
        LocalDate start = LocalDate.now().plusDays(10);
        mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Term Life\",\"amount\":50000,\"premium\":50,\"requestedInceptionDate\":\""
                        + LocalDate.now().minusDays(1) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("requestedInceptionDate"));
        var issued = mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\"" + customer
                        + "\",\"product\":\"Term Life\",\"amount\":50000,\"premium\":50,\"requestedInceptionDate\":\""
                        + start + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        String policy = JsonPath.read(issued.getContentAsString(), "$.id");
        String operation = issued.getHeader("Operation-Id");
        assertThat(issued.getHeader("Location")).isEqualTo("/operations/" + operation);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/operations/" + operation)
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.resultRef").value(policy));
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", com.nsure.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT")).header(com.nsure.testsupport.Payments.KEY, com.nsure.testsupport.Payments.key()))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select cover_start_date from ins_policy where record_ref = ?", java.sql.Date.class,
                policy).toLocalDate()).isEqualTo(start);
    }

    /** NS-SH09A-002: a claim letter is generated on a claim from a published claim-letter template. */
    @Test
    void aClaimLetterIsGeneratedFromAPublishedTemplate() throws Exception {
        mockMvc.perform(json(post("/portfolio/document-templates"), "configurator", "{\"code\":\"CLAIM_RECEIVED\","
                        + "\"kind\":\"CLAIM_LETTER\",\"title\":\"Claim received\",\"body\":\"Dear {{customerName}},\\nWe"
                        + " received claim {{claimRef}} on policy {{policyRef}}. It is {{claimStatus}}.\","
                        + "\"requiredFields\":\"claimRef,customerName\",\"maxPages\":1}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/portfolio/document-templates/CLAIM_RECEIVED/versions/1/approve")
                        .with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String policy = activePolicy("Lesedi Letter", "lesediletter");
        String claim = JsonPath.read(mockMvc.perform(json(post("/portfolio/claims/notifications"), "assessor",
                        "{\"policy\":\"" + policy + "\",\"claimantName\":\"Kin Letter\",\"claimantMobile\":\"+267 72 000 000\","
                                + "\"claimantRelationship\":\"Spouse\",\"eventDate\":\"" + LocalDate.now().minusDays(1)
                                + "\",\"description\":\"Reported.\",\"source\":\"EMAIL\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/documents/generate"), "assessor",
                        "{\"templateCode\":\"CLAIM_RECEIVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.type == 'Claim received')]").isNotEmpty());
        // A policy template is not a claim letter.
        mockMvc.perform(json(post("/portfolio/claims/" + claim + "/documents/generate"), "assessor",
                        "{\"templateCode\":\"POLICY_CONFIRMATION\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    /** §10-OPERATIONS: the policy sweeps run as a background operation with a status resource. */
    @Test
    void thePolicySweepRunsAsAnOperation() throws Exception {
        var accepted = mockMvc.perform(post("/portfolio/policies/sweep?async=true").with(signedIn("admin", "password")))
                .andExpect(status().isAccepted())
                .andReturn().getResponse();
        String location = accepted.getHeader("Location");
        assertThat(location).startsWith("/operations/");
        String state = "ACCEPTED";
        for (int i = 0; i < 50 && !"SUCCEEDED".equals(state) && !"FAILED".equals(state); i++) {
            Thread.sleep(100);
            state = JsonPath.read(mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get(location).with(signedIn("admin", "password")))
                    .andReturn().getResponse().getContentAsString(), "$.status");
        }
        assertThat(state).isEqualTo("SUCCEEDED");
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    String customer(String name, String username) throws Exception {
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                        + "\",\"email\":\"" + username + "@example.com\",\"phone\":\"+267 71 800 000\",\"username\":\""
                        + username + "\",\"password\":\"password1\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/customers/" + ref + "/kyc"), "admin", "{}")).andExpect(status().isOk());
        return ref;
    }

    String activePolicy(String name, String username) throws Exception {
        String customer = customer(name, username);
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"), "admin", "{\"customerRef\":\""
                        + customer + "\",\"product\":\"Term Life\",\"amount\":50000,\"premium\":50}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"), "admin", com.nsure.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT")).header(com.nsure.testsupport.Payments.KEY, com.nsure.testsupport.Payments.key()))
                .andExpect(status().isOk());
        return policy;
    }

    static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
