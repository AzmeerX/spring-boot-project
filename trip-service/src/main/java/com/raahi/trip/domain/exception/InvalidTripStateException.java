package com.raahi.trip.domain.exception;

import com.raahi.trip.domain.TripStatus;

import java.util.Set;
import java.util.UUID;

/**
 * Thrown when a state change is not part of the trip lifecycle, e.g. cancelling
 * a trip that is already COMPLETED. Mapped to HTTP 409 Conflict.
 */
public class InvalidTripStateException extends RuntimeException {

    private final UUID tripId;
    private final TripStatus currentStatus;
    private final TripStatus requestedStatus;

    public InvalidTripStateException(UUID tripId, TripStatus currentStatus, TripStatus requestedStatus) {
        super(buildMessage(tripId, currentStatus, requestedStatus));
        this.tripId = tripId;
        this.currentStatus = currentStatus;
        this.requestedStatus = requestedStatus;
    }

    private static String buildMessage(UUID tripId, TripStatus currentStatus, TripStatus requestedStatus) {
        if (currentStatus == requestedStatus) {
            return "Trip " + tripId + " is already " + currentStatus
                    + "; allowed next statuses are " + currentStatus.allowedNextStatuses();
        }
        return "Trip " + tripId + " cannot move from " + currentStatus + " to " + requestedStatus
                + "; allowed next statuses are " + currentStatus.allowedNextStatuses();
    }

    public UUID getTripId() {
        return tripId;
    }

    public TripStatus getCurrentStatus() {
        return currentStatus;
    }

    public TripStatus getRequestedStatus() {
        return requestedStatus;
    }

    public Set<TripStatus> getAllowedNextStatuses() {
        return currentStatus.allowedNextStatuses();
    }
}
