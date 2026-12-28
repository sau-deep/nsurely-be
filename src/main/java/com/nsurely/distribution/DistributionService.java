package com.nsurely.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.common.exception.ConflictException;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.integration.Events;
import com.nsurely.integration.Outbox;
import com.nsurely.portfolio.InsurancePolicy;
import com.nsurely.security.domain.AppUser;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SH06 Distribution and commissions: appointments, commission rules, policy assignments and commission statements.
 * The ledger itself is written by {@link CommissionEventHandler} from premium and cancellation events.
 */
@Service
public class DistributionService {

    private static final Set<String> TYPES = Set.of(Intermediary.AGENT, Intermediary.BROKER);
    private static final Set<String> STATUSES = Set.of(Intermediary.ACTIVE, Intermediary.SUSPENDED, Intermediary.LAPSED);

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final Outbox outbox;
    private final boolean transferApproval;
    private final Set<String> paymentHold;
    private final ChannelEligibility eligibility;
    private final boolean paymentSegregation;
    private final ExpiryControls expiries;
    private final com.nsurely.audit.evidence.EvidenceChain audit;

    public DistributionService(EntityManager em, PlatformSecurityContext security, Outbox outbox,
            ChannelEligibility eligibility, ExpiryControls expiries, com.nsurely.audit.evidence.EvidenceChain audit,
            @org.springframework.beans.factory.annotation.Value("${nsurely.distribution.transfer-approval:true}")
            boolean transferApproval,
            @org.springframework.beans.factory.annotation.Value("${nsurely.distribution.payment-hold-statuses:SUSPENDED}")
            String paymentHold,
            @org.springframework.beans.factory.annotation.Value("${nsurely.distribution.payment-segregation:true}")
            boolean paymentSegregation) {
        this.em = em;
        this.expiries = expiries;
        this.audit = audit;
        this.security = security;
        this.outbox = outbox;
        this.eligibility = eligibility;
        this.transferApproval = transferApproval;
        this.paymentHold = statuses(paymentHold);
        this.paymentSegregation = paymentSegregation;
    }

    /** NS-22: whether issuer, approver and payer must be different people and a payment needs a reference. */
    boolean paymentSegregation() {
        return paymentSegregation;
    }

