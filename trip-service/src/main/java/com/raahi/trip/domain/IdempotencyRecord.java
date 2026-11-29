package com.raahi.trip.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Persisted idempotency record for {@code POST /api/v1/trips}.
 *
 * <p>Deliberately not a business aggregate: it is the durable memory of "this
 * request key already produced that trip". It carries no behaviour beyond
 * construction, because the concurrency semantics live in the SQL
 * ({@code INSERT ... ON CONFLICT DO NOTHING}) rather than in Java.</p>
 *
 * <p>Lifecycle inside one transaction: row reserved (trip id null) -> trip
 * inserted -> row completed (trip id set) -> commit. No other session can see
 * the intermediate state, so a reader either sees nothing (winner rolled back,
 * key is free again) or a complete record.</p>
 */
@Entity
@Table(name = "idempotency_keys")
public class IdempotencyRecord {

    /** Maximum key length; mirrors the column and the API contract. */
    public static final int MAX_KEY_LENGTH = 255;

    @Id
    @Column(name = "idempotency_key", nullable = false, updatable = false, length = MAX_KEY_LENGTH)
    private String idempotencyKey;

    @Column(name = "rider_id", nullable = false, updatable = false)
    private UUID riderId;

    @Column(name = "request_fingerprint", nullable = false, updatable = false, length = 64)
    private String requestFingerprint;

    @Column(name = "trip_id")
    private UUID tripId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Required by JPA. */
    protected IdempotencyRecord() {
    }

    public IdempotencyRecord(String idempotencyKey, UUID riderId, String requestFingerprint, Instant createdAt) {
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        this.riderId = Objects.requireNonNull(riderId, "riderId");
        this.requestFingerprint = Objects.requireNonNull(requestFingerprint, "requestFingerprint");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public UUID getRiderId() {
        return riderId;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public UUID getTripId() {
        return tripId;
    }

    public void attachTrip(UUID tripId) {
        this.tripId = tripId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    /** True when the same key was used with a different request payload. */
    public boolean matches(String fingerprint) {
        return requestFingerprint.equals(fingerprint);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof IdempotencyRecord)) {
            return false;
        }
        return idempotencyKey.equals(((IdempotencyRecord) o).idempotencyKey);
    }

    @Override
    public int hashCode() {
        return idempotencyKey.hashCode();
    }

    @Override
    public String toString() {
        return "IdempotencyRecord{key=" + idempotencyKey + ", riderId=" + riderId + ", tripId=" + tripId + '}';
    }
}
