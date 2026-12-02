package com.example.payment_api;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;

@Entity
@Table(name = "master_transactions")
public class MasterTransaction {

    public static final String MODE_STANDALONE = "STANDALONE";
    public static final String MODE_SPLIT = "SPLIT";

    public static final String OWNERSHIP_ASSIGNED = "ASSIGNED";
    public static final String OWNERSHIP_LEGACY_UNASSIGNED = "LEGACY_UNASSIGNED";
    public static final String OWNERSHIP_RECONCILED = "RECONCILED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "master_ref", nullable = false, unique = true, length = 64)
    private String masterRef;

    @Column(name = "owner_scope_key", nullable = false, length = 100)
    private String ownerScopeKey;

    @Column(name = "original_order_ref", length = 128)
    private String originalOrderRef;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "transaction_mode", nullable = false, length = 20)
    private String transactionMode;

    @Column(name = "split_id", unique = true)
    private Long splitId;

    @Column(name = "created_by_user_id")
    private Long createdByUserId;

    @Column(name = "organization_id", length = 64)
    private String organizationId;

    @Column(name = "branch_id")
    private Long branchId;

    @Column(name = "ownership_status", nullable = false, length = 30)
    private String ownershipStatus = OWNERSHIP_ASSIGNED;

    @Column(name = "reconciled_by_user_id")
    private Long reconciledByUserId;

    @Column(name = "reconciled_at")
    private LocalDateTime reconciledAt;

    @Column(name = "reconciliation_note", length = 500)
    private String reconciliationNote;

    @Column(name = "customer_name", length = 255)
    private String customerName;

    @Column(name = "customer_email", length = 150)
    private String customerEmail;

    @Column(name = "customer_phone", length = 30)
    private String customerPhone;

    @Column(name = "bill_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal billAmount;

    @Column(name = "currency_code", nullable = false, length = 3)
    private String currencyCode = "INR";

    @Column(name = "paid_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal paidAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "refunded_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal refundedAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "net_paid_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal netPaidAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "remaining_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal remainingAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "overpaid_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal overpaidAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "status", nullable = false, length = 30)
    private String status = "CREATED";

    @Column(name = "payment_method_summary", length = 255)
    private String paymentMethodSummary;

    @Column(name = "record_source", nullable = false, length = 30)
    private String recordSource = "RUNTIME";

    @Column(name = "business_created_at")
    private LocalDateTime businessCreatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    public MasterTransaction() {
    }

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        this.updatedAt = now;
        if (this.businessCreatedAt == null && "RUNTIME".equals(this.recordSource)) {
            this.businessCreatedAt = this.createdAt;
        }
        normalizeAmounts();
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
        normalizeAmounts();
    }

    public void normalizeAmounts() {
        BigDecimal zero = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        this.billAmount = this.billAmount != null ? this.billAmount.setScale(2, RoundingMode.HALF_UP) : zero;
        this.paidAmount = this.paidAmount != null ? this.paidAmount.setScale(2, RoundingMode.HALF_UP) : zero;
        this.refundedAmount = this.refundedAmount != null ? this.refundedAmount.setScale(2, RoundingMode.HALF_UP) : zero;
        this.netPaidAmount = this.paidAmount.subtract(this.refundedAmount).setScale(2, RoundingMode.HALF_UP);
        this.remainingAmount = this.billAmount.subtract(this.netPaidAmount).max(zero).setScale(2, RoundingMode.HALF_UP);
        this.overpaidAmount = this.netPaidAmount.subtract(this.billAmount).max(zero).setScale(2, RoundingMode.HALF_UP);
    }

    public Long getId() { return id; }
    public String getMasterRef() { return masterRef; }
    public void setMasterRef(String masterRef) { this.masterRef = masterRef; }
    public String getOwnerScopeKey() { return ownerScopeKey; }
    public void setOwnerScopeKey(String ownerScopeKey) { this.ownerScopeKey = ownerScopeKey; }
    public String getOriginalOrderRef() { return originalOrderRef; }
    public void setOriginalOrderRef(String originalOrderRef) { this.originalOrderRef = originalOrderRef; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public String getTransactionMode() { return transactionMode; }
    public void setTransactionMode(String transactionMode) { this.transactionMode = transactionMode; }
    public Long getSplitId() { return splitId; }
    public void setSplitId(Long splitId) { this.splitId = splitId; }
    public Long getCreatedByUserId() { return createdByUserId; }
    public void setCreatedByUserId(Long createdByUserId) { this.createdByUserId = createdByUserId; }
    public String getOrganizationId() { return organizationId; }
    public void setOrganizationId(String organizationId) { this.organizationId = organizationId; }
    public Long getBranchId() { return branchId; }
    public void setBranchId(Long branchId) { this.branchId = branchId; }
    public String getOwnershipStatus() { return ownershipStatus; }
    public void setOwnershipStatus(String ownershipStatus) { this.ownershipStatus = ownershipStatus; }
    public Long getReconciledByUserId() { return reconciledByUserId; }
    public void setReconciledByUserId(Long reconciledByUserId) { this.reconciledByUserId = reconciledByUserId; }
    public LocalDateTime getReconciledAt() { return reconciledAt; }
    public void setReconciledAt(LocalDateTime reconciledAt) { this.reconciledAt = reconciledAt; }
    public String getReconciliationNote() { return reconciliationNote; }
    public void setReconciliationNote(String reconciliationNote) { this.reconciliationNote = reconciliationNote; }
    public String getCustomerName() { return customerName; }
    public void setCustomerName(String customerName) { this.customerName = customerName; }
    public String getCustomerEmail() { return customerEmail; }
    public void setCustomerEmail(String customerEmail) { this.customerEmail = customerEmail; }
    public String getCustomerPhone() { return customerPhone; }
    public void setCustomerPhone(String customerPhone) { this.customerPhone = customerPhone; }
    public BigDecimal getBillAmount() { return billAmount; }
    public void setBillAmount(BigDecimal billAmount) { this.billAmount = billAmount; }
    public String getCurrencyCode() { return currencyCode; }
    public void setCurrencyCode(String currencyCode) { this.currencyCode = currencyCode; }
    public BigDecimal getPaidAmount() { return paidAmount; }
    public void setPaidAmount(BigDecimal paidAmount) { this.paidAmount = paidAmount; }
    public BigDecimal getRefundedAmount() { return refundedAmount; }
    public void setRefundedAmount(BigDecimal refundedAmount) { this.refundedAmount = refundedAmount; }
    public BigDecimal getNetPaidAmount() { return netPaidAmount; }
    public void setNetPaidAmount(BigDecimal netPaidAmount) { this.netPaidAmount = netPaidAmount; }
    public BigDecimal getRemainingAmount() { return remainingAmount; }
    public void setRemainingAmount(BigDecimal remainingAmount) { this.remainingAmount = remainingAmount; }
    public BigDecimal getOverpaidAmount() { return overpaidAmount; }
    public void setOverpaidAmount(BigDecimal overpaidAmount) { this.overpaidAmount = overpaidAmount; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getPaymentMethodSummary() { return paymentMethodSummary; }
    public void setPaymentMethodSummary(String paymentMethodSummary) { this.paymentMethodSummary = paymentMethodSummary; }
    public String getRecordSource() { return recordSource; }
    public void setRecordSource(String recordSource) { this.recordSource = recordSource; }
    public LocalDateTime getBusinessCreatedAt() { return businessCreatedAt; }
    public void setBusinessCreatedAt(LocalDateTime businessCreatedAt) { this.businessCreatedAt = businessCreatedAt; }
    public Long getVersion() { return version; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public LocalDateTime getCompletedAt() { return completedAt; }
    public void setCompletedAt(LocalDateTime completedAt) { this.completedAt = completedAt; }
}
