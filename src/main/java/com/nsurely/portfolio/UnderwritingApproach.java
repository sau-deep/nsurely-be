package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import java.util.Locale;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * NS-16: the underwriting approach the released product configuration sets for a product and plan. A configuration
 * whose approach is "Manual review" sends every application on that plan to an underwriter; the automatic rules may
 * still add reasons and ask for evidence, but they never accept such an application themselves.
 *
 * <p>The configuration is the one that released the plan (its published tier), else the newest active configuration
 * of the product. A product released before configurations existed has none, and its rule set alone applies.
 */
@Component
public class UnderwritingApproach {

    public static final String MANUAL_REVIEW = "Manual review";

    /** The released configuration's approach and evidence limit for one product plan. */
    public record Approach(String configRef, int configVersion, String underwriting, Integer maxCoverWithoutEvidence) {

        public boolean manualReview() {
            return underwriting != null && MANUAL_REVIEW.toLowerCase(Locale.ROOT)
                    .equals(underwriting.trim().toLowerCase(Locale.ROOT));
        }

        /** "CFG-005 v3": the configuration and version the approach was read from. */
        public String label() {
            return configRef + " v" + configVersion;
        }
    }

    private final EntityManager em;
    private final ObjectMapper mapper;

    public UnderwritingApproach(EntityManager em, ObjectMapper mapper) {
        this.em = em;
        this.mapper = mapper;
    }

    /** The approach for {@code product} and its plan {@code tier} (null when the application has no plan). */
    public Optional<Approach> of(String product, String tier) {
        if (product == null || product.isBlank()) {
            return Optional.empty();
        }
        ProductConfiguration row = null;
        if (tier != null && !tier.isBlank()) {
            row = em.createQuery("select c from ProductConfiguration c, CoverTier t where c.publishedTierId = t.id"
                            + " and t.product.name = :product and t.name = :tier and c.status = :active"
                            + " order by c.id desc", ProductConfiguration.class)
                    .setParameter("product", product).setParameter("tier", tier.trim())
                    .setParameter("active", ProductRelease.ACTIVE).setMaxResults(1)
                    .getResultStream().findFirst().orElse(null);
        }
        if (row == null) {
            // A configuration that released one plan governs that plan only; a product-level one has no plan of its own.
            row = em.createQuery("select c from ProductConfiguration c where c.status = :active and"
                            + " c.publishedTierId is null and (c.catalogueProduct = :product"
                            + " or (c.catalogueProduct is null and c.name = :product)) order by c.id desc",
                            ProductConfiguration.class)
                    .setParameter("product", product).setParameter("active", ProductRelease.ACTIVE).setMaxResults(1)
                    .getResultStream().findFirst().orElse(null);
        }
        if (row == null) {
            return Optional.empty();
        }
        ObjectNode rules = ProductRules.parse(mapper, row.getRules());
        return Optional.of(new Approach(row.getRef(), row.getVersionNo(), row.getUnderwriting(),
                ProductRules.intRule(rules, "maxCoverWithoutEvidence")));
    }
}
