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

/** One side of one journal. Append-only: never updated, never deleted. */
@Entity
@Table(name = "ledger_entries")
public class LedgerEntry {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "journal_id", nullable = false)
    private UUID journalId;

    @Column(name = "account_id", nullable = false)
    private UUID accountId;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, length = 8)
    private EntryType entryType;

    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** JPA only. */
    protected LedgerEntry() {
    }

    private LedgerEntry(UUID id,
                        UUID journalId,
                        UUID accountId,
                        EntryType entryType,
                        BigDecimal amount,
                        String currency,
                        Instant now) {
        this.id = id;
        this.journalId = journalId;
        this.accountId = accountId;
        this.entryType = entryType;
        this.amount = amount;
        this.currency = currency;
        this.createdAt = now;
    }

    public static LedgerEntry debit(UUID id, UUID journalId, UUID accountId,
                                    BigDecimal amount, String currency, Instant now) {
        return new LedgerEntry(id, journalId, accountId, EntryType.DEBIT, amount, currency, now);
    }

    public static LedgerEntry credit(UUID id, UUID journalId, UUID accountId,
                                     BigDecimal amount, String currency, Instant now) {
        return new LedgerEntry(id, journalId, accountId, EntryType.CREDIT, amount, currency, now);
    }

    public UUID getId() {
        return id;
    }

    public UUID getJournalId() {
        return journalId;
    }

    public UUID getAccountId() {
        return accountId;
    }

    public EntryType getEntryType() {
        return entryType;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
