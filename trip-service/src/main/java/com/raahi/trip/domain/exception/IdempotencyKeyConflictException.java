package com.raahi.trip.domain.exception;

/**
 * Thrown when an idempotency key is reused with a different request payload.
 *
 * <p>Retrying the same request must be safe; retrying a <em>different</em>
 * request under the same key must not silently return the earlier trip, so it
 * is rejected as a conflict. Mapped to HTTP 409.
 */
public class IdempotencyKeyConflictException extends RuntimeException {

    private final String idempotencyKey;

    public IdempotencyKeyConflictException(String idempotencyKey) {
        super("Idempotency key '" + idempotencyKey + "' was already used for a different request");
        this.idempotencyKey = idempotencyKey;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }
}
