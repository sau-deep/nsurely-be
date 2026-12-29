package com.nsurely.credit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.Money;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.credit.CreditRecords.BalanceUpdate;
import com.nsurely.credit.CreditRecords.Lender;
import com.nsurely.credit.CreditRecords.Loan;
import com.nsurely.credit.CreditRecords.Refund;
import com.nsurely.credit.CreditRecords.Rule;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.portfolio.CustomerAccount;
import com.nsurely.portfolio.InsurancePolicy;
import com.nsurely.portfolio.PolicyWorkflow;
import com.nsurely.portfolio.PortfolioService;
import com.nsurely.portfolio.ReferenceNumbers;
import com.nsurely.portfolio.WorkflowHistory;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * IL05 Individual credit life (nsurely NS-IL05-001..006).
 *
 * <p>A loan is registered for a lender and gets its own credit life policy. Cover is active only once the lender has
 * confirmed disbursement and the first premium has been received. The outstanding balance is the lender's figure,
 * taken from referenced balance messages: a repeated message changes nothing, and a stale or conflicting one is kept
 * as an exception that blocks automatic settlement. A claim pays the lender the balance at the event date and any
 * surplus to the estate, and only on a balance that is current. An early settlement closes the cover once and raises
 * at most one refund, worked out by the product's formula.
 */
@Service
public class CreditService {

    public static final String PRODUCT = "Individual Credit";
    static final String OPEN = "OPEN";
    static final String SETTLED = "SETTLED";
    static final String CLAIMED = "CLAIMED";
    static final String CANCELLED = "CANCELLED";
    /** The loan term ran out with the cover still in force: the credit cover ended at term (IL05). */
    static final String EXPIRED = "EXPIRED";
    static final String APPLIED = "APPLIED";
    static final String CONFLICT = "CONFLICT";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final Outbox outbox;
    private final ReferenceNumbers numbers;
    private final EvidenceChain audit;
    private final WorkflowHistory history;
    private final PolicyWorkflow workflow;
    private final PortfolioService portfolio;
    private final ObjectMapper mapper;

    public CreditService(EntityManager em, PlatformSecurityContext security, Outbox outbox, ReferenceNumbers numbers,
            EvidenceChain audit, WorkflowHistory history, PolicyWorkflow workflow, PortfolioService portfolio,
            ObjectMapper mapper) {
        this.em = em;
        this.security = security;
        this.outbox = outbox;
        this.numbers = numbers;
        this.audit = audit;
        this.history = history;
        this.workflow = workflow;
        this.portfolio = portfolio;
        this.mapper = mapper;
    }

