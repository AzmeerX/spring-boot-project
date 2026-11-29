package com.raahi.trip.service;

import com.raahi.trip.domain.Trip;

import java.util.Objects;

/**
 * Outcome of a create-trip call: the trip itself plus whether it was produced
 * now or replayed from a previous request that used the same idempotency key.
 *
 * <p>The distinction is surfaced as a response header so a client (and our
 * tests) can tell a fresh 201 from a replayed one without diffing bodies.</p>
 */
public final class TripCreationResult {

    private final Trip trip;
    private final boolean replayed;

    private TripCreationResult(Trip trip, boolean replayed) {
        this.trip = Objects.requireNonNull(trip, "trip");
        this.replayed = replayed;
    }

    public static TripCreationResult created(Trip trip) {
        return new TripCreationResult(trip, false);
    }

    public static TripCreationResult replayed(Trip trip) {
        return new TripCreationResult(trip, true);
    }

    public Trip getTrip() {
        return trip;
    }

    public boolean isReplayed() {
        return replayed;
    }
}
