package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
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

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-shop")
@AutoConfigureMockMvc
class CustomerPortalApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void customerLoginsReachOnlyTheCustomerPortal() throws Exception {
        mockMvc.perform(get("/me").with(signedIn("customer", "password"))).andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/shop").with(signedIn("customer", "password"))).andExpect(status().isOk());

        for (String staffPath : new String[] {"/portfolio/policies", "/portfolio/customers", "/portfolio/applications",
                "/portfolio/products", "/admin/rate-tables"}) {
            mockMvc.perform(get(staffPath).with(signedIn("customer", "password")))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value("Customer accounts can only use the customer portal."));
            mockMvc.perform(get(staffPath).with(signedIn("admin", "password"))).andExpect(status().isOk());
        }
        mockMvc.perform(get("/portfolio/policies")).andExpect(status().isUnauthorized());
    }

    @Test
    void customerBuysAPolicyAfterKycSuccess() throws Exception {
        mockMvc.perform(get("/me").with(signedIn("customer", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerPortal").value(true))
                .andExpect(jsonPath("$.canReviewKyc").value(false))
                .andExpect(jsonPath("$.roles[0]").value("Policyholder / End User"));

        mockMvc.perform(get("/me").with(signedIn("onboarding", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerPortal").value(false))
                .andExpect(jsonPath("$.canReviewKyc").value(true))
                .andExpect(jsonPath("$.roles[0]").value("Onboarding Specialist"));

        mockMvc.perform(post("/portfolio/shop")
                        .with(signedIn("customer", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"product\":\"Term Life\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("KYC must be successful before you can buy a policy."));

        // Onboarding reviews customers; adding a policy needs CREATE_POLICY, which it does not hold.
        mockMvc.perform(post("/portfolio/policies")
                        .with(signedIn("onboarding", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Neo Modise\",\"product\":\"Term Life\",\"amount\":500000,\"premium\":420}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/portfolio/policies")
                        .with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Neo Modise\",\"product\":\"Term Life\",\"amount\":500000,\"premium\":420}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("Mark KYC successful before adding a policy."));

        mockMvc.perform(post("/portfolio/customers")
                        .with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Dineo Motsumi","email":"dineo@example.com","phone":"+267 71 111 222","username":"dineo","password":"password1"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loginUsername").value("dineo"))
                .andExpect(jsonPath("$.kycStatus").value("PENDING"));

        mockMvc.perform(get("/me").with(signedIn("dineo", "password1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerPortal").value(true));

        mockMvc.perform(post("/portfolio/customers/CUS-1006/kyc").with(signedIn("customer", "password")))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/portfolio/customers/CUS-1006/kyc").with(signedIn("onboarding", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kycStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.status").value("Verified"));

        mockMvc.perform(post("/portfolio/shop")
                        .with(signedIn("customer", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"product\":\"Care Cash\"}"))
                // NS-IL01-001: a product with plans is priced from the chosen plan, never from its display text.
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("Choose a plan for Care Cash."));
        mockMvc.perform(post("/portfolio/shop")
                        .with(signedIn("customer", "password"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"product\":\"Care Cash\",\"tier\":\"Silver\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customer.kycStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.policies[?(@.product == 'Care Cash')]").isEmpty())
                .andExpect(jsonPath("$.requests[?(@.product == 'Care Cash')].status").value("Pending Payment"));
    }
}
