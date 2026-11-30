package com.raahi.dispatch.domain.exception;

/**
 * An optimistic update kept failing because another request kept winning.
 * Distinct from a state conflict: the request was valid, the system was busy.
 * Mapped to HTTP 409 with code CONCURRENT_UPDATE.
 */
public class ConcurrentUpdateException extends RuntimeException {

    public ConcurrentUpdateException(String message) {
        super(message);
    }
}