    static Set<String> statuses(String csv) {
        return java.util.Arrays.stream(csv == null ? new String[0] : csv.split(",")).map(String::trim)
                .filter(x -> !x.isEmpty()).map(x -> x.toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    /**
     * Payment rights per approved controls (NS-SH06-001): an intermediary in a held status is not paid. A suspension
     * the system made at an expiry stops new business only (SCRUM-83); commission already earned is still paid.
     */
    void requirePaymentAllowed(Intermediary intermediary) {
        if (!intermediary.isExpirySuspended() && paymentHold.contains(intermediary.getStatus())) {
            throw new IllegalArgumentException(intermediary.getName() + "'s appointment is "
                    + intermediary.getStatus().toLowerCase(Locale.ROOT) + "; commission payments are held.");
        }
    }

    // ── intermediaries ────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<DistributionViews.IntermediaryView> intermediaries() {
        user("READ_DISTRIBUTION");
        Map<Long, Long> open = new HashMap<>();
        for (Object[] row : em.createQuery("select a.intermediary.id, count(a) from PolicyAssignment a"
                + " where a.openPolicyRef is not null group by a.intermediary.id", Object[].class).getResultList()) {
            open.put((Long) row[0], (Long) row[1]);
        }
        Map<Long, BigDecimal> balance = new HashMap<>();
        for (Object[] row : em.createQuery("select c.intermediary.id, sum(c.amount) from Commission c"
                        + " where c.status = :accrued group by c.intermediary.id", Object[].class)
                .setParameter("accrued", Commission.ACCRUED)
                .getResultList()) {
            balance.put((Long) row[0], (BigDecimal) row[1]);
        }
        Map<Long, String> expired = expiries.problems();
        return em.createQuery("select i from Intermediary i left join fetch i.parent order by i.name asc",
                        Intermediary.class)
                .getResultList()
                .stream()
                .map(i -> view(i, open.getOrDefault(i.getId(), 0L), balance.getOrDefault(i.getId(), BigDecimal.ZERO),
                        expired.get(i.getId())))
                .toList();
    }

    @Transactional
    public DistributionViews.IntermediaryView appoint(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        String name = required(body, "name", 150);
        String type = upper(required(body, "type", 20));
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("Intermediary type must be AGENT or BROKER.");
        }
        String licence = required(body, "licenceNumber", 60);
        requireLicenceFree(licence, null);
        LocalDate expiry = date(body, "appointmentExpiry", true);
        if (expiry.isBefore(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The appointment expiry date is already in the past.");
        }
        LocalDate licenceExpiry = date(body, "licenceExpiry", false);
        if (licenceExpiry != null && licenceExpiry.isBefore(com.nsurely.common.BusinessTime.today())) {
            throw new IllegalArgumentException("The licence has already expired.");
        }
        Intermediary parent = null;
        String parentRef = optional(body, "parentRef", 20);
        if (parentRef != null) {
            parent = intermediary(parentRef);
        }
        Intermediary row = new Intermediary(name, type, licence, licenceExpiry, expiry, parent, optional(body, "email", 150),
                optional(body, "mobile", 40), user.getUsername());
        em.persist(row);
        em.flush();
        row.numbered();
        return view(row, 0, BigDecimal.ZERO, null);
    }

    /**
     * Changes an appointment: status (SUSPENDED and LAPSED need a reason), expiry dates and contact details. Existing
     * assignments and the commission ledger are kept; a suspended or lapsed intermediary just takes no new business.
     * SCRUM-83: neither the status nor an expiry date of a stopped appointment is changed here to get it going again;
     * that takes a verified and approved reinstatement ({@link Reinstatements}).
     */
    @Transactional
    public DistributionViews.IntermediaryView updateIntermediary(String ref, JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        expiries.suspendIfExpired(ref);
        Intermediary row = intermediary(ref);
        String name = body.hasNonNull("name") ? required(body, "name", 150) : row.getName();
        String licence = body.hasNonNull("licenceNumber") ? required(body, "licenceNumber", 60) : row.getLicenceNumber();
        if (!licence.equals(row.getLicenceNumber())) {
            requireLicenceFree(licence, row.getId());
        }
        LocalDate expiry = body.hasNonNull("appointmentExpiry") ? date(body, "appointmentExpiry", true)
                : row.getAppointmentExpiry();
        LocalDate licenceExpiry = body.hasNonNull("licenceExpiry") ? date(body, "licenceExpiry", true)
                : row.getLicenceExpiry();
        boolean active = Intermediary.ACTIVE.equals(row.getStatus());
        if (!active && !(expiry.equals(row.getAppointmentExpiry())
                && java.util.Objects.equals(licenceExpiry, row.getLicenceExpiry()))) {
            throw new ConflictException(row.getName() + "'s appointment is " + row.getStatus().toLowerCase(Locale.ROOT)
                    + "; renewed expiry dates are given on a reinstatement request.");
        }
        String before = dates(row);
        String email = body.has("email") ? optional(body, "email", 150) : row.getEmail();
        String mobile = body.has("mobile") ? optional(body, "mobile", 40) : row.getMobile();
        row.update(name, licence, licenceExpiry, expiry, email, mobile, user.getUsername());
        if (!before.equals(dates(row))) {
            audit.record(user.getUsername(), "Intermediary expiry dates changed", "Intermediary", row.getRef(), null,
                    new com.nsurely.audit.evidence.EvidenceChain.Detail(before, dates(row), null));
        }
        if (body.hasNonNull("status")) {
            String status = upper(body.get("status").asText());
            if (!STATUSES.contains(status)) {
                throw new IllegalArgumentException("Status must be ACTIVE, SUSPENDED or LAPSED.");
            }
            if (Intermediary.ACTIVE.equals(status) && !active) {
                throw new ConflictException("Reinstating " + row.getName()
                        + " needs renewed evidence, verified and approved by others. Ask for a reinstatement.");
            }
            String reason = optional(body, "reason", 500);
            if (!Intermediary.ACTIVE.equals(status) && reason == null) {
                throw new IllegalArgumentException("Give a reason for " + (Intermediary.SUSPENDED.equals(status)
                        ? "suspending" : "lapsing") + " the appointment.");
            }
            if (!Intermediary.ACTIVE.equals(status)) {
                String was = row.getStatus();
                row.stop(status, reason, user.getUsername());
                expiries.stopped(row.getId());
                audit.record(user.getUsername(), Intermediary.SUSPENDED.equals(status) ? "Intermediary suspended"
                        : "Intermediary lapsed", "Intermediary", row.getRef(), reason,
                        new com.nsurely.audit.evidence.EvidenceChain.Detail("status=" + was, "status=" + status, null));
            }
        }
        em.flush();
        return view(row, openAssignments(row), unstatemented(row),
                expiries.problem(row.getRef(), com.nsurely.common.BusinessTime.today()));
    }

    // ── policy assignments ────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<DistributionViews.AssignmentView> assignments(String policyRef, String intermediaryRef) {
        user("READ_DISTRIBUTION");
        List<PolicyAssignment> rows = em.createQuery("select a from PolicyAssignment a join fetch a.intermediary i"
                        + " where (:policy is null or a.policyRef = :policy) and (:intermediary is null or i.ref = :intermediary)"
                        + " order by a.id desc", PolicyAssignment.class)
                .setParameter("policy", blankToNull(policyRef))
                .setParameter("intermediary", blankToNull(intermediaryRef))
                .getResultList();
        Map<String, InsurancePolicy> policies = policies(rows.stream().map(PolicyAssignment::getPolicyRef)
                .collect(Collectors.toSet()));
        return rows.stream().map(a -> view(a, policies.get(a.getPolicyRef()))).toList();
    }

