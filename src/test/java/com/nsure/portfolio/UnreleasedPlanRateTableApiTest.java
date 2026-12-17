package com.nsure.portfolio;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsure.common.BusinessTime;
import com.nsure.rating.RateTableService;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SCRUM-48 (QA follow-up to NS-09, reproduced on FE 054063a / BE 64163bc): a maker submitted CFG-004 for a new
 * individual product and plan. The checker rightly rejected RT-00001 (Family Funeral – Bronze), and there was no way
 * to create a table for the new plan: a product and plan exist only once a configuration releases them, and a table
 * could only be created for a plan that exists.
 *
 * <p>A maker now creates the table for the unreleased plan, a separate checker approves it, the release's rates check
 * passes with it, and the release binds it to the plan it puts on sale. Another plan's table still fails.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nsure-unreleased-plan-rates;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "nsure.product.release-signoffs=true"})
@AutoConfigureMockMvc
class UnreleasedPlanRateTableApiTest {

    private static final String RULES = """
            {"ageBasis":"LAST_BIRTHDAY","cessationAge":70,"lapseAfterMissedPremiums":2,"coolingOffDays":30,
             "refundOnCancellation":"FULL_WITHIN_COOLING_OFF","maxBeneficiaries":3}""";

    private static final LocalDate TODAY = BusinessTime.today();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private EntityManager em;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private RateTableService rates;

    @Test
    void aMakerRatePricesANewIndividualProductBeforeItsFirstRelease() throws Exception {
        String product = "QA Individual Shield";
        String plan = "Classic";
        // The new product and its plan are not in the catalogue: only the draft configuration names them.
        String cfg = create(config(product, "QA-IS1", plan, ""));
        assertThat(count("select count(*) from ins_product where name = ?", product)).isZero();

        // Another plan's table still fails (the CFG-004 reproduction).
        mockMvc.perform(json(put("/portfolio/product-configs/" + cfg), "configurator",
                        config(product, "QA-IS1", plan, "RT-00001")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("rateTableRef"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("is for Family Funeral – Bronze")))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("create one for it under Rate tables")));

