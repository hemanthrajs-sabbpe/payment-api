package com.example.payment_api;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "legacy_reconciliation_audit")
public class LegacyReconciliationAudit {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "master_transaction_id", nullable = false)
    private Long masterTransactionId;

    @Column(name = "previous_ownership_status", nullable = false, length = 30)
    private String previousOwnershipStatus;

    @Column(name = "new_ownership_status", nullable = false, length = 30)
    private String newOwnershipStatus;

    @Column(name = "assigned_user_id", nullable = false)
    private Long assignedUserId;

    @Column(name = "assigned_organization_id", length = 64)
    private String assignedOrganizationId;

    @Column(name = "reconciled_by_user_id", nullable = false)
    private Long reconciledByUserId;

    @Column(name = "reconciliation_note", nullable = false, length = 500)
    private String reconciliationNote;

    @Column(name = "reconciled_at", nullable = false, updatable = false)
    private LocalDateTime reconciledAt;

    public LegacyReconciliationAudit() {
    }

    @PrePersist
    protected void onCreate() {
        if (this.reconciledAt == null) {
            this.reconciledAt = LocalDateTime.now();
        }
    }

    public Long getId() { return id; }
    public Long getMasterTransactionId() { return masterTransactionId; }
    public void setMasterTransactionId(Long masterTransactionId) { this.masterTransactionId = masterTransactionId; }
    public String getPreviousOwnershipStatus() { return previousOwnershipStatus; }
    public void setPreviousOwnershipStatus(String previousOwnershipStatus) { this.previousOwnershipStatus = previousOwnershipStatus; }
    public String getNewOwnershipStatus() { return newOwnershipStatus; }
    public void setNewOwnershipStatus(String newOwnershipStatus) { this.newOwnershipStatus = newOwnershipStatus; }
    public Long getAssignedUserId() { return assignedUserId; }
    public void setAssignedUserId(Long assignedUserId) { this.assignedUserId = assignedUserId; }
    public String getAssignedOrganizationId() { return assignedOrganizationId; }
    public void setAssignedOrganizationId(String assignedOrganizationId) { this.assignedOrganizationId = assignedOrganizationId; }
    public Long getReconciledByUserId() { return reconciledByUserId; }
    public void setReconciledByUserId(Long reconciledByUserId) { this.reconciledByUserId = reconciledByUserId; }
    public String getReconciliationNote() { return reconciliationNote; }
    public void setReconciliationNote(String reconciliationNote) { this.reconciliationNote = reconciliationNote; }
    public LocalDateTime getReconciledAt() { return reconciledAt; }
}
