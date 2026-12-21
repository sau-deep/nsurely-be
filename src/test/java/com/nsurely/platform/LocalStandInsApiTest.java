package com.nsurely.platform;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-left")
@AutoConfigureMockMvc
class LocalStandInsApiTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void secretsObjectsScoresAndTheBookCopyRoundTrip() throws Exception {
        mockMvc.perform(get("/platform/decisions").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'D13')].resolution",
                        hasItem(containsString("posts those three amounts"))))
                .andExpect(jsonPath("$[?(@.code == 'D01')].resolution",
                        hasItem(containsString("Android and iOS"))));
        mockMvc.perform(get("/ops/sign-offs").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'NS-QA-001')].countersignedBy", hasItem("secadmin")));
        mockMvc.perform(post("/ops/sign-offs/NS-QA-001/countersign").with(signedIn("secadmin", "password")))
                .andExpect(status().isConflict());

        mockMvc.perform(post("/platform/secrets").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"payments-token\",\"value\":\"demo-token\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(true));
        mockMvc.perform(get("/platform/secrets/payments-token").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.value").value("demo-token"));
        mockMvc.perform(post("/platform/secrets/payments-token/rotate").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"value\":\"next-token\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyRotated").value(true));
        mockMvc.perform(get("/platform/secrets/payments-token").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.value").value("next-token"));

        mockMvc.perform(post("/platform/objects").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"key\":\"book.txt\",\"body\":\"PREMIUM\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/platform/objects/book.txt").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body").value("PREMIUM"));

        mockMvc.perform(post("/platform/risk-models/score").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"LAPSE\",\"subjectRef\":\"POL-00001\",\"signal\":20}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.band").value("HIGH"))
                .andExpect(jsonPath("$.demoModel").value(true));

        mockMvc.perform(post("/platform/migration/rehearse").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanced").value(true));
    }
}