    // ── lenders and rules ─────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<CreditViews.LenderView> lenders() {
        user("READ_CREDIT");
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Object[] row : em.createQuery("select l.lenderRef, count(l) from Loan l group by l.lenderRef", Object[].class)
                .getResultList()) {
            counts.put((String) row[0], (Long) row[1]);
        }
        return em.createQuery("select l from Lender l order by l.name", Lender.class).getResultList().stream()
                .map(l -> new CreditViews.LenderView(l.ref, l.name, l.contactEmail, l.active,
                        counts.getOrDefault(l.ref, 0L)))
                .toList();
    }

    /** {name, contactEmail?} */
    @Transactional
    public CreditViews.LenderView addLender(JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        String name = required(body, "name", 150);
        if (em.createQuery("select count(l) from Lender l where lower(l.name) = :n", Long.class)
                .setParameter("n", name.toLowerCase(Locale.ROOT)).getSingleResult() > 0) {
            throw new ConflictException(name + " is already a lender.");
        }
        Lender l = new Lender();
        l.ref = numbers.next("LND-", 4, () -> numbers.highest("Lender", "LND-"));
        l.name = name;
        l.contactEmail = optional(body, "contactEmail");
        l.active = true;
        l.createdBy = user.getUsername();
        l.createdAt = LocalDateTime.now();
        em.persist(l);
        audit.record(user.getUsername(), "Lender registered", "Lender", l.ref, name);
        return new CreditViews.LenderView(l.ref, l.name, l.contactEmail, true, 0);
    }

    @Transactional(readOnly = true)
    public CreditViews.RuleView rule() {
        user("READ_CREDIT");
        return ruleView(productRule());
    }

    /**
     * NS-IL05-002: proposes a change to the credit rule. It is validated now and applied only when someone other than
     * the proposer approves it ({@link #decideRule}); each approved version is kept. Loans already registered keep the
     * premium and benefits they were given.
     */
    @Transactional
    public CreditViews.RuleView updateRule(JsonNode body) {
        AppUser user = user("MANAGE_CREDIT_RULE");
        Rule current = productRule();
        if (current.pendingChange != null) {
            throw new ConflictException("A rule change proposed by " + current.pendingBy + " is waiting for a decision.");
        }
        em.detach(current);
        applyRuleChanges(current, body);
        Rule managed = productRule();
        managed.pendingChange = body.toString();
        managed.pendingBy = user.getUsername();
        managed.pendingAt = LocalDateTime.now();
        audit.record(user.getUsername(), "Credit rule change proposed", "Product", managed.product, body.toString());
        return ruleView(managed);
    }

    /** NS-IL05-002 {approve, note}: someone other than the proposer applies or rejects the pending rule change. */
    @Transactional
    public CreditViews.RuleView decideRule(JsonNode body) {
        AppUser user = user("MANAGE_CREDIT_RULE");
        Rule r = productRule();
        if (r.pendingChange == null) {
            throw new ConflictException("No rule change is waiting for a decision.");
        }
        if (user.getUsername().equalsIgnoreCase(r.pendingBy)) {
            throw new com.nsurely.security.exception.NoAuthorizationException("You proposed this rule change, so someone"
                    + " else decides it.");
        }
        String note = required(body, "note", 300);
        String proposer = r.pendingBy;
        JsonNode change;
        try {
            change = mapper.readTree(r.pendingChange);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
        r.pendingChange = null;
        r.pendingBy = null;
        r.pendingAt = null;
        if (!body.path("approve").asBoolean(false)) {
            audit.record(user.getUsername(), "Credit rule change rejected", "Product", r.product, note);
            return ruleView(r);
        }
        applyRuleChanges(r, change);
        r.versionNo = r.versionNo + 1;
        r.updatedBy = user.getUsername();
        r.updatedAt = LocalDateTime.now();
        CreditRecords.RuleVersion v = new CreditRecords.RuleVersion();
        v.product = r.product;
        v.versionNo = r.versionNo;
        v.changeJson = change.toString();
        v.proposedBy = proposer;
        v.approvedBy = user.getUsername();
        v.approvedAt = r.updatedAt;
        v.note = note;
        em.persist(v);
        audit.record(user.getUsername(), "Credit rule changed", "Product", r.product, "v" + r.versionNo + ": " + note,
                new com.nsurely.audit.evidence.EvidenceChain.Detail("v" + (r.versionNo - 1), "v" + r.versionNo, proposer));
        return ruleView(r);
    }

    private void applyRuleChanges(Rule r, JsonNode body) {
        r.minEntryAge = body.path("minEntryAge").asInt(r.minEntryAge);
        r.maxExitAge = body.path("maxExitAge").asInt(r.maxExitAge);
        r.exceptionExitAge = body.path("exceptionExitAge").asInt(r.exceptionExitAge);
        r.minTermMonths = body.path("minTermMonths").asInt(r.minTermMonths);
        r.maxTermMonths = body.path("maxTermMonths").asInt(r.maxTermMonths);
        r.waitingMonths = body.path("waitingMonths").asInt(r.waitingMonths);
        r.staleBalanceDays = body.path("staleBalanceDays").asInt(r.staleBalanceDays);
        if (optional(body, "ratePerMille") != null) {
            r.ratePerMille = new BigDecimal(optional(body, "ratePerMille")).setScale(4, RoundingMode.HALF_UP);
        }
        if (optional(body, "refundDeductionPercent") != null) {
            r.refundDeductionPercent = new BigDecimal(optional(body, "refundDeductionPercent"))
                    .setScale(2, RoundingMode.HALF_UP);
        }
        if (optional(body, "permanentDisability") != null) {
            r.permanentDisability = optional(body, "permanentDisability").toUpperCase(Locale.ROOT);
        }
        if (optional(body, "coverBasis") != null) {
            r.coverBasis = optional(body, "coverBasis").toUpperCase(Locale.ROOT);
        }
        r.temporaryDisabilityOffered = body.path("temporaryDisabilityOffered").asBoolean(r.temporaryDisabilityOffered);
        r.criticalIllnessOffered = body.path("criticalIllnessOffered").asBoolean(r.criticalIllnessOffered);
        // NS-IL05-002/003/005: entry age, benefit waiting periods and amounts, loadings, valuation and surplus payee.
        r.maxEntryAge = body.path("maxEntryAge").asInt(r.maxEntryAge);
        r.pdWaitingMonths = body.path("pdWaitingMonths").asInt(r.pdWaitingMonths);
        r.tdWaitingMonths = body.path("tdWaitingMonths").asInt(r.tdWaitingMonths);
        r.ciWaitingMonths = body.path("ciWaitingMonths").asInt(r.ciWaitingMonths);
        r.tdBenefitMonths = body.path("tdBenefitMonths").asInt(r.tdBenefitMonths);
        if (optional(body, "tdRatePerMille") != null) {
            r.tdRatePerMille = new BigDecimal(optional(body, "tdRatePerMille")).setScale(4, RoundingMode.HALF_UP);
        }
        if (optional(body, "ciRatePerMille") != null) {
            r.ciRatePerMille = new BigDecimal(optional(body, "ciRatePerMille")).setScale(4, RoundingMode.HALF_UP);
        }
        if (optional(body, "ciBenefitPercent") != null) {
            r.ciBenefitPercent = new BigDecimal(optional(body, "ciBenefitPercent")).setScale(2, RoundingMode.HALF_UP);
        }
        if (optional(body, "valuationBasis") != null) {
            r.valuationBasis = optional(body, "valuationBasis").toUpperCase(Locale.ROOT);
        }
        if (optional(body, "surplusPayee") != null) {
            r.surplusPayee = optional(body, "surplusPayee").toUpperCase(Locale.ROOT);
        }
        if (optional(body, "duplicateCover") != null) {
            r.duplicateCover = optional(body, "duplicateCover").toUpperCase(Locale.ROOT);
            if (!Set.of("ALLOW", "REFUSE_SAME_BORROWER").contains(r.duplicateCover)) {
                throw new com.nsurely.common.exception.InvalidFieldException("duplicateCover",
                        "duplicateCover must be ALLOW or REFUSE_SAME_BORROWER.");
            }
        }
        if (r.maxEntryAge < r.minEntryAge || r.maxEntryAge > r.exceptionExitAge || r.pdWaitingMonths < 0
                || r.tdWaitingMonths < 0 || r.ciWaitingMonths < 0 || r.tdBenefitMonths < 1
                || r.tdRatePerMille.signum() < 0 || r.ciRatePerMille.signum() < 0 || r.ciBenefitPercent.signum() <= 0
                || r.ciBenefitPercent.compareTo(HUNDRED) > 0
                || !Set.of("EVENT_DATE", "NOTIFICATION_DATE").contains(r.valuationBasis)
                || !Set.of("ESTATE", "NOMINATED_BENEFICIARY").contains(r.surplusPayee)) {
            throw new IllegalArgumentException("The benefit rules are not consistent: check the maximum entry age,"
                    + " waiting periods, loadings, critical illness percent, valuation basis (EVENT_DATE or"
                    + " NOTIFICATION_DATE) and surplus payee (ESTATE or NOMINATED_BENEFICIARY).");
        }
        if (r.minEntryAge < 0 || r.minEntryAge > r.maxExitAge || r.maxExitAge > r.exceptionExitAge
                || r.exceptionExitAge > 120 || r.minTermMonths < 1 || r.minTermMonths > r.maxTermMonths
                || r.ratePerMille.signum() <= 0 || r.waitingMonths < 0 || r.staleBalanceDays < 1
                || r.refundDeductionPercent.signum() < 0 || r.refundDeductionPercent.compareTo(HUNDRED) > 0
                || !Set.of("STANDARD", "OPTIONAL").contains(r.permanentDisability)
                || !Set.of("OUTSTANDING_BALANCE", "ORIGINAL_PRINCIPAL").contains(r.coverBasis)) {
            throw new IllegalArgumentException("The rule is not consistent: check the ages, terms, rate, deduction,"
                    + " permanent disability (STANDARD or OPTIONAL) and cover basis (OUTSTANDING_BALANCE or"
                    + " ORIGINAL_PRINCIPAL).");
        }
    }

    // ── loan intake (NS-IL05-001/002/003) ─────────────────────────────────────────────────────────

    /**
     * Registers a loan and opens its credit life policy as an offer: {lenderRef, lenderLoanId, customerRef,
     * principal, termMonths, premiumBasis SINGLE|REGULAR, secured?, pensioner?, permanentDisability?,
     * temporaryDisability?, criticalIllness?, refinancedFrom?}. The same loan sent again returns the first result.
     */
    @Transactional
    public CreditViews.LoanView submit(JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        return view(register(body, user), productRule());
    }

    private Loan register(JsonNode body, AppUser user) {
        Rule rule = productRule();
        Lender lender = lender(required(body, "lenderRef", 20));
        if (!lender.active) {
            throw new IllegalArgumentException(lender.name + " is not an active lender.");
        }
        String lenderLoanId = required(body, "lenderLoanId", 60);
        BigDecimal principal = Money.of(new BigDecimal(required(body, "principal", 20)));
        int term = Integer.parseInt(required(body, "termMonths", 4));
        Optional<Loan> existing = em.createQuery("select l from Loan l where l.lenderRef = :lender"
                        + " and l.lenderLoanId = :id", Loan.class)
                .setParameter("lender", lender.ref).setParameter("id", lenderLoanId).getResultStream().findFirst();
        if (existing.isPresent()) {
            Loan l = existing.get();
            if (l.principal.compareTo(principal) == 0 && l.termMonths == term) {
                return l;
            }
            throw new ConflictException(lender.name + " loan " + lenderLoanId + " is already registered as " + l.ref
                    + " with different terms.");
        }
        if (principal.signum() <= 0) {
            throw new IllegalArgumentException("The principal must be above zero.");
        }
        if (term < rule.minTermMonths || term > rule.maxTermMonths) {
            throw new IllegalArgumentException("The loan term must be " + rule.minTermMonths + "–" + rule.maxTermMonths
                    + " months for " + rule.product + "; this loan runs " + term + ".");
        }
        CustomerAccount borrower = em.createQuery("select c from CustomerAccount c where c.ref = :ref",
                        CustomerAccount.class)
                .setParameter("ref", required(body, "customerRef", 40).toUpperCase(Locale.ROOT)).getResultStream()
                .findFirst().orElseThrow(() -> new NotFoundException("Borrower not found"));
        if (borrower.getDateOfBirth() == null) {
            throw new IllegalArgumentException(borrower.getName() + " has no date of birth on record, so entry and"
                    + " cessation ages cannot be checked.");
        }
        boolean secured = body.path("secured").asBoolean(false);
        boolean pensioner = body.path("pensioner").asBoolean(false);
        LocalDate today = com.nsurely.common.BusinessTime.today();
        int entryAge = Period.between(borrower.getDateOfBirth(), today).getYears();
        int exitAge = Period.between(borrower.getDateOfBirth(), today.plusMonths(term)).getYears();
        int exitLimit = secured || pensioner ? rule.exceptionExitAge : rule.maxExitAge;
        // NS-IL05-002: entry is limited separately from cessation; the secured/pensioner exception extends cessation only.
        if (entryAge < rule.minEntryAge || entryAge > Math.min(rule.maxEntryAge, exitLimit)) {
            throw new IllegalArgumentException(borrower.getName() + " is " + entryAge + "; entry age for "
                    + rule.product + " is " + rule.minEntryAge + "–" + Math.min(rule.maxEntryAge, exitLimit) + ".");
        }
        if (exitAge > exitLimit) {
            throw new IllegalArgumentException("Cover would run until age " + exitAge + ", past the cessation age of "
                    + exitLimit + (secured || pensioner ? " for secured and pensioner loans." : ". Secured and"
                            + " pensioner loans may run to " + rule.exceptionExitAge + "."));
        }
        // NS-IL05-002: cover past the normal cessation age rests on the secured/pensioner exception, which needs the
        // evidence it was granted on (the security or pension document reference).
        String exceptionEvidence = optional(body, "exceptionEvidence");
        if (exitAge > rule.maxExitAge && (exceptionEvidence == null || exceptionEvidence.trim().length() < 5)) {
            throw new com.nsurely.common.exception.InvalidFieldException("exceptionEvidence", "Cover to age " + exitAge
                    + " relies on the " + (secured ? "secured" : "pensioner") + " exception: give the evidence it rests"
                    + " on (exceptionEvidence, e.g. the bond or pension document reference).");
        }
        String basis = optional(body, "premiumBasis") == null ? "REGULAR"
                : optional(body, "premiumBasis").toUpperCase(Locale.ROOT);
        if (!Set.of("SINGLE", "REGULAR").contains(basis)) {
            throw new IllegalArgumentException("premiumBasis must be SINGLE or REGULAR.");
        }
        boolean td = body.path("temporaryDisability").asBoolean(false);
        boolean ci = body.path("criticalIllness").asBoolean(false);
        if (td && !rule.temporaryDisabilityOffered) {
            throw new IllegalArgumentException(rule.product + " does not offer the temporary disability benefit.");
        }
        if (ci && !rule.criticalIllnessOffered) {
            throw new IllegalArgumentException(rule.product + " does not offer the critical illness benefit.");
        }
        // NS-IL05-003: the optional temporary disability and critical illness benefits carry their own loadings.
        BigDecimal rate = rule.ratePerMille.add(td ? rule.tdRatePerMille : BigDecimal.ZERO)
                .add(ci ? rule.ciRatePerMille : BigDecimal.ZERO);
        BigDecimal monthly = principal.multiply(rate).divide(THOUSAND, 2, RoundingMode.HALF_UP);
        BigDecimal single = "SINGLE".equals(basis) ? Money.of(monthly.multiply(BigDecimal.valueOf(term))) : null;

        // NS-IL05-006: where the product refuses duplicate cover, a borrower with open credit life cover gets no second
        // cover unless the new loan refinances the one already covered.
        if ("REFUSE_SAME_BORROWER".equals(rule.duplicateCover) && optional(body, "refinancedFrom") == null) {
            em.createQuery("select x.ref from Loan x where x.customerRef = :c and x.status = :open", String.class)
                    .setParameter("c", borrower.getRef()).setParameter("open", OPEN).getResultStream().findFirst()
                    .ifPresent(openLoan -> {
                        throw new ConflictException(borrower.getName() + " already has open credit life cover on loan "
                                + openLoan + "; the product does not allow a second cover (refinance it instead).");
                    });
        }
        // NS-IL05-001: the interest rate the repayment schedule is worked out on, and the authoritative balance source.
        BigDecimal interestRate = null;
        if (optional(body, "interestRate") != null) {
            try {
                interestRate = new BigDecimal(optional(body, "interestRate")).setScale(4, RoundingMode.HALF_UP);
            } catch (NumberFormatException ex) {
                throw new com.nsurely.common.exception.InvalidFieldException("interestRate",
                        "interestRate is the annual rate in percent, e.g. 18.5.");
            }
            if (interestRate.signum() < 0 || interestRate.compareTo(HUNDRED) > 0) {
                throw new com.nsurely.common.exception.InvalidFieldException("interestRate",
                        "interestRate must be between 0 and 100 percent a year.");
            }
        }
        String balanceSource = optional(body, "balanceSource") == null ? "LENDER_FILE"
                : optional(body, "balanceSource").toUpperCase(Locale.ROOT);
        if (!Set.of("LENDER_FILE", "LENDER_API", "AMORTISATION_SCHEDULE").contains(balanceSource)) {
            throw new com.nsurely.common.exception.InvalidFieldException("balanceSource",
                    "balanceSource must be LENDER_FILE, LENDER_API or AMORTISATION_SCHEDULE.");
        }
        if ("AMORTISATION_SCHEDULE".equals(balanceSource) && interestRate == null) {
            throw new com.nsurely.common.exception.InvalidFieldException("interestRate",
                    "An amortisation schedule as the balance source needs the loan's interest rate.");
        }

        Loan l = new Loan();
        l.interestRate = interestRate;
        l.balanceSource = balanceSource;
        l.ref = numbers.next("LN-", 6, () -> 0);
        l.lenderRef = lender.ref;
        l.lenderLoanId = lenderLoanId;
        l.customerRef = borrower.getRef();
        l.borrowerName = borrower.getName();
        l.product = rule.product;
        l.principal = principal;
        l.termMonths = term;
        l.secured = secured;
        l.pensioner = pensioner;
        l.exceptionEvidence = exceptionEvidence == null ? null : exceptionEvidence.trim();
        l.premiumBasis = basis;
        l.monthlyPremium = monthly;
        l.singlePremium = single;
        // The sign-off is contradictory on permanent disability, so the product rule settles it (NS-IL05-003).
        l.permanentDisability = "STANDARD".equals(rule.permanentDisability)
                || body.path("permanentDisability").asBoolean(false);
        l.temporaryDisability = td;
        l.criticalIllness = ci;
        l.waitingMonths = rule.waitingMonths;
        // NS-IL05-001: the loan keeps the cover basis and benefit waiting periods it was sold with.
        l.coverBasis = rule.coverBasis;
        l.pdWaitingMonths = rule.pdWaitingMonths;
        l.tdWaitingMonths = td ? rule.tdWaitingMonths : null;
        l.ciWaitingMonths = ci ? rule.ciWaitingMonths : null;
        l.status = OPEN;
        l.balance = principal;
        l.refinancedFrom = optional(body, "refinancedFrom");
        l.createdBy = user.getUsername();
        l.createdAt = LocalDateTime.now();

        // The policy is an offer until its first premium arrives; the same loan never opens two policies.
        ObjectNode policy = mapper.createObjectNode();
        policy.put("customerRef", borrower.getRef());
        policy.put("product", rule.product);
        policy.put("amount", principal);
        policy.put("premium", single == null ? monthly : single);
        l.policyRef = portfolio.createLoanPolicy(policy, "LOAN:" + lender.ref + ":" + lenderLoanId).id();
        if (single != null) {
            workflow.policy(l.policyRef).setPremiumFrequency("SINGLE");
        }
        em.persist(l);
        if (l.interestRate != null) {
            schedule(l).forEach(em::persist);
        }
        audit.record(user.getUsername(), "Loan registered", "Loan", l.ref, lender.name + " " + lenderLoanId
                + " · policy " + l.policyRef + " · balance source " + l.balanceSource);
        return l;
    }

    /** {disbursementDate, reference}: the lender's confirmation that the money left. Cover still needs the premium. */
    @Transactional
    public CreditViews.LoanView disburse(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan l = loan(ref);
        requireOpen(l);
        LocalDate date = LocalDate.parse(required(body, "disbursementDate", 10));
        String reference = required(body, "reference", 80);
        if (l.disbursementDate != null) {
            if (reference.equals(l.disbursementReference)) {
                return view(l, productRule());
            }
            throw new ConflictException(ref + " was already disbursed on " + l.disbursementDate + ".");
        }
        if (date.isAfter(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The disbursement date cannot be in the future.");
        }
        l.disbursementDate = date;
        l.disbursementReference = reference;
        balanceRow(l, reference, date, l.principal, APPLIED, "Disbursed", user.getUsername());
        l.balanceAsOf = date;
        Map<String, Object> data = base(l);
        data.put("disbursementDate", date.toString());
        data.put("principal", l.principal);
        data.put("coverActive", "COVER_ACTIVE".equals(statusOf(l, policyOf(l))));
        outbox.publish(Events.LOAN_DISBURSED, l.ref, data, user.getUsername());
        return view(l, productRule());
    }

    // ── balances (NS-IL05-004) ────────────────────────────────────────────────────────────────────

    /** {sourceReference, effectiveDate, balance}: one balance message. Sent again, it changes nothing. */
    @Transactional
    public CreditViews.LoanDetail updateBalance(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan l = loan(ref);
        applyBalance(l, required(body, "sourceReference", 80), LocalDate.parse(required(body, "effectiveDate", 10)),
                Money.of(new BigDecimal(required(body, "balance", 20))), user.getUsername());
        return detail(l);
    }

    /** {batchReference, rows: [{lenderLoanId, effectiveDate, balance}]}: a lender's balance file, row by row. */
    @Transactional
    public CreditViews.BatchResult balanceBatch(String lenderRef, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Lender lender = lender(lenderRef);
        String batch = required(body, "batchReference", 60);
        JsonNode rows = body.get("rows");
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            throw new IllegalArgumentException("rows must list at least one balance.");
        }
        requireFileControls(body, rows);
        List<CreditViews.BatchRow> results = new ArrayList<>();
        int applied = 0;
        int duplicates = 0;
        int conflicts = 0;
        int unknown = 0;
        for (JsonNode row : rows) {
            String id = row.path("lenderLoanId").asText("").trim();
            Loan l = em.createQuery("select l from Loan l where l.lenderRef = :lender and l.lenderLoanId = :id",
                            Loan.class)
                    .setParameter("lender", lender.ref).setParameter("id", id).getResultStream().findFirst()
                    .orElse(null);
            if (l == null) {
                unknown++;
                results.add(new CreditViews.BatchRow(id, "UNKNOWN_LOAN", "No loan with this id for " + lender.name));
                continue;
            }
            try {
                String outcome = applyBalance(l, batch + ":" + id, LocalDate.parse(row.path("effectiveDate").asText()),
                        Money.of(new BigDecimal(row.path("balance").asText())), user.getUsername());
                switch (outcome) {
                    case APPLIED -> applied++;
                    case "DUPLICATE" -> duplicates++;
                    default -> conflicts++;
                }
                results.add(new CreditViews.BatchRow(id, outcome, CONFLICT.equals(outcome) ? l.balanceException : null));
            } catch (RuntimeException ex) {
                conflicts++;
                results.add(new CreditViews.BatchRow(id, "REJECTED", ex.getMessage()));
            }
        }
        audit.record(user.getUsername(), "Balance file processed", "Lender", lender.ref, batch + ": " + applied
                + " applied, " + duplicates + " duplicate, " + conflicts + " held, " + unknown + " unknown");
        return new CreditViews.BatchResult(batch, rows.size(), applied, duplicates, conflicts, unknown, results);
    }

    /** APPLIED, DUPLICATE or CONFLICT. A conflict is stored and flags the loan; it never becomes the balance. */
    private String applyBalance(Loan l, String source, LocalDate effective, BigDecimal balance, String actor) {
        requireOpen(l);
        if (l.disbursementDate == null) {
            throw new IllegalArgumentException(l.ref + " has not been disbursed, so it has no balance to update.");
        }
        if (em.createQuery("select count(b) from LoanBalanceUpdate b where b.loanRef = :ref and b.sourceReference = :s",
                Long.class).setParameter("ref", l.ref).setParameter("s", source).getSingleResult() > 0) {
            return "DUPLICATE";
        }
        String problem = null;
        if (effective.isAfter(com.nsurely.common.BusinessTime.today())) {
            problem = "Balance dated " + effective + " is in the future.";
        } else if (effective.isBefore(l.disbursementDate)) {
            problem = "Balance dated " + effective + " is before disbursement on " + l.disbursementDate + ".";
        } else if (l.balanceAsOf != null && effective.isBefore(l.balanceAsOf)) {
            problem = "Balance dated " + effective + " is older than the balance held as of " + l.balanceAsOf + ".";
        } else if (balance.signum() < 0 || balance.compareTo(l.principal) > 0) {
            problem = "Balance " + Money.text(balance) + " is outside 0 to the principal of " + Money.text(l.principal)
                    + ".";
        }
        if (problem != null) {
            balanceRow(l, source, effective, balance, CONFLICT, problem, actor);
            l.balanceException = problem + " (" + source + ")";
            return CONFLICT;
        }
        balanceRow(l, source, effective, balance, APPLIED, null, actor);
        l.balance = balance;
        l.balanceAsOf = effective;
        Map<String, Object> data = base(l);
        data.put("balance", balance);
        data.put("effectiveDate", effective.toString());
        data.put("sourceReference", source);
        outbox.publish(Events.LOAN_BALANCE_UPDATED, l.ref, data, actor);
        return APPLIED;
    }

    /** {note}: clears a balance exception once the lender has confirmed the right figure. */
    @Transactional
    public CreditViews.LoanDetail resolveException(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan l = loan(ref);
        if (l.balanceException == null) {
            throw new ConflictException(ref + " has no balance exception.");
        }
        String note = required(body, "note", 300);
        audit.record(user.getUsername(), "Balance exception resolved", "Loan", ref, l.balanceException + " → " + note);
        l.balanceException = null;
        return detail(l);
    }

    private void balanceRow(Loan l, String source, LocalDate effective, BigDecimal balance, String status, String note,
            String actor) {
        BalanceUpdate b = new BalanceUpdate();
        b.loanRef = l.ref;
        b.sourceReference = source;
        b.effectiveDate = effective;
        b.balance = balance;
        b.status = status;
        b.note = note;
        b.receivedBy = actor;
        b.receivedAt = LocalDateTime.now();
        em.persist(b);
    }

    // ── claims (NS-IL05-005) ──────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public CreditViews.ClaimAssessment assessClaim(String ref, LocalDate eventDate) {
        return assessClaim(ref, eventDate, null);
    }

    /** What a claim for {@code cause} (default death) on {@code eventDate} would pay, before anything is recorded. */
    @Transactional(readOnly = true)
    public CreditViews.ClaimAssessment assessClaim(String ref, LocalDate eventDate, String cause) {
        user("READ_CREDIT");
        Loan l = loan(ref);
        return assess(l, policyOf(l), productRule(), eventDate == null ? com.nsurely.common.BusinessTime.today() : eventDate,
                cause == null || cause.isBlank() ? "DEATH" : cause.trim().toUpperCase(Locale.ROOT));
    }

    private static final String STALE_PREFIX = "no current lender balance: ";

    /**
     * A lender's settlement file (AT-IL05-02): {fileReference, rows: [{lenderLoanId, settlementReference,
     * settlementDate}]}. Each row closes its loan once with at most one refund; the same file sent again closes
     * nothing more. Rows are answered one by one (SETTLED, DUPLICATE, CONFLICT, BLOCKED or UNKNOWN).
     */
    @Transactional
    public CreditViews.BatchResult settlementFile(String lenderRef, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Lender lender = lender(lenderRef);
        String file = required(body, "fileReference", 60);
        JsonNode rows = body.get("rows");
        if (rows == null || !rows.isArray() || rows.isEmpty()) {
            throw new IllegalArgumentException("A settlement file needs at least one row.");
        }
        List<CreditViews.BatchRow> results = new ArrayList<>();
        int settled = 0;
        int duplicates = 0;
        int conflicts = 0;
        int unknown = 0;
        for (JsonNode row : rows) {
            String id = required(row, "lenderLoanId", 60);
            Loan l = em.createQuery("select l from Loan l where l.lenderRef = :lender and l.lenderLoanId = :id", Loan.class)
                    .setParameter("lender", lender.ref).setParameter("id", id).getResultStream().findFirst().orElse(null);
            if (l == null) {
                unknown++;
                String why = "No loan " + id + " is registered for " + lender.name;
                notice(lender.ref, id, null, optional(row, "settlementReference"), file, "UNKNOWN", why);
                results.add(new CreditViews.BatchRow(id, "UNKNOWN", why));
                continue;
            }
            String reference = required(row, "settlementReference", 80);
            if (SETTLED.equals(l.status) && reference.equals(l.settlementReference)) {
                duplicates++;
                results.add(new CreditViews.BatchRow(id, "DUPLICATE", "Already settled under " + reference));
                continue;
            }
            try {
                closeBySettlement(l, reference, LocalDate.parse(required(row, "settlementDate", 10)), user);
                settled++;
                results.add(new CreditViews.BatchRow(id, "SETTLED", "Closed " + l.ref + " (" + file + ")"));
            } catch (ConflictException ex) {
                conflicts++;
                notice(lender.ref, id, l.ref, reference, file, "CONFLICT", ex.getMessage());
                results.add(new CreditViews.BatchRow(id, "CONFLICT", ex.getMessage()));
            } catch (IllegalArgumentException ex) {
                conflicts++;
                notice(lender.ref, id, l.ref, reference, file, "BLOCKED", ex.getMessage());
                results.add(new CreditViews.BatchRow(id, "BLOCKED", ex.getMessage()));
            }
        }
        audit.record(user.getUsername(), "Lender settlement file", "Lender", lender.ref, file + ": " + settled
                + " settled, " + duplicates + " duplicate, " + conflicts + " blocked or conflicting, " + unknown + " unknown");
        return new CreditViews.BatchResult(file, rows.size(), settled, duplicates, conflicts, unknown, results);
    }

    /** Benefits a credit claim can be for; the loan must carry the one claimed (NS-IL05-003). */
    static final List<String> CLAIM_CAUSES = List.of("DEATH", "PERMANENT_DISABILITY", "TEMPORARY_DISABILITY",
            "CRITICAL_ILLNESS");

    static final String CLAIM_PENDING_VERIFICATION = "PENDING_VERIFICATION";
    static final String CLAIM_VERIFIED = "VERIFIED";
    static final String CLAIM_PAID = "PAID";

    /**
     * {eventDate, claimRef?, cause?, accidental?, lenderAccount, surplusPayeeName?, surplusPayeeRelationship?}: fixes
     * who the claim pays and closes the credit policy. Refused without a current balance, for a benefit the loan does
     * not carry, and within that benefit's waiting period unless the event was accidental (critical illness is never
     * accidental). The lender's payment details are then verified by a second person before payment (NS-IL05-005).
     */
    @Transactional(noRollbackFor = CreditManualResolutionException.class)
    public CreditViews.LoanDetail recordClaim(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan l = loan(ref);
        requireOpen(l);
        LocalDate eventDate = LocalDate.parse(required(body, "eventDate", 10));
        String cause = optional(body, "cause") == null ? "DEATH" : optional(body, "cause").toUpperCase(Locale.ROOT);
        if (!CLAIM_CAUSES.contains(cause) || !carries(l, cause)) {
            throw new IllegalArgumentException(ref + " does not cover " + causeLabel(cause) + ". It covers "
                    + CLAIM_CAUSES.stream().filter(c -> carries(l, c)).map(CreditService::causeLabel)
                            .collect(java.util.stream.Collectors.joining(", ")) + ".");
        }
        Rule rule = productRule();
        CreditViews.ClaimAssessment a = assess(l, policyOf(l), rule, eventDate, cause);
        if (!a.coverActiveAtEvent()) {
            throw new IllegalArgumentException(ref + " had no active cover on " + eventDate + ": " + a.notes().get(0));
        }
        if (a.manualResolution()) {
            // AT-IL05-03: no assumed balance. The loan is flagged for the lender to confirm the figure.
            String why = String.join(" ", a.notes());
            l.balanceException = clip("Claim for " + eventDate + " needs a confirmed balance: " + why, 500);
            audit.record(user.getUsername(), "Credit claim routed to manual resolution", "Loan", ref, why);
            throw new CreditManualResolutionException(ref + " cannot be settled automatically: " + why
                    + " It has been routed for manual resolution.");
        }
        boolean accidental = body.path("accidental").asBoolean(false);
        if (a.inWaitingPeriod() && (!accidental || "CRITICAL_ILLNESS".equals(cause))) {
            throw new IllegalArgumentException("The event on " + eventDate + " is within the " + waitingFor(l, cause)
                    + "-month waiting period for " + causeLabel(cause) + (("CRITICAL_ILLNESS".equals(cause))
                            ? ", which an accident does not shorten." : ", when only accidental events are covered."
                            + " Confirm the event was accidental, or the claim is not covered."));
        }
        String lenderAccount = optional(body, "lenderAccount");
        if (lenderAccount == null) {
            // The older contract asked only for a tick; the account is what a second person now verifies.
            if (!body.path("payeeVerified").asBoolean(false)) {
                throw new IllegalArgumentException("Give the lender's account the claim is paid to, for a second person"
                        + " to verify.");
            }
            lenderAccount = l.lenderRef + " loan account " + l.lenderLoanId;
        }
        String surplusName = optional(body, "surplusPayeeName");
        if (a.estateAmount() != null && a.estateAmount().signum() > 0) {
            if ("NOMINATED_BENEFICIARY".equals(rule.surplusPayee) && surplusName == null) {
                throw new IllegalArgumentException("The surplus of " + Money.text(a.estateAmount()) + " goes to the"
                        + " borrower's nominated beneficiary under the product rule: name them.");
            }
            if (surplusName == null) {
                surplusName = "Estate of " + l.borrowerName;
            }
        }
        l.claimRef = optional(body, "claimRef");
        l.claimEventDate = eventDate;
        l.claimCause = cause;
        l.claimAccidental = accidental;
        l.valuationDate = a.valuationDate();
        l.lenderAccount = clip(lenderAccount, 60);
        l.surplusPayeeName = surplusName == null ? null : clip(surplusName, 150);
        l.surplusPayeeRelationship = optional(body, "surplusPayeeRelationship") == null ? null
                : clip(optional(body, "surplusPayeeRelationship"), 60);
        l.claimStatus = CLAIM_PENDING_VERIFICATION;
        l.claimRecordedBy = user.getUsername();
        l.payeeVerifiedBy = null;
        l.payeeVerifiedAt = null;
        l.lenderAmount = a.lenderAmount();
        l.estateAmount = a.estateAmount();
        l.status = CLAIMED;
        Map<String, Object> data = base(l);
        data.put("reason", "CLAIM");
        data.put("cause", cause);
        data.put("eventDate", eventDate.toString());
        data.put("lenderAmount", a.lenderAmount());
        data.put("estateAmount", a.estateAmount());
        outbox.publish(Events.CREDIT_COVER_TERMINATED, l.ref, data, user.getUsername());
        // The claim closes the credit policy too, so no further premium is due on it (test C-28). A death claim ends
        // it for DEATH; any other benefit claim ends it for OTHER, the benefit named in the note.
        InsurancePolicy policy = policyOf(l);
        if (policy != null && PolicyWorkflow.IN_FORCE.contains(policy.getStatus())) {
            workflow.terminate(policy.getRef(), "DEATH".equals(cause) ? "DEATH" : "OTHER", "Credit claim"
                    + (l.claimRef == null ? "" : " " + l.claimRef) + " on loan " + l.lenderLoanId + " for "
                    + causeLabel(cause) + " on " + eventDate, eventDate, user.getUsername());
        }
        audit.record(user.getUsername(), "Credit claim allocated", "Loan", ref, "Lender " + Money.text(a.lenderAmount())
                + ", " + (surplusName == null ? "no surplus" : surplusName + " " + Money.text(a.estateAmount()))
                + "; payee to be verified by a second person");
        return detail(l);
    }

    /** {note}: a second person confirms the lender's payment details and the surplus payee (NS-IL05-005). */
    @Transactional
    public CreditViews.LoanDetail verifyClaimPayee(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan l = loan(ref);
        if (!CLAIM_PENDING_VERIFICATION.equals(l.claimStatus)) {
            throw new ConflictException(ref + " has no claim payee waiting for verification.");
        }
        if (user.getUsername().equalsIgnoreCase(l.claimRecordedBy)) {
            throw new com.nsurely.security.exception.NoAuthorizationException("You recorded this claim, so a second person"
                    + " must verify its payee.");
        }
        String note = required(body, "note", 300);
        if (note.length() < 5) {
            throw new IllegalArgumentException("Say how the payment details were verified.");
        }
        l.claimStatus = CLAIM_VERIFIED;
        l.payeeVerifiedBy = user.getUsername();
        l.payeeVerifiedAt = LocalDateTime.now().withNano(0);
        audit.record(user.getUsername(), "Credit claim payee verified", "Loan", ref, note);
        return detail(l);
    }

    /** {paymentReference}: the verified claim is paid to the lender (and any surplus payee); CreditClaimPaid. */
    @Transactional
    public CreditViews.LoanDetail payClaim(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan l = loan(ref);
        if (CLAIM_PAID.equals(l.claimStatus)) {
            throw new ConflictException(ref + "'s claim is already paid (" + l.claimPaidReference + ").");
        }
        if (!CLAIM_VERIFIED.equals(l.claimStatus)) {
            throw new IllegalArgumentException(ref + "'s claim payee must be verified by a second person before payment.");
        }
        l.claimPaidReference = required(body, "paymentReference", 60);
        l.claimPaidBy = user.getUsername();
        l.claimPaidAt = LocalDateTime.now().withNano(0);
        l.claimStatus = CLAIM_PAID;
        Map<String, Object> data = base(l);
        data.put("claimRef", l.claimRef == null ? "" : l.claimRef);
        data.put("cause", l.claimCause);
        data.put("lenderAmount", l.lenderAmount);
        data.put("surplusAmount", l.estateAmount == null ? BigDecimal.ZERO : l.estateAmount);
        data.put("amount", l.lenderAmount.add(l.estateAmount == null ? BigDecimal.ZERO : l.estateAmount));
        data.put("paymentReference", l.claimPaidReference);
        data.put("product", PRODUCT);
        outbox.publish(Events.CREDIT_CLAIM_PAID, l.ref, data, user.getUsername());
        audit.record(user.getUsername(), "Credit claim paid", "Loan", ref, l.claimPaidReference);
        return detail(l);
    }

    private static boolean carries(Loan l, String cause) {
        return switch (cause) {
            case "DEATH" -> true;
            case "PERMANENT_DISABILITY" -> l.permanentDisability;
            case "TEMPORARY_DISABILITY" -> l.temporaryDisability;
            case "CRITICAL_ILLNESS" -> l.criticalIllness;
            default -> false;
        };
    }

    /** The waiting period the loan was sold with for this benefit (NS-IL05-003). */
    private static int waitingFor(Loan l, String cause) {
        Integer months = switch (cause) {
            case "PERMANENT_DISABILITY" -> l.pdWaitingMonths;
            case "TEMPORARY_DISABILITY" -> l.tdWaitingMonths;
            case "CRITICAL_ILLNESS" -> l.ciWaitingMonths;
            default -> null;
        };
        return months == null ? l.waitingMonths : months;
    }

    private static String causeLabel(String cause) {
        return cause.toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private CreditViews.ClaimAssessment assess(Loan l, InsurancePolicy policy, Rule rule, LocalDate eventDate,
            String cause) {
        List<String> notes = new ArrayList<>();
        LocalDate coverStart = coverStart(l, policy);
        boolean covered = coverStart != null && !eventDate.isBefore(coverStart)
                && !eventDate.isAfter(coverStart.plusMonths(l.termMonths));
        if (coverStart == null) {
            notes.add(l.disbursementDate == null ? "The loan has not been disbursed." : "The first premium has not"
                    + " been received.");
        } else if (!covered) {
            notes.add("Cover ran from " + coverStart + " to " + coverStart.plusMonths(l.termMonths) + ".");
        }
        int waitingMonths = waitingFor(l, cause);
        boolean waiting = covered && eventDate.isBefore(coverStart.plusMonths(waitingMonths));
        if (waiting) {
            notes.add("Within the " + waitingMonths + "-month waiting period for " + causeLabel(cause)
                    + ("CRITICAL_ILLNESS".equals(cause) ? "." : ": only accidental events are covered."));
        }
        // NS-IL05-005: the balance at the product's valuation date (the event, or the day the claim is notified).
        LocalDate valuation = "NOTIFICATION_DATE".equals(rule.valuationBasis) ? com.nsurely.common.BusinessTime.today() : eventDate;
        BalanceUpdate at = em.createQuery("select b from LoanBalanceUpdate b where b.loanRef = :ref and b.status = 'APPLIED'"
                        + " and b.effectiveDate <= :d order by b.effectiveDate desc, b.id desc", BalanceUpdate.class)
                .setParameter("ref", l.ref).setParameter("d", valuation).setMaxResults(1).getResultStream().findFirst()
                .orElse(null);
        boolean manual = false;
        if (at == null) {
            manual = true;
            notes.add("There is no lender balance dated on or before " + valuation + ".");
        } else if (ChronoUnit.DAYS.between(at.effectiveDate, valuation) > rule.staleBalanceDays) {
            manual = true;
            notes.add("The latest lender balance is dated " + at.effectiveDate + ", more than "
                    + rule.staleBalanceDays + " days before " + valuation + ".");
        }
        if (l.balanceException != null) {
            manual = true;
            notes.add("A balance exception is open: " + l.balanceException);
        }
        BigDecimal sumAssured = l.principal;
        BigDecimal balance = at == null ? null : at.balance;
        BigDecimal lender = null;
        BigDecimal estate = null;
        if (!manual && balance != null) {
            String basis = l.coverBasis != null ? l.coverBasis : rule.coverBasis;
            switch (cause) {
                case "TEMPORARY_DISABILITY" -> {
                    // The lender receives level instalments for the benefit period, never more than is owed.
                    BigDecimal instalment = l.principal.divide(BigDecimal.valueOf(l.termMonths), 2, RoundingMode.HALF_UP);
                    lender = instalment.multiply(BigDecimal.valueOf(rule.tdBenefitMonths)).min(balance);
                    estate = Money.of(BigDecimal.ZERO);
                    notes.add("Temporary disability: " + rule.tdBenefitMonths + " instalments of " + Money.text(instalment)
                            + ", at most the balance.");
                }
                case "CRITICAL_ILLNESS" -> {
                    lender = balance.multiply(rule.ciBenefitPercent).divide(HUNDRED, 2, RoundingMode.HALF_UP)
                            .min(sumAssured);
                    estate = Money.of(BigDecimal.ZERO);
                    notes.add("Critical illness: " + rule.ciBenefitPercent.stripTrailingZeros().toPlainString()
                            + "% of the balance.");
                }
                default -> {
                    lender = balance.min(sumAssured);
                    estate = "ORIGINAL_PRINCIPAL".equals(basis) ? sumAssured.subtract(lender) : Money.of(BigDecimal.ZERO);
                }
            }
        }
        return new CreditViews.ClaimAssessment(cause, valuation, eventDate, covered, waiting, sumAssured, balance,
                at == null ? null : at.effectiveDate, manual, lender, estate, notes);
    }

    // ── cover ending without a claim or settlement (IL05 events) ──────────────────────────────────

    /**
     * The credit policy ended for another reason (cancellation, lapse or another termination): the loan's cover ends
     * with it and CreditCoverTerminated is published once. A loan already closed by its claim or settlement, which
     * published its own event, is left alone, so a redelivered event changes nothing.
     */
    @Transactional
    public void coverEndedWithPolicy(String policyRef, String reason, String endedOn, String correlationId) {
        Loan l = loanForPolicy(policyRef);
        if (l == null || !OPEN.equals(l.status)) {
            return;
        }
        InsurancePolicy policy = policyOf(l);
        if (policy == null || !Set.of(PolicyWorkflow.CANCELLED, PolicyWorkflow.EXPIRED, PolicyWorkflow.LAPSED,
                PolicyWorkflow.TERMINATED).contains(policy.getStatus())) {
            return;
        }
        l.status = CANCELLED;
        // NS-IL05-006: a cancellation refunds the unearned single premium by the product's approved formula, the same
        // one early settlement uses (at most one refund per loan; its lineage is the loan and policy).
        LocalDate ended = endedOn == null || endedOn.isBlank() ? com.nsurely.common.BusinessTime.today()
                : LocalDate.parse(endedOn.length() > 10 ? endedOn.substring(0, 10) : endedOn);
        CreditViews.SettlementPreview p = settlement(l, policy, productRule(), ended);
        boolean refunded = em.createQuery("select count(r) from CreditRefund r where r.loanRef = :ref", Long.class)
                .setParameter("ref", l.ref).getSingleResult() > 0;
        if (PolicyWorkflow.CANCELLED.equals(policy.getStatus()) && !refunded && p.refund().signum() > 0) {
            Refund r = new Refund();
            r.ref = numbers.next("RFD-", 6, () -> 0);
            r.loanRef = l.ref;
            r.policyRef = l.policyRef;
            r.borrowerName = l.borrowerName;
            r.amount = p.refund();
            r.formula = "Cancellation on " + ended + ": " + p.formula();
            r.status = "DUE";
            r.requestedBy = WorkflowHistory.SYSTEM;
            r.createdAt = LocalDateTime.now();
            em.persist(r);
            traceRefund(l, p, WorkflowHistory.SYSTEM);
        }
        Map<String, Object> data = base(l);
        data.put("reason", reason == null ? "OTHER" : reason);
        data.put("endedOn", endedOn);
        data.put("refund", PolicyWorkflow.CANCELLED.equals(policy.getStatus()) && !refunded ? p.refund()
                : Money.of(BigDecimal.ZERO));
        outbox.publish(Events.CREDIT_COVER_TERMINATED, l.ref, data, WorkflowHistory.SYSTEM, correlationId);
        audit.record(WorkflowHistory.SYSTEM, "Credit cover ended with its policy", "Loan", l.ref,
                "Policy " + policyRef + " " + policy.getStatus() + " (" + data.get("reason") + ")");
    }

    /**
     * Daily: a loan whose term has run out with its cover still in force ends at term. Its policy is terminated for
     * EXPIRY from the day after the last day of cover, and CreditCoverTerminated is published (reason TERM_EXPIRY).
     */
    @Transactional
    public List<String> endExpiredTerms() {
        LocalDate today = com.nsurely.common.BusinessTime.today();
        List<String> ended = new ArrayList<>();
        for (Loan l : em.createQuery("select l from Loan l where l.status = :open order by l.id", Loan.class)
                .setParameter("open", OPEN).getResultList()) {
            InsurancePolicy policy = policyOf(l);
            LocalDate start = coverStart(l, policy);
            if (start == null || !PolicyWorkflow.IN_FORCE.contains(policy.getStatus())) {
                continue;
            }
            // Cover runs through the last day of the term (as the claim assessment reads it).
            LocalDate lastDay = start.plusMonths(l.termMonths);
            if (!lastDay.isBefore(today)) {
                continue;
            }
            l.status = EXPIRED;
            workflow.terminate(policy.getRef(), "EXPIRY", "Loan " + l.lenderLoanId + " term of " + l.termMonths
                    + " months ended on " + lastDay, lastDay.plusDays(1), WorkflowHistory.SYSTEM);
            Map<String, Object> data = base(l);
            data.put("reason", "TERM_EXPIRY");
            data.put("endedOn", lastDay.plusDays(1).toString());
            outbox.publish(Events.CREDIT_COVER_TERMINATED, l.ref, data, WorkflowHistory.SYSTEM);
            audit.record(WorkflowHistory.SYSTEM, "Credit cover ended at loan term", "Loan", l.ref,
                    "Term of " + l.termMonths + " months ended on " + lastDay);
            ended.add(l.ref);
        }
        return ended;
    }

    // ── early settlement and refunds (NS-IL05-006) ────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public CreditViews.SettlementPreview previewSettlement(String ref, LocalDate date) {
        user("READ_CREDIT");
        Loan l = loan(ref);
        return settlement(l, policyOf(l), productRule(), date == null ? com.nsurely.common.BusinessTime.today() : date);
    }

    /**
     * {settlementReference, settlementDate}: closes the loan and its cover and raises the refund. The same reference
     * sent again returns the first result: one closure and at most one refund (AT-IL05-02).
     */
    @Transactional(noRollbackFor = {CreditManualResolutionException.class, IllegalArgumentException.class,
            ConflictException.class})
    public CreditViews.LoanDetail settle(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan l = loan(ref);
        String reference = required(body, "settlementReference", 80);
        LocalDate date = LocalDate.parse(required(body, "settlementDate", 10));
        try {
            closeBySettlement(l, reference, date, user);
        } catch (ConflictException ex) {
            notice(l.lenderRef, l.lenderLoanId, l.ref, reference, null, "CONFLICT", ex.getMessage());
            throw ex;
        } catch (IllegalArgumentException ex) {
            notice(l.lenderRef, l.lenderLoanId, l.ref, reference, null, "BLOCKED", ex.getMessage());
            throw ex;
        }
        return detail(l);
    }

    /** Refused settlement notices, newest first (IL05 workspace). */
    @Transactional(readOnly = true)
    public List<CreditViews.SettlementNoticeView> settlementNotices() {
        user("READ_CREDIT");
        return em.createQuery("select n from SettlementNotice n order by n.id desc", SettlementNotice.class)
                .setMaxResults(200).getResultStream()
                .map(n -> new CreditViews.SettlementNoticeView(n.getRef(), n.getLenderRef(), n.getLenderLoanId(),
                        n.getLoanRef(), n.getSettlementReference(), n.getFileReference(), n.getOutcome(), n.getReason(),
                        n.getReceivedAt()))
                .toList();
    }

    /** Keeps one notice per lender, loan id, settlement reference and outcome. A repeat of the same file adds nothing. */
    private void notice(String lenderRef, String lenderLoanId, String loanRef, String settlementReference,
            String fileReference, String outcome, String reason) {
        String reference = settlementReference == null ? "" : settlementReference;
        Long existing = em.createQuery("select count(n) from SettlementNotice n where n.lenderRef = :lender"
                        + " and n.lenderLoanId = :loan and n.settlementReference = :reference and n.outcome = :outcome",
                        Long.class)
                .setParameter("lender", lenderRef).setParameter("loan", lenderLoanId)
                .setParameter("reference", reference).setParameter("outcome", outcome).getSingleResult();
        if (existing > 0) {
            return;
        }
        String why = reason == null ? outcome : (reason.length() <= 500 ? reason : reason.substring(0, 500));
        em.persist(new SettlementNotice(numbers.next("SNT-", 5, () -> numbers.highest("SettlementNotice", "SNT-")),
                lenderRef, lenderLoanId, loanRef, reference, fileReference, outcome, why));
    }

    private void closeBySettlement(Loan l, String reference, LocalDate date, AppUser user) {
        if (SETTLED.equals(l.status)) {
            if (reference.equals(l.settlementReference)) {
                return;
            }
            throw new ConflictException(l.ref + " was already settled on " + l.settledOn + " under "
                    + l.settlementReference + ".");
        }
        requireOpen(l);
        InsurancePolicy policy = policyOf(l);
        CreditViews.SettlementPreview p = settlement(l, policy, productRule(), date);
        if (p.blocked() && p.blockedBecause().startsWith(STALE_PREFIX)) {
            // NS-IL05-004: a stale balance is an exception for someone to resolve, not a silent refusal.
            l.balanceException = clip("Settlement " + reference + " on " + date + " needs a current balance: "
                    + p.blockedBecause(), 500);
            audit.record(user.getUsername(), "Settlement routed to manual resolution", "Loan", l.ref, p.blockedBecause());
            throw new CreditManualResolutionException(l.ref + " cannot be settled automatically: " + p.blockedBecause()
                    + " A balance exception has been raised.");
        }
        if (p.blocked()) {
            throw new IllegalArgumentException(l.ref + " cannot be settled automatically: " + p.blockedBecause());
        }
        l.status = SETTLED;
        l.settledOn = date;
        l.settlementReference = reference;
        balanceRow(l, reference, date, Money.of(BigDecimal.ZERO), APPLIED, "Settled early", user.getUsername());
        l.balance = Money.of(BigDecimal.ZERO);
        l.balanceAsOf = date;
        if (policy != null && PolicyWorkflow.IN_FORCE.contains(policy.getStatus())) {
            workflow.terminate(policy.getRef(), "LOAN_SETTLED", "Loan " + l.lenderLoanId + " settled early ("
                    + reference + ")", date, user.getUsername());
        }
        if (p.refund().signum() > 0) {
            Refund r = new Refund();
            r.ref = numbers.next("RFD-", 6, () -> 0);
            r.loanRef = l.ref;
            r.policyRef = l.policyRef;
            r.borrowerName = l.borrowerName;
            r.amount = p.refund();
            r.formula = p.formula();
            r.status = "DUE";
            r.requestedBy = user.getUsername();
            r.createdAt = LocalDateTime.now();
            em.persist(r);
            traceRefund(l, p, user.getUsername());
        }
        Map<String, Object> data = base(l);
        data.put("settledOn", date.toString());
        data.put("settlementReference", reference);
        data.put("refund", p.refund());
        outbox.publish(Events.LOAN_SETTLED, l.ref, data, user.getUsername());
        Map<String, Object> ended = base(l);
        ended.put("reason", "EARLY_SETTLEMENT");
        ended.put("endedOn", date.toString());
        outbox.publish(Events.CREDIT_COVER_TERMINATED, l.ref, ended, user.getUsername());
        audit.record(user.getUsername(), "Loan settled early", "Loan", l.ref, reference + " · refund "
                + Money.text(p.refund()));
    }

    /**
     * {newLenderLoanId, principal, termMonths, settlementReference, premiumBasis?}: settles this loan and registers
     * the new one, which keeps a link back so the lineage is not lost.
     */
    @Transactional
    public CreditViews.LoanView refinance(String ref, JsonNode body) {
        AppUser user = user("MANAGE_CREDIT");
        Loan old = loan(ref);
        // NS-IL05-006: the old loan settles on the date the lender gives (today when none is given).
        LocalDate settledOn = optional(body, "settlementDate") == null ? com.nsurely.common.BusinessTime.today()
                : LocalDate.parse(optional(body, "settlementDate"));
        closeBySettlement(old, required(body, "settlementReference", 80), settledOn, user);
        ObjectNode next = mapper.createObjectNode();
        next.put("lenderRef", old.lenderRef);
        next.put("lenderLoanId", required(body, "newLenderLoanId", 60));
        next.put("customerRef", old.customerRef);
        next.put("principal", required(body, "principal", 20));
        next.put("termMonths", required(body, "termMonths", 4));
        next.put("premiumBasis", optional(body, "premiumBasis") == null ? old.premiumBasis : optional(body, "premiumBasis"));
        next.put("secured", old.secured);
        next.put("pensioner", old.pensioner);
        if (old.exceptionEvidence != null) {
            next.put("exceptionEvidence", old.exceptionEvidence);
        }
        next.put("temporaryDisability", old.temporaryDisability);
        next.put("criticalIllness", old.criticalIllness);
        next.put("permanentDisability", old.permanentDisability);
        next.put("refinancedFrom", old.ref);
        return view(register(next, user), productRule());
    }

    /** NS-SH03-005: calculation traces. */
    private com.nsurely.portfolio.ProductControls controls;

    @org.springframework.beans.factory.annotation.Autowired
    void productControls(com.nsurely.portfolio.ProductControls controls) {
        this.controls = controls;
    }

    /** NS-SH03-005: a refund that is raised is traced with its inputs so it can be replayed. */
    private void traceRefund(Loan l, CreditViews.SettlementPreview p, String actor) {
        if (controls == null || l.singlePremium == null || p.refund().signum() <= 0) {
            return;
        }
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("singlePremium", l.singlePremium.toPlainString());
        in.put("remainingMonths", p.monthsRemaining());
        in.put("termMonths", l.termMonths);
        in.put("deductionPercent", productRule().refundDeductionPercent.toPlainString());
        controls.trace("REFUND", l.ref, "REFUND", in, p.refund(), p.formula(), actor);
    }

    private CreditViews.SettlementPreview settlement(Loan l, InsurancePolicy policy, Rule rule, LocalDate date) {
        LocalDate coverStart = coverStart(l, policy);
        String blocked = null;
        if (l.disbursementDate == null) {
            blocked = "the loan has not been disbursed.";
        } else if (date.isBefore(l.disbursementDate)) {
            blocked = "the settlement date is before disbursement on " + l.disbursementDate + ".";
        } else if (date.isAfter(com.nsurely.common.BusinessTime.today())) {
            blocked = "the settlement date is in the future.";
        } else if (l.balanceException != null) {
            // NS-IL05-004: a stale or conflicting balance blocks automatic settlement.
            blocked = "a balance exception is open (" + l.balanceException + ").";
        } else {
            // NS-IL05-004: an out-of-date balance blocks it too (it is then raised as an exception on settlement).
            BalanceUpdate latest = em.createQuery("select b from LoanBalanceUpdate b where b.loanRef = :ref"
                            + " and b.status = 'APPLIED' and b.effectiveDate <= :d order by b.effectiveDate desc, b.id desc",
                            BalanceUpdate.class)
                    .setParameter("ref", l.ref).setParameter("d", date).setMaxResults(1).getResultStream().findFirst()
                    .orElse(null);
            if (latest == null || ChronoUnit.DAYS.between(latest.effectiveDate, date) > rule.staleBalanceDays) {
                blocked = STALE_PREFIX + (latest == null ? "none is on file" : "the latest is dated "
                        + latest.effectiveDate) + ", more than " + rule.staleBalanceDays + " days before " + date + ".";
            }
        }
        long elapsed = coverStart == null || date.isBefore(coverStart) ? 0 : ChronoUnit.MONTHS.between(coverStart, date);
        // A month of cover that has started is earned.
        if (coverStart != null && date.isAfter(coverStart.plusMonths(elapsed))) {
            elapsed++;
        }
        long remaining = Math.max(0, l.termMonths - elapsed);
        BigDecimal refund = Money.of(BigDecimal.ZERO);
        String formula;
        if ("SINGLE".equals(l.premiumBasis) && coverStart != null && l.singlePremium != null) {
            BigDecimal unearned = l.singlePremium.multiply(BigDecimal.valueOf(remaining))
                    .divide(BigDecimal.valueOf(l.termMonths), 2, RoundingMode.HALF_UP);
            refund = unearned.multiply(HUNDRED.subtract(rule.refundDeductionPercent)).divide(HUNDRED, 2,
                    RoundingMode.HALF_UP);
            formula = "Single premium " + Money.text(l.singlePremium) + " × " + remaining + " of " + l.termMonths
                    + " months unearned = " + Money.text(unearned) + ", less " + rule.refundDeductionPercent
                            .stripTrailingZeros().toPlainString() + "% = " + Money.text(refund) + ".";
        } else {
            formula = "Premiums are paid monthly for the month of cover given, so nothing is unearned.";
        }
        return new CreditViews.SettlementPreview(date, elapsed, remaining, refund, formula, blocked != null, blocked);
    }

    @Transactional(readOnly = true)
    public List<CreditViews.RefundView> refunds() {
        user("READ_CREDIT");
        return em.createQuery("select r from CreditRefund r order by r.id desc", Refund.class).getResultList().stream()
                .map(this::refundView).toList();
    }

    /** {paymentReference}: pays the refund; the subledger posts it from the event. */
    @Transactional
    public CreditViews.RefundView payRefund(String ref, JsonNode body) {
        AppUser user = user("PAY_CREDIT_REFUND");
        Refund r = em.createQuery("select r from CreditRefund r where r.ref = :ref", Refund.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Refund " + ref + " not found"));
        if (!"DUE".equals(r.status)) {
            throw new ConflictException(ref + " is already paid.");
        }
        if (r.requestedBy != null && r.requestedBy.equalsIgnoreCase(user.getUsername())) {
            // AT-SH10-01: the maker of a controlled refund never pays it, whatever roles they hold.
            throw new com.nsurely.security.exception.NoAuthorizationException("You raised " + ref
                    + " when you settled the loan, so someone else must pay it.");
        }
        r.status = "PAID";
        r.paidBy = user.getUsername();
        r.paidAt = LocalDateTime.now();
        r.paymentReference = required(body, "paymentReference", 60);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("refundRef", r.ref);
        data.put("loanRef", r.loanRef);
        data.put("policyRef", r.policyRef == null ? "" : r.policyRef);
        data.put("customerName", r.borrowerName == null ? "" : r.borrowerName);
        data.put("product", PRODUCT);
        data.put("amount", r.amount.toPlainString());
        data.put("paymentReference", r.paymentReference);
        outbox.publish(Events.PREMIUM_REFUNDED, r.ref, data, user.getUsername());
        if (r.policyRef != null) {
            InsurancePolicy policy = workflow.policy(r.policyRef);
            history.record(WorkflowHistory.POLICY, r.policyRef, policy.getCustomerName(), "Premium Refunded",
                    policy.getStatus(), policy.getStatus(), "Unearned premium of " + Money.text(r.amount) + " refunded ("
                            + r.ref + ", " + r.paymentReference + ")", user.getUsername());
        }
        return refundView(r);
    }

    // ── queries ───────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<CreditViews.LoanView> loans() {
        user("READ_CREDIT");
        Rule rule = productRule();
        return em.createQuery("select l from Loan l order by l.id desc", Loan.class).getResultList().stream()
                .map(l -> view(l, rule)).toList();
    }

    @Transactional(readOnly = true)
    public CreditViews.LoanDetail loanDetail(String ref) {
        user("READ_CREDIT");
        return detail(loan(ref));
    }

    @Transactional(readOnly = true)
    public CreditViews.Summary summary() {
        user("READ_CREDIT");
        Rule rule = productRule();
        List<CreditViews.LoanView> all = em.createQuery("select l from Loan l", Loan.class).getResultList().stream()
                .map(l -> view(l, rule)).toList();
        return new CreditViews.Summary(all.size(),
                all.stream().filter(l -> "COVER_ACTIVE".equals(l.status())).count(),
                all.stream().filter(l -> Set.of("QUOTED", "AWAITING_PREMIUM", "AWAITING_DISBURSEMENT").contains(l.status()))
                        .count(),
                all.stream().filter(l -> l.balanceException() != null).count(),
                em.createQuery("select count(r) from CreditRefund r where r.status = 'DUE'", Long.class).getSingleResult(),
                all.stream().filter(l -> "COVER_ACTIVE".equals(l.status())).map(CreditViews.LoanView::balance)
                        .reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private CreditViews.LoanDetail detail(Loan l) {
        Rule rule = productRule();
        InsurancePolicy policy = policyOf(l);
        Refund refund = em.createQuery("select r from CreditRefund r where r.loanRef = :ref", Refund.class)
                .setParameter("ref", l.ref).getResultStream().findFirst().orElse(null);
        boolean open = OPEN.equals(l.status);
        return new CreditViews.LoanDetail(view(l, rule),
                em.createQuery("select b from LoanBalanceUpdate b where b.loanRef = :ref order by b.id desc",
                                BalanceUpdate.class)
                        .setParameter("ref", l.ref).getResultList().stream()
                        .map(b -> new CreditViews.BalanceView(b.id, b.sourceReference, b.effectiveDate, b.balance,
                                b.status, b.note, b.receivedBy, b.receivedAt))
                        .toList(),
                refund == null ? null : refundView(refund),
                open ? assess(l, policy, rule, com.nsurely.common.BusinessTime.today(), "DEATH") : null,
                open ? settlement(l, policy, rule, com.nsurely.common.BusinessTime.today()) : null);
    }

    /**
     * What the loan's cover is doing. Cover needs both the disbursement and the first premium (NS-IL05-002,
     * AT-IL05-01): either alone leaves the loan waiting for the other.
     */
    private String statusOf(Loan l, InsurancePolicy policy) {
        if (!OPEN.equals(l.status)) {
            return l.status;
        }
        String ps = policy == null ? "" : policy.getStatus();
        if (Set.of(PolicyWorkflow.CANCELLED, PolicyWorkflow.EXPIRED, PolicyWorkflow.LAPSED, PolicyWorkflow.TERMINATED)
                .contains(ps)) {
            return CANCELLED;
        }
        boolean premium = PolicyWorkflow.IN_COVER.contains(ps);
        boolean everPaid = premium || Set.of(PolicyWorkflow.ACTIVE_NO_COVER, PolicyWorkflow.REINSTATEMENT_PENDING)
                .contains(ps);
        if (l.disbursementDate == null) {
            return everPaid ? "AWAITING_DISBURSEMENT" : "QUOTED";
        }
        if (!everPaid) {
            return "AWAITING_PREMIUM";
        }
        return premium ? "COVER_ACTIVE" : "COVER_OFF";
    }

    /** Cover starts when both conditions have been met: the later of disbursement and the first premium. */
    private LocalDate coverStart(Loan l, InsurancePolicy policy) {
        if (l.disbursementDate == null || policy == null || policy.getCoverStartDate() == null) {
            return null;
        }
        return policy.getCoverStartDate().isAfter(l.disbursementDate) ? policy.getCoverStartDate()
                : l.disbursementDate;
    }

    private CreditViews.LoanView view(Loan l, Rule rule) {
        InsurancePolicy policy = policyOf(l);
        LocalDate start = coverStart(l, policy);
        boolean stale = OPEN.equals(l.status) && l.balanceAsOf != null
                && ChronoUnit.DAYS.between(l.balanceAsOf, com.nsurely.common.BusinessTime.today()) > rule.staleBalanceDays;
        Lender lender = em.createQuery("select x from Lender x where x.ref = :ref", Lender.class)
                .setParameter("ref", l.lenderRef).getResultStream().findFirst().orElse(null);
        return new CreditViews.LoanView(l.ref, l.lenderRef, lender == null ? l.lenderRef : lender.name, l.lenderLoanId,
                l.policyRef, policy == null ? null : policy.getStatus(), l.customerRef, l.borrowerName, l.principal,
                l.termMonths, l.secured, l.pensioner, l.premiumBasis, l.monthlyPremium, l.singlePremium,
                l.permanentDisability, l.temporaryDisability, l.criticalIllness, l.waitingMonths, l.disbursementDate,
                start, start == null ? null : start.plusMonths(l.termMonths), statusOf(l, policy), l.balance,
                l.balanceAsOf, stale, l.balanceException, l.settledOn, l.settlementReference, l.claimRef, l.lenderAmount,
                l.estateAmount, l.refinancedFrom, l.createdAt, l.claimCause, l.claimAccidental, l.claimEventDate,
                l.payeeVerifiedBy, l.payeeVerifiedAt, l.coverBasis, l.pdWaitingMonths, l.tdWaitingMonths,
                l.ciWaitingMonths, l.claimStatus, l.claimRecordedBy, l.valuationDate, l.lenderAccount,
                l.surplusPayeeName, l.surplusPayeeRelationship, l.claimPaidReference, l.claimPaidBy, l.claimPaidAt);
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    /** The loan's policy, for the single-premium schedule fix after issue; null when the loan has none. */
    Loan loanForPolicy(String policyRef) {
        return em.createQuery("select l from Loan l where l.policyRef = :ref", Loan.class)
                .setParameter("ref", policyRef).getResultStream().findFirst().orElse(null);
    }

    private InsurancePolicy policyOf(Loan l) {
        return l.policyRef == null ? null
                : em.createQuery("select p from InsurancePolicy p where p.ref = :ref", InsurancePolicy.class)
                        .setParameter("ref", l.policyRef).getResultStream().findFirst().orElse(null);
    }

    private void requireOpen(Loan l) {
        if (!OPEN.equals(l.status)) {
            throw new ConflictException(l.ref + " is " + l.status.toLowerCase(Locale.ROOT) + ".");
        }
    }

    private Map<String, Object> base(Loan l) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("loanRef", l.ref);
        data.put("lenderRef", l.lenderRef);
        data.put("lenderLoanId", l.lenderLoanId);
        data.put("policyRef", l.policyRef == null ? "" : l.policyRef);
        data.put("customerName", l.borrowerName);
        return data;
    }

    private Rule productRule() {
        return em.createQuery("select r from CreditRule r where r.product = :p", Rule.class)
                .setParameter("p", PRODUCT).getResultStream().findFirst()
                .orElseThrow(() -> new IllegalStateException("No credit rule is configured for " + PRODUCT));
    }

    private Lender lender(String ref) {
        return em.createQuery("select l from Lender l where l.ref = :ref", Lender.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Lender " + ref + " not found"));
    }

    private Loan loan(String ref) {
        return em.createQuery("select l from Loan l where l.ref = :ref", Loan.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Loan " + ref + " not found"));
    }

    /** NS-IL05-004: whether every lender balance file must carry its control totals (on in installations). */
    @org.springframework.beans.factory.annotation.Value("${nsurely.credit.require-file-controls:false}")
    private boolean requireFileControls;

    /**
     * NS-IL05-004: a lender file's controls ({recordCount, controlTotal}: the number of rows and the sum of their
     * balances) are checked before any row is applied; a mismatch refuses the whole file, nothing is applied.
     */
    private void requireFileControls(JsonNode body, JsonNode rows) {
        boolean given = body.hasNonNull("recordCount") || body.hasNonNull("controlTotal");
        if (!given) {
            if (requireFileControls) {
                throw new com.nsurely.common.exception.InvalidFieldException("recordCount",
                        "A lender file must state its recordCount and controlTotal (the sum of the balances).");
            }
            return;
        }
        if (body.path("recordCount").asInt(-1) != rows.size()) {
            throw new IllegalArgumentException("The file says it has " + body.path("recordCount").asText("no")
                    + " rows but carries " + rows.size() + "; nothing was applied.");
        }
        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode row : rows) {
            try {
                total = total.add(new BigDecimal(row.path("balance").asText("0")));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("A balance in the file is not a number; nothing was applied.");
            }
        }
        BigDecimal stated;
        try {
            stated = new BigDecimal(body.path("controlTotal").asText());
        } catch (NumberFormatException ex) {
            throw new com.nsurely.common.exception.InvalidFieldException("controlTotal", "controlTotal must be a number.");
        }
        if (Money.of(total).compareTo(Money.of(stated)) != 0) {
            throw new IllegalArgumentException("The balances add up to " + Money.text(total) + " but the file's control"
                    + " total is " + Money.text(stated) + "; nothing was applied.");
        }
    }

    /**
     * NS-IL05-001: the level-instalment repayment schedule on the loan's principal, term and annual interest rate
     * (straight-line when the rate is zero); the last instalment takes the rounding so the balance ends at zero.
     */
    static List<CreditRecords.Repayment> schedule(Loan l) {
        List<CreditRecords.Repayment> rows = new java.util.ArrayList<>();
        BigDecimal monthlyRate = l.interestRate.divide(BigDecimal.valueOf(1200), 10, RoundingMode.HALF_UP);
        int n = l.termMonths;
        BigDecimal payment = monthlyRate.signum() == 0
                ? l.principal.divide(BigDecimal.valueOf(n), 2, RoundingMode.HALF_UP)
                : l.principal.multiply(monthlyRate).divide(BigDecimal.ONE.subtract(
                        BigDecimal.ONE.add(monthlyRate).pow(-n, java.math.MathContext.DECIMAL64)), 2, RoundingMode.HALF_UP);
        BigDecimal balance = l.principal;
        for (int i = 1; i <= n; i++) {
            BigDecimal interest = balance.multiply(monthlyRate).setScale(2, RoundingMode.HALF_UP);
            BigDecimal principalPart = i == n ? balance : payment.subtract(interest).min(balance);
            CreditRecords.Repayment r = new CreditRecords.Repayment();
            r.loanRef = l.ref;
            r.instalmentNo = i;
            r.interest = interest;
            r.principalPart = principalPart;
            r.payment = principalPart.add(interest);
            balance = balance.subtract(principalPart);
            r.closingBalance = balance;
            rows.add(r);
        }
        return rows;
    }

    /**
     * NS-IL05-001: the loan's stored repayment schedule with due dates (a month apart from disbursement, once
     * disbursed) and its authoritative balance source.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> repaymentSchedule(String ref) {
        user("READ_CREDIT");
        Loan l = loan(ref);
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (CreditRecords.Repayment r : em.createQuery("select r from CreditRepayment r where r.loanRef = :ref"
                + " order by r.instalmentNo", CreditRecords.Repayment.class).setParameter("ref", l.ref).getResultList()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("instalmentNo", r.instalmentNo);
            row.put("dueDate", l.disbursementDate == null ? null : l.disbursementDate.plusMonths(r.instalmentNo));
            row.put("payment", r.payment);
            row.put("interest", r.interest);
            row.put("principal", r.principalPart);
            row.put("closingBalance", r.closingBalance);
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("loanRef", l.ref);
        out.put("interestRate", l.interestRate);
        out.put("balanceSource", l.balanceSource);
        out.put("instalments", rows);
        return out;
    }

    private CreditViews.RuleView ruleView(Rule r) {
        return new CreditViews.RuleView(r.id, r.product, r.minEntryAge, r.maxExitAge, r.exceptionExitAge,
                r.minTermMonths, r.maxTermMonths, r.ratePerMille, r.waitingMonths, r.permanentDisability,
                r.temporaryDisabilityOffered, r.criticalIllnessOffered, r.coverBasis, r.staleBalanceDays,
                r.refundDeductionPercent, r.updatedBy, r.updatedAt, r.maxEntryAge, r.pdWaitingMonths,
                r.tdWaitingMonths, r.ciWaitingMonths, r.tdRatePerMille, r.ciRatePerMille, r.tdBenefitMonths,
                r.ciBenefitPercent, r.valuationBasis, r.surplusPayee, r.duplicateCover, r.versionNo, r.pendingChange,
                r.pendingBy);
    }

    private CreditViews.RefundView refundView(Refund r) {
        return new CreditViews.RefundView(r.ref, r.loanRef, r.policyRef, r.borrowerName, r.amount, r.formula, r.status,
                r.createdAt, r.paidBy, r.paidAt, r.paymentReference, r.requestedBy);
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    /** Plain-language names for request fields, so a refusal never shows an API field name (test C-42). */
    private static final Map<String, String> FIELD_LABELS = Map.ofEntries(Map.entry("balance", "the balance"),
            Map.entry("batchReference", "the file reference"), Map.entry("customerRef", "the borrower"),
            Map.entry("disbursementDate", "the disbursement date"), Map.entry("effectiveDate", "the date of the balance"),
            Map.entry("eventDate", "the date of the event"), Map.entry("lenderLoanId", "the lender's loan id"),
            Map.entry("lenderRef", "the lender"), Map.entry("name", "a name"),
            Map.entry("newLenderLoanId", "the new loan id at the lender"), Map.entry("note", "a note"),
            Map.entry("paymentReference", "the payment reference"), Map.entry("principal", "the principal"),
            Map.entry("reference", "the lender's reference"), Map.entry("settlementDate", "the settlement date"),
            Map.entry("settlementReference", "the settlement reference"),
            Map.entry("sourceReference", "the lender's reference"), Map.entry("termMonths", "the term in months"));

    private static String required(JsonNode body, String field, int max) {
        String value = optional(body, field);
        if (value == null) {
            throw new IllegalArgumentException("Enter " + FIELD_LABELS.getOrDefault(field, field) + ".");
        }
        return clip(value, max);
    }

    private static String optional(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        return value.isEmpty() ? null : value;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
