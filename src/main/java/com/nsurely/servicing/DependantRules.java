package com.nsurely.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.InvalidFieldException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL04-005: the dependant rules a product may supply, and nothing when it supplies none.
 *
 * <ul>
 *   <li>STUDENT: a child in full-time study may stay covered past the child age limit, up to {@code maxAge}, on the
 *       evidence named.</li>
 *   <li>DISABLED_CHILD: a permanently disabled dependent child may stay covered (to {@code maxAge}, or for life when
 *       none is set).</li>
 *   <li>STILLBIRTH: a stillbirth is a claimable event at {@code coverPercent} of the child cover.</li>
 *   <li>EXTENDED_FAMILY: the extended-family relationships the product covers, up to {@code maxAge}.</li>
 * </ul>
 *
 * A child reaching the age limit on a product without a student or disability rule cannot be continued; a stillbirth
 * claim on a product without a stillbirth rule is refused.
 */
@Component
public class DependantRules {

    public static final Set<String> TYPES = Set.of("STUDENT", "DISABLED_CHILD", "STILLBIRTH", "EXTENDED_FAMILY");

    /** What the product supplies for one rule type. */
    public record Rule(String product, String type, Integer maxAge, BigDecimal coverPercent, String evidence,
            List<String> relationships, String description, boolean active) {
    }

    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public DependantRules(JdbcTemplate jdbc, PlatformSecurityContext security, EvidenceChain audit) {
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
    }

    public Optional<Rule> rule(String product, String type) {
        return jdbc.queryForList("select * from prod_dependant_rule where product = ? and rule_type = ? and active = ?",
                product, type, true).stream().findFirst().map(DependantRules::rule);
    }

    @Transactional(readOnly = true)
    public List<Rule> rules(String product) {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICING");
        return (product == null || product.isBlank()
                ? jdbc.queryForList("select * from prod_dependant_rule order by product, rule_type")
                : jdbc.queryForList("select * from prod_dependant_rule where product = ? order by rule_type", product))
                .stream().map(DependantRules::rule).toList();
    }

    /** {product, ruleType, maxAge?, coverPercent?, evidence?, relationships?, description, active?} */
    @Transactional
    public Rule save(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_BENEFIT_RULE");
        String product = text(body, "product");
        String type = text(body, "ruleType");
        String description = text(body, "description");
        if (product == null || type == null || description == null) {
            throw new InvalidFieldException("product", "product, ruleType and description are required.");
        }
        type = type.toUpperCase(Locale.ROOT);
        if (!TYPES.contains(type)) {
            throw new InvalidFieldException("ruleType", "ruleType must be one of " + String.join(", ", TYPES) + ".");
        }
        Integer products = jdbc.queryForObject("select count(*) from ins_product where name = ?", Integer.class, product);
        if (products == null || products == 0) {
            throw new InvalidFieldException("product", product + " is not a product.");
        }
        Integer maxAge = body.hasNonNull("maxAge") && !body.get("maxAge").asText().isBlank() ? body.get("maxAge").asInt()
                : null;
        BigDecimal percent = body.hasNonNull("coverPercent") && !body.get("coverPercent").asText().isBlank()
                ? new BigDecimal(body.get("coverPercent").asText()) : null;
        if ("STUDENT".equals(type) && maxAge == null) {
            throw new InvalidFieldException("maxAge", "A student rule needs the age cover may continue to.");
        }
        if ("STILLBIRTH".equals(type) && (percent == null || percent.signum() <= 0 || percent.compareTo(
                BigDecimal.valueOf(100)) > 0)) {
            throw new InvalidFieldException("coverPercent", "A stillbirth rule needs the share of child cover (1-100%).");
        }
        String relationships = text(body, "relationships");
        if ("EXTENDED_FAMILY".equals(type) && relationships == null) {
            throw new InvalidFieldException("relationships", "An extended-family rule lists the relationships covered.");
        }
        boolean active = !body.has("active") || body.path("active").asBoolean(true);
        jdbc.update("delete from prod_dependant_rule where product = ? and rule_type = ?", product, type);
        jdbc.update("insert into prod_dependant_rule (product, rule_type, max_age, cover_percent, evidence, relationships,"
                        + " description, active, updated_by, updated_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                product, type, maxAge, percent, text(body, "evidence"), relationships, description, active,
                user.getUsername(), LocalDateTime.now());
        audit.record(user.getUsername(), "Dependant rule saved", "Product", product, type + (active ? "" : " (inactive)"));
        return rule(product, type).orElseGet(() -> new Rule(product, "INACTIVE", null, null, null, List.of(),
                description, false));
    }