    /**
     * Assigns a policy to an intermediary from a date (default today). An open assignment for the policy is ended on
     * that date (portfolio transfer, AT-SH06-03). Refused for a suspended, lapsed or expired appointment; nothing
     * already recorded changes (AT-SH06-02).
     */
    @Transactional
    public DistributionViews.AssignmentView assign(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        String policyRef = required(body, "policyRef", 20);
        InsurancePolicy policy = em.createQuery("select p from InsurancePolicy p where p.ref = :ref",
                        InsurancePolicy.class)
                .setParameter("ref", policyRef)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Policy " + policyRef + " not found"));
        Intermediary intermediary = intermediary(required(body, "intermediaryRef", 20));
        LocalDate from = body.hasNonNull("effectiveFrom") ? date(body, "effectiveFrom", true) : com.nsurely.common.BusinessTime.today();
        if (!Intermediary.ACTIVE.equals(intermediary.getStatus())) {
            throw new IllegalArgumentException(intermediary.getName() + "'s appointment is "
                    + intermediary.getStatus().toLowerCase(Locale.ROOT) + "; no new policies can be assigned.");
        }
        if (!intermediary.canTakeBusiness(from)) {
            throw new IllegalArgumentException(intermediary.getName() + "'s appointment expired on "
                    + intermediary.getAppointmentExpiry() + "; no new policies can be assigned.");
        }
        requireUnexpired(intermediary, from);
        Optional<PolicyAssignment> current = em.createQuery("select a from PolicyAssignment a"
                        + " where a.openPolicyRef = :ref", PolicyAssignment.class)
                .setParameter("ref", policyRef)
                .getResultStream()
                .findFirst();
        if (current.isPresent()) {
            PolicyAssignment old = current.get();
            if (old.getIntermediary().getId().equals(intermediary.getId())) {
                throw new IllegalArgumentException("Policy " + policyRef + " is already assigned to "
                        + intermediary.getName() + ".");
            }
            if (from.isBefore(old.getEffectiveFrom())) {
                throw new IllegalArgumentException("A transfer cannot start before the current assignment ("
                        + old.getEffectiveFrom() + ").");
            }
        }
        // NS-21: the product must be sold through intermediaries on the assignment's date. Otherwise the assignment
        // is only an exception with a reason, which a second person approves; until then it earns no commission.
        ChannelEligibility.Result channel = eligibility.check(intermediary, policy.getProduct(), policy.getTier(), from);
        String exceptionReason = optional(body, "exceptionReason", 500);
        if (!channel.eligible() && exceptionReason == null) {
            throw new IllegalArgumentException(channel.note() + " Assigning " + policyRef + " to "
                    + intermediary.getName() + " needs an exception: give exceptionReason, and someone else approves"
                    + " it before any commission accrues.");
        }
        if (!channel.eligible() || (current.isPresent() && transferApproval)) {
            // AT-SH06-03 / NS-21: a transfer, or a channel exception, applies only once a second person approves it.
            if (!em.createQuery("select a.id from PolicyAssignment a where a.policyRef = :ref and a.status = :pending",
                            Long.class)
                    .setParameter("ref", policyRef).setParameter("pending", PolicyAssignment.PENDING)
                    .setMaxResults(1).getResultList().isEmpty()) {
                throw new ConflictException("An assignment of " + policyRef + " is already waiting for approval.");
            }
            PolicyAssignment pending = channel.eligible()
                    ? PolicyAssignment.pendingTransfer(policyRef, intermediary, from, optional(body, "reason", 500),
                            user.getUsername()).channelChecked(channel.basis(), channel.note())
                    : PolicyAssignment.pendingException(policyRef, intermediary, from, exceptionReason, channel.note(),
                            user.getUsername());
            em.persist(pending);
            return view(pending, policy);
        }
        if (current.isPresent()) {
            current.get().end(from);
            em.flush();
        }
        PolicyAssignment row = new PolicyAssignment(policyRef, intermediary, from, user.getUsername())
                .channelChecked(channel.basis(), channel.note());
        em.persist(row);
        return view(row, policy);
    }

