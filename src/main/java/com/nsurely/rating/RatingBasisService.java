package com.nsurely.rating;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The insurer's approved rating basis per product (NS-SH03-001, decision D02): the age basis its rate bands are read on
 * and the multipliers it applies for gender, tobacco use and occupation class on top of the age-band rate. A basis is
 * versioned and effective-dated; once approved it is never edited, so a quote replayed on its pricing date meets the
 * same basis. A product with no approved basis is priced on its rate table alone (age last birthday).
 */
@Service
public class RatingBasisService {

    public static final String GENDER = "GENDER";
    public static final String SMOKER = "SMOKER";
    public static final String OCCUPATION_CLASS = "OCCUPATION_CLASS";
    public static final String APPROVED = "APPROVED";
    static final Set<String> GENDERS = Set.of("MALE", "FEMALE");
    static final Set<String> AGE_BASES = Set.of("LAST_BIRTHDAY", "NEAREST_BIRTHDAY", "NEXT_BIRTHDAY");

    /** One multiplier: the factor, the value it applies to, how it reads, and the multiplier itself. */
    public record Factor(String factor, String value, String label, BigDecimal multiplier) {
    }

    /** An approved basis for one product. */
    public record Basis(long id, String product, String versionLabel, String ageBasis, LocalDate effectiveFrom,
            String note, String approvedBy, List<Factor> factors) {

        /** Whether this basis prices {@code factor}: it does when it has at least one multiplier for it. */
        public boolean rates(String factor) {
            return factors.stream().anyMatch(f -> f.factor().equals(factor));
        }

        public boolean hasFactors() {
            return !factors.isEmpty();
        }

        Optional<Factor> factor(String factor, String value) {
            return factors.stream().filter(f -> f.factor().equals(factor) && f.value().equals(value)).findFirst();
        }
    }

    /** An occupation on the insurer's list and its class (1 lowest risk to 4 hazardous). */
    public record Occupation(String occupation, int occupationClass, String description) {
    }

