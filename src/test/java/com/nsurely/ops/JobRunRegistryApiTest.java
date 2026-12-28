package com.nsurely.ops;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** NS-OPS-001: job runs are recorded with owner and outcome, overlapping runs are skipped, restarts are audited. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsurely-job-registry")
@AutoConfigureMockMvc
class JobRunRegistryApiTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void aManualRunIsRecordedWithItsOwnerReasonAndOutcome() throws Exception {
        mockMvc.perform(get("/ops/jobs").with(signedIn("admin", "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobs[*].job", hasItem("WorkflowJobs.lapsePolicies")))
                .andExpect(jsonPath("$.jobs[?(@.job == 'CollectionsController.scheduledBillingRun')].owner")
                        .value(hasItem("Finance Operations")));
        mockMvc.perform(post("/ops/jobs/WorkflowJobs.lapsePolicies/run").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"short\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(post("/ops/jobs/WorkflowJobs.lapsePolicies/run").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Rerun after the 01:15 outage\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.runTrigger").value("MANUAL"))
                .andExpect(jsonPath("$.owner").value("Operations"))
                .andExpect(jsonPath("$.requestedBy").value("admin"));
        mockMvc.perform(post("/ops/jobs/NoSuch.job/run").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Rerun after the outage\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/ops/jobs")).andExpect(status().isUnauthorized());
    }

    @Test
    void aSecondRunWhileTheFirstHoldsTheLockIsSkippedNotRunTwice() throws Exception {
        jdbc.update("insert into ops_job_lock (job_name, run_ref, locked_at) values (?, ?, ?)",
                "WorkflowJobs.expireUnpaidPolicies", "JOB-HELD", Timestamp.valueOf(LocalDateTime.now()));
        try {
            mockMvc.perform(post("/ops/jobs/WorkflowJobs.expireUnpaidPolicies/run").with(signedIn("admin", "password"))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Rerun while one is running\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("SKIPPED_OVERLAP"));
        } finally {
            jdbc.update("delete from ops_job_lock where job_name = 'WorkflowJobs.expireUnpaidPolicies'");
        }
        // A stale lock (its run died) is taken over.
        jdbc.update("insert into ops_job_lock (job_name, run_ref, locked_at) values (?, ?, ?)",
                "WorkflowJobs.expireUnpaidPolicies", "JOB-DEAD", Timestamp.valueOf(LocalDateTime.now().minusHours(5)));
        mockMvc.perform(post("/ops/jobs/WorkflowJobs.expireUnpaidPolicies/run").with(signedIn("admin", "password"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Rerun after a crashed run\"}"))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(jdbc.queryForObject("select count(*) from ops_job_lock where job_name = 'WorkflowJobs.expireUnpaidPolicies'",
                Integer.class)).isZero();
    }
}
