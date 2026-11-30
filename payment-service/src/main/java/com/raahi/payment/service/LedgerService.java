package com.raahi.payment.service;

import com.raahi.payment.domain.EntryType;
import com.raahi.payment.domain.JournalOperation;
import com.raahi.payment.domain.LedgerAccount;
import com.raahi.payment.domain.LedgerAccountType;
import com.raahi.payment.domain.LedgerEntry;
import com.raahi.payment.domain.LedgerJournal;
import com.raahi.payment.domain.Payment;
import com.raahi.payment.domain.Refund;
import com.raahi.payment.repository.LedgerAccountRepository;
import com.raahi.payment.repository.LedgerEntryRepository;
import com.raahi.payment.repository.LedgerJournalRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Double-entry posting for the payment service.
 *
 * <p>Rules enforced here and, independently, by the database:</p>
 * <ul>
 *   <li>Every journal balances: sum(debits) = sum(credits) = its stored totals.</li>
 *   <li>Entries are append-only. A refund is a new, reversing journal; nothing
 *       is updated or deleted.</li>
 *   <li>One journal per financial operation, enforced by a unique constraint on
 *       {@code (operation, operation_reference)}.</li>
 *   <li>Posting happens inside the caller's transaction
 *       ({@link Propagation#MANDATORY}), so the payment row and its ledger
 *       commit or roll back together.</li>
 * </ul>
 */
@Service
public class LedgerService {

    public static final String PROCESSOR_CLEARING = "PROCESSOR_CLEARING";
    public static final String DRIVER_PAYABLE = "DRIVER_PAYABLE";
    public static final String PLATFORM_COMMISSION_REVENUE = "PLATFORM_COMMISSION_REVENUE";

    private final LedgerAccountRepository accounts;
    private final LedgerJournalRepository journals;
    private final LedgerEntryRepository entries;
    private final CommissionCalculator commission;
    private final Clock clock;

    public LedgerService(LedgerAccountRepository accounts,
                         LedgerJournalRepository journals,
                         LedgerEntryRepository entries,
                         CommissionCalculator commission,
                         Clock clock) {
        this.accounts = accounts;
        this.journals = journals;
        this.entries = entries;
        this.commission = commission;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ posting

    /**
     * Capture: the processor owes us the gross fare; the driver is owed their
     * share; the platform has earned its commission.
     *
     * <pre>
     *   DEBIT  PROCESSOR_CLEARING          gross
     *   CREDIT DRIVER_PAYABLE              gross - commission
     *   CREDIT PLATFORM_COMMISSION_REVENUE commission
     * </pre>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerJournal postCapture(Payment payment) {
        Instant now = Instant.now(clock);
        BigDecimal gross = payment.getAmount();
        BigDecimal commissionAmount = commission.commissionFor(gross);
        BigDecimal driverShare = gross.subtract(commissionAmount).setScale(2, RoundingMode.HALF_UP);

        LedgerJournal journal = LedgerJournal.balanced(UUID.randomUUID(), payment.getId(),
                JournalOperation.CAPTURE, payment.getId(),
                "Capture of trip " + payment.getTripId(), gross, gross, payment.getCurrency(), now);
        journals.save(journal);

        List<LedgerEntry> postings = new ArrayList<>();
        postings.add(LedgerEntry.debit(UUID.randomUUID(), journal.getId(),
                account(PROCESSOR_CLEARING, payment.getCurrency(), LedgerAccountType.ASSET).getId(),
                gross, payment.getCurrency(), now));
        if (driverShare.signum() > 0) {
            postings.add(LedgerEntry.credit(UUID.randomUUID(), journal.getId(),
                    account(DRIVER_PAYABLE, payment.getCurrency(), LedgerAccountType.LIABILITY).getId(),
                    driverShare, payment.getCurrency(), now));
        }
        if (commissionAmount.signum() > 0) {
            postings.add(LedgerEntry.credit(UUID.randomUUID(), journal.getId(),
                    account(PLATFORM_COMMISSION_REVENUE, payment.getCurrency(), LedgerAccountType.REVENUE).getId(),
                    commissionAmount, payment.getCurrency(), now));
        }
        assertBalanced(postings, gross);
        entries.saveAll(postings);
        return journal;
    }

    /**
     * Refund: the money leaves the processor and comes out of the driver payable
     * and the platform revenue in the same proportion it arrived.
     *
     * <pre>
     *   CREDIT PROCESSOR_CLEARING           refund
     *   DEBIT  DRIVER_PAYABLE               refund - commissionShare
     *   DEBIT  PLATFORM_COMMISSION_REVENUE  commissionShare
     * </pre>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerJournal postRefund(Payment payment, Refund refund, RefundSplit split) {
        Instant now = Instant.now(clock);
        BigDecimal amount = refund.getAmount();

        LedgerJournal journal = LedgerJournal.balanced(UUID.randomUUID(), payment.getId(),
                JournalOperation.REFUND, refund.getId(),
                "Refund of " + amount.toPlainString() + " " + refund.getCurrency()
                        + " for trip " + payment.getTripId(),
                amount, amount, refund.getCurrency(), now);
        journals.save(journal);

        List<LedgerEntry> postings = new ArrayList<>();
        postings.add(LedgerEntry.credit(UUID.randomUUID(), journal.getId(),
                account(PROCESSOR_CLEARING, refund.getCurrency(), LedgerAccountType.ASSET).getId(),
                amount, refund.getCurrency(), now));
        if (split.getDriverShare().signum() > 0) {
            postings.add(LedgerEntry.debit(UUID.randomUUID(), journal.getId(),
                    account(DRIVER_PAYABLE, refund.getCurrency(), LedgerAccountType.LIABILITY).getId(),
                    split.getDriverShare(), refund.getCurrency(), now));
        }
        if (split.getCommissionShare().signum() > 0) {
            postings.add(LedgerEntry.debit(UUID.randomUUID(), journal.getId(),
                    account(PLATFORM_COMMISSION_REVENUE, refund.getCurrency(), LedgerAccountType.REVENUE).getId(),
                    split.getCommissionShare(), refund.getCurrency(), now));
        }
        assertBalanced(postings, amount);
        entries.saveAll(postings);
        return journal;
    }

    private void assertBalanced(List<LedgerEntry> postings, BigDecimal expected) {
        BigDecimal debits = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        for (LedgerEntry entry : postings) {
            if (entry.getEntryType() == EntryType.DEBIT) {
                debits = debits.add(entry.getAmount());
            } else {
                credits = credits.add(entry.getAmount());
            }
        }
        if (debits.compareTo(credits) != 0 || debits.compareTo(expected) != 0) {
            throw new IllegalStateException("Refusing to post an unbalanced journal: debits="
                    + debits + " credits=" + credits + " expected=" + expected);
        }
    }

    // ------------------------------------------------------------------ queries

    public BigDecimal commissionPosted(UUID paymentId) {
        return nullSafe(entries.sumForPayment(paymentId, PLATFORM_COMMISSION_REVENUE, "DEBIT"));
    }

    public BigDecimal refundedPosted(UUID paymentId) {
        return nullSafe(entries.sumForPayment(paymentId, PROCESSOR_CLEARING, "CREDIT"));
    }

    public List<LedgerJournal> journals(UUID paymentId) {
        return journals.findByPaymentIdOrderByCreatedAtAsc(paymentId);
    }

    public List<LedgerEntry> entriesFor(List<LedgerJournal> paymentJournals) {
        if (paymentJournals.isEmpty()) {
            return new ArrayList<>();
        }
        List<UUID> ids = new ArrayList<>();
        for (LedgerJournal journal : paymentJournals) {
            ids.add(journal.getId());
        }
        return entries.findByJournalIdInOrderByCreatedAtAsc(ids);
    }

    public Map<UUID, String> accountCodes() {
        Map<UUID, String> codes = new HashMap<>();
        for (LedgerAccount account : accounts.findAll()) {
            codes.put(account.getId(), account.getCode());
        }
        return codes;
    }

    // ------------------------------------------------------------------ accounts

    private LedgerAccount account(String code, String currency, LedgerAccountType type) {
        accounts.tryCreate(UUID.randomUUID(), code, currency, type.name(), timestamp(Instant.now(clock)));
        return accounts.findByCodeAndCurrency(code, currency)
                .orElseThrow(() -> new IllegalStateException(
                        "Ledger account " + code + "/" + currency + " could not be created"));
    }

    private static BigDecimal nullSafe(BigDecimal value) {
        return value == null ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : value;
    }

    static Timestamp timestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }
}
