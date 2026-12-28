package com.nsurely.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsurely.common.exception.NotFoundException;
import com.nsurely.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-SH05-003/005/006: more than one benefit and more than one payee on a claim, and an income-protection instalment
 * date. Lines are refused once they would add up to more than the claim.
 */
@Service
public class ClaimShares {

    private final EntityManager em;
    private final PlatformSecurityContext security;

    public ClaimShares(EntityManager em, PlatformSecurityContext security) {
        this.em = em;
        this.security = security;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> lines(String claimRef) {
        security.authenticatedUser().validateHasPermissionTo("READ_CLAIM");
        require(claimRef);
        return views(claimRef);
    }

    /** {benefit, amount, payeeName?, payeeAccount?, dueDate?} */
    @Transactional
    public List<Map<String, Object>> add(String claimRef, JsonNode body) {
        com.nsurely.security.domain.AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo("ASSESS_CLAIM") && !user.hasPermissionTo("UPDATE_CLAIM")) {
            user.validateHasPermissionTo("ASSESS_CLAIM");
        }
        InsuranceClaim claim = require(claimRef);
        String benefit = text(body, "benefit");
        if (benefit.length() > 80) {
            throw new IllegalArgumentException("The benefit name is too long.");
        }
        BigDecimal amount;
        try {
            amount = new BigDecimal(body.path("amount").asText("").trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Give the line amount.");
        }
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("A benefit line must be above zero.");
        }
        boolean income = claim.getClaimType() != null && claim.getClaimType().toUpperCase().contains("INCOME");
        LocalDate due = null;
        String dueText = body.path("dueDate").asText("").trim();
        if (!dueText.isEmpty()) {
            try {
                due = LocalDate.parse(dueText);
            } catch (DateTimeParseException ex) {
                throw new IllegalArgumentException("dueDate must be yyyy-MM-dd.");
            }
        } else if (income) {
            throw new IllegalArgumentException("An income-protection instalment needs its due date.");
        }
        BigDecimal already = em.createQuery("select coalesce(sum(l.amount), 0) from ClaimBenefitLine l"
                        + " where l.claimRef = :ref", BigDecimal.class)
                .setParameter("ref", claimRef)
                .getSingleResult();
        if (already.add(amount).compareTo(claim.getAmount()) > 0) {
            throw new IllegalArgumentException("Benefit lines would exceed the claim amount of " + claim.getAmount()
                    + ".");
        }
        Integer last = em.createQuery("select max(l.lineNo) from ClaimBenefitLine l where l.claimRef = :ref",
                Integer.class).setParameter("ref", claimRef).getSingleResult();
        String payee = blank(body.path("payeeName").asText(null));
        String account = blank(body.path("payeeAccount").asText(null));
        em.persist(new ClaimBenefitLine(claimRef, last == null ? 1 : last + 1, benefit, amount, payee, account, due,
                user.getUsername()));
        return views(claimRef);
    }

    private List<Map<String, Object>> views(String claimRef) {
        return em.createQuery("select l from ClaimBenefitLine l where l.claimRef = :ref order by l.lineNo",
                        ClaimBenefitLine.class)
                .setParameter("ref", claimRef)
                .getResultList()
                .stream()
                .map(l -> {
                    Map<String, Object> v = new LinkedHashMap<>();
                    v.put("lineNo", l.getLineNo());
                    v.put("benefit", l.getBenefit());
                    v.put("amount", l.getAmount());
                    v.put("payeeName", l.getPayeeName());
                    v.put("payeeAccount", l.getPayeeAccount());
                    v.put("dueDate", l.getDueDate());
                    return v;
                })
                .toList();
    }

    private InsuranceClaim require(String ref) {
        return em.createQuery("select c from InsuranceClaim c where c.ref = :ref", InsuranceClaim.class)
                .setParameter("ref", ref)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Claim " + ref + " not found"));
    }

    private static String text(JsonNode body, String field) {
        String v = body == null ? "" : body.path(field).asText("").trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return v;
    }

    private static String blank(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        return v.length() <= 200 ? v : v.substring(0, 200);
    }
}
