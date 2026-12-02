package com.example.payment_api;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface LegacyReconciliationAuditRepository extends JpaRepository<LegacyReconciliationAudit, Long> {

    List<LegacyReconciliationAudit> findByMasterTransactionIdOrderByReconciledAtDesc(Long masterTransactionId);
}
