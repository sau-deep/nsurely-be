package com.nsurely.portfolio;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.common.BusinessTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** Each due release goes on sale on its own: one that fails stays Scheduled and holds back no other. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-scheduled-promotion;LOCK_TIMEOUT=20000")
@AutoConfigureMockMvc
class ScheduledReleasePromotionTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ProductRelease release;

    @Test
    void aFailingScheduledReleaseIsRecordedAndTheOthersStillGoOnSale() throws Exception {
        String today = BusinessTime.today().toString();
        String before = scheduled("Bronze", 41, null, today);
        // Its rate table is another plan's, so this one cannot be released.
        String broken = scheduled("Silver", 42, "RT-00001", today);
        String after = scheduled("Gold", 43, null, today);
        String later = scheduled("Gold", 44, null, BusinessTime.today().plusDays(5).toString());

        assertThat(release.promoteDue()).isEqualTo(2);

        assertThat(statusOf(before)).isEqualTo("Active");
        assertThat(statusOf(after)).isEqualTo("Active");
        assertThat(statusOf(later)).isEqualTo("Scheduled");
        // Released flat: their old tables no longer price them.
        assertThat(premium("Bronze")).isEqualTo(41);
        assertThat(premium("Gold")).isEqualTo(43);
        assertThat(active("RT-00001")).isFalse();
        assertThat(active("RT-00003")).isFalse();
        // The failed one changed nothing: the plan keeps its premium and its rates.
        assertThat(statusOf(broken)).isEqualTo("Scheduled");
        assertThat(premium("Silver")).isNotEqualTo(42);
        assertThat(active("RT-00002")).isTrue();
        assertThat(jdbc.queryForObject("select reason from audit_evidence where entity_ref = ? and action ="
                + " 'Scheduled release failed'", String.class, broken))
                .contains("RT-00001 is not a rate table of Family Funeral – Silver");

        // Put right, it goes on sale at the next check.
        jdbc.update("update ins_product_config set rate_table_ref = null where record_ref = ?", broken);
        assertThat(release.promoteDue()).isEqualTo(1);
        assertThat(statusOf(broken)).isEqualTo("Active");
        assertThat(active("RT-00002")).isFalse();
    }

    /** A configuration placed directly in the state an approved, activated release waits in until its date. */
    private String scheduled(String plan, int premium, String rateTable, String effective) throws Exception {
        String created = mockMvc.perform(post("/portfolio/product-configs").with(signedIn("configurator", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + plan + " " + premium
                                + "\",\"code\":\"SP-" + premium + "\",\"status\":\"Draft\",\"premium\":" + premium
                                + ",\"cover\":50000,\"benefits\":[\"Funeral benefit\"],\"channels\":[\"Customer portal\"],"
                                + "\"catalogueProduct\":\"Family Funeral\",\"plan\":\"" + plan + "\",\"rateTableRef\":\"\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(created, "$.id");
        jdbc.update("update ins_product_config set status = 'Scheduled', effective_on = ?, rate_table_ref = ?,"
                + " published_tier_id = (select t.id from ins_cover_tier t join ins_product p on p.id = t.product_id"
                + " where p.name = 'Family Funeral' and t.name = ?) where record_ref = ?", effective, rateTable, plan, ref);
        return ref;
    }

    private String statusOf(String ref) {
        return jdbc.queryForObject("select status from ins_product_config where record_ref = ?", String.class, ref);
    }

    private int premium(String plan) {
        return jdbc.queryForObject("select t.premium from ins_cover_tier t join ins_product p on p.id = t.product_id"
                + " where p.name = 'Family Funeral' and t.name = ?", Integer.class, plan);
    }

    private boolean active(String rateTable) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select active from ins_rate_table where record_ref = ?",
                Boolean.class, rateTable));
    }
}
