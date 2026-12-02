package com.example.payment_api;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, Long> {

    Optional<PaymentAttempt> findByPaymentId(Long paymentId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM PaymentAttempt a WHERE a.paymentId = :paymentId")
    Optional<PaymentAttempt> findByPaymentIdForUpdate(@Param("paymentId") Long paymentId);

    List<PaymentAttempt> findByMasterTransactionIdOrderByAttemptNumberAsc(Long masterTransactionId);

    List<PaymentAttempt> findByMasterTransactionIdInOrderByAttemptNumberAsc(Collection<Long> masterTransactionIds);

    List<PaymentAttempt> findByAllocationIdOrderByAttemptNumberAsc(Long allocationId);

    Optional<PaymentAttempt> findTopByMasterTransactionIdAndAllocationIdOrderByAttemptNumberDesc(
            Long masterTransactionId, Long allocationId);

    Optional<PaymentAttempt> findTopByMasterTransactionIdAndAllocationIdIsNullOrderByAttemptNumberDesc(
            Long masterTransactionId);

    @Query("SELECT COALESCE(MAX(a.attemptNumber), 0) FROM PaymentAttempt a WHERE a.masterTransactionId = :masterTransactionId")
    int findMaxAttemptNumber(@Param("masterTransactionId") Long masterTransactionId);

    List<PaymentAttempt> findByMasterTransactionIdAndStatusIn(Long masterTransactionId, Collection<String> statuses);

    List<PaymentAttempt> findByMasterTransactionIdAndAllocationIdAndStatusIn(
            Long masterTransactionId, Long allocationId, Collection<String> statuses);
}
