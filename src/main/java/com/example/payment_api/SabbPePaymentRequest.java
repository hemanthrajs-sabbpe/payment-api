package com.example.payment_api;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

public class SabbPePaymentRequest {

    @NotBlank(message = "Customer name is required")
    private String customerName;

    @NotNull(message = "Amount is required")
    @Positive(message = "Amount must be greater than zero")
    private BigDecimal amount;

    @NotBlank(message = "Product information is required")
    private String productInfo;

    @NotBlank(message = "Customer email is required")
    @Email(message = "Enter a valid email address")
    private String email;

    @NotBlank(message = "Customer phone is required")
    private String phone;

    // Optional split information for individual payments.
    private Long splitId;
    private Long allocationId;

    // Optional unified master transaction & idempotency fields.
    private Long masterTransactionId;
    private String masterRef;
    private String originalOrderRef;
    private String idempotencyKey;
    private String organizationId;
    private Long previousPaymentId;
    private Boolean supersedePending;

    public SabbPePaymentRequest() {
    }

    public String getCustomerName() {
        return customerName;
    }

    public void setCustomerName(String customerName) {
        this.customerName = customerName;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getProductInfo() {
        return productInfo;
    }

    public void setProductInfo(String productInfo) {
        this.productInfo = productInfo;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getPhone() {
        return phone;
    }

    public void setPhone(String phone) {
        this.phone = phone;
    }

    public Long getSplitId() {
        return splitId;
    }

    public void setSplitId(Long splitId) {
        this.splitId = splitId;
    }

    public Long getAllocationId() {
        return allocationId;
    }

    public void setAllocationId(Long allocationId) {
        this.allocationId = allocationId;
    }

    public Long getMasterTransactionId() { return masterTransactionId; }
    public void setMasterTransactionId(Long masterTransactionId) { this.masterTransactionId = masterTransactionId; }
    public String getMasterRef() { return masterRef; }
    public void setMasterRef(String masterRef) { this.masterRef = masterRef; }
    public String getOriginalOrderRef() { return originalOrderRef; }
    public void setOriginalOrderRef(String originalOrderRef) { this.originalOrderRef = originalOrderRef; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public String getOrganizationId() { return organizationId; }
    public void setOrganizationId(String organizationId) { this.organizationId = organizationId; }
    public Long getPreviousPaymentId() { return previousPaymentId; }
    public void setPreviousPaymentId(Long previousPaymentId) { this.previousPaymentId = previousPaymentId; }
    public Boolean getSupersedePending() { return supersedePending; }
    public void setSupersedePending(Boolean supersedePending) { this.supersedePending = supersedePending; }
}