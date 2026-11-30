package com.raahi.dispatch.domain;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Lifecycle of an assignment (trip -> driver).
 *
 * <pre>
 *   ASSIGNED --accept--> ACCEPTED --complete--> COMPLETED
 *       |
 *       +-----cancel------> CANCELLED
 * </pre>
 *
 * <p>ASSIGNED is a reservation: the driver is held for the trip but has not
 * started it. Only an ASSIGNED reservation can be cancelled — cancelling a trip
 * that is already ON_TRIP is an incident flow, not a plain cancellation, and
 * milestone 2 does not model it.</p>
 */
public enum AssignmentStatus {

    ASSIGNED,
    ACCEPTED,
    CANCELLED,
    COMPLETED;

    private static final Map<AssignmentStatus, Set<AssignmentStatus>> ALLOWED_TRANSITIONS;

    static {
        Map<AssignmentStatus, Set<AssignmentStatus>> transitions = new EnumMap<>(AssignmentStatus.class);
        transitions.put(ASSIGNED, EnumSet.of(ACCEPTED, CANCELLED));
        transitions.put(ACCEPTED, EnumSet.of(COMPLETED));
        transitions.put(CANCELLED, EnumSet.noneOf(AssignmentStatus.class));
        transitions.put(COMPLETED, EnumSet.noneOf(AssignmentStatus.class));
        ALLOWED_TRANSITIONS = Collections.unmodifiableMap(transitions);
    }

    public boolean canTransitionTo(AssignmentStatus next) {
        return next != null && ALLOWED_TRANSITIONS.get(this).contains(next);
    }

    public Set<AssignmentStatus> allowedNextStatuses() {
        return Collections.unmodifiableSet(ALLOWED_TRANSITIONS.get(this));
    }

    public boolean isTerminal() {
        return this == CANCELLED || this == COMPLETED;
    }
}
