package com.raahi.trip.domain;

/** Projection of the dispatch outcome, separate from the trip lifecycle. */
public enum DispatchStatus {
    /** TripRequested is durable; no outcome has arrived yet. */
    PENDING,
    /** A driver was assigned by the Dispatch Service. */
    ASSIGNED,
    /** Dispatch reported that no driver could be found. */
    UNAVAILABLE
}
