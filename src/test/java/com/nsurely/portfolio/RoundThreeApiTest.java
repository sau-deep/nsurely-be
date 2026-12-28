package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.platform.PlatformService;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Round 3 of the pending work: the Audit Administrator role and audit retention (NS-SH11-003/005), the rating
 * calculation tester (SH03 workspace), wording applicability, scheduling and rejection (NS-SH09A-001) and the
 * reconciliation cut-off (NS-SH13-004).
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-round-three")
@AutoConfigureMockMvc
class RoundThreeApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformService platform;

    @Test
    void theAuditAdministratorKeepsTheTrailAndChangesNothingElse() throws Exception {
        mockMvc.perform(get("/audits/evidence").with(signedIn("auditadmin", "password"))).andExpect(status().isOk());
        mockMvc.perform(get("/audits/evidence/verify").with(signedIn("auditadmin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intact").value(true));
        mockMvc.perform(get("/audits/evidence/retention").with(signedIn("auditadmin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retentionYears").value(10))
                .andExpect(jsonPath("$.appendOnly").value(true));
        mockMvc.perform(get("/portfolio/policies").with(signedIn("auditadmin", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/portfolio/customers"), "auditadmin", "{\"name\":\"Nobody\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/platform/wordings"), "auditadmin", "{}")).andExpect(status().isForbidden());
    }

    @Test
    void theCalculationTesterPricesAnyInputsWithoutSavingAQuote() throws Exception {
        Long quotesBefore = jdbc.queryForObject("select count(*) from nb_quote", Long.class);
        String inputs = "{\"product\":\"Term Life\",\"tier\":\"Bronze\",\"dateOfBirth\":\"1985-06-15\"}";
        String first = mockMvc.perform(json(post("/portfolio/calculation-test"), "admin", inputs))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.product").value("Term Life"))
                .andExpect(jsonPath("$.result.premium").isNumber())
                .andExpect(jsonPath("$.saved").value(false))
                .andExpect(jsonPath("$.pricingVersion").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String hash = JsonPath.read(first, "$.inputHash");
        assertThat(hash).matches("[0-9a-f]{64}");
        // The same inputs, in any order, hash the same: a result can be matched to a golden case.
        mockMvc.perform(json(post("/portfolio/calculation-test"), "admin",
                        "{\"dateOfBirth\":\"1985-06-15\",\"tier\":\"Bronze\",\"product\":\"Term Life\"}"))
                .andExpect(jsonPath("$.inputHash").value(hash));
        mockMvc.perform(json(post("/portfolio/calculation-test"), "admin", "{\"product\":\"Term Life\",\"tier\":\"Bronze\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("dateOfBirth"));
        mockMvc.perform(json(post("/portfolio/calculation-test"), "onboarding", inputs))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select count(*) from nb_quote", Long.class)).isEqualTo(quotesBefore);
    }

    @Test
    void aWordingTakesEffectOnItsApprovedDateAndOlderVersionsStayApplicableBefore() throws Exception {
        LocalDate later = LocalDate.now().plusDays(30);
        String ref = JsonPath.read(mockMvc.perform(json(post("/platform/wordings"), "configurator",
                        "{\"product\":\"Term Life\",\"clauseType\":\"EXCLUSION\",\"title\":\"Hazardous pursuits\","
                                + "\"body\":\"No benefit for death during motor racing.\",\"jurisdiction\":\"BW\","
                                + "\"language\":\"en\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(post("/platform/wordings/" + ref + "/versions/1/approval").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.sha256").value(org.hamcrest.Matchers.matchesPattern("[0-9a-f]{64}")));
        // Version 2 is approved now but applies only from its effective date.
        mockMvc.perform(json(post("/platform/wordings"), "configurator", "{\"ref\":\"" + ref + "\",\"product\":\"Term Life\","
                        + "\"clauseType\":\"EXCLUSION\",\"title\":\"Hazardous pursuits\",\"body\":\"No benefit for death"
                        + " during motor or air racing.\",\"effectiveFrom\":\"" + later + "\"}"))
                .andExpect(jsonPath("$.version").value(2));
        mockMvc.perform(post("/platform/wordings/" + ref + "/versions/2/approval").with(signedIn("configurator", "password")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/platform/wordings/" + ref + "/versions/2/approval").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.status").value("SCHEDULED"))
                .andExpect(jsonPath("$.effectiveFrom").value(later.toString()));
        mockMvc.perform(get("/platform/wordings/applicable?product=Term Life").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.ref == '" + ref + "')].version").value(hasItem(1)));
        mockMvc.perform(get("/platform/wordings/applicable?product=Term Life&date=" + later).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.ref == '" + ref + "')].version").value(hasItem(2)));
        // Its date arrives: version 2 becomes the approved one, version 1 is superseded but kept.
        jdbc.update("update doc_wording set effective_from = ? where record_ref = ? and version_no = 2",
                java.sql.Date.valueOf(LocalDate.now()), ref);
        assertThat(platform.promoteDueWordings()).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForList("select status from doc_wording where record_ref = ? order by version_no",
                String.class, ref)).containsExactly("SUPERSEDED", "APPROVED");
        // A draft can be turned down with a reason; a wrong type or a past date is refused.
        mockMvc.perform(json(post("/platform/wordings"), "configurator", "{\"ref\":\"" + ref + "\",\"product\":\"Term Life\","
                + "\"clauseType\":\"EXCLUSION\",\"title\":\"x\",\"body\":\"y\"}")).andExpect(status().isOk());
        mockMvc.perform(json(post("/platform/wordings/" + ref + "/versions/3/rejection"), "admin",
                        "{\"reason\":\"Legal has not reviewed it\"}"))
                .andExpect(jsonPath("$.status").value("REJECTED"));
        mockMvc.perform(json(post("/platform/wordings"), "configurator", "{\"product\":\"Term Life\",\"clauseType\":\"POEM\","
                + "\"title\":\"x\",\"body\":\"y\"}")).andExpect(status().isBadRequest());
        mockMvc.perform(json(post("/platform/wordings"), "configurator", "{\"product\":\"Term Life\",\"clauseType\":\"CLAUSE\","
                        + "\"title\":\"x\",\"body\":\"y\",\"effectiveFrom\":\"" + LocalDate.now().minusDays(1) + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void theSubledgerReconciliationStatesAndAppliesItsCutOff() throws Exception {
        mockMvc.perform(get("/reports/management?from=2001-01-01&to=2001-01-31").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sections[?(@.key == 'finance')].reconciliation[0].basis")
                        .value(hasItem(containsString("cut-off 2001-01-01 to 2001-01-31"))))
                .andExpect(jsonPath("$.sections[?(@.key == 'finance')].reconciliation[0].operational").value(hasItem(0)));
        mockMvc.perform(get("/reports/management").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.sections[?(@.key == 'finance')].reconciliation[0].basis")
                        .value(hasItem(containsString("no cut-off"))));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
