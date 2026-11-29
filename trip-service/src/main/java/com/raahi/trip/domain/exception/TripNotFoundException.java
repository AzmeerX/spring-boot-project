package com.raahi.trip.domain.exception;

import java.util.UUID;

/**
 * Thrown when a caller asks for a trip that does not exist.
 */
public class TripNotFoundException extends RuntimeException {

    private final UUID tripId;

    public TripNotFoundException(UUID tripId) {
        super("Trip " + tripId + " was not found");
        this.tripId = tripId;
    }

    public UUID getTripId() {
        return tripId;
    }
}
