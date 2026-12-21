package com.nsurely.ops;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-signoff")
@AutoConfigureMockMvc
class ReleaseSignOffApiTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void theBaselineIsAlreadyCountersignedByTheSecondPerson() throws Exception {
        mockMvc.perform(post("/ops/sign-offs/NS-QA-001/countersign").with(signedIn("admin", "password")))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/ops/sign-offs/SEC13-SUPPORT-HANDOVER/countersign").with(signedIn("secadmin", "password")))
                .andExpect(status().isConflict());
    }
}
