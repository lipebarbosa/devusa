package com.devusa.payment.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "payments")
public class Payment {

    @Id
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "idempotency_key", nullable = false, length = 100)
    private String idempotencyKey;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private PaymentStatus status;

    @Column(name = "gateway_transaction_id", length = 120)
    private String gatewayTransactionId;

    @Column(name = "failure_reason", length = 255)
    private String failureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Payment() {
    }

    public Payment(UUID id, UUID orderId, String idempotencyKey, BigDecimal amount) {
        this.id = Objects.requireNonNull(id);
        this.orderId = Objects.requireNonNull(orderId);
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey);
        this.amount = Objects.requireNonNull(amount);
        this.status = PaymentStatus.PENDENTE;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public void markApproved(String gatewayTransactionId) {
        this.status = PaymentStatus.APROVADO;
        this.gatewayTransactionId = Objects.requireNonNull(gatewayTransactionId);
        this.failureReason = null;
        this.updatedAt = Instant.now();
    }

    public void markDeclined(String failureReason) {
        this.status = PaymentStatus.RECUSADO;
        this.gatewayTransactionId = null;
        this.failureReason = failureReason;
        this.updatedAt = Instant.now();
    }

    public void markUnavailable(String failureReason) {
        this.status = PaymentStatus.FALHA_COMUNICACAO;
        this.gatewayTransactionId = null;
        this.failureReason = failureReason;
        this.updatedAt = Instant.now();
    }

    public void markTimeout(String failureReason) {
        this.status = PaymentStatus.TIMEOUT_AMBIGUO;
        this.gatewayTransactionId = null;
        this.failureReason = failureReason;
        this.updatedAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getGatewayTransactionId() {
        return gatewayTransactionId;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
