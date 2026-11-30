package com.raahi.payment.repository;

import com.raahi.payment.domain.LedgerJournal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface LedgerJournalRepository extends JpaRepository<LedgerJournal, UUID> {

    List<LedgerJournal> findByPaymentIdOrderByCreatedAtAsc(UUID paymentId);

    Optional<LedgerJournal> findByOperationAndOperationReference(String operation, UUID operationReference);
}
