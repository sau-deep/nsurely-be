package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** NS-UX-001: a customer can save an application and send it later. A saved application is not cover. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-round-ten")
@AutoConfigureMockMvc
class RoundTenApiTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void aCustomerCanSaveAnApplicationAndSendItLater() throws Exception {
        String customer = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "password",
                        "{\"name\":\"Draft Client\",\"email\":\"draftclient@example.com\",\"phone\":\"+267 71 800 410\","
                                + "\"username\":\"draftclient\",\"password\":\"password1\",\"dateOfBirth\":\""
                                + LocalDate.now().minusYears(34) + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(post("/portfolio/customers/" + customer + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());

        String saved = "{\"product\":\"Term Life\",\"tier\":\"Silver\",\"occupation\":\"Teacher\","
                + "\"disclosures\":{\"TOBACCO\":\"NO\"}}";
        String first = mockMvc.perform(json(post("/portfolio/shop/applications/draft"), "draftclient", "password1", saved))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.policies").isEmpty())
                .andExpect(jsonPath("$.requests").isEmpty())
                .andExpect(jsonPath("$.drafts.length()").value(1))
                .andExpect(jsonPath("$.drafts[0].status").value("Draft"))
                .andExpect(jsonPath("$.drafts[0].cover").value(false))
                .andExpect(jsonPath("$.drafts[0].product").value("Term Life"))
                .andExpect(jsonPath("$.drafts[0].outstanding").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(first, "$.drafts[0].id");
        mockMvc.perform(json(post("/portfolio/shop/applications/draft"), "draftclient", "password1",
                        "{\"product\":\"Term Life\",\"tier\":\"Silver\",\"occupation\":\"Teacher\","
                                + "\"draftRef\":\"" + ref + "\",\"disclosures\":{\"TOBACCO\":\"NO\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.drafts.length()").value(1))
                .andExpect(jsonPath("$.drafts[0].id").value(ref));
        mockMvc.perform(json(post("/portfolio/shop/applications/draft"), "admin", "password", saved))
                .andExpect(status().isForbidden());

        mockMvc.perform(json(post("/portfolio/shop"), "draftclient", "password1",
                        "{\"product\":\"Term Life\",\"tier\":\"Silver\",\"occupation\":\"Teacher\",\"draftRef\":\"" + ref
                                + "\",\"declarationAccepted\":true,\"disclosures\":{\"TOBACCO\":\"NO\",\"TREATMENT\":\"NO\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.drafts").isEmpty())
                .andExpect(jsonPath("$.policies").isEmpty())
                .andExpect(jsonPath("$.requests[0].status").value("Pending Payment"));
        mockMvc.perform(get("/portfolio/shop").with(signedIn("draftclient", "password1")))
                .andExpect(jsonPath("$.drafts").isEmpty());
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String password,
            String body) {
        return request.with(signedIn(user, password)).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
