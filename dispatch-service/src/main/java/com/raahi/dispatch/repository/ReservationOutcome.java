package com.raahi.dispatch.repository;

/** Outcome of a reservation attempt; each value drives a different reaction. */
public enum ReservationOutcome {

    /** Driver held for the trip and the assignment was written. */
    RESERVED,

    /**
     * The driver's conditional check failed: another trip reserved it first, or
     * it is no longer AVAILABLE. The caller moves on to the next candidate.
     */
    DRIVER_TAKEN,

    /**
     * The assignment conditional check failed: this trip already has an
     * assignment (typically a concurrent duplicate). The caller re-reads it.
     */
    TRIP_ALREADY_ASSIGNED,

    /** DynamoDB reported a transaction conflict or throttling: retryable. */
    TRANSACTION_CONFLICT
}
