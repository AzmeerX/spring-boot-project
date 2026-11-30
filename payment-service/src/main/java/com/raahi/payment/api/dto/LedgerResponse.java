package com.raahi.payment.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Full ledger for one payment: journals with their entries, plus totals. */
public class LedgerResponse {

    private final UUID paymentId;
    private final String currency;
    private final String status;
    private final List<Journal> journals;
    private final BigDecimal totalDebit;
    private final BigDecimal totalCredit;
    private final boolean balanced;

    public LedgerResponse(UUID paymentId,
                          String currency,
                          String status,
                          List<Journal> journals,
                          BigDecimal totalDebit,
                          BigDecimal totalCredit) {
        this.paymentId = paymentId;
        this.currency = currency;
        this.status = status;
        this.journals = new ArrayList<>(journals);
        this.totalDebit = totalDebit;
        this.totalCredit = totalCredit;
        this.balanced = totalDebit.compareTo(totalCredit) == 0;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public String getCurrency() {
        return currency;
    }

    public String getStatus() {
        return status;
    }

    public List<Journal> getJournals() {
        return journals;
    }

    public BigDecimal getTotalDebit() {
        return totalDebit;
    }

    public BigDecimal getTotalCredit() {
        return totalCredit;
    }

    public boolean isBalanced() {
        return balanced;
    }

    public static class Journal {

        private final UUID id;
        private final String operation;
        private final UUID operationReference;
        private final String description;
        private final BigDecimal totalDebit;
        private final BigDecimal totalCredit;
        private final Instant createdAt;
        private final List<Entry> entries = new ArrayList<>();

        public Journal(UUID id,
                       String operation,
                       UUID operationReference,
                       String description,
                       BigDecimal totalDebit,
                       BigDecimal totalCredit,
                       Instant createdAt) {
            this.id = id;
            this.operation = operation;
            this.operationReference = operationReference;
            this.description = description;
            this.totalDebit = totalDebit;
            this.totalCredit = totalCredit;
            this.createdAt = createdAt;
        }

        public void add(Entry entry) {
            entries.add(entry);
        }

        public UUID getId() {
            return id;
        }

        public String getOperation() {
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

        public Instant getCreatedAt() {
            return createdAt;
        }

        public List<Entry> getEntries() {
            return entries;
        }
    }

    public static class Entry {

        private final UUID id;
        private final String accountCode;
        private final String entryType;
        private final BigDecimal amount;
        private final String currency;

        public Entry(UUID id, String accountCode, String entryType, BigDecimal amount, String currency) {
            this.id = id;
            this.accountCode = accountCode;
            this.entryType = entryType;
            this.amount = amount;
            this.currency = currency;
        }

        public UUID getId() {
            return id;
        }

        public String getAccountCode() {
            return accountCode;
        }

        public String getEntryType() {
            return entryType;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public String getCurrency() {
            return currency;
        }
    }
}