        // The maker creates the first table for the draft plan. Its life types come from the configuration: the main
        // insured, at the configuration's entry ages 18–65.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", table(product, plan, 500000,
                        row("Spouse", 18, 65, 250000, "30"))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("'Spouse' is not in the Life Assured"
                        + " Rules of plan 'Classic'")));
        String body = mockMvc.perform(json(post("/admin/rate-tables"), "configurator", table(product, plan, 500000,
                        row("Main Insured", 18, 40, 500000, "42.50") + "," + row("Main Insured", 41, 65, 500000, "96.25"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value(product + " – " + plan))
                .andExpect(jsonPath("$.unreleasedConfiguration").value(cfg))
                .andExpect(jsonPath("$.planCover").value(500000))
                .andExpect(jsonPath("$.rules[0].lifeType").value("Main Insured"))
                .andExpect(jsonPath("$.rules[0].minAge").value(18))
                .andExpect(jsonPath("$.rules[0].maxAge").value(65))
                .andExpect(jsonPath("$.versions[0].status").value("DRAFT"))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(body, "$.ref");
        // One table per plan, released or not.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", table(product, plan, 500000,
                        row("Main Insured", 18, 65, 500000, "50"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("already has rate table " + ref)));
        mockMvc.perform(get("/admin/rate-tables").with(signedIn("configurator", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.ref == '" + ref + "')].unreleasedConfiguration").value(Matchers.contains(cfg)))
                .andExpect(jsonPath("$[?(@.ref == '" + ref + "')].latestStatus").value(Matchers.contains("DRAFT")));

        // Submitted to a separate checker: the maker cannot approve it; the actuary can.
        mockMvc.perform(post("/admin/rate-tables/" + ref + "/versions/1/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        mockMvc.perform(json(post("/admin/rate-tables/" + ref + "/versions/1/approve"), "configurator", "{}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(json(post("/admin/rate-tables/" + ref + "/versions/1/approve"), "actuary", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].status").value("PUBLISHED"))
                .andExpect(jsonPath("$.versions[0].reRate").value(false));
        // Published, but nothing is on sale yet: the catalogue still has no such product, and still lists.
        assertThat(count("select count(*) from ins_product where name = ?", product)).isZero();
        mockMvc.perform(get("/portfolio/products").with(signedIn("admin", "password"))).andExpect(status().isOk());

        // The configuration may now name its plan's table; the rates check passes with it.
        mockMvc.perform(get("/portfolio/product-rate-tables").param("product", product).param("plan", plan)
                        .with(signedIn("configurator", "password")))
                .andExpect(jsonPath("$[*].ref").value(Matchers.contains(ref)))
                .andExpect(jsonPath("$[0].unreleasedConfiguration").value(cfg))
                .andExpect(jsonPath("$[0].version").value(ref + "-v1"));
        mockMvc.perform(json(put("/portfolio/product-configs/" + cfg), "configurator", config(product, "QA-IS1", plan, ref)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/portfolio/product-configs/" + cfg + "/checklist").with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.items[?(@.key == 'rates')].ok").value(Matchers.contains(true)))
                .andExpect(jsonPath("$.items[?(@.key == 'rates')].detail")
                        .value(Matchers.contains(Matchers.containsString("Rate table " + ref + " version"))));

        // Golden cases are priced from the table before the plan exists; the release goes through.
        submitWithGolden(cfg, TODAY.minusYears(30).minusDays(10), "42.50");
        approve(cfg);
        signOffAll(cfg);
        mockMvc.perform(post("/portfolio/product-configs/" + cfg + "/activate").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Active"));

        // The release bound the table to the plan it put on sale: quotes are priced from its rates.
        mockMvc.perform(get("/admin/rate-tables/" + ref).with(signedIn("configurator", "password")))
                .andExpect(jsonPath("$.unreleasedConfiguration").doesNotExist())
                .andExpect(jsonPath("$.product").value(product))
                .andExpect(jsonPath("$.plan").value(plan));
        assertThat(price(product, plan, 30)).isEqualByComparingTo("42.50");
        assertThat(price(product, plan, 50)).isEqualByComparingTo("96.25");
        // Changing its rates now goes through a new version of the same table.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", table(product, plan, 500000,
                        row("Main Insured", 18, 65, 500000, "50"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("already has rate table " + ref)));
    }

    @Test
    void anUnreleasedPlansTableBelongsToItsOwnConfigurationOnly() throws Exception {
        String product = "QA Solo Cover";
        String first = create(config(product, "QA-SC1", "Basic", ""));
        String ref = JsonPath.read(mockMvc.perform(json(post("/admin/rate-tables"), "configurator",
                                table(product, "Basic", 500000, row("Main Insured", 18, 65, 500000, "40"))))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.unreleasedConfiguration").value(first))
                        .andReturn().getResponse().getContentAsString(), "$.ref");

        // A second draft of the same new product and plan cannot borrow the first one's table.
        String second = create(config(product, "QA-SC2", "Basic", ""));
        mockMvc.perform(json(put("/portfolio/product-configs/" + second), "configurator",
                        config(product, "QA-SC2", "Basic", ref)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("rateTableRef"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("the unreleased plan of " + first)));
        // With two drafts of one plan, the maker must say which one a new table prices.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", table(product, "Basic", 500000,
                        row("Main Insured", 18, 65, 500000, "40"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("configuration"));

        // A configuration of another plan cannot be named for this one; a product nobody configures is refused.
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", table(product, "Gold", 500000,
                        row("Main Insured", 18, 65, 500000, "40"))
                        .replaceFirst("\\{", "{\"configuration\":\"" + second + "\",")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("plan"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString(second + " releases " + product
                        + " – Basic")));
        mockMvc.perform(json(post("/admin/rate-tables"), "configurator", table("QA Nobody Configures", "Basic", 500000,
                        row("Main Insured", 18, 65, 500000, "40"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[0].field").value("product"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private BigDecimal price(String product, String plan, int age) {
        return tx.execute(s -> {
            CoverTier tier = em.createQuery("select t from CoverTier t where t.product.name = :p and t.name = :n",
                    CoverTier.class).setParameter("p", product).setParameter("n", plan).getSingleResult();
            return rates.pricePolicy(tier, List.of(new RateTableService.LifeToPrice("Main Insured", "A",
                    TODAY.minusYears(age).minusDays(10))), TODAY).map(RateTableService.PolicyPrice::monthlyTotal)
                    .orElse(null);
        });
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private String create(String body) throws Exception {
        String created = mockMvc.perform(json(post("/portfolio/product-configs"), "configurator", body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(created, "$.id");
    }

    private void submitWithGolden(String ref, LocalDate dob, String expected) throws Exception {
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/submit").with(signedIn("configurator", "password")))
                .andExpect(status().isOk());
        String body = mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/golden-cases"), "configurator",
                        "{\"label\":\"Born " + dob + "\",\"dateOfBirth\":\"" + dob + "\",\"expectedPremium\":\""
                                + expected + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long id = ((Number) JsonPath.read(body, "$.id")).longValue();
        mockMvc.perform(post("/portfolio/product-configs/" + ref + "/golden-cases/" + id + "/approve")
                .with(signedIn("actuary", "password"))).andExpect(status().isOk());
    }

    private void approve(String ref) throws Exception {
        mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/approve"), "admin", "{\"note\":\"Checked\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("Approved"));
    }

    private void signOffAll(String ref) throws Exception {
        for (String[] s : new String[][] {{"finance.signoff", "FINANCE"}, {"legal.signoff", "LEGAL"},
                {"commercial.signoff", "COMMERCIAL"}}) {
            signOff(ref, s[0], s[1]).andExpect(status().isOk());
        }
    }

    private ResultActions signOff(String ref, String user, String function) throws Exception {
        return mockMvc.perform(json(post("/portfolio/product-configs/" + ref + "/signoffs"), user,
                "{\"function\":\"" + function + "\",\"note\":\"Reviewed\"}"));
    }

    /** A new individual product (no catalogue product) sold as {@code plan}, cover 500,000, entry ages 18–65. */
    private static String config(String name, String code, String plan, String rateTable) {
        return "{\"name\":\"" + name + "\",\"code\":\"" + code + "\",\"status\":\"Draft\",\"premium\":300,"
                + "\"cover\":500000,\"minAge\":18,\"maxAge\":65,\"waiting\":3,\"grace\":30,"
                + "\"benefits\":[\"Death benefit\"],\"channels\":[\"Customer portal\"],\"plan\":\"" + plan + "\","
                + "\"rateTableRef\":\"" + rateTable + "\",\"rules\":" + RULES + "}";
    }

    private static String table(String product, String plan, int coverBasis, String rows) {
        return "{\"product\":\"" + product + "\",\"plan\":\"" + plan + "\",\"coverBasis\":" + coverBasis
                + ",\"rows\":[" + rows + "]}";
    }

    private static String row(String lifeType, int from, int to, int cover, String premium) {
        return "{\"lifeType\":\"" + lifeType + "\",\"ageFrom\":" + from + ",\"ageTo\":" + to + ",\"coverAmount\":"
                + cover + ",\"monthlyPremium\":" + premium + "}";
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String user, String body) {
        return request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
