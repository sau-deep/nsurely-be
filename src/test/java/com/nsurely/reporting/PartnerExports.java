package com.nsurely.reporting;

import static com.nsurely.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** SCRUM-64: the employer and lender export checks, shared by the H2 suite and the real MySQL test. */
final class PartnerExports {

    private static final String MEMBERS = "select m.member_key from grp_member m join ins_scheme s on s.id = m.scheme_id"
            + " where s.record_ref = ?";
    private static final String LOANS = "select record_ref from crd_loan where lender_ref = ?";

    private PartnerExports() {
    }

    static void assertIsolated(MockMvc mockMvc, JdbcTemplate jdbc) throws Exception {
        String scheme = scope(jdbc, "employer");
        String lender = scope(jdbc, "lender");
        String otherScheme = jdbc.queryForObject("select min(s.record_ref) from ins_scheme s join grp_member m on"
                + " m.scheme_id = s.id where s.record_ref <> ?", String.class, scheme);
        loan(jdbc, "LN-S64-OWN", lender);
        loan(jdbc, "LN-S64-OTHER", "LND-S64");

        assertThat(export(mockMvc, "employer", "Scheme " + scheme + " only", "member", otherScheme)).isNotEmpty()
                .containsExactlyInAnyOrderElementsOf(jdbc.queryForList(MEMBERS, String.class, scheme));
        assertThat(export(mockMvc, "lender", "Lender " + lender + " only", "loan", "LND-S64"))
                .contains("LN-S64-OWN").doesNotContain("LN-S64-OTHER")
                .containsExactlyInAnyOrderElementsOf(jdbc.queryForList(LOANS, String.class, lender));

        // The same login tied to the other scheme receives that scheme's members instead.
        jdbc.update("update portal_account set scope_ref = ? where username = 'employer'", otherScheme);
        try {
            assertThat(export(mockMvc, "employer", "Scheme " + otherScheme + " only", "member", scheme)).isNotEmpty()
                    .containsExactlyInAnyOrderElementsOf(jdbc.queryForList(MEMBERS, String.class, otherScheme));
        } finally {
            jdbc.update("update portal_account set scope_ref = ? where username = 'employer'", scheme);
        }
    }

    static void assertClosedAccessRefused(MockMvc mockMvc, JdbcTemplate jdbc) throws Exception {
        for (String login : List.of("agent", "employer", "lender")) {
            refusedWhile(mockMvc, jdbc, login, "Your portal access ended", "update portal_account set valid_until ="
                    + " DATE '2020-01-01' where username = ?", "update portal_account set valid_until = null where"
                    + " username = ?", login);
        }
        refusedWhile(mockMvc, jdbc, "agent", "SUSPENDED", "update dist_intermediary set status = 'SUSPENDED' where"
                + " record_ref = ?", "update dist_intermediary set status = 'ACTIVE' where record_ref = ?",
                scope(jdbc, "agent"));
        refusedWhile(mockMvc, jdbc, "employer", "is closed", "update ins_scheme set scheme_status = 'CLOSED' where"
                + " record_ref = ?", "update ins_scheme set scheme_status = 'ACTIVE' where record_ref = ?",
                scope(jdbc, "employer"));
        refusedWhile(mockMvc, jdbc, "lender", "is not active", "update crd_lender set active = false where record_ref"
                + " = ?", "update crd_lender set active = true where record_ref = ?", scope(jdbc, "lender"));
        // A link of an unknown kind is refused, never treated as a lender's.
        refusedWhile(mockMvc, jdbc, "lender", "not linked", "update portal_account set portal_type = 'OTHER' where"
                + " username = ?", "update portal_account set portal_type = 'LENDER' where username = ?", "lender");
    }

    private static void refusedWhile(MockMvc mockMvc, JdbcTemplate jdbc, String login, String reason, String close,
            String reopen, String ref) throws Exception {
        assertThat(jdbc.update(close, ref)).isEqualTo(1);
        long logged = exportsLogged(jdbc);
        try {
            mockMvc.perform(get("/reports/partner-portfolio").with(signedIn(login, "password")))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(containsString(reason)))
                    .andExpect(jsonPath("$.rows").doesNotExist());
            assertThat(exportsLogged(jdbc)).isEqualTo(logged);
        } finally {
            jdbc.update(reopen, ref);
        }
        mockMvc.perform(get("/reports/partner-portfolio").with(signedIn(login, "password")))
                .andExpect(status().isOk());
    }

    private static long exportsLogged(JdbcTemplate jdbc) {
        return jdbc.queryForObject("select count(*) from rpt_export_log", Long.class);
    }

    private static void loan(JdbcTemplate jdbc, String ref, String lender) {
        jdbc.update("insert into crd_loan (record_ref, lender_ref, lender_loan_id, customer_ref, borrower_name, product,"
                + " principal, term_months, premium_basis, monthly_premium, permanent_disability, temporary_disability,"
                + " critical_illness, waiting_months, status, balance, created_by, created_at) values (?, ?, ?, 'CUS-S64',"
                + " 'Test Borrower', 'Credit Life', 1000, 12, 'MONTHLY', 10, false, false, false, 0, 'ACTIVE', 1000,"
                + " 'test', current_timestamp)", ref, lender, ref);
    }

    private static List<String> export(MockMvc mockMvc, String login, String scope, String key, String other)
            throws Exception {
        String body = mockMvc.perform(get("/reports/partner-portfolio").param("template", "ALL_POLICIES")
                        .param("scopeRef", other).param("scheme", other).with(signedIn(login, "password")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scope").value(scope))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.rows[*]." + key);
    }

    private static String scope(JdbcTemplate jdbc, String login) {
        return jdbc.queryForObject("select scope_ref from portal_account where username = ?", String.class, login);
    }
}
