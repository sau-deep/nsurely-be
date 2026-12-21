package com.nsurely.portfolio;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsurely.common.Money;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.rating.RateTableService;
import com.nsurely.reference.RelationshipType;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stored, versioned quotes (NS-IL01-001/004, NS-SH03-003/005). A quote keeps the inputs it was priced from, the rate
 * version, the calculation trace and an input hash, so the same price can be replayed later. It can be accepted
 * while valid; after that, or when the facts change, a re-quote makes the next version, shows what changed and needs
 * a fresh acceptance. Nothing here creates cover; issue uses the accepted version as it stands.
 */
@Service
public class QuoteService {

    /** The pricing logic's own version, stamped on every trace (NS-SH03-005). */
    static final String SERVICE_VERSION = "nsurely-pricing/2026.11";

    /** A priced offer for one set of inputs: the tier, every life priced (main insured first) and the price. */
    public record PricedOffer(CoverTier tier, List<RateTableService.LifeToPrice> lives,
            Optional<RateTableService.PolicyPrice> price) {

        List<RateTableService.PricedLife> lines() {
            return price.map(RateTableService.PolicyPrice::lines).orElse(List.of());
        }

        BigDecimal premium() {
            return price.map(RateTableService.PolicyPrice::monthlyTotal)
                    .orElse(BigDecimal.valueOf(tier.getPremium()).setScale(2, java.math.RoundingMode.HALF_UP));
        }
    }

    private final EntityManager em;
    private final ObjectMapper mapper;
    private final ReferenceNumbers references;
    private final RateTableService rates;
    private final Outbox outbox;
    private final int validityDays;
    /** NS-IL01-001: every quote names the approved product terms (wording included) it was priced under. */
    private final ProductTerms terms;

    public QuoteService(EntityManager em, ObjectMapper mapper, ReferenceNumbers references, RateTableService rates,
            Outbox outbox, @Value("${nsurely.quotes.validity-days:30}") int validityDays, ProductTerms terms) {
        this.terms = terms;
        this.em = em;
        this.mapper = mapper;
        this.references = references;
        this.rates = rates;
        this.outbox = outbox;
        this.validityDays = validityDays;
    }

    // ── recording ────────────────────────────────────────────────────────────────────────────────

