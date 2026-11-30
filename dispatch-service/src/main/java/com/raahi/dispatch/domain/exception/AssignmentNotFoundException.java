package com.raahi.dispatch.domain.exception;

import java.util.UUID;

/** No assignment exists for that trip. Mapped to HTTP 404. */
public class AssignmentNotFoundException extends RuntimeException {

    private final UUID tripId;

    public AssignmentNotFoundException(UUID tripId) {
        super("No assignment exists for trip " + tripId);
        this.tripId = tripId;
    }

    public UUID getTripId() {
        return tripId;
    }
}
