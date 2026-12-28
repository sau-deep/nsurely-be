package com.nsurely.rating;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.LocalDate;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * D02 / NS-SH03-001: a product with an approved rating basis is priced on the age-band rate times the main insured's
 * gender, tobacco and occupation-class multipliers; a missing factor is refused, never assumed; the quote replays
 * from the stored rating details; and an application whose answers contradict them is referred.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-rating-factors")
@AutoConfigureMockMvc
class RatingFactorsApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void ratingBasis() {
        if (jdbc.queryForObject("select count(*) from ins_rating_basis where version_label = 'RB-TEST.1'", Integer.class) > 0) {
            return;
        }
        LocalDate today = LocalDate.now();
        Long product = jdbc.queryForObject("select id from ins_product where name = 'Term Life'", Long.class);
        ratePlan(product, today, "Silver", "RT-09001", 500000, 300);
        jdbc.update("insert into ins_rating_basis (product, version_label, age_basis, effective_from, status, note,"
                + " created_by, approved_by, approved_at) values ('Term Life', 'RB-TEST.1', 'NEAREST_BIRTHDAY', ?,"
                + " 'APPROVED', 'Standard life: male, non-smoker, class 1', 'actuary', 'configurator', CURRENT_TIMESTAMP)",
                today);
        Long basis = jdbc.queryForObject("select id from ins_rating_basis where version_label = 'RB-TEST.1'", Long.class);
        Object[][] factors = {
            {"GENDER", "MALE", "Male", "1.0000"}, {"GENDER", "FEMALE", "Female", "0.8500"},
            {"SMOKER", "NON_SMOKER", "Non-smoker", "1.0000"}, {"SMOKER", "SMOKER", "Smoker", "1.7500"},
            {"OCCUPATION_CLASS", "1", "Occupation class 1", "1.0000"},
            {"OCCUPATION_CLASS", "2", "Occupation class 2", "1.1000"}};
        int order = 0;
        for (Object[] f : factors) {
            jdbc.update("insert into ins_rating_factor (basis_id, factor, factor_value, label, multiplier, display_order)"
                    + " values (?, ?, ?, ?, ?, ?)", basis, f[0], f[1], f[2], new java.math.BigDecimal((String) f[3]), ++order);
        }
        jdbc.update("insert into ins_occupation_class (occupation, occupation_class, description, active)"
                + " values ('Electrician', 2, 'Skilled trade', true)");
        jdbc.update("insert into ins_occupation_class (occupation, occupation_class, description, active)"
                + " values ('Accountant', 1, 'Office based', true)");
    }

    private void ratePlan(Long product, LocalDate today, String plan, String ref, int cover, int premium) {
        Long tier = jdbc.queryForObject("select t.id from ins_cover_tier t where t.product_id = ? and t.name = ?",
                Long.class, product, plan);
        Long self = jdbc.queryForObject("select id from relationship_type where is_self_relationship = true", Long.class);
        jdbc.update("insert into ins_rate_table (record_ref, product_id, tier_id, active) values (?, ?, ?, true)",
                ref, product, tier);
        Long table = jdbc.queryForObject("select id from ins_rate_table where record_ref = ?", Long.class, ref);
        jdbc.update("insert into ins_rate_table_version (rate_table_id, version_no, valid_from, source, created_by, status,"
                + " effective_from) values (?, 1, ?, 'SEED', 'actuary', 'PUBLISHED', ?)", table, today, today);
        Long version = jdbc.queryForObject("select id from ins_rate_table_version where rate_table_id = ?", Long.class, table);
        jdbc.update("insert into ins_rate_table_item (version_id, relationship_type_id, age_from, age_to, cover_amount,"
                + " monthly_premium, display_order) values (?, ?, 18, 39, ?, ?, 1)", version, self, cover, premium);
        jdbc.update("insert into ins_rate_table_item (version_id, relationship_type_id, age_from, age_to, cover_amount,"
                + " monthly_premium, display_order) values (?, ?, 40, 65, ?, ?, 2)", version, self, cover, premium * 2);
    }

    @Test
    void factorsMultiplyTheBandRateAndAMissingFactorIsRefused() throws Exception {
        String customer = customer("Boitumelo Factor", 32);
        String quote = "{\"customerRef\":\"" + customer + "\",\"product\":\"Term Life\",\"tier\":\"Silver\"}";

        // No rating details yet: refused with what to record, never priced as a standard life.
        mockMvc.perform(json(post("/portfolio/quote"), quote))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("gender, tobacco use, occupation")));

        mockMvc.perform(json(put("/rating/profiles/" + customer), "{\"gender\":\"male\",\"occupation\":\"Pilot\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("occupation"));
        mockMvc.perform(json(put("/rating/profiles/" + customer),
                        "{\"gender\":\"FEMALE\",\"tobaccoUser\":true,\"occupation\":\"electrician\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.occupation").value("Electrician"))
                .andExpect(jsonPath("$.occupationClass").value(2));

        // 300.00 x 0.85 (female) x 1.75 (smoker) x 1.10 (class 2) = 490.875 -> 490.88
        mockMvc.perform(json(post("/portfolio/quote"), quote))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(490.88))
                .andExpect(jsonPath("$.ratingBasis").value("RB-TEST.1"))
                .andExpect(jsonPath("$.ageBasis").value("AGE_NEAREST_BIRTHDAY"))
                .andExpect(jsonPath("$.rating").value(Matchers.containsString("Smoker ×1.75")));

        String saved = mockMvc.perform(json(post("/portfolio/quotes"), quote))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(490.88))
                .andExpect(jsonPath("$.trace.ratingBasis").value("RB-TEST.1"))
                .andExpect(jsonPath("$.trace.lines[0].bandPremium").value("300.00"))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(saved, "$.ref");

        // The stored rating details reproduce the price even after the customer's record changes.
        mockMvc.perform(json(put("/rating/profiles/" + customer),
                        "{\"gender\":\"MALE\",\"tobaccoUser\":false,\"occupation\":\"Accountant\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/quotes/" + ref + "/replay").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.reproduced").value(true))
                .andExpect(jsonPath("$.replayed").value(490.88));
        // A re-quote prices the record as it is now: male, non-smoker, class 1 = the band rate.
        mockMvc.perform(post("/portfolio/quotes/" + ref + "/requote").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(300.00))
                .andExpect(jsonPath("$.differences").value(Matchers.containsString("rating")));
    }

    @Test
    void anApplicationThatContradictsTheRatedDetailsIsReferred() throws Exception {
        String customer = customer("Kabelo Mismatch", 45);
        mockMvc.perform(json(put("/rating/profiles/" + customer),
                        "{\"gender\":\"MALE\",\"tobaccoUser\":false,\"occupation\":\"Accountant\"}"))
                .andExpect(status().isOk());
        String application = mockMvc.perform(json(post("/portfolio/applications"), "{\"declarationAccepted\":true,"
                        + "\"disclosures\":{\"TOBACCO\":\"YES\",\"TREATMENT\":\"NO\"},\"occupation\":\"Electrician\","
                        + "\"customerRef\":\"" + customer + "\",\"product\":\"Term Life\",\"tier\":\"Silver\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(600.00))
                .andReturn().getResponse().getContentAsString();
        String app = JsonPath.read(application, "$.id");
        mockMvc.perform(get("/underwriting/applications/" + app).with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.underwritingCase.referralReasons[*]").value(Matchers.hasItem(
                        Matchers.containsString("priced for a non-smoker"))))
                .andExpect(jsonPath("$.underwritingCase.referralReasons[*]").value(Matchers.hasItem(
                        Matchers.containsString("is class 2"))));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void coverUpgradeUsesTheMainInsuredProfileAndStillRequiresRatedFactors() throws Exception {
        Long product = jdbc.queryForObject("select id from ins_product where name = 'Term Life'", Long.class);
        ratePlan(product, LocalDate.now(), "Bronze", "RT-09002", 250000, 150);
        String customer = customer("Rated Upgrade", 33);
        mockMvc.perform(json(put("/rating/profiles/" + customer),
                        "{\"gender\":\"FEMALE\",\"tobaccoUser\":true,\"occupation\":\"Electrician\"}"))
                .andExpect(status().isOk());
        String policy = JsonPath.read(mockMvc.perform(json(post("/portfolio/policies"),
                        "{\"customerRef\":\"" + customer + "\",\"product\":\"Term Life\",\"tier\":\"Bronze\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
        mockMvc.perform(json(post("/portfolio/policies/" + policy + "/payments"),
                        com.nsurely.testsupport.Payments.staff(mockMvc, policy, "admin", "Bank EFT"))
                        .header(com.nsurely.testsupport.Payments.KEY, com.nsurely.testsupport.Payments.key()))
                .andExpect(status().isOk());
        jdbc.update("delete from ins_rating_profile where customer_ref = ?", customer);
        String preview = "/servicing/policies/" + policy + "/endorsements/preview";
        String change = "{\"type\":\"SUM_ASSURED\",\"tier\":\"Silver\",\"reason\":\"Upgrade cover\"}";
        mockMvc.perform(json(post(preview), change))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("gender, tobacco use, occupation")));
        mockMvc.perform(json(put("/rating/profiles/" + customer),
                        "{\"gender\":\"FEMALE\",\"tobaccoUser\":true,\"occupation\":\"Electrician\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post(preview), change))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newPremium").value(490.88))
                .andExpect(jsonPath("$.newSumAssured").value(500000));
    }

    private String customer(String name, int age) throws Exception {
        String body = mockMvc.perform(json(post("/portfolio/customers"), "{\"name\":\"" + name + "\",\"email\":\""
                        + name.replace(" ", "").toLowerCase() + "@mail.co.bw\",\"phone\":\"+267 71 700 0" + age
                        + "\",\"dateOfBirth\":\"" + LocalDate.now().minusYears(age) + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(body, "$.id");
        mockMvc.perform(post("/portfolio/customers/" + ref + "/kyc").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        return ref;
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.with(signedIn("admin", "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