    /** The first version of a new quote, priced today. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote record(CustomerAccount customer, String product, PricedOffer offer, String actor) {
        Quote quote = build(references.next("QTE-", 6, () -> 0L), 1, customer, product, offer, actor);
        em.persist(quote);
        return quote;
    }

    /**
     * The next version of {@code previous}, priced again from the current facts and rates. What changed is recorded
     * on it; an unaccepted earlier version is superseded and stays readable (AT-IL01-01).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote revise(Quote previous, CustomerAccount customer, PricedOffer offer, String actor) {
        Quote latest = latest(previous.getRef());
        if (latest.getVersionNo() != previous.getVersionNo()) {
            throw new ConflictException(previous.getRef() + " already has version " + latest.getVersionNo()
                    + "; re-quote from the latest version.");
        }
        Quote next = build(previous.getRef(), previous.getVersionNo() + 1, customer, previous.getProduct(), offer, actor);
        next.differences(differences(previous, next));
        if (previous.getApplicationRef() != null) {
            next.linkApplication(previous.getApplicationRef());
        }
        if (Quote.QUOTED.equals(previous.getStatus())) {
            previous.supersede();
        }
        em.persist(next);
        return next;
    }

    /**
     * The customer accepts the latest version while it is valid (NS-IL01-004). A superseded or expired version
     * cannot be accepted: the caller re-quotes and the customer accepts the revised offer instead.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote accept(String ref, Integer version, String actor, String note) {
        Quote quote = latest(ref);
        if (version != null && version != quote.getVersionNo()) {
            throw new ConflictException(ref + " version " + version + " was replaced by version "
                    + quote.getVersionNo() + "; accept the latest offer.");
        }
        if (!Quote.QUOTED.equals(quote.getStatus())) {
            throw new ConflictException(ref + " version " + quote.getVersionNo() + " is already "
                    + quote.getStatus().toLowerCase(java.util.Locale.ROOT) + ".");
        }
        if (quote.isExpired(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException(ref + " expired on " + quote.getValidUntil()
                    + ". Re-quote it, show the customer what changed, and accept the revised offer.");
        }
        quote.accept(actor, note);
        publishAccepted(quote, actor);
        return quote;
    }

    // ── underwriting terms on the price (NS-IL02-005, AT-IL02-02) ────────────────────────────────

    /**
     * The applicant accepted an underwriting offer that changes the premium: the next version of the quote carries
     * that premium, with the loading, the case and the offer on its trace, and is recorded as accepted. Each accepted
     * offer is its own version, so the price trace always matches what the policy will be issued at. Returns the
     * latest version unchanged when its premium already is the offer's.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote underwritten(String ref, BigDecimal basePremium, BigDecimal premium, BigDecimal loadingPercent,
            String caseRef, int offerVersion, String actor, String note) {
        Quote latest = latest(ref);
        if (latest.getPremium().compareTo(premium) == 0 && underwriting(latest) != null) {
            return latest;
        }
        Quote base = priced(ref);
        ObjectNode trace = (ObjectNode) read(base.getTraceJson()).deepCopy();
        ObjectNode uw = trace.putObject("underwriting");
        uw.put("caseRef", caseRef);
        uw.put("offerVersion", offerVersion);
        uw.put("basePremium", basePremium.toPlainString());
        if (loadingPercent != null) {
            uw.put("loadingPercent", loadingPercent.stripTrailingZeros().toPlainString());
        }
        uw.put("premium", premium.toPlainString());
        uw.put("step", "Underwriting offer v" + offerVersion + " on " + caseRef
                + (loadingPercent == null ? "" : ": loading " + loadingPercent.stripTrailingZeros().toPlainString()
                + "% on " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(basePremium)) + " → " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(premium));
        trace.put("premium", premium.toPlainString());
        Quote next = new Quote(latest, latest.getVersionNo() + 1, premium, write(trace),
                sha256(base.getInputsJson() + "|" + base.getRateVersion() + "|" + caseRef + "#" + offerVersion), actor);
        next.differences("Premium " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(latest.getPremium()) + " → " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(premium)
                + " (underwriting offer v" + offerVersion + " on " + caseRef + ")");
        next.accept(actor, clip("Underwriting offer v" + offerVersion + " accepted: " + note, 300));
        em.persist(next);
        // OfferAccepted for this acceptance is published by underwriting, with the case and this version.
        return next;
    }

    /**
     * Underwriting was reopened: the terms the applicant accepted no longer stand, so the price goes back to the
     * version priced before them, as a new accepted version. Returns null when no underwriting terms were on it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Quote withdrawUnderwriting(String ref, String caseRef, String actor, String reason) {
        Quote latest = latest(ref);
        if (underwriting(latest) == null) {
            return null;
        }
        Quote base = priced(ref);
        Quote next = new Quote(latest, latest.getVersionNo() + 1, base.getPremium(), base.getTraceJson(),
                base.getInputHash(), actor);
        next.differences("Premium " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(latest.getPremium()) + " → " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(base.getPremium())
                + " (underwriting on " + caseRef + " reopened; its offer terms are withdrawn)");
        next.accept(actor, clip("Price before underwriting terms, reinstated when " + caseRef + " was reopened: "
                + reason, 300));
        em.persist(next);
        return next;
    }

    /** The newest version priced from the rates alone, without underwriting terms. */
    private Quote priced(String ref) {
        return versions(ref).stream().filter(q -> underwriting(q) == null).findFirst()
                .orElseThrow(() -> new IllegalStateException(ref + " has no priced version"));
    }

    private JsonNode underwriting(Quote quote) {
        JsonNode uw = read(quote.getTraceJson()).get("underwriting");
        return uw == null || uw.isNull() ? null : uw;
    }