    /** The band rate after the factors, and how it was reached, for the price trace. */
    public record Applied(BigDecimal premium, BigDecimal multiplier, String text) {
    }

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public RatingBasisService(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    // ── the basis ────────────────────────────────────────────────────────────────────────────────

    /** The approved basis in force for {@code product} on {@code day}: the latest one effective by then. */
    @Transactional(readOnly = true)
    public Optional<Basis> basisFor(String product, LocalDate day) {
        if (product == null) {
            return Optional.empty();
        }
        List<Map<String, Object>> rows = jdbc.queryForList("select * from ins_rating_basis where product = ? and status = ?"
                + " and effective_from <= ? order by effective_from desc, id desc limit 1", product, APPROVED,
                day == null ? com.nsurely.common.BusinessTime.today() : day);
        return rows.stream().findFirst().map(this::basis);
    }

    /** Every approved basis, newest first per product, each marked whether it is the one in force today. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> bases() {
        staff("READ_RATE_TABLE", "READ_APPLICATION", "READ_POLICY", "READ_UNDERWRITING", "CREATE_APPLICATION");
        LocalDate today = com.nsurely.common.BusinessTime.today();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("select * from ins_rating_basis where status = ?"
                + " order by product, effective_from desc, id desc", APPROVED)) {
            Basis b = basis(row);
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("product", b.product());
            view.put("versionLabel", b.versionLabel());
            view.put("ageBasis", b.ageBasis());
            view.put("effectiveFrom", b.effectiveFrom().toString());
            view.put("inForce", basisFor(b.product(), today).map(x -> x.id() == b.id()).orElse(false));
            view.put("note", b.note());
            view.put("approvedBy", b.approvedBy());
            view.put("factors", b.factors());
            out.add(view);
        }
        return out;
    }

    private Basis basis(Map<String, Object> row) {
        long id = ((Number) row.get("id")).longValue();
        List<Factor> factors = jdbc.query("select factor, factor_value, label, multiplier from ins_rating_factor"
                        + " where basis_id = ? order by display_order, id",
                (rs, n) -> new Factor(rs.getString("factor"), rs.getString("factor_value"), rs.getString("label"),
                        rs.getBigDecimal("multiplier")), id);
        Object from = row.get("effective_from");
        LocalDate effective = from instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(String.valueOf(from));
        return new Basis(id, (String) row.get("product"), (String) row.get("version_label"),
                ((String) row.get("age_basis")).toUpperCase(Locale.ROOT), effective, (String) row.get("note"),
                (String) row.get("approved_by"), factors);
    }

    /**
     * The band rate for one life times every factor the basis prices. A factor the basis prices but the profile does
     * not state is refused with what to record; nothing is assumed (NS-SH03-001, AT-SH03-02).
     */
    public Applied apply(Basis basis, RatingProfile profile, BigDecimal bandPremium) {
        RatingProfile p = profile == null ? RatingProfile.NONE : profile;
        List<String> missing = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        BigDecimal multiplier = BigDecimal.ONE;
        if (basis.rates(GENDER)) {
            if (p.gender() == null) {
                missing.add("gender");
            } else {
                Factor f = basis.factor(GENDER, p.gender()).orElseThrow(() -> new IllegalArgumentException(
                        basis.versionLabel() + " has no rate for gender " + p.gender() + "."));
                multiplier = multiplier.multiply(f.multiplier());
                parts.add(f.label() + " ×" + plain(f.multiplier()));
            }
        }
        if (basis.rates(SMOKER)) {
            if (p.tobaccoUser() == null) {
                missing.add("tobacco use");
            } else {
                String value = p.tobaccoUser() ? "SMOKER" : "NON_SMOKER";
                Factor f = basis.factor(SMOKER, value).orElseThrow(() -> new IllegalArgumentException(
                        basis.versionLabel() + " has no rate for " + value + "."));
                multiplier = multiplier.multiply(f.multiplier());
                parts.add(f.label() + " ×" + plain(f.multiplier()));
            }
        }
        if (basis.rates(OCCUPATION_CLASS)) {
            if (p.occupation() == null || p.occupation().isBlank()) {
                missing.add("occupation");
            } else {
                Occupation o = occupation(p.occupation()).orElseThrow(() -> new IllegalArgumentException("Occupation \""
                        + p.occupation() + "\" is not on the occupation list, so its class is unknown. Choose an"
                        + " occupation from the list."));
                Factor f = basis.factor(OCCUPATION_CLASS, String.valueOf(o.occupationClass())).orElseThrow(() ->
                        new IllegalArgumentException(basis.versionLabel() + " has no rate for occupation class "
                                + o.occupationClass() + "."));
                multiplier = multiplier.multiply(f.multiplier());
                parts.add(f.label() + " (" + o.occupation() + ") ×" + plain(f.multiplier()));
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(basis.product() + " is priced on " + String.join(", ", factorNames(basis))
                    + " (rating basis " + basis.versionLabel() + "). Record the customer's " + String.join(", ", missing)
                    + " in their rating details before pricing.");
        }
        BigDecimal premium = bandPremium.multiply(multiplier).setScale(2, RoundingMode.HALF_UP);
        String text = String.join(" · ", parts) + " (" + basis.versionLabel() + ")";
        return new Applied(premium, multiplier, text);
    }

    private static List<String> factorNames(Basis basis) {
        List<String> names = new ArrayList<>();
        if (basis.rates(GENDER)) {
            names.add("gender");
        }
        if (basis.rates(SMOKER)) {
            names.add("tobacco use");
        }
        if (basis.rates(OCCUPATION_CLASS)) {
            names.add("occupation class");
        }
        return names;
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().scale() < 2 ? value.setScale(2, RoundingMode.HALF_UP).toPlainString()
                : value.stripTrailingZeros().toPlainString();
    }

    // ── occupations ──────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Occupation> occupations() {
        return jdbc.query("select occupation, occupation_class, description from ins_occupation_class where active = ?"
                        + " order by occupation_class, occupation",
                (rs, n) -> new Occupation(rs.getString("occupation"), rs.getInt("occupation_class"),
                        rs.getString("description")), true);
    }

    /** The listed occupation with this name (case and spacing ignored). */
    @Transactional(readOnly = true)
    public Optional<Occupation> occupation(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String wanted = normalise(name);
        return occupations().stream().filter(o -> normalise(o.occupation()).equals(wanted)).findFirst();
    }

    private static String normalise(String value) {
        return value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    // ── each customer's rating details ───────────────────────────────────────────────────────────

    /** The customer's recorded rating details; NONE when nothing is recorded. */
    @Transactional(readOnly = true)
    public RatingProfile profile(String customerRef) {
        if (customerRef == null) {
            return RatingProfile.NONE;
        }
        return jdbc.query("select gender, tobacco_user, occupation from ins_rating_profile where customer_ref = ?",
                (rs, n) -> {
                    boolean tobacco = rs.getBoolean("tobacco_user");
                    return new RatingProfile(rs.getString("gender"), rs.wasNull() ? null : tobacco,
                            rs.getString("occupation"));
                }, customerRef).stream().findFirst().orElse(RatingProfile.NONE);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> profileView(String customerRef) {
        staff("READ_CUSTOMER", "READ_APPLICATION", "READ_POLICY", "CREATE_APPLICATION");
        requireCustomer(customerRef);
        return view(customerRef);
    }

    /** {gender MALE|FEMALE|null, tobaccoUser true|false|null, occupation from the list|null}: replaces the details. */
    @Transactional
    public Map<String, Object> saveProfile(String customerRef, JsonNode body) {
        AppUser user = staff("CREATE_APPLICATION", "CREATE_POLICY", "UPDATE_CUSTOMER");
        requireCustomer(customerRef);
        String gender = text(body, "gender");
        if (gender != null) {
            gender = gender.toUpperCase(Locale.ROOT);
            if (!GENDERS.contains(gender)) {
                throw new InvalidFieldException("gender", "gender is MALE or FEMALE.");
            }
        }
        Boolean tobacco = body != null && body.hasNonNull("tobaccoUser") ? body.get("tobaccoUser").asBoolean() : null;
        String occupation = text(body, "occupation");
        if (occupation != null) {
            occupation = occupation(occupation).map(Occupation::occupation).orElseThrow(() -> new InvalidFieldException(
                    "occupation", "Choose an occupation from the occupation list."));
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = jdbc.update("update ins_rating_profile set gender = ?, tobacco_user = ?, occupation = ?,"
                + " updated_by = ?, updated_at = ? where customer_ref = ?", gender, tobacco, occupation,
                user.getUsername(), Timestamp.valueOf(now), customerRef);
        if (updated == 0) {
            jdbc.update("insert into ins_rating_profile (customer_ref, gender, tobacco_user, occupation, updated_by,"
                    + " updated_at) values (?, ?, ?, ?, ?, ?)", customerRef, gender, tobacco, occupation,
                    user.getUsername(), Timestamp.valueOf(now));
        }
        audit.record(user.getUsername(), "Rating details recorded", "Customer", customerRef,
                "gender " + (gender == null ? "not stated" : gender) + ", tobacco "
                        + (tobacco == null ? "not stated" : tobacco ? "yes" : "no") + ", occupation "
                        + (occupation == null ? "not stated" : occupation));
        return view(customerRef);
    }

    private Map<String, Object> view(String customerRef) {
        RatingProfile p = profile(customerRef);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("customerRef", customerRef);
        view.put("gender", p.gender());
        view.put("tobaccoUser", p.tobaccoUser());
        view.put("occupation", p.occupation());
        view.put("occupationClass", occupation(p.occupation()).map(Occupation::occupationClass).orElse(null));
        jdbc.query("select updated_by, updated_at from ins_rating_profile where customer_ref = ?", rs -> {
            view.put("updatedBy", rs.getString("updated_by"));
            view.put("updatedAt", rs.getTimestamp("updated_at").toLocalDateTime().toString());
        }, customerRef);
        return view;
    }

    private void requireCustomer(String customerRef) {
        Integer n = jdbc.queryForObject("select count(*) from ins_customer where record_ref = ?", Integer.class,
                customerRef);
        if (n == null || n == 0) {
            throw new NotFoundException("Customer " + customerRef + " not found");
        }
    }

    private AppUser staff(String... permissions) {
        AppUser user = security.authenticatedUser();
        user.validateHasAnyPermission(permissions);
        return user;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }

    /** Whether {@code basis} is one of the age bases the rate bands can be read on. */
    static boolean knownAgeBasis(String basis) {
        return basis != null && AGE_BASES.contains(basis);
    }
}
