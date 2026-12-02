package com.example.payment_api;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface PaymentRefundRepository extends JpaRepository<PaymentRefund, Long> {

    Optional<PaymentRefund> findByPaymentAttemptIdAndProviderRefundRef(Long paymentAttemptId, String providerRefundRef);

    List<PaymentRefund> findByPaymentAttemptIdOrderByRefundedAtAsc(Long paymentAttemptId);

    List<PaymentRefund> findByMasterTransactionIdOrderByRefundedAtAsc(Long masterTransactionId);
}
