package com.nsurely.common;

import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The installation's currency (NS-SH08-001, NS-DAT-003, NS-UX-003): one insurer, one ISO 4217 code from
 * {@code nsurely.insurer.currency}. Journals, instalments, GL batches, payouts, reconciliation and money shown to people
 * use it instead of a hard-coded code. BWP when nothing is configured (tests and the demo installation).
 */
@Component
public class InsurerCurrency {

    private static final Pattern ISO = Pattern.compile("[A-Z]{3}");

    private static volatile String code = "BWP";

    public InsurerCurrency(@Value("${nsurely.insurer.currency:BWP}") String configured) {
        code = parse(configured);
    }

    /** The installation currency, e.g. "BWP". */
    public static String code() {
        return code;
    }

    /** True when {@code other} is the installation currency (case-insensitive). */
    public static boolean isInstallation(String other) {
        return other != null && code.equalsIgnoreCase(other.trim());
    }

    static String parse(String configured) {
        if (configured == null || configured.isBlank()) {
            return "BWP";
        }
        String value = configured.trim().toUpperCase(Locale.ROOT);
        if (!ISO.matcher(value).matches()) {
            throw new IllegalStateException("nsurely.insurer.currency '" + configured + "' is not a three-letter ISO 4217"
                    + " code such as BWP.");
        }
        return value;
    }
}
