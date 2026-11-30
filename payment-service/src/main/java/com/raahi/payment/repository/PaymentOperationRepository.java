package com.raahi.payment.repository;

import com.raahi.payment.domain.PaymentOperation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

/**
 * The idempotency store.
 *
 * <p>{@code tryReserve} is the serialisation point: {@code ON CONFLICT DO
 * NOTHING} makes a concurrent duplicate wait for the winner instead of aborting
 * the transaction, and returns 0 rows so the loser can read the committed
 * result in the same transaction.</p>
 */
@Repository
public interface PaymentOperationRepository extends JpaRepository<PaymentOperation, UUID> {

    Optional<PaymentOperation> findByOperationKey(String operationKey);

    @Modifying(flushAutomatically = true)
    @Query(value = "INSERT INTO payment_operations "
            + "(id, idempotency_key, operation, payment_id, request_fingerprint, state, created_at) "
            + "VALUES (:id, :key, :operation, :paymentId, :fingerprint, 'IN_PROGRESS', :createdAt) "
            + "ON CONFLICT (idempotency_key) DO NOTHING",
            nativeQuery = true)
    int tryReserve(@Param("id") UUID id,
                   @Param("key") String key,
                   @Param("operation") String operation,
                   @Param("paymentId") UUID paymentId,
                   @Param("fingerprint") String fingerprint,
                   @Param("createdAt") Timestamp createdAt);

    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE payment_operations "
            + "SET payment_id = :paymentId, state = 'COMPLETED', response_status = :status, "
            + "    response_body = :body, completed_at = :completedAt "
            + "WHERE idempotency_key = :key",
            nativeQuery = true)
    int complete(@Param("key") String key,
                 @Param("paymentId") UUID paymentId,
                 @Param("status") int status,
                 @Param("body") String body,
                 @Param("completedAt") Timestamp completedAt);
}
