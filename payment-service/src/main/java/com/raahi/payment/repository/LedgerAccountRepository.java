package com.raahi.payment.repository;

import com.raahi.payment.domain.LedgerAccount;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface LedgerAccountRepository extends JpaRepository<LedgerAccount, UUID> {

    Optional<LedgerAccount> findByCodeAndCurrency(String code, String currency);

    /**
     * Idempotent account creation: the seed and the per-currency creation path
     * both go through this, so a retry or a second instance cannot duplicate an
     * account or fail on the unique constraint.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "INSERT INTO ledger_accounts (id, code, currency, account_type, created_at) "
            + "VALUES (:id, :code, :currency, :accountType, :createdAt) "
            + "ON CONFLICT (code, currency) DO NOTHING",
            nativeQuery = true)
    int tryCreate(@Param("id") UUID id,
                  @Param("code") String code,
                  @Param("currency") String currency,
                  @Param("accountType") String accountType,
                  @Param("createdAt") Timestamp createdAt);
}
