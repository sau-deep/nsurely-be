package com.nsurely.distribution;

import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * NS-SH06-002: commission rate bands. A band names the product and intermediary type and, optionally, the
 * intermediary's level, the policy's premium basis (MONTHLY, ANNUAL, SINGLE), a range of months in force and the
 * agreement version it belongs to. The most specific band in force on the premium date sets the rate; with no band
 * the base rule's initial or renewal rate applies.
 */
final class CommissionBands {

    record Band(long id, BigDecimal ratePercent, String level, String basis, Integer fromMonth, Integer toMonth,
            Integer agreementVersion) {
        String describe() {
            return (level == null ? "any level" : "level " + level) + ", " + (basis == null ? "any basis" : basis)
                    + ", months " + (fromMonth == null ? 0 : fromMonth) + "-" + (toMonth == null ? "∞" : toMonth)
                    + (agreementVersion == null ? "" : ", agreement v" + agreementVersion);
        }
    }

    private CommissionBands() {
    }

    static Band find(EntityManager em, String product, Intermediary intermediary, Agreement agreement,
            String policyRef, LocalDate on) {
        List<?> policy = em.createNativeQuery("select premium_frequency, cover_start_date from ins_policy where"
                + " record_ref = ?").setParameter(1, policyRef).getResultList();
        String frequency = null;
        long months = 0;
        if (!policy.isEmpty()) {
            Object[] p = (Object[]) policy.get(0);
            frequency = p[0] == null ? null : p[0].toString().toUpperCase(java.util.Locale.ROOT);
            LocalDate start = p[1] == null ? null : p[1] instanceof java.sql.Date d ? d.toLocalDate()
                    : LocalDate.parse(p[1].toString().substring(0, 10));
            months = start == null || start.isAfter(on) ? 0 : ChronoUnit.MONTHS.between(start, on);
        }
        String basis = frequency == null ? null : frequency.contains("SINGLE") ? "SINGLE"
                : frequency.contains("ANNUAL") || frequency.contains("YEAR") ? "ANNUAL" : "MONTHLY";
        List<?> levels = em.createNativeQuery("select commission_level from dist_intermediary where id = ?")
                .setParameter(1, intermediary.getId()).getResultList();
        String level = levels.isEmpty() || levels.get(0) == null ? null : levels.get(0).toString();
        Integer agreementVersion = agreement == null ? null : agreement.getVersion();
        List<?> rows = em.createNativeQuery("select id, rate_percent, intermediary_level, premium_basis, from_month,"
                        + " to_month, agreement_version from dist_commission_band where product = ? and intermediary_type = ?"
                        + " and effective_from <= ? and (effective_to is null or effective_to >= ?)"
                        + " and (intermediary_level is null or intermediary_level = ?)"
                        + " and (premium_basis is null or premium_basis = ?)"
                        + " and (from_month is null or from_month <= ?) and (to_month is null or to_month >= ?)"
                        + " and (agreement_version is null or agreement_version = ?)"
                        + " order by (case when intermediary_level is null then 0 else 1 end"
                        + " + case when premium_basis is null then 0 else 1 end"
                        + " + case when agreement_version is null then 0 else 1 end"
                        + " + case when from_month is null and to_month is null then 0 else 1 end) desc, id desc")
                .setParameter(1, product).setParameter(2, intermediary.getType()).setParameter(3, on)
                .setParameter(4, on).setParameter(5, level == null ? "" : level).setParameter(6, basis == null ? "" : basis)
                .setParameter(7, months).setParameter(8, months)
                .setParameter(9, agreementVersion == null ? -1 : agreementVersion).getResultList();
        if (rows.isEmpty()) {
            return null;
        }
        Object[] r = (Object[]) rows.get(0);
        return new Band(((Number) r[0]).longValue(), new BigDecimal(r[1].toString()), (String) r[2], (String) r[3],
                r[4] == null ? null : ((Number) r[4]).intValue(), r[5] == null ? null : ((Number) r[5]).intValue(),
                r[6] == null ? null : ((Number) r[6]).intValue());
    }
}
