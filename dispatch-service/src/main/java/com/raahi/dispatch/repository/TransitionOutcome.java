package com.raahi.dispatch.repository;

/**
 * Outcome of a lifecycle transition that writes both the driver and the
 * assignment in one DynamoDB transaction.
 *
 * <p>The distinction matters: the caller must re-read and re-plan on a revision
 * conflict, but must answer 409 when the assignment's own state forbids the
 * transition. Collapsing both into a boolean is what makes a revision conflict
 * indistinguishable from an invalid transition.</p>
 */
public enum TransitionOutcome {

    /** Both records were written. */
    APPLIED,

    /** The driver revision moved (a location update or another mutation won). */
    DRIVER_CONFLICT,

    /** The assignment is no longer in the state the caller read. */
    ASSIGNMENT_CONFLICT,

    /** DynamoDB cancelled the transaction for another reason (e.g. write conflict). */
    TRANSACTION_CONFLICT
}
