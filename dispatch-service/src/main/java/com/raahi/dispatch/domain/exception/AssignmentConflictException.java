package com.raahi.dispatch.domain.exception;

import java.util.UUID;

/**
 * The trip id is already assigned, but the request that asks again describes a
 * different ride (different pickup or radius). Replaying the earlier assignment
 * would silently answer a different question. Mapped to HTTP 409.
 */
public class AssignmentConflictException extends RuntimeException {

    public AssignmentConflictException(UUID tripId) {
        super("Trip " + tripId + " already has an assignment for a different request");
    }
}
