package com.nsurely.platform;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * NS-SH08-007 / NS-SH13-006: commission and reinsurance extracts, actuarial dimensions, schema versions, run
 * parameters and correction lineage; approved actuarial results come back through a controlled, second-person import.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-extracts")
@AutoConfigureMockMvc
class ExtractsAndActuarialResultsApiTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void extractsCarryTheirSchemaParametersAndLineage() throws Exception {
        String first = JsonPath.read(mockMvc.perform(json(post("/platform/extracts"), "admin",
                        "{\"extractType\":\"POLICIES\",\"periodFrom\":\"2020-01-01\",\"periodTo\":\"2099-12-31\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaVersion").value("policies-2"))
                .andExpect(jsonPath("$.parameters").value(containsString("periodFrom=2020-01-01")))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        for (String type : new String[] {"COMMISSIONS", "REINSURANCE"}) {
            mockMvc.perform(json(post("/platform/extracts"), "admin", "{\"extractType\":\"" + type + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.schemaVersion").value(type.toLowerCase() + "-1"))
                    .andExpect(jsonPath("$.rows").isArray());
        }
        mockMvc.perform(json(post("/platform/extracts"), "admin", "{\"extractType\":\"CLAIMS\",\"correctsRef\":\""
                        + first + "\",\"correctionReason\":\"Wrong extract type\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("same extract type")));
        mockMvc.perform(json(post("/platform/extracts"), "admin", "{\"extractType\":\"POLICIES\",\"correctsRef\":\""
                        + first + "\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(json(post("/platform/extracts"), "admin", "{\"extractType\":\"POLICIES\",\"correctsRef\":\""
                        + first + "\",\"correctionReason\":\"Late policies loaded after the first run\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.correctsRef").value(first));
        mockMvc.perform(get("/platform/extracts").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.correctsRef == '" + first + "')].correctionReason")
                        .value(hasItem("Late policies loaded after the first run")));
        mockMvc.perform(json(post("/platform/extracts"), "admin", "{\"extractType\":\"POLICIES\",\"periodFrom\":\"2026-02-01\","
                        + "\"periodTo\":\"2026-01-01\"}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void actuarialResultsAreCheckedAndApprovedByASecondPerson() throws Exception {
        String extract = JsonPath.read(mockMvc.perform(json(post("/platform/extracts"), "admin",
                        "{\"extractType\":\"POLICIES\"}")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.ref");
        String lines = "\"lines\":[{\"product\":\"Term Life\",\"measure\":\"BEL\",\"amount\":125000.50},"
                + "{\"product\":\"Care Cash\",\"measure\":\"BEL\",\"amount\":74999.50}]";
        String base = "{\"extractRef\":\"" + extract + "\",\"resultType\":\"RESERVES\",\"valuationDate\":\"2026-10-31\","
                + "\"basis\":\"Prophet model v4.2, best-estimate basis 2026\"," + lines;
        mockMvc.perform(json(post("/platform/actuarial-results"), "admin", base + ",\"controlTotal\":199999}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("incomplete or altered")));
        mockMvc.perform(json(post("/platform/actuarial-results"), "admin",
                        "{\"extractRef\":\"EXT-99999\",\"resultType\":\"RESERVES\",\"valuationDate\":\"2026-10-31\","
                                + "\"basis\":\"Prophet model v4.2\",\"controlTotal\":1," + lines.replace("lines", "lines") + "}"))
                .andExpect(status().isNotFound());
        String ref = JsonPath.read(mockMvc.perform(json(post("/platform/actuarial-results"), "admin",
                        base + ",\"controlTotal\":200000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.lineCount").value(2))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        mockMvc.perform(json(post("/platform/actuarial-results"), "admin", base + ",\"controlTotal\":200000.00}"))
                .andExpect(status().isConflict());
        mockMvc.perform(json(post("/platform/actuarial-results/" + ref + "/decision"), "admin",
                        "{\"approve\":true,\"note\":\"Checked\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/platform/actuarial-results/" + ref + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Agrees to the valuation report\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.decidedBy").value("secadmin"));
        mockMvc.perform(json(post("/platform/actuarial-results/" + ref + "/decision"), "secadmin",
                        "{\"approve\":true,\"note\":\"Again\"}"))
                .andExpect(status().isConflict());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
