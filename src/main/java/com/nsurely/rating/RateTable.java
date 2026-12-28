package com.nsurely.rating;

import com.nsurely.portfolio.CoverTier;
import com.nsurely.portfolio.InsuranceProduct;
import com.nsurely.portfolio.ProductConfiguration;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/**
 * The rate table for one product plan (cover tier); its prices live in immutable versions. SCRUM-48: a table may be
 * created for the plan of a product configuration that is not released yet (a new product, or a new plan of one). It
 * then has no catalogue product or plan, only that configuration, until the release that puts the plan on sale binds it.
 */
@Entity
@Table(name = "ins_rate_table")
public class RateTable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "record_ref", nullable = false, unique = true, length = 20)
    private String ref;

    /** Null while the table prices a plan that is not released yet (SCRUM-48). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id")
    private InsuranceProduct product;

    /** Null while the table prices a plan that is not released yet (SCRUM-48). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "tier_id")
    private CoverTier tier;

    /**
     * SCRUM-48: the product configuration whose plan the table was created for before that plan was released. It
     * stays recorded after the release binds the table to the plan.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "draft_config_id", updatable = false)
    private ProductConfiguration draftConfiguration;

    @Column(nullable = false)
    private boolean active = true;

    /** NS-09: the currency the premiums and cover are in (the installation's). */
    @Column(nullable = false, length = 3, updatable = false)
    private String currency = "BWP";

    /** NS-09: the main insured cover the table is priced for, declared when it was created. */
    @Column(name = "cover_basis", precision = 12, scale = 2, updatable = false)
    private java.math.BigDecimal coverBasis;

    @Column(name = "created_by", length = 100, updatable = false)
    private String createdBy;

    @Column(name = "created_at", updatable = false)
    private java.time.LocalDateTime createdAt;

    protected RateTable() {
    }

    /** NS-09: a new table for one product plan; its rates come in the first draft, created with it. */
    RateTable(String ref, InsuranceProduct product, CoverTier tier, String currency, java.math.BigDecimal coverBasis,
            String createdBy) {
        this.ref = ref;
        this.product = product;
        this.tier = tier;
        this.currency = currency;
        this.coverBasis = coverBasis;
        this.createdBy = createdBy;
        this.createdAt = java.time.LocalDateTime.now();
    }

    /** SCRUM-48: a new table for the plan of an unreleased product configuration; its release binds it to the plan. */
    RateTable(String ref, ProductConfiguration draftConfiguration, String currency, java.math.BigDecimal coverBasis,
            String createdBy) {
        this(ref, null, null, currency, coverBasis, createdBy);
        this.draftConfiguration = draftConfiguration;
    }

    public Long getId() {
        return id;
    }

    public String getRef() {
        return ref;
    }

    public InsuranceProduct getProduct() {
        return product;
    }

    public CoverTier getTier() {
        return tier;
    }

    public boolean isActive() {
        return active;
    }

    /** Whether this table prices its plan: a release decides it (a plan is rated from one table, or flat). */
    void pricesPlan(boolean active) {
        this.active = active;
    }

    public String getCurrency() {
        return currency;
    }

    public java.math.BigDecimal getCoverBasis() {
        return coverBasis;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public java.time.LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** SCRUM-48: the unreleased configuration the table was created for (null for a table made for a plan on sale). */
    public ProductConfiguration getDraftConfiguration() {
        return draftConfiguration;
    }

    /** SCRUM-48: true until a release binds the table to the catalogue plan it prices. */
    public boolean isUnreleasedPlan() {
        return tier == null;
    }

    /** The product the table prices: the catalogue product, or the one its unreleased configuration will release. */
    public String getProductName() {
        return product != null ? product.getName() : draftConfiguration.targetProductName();
    }

    /** The plan the table prices: the catalogue plan, or the one its unreleased configuration will release. */
    public String getPlanName() {
        return tier != null ? tier.getName() : draftConfiguration.targetPlanName();
    }

    /**
     * SCRUM-48: the release of the table's configuration put its plan on sale. From now on the table prices that plan
     * like any other plan's table.
     */
    public void bind(InsuranceProduct product, CoverTier tier) {
        if (this.tier != null) {
            throw new IllegalStateException(ref + " already prices " + getTitle() + ".");
        }
        this.product = product;
        this.tier = tier;
    }

    /** "{product} – {plan}", as the demo server titles its rate tables. */
    public String getTitle() {
        return getProductName() + " – " + getPlanName();
    }
}
