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
 * A balanced journal: one financial operation, immutable once written.
 *
 * <p>{@code totalDebit}/{@code totalCredit} duplicate the entry sums on purpose:
 * the database rejects an unbalanced journal at commit and rejects an UPDATE to
 * either table, so history cannot be corrected in place — only compensated.</p>
 */
@Entity
@Table(name = "ledger_journals")
public class LedgerJournal {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "payment_id", nullable = false)
    private UUID paymentId;

    @Enumerated(EnumType.STRING)
    @Column(name = "operation", nullable = false, length = 16)
    private JournalOperation operation;

    @Column(name = "operation_reference", nullable = false)
    private UUID operationReference;

    @Column(name = "description", nullable = false, length = 255)
    private String description;

    @Column(name = "total_debit", nullable = false)
    private BigDecimal totalDebit;

    @Column(name = "total_credit", nullable = false)
    private BigDecimal totalCredit;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** JPA only. */
    protected LedgerJournal() {
    }

    private LedgerJournal(UUID id,
                          UUID paymentId,
                          JournalOperation operation,
                          UUID operationReference,
                          String description,
                          BigDecimal totalDebit,
                          BigDecimal totalCredit,
                          String currency,
                          Instant now) {
        this.id = id;
        this.paymentId = paymentId;
        this.operation = operation;
        this.operationReference = operationReference;
        this.description = description;
        this.totalDebit = totalDebit;
        this.totalCredit = totalCredit;
        this.currency = currency;
        this.createdAt = now;
    }

    /**
     * @throws IllegalArgumentException when the journal would not balance, which
     *         makes an unbalanced journal impossible to construct in Java and
     *         also rejected by the database at commit
     */
    public static LedgerJournal balanced(UUID id,
                                         UUID paymentId,
                                         JournalOperation operation,
                                         UUID operationReference,
                                         String description,
                                         BigDecimal totalDebit,
                                         BigDecimal totalCredit,
                                         String currency,
                                         Instant now) {
        if (totalDebit == null || totalCredit == null
                || totalDebit.signum() <= 0 || totalDebit.compareTo(totalCredit) != 0) {
            throw new IllegalArgumentException("A journal must have equal, positive debit and credit totals");
        }
        return new LedgerJournal(id, paymentId, operation, operationReference, description,
                totalDebit, totalCredit, currency, now);
    }

    public UUID getId() {
        return id;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public JournalOperation getOperation() {
        return operation;
    }

    public UUID getOperationReference() {
        return operationReference;
    }

    public String getDescription() {
        return description;
    }

    public BigDecimal getTotalDebit() {
        return totalDebit;
    }

    public BigDecimal getTotalCredit() {
        return totalCredit;
    }

    public String getCurrency() {
        return currency;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