    private void publishAccepted(Quote quote, String actor) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("quoteRef", quote.getRef());
        data.put("version", quote.getVersionNo());
        data.put("customerRef", quote.getCustomerRef());
        data.put("product", quote.getProduct());
        data.put("premium", quote.getPremium().toPlainString());
        data.put("rateVersion", quote.getRateVersion());
        outbox.publish(Events.OFFER_ACCEPTED, quote.getRef(), data, actor);
    }

    private static String clip(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * Issue may use only an accepted, still-valid offer (NS-SH03-003, AT-IL01-01). An expired one needs a re-quote
     * and a fresh acceptance first, even if the rates have not moved.
     */
    public Quote requireIssuable(String ref, Integer version) {
        Quote quote = version == null ? latest(ref) : version(ref, version);
        Quote latest = latest(ref);
        if (latest.getVersionNo() != quote.getVersionNo()) {
            throw new IllegalArgumentException(ref + " version " + quote.getVersionNo() + " was replaced by version "
                    + latest.getVersionNo() + ". The customer must accept the revised offer before issue.");
        }
        if (!Quote.ACCEPTED.equals(quote.getStatus())) {
            throw new IllegalArgumentException(ref + " version " + quote.getVersionNo() + " has not been accepted."
                    + " Record the customer's acceptance before issue.");
        }
        if (quote.isExpired(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException(ref + " expired on " + quote.getValidUntil() + " and cannot be issued."
                    + " Re-quote it, show the customer what changed, and record their acceptance of the revised offer.");
        }
        return quote;
    }

    /** Ties every version of the quote to the application it was taken up on. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void linkApplication(Quote quote, String applicationRef) {
        versions(quote.getRef()).forEach(q -> q.linkApplication(applicationRef));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void linkPolicy(Quote quote, String policyRef) {
        quote.linkPolicy(policyRef);
    }

    // ── reading ──────────────────────────────────────────────────────────────────────────────────

    public Quote latest(String ref) {
        return em.createQuery("select q from Quote q where q.ref = :ref order by q.versionNo desc", Quote.class)
                .setParameter("ref", ref).setMaxResults(1).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Quote " + ref + " not found"));
    }

    public Quote version(String ref, int version) {
        return em.createQuery("select q from Quote q where q.ref = :ref and q.versionNo = :v", Quote.class)
                .setParameter("ref", ref).setParameter("v", version).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Quote " + ref + " has no version " + version));
    }

    public List<Quote> versions(String ref) {
        List<Quote> all = em.createQuery("select q from Quote q where q.ref = :ref order by q.versionNo desc",
                Quote.class).setParameter("ref", ref).getResultList();
        if (all.isEmpty()) {
            throw new NotFoundException("Quote " + ref + " not found");
        }
        return all;
    }

    /** The latest version of each quote, newest first, optionally for one customer. */
    public List<Quote> latestQuotes(String customerRef) {
        return em.createQuery("select q from Quote q where (:customer is null or q.customerRef = :customer)"
                        + " and q.versionNo = (select max(o.versionNo) from Quote o where o.ref = q.ref)"
                        + " order by q.id desc", Quote.class)
                .setParameter("customer", customerRef == null || customerRef.isBlank() ? null : customerRef)
                .setMaxResults(200).getResultList();
    }

    /** The lives the quote priced, ready to store on an application or policy exactly as quoted. */
    public List<RateTableService.PricedLife> pricedLives(Quote quote) {
        List<RateTableService.PricedLife> lines = new ArrayList<>();
        for (JsonNode line : read(quote.getTraceJson()).path("lines")) {
            RelationshipType relationship = em.createQuery("select r from RelationshipType r"
                            + " where r.relationshipName = :name", RelationshipType.class)
                    .setParameter("name", line.path("relationship").asText()).getResultStream().findFirst()
                    .orElseThrow(() -> new IllegalStateException("Relationship " + line.path("relationship").asText()
                            + " on " + quote.getRef() + " no longer exists"));
            BigDecimal monthly = new BigDecimal(line.path("monthlyPremium").asText());
            lines.add(new RateTableService.PricedLife(relationship, line.path("fullName").asText(),
                    LocalDate.parse(line.path("dateOfBirth").asText()), line.path("age").asInt(),
                    new BigDecimal(line.path("coverAmount").asText()), monthly,
                    line.hasNonNull("bandPremium") ? new BigDecimal(line.path("bandPremium").asText()) : monthly,
                    line.hasNonNull("rating") ? line.path("rating").asText() : null));
        }
        return lines;
    }

    /**
     * Prices the stored inputs again under the stored rate version and date (NS-SH03-005). A flat-tier quote is
     * reproduced from the tier premium it recorded.
     */
    public PortfolioViews.QuoteReplayView replay(Quote quote) {
        JsonNode inputs = read(quote.getInputsJson());
        JsonNode uw = underwriting(quote);
        if (Quote.FLAT_TIER.equals(quote.getPricingMethod())) {
            BigDecimal recorded = loaded(new BigDecimal(read(quote.getTraceJson()).path("flatTierPremium").asText("0")), uw);
            return new PortfolioViews.QuoteReplayView(quote.getRef(), quote.getVersionNo(), quote.getRateVersion(),
                    quote.getPremium(), recorded, recorded.compareTo(quote.getPremium()) == 0,
                    "Flat tier premium recorded on the trace" + (uw == null ? "." : ", with the underwriting loading."));
        }
        CoverTier tier = em.createQuery("select t from CoverTier t where t.product.name = :product and t.name = :tier",
                        CoverTier.class)
                .setParameter("product", inputs.path("product").asText())
                .setParameter("tier", inputs.path("tier").asText())
                .getResultStream().findFirst()
                .orElseThrow(() -> new IllegalStateException("Tier " + inputs.path("tier").asText() + " no longer exists"));
        List<RateTableService.LifeToPrice> lives = new ArrayList<>();
        for (JsonNode life : inputs.path("lives")) {
            lives.add(new RateTableService.LifeToPrice(life.path("relationship").asText(), life.path("fullName").asText(),
                    LocalDate.parse(life.path("dateOfBirth").asText()), profileOf(life.get("rating"))));
        }
        Optional<RateTableService.PolicyPrice> price = rates.priceAtVersion(tier, lives, quote.getPricedOn(),
                quote.getRateVersion());
        BigDecimal replayed = price.map(RateTableService.PolicyPrice::monthlyTotal).map(p -> loaded(p, uw)).orElse(null);
        return new PortfolioViews.QuoteReplayView(quote.getRef(), quote.getVersionNo(), quote.getRateVersion(),
                quote.getPremium(), replayed, replayed != null && replayed.compareTo(quote.getPremium()) == 0,
                replayed == null ? "Rate version " + quote.getRateVersion() + " is no longer on file."
                        : "Re-priced from the stored inputs under " + quote.getRateVersion() + " as of " + quote.getPricedOn() + ".");
    }

    public PortfolioViews.QuoteRecordView view(Quote q) {
        boolean latest = latest(q.getRef()).getVersionNo() == q.getVersionNo();
        return new PortfolioViews.QuoteRecordView(q.getRef(), q.getVersionNo(), latest, q.getCustomerRef(),
                q.getCustomerName(), q.getProduct(), q.getTier(), q.getSumAssured(), q.getPremium(), q.getCurrency(),
                q.getPricingMethod(), q.getRateVersion(), q.getPricedOn(), q.getValidUntil(),
                q.isExpired(com.nsurely.common.BusinessTime.today()), q.getStatus(), q.getInputHash(), q.getServiceVersion(),
                read(q.getTraceJson()), q.getDifferences(), q.getAcceptedBy(), q.getAcceptedAt(),
                q.getAcceptanceNote(), q.getApplicationRef(), q.getPolicyRef(), q.getCreatedBy(), q.getCreatedAt());
    }

    /**
     * D02: the rating details the main insured was priced on in this quote version (gender, tobaccoUser, occupation),
     * or null when the quote was priced without them.
     */
    public JsonNode pricedRating(String ref, Integer version) {
        Quote quote = version == null ? latest(ref) : version(ref, version);
        JsonNode rating = read(quote.getInputsJson()).path("lives").path(0).get("rating");
        return rating == null || rating.isNull() ? null : rating;
    }

    private static com.nsurely.rating.RatingProfile profileOf(JsonNode rating) {
        if (rating == null || rating.isNull() || rating.isMissingNode()) {
            return null;
        }
        return new com.nsurely.rating.RatingProfile(rating.hasNonNull("gender") ? rating.get("gender").asText() : null,
                rating.hasNonNull("tobaccoUser") ? rating.get("tobaccoUser").asBoolean() : null,
                rating.hasNonNull("occupation") ? rating.get("occupation").asText() : null);
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────

    /** A replayed premium with the underwriting loading on the trace, rounded as underwriting rounds it. */
    private static BigDecimal loaded(BigDecimal premium, JsonNode uw) {
        if (uw == null || !uw.hasNonNull("loadingPercent")) {
            return premium;
        }
        BigDecimal hundred = BigDecimal.valueOf(100);
        return premium.multiply(hundred.add(new BigDecimal(uw.get("loadingPercent").asText())))
                .divide(hundred, 2, java.math.RoundingMode.HALF_UP);
    }

    /** NS-17/18: refuse to quote a rate-table plan whose main insured cover is not the plan's cover. */
    @Value("${nsurely.quotes.require-consistent-cover:true}")
    private boolean requireConsistentCover = true;

    /** NS-19: an application submitted on a stored quote names the version reviewed. */
    @Value("${nsurely.new-business.quote-version-required:true}")
    private boolean requireQuoteVersion = true;

    /** NS-17: the released configuration of the plan, stamped on the trace. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private UnderwritingApproach approaches;

    /** NS-SH03-002/005: price components and calculation traces. */
    private ProductControls controls;

    @org.springframework.beans.factory.annotation.Autowired
    void productControls(ProductControls controls) {
        this.controls = controls;
    }

    private Quote build(String ref, int version, CustomerAccount customer, String product, PricedOffer offer,
            String actor) {
        LocalDate today = com.nsurely.common.BusinessTime.today();
        CoverTier tier = offer.tier();
        boolean rated = offer.price().isPresent();
        String rateVersion = rated ? offer.price().get().rateTableVersion()
                : "TIER-" + tier.getId() + "@" + tier.getPremium();

        ObjectNode inputs = mapper.createObjectNode();
        inputs.put("customerRef", customer.getRef());
        inputs.put("product", product);
        inputs.put("tier", tier.getName());
        inputs.put("pricedOn", today.toString());
        ArrayNode lives = inputs.putArray("lives");
        for (RateTableService.LifeToPrice life : offer.lives()) {
            ObjectNode node = lives.addObject();
            node.put("relationship", life.relationship());
            node.put("fullName", life.fullName());
            node.put("dateOfBirth", life.dateOfBirth() == null ? null : life.dateOfBirth().toString());
            // D02: the rating details the life was priced on, so a replay prices the same facts.
            if (life.profile() != null && !life.profile().isEmpty()) {
                ObjectNode rating = node.putObject("rating");
                rating.put("gender", life.profile().gender());
                if (life.profile().tobaccoUser() == null) {
                    rating.putNull("tobaccoUser");
                } else {
                    rating.put("tobaccoUser", life.profile().tobaccoUser());
                }
                rating.put("occupation", life.profile().occupation());
            }
        }

        // NS-IL01-001: only a product with approved terms in force today can be quoted; the version is on the trace.
        ProductVersion terms;
        try {
            terms = this.terms.inForce(product, today);
        } catch (IllegalStateException ex) {
            throw new IllegalArgumentException(product + " cannot be quoted: it has no approved product terms in force"
                    + " today.");
        }
        ObjectNode trace = mapper.createObjectNode();
        trace.put("method", rated ? Quote.RATE_TABLE : Quote.FLAT_TIER);
        ObjectNode productVersion = trace.putObject("productVersion");
        productVersion.put("id", terms.getId());
        productVersion.put("label", terms.getLabel());
        productVersion.put("effectiveFrom", terms.getEffectiveFrom().toString());
        productVersion.put("wordingRef", terms.getWordingRef());
        productVersion.put("waitingPeriodDays", terms.getWaitingPeriodDays());
        // NS-19: the benefits quoted are the product's own approved benefit clauses (a funeral plan quotes its funeral
        // benefit, never a generic death benefit); the plan's description is kept apart as what the plan says of itself.
        ArrayNode benefits = trace.putArray("benefits");
        productBenefits(product, today).forEach(benefits::add);
        if (benefits.isEmpty()) {
            benefits.add(tier.getName() + " cover of " + com.nsurely.common.InsurerCurrency.code() + " "
                    + Money.text(Money.of(tier.getCoverAmount())));
        }
        if (tier.getBenefits() != null && !tier.getBenefits().isBlank()) {
            trace.put("planDescription", tier.getBenefits().trim());
        }
        // NS-17/19: the released plan revision the price comes from: the plan, its cover and its configuration.
        ObjectNode plan = trace.putObject("plan");
        plan.put("tierId", tier.getId());
        plan.put("name", tier.getName());
        plan.put("cover", Money.of(tier.getCoverAmount()).toPlainString());
        if (approaches != null) {
            approaches.of(product, tier.getName()).ifPresent(a -> plan.put("configuration", a.label()));
        }
        requireOneSumAssured(product, tier, offer);
        trace.put("rateVersion", rateVersion);
        trace.put("pricedOn", today.toString());
        offer.price().ifPresent(p -> {
            trace.put("ageBasis", "AGE_" + p.ageBasis());
            if (p.ratingBasis() != null) {
                trace.put("ratingBasis", p.ratingBasis());
            }
        });
        ArrayNode lines = trace.putArray("lines");
        BigDecimal sum = BigDecimal.ZERO;
        for (RateTableService.PricedLife line : offer.lines()) {
            ObjectNode node = lines.addObject();
            node.put("relationship", line.relationship().getRelationshipName());
            node.put("fullName", line.fullName());
            node.put("dateOfBirth", line.dateOfBirth().toString());
            node.put("age", line.age());
            node.put("coverAmount", line.coverAmount().toPlainString());
            node.put("monthlyPremium", line.monthlyPremium().toPlainString());
            String currency = com.nsurely.common.InsurerCurrency.code();
            if (line.rating() == null) {
                node.put("step", "Age " + line.age() + " on " + today + " → band rate " + currency + " " + Money.text(line.monthlyPremium()));
            } else {
                node.put("bandPremium", line.bandPremium().toPlainString());
                node.put("rating", line.rating());
                node.put("step", "Age " + line.age() + " on " + today + " → band rate " + currency + " "
                        + Money.text(line.bandPremium()) + "; " + line.rating() + " → " + currency + " "
                        + Money.text(line.monthlyPremium()));
            }
            sum = sum.add(line.monthlyPremium());
        }
        if (rated) {
            trace.put("sumOfLines", sum.toPlainString());
            trace.put("rounding", "Sum of the lines, rounded half-up to 2 decimal places");
        } else {
            trace.put("flatTierPremium", offer.premium().toPlainString());
            trace.put("rounding", "Flat tier premium; no rating factors");
        }
        // NS-SH03-002: discounts, fees and taxes are part of the one calculation, with their lines on the trace.
        BigDecimal premium = offer.premium();
        if (controls != null) {
            ProductControls.AppliedPrice priced = controls.apply(product, null, offer.premium(), today);
            if (!priced.lines().isEmpty()) {
                premium = priced.premium();
                trace.put("riskPremium", offer.premium().toPlainString());
                trace.set("priceComponents", mapper.valueToTree(priced.lines()));
                Map<String, Object> traced = new java.util.LinkedHashMap<>();
                traced.put("riskPremium", offer.premium().toPlainString());
                traced.put("lines", priced.lines());
                controls.trace("PRICE_COMPONENTS", ref, "PREMIUM", traced, premium,
                        "Risk premium " + offer.premium().toPlainString() + " with " + priced.lines().size()
                                + " component(s) = " + premium.toPlainString(), actor);
            }
        }
        trace.put("premium", premium.toPlainString());
        trace.put("serviceVersion", SERVICE_VERSION);

        String inputsJson = write(inputs);
        return new Quote(ref, version, customer, product, tier.getName(), Money.of(tier.getCoverAmount()),
                premium, rated ? Quote.RATE_TABLE : Quote.FLAT_TIER, rateVersion, today,
                today.plusDays(validityDays), inputsJson, write(trace), sha256(inputsJson + "|" + rateVersion),
                SERVICE_VERSION, actor);
    }

    /** The titles of the product's approved benefit clauses in force on {@code on}, one per clause. */
    private List<String> productBenefits(String product, LocalDate on) {
        List<String> titles = new ArrayList<>();
        java.util.Set<String> clauses = new java.util.HashSet<>();
        for (Object row : em.createNativeQuery("select record_ref, title from doc_wording where product = ?1"
                        + " and clause_type = 'BENEFIT' and status = 'APPROVED'"
                        + " and (effective_from is null or effective_from <= ?2) order by record_ref, version_no desc")
                .setParameter(1, product).setParameter(2, on).getResultList()) {
            Object[] cols = (Object[]) row;
            if (clauses.add(String.valueOf(cols[0])) && cols[1] != null && !cols[1].toString().isBlank()) {
                titles.add(cols[1].toString().trim());
            }
        }
        return titles;
    }

    /**
     * NS-17/18: one sum assured everywhere. A rate-table plan prices the main insured for a cover; when that is not
     * the plan's cover, the policy, its covered life and any claim would each show a different amount, so the plan
     * is not quoted until its cover and its rates agree (the cover reconciliation report lists such plans).
     */
    void requireOneSumAssured(String product, CoverTier tier, PricedOffer offer) {
        if (!requireConsistentCover || offer.price().isEmpty()) {
            return;
        }
        BigDecimal plan = Money.of(tier.getCoverAmount());
        String rateVersion = offer.price().get().rateTableVersion();
        for (RateTableService.PricedLife line : offer.lines()) {
            if (line.relationship() != null && line.relationship().isSelfRelationship()) {
                if (line.coverAmount() == null) {
                    break;
                }
                if (line.coverAmount().compareTo(plan) != 0) {
                    throw new IllegalArgumentException(product + " " + tier.getName() + " is on sale with cover "
                            + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(plan) + ", but "
                            + rateVersion + " prices the main insured for "
                            + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(line.coverAmount())
                            + ". It cannot be quoted until the plan's cover and its rates agree.");
                }
                return;
            }
        }
        // Fails closed: a rated offer that prices no main insured (or no cover for them) has no sum assured to agree.
        throw new IllegalArgumentException(product + " " + tier.getName() + " priced on " + rateVersion
                + " has no cover for the main insured. It cannot be quoted until its rates price the main insured.");
    }

    /**
     * NS-18: issue copies the accepted quote onto the policy and its covered lives, so a quote whose main insured was
     * priced for another cover than its sum assured (quoted before this check) is refused at issue, never issued with
     * two amounts. It is re-quoted once the plan's cover and rates agree.
     */
    public void requireOneSumAssured(Quote quote) {
        if (!requireConsistentCover) {
            return;
        }
        for (RateTableService.PricedLife life : pricedLives(quote)) {
            if (life.relationship().isSelfRelationship()) {
                if (life.coverAmount().compareTo(quote.getSumAssured()) != 0) {
                    throw new IllegalArgumentException(quote.getRef() + " v" + quote.getVersionNo() + " quotes cover of "
                            + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(quote.getSumAssured())
                            + " but prices the main insured for " + com.nsurely.common.InsurerCurrency.code() + " "
                            + Money.text(life.coverAmount()) + ". It cannot be issued: correct the plan or its rates,"
                            + " re-quote, and record the applicant's acceptance of the revised offer.");
                }
                return;
            }
        }
        // Fails closed: a rate-table quote whose stored lives price no main insured is not issued. A flat-priced quote
        // stores no per-life lines; its sum assured is the plan's cover.
        if (Quote.RATE_TABLE.equals(quote.getPricingMethod())) {
            throw new IllegalArgumentException(quote.getRef() + " v" + quote.getVersionNo() + " prices no main insured,"
                    + " so its cover cannot be checked against its sum assured. It cannot be issued: re-quote it and"
                    + " record the applicant's acceptance of the revised offer.");
        }
    }

    /**
     * NS-19: the quote an application is submitted on, named by reference and version. It must be the latest version,
     * still valid, for this customer and not yet taken up: a replaced version is a stale offer the user must review
     * again (409), never silently swapped for the newer price.
     */
    public Quote requireCurrent(String ref, Integer version, String customerRef) {
        if (version == null && requireQuoteVersion) {
            throw new IllegalArgumentException("Name the quote version the applicant reviewed (quoteVersion) with "
                    + ref + ".");
        }
        Quote latest = latest(ref);
        if (version != null && version.intValue() != latest.getVersionNo()) {
            throw new ConflictException(ref + " version " + version + " was replaced by version "
                    + latest.getVersionNo() + ". Review the revised offer with the applicant before submitting.");
        }
        if (!latest.getCustomerRef().equals(customerRef)) {
            throw new IllegalArgumentException(ref + " was quoted for another customer.");
        }
        if (latest.getApplicationRef() != null) {
            throw new ConflictException(ref + " was already taken up on " + latest.getApplicationRef() + ".");
        }
        if (!Quote.QUOTED.equals(latest.getStatus()) && !Quote.ACCEPTED.equals(latest.getStatus())) {
            throw new ConflictException(ref + " version " + latest.getVersionNo() + " is "
                    + latest.getStatus().toLowerCase(java.util.Locale.ROOT) + ".");
        }
        if (latest.isExpired(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException(ref + " expired on " + latest.getValidUntil()
                    + ". Re-quote it and review the revised offer with the applicant.");
        }
        return latest;
    }

    /** What a revised offer changes, in words: premium, rate version and each life's age or rate. */
    private String differences(Quote before, Quote after) {
        List<String> changes = new ArrayList<>();
        if (before.getPremium().compareTo(after.getPremium()) != 0) {
            changes.add("Premium " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(before.getPremium()) + " → " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(after.getPremium()));
        }
        if (!before.getRateVersion().equals(after.getRateVersion())) {
            changes.add("Rates " + before.getRateVersion() + " → " + after.getRateVersion());
        }
        if (before.getSumAssured().compareTo(after.getSumAssured()) != 0) {
            changes.add("Cover " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(before.getSumAssured()) + " → " + com.nsurely.common.InsurerCurrency.code() + " " + Money.text(after.getSumAssured()));
        }
        JsonNode oldLines = read(before.getTraceJson()).path("lines");
        JsonNode newLines = read(after.getTraceJson()).path("lines");
        for (int i = 0; i < Math.max(oldLines.size(), newLines.size()); i++) {
            JsonNode o = oldLines.path(i);
            JsonNode n = newLines.path(i);
            String who = (n.isMissingNode() ? o : n).path("fullName").asText();
            if (o.isMissingNode()) {
                changes.add(who + " added");
            } else if (n.isMissingNode()) {
                changes.add(who + " removed");
            } else {
                String oldRating = o.path("rating").asText("");
                String newRating = n.path("rating").asText("");
                boolean rated = !oldRating.equals(newRating);
                if (rated || o.path("age").asInt() != n.path("age").asInt()
                        || new BigDecimal(o.path("monthlyPremium").asText()).compareTo(new BigDecimal(n.path("monthlyPremium").asText())) != 0) {
                    changes.add(who + ": age " + o.path("age").asInt() + " → " + n.path("age").asInt()
                            + (rated ? ", rating " + (oldRating.isEmpty() ? "none" : oldRating) + " → "
                                    + (newRating.isEmpty() ? "none" : newRating) : "")
                            + ", " + com.nsurely.common.InsurerCurrency.code() + " "
                            + Money.text(new BigDecimal(o.path("monthlyPremium").asText())) + " → " + com.nsurely.common.InsurerCurrency.code() + " "
                            + Money.text(new BigDecimal(n.path("monthlyPremium").asText())));
                }
            }
        }
        String text = changes.isEmpty() ? "No change to the price or rates; a new validity period only." : String.join("; ", changes);
        return text.length() <= 2000 ? text : text.substring(0, 2000);
    }

    private JsonNode read(String json) {
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("A stored quote record cannot be read", ex);
        }
    }

    private String write(JsonNode node) {
        try {
            String json = mapper.writeValueAsString(node);
            if (json.length() > 4000) {
                throw new IllegalArgumentException("Too many lives to quote at once.");
            }
            return json;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
