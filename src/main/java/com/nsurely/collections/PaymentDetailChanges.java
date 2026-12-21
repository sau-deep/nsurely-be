package com.nsurely.collections;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.portfolio.CustomerAccount;
import com.nsurely.portfolio.InsurancePolicy;
import com.nsurely.portfolio.PolicyWorkflow;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.exception.NoAuthorizationException;
import com.nsurely.security.otp.OneTimeCodes;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH01-005: a change of payment details (the bank account or wallet premiums are collected from) is a sensitive
 * change. It is requested with the new details and the reason, proved by the policyholder with a one-time code sent
 * to the mobile already on record (not to anything in the request), and applied only when someone other than the
 * requester approves it. The new mandate then replaces the active one, which is kept as cancelled.
 */
@Service
public class PaymentDetailChanges {

    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final OneTimeCodes codes;
    private final CollectionRuns runs;
    private final PolicyWorkflow policies;
    private final ObjectMapper mapper;

    public PaymentDetailChanges(JdbcTemplate jdbc, EntityManager em, PlatformSecurityContext security,
            EvidenceChain audit, OneTimeCodes codes, CollectionRuns runs, PolicyWorkflow policies,
            ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.em = em;
        this.security = security;
        this.audit = audit;
        this.codes = codes;
        this.runs = runs;
        this.policies = policies;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> changes(String status) {
        security.authenticatedUser().validateHasPermissionTo("READ_FINANCE");
        List<Map<String, Object>> rows = status == null || status.isBlank()
                ? jdbc.queryForList("select * from col_mandate_change order by id desc")
                : jdbc.queryForList("select * from col_mandate_change where status = ? order by id desc",
                        status.toUpperCase(Locale.ROOT));
        return rows.stream().map(PaymentDetailChanges::view).toList();
    }

    /** {policyRef, channel, institution, accountNumber, accountHolder?, debitDay?, reason} */
    @Transactional
    public Map<String, Object> request(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_FINANCE");
        String policyRef = text(body, "policyRef");
        String reason = text(body, "reason");
        if (policyRef == null || reason == null || reason.length() < 10) {
            throw new InvalidFieldException("reason", "policyRef and a reason (at least 10 characters) are required.");
        }
        InsurancePolicy policy = policies.policy(policyRef);
        CustomerAccount holder = policy.getCustomerRef() == null ? null : em.createQuery(
                        "select c from CustomerAccount c where c.ref = :r", CustomerAccount.class)
                .setParameter("r", policy.getCustomerRef()).getResultStream().findFirst().orElse(null);
        String mobile = holder == null ? null : holder.getPhone();
        if (mobile == null || mobile.isBlank()) {
            throw new ConflictException(policyRef + "'s policyholder has no mobile on record to confirm the change.");
        }
        String account = text(body, "accountNumber");
        if (account == null || account.replaceAll("\\s", "").length() < 4) {
            throw new InvalidFieldException("accountNumber", "accountNumber is required.");
        }
        jdbc.update("update col_mandate_change set status = 'SUPERSEDED' where policy_ref = ? and status in"
                + " ('AWAITING_CODE', 'AWAITING_APPROVAL')", policy.getRef());
        Integer count = jdbc.queryForObject("select count(*) from col_mandate_change", Integer.class);
        String ref = String.format("MCH-%05d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into col_mandate_change (record_ref, policy_ref, customer_ref, payload, account_masked, reason,"
                        + " status, requested_by, requested_at) values (?, ?, ?, ?, ?, ?, 'AWAITING_CODE', ?, ?)",
                ref, policy.getRef(), policy.getCustomerRef(), body.toString(), mask(account), clip(reason, 500),
                user.getUsername(), LocalDateTime.now());
        OneTimeCodes.Issued issued = codes.issue(OneTimeCodes.Purpose.PAYMENT_DETAIL_CHANGE, ref, mobile);
        audit.record(user.getUsername(), "Payment detail change requested", "Policy", policy.getRef(), ref + " to "
                + mask(account) + ": " + reason);
        Map<String, Object> out = view(row(ref));
        out.put("challenge", issued.challenge());
        out.put("codeSentTo", mask(mobile));
        if (issued.demoCode() != null) {
            out.put("demoCode", issued.demoCode());
        }
        return out;
    }

    /** {challenge, code}: the policyholder confirmed the change with the code sent to their registered mobile. */
    @Transactional
    public Map<String, Object> verify(String ref, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_FINANCE");
        Map<String, Object> row = row(ref);
        if (!"AWAITING_CODE".equals(col(row, "status"))) {
            throw new ConflictException(ref + " is " + col(row, "status") + ", not waiting for a code.");
        }
        codes.verify(OneTimeCodes.Purpose.PAYMENT_DETAIL_CHANGE, text(body, "challenge"), text(body, "code"), ref);
        jdbc.update("update col_mandate_change set status = 'AWAITING_APPROVAL', verified_at = ? where record_ref = ?",
                LocalDateTime.now(), ref);
        audit.record(user.getUsername(), "Payment detail change verified", "Policy", (String) col(row, "policy_ref"),
                ref);
        return view(row(ref));
    }

    /** {approve, note}: a second person approves (the mandate is replaced) or rejects the change. */
    @Transactional
    public Map<String, Object> decide(String ref, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_FINANCE");
        Map<String, Object> row = row(ref);
        if (!"AWAITING_APPROVAL".equals(col(row, "status"))) {
            throw new ConflictException(ref + " is " + col(row, "status") + ", not waiting for approval.");
        }
        if (user.getUsername().equalsIgnoreCase((String) col(row, "requested_by"))) {
            throw new NoAuthorizationException("You requested " + ref + ", so someone else must approve it.");
        }
        String note = text(body, "note");
        boolean approve = body != null && body.path("approve").asBoolean(false);
        if (!approve && (note == null || note.length() < 5)) {
            throw new InvalidFieldException("note", "Say why the change is rejected.");
        }
        String mandateRef = null;
        if (approve) {
            try {
                CollectionMandate m = runs.createMandate(mapper.readTree(String.valueOf(col(row, "payload"))),
                        user.getUsername());
                mandateRef = m.getRef();
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("Stored change " + ref + " is unreadable", e);
            }
        }
        jdbc.update("update col_mandate_change set status = ?, decided_by = ?, decided_at = ?, decision_note = ?,"
                        + " mandate_ref = ? where record_ref = ?", approve ? "APPLIED" : "REJECTED", user.getUsername(),
                LocalDateTime.now(), clip(note, 500), mandateRef, ref);
        audit.record(user.getUsername(), "Payment detail change " + (approve ? "approved" : "rejected"), "Policy",
                (String) col(row, "policy_ref"), ref + (mandateRef == null ? "" : " → mandate " + mandateRef));
        return view(row(ref));
    }

    private Map<String, Object> row(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from col_mandate_change where record_ref = ?", ref);
        if (rows.isEmpty()) {
            throw new NotFoundException("Payment detail change " + ref + " not found");
        }
        return rows.get(0);
    }

    static Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ref", col(r, "record_ref"));
        v.put("policyRef", col(r, "policy_ref"));
        v.put("customerRef", col(r, "customer_ref"));
        v.put("account", col(r, "account_masked"));
        v.put("reason", col(r, "reason"));
        v.put("status", col(r, "status"));
        v.put("requestedBy", col(r, "requested_by"));
        v.put("requestedAt", col(r, "requested_at"));
        v.put("verifiedAt", col(r, "verified_at"));
        v.put("decidedBy", col(r, "decided_by"));
        v.put("decidedAt", col(r, "decided_at"));
        v.put("decisionNote", col(r, "decision_note"));
        v.put("mandateRef", col(r, "mandate_ref"));
        return v;
    }

    static String mask(String value) {
        if (value == null) {
            return null;
        }
        String v = value.replaceAll("\\s", "");
        return v.length() <= 4 ? "****" : "****" + v.substring(v.length() - 4);
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }

    private static String clip(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
