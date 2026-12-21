package com.nsurely.reporting;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** SH13: report definitions in a catalogue; each run stores the snapshot it produced; the schedule runs once a day. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-report-catalogue")
@AutoConfigureMockMvc
class ReportCatalogueApiTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ReportCatalogue catalogue;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void aDefinitionRunsAndItsSnapshotCanBeShownAgainExactly() throws Exception {
        mockMvc.perform(get("/reports/catalogue").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].code", hasItem("DAILY_OPERATIONS")));
        mockMvc.perform(post("/reports/catalogue").with(signedIn("admin", "password")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"BAD\",\"name\":\"Bad\",\"frequency\":\"HOURLY\",\"owner\":\"x\",\"sections\":[\"finance\"]}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/reports/catalogue").with(signedIn("admin", "password")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"BOARD_PACK\",\"name\":\"Board pack\",\"frequency\":\"MONTHLY\",\"owner\":\"CFO\","
                                + "\"sections\":[\"finance\",\"actuarial\"],\"filter\":{\"from\":\"2026-01-01\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));
        String run = mockMvc.perform(post("/reports/catalogue/BOARD_PACK/run").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.snapshot.sections.length()").value(2))
                .andReturn().getResponse().getContentAsString();
        String ref = JsonPath.read(run, "$.runRef");
        String checksum = JsonPath.read(run, "$.checksum");
        mockMvc.perform(get("/reports/runs/" + ref).with(signedIn("admin", "password")))
                .andExpect(jsonPath("$.checksum").value(checksum))
                .andExpect(jsonPath("$.snapshot.report").value("BOARD_PACK"));

        // The daily schedule runs each due definition once per business day, however often it fires.
        catalogue.runScheduled();
        catalogue.runScheduled();
        assertThat(jdbc.queryForObject("select count(*) from rpt_report_run where definition_code = 'DAILY_OPERATIONS'"
                + " and run_trigger = 'SCHEDULE'", Integer.class)).isEqualTo(1);
        List<String> codes = JsonPath.read(mockMvc.perform(get("/reports/runs").with(signedIn("admin", "password")))
                .andReturn().getResponse().getContentAsString(), "$[*].definitionCode");
        assertThat(codes).contains("BOARD_PACK", "DAILY_OPERATIONS");
    }
}
