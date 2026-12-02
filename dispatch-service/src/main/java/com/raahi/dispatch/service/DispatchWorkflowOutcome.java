package com.raahi.dispatch.service;

/** What happened to one TripRequested command. */
public enum DispatchWorkflowOutcome {
    /** A driver was reserved and DriverAssigned was recorded atomically. */
    ASSIGNED,
    /** The trip already had an assignment; the event is acknowledged. */
    REPLAYED,
    /** No candidate could be reserved; DispatchUnavailable was recorded. */
    UNAVAILABLE,
    /** The inbox already held this event id. */
    DUPLICATE,
    /** The trip was cancelled before this command was processed; nothing was reserved. */
    CANCELLED
}