    /** A second person approves a pending transfer: the current assignment ends on its date and this one starts. */
    @Transactional
    public DistributionViews.AssignmentView decideTransfer(Long id, boolean approve) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        PolicyAssignment pending = em.find(PolicyAssignment.class, id);
        if (pending == null || !PolicyAssignment.PENDING.equals(pending.getStatus())) {
            throw new ConflictException("Assignment " + id + " is not waiting for approval.");
        }
        if (user.getUsername().equalsIgnoreCase(pending.getAssignedBy())) {
            throw new com.nsurely.security.exception.NoAuthorizationException("You asked for this "
                    + (pending.isChannelException() ? "exception" : "transfer") + "; someone else must decide it.");
        }
        InsurancePolicy policy = policies(Set.of(pending.getPolicyRef())).get(pending.getPolicyRef());
        if (!approve) {
            pending.reject(user.getUsername());
            return view(pending, policy);
        }
        Intermediary to = pending.getIntermediary();
        if (!Intermediary.ACTIVE.equals(to.getStatus()) || !to.canTakeBusiness(pending.getEffectiveFrom())) {
            throw new IllegalArgumentException(to.getName() + "'s appointment cannot take new business on "
                    + pending.getEffectiveFrom() + "; reject the transfer.");
        }
        requireUnexpired(to, pending.getEffectiveFrom());
        // NS-21: re-checked on approval. A transfer that was eligible when asked for, but whose product no longer sells
        // through intermediaries, is not approved as an exception by accident.
        if (!pending.isChannelException()) {
            ChannelEligibility.Result channel = eligibility.check(to, policy == null ? null : policy.getProduct(),
                    policy == null ? null : policy.getTier(), pending.getEffectiveFrom());
            if (!channel.eligible()) {
                throw new IllegalArgumentException(channel.note() + " Reject this transfer; it can be asked for again"
                        + " as an exception with a reason.");
            }
        }
        em.createQuery("select a from PolicyAssignment a where a.openPolicyRef = :ref", PolicyAssignment.class)
                .setParameter("ref", pending.getPolicyRef()).getResultStream().forEach(old -> {
                    if (pending.getEffectiveFrom().isBefore(old.getEffectiveFrom())) {
                        throw new IllegalArgumentException("A transfer cannot start before the current assignment ("
                                + old.getEffectiveFrom() + ").");
                    }
                    old.end(pending.getEffectiveFrom());
                });
        em.flush();
        pending.approve(user.getUsername());
        return view(pending, policy);
    }

    /**
     * Why the intermediary cannot take a new sale on {@code day}, or null when it can (AT-SH06-02: a suspended,
     * lapsed or expired appointment blocks new sales; nothing already recorded changes).
     */
    public String whyCannotSell(String ref, LocalDate day) {
        Intermediary i = em.createQuery("select i from Intermediary i where i.ref = :ref", Intermediary.class)
                .setParameter("ref", ref)
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (i == null) {
            return "Intermediary " + ref + " is not on the appointment register.";
        }
        if (!Intermediary.ACTIVE.equals(i.getStatus())) {
            return i.getName() + "'s appointment is " + i.getStatus().toLowerCase(Locale.ROOT)
                    + "; no new sales can be taken under it.";
        }
        if (!i.canTakeBusiness(day)) {
            return i.getName() + "'s appointment expired on " + i.getAppointmentExpiry()
                    + "; no new sales can be taken under it.";
        }
        String expired = expiries.problem(ref, day);
        if (expired != null) {
            return i.getName() + " cannot take new sales: " + expired + ".";
        }
        return null;
    }

    /**
     * NS-SH06-003: a policy issued from an intermediary's application belongs to that intermediary's portfolio from
     * its issue date, so the premium collected on it accrues their commission. Runs inside the issue.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void assignSale(String policyRef, String ref, LocalDate from, String actor) {
        String why = whyCannotSell(ref, from);
        if (why != null) {
            throw new IllegalArgumentException(why);
        }
        Intermediary seller = intermediary(ref);
        InsurancePolicy policy = policies(Set.of(policyRef)).get(policyRef);
        // NS-21: a sale through an intermediary needs a product sold through intermediaries on the issue date.
        ChannelEligibility.Result channel = eligibility.check(seller, policy == null ? null : policy.getProduct(),
                policy == null ? null : policy.getTier(), from);
        if (!channel.eligible()) {
            throw new IllegalArgumentException(channel.note() + " The policy cannot be issued under "
                    + seller.getName() + ".");
        }
        em.persist(new PolicyAssignment(policyRef, seller, from, actor).channelChecked(channel.basis(), channel.note()));
    }

    // ── commission ledger and statements ──────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<DistributionViews.CommissionView> commissions(String intermediaryRef, String policyRef, String status) {
        user("READ_DISTRIBUTION");
        return em.createQuery("select c from Commission c join fetch c.intermediary i left join fetch c.statement"
                        + " left join fetch c.reverses"
                        + " where (:intermediary is null or i.ref = :intermediary)"
                        + " and (:policy is null or c.policyRef = :policy)"
                        + " and (:status is null or c.status = :status) order by c.id desc", Commission.class)
                .setParameter("intermediary", blankToNull(intermediaryRef))
                .setParameter("policy", blankToNull(policyRef))
                .setParameter("status", status == null || status.isBlank() ? null : upper(status))
                .getResultList()
                .stream()
                .map(DistributionService::view)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<DistributionViews.StatementView> statements() {
        user("READ_DISTRIBUTION");
        List<CommissionStatement> rows = em.createQuery("select s from CommissionStatement s"
                + " join fetch s.intermediary order by s.id desc", CommissionStatement.class).getResultList();
        Map<Long, List<DistributionViews.CommissionView>> lines = rows.isEmpty() ? Map.of()
                : em.createQuery("select c from Commission c join fetch c.intermediary join fetch c.statement s"
                                + " left join fetch c.reverses where s.id in :ids order by c.id asc", Commission.class)
                        .setParameter("ids", rows.stream().map(CommissionStatement::getId).toList())
                        .getResultList()
                        .stream()
                        .collect(Collectors.groupingBy(c -> c.getStatement().getId(), LinkedHashMap::new,
                                Collectors.mapping(DistributionService::view, Collectors.toList())));
        return rows.stream().map(s -> view(s, lines.getOrDefault(s.getId(), List.of()))).toList();
    }

    /**
     * Puts every accrued line of one intermediary (clawbacks included) on one net statement. NS-22: preparing a
     * statement is its own authority; the issuer can neither approve nor pay it.
     */
    @Transactional
    public DistributionViews.StatementView issueStatement(JsonNode body) {
        AppUser user = user("ISSUE_COMMISSION_STATEMENT");
        Intermediary intermediary = intermediary(required(body, "intermediaryRef", 20));
        List<Commission> lines = em.createQuery("select c from Commission c where c.intermediary = :intermediary"
                        + " and c.status = :accrued and c.statement is null order by c.id asc", Commission.class)
                .setParameter("intermediary", intermediary)
                .setParameter("accrued", Commission.ACCRUED)
                .getResultList();
        if (lines.isEmpty()) {
            throw new IllegalArgumentException(intermediary.getName() + " has no accrued commission to put on a statement.");
        }
        BigDecimal net = lines.stream().map(Commission::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        CommissionStatement statement = new CommissionStatement(intermediary, net, lines.size(), user.getUsername());
        em.persist(statement);
        em.flush();
        statement.numbered();
        // NS-SH06-005: a negative statement nobody paid is carried onto this one; it is never edited or deleted.
        for (CommissionStatement negative : em.createQuery("select s from CommissionStatement s where s.intermediary"
                        + " = :i and s.status = :issued and s.netAmount < 0 and s.id <> :id order by s.id",
                        CommissionStatement.class)
                .setParameter("i", intermediary).setParameter("issued", CommissionStatement.ISSUED)
                .setParameter("id", statement.getId()).getResultList()) {
            statement.carriedFrom(negative.getRef(), negative.getNetAmount());
            negative.carriedForward();
        }
        lines.forEach(line -> {
            line.statemented(statement);
            // SH06: the accrued line is released for payment on this statement.
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("commissionRef", line.getRef());
            data.put("intermediaryRef", intermediary.getRef());
            data.put("policyRef", line.getPolicyRef() == null ? "" : line.getPolicyRef());
            data.put("product", line.getProduct() == null ? "" : line.getProduct());
            data.put("kind", line.getKind());
            data.put("amount", line.getAmount().toPlainString());
            data.put("statementRef", statement.getRef());
            outbox.publish(Events.COMMISSION_RELEASED, line.getRef(), data, user.getUsername());
        });
        return view(statement, lines.stream().map(DistributionService::view).toList());
    }

    /**
     * A second person approves an issued statement for payment (NS-SH06-006). A negative statement is not approved:
     * it is carried forward onto the intermediary's next statement.
     */
    @Transactional
    public DistributionViews.StatementView approveStatement(String ref) {
        AppUser user = user("APPROVE_COMMISSION_STATEMENT");
        CommissionStatement statement = lockedStatement(ref);
        if (!CommissionStatement.ISSUED.equals(statement.getStatus())) {
            throw new ConflictException("Statement " + ref + " is " + statement.getStatus().toLowerCase(Locale.ROOT)
                    .replace('_', ' ') + "; only an issued statement can be approved.");
        }
        if (user.getUsername().equalsIgnoreCase(statement.getIssuedBy())) {
            throw new com.nsurely.security.exception.NoAuthorizationException("You issued statement " + ref
                    + "; someone else must approve it.");
        }
        if (statement.getNetAmount().signum() < 0) {
            throw new IllegalArgumentException("Statement " + ref + " nets to " + statement.getNetAmount().toPlainString()
                    + ": the intermediary owes this back. It is carried forward onto their next statement.");
        }
        statement.approve(user.getUsername());
        return view(statement, lines(statement));
    }

    CommissionStatement statementByRef(String ref) {
        return em.createQuery("select s from CommissionStatement s join fetch s.intermediary where s.ref = :ref",
                        CommissionStatement.class)
                .setParameter("ref", ref).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Statement " + ref + " not found"));
    }

    List<DistributionViews.CommissionView> lines(CommissionStatement statement) {
        return em.createQuery("select c from Commission c join fetch c.intermediary left join fetch c.reverses"
                        + " where c.statement = :statement order by c.id asc", Commission.class)
                .setParameter("statement", statement).getResultStream().map(DistributionService::view).toList();
    }

    /**
     * {paymentReference}: pays an approved statement once under the external payment reference (NS-22). The payer is
     * neither its issuer nor its approver. The statement is locked while it is posted; repeating the payment with the
     * same reference returns the paid statement and posts nothing, and any other reference for a paid statement, or a
     * reference already used, is refused. A negative net is recovered, not paid.
     */
    @Transactional
    public DistributionViews.StatementView payStatement(String ref, JsonNode body) {
        AppUser user = user("PAY_COMMISSION");
        String reference = optional(body, "paymentReference", 80);
        if (reference == null && paymentSegregation) {
            throw new com.nsurely.common.exception.InvalidFieldException("paymentReference", "Give the bank or EFT"
                    + " reference the commission was paid under.");
        }
        CommissionStatement statement = lockedStatement(ref);
        if (CommissionStatement.PAID.equals(statement.getStatus()) && reference != null
                && reference.equals(statement.getPaymentReference())) {
            return view(statement, lines(statement));
        }
        return payStatement(statement, user.getUsername(), reference);
    }

    CommissionStatement lockedStatement(String ref) {
        // Read under the row lock (and refreshed, in case it was already loaded), so concurrent approve/pay calls
        // on one statement are serialised and each sees the previous outcome.
        CommissionStatement statement = em.createQuery("select s from CommissionStatement s where s.ref = :ref",
                        CommissionStatement.class)
                .setParameter("ref", ref).setLockMode(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
                .getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Statement " + ref + " not found"));
        em.refresh(statement);
        return statement;
    }

    /**
     * Pays one approved statement (single payment or a released payment batch) under {@code reference}; publishes
     * CommissionPaid. NS-22: the payer is neither the issuer nor the approver.
     */
    DistributionViews.StatementView payStatement(CommissionStatement statement, String actor, String reference) {
        String ref = statement.getRef();
        if (CommissionStatement.PAID.equals(statement.getStatus())) {
            throw new ConflictException("Statement " + ref + " is already paid"
                    + (statement.getPaymentReference() == null ? "" : " under " + statement.getPaymentReference())
                    + " and cannot be paid again.");
        }
        if (paymentSegregation) {
            if (actor.equalsIgnoreCase(statement.getIssuedBy())) {
                throw new com.nsurely.security.exception.NoAuthorizationException("You issued statement " + ref
                        + "; someone who neither issued nor approved it must pay it.");
            }
            if (actor.equalsIgnoreCase(statement.getApprovedBy())) {
                throw new com.nsurely.security.exception.NoAuthorizationException("You approved statement " + ref
                        + "; someone who neither issued nor approved it must pay it.");
            }
        }
        if (reference != null && !em.createQuery("select s.id from CommissionStatement s where s.paymentReference = :r"
                        + " and s.id <> :id", Long.class).setParameter("r", reference).setParameter("id", statement.getId())
                .setMaxResults(1).getResultList().isEmpty()) {
            throw new ConflictException("Payment reference " + reference + " is already recorded on another statement;"
                    + " a payment is posted once.");
        }
        if (statement.getNetAmount().signum() < 0) {
            throw new IllegalArgumentException("Statement " + ref + " nets to " + statement.getNetAmount().toPlainString()
                    + ": the intermediary owes this back, so it cannot be paid.");
        }
        if (!CommissionStatement.APPROVED.equals(statement.getStatus())) {
            throw new ConflictException("Statement " + ref + " is " + statement.getStatus().toLowerCase(Locale.ROOT)
                    .replace('_', ' ') + "; a second person must approve it before it is paid.");
        }
        requirePaymentAllowed(statement.getIntermediary());
        List<Commission> lines = em.createQuery("select c from Commission c where c.statement = :statement"
                        + " order by c.id asc", Commission.class)
                .setParameter("statement", statement)
                .getResultList();
        lines.forEach(Commission::paid);
        statement.paid(actor, reference);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("statementRef", statement.getRef());
        data.put("intermediaryRef", statement.getIntermediary().getRef());
        data.put("amount", statement.getNetAmount().toPlainString());
        data.put("paymentReference", reference == null ? "" : reference);
        outbox.publish(Events.COMMISSION_PAID, statement.getRef(), data, actor);
        return view(statement, lines.stream().map(DistributionService::view).toList());
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private Intermediary intermediary(String ref) {
        return em.createQuery("select i from Intermediary i where i.ref = :ref", Intermediary.class)
                .setParameter("ref", ref)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Intermediary " + ref + " not found"));
    }

    private void requireLicenceFree(String licence, Long except) {
        Long count = em.createQuery("select count(i) from Intermediary i where i.licenceNumber = :licence"
                        + " and (:except is null or i.id <> :except)", Long.class)
                .setParameter("licence", licence)
                .setParameter("except", except)
                .getSingleResult();
        if (count > 0) {
            throw new ConflictException("Licence number " + licence + " is already registered to another intermediary.");
        }
    }

    private long openAssignments(Intermediary row) {
        return em.createQuery("select count(a) from PolicyAssignment a where a.intermediary = :i"
                        + " and a.openPolicyRef is not null", Long.class)
                .setParameter("i", row)
                .getSingleResult();
    }

    private BigDecimal unstatemented(Intermediary row) {
        BigDecimal sum = em.createQuery("select sum(c.amount) from Commission c where c.intermediary = :i"
                        + " and c.status = :accrued", BigDecimal.class)
                .setParameter("i", row)
                .setParameter("accrued", Commission.ACCRUED)
                .getSingleResult();
        return sum == null ? BigDecimal.ZERO : sum;
    }

    private Map<String, InsurancePolicy> policies(Set<String> refs) {
        if (refs.isEmpty()) {
            return Map.of();
        }
        return em.createQuery("select p from InsurancePolicy p where p.ref in :refs", InsurancePolicy.class)
                .setParameter("refs", refs)
                .getResultList()
                .stream()
                .collect(Collectors.toMap(InsurancePolicy::getRef, p -> p, (a, b) -> a));
    }

    /** SCRUM-83: a backdated assignment is refused too when something has expired by today. */
    private void requireUnexpired(Intermediary intermediary, LocalDate from) {
        String expired = expiries.problem(intermediary.getRef(), from);
        if (expired != null) {
            throw new IllegalArgumentException(intermediary.getName() + " cannot take new policies: " + expired + ".");
        }
    }

    private static String dates(Intermediary i) {
        return "licenceExpiry=" + i.getLicenceExpiry() + ", appointmentExpiry=" + i.getAppointmentExpiry();
    }

    private static DistributionViews.IntermediaryView view(Intermediary i, long open, BigDecimal balance,
            String expired) {
        Intermediary parent = i.getParent();
        return new DistributionViews.IntermediaryView(i.getRef(), i.getName(), i.getType(), i.getLicenceNumber(),
                i.getStatus(), i.getStatusReason(), i.getAppointmentExpiry(), i.getLicenceExpiry(),
                expired == null && i.canTakeBusiness(com.nsurely.common.BusinessTime.today()), expired,
                parent == null ? null : parent.getRef(), parent == null ? null : parent.getName(), i.getEmail(),
                i.getMobile(), open, balance, i.getCreatedBy(), i.getCreatedAt(), i.getUpdatedBy(), i.getUpdatedAt());
    }

    private static DistributionViews.AssignmentView view(PolicyAssignment a, InsurancePolicy policy) {
        Intermediary i = a.getIntermediary();
        return new DistributionViews.AssignmentView(a.getId(), a.getPolicyRef(),
                policy == null ? null : policy.getCustomerName(), policy == null ? null : policy.getProduct(),
                i.getRef(), i.getName(), i.getType(), a.getEffectiveFrom(), a.getEndedOn(), a.isOpen(),
                a.getAssignedBy(), a.getAssignedAt(), a.getStatus(), a.getApprovedBy(), a.getTransferReason(),
                a.getChannelCheck(), a.getChannelNote());
    }

    static DistributionViews.StatementView statementView(CommissionStatement s,
            List<DistributionViews.CommissionView> lines) {
        return view(s, lines);
    }

    static DistributionViews.CommissionView view(Commission c) {
        return new DistributionViews.CommissionView(c.getRef(), c.getIntermediary().getRef(),
                c.getIntermediary().getName(), c.getPolicyRef(), c.getProduct(), c.getKind(), c.getBasisAmount(),
                c.getRatePercent(), c.getAmount(), c.getStatus(),
                c.getReverses() == null ? null : c.getReverses().getRef(),
                c.getStatement() == null ? null : c.getStatement().getRef(), c.getSourceEventId(), c.getCreatedAt(),
                c.getReceiptRef(), c.getBasis(), c.getCalcTrace(), c.getPremiumDate(), c.getAgreementRef(),
                c.getDisputeReason());
    }

    private static DistributionViews.StatementView view(CommissionStatement s,
            List<DistributionViews.CommissionView> lines) {
        return new DistributionViews.StatementView(s.getRef(), s.getIntermediary().getRef(),
                s.getIntermediary().getName(), s.getNetAmount(), s.getLineCount(), s.getStatus(), s.getIssuedBy(),
                s.getIssuedAt(), s.getPaidBy(), s.getPaidAt(), lines, s.getApprovedBy(), s.getApprovedAt(),
                s.getCarriedFromRef(), s.getCarriedAmount(), s.getBatchRef(), s.getPaymentReference());
    }

    private static String required(JsonNode body, String field, int max) {
        String value = optional(body, field, max);
        if (value == null) {
            throw new com.nsurely.common.exception.InvalidFieldException(field, field + " is required.");
        }
        return value;
    }

    private static String optional(JsonNode body, String field, int max) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String value = body.get(field).asText().trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.length() > max) {
            throw new IllegalArgumentException(field + " must be at most " + max + " characters.");
        }
        return value;
    }

    private static LocalDate date(JsonNode body, String field, boolean required) {
        String value = required ? required(body, field, 10) : optional(body, field, 10);
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(field + " must be a date (yyyy-MM-dd).");
        }
    }

    private static String upper(String value) {
        return value == null ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
