package com.nsurely.portfolio;

import com.nsurely.common.exception.NotFoundException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL04-001: each insured life is a party of its own. The main insured is the policyholder (their customer record);
 * every other life gets an insured-party record (INP-…) with its identity, date of birth and how that was evidenced.
 * A cover row names its party, so a person removed and added again is the same party (found by party reference or
 * identity number), and their relationship to the policy is dated by the cover row's effective-from and -to dates.
 */
@Component
public class InsuredParties {

    private final JdbcTemplate jdbc;

    public InsuredParties(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Gives the life its party: the policyholder for the main insured, else the party named by {@code partyRef} or
     * {@code identityNumber}, else a new insured party.
     */
    public String link(PolicyLifeCover life, String customerRef, String partyRef, String identityType,
            String identityNumber, String actor) {
        if (life.getPartyRef() != null) {
            return life.getPartyRef();
        }
        String ref;
        if (life.isMainInsured() && customerRef != null) {
            ref = customerRef;
        } else if (partyRef != null && !partyRef.isBlank()) {
            ref = existing(partyRef.trim()).get("partyRef").toString();
        } else {
            ref = identityNumber == null || identityNumber.isBlank() ? null : byIdentity(identityNumber.trim());
            if (ref == null) {
                ref = create(life.getFullName(), life.getDateOfBirth(), identityType, identityNumber,
                        life.getDobEvidence(), actor);
            }
        }
        life.setPartyRef(ref);
        return ref;
    }

    /** The party already recorded for this identity number, or null. */
    public String byIdentity(String identityNumber) {
        List<String> refs = jdbc.queryForList("select party_ref from ins_insured_party where identity_number = ?"
                + " order by id", String.class, identityNumber);
        return refs.isEmpty() ? null : refs.get(0);
    }

    public Map<String, Object> existing(String partyRef) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from ins_insured_party where party_ref = ?",
                partyRef);
        if (rows.isEmpty()) {
            throw new NotFoundException("Insured party " + partyRef + " not found");
        }
        return view(rows.get(0));
    }

    private String create(String fullName, LocalDate dob, String identityType, String identityNumber, String evidence,
            String actor) {
        Integer count = jdbc.queryForObject("select count(*) from ins_insured_party", Integer.class);
        String ref = String.format("INP-%05d", (count == null ? 0 : count) + 1);
        jdbc.update("insert into ins_insured_party (party_ref, full_name, date_of_birth, identity_type, identity_number,"
                        + " dob_evidence, created_by, created_at) values (?, ?, ?, ?, ?, ?, ?, ?)",
                ref, fullName, dob, identityType == null ? null : identityType.trim(),
                identityNumber == null || identityNumber.isBlank() ? null : identityNumber.trim(), evidence,
                actor == null ? "system" : actor, LocalDateTime.now());
        return ref;
    }

    /** The party with every cover row (policy, relationship, dates, status) that names it. */
    @Transactional(readOnly = true)
    public Map<String, Object> party(String partyRef) {
        Map<String, Object> party = existing(partyRef);
        party.put("covers", covers(partyRef));
        return party;
    }

    /** The cover rows naming the party, newest first: the dated relationship to each policy. */
    public List<Map<String, Object>> covers(String partyRef) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select l.id, l.life_type, l.effective_from, l.effective_to,"
                + " l.waiting_period_start, l.life_status, l.cover_amount, p.record_ref policy_ref, a.record_ref"
                + " application_ref from ins_policy_life_cover l left join ins_policy p on p.id = l.policy_id"
                + " left join ins_application a on a.id = l.application_id where l.party_ref = ? order by l.id desc",
                partyRef)) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("lifeId", col(r, "id"));
            v.put("relationship", col(r, "life_type"));
            v.put("policyRef", col(r, "policy_ref"));
            v.put("applicationRef", col(r, "application_ref"));
            v.put("effectiveFrom", col(r, "effective_from"));
            v.put("effectiveTo", col(r, "effective_to"));
            v.put("waitingPeriodStart", col(r, "waiting_period_start"));
            v.put("status", col(r, "life_status"));
            v.put("coverAmount", col(r, "cover_amount"));
            out.add(v);
        }
        return out;
    }

    private static Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("partyRef", col(r, "party_ref"));
        v.put("fullName", col(r, "full_name"));
        v.put("dateOfBirth", col(r, "date_of_birth"));
        v.put("identityType", col(r, "identity_type"));
        v.put("identityNumber", col(r, "identity_number"));
        v.put("dobEvidence", col(r, "dob_evidence"));
        v.put("createdBy", col(r, "created_by"));
        v.put("createdAt", col(r, "created_at"));
        return v;
    }

    private static Object col(Map<String, Object> row, String name) {
        Object v = row.get(name);
        return v != null ? v : row.get(name.toUpperCase(Locale.ROOT));
    }
}