    /**
     * Checks a life being added against the product's extended-family rule (when it has one): the relationship must
     * be listed and the life within its age limit on the effective date.
     */
    public void checkNewLife(String product, String relationship, LocalDate dateOfBirth, LocalDate onDate) {
        Optional<Rule> extended = rule(product, "EXTENDED_FAMILY");
        if (extended.isEmpty() || relationship == null) {
            return;
        }
        Rule r = extended.get();
        boolean listed = r.relationships().stream().anyMatch(x -> x.equalsIgnoreCase(relationship));
        if (!listed && isExtendedFamily(relationship)) {
            throw new IllegalArgumentException(product + " does not cover " + relationship + " as extended family.");
        }
        if (listed && r.maxAge() != null && dateOfBirth != null
                && Period.between(dateOfBirth, onDate).getYears() > r.maxAge()) {
            throw new IllegalArgumentException(product + " covers " + relationship + " only up to age " + r.maxAge()
                    + ".");
        }
    }

    static boolean isExtendedFamily(String relationship) {
        String r = relationship.toLowerCase(Locale.ROOT);
        return r.contains("parent") || r.contains("sibling") || r.contains("grand") || r.contains("extended")
                || r.equals("other");
    }

    /**
     * NS-IL04-005: continuing a child past the age limit needs a STUDENT or DISABLED_CHILD rule on the product and
     * the evidence it names. Records the extension and returns its end date.
     */
    public LocalDate recordExtension(String policyRef, String product, long lifeId, LocalDate dateOfBirth, String basis,
            String evidence, String actor) {
        if (basis == null) {
            throw new IllegalArgumentException("Continuing a child past the age limit needs a basis: STUDENT or"
                    + " DISABLED_CHILD, as the product supplies.");
        }
        String type = basis.toUpperCase(Locale.ROOT);
        if (!Set.of("STUDENT", "DISABLED_CHILD").contains(type)) {
            throw new IllegalArgumentException("The basis must be STUDENT or DISABLED_CHILD.");
        }
        Rule r = rule(product, type).orElseThrow(() -> new IllegalArgumentException(product + " has no "
                + type.toLowerCase(Locale.ROOT).replace('_', ' ') + " rule, so the cover cannot continue on that basis."
                + " Cease the cover."));
        if (evidence == null || evidence.length() < 5) {
            throw new IllegalArgumentException("Record the evidence seen" + (r.evidence() == null ? "" : " (" + r.evidence()
                    + ")") + ".");
        }
        LocalDate until = r.maxAge() == null || dateOfBirth == null ? LocalDate.of(9999, 12, 31)
                : dateOfBirth.plusYears(r.maxAge());
        jdbc.update("insert into pol_life_extension (policy_ref, life_id, rule_type, valid_until, evidence, recorded_by,"
                        + " recorded_at) values (?, ?, ?, ?, ?, ?, ?)", policyRef, lifeId, type, until,
                evidence.length() > 300 ? evidence.substring(0, 300) : evidence, actor, LocalDateTime.now());
        return until;
    }

    /** The life's recorded extensions, newest first. */
    public List<Map<String, Object>> extensions(long lifeId) {
        return jdbc.queryForList("select rule_type, valid_until, evidence, recorded_by, recorded_at from"
                + " pol_life_extension where life_id = ? order by id desc", lifeId).stream().map(r -> {
                    Map<String, Object> v = new LinkedHashMap<>();
                    r.forEach((k, val) -> v.put(k.toLowerCase(Locale.ROOT), val));
                    return v;
                }).toList();
    }

    /** NS-IL04-005: a stillbirth is claimable only where the product supplies the rule; returns the share of cover. */
    public BigDecimal stillbirthShare(String product) {
        return rule(product, "STILLBIRTH").map(Rule::coverPercent).orElseThrow(() -> new IllegalArgumentException(
                product + " does not cover stillbirth."));
    }

    private static Rule rule(Map<String, Object> r) {
        Object age = col(r, "max_age");
        Object pct = col(r, "cover_percent");
        Object rels = col(r, "relationships");
        return new Rule((String) col(r, "product"), (String) col(r, "rule_type"),
                age == null ? null : ((Number) age).intValue(),
                pct == null ? null : new BigDecimal(pct.toString()), (String) col(r, "evidence"),
                rels == null ? List.of() : Arrays.stream(rels.toString().split(",")).map(String::trim)
                        .filter(s -> !s.isEmpty()).toList(),
                (String) col(r, "description"), Boolean.TRUE.equals(col(r, "active")));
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

    /** Not found helper for controllers. */
    static NotFoundException missing(String what) {
        return new NotFoundException(what + " not found");
    }
}
