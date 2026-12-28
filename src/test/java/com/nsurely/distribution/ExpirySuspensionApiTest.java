package com.nsurely.distribution;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nsurely.support.ModuleTestUsers;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/** SCRUM-83: expiries of agents and brokers: the live stop, the sweep, reminders and reinstatement. */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:nsurely-expiry-suspension",
        "nsurely.documents.dir=target/test-documents/expiry"})
@AutoConfigureMockMvc
class ExpirySuspensionApiTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private SalesAuthority sales;

    @Autowired
    private DistributionService distribution;

    @Autowired
    private TransactionTemplate tx;

    @BeforeEach
    void users() {
        ModuleTestUsers.provision(jdbc);
    }

    // ── before, on and after expiry ──────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({"AGENT,LICENCE", "AGENT,APPOINTMENT", "AGENT,AGREEMENT", "AGENT,DOCUMENT",
            "BROKER,LICENCE", "BROKER,APPOINTMENT", "BROKER,AGREEMENT", "BROKER,DOCUMENT"})
    void newBusinessRunsThroughTheExpiryDateAndStopsTheDayAfterWithNoSweep(String type, String kind) throws Exception {
        String ref = intermediary(type);
        String login = login(ref);
        LocalDate today = LocalDate.now();
        for (int left : new int[] {1, 0}) {
            expire(ref, kind, today.plusDays(left));
            assertThat(salesProblem(ref)).as("%s days left", left).isNull();
            assertThat(whyCannotSell(ref)).isNull();
            row(ref).andExpect(jsonPath("$[?(@.ref == '" + ref + "')].canTakeBusiness").value(hasItem(true)));
            portal(login).andExpect(status().isOk());
        }

        expire(ref, kind, today.minusDays(1));
        assertThat(statusOf(ref)).as("no sweep has run").isEqualTo("ACTIVE");
        assertThat(salesProblem(ref)).contains("expired on " + today.minusDays(1));
        assertThat(whyCannotSell(ref)).contains("expired on");
        row(ref).andExpect(jsonPath("$[?(@.ref == '" + ref + "')].canTakeBusiness").value(hasItem(false)));
        portal(login).andExpect(status().isForbidden());
        // Backdating the assignment to when it was still valid changes nothing.
        assign(ref, today.minusDays(5)).andExpect(status().isUnprocessableEntity())
                .andExpect(content().string(containsString("expired on")));

        run().andExpect(status().isOk());
        assertThat(statusOf(ref)).isEqualTo("SUSPENDED");
        assertThat(salesProblem(ref)).contains("Suspended automatically");
        assertThat(audits(ref, "Intermediary suspended")).isEqualTo(1);
        run().andExpect(status().isOk());
        assertThat(audits(ref, "Intermediary suspended")).as("suspended once").isEqualTo(1);
        assertThat(events("IntermediarySuspended", ref)).isEqualTo(1);
    }

    @Test
    void renewingBeforeTheSweepStillSuspends() throws Exception {
        // Dates moved forward by hand.
        String dates = intermediary("AGENT");
        expire(dates, "LICENCE", LocalDate.now().minusDays(1));
        update(dates, "{\"licenceExpiry\":\"" + LocalDate.now().plusYears(1) + "\"}").andExpect(status().isConflict());
        assertThat(salesProblem(dates)).isNotNull();

        // A renewed document released.
        String document = intermediary("BROKER");
        expire(document, "DOCUMENT", LocalDate.now().minusDays(1));
        replaceAndRelease(document, "Indemnity insurance");
        assertThat(statusOf(document)).isEqualTo("SUSPENDED");
        assertThat(salesProblem(document)).contains("Indemnity insurance");

        // A new agreement version activated.
        String agreement = intermediary("BROKER");
        expire(agreement, "AGREEMENT", LocalDate.now().minusDays(1));
        activateAgreement(agreement);
        assertThat(statusOf(agreement)).isEqualTo("SUSPENDED");
    }

    @Test
    void anExpirySuspensionKeepsTheRecordOfASuspensionMadeByAPerson() throws Exception {
        String ref = intermediary("AGENT");
        update(ref, "{\"status\":\"SUSPENDED\",\"reason\":\"Complaint under investigation\"}")
                .andExpect(status().isOk());
        assertThat(audits(ref, "Intermediary suspended")).isEqualTo(1);
        expire(ref, "LICENCE", LocalDate.now().minusDays(1));
        run().andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select status_reason from dist_intermediary where record_ref = ?",
                String.class, ref)).isEqualTo("Complaint under investigation");
    }

    // ── reminders ────────────────────────────────────────────────────────────────────────────────────

    @Test
    void eachIntervalRemindsOnceAndALateSweepSendsOnlyTheIntervalReached() throws Exception {
        String ref = intermediary("AGENT");
        expire(ref, "LICENCE", LocalDate.now().plusDays(20)); // past 60 and 30, not yet 14
        run().andExpect(status().isOk());
        run().andExpect(status().isOk());
        assertThat(notices(ref)).containsExactly(30);
        assertThat(events("IntermediaryExpiryReminder", ref)).isEqualTo(1);
        assertThat(audits(ref, "Expiry reminder sent")).isEqualTo(1);

        // Nearer the same date: the next interval.
        jdbc.update("update dist_expiry_notice set days_before = 60 where intermediary_id ="
                + " (select id from dist_intermediary where record_ref = ?)", ref);
        run().andExpect(status().isOk());
        assertThat(notices(ref)).containsExactly(60, 30);

        // A renewed date starts again; one beyond every interval is not reminded about.
        expire(ref, "LICENCE", LocalDate.now().plusDays(7));
        run().andExpect(status().isOk());
        assertThat(notices(ref)).containsExactly(60, 30, 7);
        expire(ref, "LICENCE", LocalDate.now().plusDays(61));
        run().andExpect(status().isOk());
        assertThat(notices(ref)).hasSize(3);
    }

    @Test
    void aReminderReachesTheIntermediaryThroughTheSimulatedProviderOnly() throws Exception {
        String ref = intermediary("BROKER");
        expire(ref, "APPOINTMENT", LocalDate.now().plusDays(1));
        run().andExpect(status().isOk());
        String gone = intermediary("AGENT");
        expire(gone, "LICENCE", LocalDate.now().minusDays(1));
        run().andExpect(status().isOk());
        mockMvc.perform(post("/integration/outbox/dispatch").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
        for (String[] expected : new String[][] {{ref, "appointment"}, {gone, "licence"}}) {
            List<Map<String, Object>> messages = jdbc.queryForList("select * from com_message where contact like ?",
                    "%" + mail(expected[0]) + "%");
            assertThat(messages).as("messages to %s", expected[0]).hasSize(1);
            assertThat(messages.get(0).toString()).contains(expected[1]).doesNotContain("{{");
        }
    }

    @Test
    void theReminderIntervalsAreConfigurable() throws Exception {
        try {
            settings("distribution", "[5,45,5]").andExpect(status().isOk())
                    .andExpect(jsonPath("$.reminderDays[0]").value(45)).andExpect(jsonPath("$.reminderDays[1]").value(5))
                    .andExpect(jsonPath("$.reminderDays.length()").value(2));
            String ref = intermediary("AGENT");
            expire(ref, "LICENCE", LocalDate.now().plusDays(44));
            run().andExpect(status().isOk());
            assertThat(notices(ref)).containsExactly(45);
            for (String bad : List.of("[]", "[0]", "[366]", "[null]")) {
                settings("distribution", bad).andExpect(status().isUnprocessableEntity());
            }
            settings("finance", "[5]").andExpect(status().isForbidden());
        } finally {
            settings("distribution", "[60,30,14,7,1]").andExpect(status().isOk());
        }
    }

    @Test
    void theQueueShowsWhatIsDueExpiredAndNotRecorded() throws Exception {
        String soon = intermediary("AGENT");
        expire(soon, "LICENCE", LocalDate.now().plusDays(10));
        String late = intermediary("BROKER");
        expire(late, "DOCUMENT", LocalDate.now().minusDays(3));
        String unknown = intermediary("AGENT");
        jdbc.update("update dist_intermediary set licence_expiry = null where record_ref = ?", unknown);

        queue("").andExpect(jsonPath("$[?(@.intermediaryRef == '" + soon + "')].state").value(hasItem("DUE_SOON")))
                .andExpect(jsonPath("$[?(@.intermediaryRef == '" + soon + "')].daysLeft").value(hasItem(10)))
                .andExpect(jsonPath("$[?(@.intermediaryRef == '" + late + "')].state").value(hasItem("EXPIRED")))
                .andExpect(jsonPath("$[?(@.intermediaryRef == '" + unknown + "')].state")
                        .value(hasItem("NOT_RECORDED")));
        queue("?days=9").andExpect(jsonPath("$[*].intermediaryRef").value(not(hasItem(soon))));
        mockMvc.perform(get("/distribution/expiries?days=900").with(signedIn("admin", "password")))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/distribution/expiries").with(signedIn("support", "password")))
                .andExpect(status().isForbidden());
    }

    // ── reinstatement ────────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"AGENT", "BROKER"})
    void reinstatementTakesRenewedEvidenceAndThreePeople(String type) throws Exception {
        String ref = intermediary(type);
        long old = file(ref, "Licence");
        expire(ref, "LICENCE", LocalDate.now().minusDays(1));
        jdbc.update("update dist_onboarding_document set expiry_date = ? where id = ?", LocalDate.now().minusDays(1),
                old);
        run().andExpect(status().isOk());
        LocalDate renewed = LocalDate.now().plusMonths(11);

        // Not by editing the appointment, not on expired evidence, not without evidence.
        update(ref, "{\"status\":\"ACTIVE\"}").andExpect(status().isConflict());
        update(ref, "{\"licenceExpiry\":\"" + renewed + "\"}").andExpect(status().isConflict());
        ask("admin", ref, renewed, old).andExpect(status().isConflict());
        ask("admin", ref, renewed).andExpect(status().isUnprocessableEntity());

        long licence = replaceAndRelease(ref, "Licence");
        ask("admin", ref, null, licence).andExpect(status().isConflict()); // the licence date itself has passed
        ask("admin", ref, LocalDate.now().plusYears(3), licence).andExpect(status().isConflict()); // beyond the document
        ask("verifier", ref, renewed, licence).andExpect(status().isForbidden());
        String request = JsonPath.read(ask("admin", ref, renewed, licence).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REQUESTED")).andExpect(jsonPath("$.canVerify").value(false))
                .andReturn().getResponse().getContentAsString(), "$.ref");
        ask("admin", ref, renewed, licence).andExpect(status().isConflict()); // one open request

        step("secadmin", request, "approve").andExpect(status().isConflict()); // not verified yet
        step("admin", request, "verify").andExpect(status().isForbidden()); // asked for it
        step("distribution", request, "verify").andExpect(status().isForbidden()); // no such right
        mockMvc.perform(get("/distribution/intermediaries/" + ref + "/documents/" + licence + "/file")
                .with(signedIn("verifier", "password"))).andExpect(status().isOk());
        step("verifier", request, "verify").andExpect(status().isOk())
                .andExpect(jsonPath("$.verifiedBy").value("verifier"));
        assertThat(statusOf(ref)).isEqualTo("SUSPENDED");
        assertThat(salesProblem(ref)).isNotNull();

        step("admin", request, "approve").andExpect(status().isForbidden()); // asked for it
        step("verifier", request, "approve").andExpect(status().isForbidden()); // no such right
        step("secadmin", request, "approve").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        step("secadmin", request, "approve").andExpect(status().isConflict()); // once
        assertThat(statusOf(ref)).isEqualTo("ACTIVE");
        assertThat(salesProblem(ref)).isNull();
        row(ref).andExpect(jsonPath("$[?(@.ref == '" + ref + "')].licenceExpiry").value(hasItem(renewed.toString())));
        run().andExpect(status().isOk());
        assertThat(statusOf(ref)).isEqualTo("ACTIVE");
        for (String action : List.of("Intermediary suspended", "Reinstatement requested",
                "Reinstatement evidence verified", "Intermediary reinstated")) {
            assertThat(audits(ref, action)).as(action).isEqualTo(1);
        }
    }

    @Test
    void onePersonHoldingEveryRightStillCannotTakeTwoSteps() throws Exception {
        String ref = suspended();
        long evidence = file(ref, "Proof of address"); // uploaded by admin, released by secadmin
        String request = JsonPath.read(ask("distribution", ref, null, evidence).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.ref");
        step("admin", request, "verify").andExpect(status().isForbidden()); // uploaded the evidence
        step("secadmin", request, "verify").andExpect(status().isOk());
        step("secadmin", request, "approve").andExpect(status().isForbidden()); // verified it
        mockMvc.perform(get("/distribution/reinstatements?intermediaryRef=" + ref).with(signedIn("secadmin",
                "password"))).andExpect(jsonPath("$[0].canApprove").value(false));
        step("admin", request, "approve").andExpect(status().isOk());
    }

    @Test
    void evidenceFiledBeforeTheSuspensionIsNotRenewedEvidence() throws Exception {
        String ref = intermediary("AGENT");
        long earlier = file(ref, "Proof of address");
        update(ref, "{\"status\":\"LAPSED\",\"reason\":\"Appointment not renewed\"}").andExpect(status().isOk());
        ask("admin", ref, null, earlier).andExpect(status().isConflict())
                .andExpect(content().string(containsString("after the suspension")));
        // Nor is another intermediary's document.
        ask("admin", ref, null, file(suspended(), "Proof of address")).andExpect(status().isNotFound());
    }

    @Test
    void whatChangesAfterVerificationStopsTheApprovalAndARejectionKeepsTheSuspension() throws Exception {
        String ref = suspended();
        long evidence = file(ref, "Proof of address");
        String request = verified(ref, evidence);
        // Suspended again for another reason while the request was open.
        update(ref, "{\"status\":\"SUSPENDED\",\"reason\":\"New complaint\"}").andExpect(status().isOk());
        step("secadmin", request, "approve").andExpect(status().isConflict());
        step("admin", request, "reject").andExpect(status().isForbidden()); // asked for it
        step("secadmin", request, "reject").andExpect(status().isOk());
        assertThat(statusOf(ref)).isEqualTo("SUSPENDED");

        // The evidence is replaced, or something else expires, after verification.
        String second = verified(ref, file(ref, "Tax certificate"));
        replaceAndRelease(ref, "Tax certificate");
        step("secadmin", second, "approve").andExpect(status().isConflict());
        step("secadmin", second, "reject").andExpect(status().isOk());
        String third = verified(ref, latest(ref, "Tax certificate"));
        expire(ref, "APPOINTMENT", LocalDate.now().minusDays(1));
        step("secadmin", third, "approve").andExpect(status().isConflict())
                .andExpect(content().string(containsString("appointment expired")));
        assertThat(statusOf(ref)).isEqualTo("SUSPENDED");
    }

    @Test
    void openRequestsAreWorkForWhoeverMayTakeTheNextStep() throws Exception {
        String ref = suspended();
        String request = JsonPath.read(ask("admin", ref, null, file(ref, "Proof of address")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.ref");
        assertThat(jdbc.queryForObject("select count(*) from wf_definition where code = 'REINSTATEMENT'", Long.class))
                .isEqualTo(1);
        mockMvc.perform(get("/ops/queue").with(signedIn("secadmin", "password"))).andExpect(status().isOk())
                .andExpect(content().string(containsString("REINSTATEMENT:" + request)));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private String intermediary(String type) throws Exception {
        int n = SEQUENCE.incrementAndGet();
        return JsonPath.read(send("admin", post("/distribution/intermediaries"), "{\"name\":\"Synthetic " + type + " "
                + n + "\",\"type\":\"" + type + "\",\"licenceNumber\":\"EXP-" + n + "\",\"licenceExpiry\":\""
                + LocalDate.now().plusYears(1) + "\",\"appointmentExpiry\":\"" + LocalDate.now().plusYears(1)
                + "\",\"email\":\"expiry" + n + ".x@example.com\"}").andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(), "$.ref");
    }

    private String suspended() throws Exception {
        String ref = intermediary("BROKER");
        update(ref, "{\"status\":\"SUSPENDED\",\"reason\":\"Complaint under investigation\"}")
                .andExpect(status().isOk());
        return ref;
    }

    /** Moves the expiry date of one item, creating the item the first time: the passing of time, as the API allows none. */
    private void expire(String ref, String kind, LocalDate on) throws Exception {
        String mine = " (select id from dist_intermediary where record_ref = ?)";
        switch (kind) {
            case "LICENCE" -> jdbc.update("update dist_intermediary set licence_expiry = ? where record_ref = ?", on, ref);
            case "APPOINTMENT" -> jdbc.update("update dist_intermediary set appointment_expiry = ? where record_ref = ?",
                    on, ref);
            case "AGREEMENT" -> {
                String update = "update dist_agreement set expires_on = ? where status = 'ACTIVE' and intermediary_id ="
                        + mine;
                if (jdbc.update(update, on, ref) == 0) {
                    activateAgreement(ref);
                    jdbc.update(update, on, ref);
                }
            }
            default -> {
                String update = "update dist_onboarding_document set expiry_date = ? where status = 'CURRENT' and"
                        + " intermediary_id =" + mine;
                if (jdbc.update(update, on, ref) == 0) {
                    file(ref, "Indemnity insurance");
                    jdbc.update(update, on, ref);
                }
            }
        }
    }

    private void activateAgreement(String ref) throws Exception {
        String agreement = JsonPath.read(send("distribution", post("/distribution/agreements"), "{\"intermediaryRef\":\""
                + ref + "\",\"clawbackMonths\":\"12\",\"expiresOn\":\"" + LocalDate.now().plusYears(1) + "\"}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.ref");
        send("admin", post("/distribution/agreements/" + agreement + "/activate"), "{}").andExpect(status().isOk());
    }

    private long file(String ref, String type) throws Exception {
        return upload(ref, documents(ref), type);
    }

    private long replaceAndRelease(String ref, String type) throws Exception {
        return upload(ref, documents(ref) + "/" + latest(ref, type) + "/replace", type);
    }

    private long upload(String ref, String path, String type) throws Exception {
        mockMvc.perform(multipart(path).file(new MockMultipartFile("file", "file.pdf", null,
                        ("%PDF-1.4\n% " + type + SEQUENCE.incrementAndGet() + "\n").getBytes(StandardCharsets.US_ASCII)))
                .param("documentType", type).param("issuer", "Regulator").param("reference", "REF-1234567")
                .param("issueDate", LocalDate.now().minusDays(30).toString())
                .param("expiryDate", LocalDate.now().plusYears(1).toString()).param("reason", "Renewed for the new year")
                .with(signedIn("admin", "password"))).andExpect(status().isOk());
        long id = latest(ref, type);
        Long held = jdbc.queryForObject("select upload_id from dist_onboarding_document where id = ?", Long.class, id);
        send("secadmin", post("/portfolio/document-quarantine/" + held + "/release"),
                "{\"note\":\"Checked against the register\"}").andExpect(status().isOk());
        return id;
    }

    private long latest(String ref, String type) {
        return jdbc.queryForObject("select max(d.id) from dist_onboarding_document d join dist_intermediary i on"
                + " i.id = d.intermediary_id where i.record_ref = ? and d.document_type = ?", Long.class, ref, type);
    }

    private ResultActions ask(String user, String ref, LocalDate licence, long... documents) throws Exception {
        return send(user, post("/distribution/intermediaries/" + ref + "/reinstatements"),
                "{\"reason\":\"Renewed and ready\",\"licenceExpiry\":" + (licence == null ? "null" : "\"" + licence
                        + "\"") + ",\"documentIds\":" + java.util.Arrays.toString(documents) + "}");
    }

    private String verified(String ref, long evidence) throws Exception {
        String request = JsonPath.read(ask("admin", ref, null, evidence).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(), "$.ref");
        step("verifier", request, "verify").andExpect(status().isOk());
        return request;
    }

    private ResultActions step(String user, String request, String step) throws Exception {
        return send(user, post("/distribution/reinstatements/" + request + "/" + step),
                "{\"evidenceSource\":\"Regulator register\",\"note\":\"Matches the register\","
                        + "\"reason\":\"Checked and decided\"}");
    }

    /** A partner login linked to the intermediary (password "password", like the demo logins). */
    private String login(String ref) {
        String name = "expiry" + SEQUENCE.incrementAndGet();
        jdbc.update("insert into app_user (username, password, enabled) select ?, password, true from app_user where"
                + " username = 'agent'", name);
        jdbc.update("insert into app_user_role (user_id, role_id) select u.id, r.id from app_user u, app_role r where"
                + " u.username = ? and r.name = 'Agent / Broker'", name);
        jdbc.update("insert into portal_account (username, portal_type, scope_ref) values (?, 'AGENT', ?)", name, ref);
        return name;
    }

    private ResultActions portal(String login) throws Exception {
        return mockMvc.perform(get("/ops/portal/documents").with(signedIn(login, "password")));
    }

    private ResultActions assign(String ref, LocalDate from) throws Exception {
        String policy = jdbc.queryForObject("select min(record_ref) from ins_policy", String.class);
        return send("distribution", post("/distribution/assignments"), "{\"policyRef\":\"" + policy
                + "\",\"intermediaryRef\":\"" + ref + "\",\"effectiveFrom\":\"" + from + "\"}");
    }

    private ResultActions update(String ref, String body) throws Exception {
        return send("distribution", put("/distribution/intermediaries/" + ref), body);
    }

    private ResultActions settings(String user, String days) throws Exception {
        return send(user, put("/distribution/expiries/settings"), "{\"reminderDays\":" + days + "}");
    }

    private ResultActions run() throws Exception {
        return send("distribution", post("/distribution/expiries/run"), "{}");
    }

    private ResultActions queue(String query) throws Exception {
        return mockMvc.perform(get("/distribution/expiries" + query).with(signedIn("admin", "password")))
                .andExpect(status().isOk());
    }

    private ResultActions row(String ref) throws Exception {
        return mockMvc.perform(get("/distribution/intermediaries").with(signedIn("admin", "password")))
                .andExpect(status().isOk());
    }

    private ResultActions send(String user, MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.with(signedIn(user, "password")).contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String salesProblem(String ref) {
        return tx.execute(s -> sales.problem(ref, null));
    }

    private String whyCannotSell(String ref) {
        return tx.execute(s -> distribution.whyCannotSell(ref, LocalDate.now()));
    }

    private String statusOf(String ref) {
        return jdbc.queryForObject("select status from dist_intermediary where record_ref = ?", String.class, ref);
    }

    private String mail(String ref) {
        return jdbc.queryForObject("select email from dist_intermediary where record_ref = ?", String.class, ref);
    }

    private List<Integer> notices(String ref) {
        return jdbc.queryForList("select n.days_before from dist_expiry_notice n join dist_intermediary i on i.id ="
                + " n.intermediary_id where i.record_ref = ? order by n.id", Integer.class, ref);
    }

    private long audits(String ref, String action) {
        return jdbc.queryForObject("select count(*) from audit_evidence where entity_ref = ? and action = ?",
                Long.class, ref, action);
    }

    private long events(String type, String ref) {
        return jdbc.queryForObject("select count(*) from int_outbox_event where event_type = ? and aggregate_ref like ?",
                Long.class, type, ref + "@%");
    }

    private static String documents(String ref) {
        return "/distribution/intermediaries/" + ref + "/documents";
    }
}
