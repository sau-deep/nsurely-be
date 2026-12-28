package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.rating.RateTableService;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * UAT 2026-12-15: Bike Insurance was released onto Whole of Life – GOLD at a flat BWP 420, but the plan stayed priced
 * from its old rate table RT-00206 ("from BWP 969" in the catalogue), because a release changed the plan's cover and
 * premium and left its rate table active. A release now prices the plan as released: from the table it names, or flat.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsurely-flat-release;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "nsurely.product.release-signoffs=true"})
@AutoConfigureMockMvc
class FlatReleaseRateTableApiTest {

    private static final String RULES = """
            {"ageBasis":"LAST_BIRTHDAY","cessationAge":70,"lapseAfterMissedPremiums":2,"coolingOffDays":30,
             "refundOnCancellation":"FULL_WITHIN_COOLING_OFF","maxBeneficiaries":3}""";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RateTableService rates;

    @Autowired
    private EntityManager em;

    @Test
    void aFlatReleaseOfARatePricedPlanTakesItOffItsOldRates() throws Exception {
        // Family Funeral Silver is sold from RT-00002 before the release.
        assertThat(active("RT-00002")).isTrue();
        mockMvc.perform(get("/portfolio/products").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.name == 'Family Funeral')].tiers[?(@.name == 'Silver')].rateTable")
                        .value(Matchers.contains("RT-00002")));

        // Released at a flat BWP 33 for the cover its rates were priced for.
        String ref = create("{\"name\":\"Silver Flat\",\"code\":\"SF-01\",\"status\":\"Draft\",\"premium\":33,"
                + "\"cover\":50000,\"benefits\":[\"Funeral benefit\"],\"channels\":[\"Customer portal\"],"
                + "\"catalogueProduct\":\"Family Funeral\",\"plan\":\"Silver\",\"rateTableRef\":\"\",\"rules\":" + RULES + "}");
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        long golden = golden(ref, LocalDate.now().minusYears(32).minusDays(10), "33.00");
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/golden-cases/" + golden + "/approve")
                .with(signedIn("actuary", "password"))).andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/product-configs/" + ref + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.planChange.active.rateTable").value("RT-00002"))
                .andExpect(jsonPath("$.planChange.changes").value(Matchers.hasItem(
                        Matchers.containsString("RT-00002 → flat premium"))));
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/impact-review"), "admin",
                        "{\"note\":\"Silver moves from RT-00002 to a flat BWP 33; issued policies keep their rates\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{\"note\":\"Checked\"}"))
                .andExpect(status().isOk());
        for (String[] s : new String[][] {{"finance.signoff", "FINANCE"}, {"legal.signoff", "LEGAL"},
                {"commercial.signoff", "COMMERCIAL"}}) {
            mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/signoffs"), s[0],
                    "{\"function\":\"" + s[1] + "\",\"note\":\"Reviewed\"}")).andExpect(status().isOk());
        }
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));

        // RT-00002 no longer prices Silver: the catalogue and new business use the released flat premium.
        assertThat(active("RT-00002")).isFalse();
        assertThat(active("RT-00001")).isTrue();
        mockMvc.perform(get("/portfolio/products").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$[?(@.name == 'Family Funeral')].tiers[?(@.name == 'Silver')].rateTable")
                        .value(Matchers.contains("")))
                .andExpect(jsonPath("$[?(@.name == 'Family Funeral')].tiers[?(@.name == 'Silver')].premium")
                        .value(Matchers.contains(33)));
        mockMvc.perform(json(post("/portfolio/applications"), "admin", """
                        {"declarationAccepted":true,"disclosures":{"TOBACCO":"NO","TREATMENT":"NO"},
                         "name":"Naledi Kgosi","product":"Family Funeral","tier":"Silver"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.premium").value(33.0))
                .andExpect(jsonPath("$.rateTableVersion").value(Matchers.anyOf(Matchers.nullValue(),
                        Matchers.emptyString())));

        // A later release that names the plan's own table prices it from those rates again; another plan's is refused.
        CoverTier silver = tier("Silver");
        rates.pricePlanFrom(silver, "RT-00002");
        assertThat(active("RT-00002")).isTrue();
        assertThatThrownBy(() -> rates.pricePlanFrom(silver, "RT-00001"))
                .hasMessageContaining("not a rate table of Family Funeral – Silver");
        assertThat(active("RT-00002")).isTrue();
    }

    private boolean active(String rateTable) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select active from ins_rate_table where record_ref = ?",
                Boolean.class, rateTable));
    }

    private CoverTier tier(String plan) {
        Long id = jdbc.queryForObject("select t.id from ins_cover_tier t join ins_product p on p.id = t.product_id"
                + " where p.name = 'Family Funeral' and t.name = ?", Long.class, plan);
        return em.find(CoverTier.class, id);
    }

    private String create(String body) throws Exception {
        String created = mockMvc.perform(json(post("/portfolio/product-configs"), "configurator", body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(created, "$.id");
    }

    private long golden(String ref, LocalDate dob, String expected) throws Exception {
        String body = mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/golden-cases"), "configurator",
                        "{\"label\":\"Born " + dob + "\",\"dateOfBirth\":\"" + dob + "\",\"expectedPremium\":\""
                                + expected + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
