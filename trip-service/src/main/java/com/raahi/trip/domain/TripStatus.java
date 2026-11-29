package com.raahi.trip.domain;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Lifecycle of a trip.
 *
 * <p>The legal transitions are declared once, here, next to the states they
 * describe. Both the domain entity and any future workflow code consult this
 * single source of truth, so an invalid transition can never be expressed.</p>
 *
 * <pre>
 * REQUESTED -> MATCHING -> DRIVER_ASSIGNED -> DRIVER_ARRIVING -> IN_PROGRESS -> COMPLETED
 *      \           |              |                 |               |
 *       +----------+--------------+-----------------+-------------> CANCELLED
 * </pre>
 *
 * <p>COMPLETED and CANCELLED are terminal. Cancellation is allowed up to and
 * including DRIVER_ARRIVING; once the ride is IN_PROGRESS it must run to
 * COMPLETED (a real platform would model an incident/abort flow instead of a
 * plain cancellation).</p>
 */
public enum TripStatus {

    REQUESTED,
    MATCHING,
    DRIVER_ASSIGNED,
    DRIVER_ARRIVING,
    IN_PROGRESS,
    COMPLETED,
    CANCELLED;

    private static final Map<TripStatus, Set<TripStatus>> ALLOWED_TRANSITIONS;

    static {
        Map<TripStatus, Set<TripStatus>> transitions = new EnumMap<>(TripStatus.class);
        transitions.put(REQUESTED, EnumSet.of(MATCHING, CANCELLED));
        transitions.put(MATCHING, EnumSet.of(DRIVER_ASSIGNED, CANCELLED));
        transitions.put(DRIVER_ASSIGNED, EnumSet.of(DRIVER_ARRIVING, CANCELLED));
        transitions.put(DRIVER_ARRIVING, EnumSet.of(IN_PROGRESS, CANCELLED));
        transitions.put(IN_PROGRESS, EnumSet.of(COMPLETED));
        transitions.put(COMPLETED, EnumSet.noneOf(TripStatus.class));
        transitions.put(CANCELLED, EnumSet.noneOf(TripStatus.class));
        ALLOWED_TRANSITIONS = Collections.unmodifiableMap(transitions);
    }

    public boolean canTransitionTo(TripStatus next) {
        return next != null && next != this && ALLOWED_TRANSITIONS.get(this).contains(next);
    }

    public Set<TripStatus> allowedNextStatuses() {
        return Collections.unmodifiableSet(ALLOWED_TRANSITIONS.get(this));
    }

    public boolean isTerminal() {
        return allowedNextStatuses().isEmpty();
    }
}
