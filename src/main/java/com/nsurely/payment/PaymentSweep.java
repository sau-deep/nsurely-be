package com.nsurely.payment;

import com.nsurely.controls.StaffAlertService;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Trigger 3 — the safety net (spec 13 §6.3): every 15 minutes, not hourly (S-20), settle every transaction the
 * browser return and the callback left open. Older than two minutes so the live paths win; one failing row never
 * stops the batch (S-21). Settlement itself is idempotent and row-locked, so a second instance running the sweep at
 * the same time is safe (S-11).
 *
 * <p>NS-20 / NS-32 reconciliation: each pass takes a bounded batch. An attempt is only ever settled on the provider's
 * verified answer, never because time ran out: an attempt the provider still reports pending expires unpaid when its
 * session ends, and no receipt is written. A pass that fails with an error is retried with a growing delay up to
 * {@code max-attempts}; then, and for an attempt that never reached the provider, it goes to Finance as a
 * reconciliation exception (a staff alert for {@code READ_PAYMENT}) and the sweep stops retrying it. The job runs as
 * the system: it approves nothing and changes nothing the provider did not confirm.
 */
@Component
public class PaymentSweep {

    private static final Logger log = LoggerFactory.getLogger(PaymentSweep.class);
    private static final List<String> OPEN = List.of(
            PaymentTransaction.CREATED, PaymentTransaction.REDIRECTED, PaymentTransaction.PENDING_VERIFICATION);

    private final PaymentTransactionRepository transactions;
    private final PaymentSettlementService settlement;
    private final StaffAlertService alerts;
    private final TransactionTemplate separate;
    private final int batchSize;
    private final int maxAttempts;
    private final long retryMinutes;

    public PaymentSweep(PaymentTransactionRepository transactions, PaymentSettlementService settlement,
            StaffAlertService alerts, PlatformTransactionManager transactionManager,
            @Value("${nsurely.payments.sweep.batch-size:200}") int batchSize,
            @Value("${nsurely.payments.sweep.max-attempts:5}") int maxAttempts,
            @Value("${nsurely.payments.sweep.retry-minutes:15}") long retryMinutes) {
        this.transactions = transactions;
        this.settlement = settlement;
        this.alerts = alerts;
        this.separate = new TransactionTemplate(transactionManager);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.batchSize = Math.max(1, batchSize);
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryMinutes = Math.max(1, retryMinutes);
    }

    @Scheduled(cron = "${nsurely.payments.sweep-cron:0 */15 * * * *}")
    public void scheduled() {
        sweep(LocalDateTime.now().minusMinutes(2));
    }

    /** Returns how many transactions reached a terminal state. */
    public int sweep(LocalDateTime createdBefore) {
        int settled = 0;
        LocalDateTime now = LocalDateTime.now();
        for (PaymentTransaction tx : transactions.findDueForSweep(OPEN, createdBefore, now,
                PageRequest.of(0, batchSize))) {
            Long id = tx.getId();
            try {
                if (tx.getProviderToken() == null) {
                    if (tx.getExpiresAt().isBefore(now)) {
                        neverReachedProvider(id);
                    }
                    continue;
                }
                if (settlement.settle(tx.getProviderToken(), PaymentSettlementService.SWEEP).isTerminal()) {
                    settled++;
                }
            } catch (RuntimeException ex) {
                log.error("Payment sweep failed for transaction {}", id, ex);
                failed(id, ex);
            }
        }
        return settled;
    }

    /** Records a failed pass; after the last allowed attempt the transaction is Finance's to reconcile. */
    private void failed(Long id, RuntimeException ex) {
        try {
            separate.executeWithoutResult(status -> {
                PaymentTransaction tx = transactions.findById(id).orElse(null);
                if (tx == null || tx.isTerminal()) {
                    return;
                }
                boolean exhausted = tx.getSweepAttempts() + 1 >= maxAttempts;
                long delay = retryMinutes << Math.min(tx.getSweepAttempts(), 6);
                String error = ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : ": " + ex.getMessage());
                tx.sweepFailed(error, LocalDateTime.now().plusMinutes(delay), exhausted);
                // Read after sweepFailed, so the alert names the final count, this pass included.
                int attempts = tx.getSweepAttempts();
                if (exhausted) {
                    alerts.raise("PAYMENT_RECONCILIATION", "READ_PAYMENT", "Reconcile transaction " + id
                                    + " on " + tx.getPolicyRef(),
                            "Transaction " + id + " (" + tx.getCurrency() + " " + tx.getAmount() + ", "
                                    + tx.getPaymentMethod() + ") could not be verified with " + tx.getProvider()
                                    + " after " + attempts + " attempts: " + error + ". No receipt was"
                                    + " written. Check it with the provider, then apply or refund it.",
                            "reconcile:" + id, "system");
                }
            });
        } catch (RuntimeException recordFailure) {
            log.error("Could not record the failed sweep pass for transaction {}", id, recordFailure);
        }
    }

    /** An attempt with no provider token past its session: nothing can be verified, so Finance checks it. */
    private void neverReachedProvider(Long id) {
        separate.executeWithoutResult(status -> {
            PaymentTransaction tx = transactions.findById(id).orElse(null);
            if (tx == null || tx.isTerminal() || tx.getReconciliationState() != null) {
                return;
            }
            tx.reconciliationException("No provider token: the attempt never reached the provider.");
            alerts.raise("PAYMENT_RECONCILIATION", "READ_PAYMENT", "Reconcile transaction " + id + " on "
                            + tx.getPolicyRef(),
                    "Transaction " + id + " (" + tx.getCurrency() + " " + tx.getAmount() + ") never received a"
                            + " provider token and cannot be verified. No receipt was written. Check with "
                            + tx.getProvider() + " whether any money was taken.",
                    "reconcile:" + id, "system");
        });
    }
}
