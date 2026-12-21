package com.nsurely.rating;

import com.nsurely.common.MoneyRounding;
import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * NS-IL02-005: an underwriting loading is priced by the rating service, not by underwriting. The loaded premium is the
 * base premium increased by the loading percentage, rounded once at the end to the installation's minor unit, and
 * the trace says how it was reached so the offer can be reproduced.
 */
public final class Loadings {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** The loaded premium and how it was worked out. */
    public record Loaded(BigDecimal basePremium, BigDecimal loadingPercent, BigDecimal loadingAmount,
            BigDecimal premium, String trace) {
    }

    private Loadings() {
    }

    public static Loaded apply(BigDecimal basePremium, BigDecimal loadingPercent) {
        if (basePremium == null) {
            throw new IllegalArgumentException("A loading needs the premium it applies to.");
        }
        BigDecimal pct = loadingPercent == null ? BigDecimal.ZERO : loadingPercent;
        if (pct.signum() < 0) {
            throw new IllegalArgumentException("A loading cannot be negative.");
        }
        BigDecimal amount = basePremium.multiply(pct).divide(HUNDRED, 10, RoundingMode.HALF_UP);
        BigDecimal premium = MoneyRounding.round(basePremium.add(amount));
        String trace = "base " + basePremium.toPlainString() + " + loading " + pct.stripTrailingZeros().toPlainString()
                + "% (" + MoneyRounding.round(amount).toPlainString() + ") = " + premium.toPlainString();
        return new Loaded(basePremium, pct, MoneyRounding.round(amount), premium, trace);
    }
}
