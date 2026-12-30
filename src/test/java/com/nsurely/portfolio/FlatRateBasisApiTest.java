package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** SCRUM-67: a quote without a rate version states its flat-rate basis and the plan revision on sale. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-flat-rate-basis")
@AutoConfigureMockMvc
class FlatRateBasisApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void aFlatQuoteNamesTheRevisionOnSaleAndNeverOneThatIsNot() throws Exception {
        String customer = customer("Neo Flat", "neo.flat");
        quote(customer, "Term Life", "Gold")
                .andExpect(jsonPath("$.premium").value(780))
                .andExpect(jsonPath("$.flatRate.reason").value(containsString("Gold plan is not priced from a rate table")))
                .andExpect(jsonPath("$.flatRate.planRevision").value(1));

        // A plan edit is the plan's next revision, and the quote follows it.
        mockMvc.perform(json(put("/portfolio/products/Term Life/tiers/Gold"), "admin", "{\"premium\":790}"))
                .andExpect(status().isOk());
        quote(customer, "Term Life", "Gold")
                .andExpect(jsonPath("$.premium").value(790))
                .andExpect(jsonPath("$.flatRate.planRevision").value(2))
                .andExpect(jsonPath("$.flatRate.revisionSource").value("PLAN_EDIT"))
                .andExpect(jsonPath("$.flatRate.configuration").isEmpty())
                .andExpect(jsonPath("$.flatRate.actuarialApprovalRecorded").value(false));

        // A scheduled release of the same terms is not on sale until it takes effect.
        String config = jdbc.queryForObject("select min(record_ref) from ins_product_config", String.class);
        String status = jdbc.queryForObject("select status from ins_product_config where record_ref = ?", String.class,
                config);
        revision(3, 790, "SCHEDULED_RELEASE", config);
        jdbc.update("update ins_product_config set status = 'Scheduled' where record_ref = ?", config);
        quote(customer, "Term Life", "Gold").andExpect(jsonPath("$.flatRate.planRevision").value(2));
        jdbc.update("update ins_product_config set status = 'Active' where record_ref = ?", config);
        quote(customer, "Term Life", "Gold")
                .andExpect(jsonPath("$.flatRate.planRevision").value(3))
                .andExpect(jsonPath("$.flatRate.configuration").value(config + " v1"));
        jdbc.update("update ins_product_config set status = ? where record_ref = ?", status, config);

        // Terms no revision recorded: the quote still prices, and names no revision rather than a wrong one.
        // The id is read first: MySQL refuses an update that selects from the table it changes.
        Long gold = jdbc.queryForObject("select id from ins_cover_tier where id = " + GOLD, Long.class);
        jdbc.update("update ins_cover_tier set premium = 795 where id = ?", gold);
        quote(customer, "Term Life", "Gold")
                .andExpect(jsonPath("$.premium").value(795))
                .andExpect(jsonPath("$.flatRate.reason").isNotEmpty())
                .andExpect(jsonPath("$.flatRate.planRevision").isEmpty());
    }

    @Test
    void aRatedQuoteHasNoFlatBasisAndTheShopDoesNotShowTheInsurersEvidence() throws Exception {
        String customer = customer("Thabo Shop", "thabo.shop");
        quote(customer, "Family Funeral", "Bronze")
                .andExpect(jsonPath("$.rated").value(true))
                .andExpect(jsonPath("$.flatRate").isEmpty());
        mockMvc.perform(post("/portfolio/shop/quote").with(signedIn("thabo.shop", "password1"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"product\":\"Term Life\",\"tier\":\"Silver\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(420))
                .andExpect(jsonPath("$.rated").value(false))
                .andExpect(jsonPath("$.flatRate").isEmpty());
    }

    private static final String GOLD = "(select t.id from ins_cover_tier t join ins_product p on p.id = t.product_id"
            + " where p.name = 'Term Life' and t.name = 'Gold')";

    private void revision(int number, int premium, String source, String config) {
        jdbc.update("insert into prod_plan_revision (tier_id, revision_no, product, plan_name, cover_amount, premium,"
                + " premium_frequency, source, config_ref, config_version, recorded_by, recorded_at) values (" + GOLD
                + ", ?, 'Term Life', 'Gold', 1000000, ?, 'Monthly', ?, ?, 1, 'test', current_timestamp)", number, premium,
                source, config);
    }

    private ResultActions quote(String customer, String product, String tier) throws Exception {
        return mockMvc.perform(json(post("/portfolio/quote"), "admin", "{\"customerRef\":\"" + customer
                + "\",\"product\":\"" + product + "\",\"tier\":\"" + tier + "\"}")).andExpect(status().isOk());
    }

    private String customer(String name, String username) throws Exception {
        String ref = JsonPath.read(mockMvc.perform(json(post("/portfolio/customers"), "admin", "{\"name\":\"" + name
                                + "\",\"email\":\"" + username + "@example.com\",\"phone\":\"+267 72 670 0"
                                + (10 + username.length()) + "\",\"username\":\"" + username
                                + "\",\"password\":\"password1\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(36)
                                + "\"}"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/customers/" + ref + "/kyc"), "admin", "{}")).andExpect(status().isOk());
        return ref;
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
