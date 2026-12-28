package com.nsurely.distribution;

import com.nsurely.portfolio.ProductConfiguration;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * NS-21: whether a product may be sold or serviced through an intermediary on a day.
 *
 * <ol>
 *   <li>A new-business distribution scope for the product ({@code nb_distribution_scope}), when one is recorded, must
 *       name the intermediary's type (AGENT or BROKER).</li>
 *   <li>Otherwise the released product configuration in force on the day (the latest released on or before it, for the
 *       policy's plan first) must list the intermediary channel ("Broker portal", the agent and broker portal).</li>
 *   <li>A product with neither (a catalogue product seeded before configurations) carries no channel restriction.</li>
 * </ol>
 * An active agreement that does not allow the intermediary's channel is not eligible either. An agreement that does
 * not cover the product is left to accrual, which records a NOT_IN_AGREEMENT exception to retry after a new version.
 */
@Component
public class ChannelEligibility {

    /** The configuration channel intermediaries sell through (ProductRelease treats it as the intermediated one). */
    public static final String INTERMEDIARY_CHANNEL = "Broker portal";

    public static final String ELIGIBLE = "ELIGIBLE";
    public static final String UNRESTRICTED = "UNRESTRICTED";
    public static final String EXCEPTION = "EXCEPTION";

    private static final Set<String> RELEASED = Set.of("Active", "Scheduled", "Withdrawn");

    private final EntityManager em;
    private final boolean enabled;

    public ChannelEligibility(EntityManager em,
            @Value("${nsurely.distribution.channel-eligibility:true}") boolean enabled) {
        this.em = em;
        this.enabled = enabled;
    }

    /** {@code eligible}, the basis ({@link #ELIGIBLE} or {@link #UNRESTRICTED}) and a sentence for the record. */
    public record Result(boolean eligible, String basis, String note) {
    }

    public boolean enabled() {
        return enabled;
    }

    /** The channel check for {@code intermediary} selling {@code product} (plan {@code plan}) on {@code day}. */
    public Result check(Intermediary intermediary, String product, String plan, LocalDate day) {
        if (!enabled) {
            return new Result(true, UNRESTRICTED, "Channel check switched off (nsurely.distribution.channel-eligibility)");
        }
        if (product == null || product.isBlank()) {
            return new Result(false, null, "The policy names no product, so its channels cannot be checked.");
        }
        String type = intermediary.getType();
        Agreement agreement = CommissionEventHandler.activeAgreement(em, intermediary, day).orElse(null);
        if (agreement != null && !agreement.coversChannel(type) && !agreement.coversChannel(INTERMEDIARY_CHANNEL)) {
            return new Result(false, null, "Agreement " + agreement.getRef() + " v" + agreement.getVersion() + " of "
                    + intermediary.getName() + " does not allow the " + type.toLowerCase(Locale.ROOT) + " channel.");
        }
        List<String> scope = em.createQuery("select d.channel from NbDistributionScope d where d.product = :p",
                String.class).setParameter("p", product).getResultList();
        if (!scope.isEmpty()) {
            return scope.contains(type)
                    ? new Result(true, ELIGIBLE, product + " is distributed through " + type + " (distribution scope).")
                    : new Result(false, null, product + " is not distributed through the " + type.toLowerCase(Locale.ROOT)
                            + " channel (sold through: " + String.join(", ", scope) + ").");
        }
        ProductConfiguration config = configurationOn(product, plan, day);
        if (config == null) {
            return new Result(true, UNRESTRICTED, product + " has no released configuration naming its channels.");
        }
        List<String> channels = Arrays.stream(config.getChannels() == null ? new String[0]
                : config.getChannels().split(",")).map(String::trim).filter(c -> !c.isEmpty()).toList();
        if (channels.stream().anyMatch(INTERMEDIARY_CHANNEL::equalsIgnoreCase)) {
            return new Result(true, ELIGIBLE, product + " is sold through the " + INTERMEDIARY_CHANNEL + " ("
                    + config.getRef() + ").");
        }
        return new Result(false, null, product + " is not sold through intermediaries: " + config.getRef()
                + " lists " + (channels.isEmpty() ? "no channels" : String.join(", ", channels)) + ", not the "
                + INTERMEDIARY_CHANNEL + ".");
    }

    /** The released configuration of the product in force on {@code day}: the plan's own first, then any. */
    ProductConfiguration configurationOn(String product, String plan, LocalDate day) {
        List<ProductConfiguration> released = em.createQuery("select c from ProductConfiguration c where"
                        + " c.releasedAt is not null and c.status in :released and (c.catalogueProduct = :p"
                        + " or (c.catalogueProduct is null and c.name = :p))", ProductConfiguration.class)
                .setParameter("released", RELEASED).setParameter("p", product).getResultList();
        if (released.isEmpty()) {
            return null;
        }
        LocalDateTime endOfDay = day.plusDays(1).atStartOfDay();
        List<ProductConfiguration> forPlan = plan == null ? List.of()
                : released.stream().filter(c -> plan.equalsIgnoreCase(c.getPlanName())).toList();
        List<ProductConfiguration> pool = forPlan.isEmpty() ? released : forPlan;
        Comparator<ProductConfiguration> byRelease = Comparator.comparing(ProductConfiguration::getReleasedAt);
        return pool.stream().filter(c -> c.getReleasedAt().isBefore(endOfDay)).max(byRelease)
                .orElseGet(() -> pool.stream().min(byRelease).orElse(null));
    }
}
