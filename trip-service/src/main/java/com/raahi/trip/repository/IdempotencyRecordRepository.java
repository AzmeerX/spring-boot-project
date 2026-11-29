package com.raahi.trip.repository;

import com.raahi.trip.domain.IdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.UUID;

/**
 * Persistence for the idempotency ledger.
 *
 * <p>The two native statements are the whole concurrency mechanism:</p>
 * <ul>
 *   <li>{@link #tryReserve} is atomic and non-failing. {@code ON CONFLICT DO
 *       NOTHING} waits for a competing transaction to finish instead of
 *       throwing, so the loser can then read the winner's row from the same
 *       transaction. (A plain duplicate-key error would abort the transaction
 *       in PostgreSQL — code 25P02 — and leave nothing to read.)</li>
 *   <li>{@link #complete} links the trip to the key inside the same
 *       transaction, so the row and its trip are committed together.</li>
 * </ul>
 *
 * <p>{@code created_at} is bound as a {@link Timestamp} already expressed in
 * UTC, so the stored value does not depend on the JVM zone or on
 * {@code hibernate.jdbc.time_zone}.</p>
 */
@Repository
public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, String> {

    @Modifying(flushAutomatically = true)
    @Query(value = "INSERT INTO idempotency_keys (idempotency_key, rider_id, request_fingerprint, created_at) "
            + "VALUES (:key, :riderId, :fingerprint, :createdAt) "
            + "ON CONFLICT (idempotency_key) DO NOTHING",
            nativeQuery = true)
    int tryReserve(@Param("key") String key,
                   @Param("riderId") UUID riderId,
                   @Param("fingerprint") String fingerprint,
                   @Param("createdAt") Timestamp createdAt);

    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE idempotency_keys SET trip_id = :tripId WHERE idempotency_key = :key",
            nativeQuery = true)
    int complete(@Param("key") String key, @Param("tripId") UUID tripId);
}
