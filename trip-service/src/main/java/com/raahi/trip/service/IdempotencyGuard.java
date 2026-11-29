package com.raahi.trip.service;

import com.raahi.trip.domain.IdempotencyRecord;
import com.raahi.trip.domain.exception.IdempotencyKeyConflictException;
import com.raahi.trip.repository.IdempotencyRecordRepository;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL-backed idempotency for trip creation.
 *
 * <p>Protocol, in one transaction:</p>
 * <pre>
 *   reserve(key)  -- INSERT ... ON CONFLICT (idempotency_key) DO NOTHING
 *     inserted == 1 -> we own the key  -> create the trip -> complete(key, tripId) -> commit
 *     inserted == 0 -> someone else committed this key:
 *                        same fingerprint -> replay that trip
 *                        other fingerprint -> 409 (key reused for a different request)
 * </pre>
 *
 * <p>Why this is safe under concurrency, including the duplicate-arrival race:
 * the primary key on {@code idempotency_key} makes the insert a serialisation
 * point. A competing INSERT blocks until the winner's transaction ends; if the
 * winner committed, the loser's insert reports 0 rows and its following SELECT
 * (READ COMMITTED, new statement, new snapshot) sees the committed row. If the
 * winner rolled back, the loser's insert succeeds and it becomes the winner.
 * In both cases exactly one trip is created and both callers receive it.</p>
 *
 * <p>The reservation and the trip are committed together, so the intermediate
 * "key without trip" state is never visible outside the transaction, and a
 * crash cannot leave a key blocking retries forever.</p>
 */
@Component
public class IdempotencyGuard {

    private final IdempotencyRecordRepository repository;

    public IdempotencyGuard(IdempotencyRecordRepository repository) {
        this.repository = repository;
    }

    /**
     * Reserves the key for this request, or reports that it is already taken.
     *
     * @return {@code Optional.empty()} when the caller now owns the key and must
     *         create the trip; otherwise the trip id produced by the request
     *         that owns it
     * @throws IdempotencyKeyConflictException when the key belongs to a request
     *                                         with a different payload
     */
    public Optional<UUID> reserve(String idempotencyKey, UUID riderId, String fingerprint, Instant now) {
        int inserted = repository.tryReserve(idempotencyKey, riderId, fingerprint, toUtcTimestamp(now));
        if (inserted == 1) {
            return Optional.empty();
        }

        IdempotencyRecord existing = repository.findById(idempotencyKey)
                .orElseThrow(() -> new IllegalStateException(
                        "Idempotency key " + idempotencyKey + " was reported as taken but cannot be read"));

        if (!existing.matches(fingerprint)) {
            throw new IdempotencyKeyConflictException(idempotencyKey);
        }
        if (existing.getTripId() == null) {
            // Only reachable if a previous attempt left a half-written row, which
            // cannot happen while reservation and completion share a transaction.
            throw new IllegalStateException(
                    "Idempotency key " + idempotencyKey + " is reserved but has no trip; refusing to guess");
        }
        return Optional.of(existing.getTripId());
    }

    /**
     * Links the produced trip to the key. Must run in the same transaction as
     * {@link #reserve}.
     */
    public void complete(String idempotencyKey, UUID tripId) {
        int updated = repository.complete(idempotencyKey, tripId);
        if (updated != 1) {
            throw new IllegalStateException(
                    "Idempotency key " + idempotencyKey + " could not be completed (rows updated: " + updated + ")");
        }
    }

    /**
     * {@code created_at} is a {@code timestamp} (no zone) holding UTC, so the
     * wall-clock fields are converted explicitly instead of relying on the JVM
     * or JDBC session zone.
     */
    static Timestamp toUtcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }
}
