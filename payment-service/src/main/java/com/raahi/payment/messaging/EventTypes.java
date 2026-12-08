package com.raahi.payment.messaging;

/** Event type names, exactly as they appear on the wire. */
public final class EventTypes {

    public static final String TRIP_REQUESTED = "TripRequested";
    public static final String DRIVER_ASSIGNED = "DriverAssigned";
    public static final String DISPATCH_UNAVAILABLE = "DispatchUnavailable";
    public static final String ASSIGNMENT_ACCEPTED = "AssignmentAccepted";
    public static final String ASSIGNMENT_COMPLETED = "AssignmentCompleted";
    public static final String TRIP_COMPLETED = "TripCompleted";
    public static final String TRIP_CANCELLED = "TripCancelled";

    public static final String AGGREGATE_TRIP = "Trip";
    public static final int SCHEMA_VERSION = 1;

    private EventTypes() {
    }
}
