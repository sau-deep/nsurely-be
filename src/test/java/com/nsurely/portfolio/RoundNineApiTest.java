package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import com.nsurely.support.ModuleTestUsers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Round 9 of the pending work: statement manifests, refused settlement notices, agent evidence upload. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsurely-round-nine",
        "nsurely.documents.dir=target/test-documents/round9"
})
@AutoConfigureMockMvc
class RoundNineApiTest {

    private static final byte[] PDF = "%PDF-1.4\n% evidence\n".getBytes(StandardCharsets.US_ASCII);

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void users() {
        ModuleTestUsers.provision(jdbc);
    }

    /** §11-BATCH-CONTRACT: a statement manifest is checked before anything is staged, and an external id is kept once. */
    @Test
    void aStatementManifestIsCheckedAndAnExternalIdIsNotStagedTwice() throws Exception {
        String lines = "\"lines\":[{\"reference\":\"STM-1\",\"amount\":\"10.00\",\"currency\":\"BWP\"},"
                + "{\"reference\":\"STM-2\",\"amount\":\"5.50\",\"currency\":\"BWP\"}]";
        String bad = "{\"provider\":\"ManifestBank\",\"periodFrom\":\"2026-11-01\",\"periodTo\":\"2026-11-02\","
                + lines + ",\"manifest\":{\"schemaVersion\":\"statement-1\",\"source\":\"bank-file\","
                + "\"externalBatchId\":\"EXT-1\",\"recordCount\":1,\"currency\":\"BWP\",\"controlTotal\":\"15.50\"}}";
        mockMvc.perform(json(post("/collections/statements"), "finance", bad))
                .andExpect(status().isUnprocessableEntity());
        assertThat(jdbc.queryForObject("select count(*) from bil_statement where provider = 'ManifestBank'", Long.class))
                .isZero();
        String good = "{\"provider\":\"ManifestBank\",\"periodFrom\":\"2026-11-01\",\"periodTo\":\"2026-11-02\","
                + lines + ",\"manifest\":{\"schemaVersion\":\"statement-1\",\"source\":\"bank-file\","
                + "\"externalBatchId\":\"EXT-1\",\"recordCount\":2,\"currency\":\"BWP\",\"controlTotal\":\"15.50\"}}";
        String first = mockMvc.perform(json(post("/collections/statements"), "finance", good))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalBatchId").value("EXT-1"))
                .andExpect(jsonPath("$.checksum").isNotEmpty())
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.lines").value(2))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(first, "$.ref");
        mockMvc.perform(json(post("/collections/statements"), "finance", good))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ref").value(ref))
                .andExpect(jsonPath("$.duplicate").value(true));
        assertThat(jdbc.queryForObject("select count(*) from bil_statement where external_batch_id = 'EXT-1'", Long.class))
                .isEqualTo(1L);
    }

    /** IL05 workspace: a settlement the system cannot apply is kept as a notice, and a repeat is not stored again. */
    @Test
    void aRefusedSettlementNoticeIsKept() throws Exception {
        String file = "{\"fileReference\":\"FILE-NOTICE\",\"rows\":[{\"lenderLoanId\":\"NO-SUCH-LOAN\","
                + "\"settlementReference\":\"SET-NOTICE\",\"settlementDate\":\"" + LocalDate.now() + "\"}]}";
        mockMvc.perform(json(post("/credit/lenders/LND-0001/settlements"), "credit", file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unknown").value(1));
        mockMvc.perform(json(post("/credit/lenders/LND-0001/settlements"), "credit", file)).andExpect(status().isOk());
        mockMvc.perform(get("/credit/settlement-notices").with(signedIn("credit", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.lenderLoanId == 'NO-SUCH-LOAN')].outcome").value("UNKNOWN"))
                .andExpect(jsonPath("$[?(@.lenderLoanId == 'NO-SUCH-LOAN')].settlementReference").value("SET-NOTICE"))
                .andExpect(jsonPath("$[?(@.lenderLoanId == 'NO-SUCH-LOAN')]").value(org.hamcrest.Matchers.hasSize(1)));
    }

    /** §04-AGENT-BROKER: an agent uploads evidence for their own application; it waits in quarantine. */
    @Test
    void anAgentUploadsEvidenceForAnApplicationInTheirBook() throws Exception {
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin",
                        "{\"name\":\"Agent Client\",\"email\":\"agentclient@example.com\",\"phone\":\"+267 71 800 321\","
                                + "\"dateOfBirth\":\"" + LocalDate.now().minusYears(36) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        String app = JsonPath.read(mockMvc.perform(json(post("/portfolio/applications"), "admin",
                        "{\"customerRef\":\"" + customer + "\",\"product\":\"Term Life\",\"tier\":\"Bronze\","
                                + "\"declarationAccepted\":true,\"disclosures\":{\"TOBACCO\":\"NO\",\"TREATMENT\":\"YES\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Under review"))
                .andReturn().getResponse().getContentAsString(), "$.id");
        String scope = JsonPath.read(mockMvc.perform(get("/ops/portal").with(signedIn("agent", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.scopeRef");
        jdbc.update("update ins_application set intermediary_code = ? where record_ref = ?", scope, app);
        String detail = mockMvc.perform(get("/underwriting/applications/" + app).with(signedIn("underwriter", "password")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        Integer evidence = JsonPath.read(detail, "$.evidence[0].id");
        mockMvc.perform(multipart("/ops/portal/applications/" + app + "/evidence")
                        .file(new MockMultipartFile("file", "report.pdf", "application/pdf", PDF))
                        .param("evidenceId", String.valueOf(evidence))
                        .with(signedIn("employer", "password")))
                .andExpect(status().isNotFound());
        String held = mockMvc.perform(multipart("/ops/portal/applications/" + app + "/evidence")
                        .file(new MockMultipartFile("file", "report.pdf", "application/pdf", PDF))
                        .param("evidenceId", String.valueOf(evidence))
                        .with(signedIn("agent", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.applicationRef").value(app))
                .andReturn().getResponse().getContentAsString();
        int upload = JsonPath.read(held, "$.id");
        mockMvc.perform(get("/portfolio/document-quarantine").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.id == " + upload + ")].ownerKind").value("APPLICATION"));
        // Still outstanding until a reviewer who did not upload it releases the file.
        mockMvc.perform(get("/underwriting/applications/" + app).with(signedIn("underwriter", "password")))
                .andExpect(jsonPath("$.evidence[0].status").value("REQUESTED"));
        mockMvc.perform(json(post("/portfolio/document-quarantine/" + upload + "/release"), "admin",
                        "{\"note\":\"Report read and accepted\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/underwriting/applications/" + app).with(signedIn("underwriter", "password")))
                .andExpect(jsonPath("$.evidence[0].status").value("RECEIVED"));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
