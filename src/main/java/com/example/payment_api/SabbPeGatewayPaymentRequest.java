package com.example.payment_api;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public class SabbPeGatewayPaymentRequest {

    @NotNull(message = "Amount is required")
    @Positive(message = "Amount must be greater than zero")
    private Double amount;

    private String customerName;
    private String customerEmail;
    private String customerPhone;
    private String productInfo;
    private Long masterTransactionId;
    private String masterRef;
    private String originalOrderRef;
    private String idempotencyKey;
    private String organizationId;
    private Boolean supersedePending;

    public SabbPeGatewayPaymentRequest() {
    }

    public Double getAmount() {
        return amount;
    }

    public void setAmount(Double amount) {
        this.amount = amount;
    }

    public String getCustomerName() {
        return customerName;
    }

    public void setCustomerName(String customerName) {
        this.customerName = customerName;
    }

    public String getCustomerEmail() {
        return customerEmail;
    }

    public void setCustomerEmail(String customerEmail) {
        this.customerEmail = customerEmail;
    }

    public String getCustomerPhone() {
        return customerPhone;
    }

    public void setCustomerPhone(String customerPhone) {
        this.customerPhone = customerPhone;
    }

    public String getProductInfo() {
        return productInfo;
    }

    public void setProductInfo(String productInfo) {
        this.productInfo = productInfo;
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
    public Boolean getSupersedePending() { return supersedePending; }
    public void setSupersedePending(Boolean supersedePending) { this.supersedePending = supersedePending; }
}
