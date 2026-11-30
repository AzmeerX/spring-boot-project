package com.raahi.dispatch.repository;

import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.Driver;

import java.util.Optional;
import java.util.UUID;

/**
 * Assignment persistence port.
 *
 * <p>Every method that changes two records does so in a single DynamoDB
 * transaction: a reservation that updates the driver but not the assignment (or
 * the reverse) cannot be expressed through this interface at all.</p>
 */
public interface AssignmentRepository {

    Optional<Assignment> findByTripId(UUID tripId);

    /**
     * Atomically moves the driver AVAILABLE -> RESERVED (setting the active trip
     * and dropping it out of the availability index) and creates the assignment,
     * with conditions on both items. All or nothing.
     */
    ReservationOutcome tryReserve(Assignment assignment, Driver driver);

    /**
     * Atomically applies a lifecycle transition to both records, guarded by the
     * states the caller read and by the driver revision.
     *
     * <p>Because the driver write carries the revision guard, a location update
     * that landed after the caller read the driver cancels the whole transaction
     * instead of letting a stale {@code availabilityKey} overwrite the fresh one.</p>
     *
     * @return the classified outcome; only {@link TransitionOutcome#APPLIED} means
     *         both records changed
     */
    TransitionOutcome applyTransition(Assignment expected,
                                      Driver expectedDriver,
                                      Assignment updated,
                                      Driver updatedDriver);
}
