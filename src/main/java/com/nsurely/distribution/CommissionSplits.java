package com.nsurely.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.audit.evidence.EvidenceChain;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH06-004: commission splits. The shares named for a policy replace any earlier split and must add up to 100.
 * Accrual then writes one line per share.
 */
@Service
public class CommissionSplits {

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public CommissionSplits(EntityManager em, PlatformSecurityContext security, EvidenceChain audit) {
        this.em = em;
        this.security = security;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> of(String policyRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_DISTRIBUTION");
        return views(policyRef);
    }

    /**
     * {policyRef, effectiveFrom, shares:[{intermediaryRef, percent}]}. At least two shares, adding up to 100.
     */
    @Transactional
    public List<Map<String, Object>> replace(JsonNode body) {
        var user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_DISTRIBUTION");
        String policyRef = text(body, "policyRef");
        if (em.createQuery("select count(p) from InsurancePolicy p where p.ref = :ref", Long.class)
                .setParameter("ref", policyRef).getSingleResult() == 0) {
            throw new NotFoundException("Policy " + policyRef + " not found");
        }
        LocalDate from;
        try {
            from = LocalDate.parse(text(body, "effectiveFrom"));
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("effectiveFrom must be yyyy-MM-dd.");
        }
        JsonNode shares = body.path("shares");
        if (!shares.isArray() || shares.size() < 2) {
            throw new IllegalArgumentException("A split needs at least two shares.");
        }
        List<CommissionSplit> rows = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (JsonNode share : shares) {
            String intermediary = share.path("intermediaryRef").asText("").trim();
            if (intermediary.isEmpty() || !seen.add(intermediary)) {
                throw new IllegalArgumentException("Each share needs its own intermediary.");
            }
            if (em.createQuery("select count(i) from Intermediary i where i.ref = :ref", Long.class)
                    .setParameter("ref", intermediary).getSingleResult() == 0) {
                throw new NotFoundException("Intermediary " + intermediary + " not found");
            }
            BigDecimal percent;
            try {
                percent = new BigDecimal(share.path("percent").asText("").trim()).setScale(2, RoundingMode.HALF_UP);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Each share needs a percent.");
            }
            if (percent.signum() <= 0 || percent.compareTo(new BigDecimal("100")) > 0) {
                throw new IllegalArgumentException("A share must be above 0 and at most 100.");
            }
            total = total.add(percent);
            rows.add(new CommissionSplit(policyRef, intermediary, percent, from, user.getUsername()));
        }
        if (total.compareTo(new BigDecimal("100.00")) != 0) {
            throw new IllegalArgumentException("Shares add up to " + total.toPlainString() + ", not 100.");
        }
        em.createQuery("delete from CommissionSplit s where s.policyRef = :ref").setParameter("ref", policyRef)
                .executeUpdate();
        rows.forEach(em::persist);
        audit.record(user.getUsername(), "Commission split recorded", "Policy", policyRef,
                rows.size() + " shares from " + from);
        return views(policyRef);
    }

    private List<Map<String, Object>> views(String policyRef) {
        return em.createQuery("select s from CommissionSplit s where s.policyRef = :ref order by s.id",
                        CommissionSplit.class)
                .setParameter("ref", policyRef)
                .getResultList()
                .stream()
                .map(s -> {
                    Map<String, Object> v = new LinkedHashMap<>();
                    v.put("policyRef", policyRef);
                    v.put("intermediaryRef", s.getIntermediaryRef());
                    v.put("percent", s.getSharePercent());
                    return v;
                })
                .toList();
    }

    private static String text(JsonNode body, String field) {
        String v = body == null ? "" : body.path(field).asText("").trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return v;
    }
}
