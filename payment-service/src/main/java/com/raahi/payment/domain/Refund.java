package com.raahi.payment.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.EnumType;
import javax.persistence.Enumerated;
import javax.persistence.Id;
import javax.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * A refund request and its accounting split.
 *
 * <p>The split is stored with the refund because it is the record of what the
 * ledger was asked to reverse; recomputing it later from a changed commission
 * rate would silently rewrite history.</p>
 */
@Entity
@Table(name = "refunds")
public class Refund {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "reason", nullable = false, length = 255)
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private RefundStatus status;

    @Column(name = "provider_reference", nullable = false, length = 80)
    private String providerReference;

    @Column(name = "driver_share", nullable = false)
    private BigDecimal driverShare;

    @Column(name = "commission_share", nullable = false)
    private BigDecimal commissionShare;

    @Column(name = "journal_id")
    private UUID journalId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /** JPA only. */
    protected Refund() {
    }

    private Refund(UUID id,
                   UUID paymentId,
                   BigDecimal amount,
                   String currency,
                   String reason,
                   String providerReference,
                   BigDecimal driverShare,
                   BigDecimal commissionShare,
                   Instant now) {
        this.id = id;
        this.paymentId = paymentId;
        this.amount = amount;
        this.currency = currency;
        this.reason = reason;
        this.providerReference = providerReference;
        this.driverShare = driverShare;
        this.commissionShare = commissionShare;
        this.status = RefundStatus.PENDING;
        this.createdAt = now;
    }

    public static Refund pending(UUID id,
                                 UUID paymentId,
                                 BigDecimal amount,
                                 String currency,
                                 String reason,
                                 String providerReference,
                                 BigDecimal driverShare,
                                 BigDecimal commissionShare,
                                 Instant now) {
        return new Refund(id, paymentId, amount, currency, reason, providerReference,
                driverShare, commissionShare, now);
    }

    public void succeed(UUID journalId, Instant now) {
        this.status = RefundStatus.SUCCEEDED;
        this.journalId = journalId;
        this.completedAt = now;
    }

    public void fail(Instant now) {
        this.status = RefundStatus.FAILED;
        this.completedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getReason() {
        return reason;
    }

    public RefundStatus getStatus() {
        return status;
    }

    public String getProviderReference() {
        return providerReference;
    }

    public BigDecimal getDriverShare() {
        return driverShare;
    }

    public BigDecimal getCommissionShare() {
        return commissionShare;
    }

    public UUID getJournalId() {
        return journalId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }
}
