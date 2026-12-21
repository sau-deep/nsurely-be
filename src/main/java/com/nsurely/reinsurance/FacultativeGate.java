package com.nsurely.reinsurance;

import com.nsurely.portfolio.InsurancePolicy;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * NS-SH07-002: facultative acceptance is captured before cover starts. When a policy's cession under the automatic
 * treaty, with the life's other live exposures, would go above the treaty's capacity per life, its cover is not
 * activated until the excess is accepted facultatively: the first premium refers the excess (a REFERRED placement,
 * kept even though the premium itself is refused) and the policy stays Pending Payment while it is referred or
 * offered. Once the reinsurer accepts, the premium activates cover and the exposure links that placement. A declined
 * placement keeps the cover from starting until the insurer decides (a new placement or reduced cover).
 * {@code nsurely.reinsurance.facultative-gates-activation} (on by default) switches the gate.
 */
@Component
public class FacultativeGate {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final EntityManager em;
    private final CessionEventHandler cessions;
    private final TransactionTemplate own;
    private final boolean enabled;

    public FacultativeGate(EntityManager em, CessionEventHandler cessions, PlatformTransactionManager transactions,
            @Value("${nsurely.reinsurance.facultative-gates-activation:true}") boolean enabled) {
        this.em = em;
        this.cessions = cessions;
        this.own = new TransactionTemplate(transactions);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.enabled = enabled;
    }

    /** Why the policy's cover cannot start yet for want of facultative acceptance, or null when it may. */
    public String activationBlocker(InsurancePolicy policy, LocalDate on) {
        if (!enabled || policy.getAmount() == null || policy.getCustomerRef() == null) {
            return null;
        }
        Treaty treaty = cessions.automaticTreaty(policy.getProduct(), on).orElse(null);
        if (treaty == null || treaty.getCapacity() == null) {
            return null;
        }
        BigDecimal sumAssured = policy.getAmount().setScale(2, RoundingMode.HALF_UP);
        BigDecimal othersSum = BigDecimal.ZERO;
        BigDecimal othersRetained = BigDecimal.ZERO;
        BigDecimal othersCeded = BigDecimal.ZERO;
        for (Exposure other : em.createQuery("select e from Exposure e where e.customerRef = :customer and e.treaty = :t"
                        + " and e.status = :active and e.policyRef <> :ref", Exposure.class)
                .setParameter("customer", policy.getCustomerRef()).setParameter("t", treaty)
                .setParameter("active", Exposure.ACTIVE).setParameter("ref", policy.getRef()).getResultList()) {
            othersSum = othersSum.add(other.getSumAssured());
            othersRetained = othersRetained.add(other.getRetainedSum());
            othersCeded = othersCeded.add(other.getCededSum());
        }
        BigDecimal ceded = Treaty.QUOTA_SHARE.equals(treaty.getTreatyType())
                ? sumAssured.multiply(treaty.getCededPercent()).divide(HUNDRED, 2, RoundingMode.HALF_UP)
                : sumAssured.subtract(sumAssured.min(treaty.getRetention().subtract(othersRetained).max(BigDecimal.ZERO)));
        BigDecimal room = treaty.getCapacity().subtract(othersCeded).max(BigDecimal.ZERO);
        BigDecimal excess = ceded.subtract(room).setScale(2, RoundingMode.HALF_UP);
        if (excess.signum() <= 0) {
            return null;
        }
        List<Facultative> placements = em.createQuery("select f from Facultative f where f.policyRef = :ref"
                + " order by f.id desc", Facultative.class).setParameter("ref", policy.getRef()).getResultList();
        Facultative latest = placements.isEmpty() ? null : placements.get(0);
        if (latest != null && Facultative.ACCEPTED.equals(latest.getStatus())) {
            return null;
        }
        if (latest != null && !Facultative.DECLINED.equals(latest.getStatus())) {
            return "Cover on " + policy.getRef() + " cannot start yet: " + excess.toPlainString() + " above "
                    + treaty.getRef() + "'s capacity per life is referred for facultative placement ("
                    + latest.getRef() + ", " + latest.getStatus().toLowerCase(java.util.Locale.ROOT)
                    + "). The premium is not applied until the reinsurer accepts.";
        }
        if (latest != null) {
            return "Cover on " + policy.getRef() + " cannot start: facultative placement " + latest.getRef()
                    + " was declined. Place the excess again or reduce the cover before taking the premium.";
        }
        String reason = "Life " + policy.getCustomerRef() + " would cede " + othersCeded.add(ceded).toPlainString()
                + " under " + treaty.getRef() + ", above its capacity of " + treaty.getCapacity().toPlainString()
                + " (referred before cover starts)";
        BigDecimal aggregate = othersSum.add(sumAssured);
        String ref = own.execute(status -> {
            Facultative referral = new Facultative(policy.getRef(), policy.getCustomerRef(), policy.getProduct(),
                    sumAssured, aggregate, excess, em.find(Treaty.class, treaty.getId()), reason);
            em.persist(referral);
            em.flush();
            referral.numbered();
            return referral.getRef();
        });
        return "Cover on " + policy.getRef() + " cannot start yet: " + excess.toPlainString() + " above "
                + treaty.getRef() + "'s capacity per life has been referred for facultative placement (" + ref
                + "). The premium is not applied until the reinsurer accepts.";
    }
}
