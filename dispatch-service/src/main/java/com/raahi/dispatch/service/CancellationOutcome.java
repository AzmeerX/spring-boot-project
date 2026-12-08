package com.raahi.dispatch.service;

/**
 * What a TripCancelled event actually did to the dispatch side.
 *
 * <p>Every value is a recorded outcome, never a silent drop: the caller
 * acknowledges the message only because one of these was persisted.</p>
 */
public enum CancellationOutcome {

    /** No assignment existed; a tombstone prevents any later dispatch. */
    CANCELLED_BEFORE_ASSIGNMENT,

    /** An ASSIGNED reservation was released and the driver is AVAILABLE again. */
    RESERVATION_CANCELLED,

    /** The assignment was already CANCELLED (duplicate delivery). */
    ALREADY_CANCELLED,

    /** Already cancelled before this event; the tombstone absorbed it. */
    ALREADY_RECORDED,

    /**
     * The driver had already accepted (assignment ACCEPTED). Releasing an
     * occupied driver through an ordinary cancellation is not allowed, so the
     * conflict is recorded for an operator instead.
     */
    CONFLICT_IN_PROGRESS,

    /** The ride already completed; a cancellation cannot undo it. */
    CONFLICT_COMPLETED
}
