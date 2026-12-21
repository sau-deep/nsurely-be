package com.nsurely.deployment;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/** NS-REL-001: one signed manifest of code, database and configuration; the same state signs the same. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-release-manifest",
        "nsurely.release.rollback-to=0.0.1-previous"})
@AutoConfigureMockMvc
class ReleaseManifestApiTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void theManifestCoversCodeDatabaseAndConfigurationAndIsSigned() throws Exception {
        String first = mockMvc.perform(get("/admin/release-manifest").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.database.changesetsApplied").isNumber())
                .andExpect(jsonPath("$.database.lastChangeset").isNotEmpty())
                .andExpect(jsonPath("$.configuration.insurer").value("test-insurer"))
                .andExpect(jsonPath("$.configuration.productVersions").isArray())
                .andExpect(jsonPath("$.rollbackTo").value("0.0.1-previous"))
                .andExpect(jsonPath("$.signature").value(startsWith("HMAC-SHA256:")))
                .andReturn().getResponse().getContentAsString();
        String second = mockMvc.perform(get("/admin/release-manifest").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString();
        assertThat((String) JsonPath.read(second, "$.signature")).isEqualTo(JsonPath.read(first, "$.signature"));
        mockMvc.perform(get("/admin/release-manifest").with(signedIn("assessor", "password")))
                .andExpect(status().isForbidden());
    }
}
