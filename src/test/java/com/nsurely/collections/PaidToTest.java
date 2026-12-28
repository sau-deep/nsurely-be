package com.nsurely.collections;

import static org.assertj.core.api.Assertions.assertThat;

import com.nsurely.portfolio.InsurancePolicy;
import com.nsurely.portfolio.PolicyWorkflow;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** NS-33: the one paid-to calculation shown on the policy account, the premium confirmation and the claim. */
class PaidToTest {

    private static final LocalDate JAN = LocalDate.of(2026, 1, 1);

    @Test
    void paidToIsTheEndOfTheLastPaidInstalmentInTheUnbrokenSettledRun() {
        InsurancePolicy policy = policy(PolicyWorkflow.ACTIVE, LocalDate.of(2026, 4, 1));
        assertThat(BillingService.paidTo(policy, List.of(instalment(0, Instalment.PAID), instalment(1, Instalment.PAID),
                instalment(2, Instalment.DUE), instalment(3, Instalment.PAID)))).isEqualTo(LocalDate.of(2026, 2, 28));
    }

    @Test
    void aWaivedPeriodNeitherBreaksTheRunNorMovesTheDate() {
        InsurancePolicy policy = policy(PolicyWorkflow.ACTIVE, null);
        assertThat(BillingService.paidTo(policy, List.of(instalment(0, Instalment.PAID),
                instalment(1, Instalment.WAIVED), instalment(2, Instalment.PAID)))).isEqualTo(LocalDate.of(2026, 3, 31));
        assertThat(BillingService.paidTo(policy, List.of(instalment(0, Instalment.PAID),
                instalment(1, Instalment.WAIVED)))).isEqualTo(LocalDate.of(2026, 1, 31));
    }

    @Test
    void nothingIsPaidBeforeTheFirstPremiumOrWhenNoInstalmentIsPaid() {
        assertThat(BillingService.paidTo(policy(PolicyWorkflow.PENDING_PAYMENT, LocalDate.of(2026, 2, 1)),
                List.of())).isNull();
        assertThat(BillingService.paidTo(policy(PolicyWorkflow.ACTIVE, LocalDate.of(2026, 2, 1)),
                List.of(instalment(0, Instalment.PART_PAID)))).isNull();
    }

    @Test
    void aPolicyWithoutALedgerIsPaidToTheDayBeforeItsNextDueDate() {
        assertThat(BillingService.paidTo(policy(PolicyWorkflow.ACTIVE, LocalDate.of(2026, 3, 1)), List.of()))
                .isEqualTo(LocalDate.of(2026, 2, 28));
        assertThat(BillingService.paidTo(policy(PolicyWorkflow.ACTIVE, null), List.of())).isNull();
    }

    private static Instalment instalment(int month, String status) {
        LocalDate start = JAN.plusMonths(month);
        Instalment i = new Instalment("BIL-" + month, "POL-1", "CUS-1", start, start.plusMonths(1).minusDays(1),
                BigDecimal.TEN, "PREMIUM", "test");
        i.status(status);
        return i;
    }

    private static InsurancePolicy policy(String status, LocalDate nextDue) {
        InsurancePolicy policy = new InsurancePolicy();
        policy.setStatus(status);
        policy.setNextPremiumDue(nextDue);
        return policy;
    }
}
