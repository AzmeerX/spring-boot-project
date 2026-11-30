package com.raahi.payment.repository;

import com.raahi.payment.domain.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Repository
public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    List<LedgerEntry> findByJournalIdInOrderByCreatedAtAsc(List<UUID> journalIds);

    /**
     * Sum of one account's postings for one payment and one side. Used by the
     * refund calculation so the split is derived from the ledger itself rather
     * than from a denormalised counter that could drift.
     */
    @Query(value = "SELECT COALESCE(SUM(e.amount), 0) "
            + "FROM ledger_entries e "
            + "JOIN ledger_journals j ON j.id = e.journal_id "
            + "JOIN ledger_accounts a ON a.id = e.account_id "
            + "WHERE j.payment_id = :paymentId AND a.code = :code AND e.entry_type = :entryType",
            nativeQuery = true)
    BigDecimal sumForPayment(@Param("paymentId") UUID paymentId,
                             @Param("code") String code,
                             @Param("entryType") String entryType);

    @Query(value = "SELECT COALESCE(SUM(e.amount), 0) FROM ledger_entries e", nativeQuery = true)
    BigDecimal totalPosted();
}
