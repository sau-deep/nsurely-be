package com.nsurely.group;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
 * NS-GL02-002: a category amendment is validated against the product and held until a different person approves
 * it; the terms change only on approval, and a rejection leaves them as they were.
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-category-approval",
        "nsurely.group.category-amendment-approval=true"})
@AutoConfigureMockMvc
class CategoryAmendmentApprovalTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void anAmendmentAppliesOnlyWhenSomeoneElseApprovesIt() throws Exception {
        String scheme = JsonPath.read(mockMvc.perform(json(post("/group/schemes"), "admin", "{\"name\":\"Approval Works "
                        + System.nanoTime() + "\",\"sector\":\"Retail\",\"inceptionDate\":\"2026-01-01\","
                        + "\"renewalDate\":\"2027-01-01\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.scheme.ref");
        mockMvc.perform(json(post("/group/schemes/" + scheme + "/categories"), "admin", category(2)))
                .andExpect(status().isOk());

        // Above the product maximum: refused before it is even held for approval (AT-GL02-01).
        mockMvc.perform(json(put("/group/schemes/" + scheme + "/categories/STAFF"), "admin", category(11)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("above the product maximum of 10")));

        mockMvc.perform(json(put("/group/schemes/" + scheme + "/categories/STAFF"), "admin", category(3)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.salaryMultiple").value(2.0));
        mockMvc.perform(json(put("/group/schemes/" + scheme + "/categories/STAFF"), "admin", category(4)))
                .andExpect(status().isConflict());
        String list = mockMvc.perform(get("/group/schemes/" + scheme + "/category-amendments")
                        .with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[0].status").value("PENDING"))
                .andExpect(jsonPath("$[0].requestedBy").value("admin"))
                .andReturn().getResponse().getContentAsString();
        int id = JsonPath.read(list, "$[0].id");
        String base = "/group/schemes/" + scheme + "/category-amendments/" + id;
        mockMvc.perform(json(post(base + "/approve"), "admin", "{\"note\":\"Looks right\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post(base + "/approve"), "secadmin", "{\"note\":\"Agreed with the sponsor in writing\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.decidedBy").value("secadmin"));
        mockMvc.perform(get("/group/schemes/" + scheme).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.categories[?(@.code == 'STAFF')].salaryMultiple")
                        .value(org.hamcrest.Matchers.hasItem(3.0)));
        mockMvc.perform(json(post(base + "/reject"), "secadmin", "{\"note\":\"Too late\"}"))
                .andExpect(status().isConflict());
    }

    private static String category(int multiple) {
        return "{\"code\":\"STAFF\",\"name\":\"Staff\",\"benefitBasis\":\"SALARY_MULTIPLE\",\"salaryMultiple\":" + multiple
                + ",\"freeCoverLimit\":500000,\"ratePerMille\":1,\"minEntryAge\":18,\"maxEntryAge\":64,"
                + "\"reason\":\"Sponsor asked for a higher multiple\"}";
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
