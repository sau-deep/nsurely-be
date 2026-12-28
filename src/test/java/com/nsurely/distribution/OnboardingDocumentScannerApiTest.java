package com.nsurely.distribution;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** SCRUM-79 with a scanner configured: its verdict decides an onboarding document at once. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-onboarding-scanner",
        "nsurely.documents.dir=target/test-documents/onboarding-scanner", "nsurely.documents.scanner=MOCK"})
@AutoConfigureMockMvc
class OnboardingDocumentScannerApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void aCleanFileIsCurrentAtOnceAndAFileWithActiveContentIsRejected() throws Exception {
        upload("Licence", "%PDF-1.4\n% licence\n").andExpect(status().isOk())
                .andExpect(jsonPath("$.documents[0].usableForApproval").value(true))
                .andExpect(jsonPath("$.documents[0].versions[0].status").value("CURRENT"))
                .andExpect(jsonPath("$.documents[0].versions[0].scanStatus").value("CLEAN"));
        upload("Signed agreement", "%PDF-1.4\n<< /S /JavaScript >>\n").andExpect(status().isOk())
                .andExpect(jsonPath("$.documents[1].documentType").value("Signed agreement"))
                .andExpect(jsonPath("$.documents[1].usableForApproval").value(false))
                .andExpect(jsonPath("$.documents[1].versions[0].status").value("REJECTED"))
                .andExpect(jsonPath("$.documents[1].versions[0].decisionNote").value(containsString("active content")));
    }

    private ResultActions upload(String type, String content) throws Exception {
        return mockMvc.perform(multipart("/distribution/intermediaries/INT-00001/documents")
                .file(new MockMultipartFile("file", "file.pdf", null, content.getBytes(StandardCharsets.US_ASCII)))
                .param("documentType", type).param("issuer", "Regulator").param("reference", "LIC-1234567")
                .param("issueDate", LocalDate.now().minusDays(1).toString())
                .param("expiryDate", LocalDate.now().plusYears(1).toString())
                .with(signedIn("admin", "password")));
    }
}
