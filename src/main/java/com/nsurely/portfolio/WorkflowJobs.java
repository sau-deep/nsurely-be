package com.nsurely.portfolio;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** The demo server's scheduler_events for the policy lifecycle: hourly expiry, daily lapse and application expiry. */
@Configuration
@EnableScheduling
public class WorkflowJobs {

    private static final Logger LOG = LoggerFactory.getLogger(WorkflowJobs.class);

    private final PolicyWorkflow policies;
    private final ApplicationWorkflow applications;

    public WorkflowJobs(PolicyWorkflow policies, ApplicationWorkflow applications) {
        this.policies = policies;
        this.applications = applications;
    }

    @Scheduled(cron = "${nsurely.workflow.expire-cron:0 5 * * * *}")
    public void expireUnpaidPolicies() {
        List<String> expired = policies.expireUnpaid();
        if (!expired.isEmpty()) {
            LOG.info("expire_unpaid_policies: expired {} policies: {}", expired.size(), expired);
        }
    }

    @Scheduled(cron = "${nsurely.workflow.lapse-cron:0 15 1 * * *}")
    public void lapsePolicies() {
        List<String> lapsed = policies.lapseOverdue();
        if (!lapsed.isEmpty()) {
            LOG.info("auto_lapse_policies: lapsed {} policies: {}", lapsed.size(), lapsed);
        }
    }

    /** §09-APPLICATION: open applications idle past their validity expire. */
    @Scheduled(cron = "${nsurely.workflow.application-expiry-cron:0 25 1 * * *}")
    public void expireIdleApplications() {
        List<String> expired = applications.expireIdle();
        if (!expired.isEmpty()) {
            LOG.info("expire_idle_applications: expired {} applications: {}", expired.size(), expired);
        }
    }
}
