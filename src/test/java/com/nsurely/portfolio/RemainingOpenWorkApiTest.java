package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.group.IncomeInstalments;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Income calendar maths, mock signing and the mock IFRS 17 engine. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-remaining")
@AutoConfigureMockMvc
class RemainingOpenWorkApiTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void partialItemsAreClosedAndTheBuildIsRecordedForTheOneService() throws Exception {
        mockMvc.perform(get("/platform/partial-closures").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(164))
                .andExpect(jsonPath("$[?(@.status != 'CLOSED')]").isEmpty());
        mockMvc.perform(post("/ops/promotions").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buildRef\":\"build-164\",\"stage\":\"UAT\",\"note\":\"A second estate\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/ops/promotions").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buildRef\":\"build-164\",\"stage\":\"SERVICE\",\"note\":\"This service\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stage").value("SERVICE"));
        mockMvc.perform(post("/migration/opening-balances").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"system\":\"LEGACY-P\",\"expectedPremium\":\"0\",\"expectedSumAssured\":\"0\",\"expectedClaims\":\"0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BALANCED"));
        mockMvc.perform(post("/migration/opening-balances").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"system\":\"LEGACY-P\",\"expectedPremium\":\"10.00\",\"expectedSumAssured\":\"0\",\"expectedClaims\":\"0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BREAK"))
                .andExpect(jsonPath("$.premiumGap").value(-10.0));
    }

    @Test
    void releaseDecisionsD01ToD18AreApprovedAndCloseTheScopeItems() throws Exception {
        String body = mockMvc.perform(get("/platform/decisions").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(18))
                .andExpect(jsonPath("$[0].code").value("D01"))
                .andExpect(jsonPath("$[0].status").value("APPROVED"))
                .andExpect(jsonPath("$[17].code").value("D18"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("grace is 30 days").contains("25 percent").contains("follow the person");
        mockMvc.perform(get("/platform/scope-exceptions").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'FR-012')].status").value("ACCEPTED"))
                .andExpect(jsonPath("$[?(@.code == 'FR-099')].status").value("ACCEPTED"))
                .andExpect(jsonPath("$[?(@.code == 'FR-226-235')].status").value("ACCEPTED"))
                .andExpect(jsonPath("$[?(@.code == 'DIGITAL-MOBILE')].status").value("ACCEPTED"));
    }

    @Test
    void escalationAppliesOnEachAnniversaryAndTheCalendarStopsAtCessation() {
        assertThat(IncomeInstalments.amountAt(new BigDecimal("6000"), new BigDecimal("5"), 1))
                .isEqualByComparingTo("6000.00");
        assertThat(IncomeInstalments.amountAt(new BigDecimal("6000"), new BigDecimal("5"), 13))
                .isEqualByComparingTo("6300.00");
        assertThat(IncomeInstalments.dueDates(LocalDate.parse("2026-05-01"), LocalDate.parse("2026-07-01"))).hasSize(3);
        assertThat(IncomeInstalments.dueDates(null, LocalDate.parse("2026-07-01"))).isEmpty();
    }

    @Test
    void aSignatureIsBoundToTheStoredHashAndCompletedByTheMockProvider() throws Exception {
        String text = "POLICY SCHEDULE Name: Kago Mosweu Cover 100000";
        String document = JsonPath.read(mockMvc.perform(json(post("/documents/extractions"), "admin",
                        "{\"documentType\":\"OTHER\",\"fileName\":\"schedule.txt\",\"contentType\":\"text/plain\","
                                + "\"contentBase64\":\""
                                + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        String ref = JsonPath.read(mockMvc.perform(json(post("/documents/signatures"), "admin",
                        "{\"documentRef\":\"" + document + "\",\"signerName\":\"Kago Mosweu\","
                                + "\"signerEmail\":\"kago@example.com\",\"purpose\":\"Accept the policy schedule\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REQUESTED"))
                .andExpect(jsonPath("$.provider").value("MOCK_SIGN"))
                .andExpect(jsonPath("$.documentSha256").isNotEmpty())
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/documents/signatures/" + ref + "/complete"), "admin", "{\"outcome\":\"COMPLETED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.providerRef").value("MOCK-" + ref));
        mockMvc.perform(get("/documents/signatures").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].ref").value(ref));
    }

    @Test
    void theMockIfrsEngineSubmitsBelRaAndCsmForASecondPersonToApprove() throws Exception {
        String body = mockMvc.perform(post("/platform/ifrs17/valuations").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demo").value(true))
                .andExpect(jsonPath("$.posted").value(true))
                .andExpect(jsonPath("$.journals.length()").value(3))
                .andExpect(jsonPath("$.results.length()").value(3))
                .andExpect(jsonPath("$.bel").isNumber())
                .andReturn().getResponse().getContentAsString();
        String journal = JsonPath.read(body, "$.journals[0]");
        mockMvc.perform(get("/finance/journals/" + journal).with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eventType").value("Ifrs17BelRecognised"))
                .andExpect(jsonPath("$.status").value("POSTED"))
                .andExpect(jsonPath("$.lines[0].accountCode").value("5600"))
                .andExpect(jsonPath("$.lines[1].accountCode").value("2400"));
        String result = JsonPath.read(body, "$.results[0]");
        mockMvc.perform(post("/platform/actuarial-results/" + result + "/decision").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true,\"note\":\"self\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/platform/actuarial-results/" + result + "/decision").with(signedIn("secadmin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true,\"note\":\"Demo model accepted for illustration\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
