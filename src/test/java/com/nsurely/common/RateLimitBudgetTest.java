package com.nsurely.common;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/** NS-NFR-010: a caller over its per-minute budget gets 429 with Retry-After; the health probe is never limited. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-rate-budget",
        "nsurely.rate-limit.requests-per-minute=5", "nsurely.rate-limit.writes-per-minute=2"})
@AutoConfigureMockMvc
class RateLimitBudgetTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void aCallerOverItsBudgetIsThrottledWhileHealthStaysOpen() throws Exception {
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/reference/relationships").with(signedIn("admin", "password")))
                    .andExpect(status().is2xxSuccessful());
        }
        mockMvc.perform(get("/reference/relationships").with(signedIn("admin", "password")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        for (int i = 0; i < 10; i++) {
            mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        }
    }
}
