package com.nsurely.payment;

import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, Long> {

    /** Spec 13 S-11: concurrent triggers queue on this row lock instead of racing. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from PaymentTransaction t where t.providerToken = :token")
    Optional<PaymentTransaction> findByProviderTokenForUpdate(@Param("token") String token);

    @Query("select t from PaymentTransaction t where t.status in :statuses and t.createdAt < :before order by t.createdAt")
    List<PaymentTransaction> findUnsettled(@Param("statuses") Collection<String> statuses,
            @Param("before") LocalDateTime before, Pageable page);

    /**
     * NS-20 / NS-32 reconciliation: open attempts old enough for the sweep, not yet handed to Finance and not waiting
     * for a retry time. Bounded by the page.
     */
    @Query("select t from PaymentTransaction t where t.status in :statuses and t.createdAt < :before"
            + " and t.reconciliationState is null and (t.nextSweepAt is null or t.nextSweepAt <= :now)"
            + " order by t.createdAt")
    List<PaymentTransaction> findDueForSweep(@Param("statuses") Collection<String> statuses,
            @Param("before") LocalDateTime before, @Param("now") LocalDateTime now, Pageable page);

    /** NS-20 / NS-32: the attempt a caller's Idempotency-Key already started on this policy (locking read). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from PaymentTransaction t where t.policyRef = :policy and t.clientKey = :key")
    Optional<PaymentTransaction> findByClientKeyForUpdate(@Param("policy") String policyRef, @Param("key") String key);

    /** NS-20: an external reference already used for a premium received by the same method. */
    @Query("select t from PaymentTransaction t where t.referenceScope = :scope and t.externalReference = :reference")
    Optional<PaymentTransaction> findByExternalReference(@Param("scope") String scope,
            @Param("reference") String reference);

    List<PaymentTransaction> findByPolicyRefAndPeriodStartAndPurposeOrderByIdDesc(
            String policyRef, LocalDate periodStart, String purpose);

    List<PaymentTransaction> findAllByOrderByIdDesc(Pageable page);

    Optional<PaymentTransaction> findByProviderReference(String providerReference);
}
