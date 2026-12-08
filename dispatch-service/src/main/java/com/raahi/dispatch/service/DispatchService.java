package com.raahi.dispatch.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.AssignmentStatus;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverCandidate;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.Geo;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.messaging.EventCodec;
import com.raahi.dispatch.messaging.EventEnvelope;
import com.raahi.dispatch.messaging.EventTypes;
import com.raahi.dispatch.logging.CorrelationContext;
import com.raahi.dispatch.metrics.DispatchMetrics;
import com.raahi.dispatch.repository.OutboxMessage;
import com.raahi.dispatch.domain.exception.AssignmentConflictException;
import com.raahi.dispatch.domain.exception.AssignmentNotFoundException;
import com.raahi.dispatch.domain.exception.ConcurrentUpdateException;
import com.raahi.dispatch.domain.exception.DriverNotFoundException;
import com.raahi.dispatch.domain.exception.InvalidAssignmentStateException;
import com.raahi.dispatch.domain.exception.InvalidDriverStateException;
import com.raahi.dispatch.domain.exception.NoDriverAvailableException;
import com.raahi.dispatch.repository.AssignmentRepository;
import com.raahi.dispatch.repository.DriverRepository;
import com.raahi.dispatch.repository.ReservationOutcome;
import com.raahi.dispatch.repository.TransitionOutcome;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/**
 * The dispatch use cases: assign a driver to a trip and drive the assignment
 * through its lifecycle.
 *
 * <p>Correctness rests on three things, in this order:</p>
 * <ol>
 *   <li>the assignment record's primary key is the trip id, so a trip can only
 *       ever have one assignment;</li>
 *   <li>the reservation is one DynamoDB transaction with a condition on the
 *       driver (still AVAILABLE, no active trip) and on the assignment (does not
 *       exist yet);</li>
 *   <li>a failed condition is an expected outcome that moves the loop to the
 *       next candidate — never an exception that leaves half a reservation
 *       behind.</li>
 * </ol>
 *
 * <p>There is no application lock anywhere. The loop is optimistic: candidates
 * are tried in distance order and each attempt either wins atomically or is
 * discarded by DynamoDB.</p>
 */
@Service
public class DispatchService {

    private static final int RESERVATION_ATTEMPTS = 2;

    /** How many times a lifecycle transition may be re-planned after a lost race. */
    private static final int TRANSITION_ATTEMPTS = 3;

    private final AssignmentRepository assignments;
    private final DriverRepository drivers;
    private final NearbyDriverService nearby;
    private final EventCodec eventCodec;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final DispatchMetrics metrics;

    public DispatchService(AssignmentRepository assignments,
                           DriverRepository drivers,
                           NearbyDriverService nearby,
                           EventCodec eventCodec,
                           ObjectMapper objectMapper,
                           Clock clock,
                           DispatchMetrics metrics) {
        this.assignments = assignments;
        this.drivers = drivers;
        this.nearby = nearby;
        this.eventCodec = eventCodec;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * Assigns the nearest free driver to the trip.
     *
     * @throws AssignmentConflictException when the trip already has an assignment
     *                                     created from a different request
     * @throws NoDriverAvailableException  when no candidate could be reserved
     */
    public DispatchResult assign(UUID tripId, GeoPoint pickup, BigDecimal requestedRadiusKm) {
        BigDecimal radiusKm = nearby.resolveRadius(requestedRadiusKm);
        String fingerprint = RequestFingerprint.of(tripId, pickup, radiusKm);

        Optional<Assignment> existing = assignments.findByTripId(tripId);
        if (existing.isPresent()) {
            return replayOrConflict(existing.get(), fingerprint);
        }

        List<DriverCandidate> candidates = nearby.findNearby(pickup, radiusKm);
        int considered = 0;

        for (DriverCandidate candidate : candidates) {
            considered++;
            ReservationOutcome outcome = attemptReservation(
                    tripId, pickup, radiusKm, fingerprint, candidate.getDriver().getDriverId());

            if (outcome == ReservationOutcome.RESERVED) {
                Assignment stored = assignments.findByTripId(tripId)
                        .orElseThrow(() -> new IllegalStateException(
                                "Assignment for trip " + tripId + " vanished after a successful reservation"));
                Driver driver = drivers.findById(stored.getDriverId())
                        .orElseThrow(() -> new DriverNotFoundException(stored.getDriverId()));
                metrics.assigned();
                return DispatchResult.assigned(stored, driver, distance(stored, driver));
            }
            if (outcome == ReservationOutcome.TRIP_ALREADY_ASSIGNED) {
                // A concurrent duplicate won the race; answer with its result.
                return replayOrConflict(requireAssignment(tripId), fingerprint);
            }
            // DRIVER_TAKEN / TRANSACTION_CONFLICT: this candidate is gone, try the next.
            metrics.reservationConflict();
        }

        // The candidate list was computed before the winners ran, so "no driver
        // available" can simply mean "this trip already has one": a concurrent
        // duplicate reserved the only free driver and committed first. Answer with
        // that assignment rather than a 409 that contradicts the trip's own state.
        Optional<Assignment> concurrent = assignments.findByTripId(tripId);
        if (concurrent.isPresent()) {
            return replayOrConflict(concurrent.get(), fingerprint);
        }

        metrics.noDriver();
        throw new NoDriverAvailableException(radiusKm, considered);
    }

    /**
     * Assigns a driver in response to a TripRequested event.
     *
     * <p>The assignment, the inbox record and the DriverAssigned outbox event are
     * one DynamoDB transaction. A crash before commit leaves nothing behind and
     * the SQS message is redelivered; a crash after commit but before the delete
     * merely redelivers an event the inbox already holds.</p>
     */
    public DispatchWorkflowOutcome assignForEvent(UUID tripId,
                                                  GeoPoint pickup,
                                                  BigDecimal requestedRadiusKm,
                                                  String eventId,
                                                  String correlationId,
                                                  Instant occurredAt) {
        if (assignments.inboxContains(eventId)) {
            return DispatchWorkflowOutcome.DUPLICATE;
        }

        // The rider may have cancelled before this command was processed. The
        // tombstone is the durable record; without this check a late TripRequested
        // would reserve a driver for a trip that no longer exists.
        if (assignments.isCancelled(tripId)) {
            assignments.recordInbox(eventId, EventTypes.TRIP_REQUESTED);
            return DispatchWorkflowOutcome.CANCELLED;
        }

        BigDecimal radiusKm = nearby.resolveRadius(requestedRadiusKm);
        String fingerprint = RequestFingerprint.of(tripId, pickup, radiusKm);

        Optional<Assignment> existing = assignments.findByTripId(tripId);
        if (existing.isPresent()) {
            assignments.recordInbox(eventId, EventTypes.TRIP_REQUESTED);
            return DispatchWorkflowOutcome.REPLAYED;
        }

        List<DriverCandidate> candidates = nearby.findNearby(pickup, radiusKm);
        int considered = 0;

        for (DriverCandidate candidate : candidates) {
            considered++;
            Instant now = Instant.now(clock);
            Driver driver = drivers.findById(candidate.getDriver().getDriverId()).orElse(null);
            if (driver == null || driver.getStatus() != DriverStatus.AVAILABLE
                    || driver.getActiveTripId() != null) {
                continue;
            }
            driver.reserve(tripId, now);
            Assignment assignment = Assignment.assigned(tripId, driver.getDriverId(),
                    fingerprint, pickup, radiusKm, now);
            OutboxMessage outbox = driverAssignedMessage(assignment, driver, correlationId, eventId, now);

            ReservationOutcome outcome = assignments.tryReserve(assignment, driver, eventId, outbox);
            if (outcome == ReservationOutcome.RESERVED) {
                metrics.assigned();
                return DispatchWorkflowOutcome.ASSIGNED;
            }
            if (outcome == ReservationOutcome.DUPLICATE_EVENT) {
                return DispatchWorkflowOutcome.DUPLICATE;
            }
            if (outcome == ReservationOutcome.TRIP_ALREADY_ASSIGNED) {
                assignments.recordInbox(eventId, EventTypes.TRIP_REQUESTED);
                return DispatchWorkflowOutcome.REPLAYED;
            }
            metrics.reservationConflict();
        }

        OutboxMessage unavailable = dispatchUnavailableMessage(
                tripId, radiusKm, considered, correlationId, eventId, Instant.now(clock));
        boolean recorded = assignments.recordUnavailable(eventId, EventTypes.TRIP_REQUESTED, unavailable);
        if (recorded) {
            metrics.noDriver();
        }
        return recorded ? DispatchWorkflowOutcome.UNAVAILABLE : DispatchWorkflowOutcome.DUPLICATE;
    }

    /**
     * Applies a TripCancelled event exactly once and records what it did.
     *
     * <p>Four cases, each with a durable outcome:</p>
     * <ul>
     *   <li>no assignment — tombstone + inbox in one transaction, so a late
     *       TripRequested finds the trip cancelled instead of reserving;</li>
     *   <li>ASSIGNED — driver released, assignment cancelled, inbox, one
     *       transaction, guarded by the driver revision;</li>
     *   <li>already CANCELLED — inbox only, acknowledged as a duplicate;</li>
     *   <li>ACCEPTED/COMPLETED — the driver is occupied or the ride is over, so
     *       an ordinary cancellation must not release it. The conflict is
     *       recorded and acknowledged instead of being retried forever.</li>
     * </ul>
     */
    public CancellationOutcome cancelForEvent(UUID tripId, String eventId, String reason) {
        for (int attempt = 0; attempt < TRANSITION_ATTEMPTS; attempt++) {
            if (assignments.isCancelled(tripId) || assignments.inboxContains(eventId)) {
                return CancellationOutcome.ALREADY_RECORDED;
            }

            Optional<Assignment> existing = assignments.findByTripId(tripId);
            if (!existing.isPresent()) {
                return assignments.recordCancellation(tripId, eventId,
                        EventTypes.TRIP_CANCELLED, reason, Instant.now(clock));
            }

            Assignment assignment = existing.get();
            if (assignment.getStatus() == AssignmentStatus.CANCELLED) {
                assignments.recordInbox(eventId, EventTypes.TRIP_CANCELLED);
                return CancellationOutcome.ALREADY_CANCELLED;
            }
            if (assignment.getStatus() != AssignmentStatus.ASSIGNED) {
                return assignments.recordCancellationConflict(tripId, eventId,
                        EventTypes.TRIP_CANCELLED, reason, assignment.getStatus().name(),
                        Instant.now(clock));
            }

            Driver driver = drivers.findById(assignment.getDriverId())
                    .orElseThrow(() -> new DriverNotFoundException(assignment.getDriverId()));

            Instant now = Instant.now(clock);
            Assignment cancelled = assignment.copy();
            cancelled.cancel(now);

            Driver released = driver.copy();
            released.release(tripId, now);

            TransitionOutcome outcome = assignments.cancelReservation(
                    assignment, driver, cancelled, released, eventId, EventTypes.TRIP_CANCELLED);

            if (outcome == TransitionOutcome.APPLIED) {
                return CancellationOutcome.RESERVATION_CANCELLED;
            }
            // ASSIGNMENT_CONFLICT: the assignment moved on since we read it — the
            // next iteration re-reads and decides (usually "already cancelled").
            // DRIVER_CONFLICT: the driver's revision moved; the snapshot is stale.
        }
        throw new ConcurrentUpdateException(
                "Trip " + tripId + " cancellation could not be applied: the assignment kept"
                        + " changing concurrently; retry");
    }

    private OutboxMessage driverAssignedMessage(Assignment assignment,
                                                Driver driver,
                                                String correlationId,
                                                String causationId,
                                                Instant now) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", assignment.getTripId().toString());
        payload.put("driverId", driver.getDriverId().toString());
        payload.put("assignmentId", assignment.getTripId().toString());
        payload.put("driverName", driver.getName());
        payload.put("vehicle", driver.getVehicle().getModel()
                + " (" + driver.getVehicle().getPlateNumber() + ")");
        payload.put("assignmentStatus", assignment.getStatus().name());
        payload.put("assignedAt", assignment.getAssignedAt().toString());

        EventEnvelope envelope = eventCodec.event(EventTypes.DRIVER_ASSIGNED,
                assignment.getTripId(), 2, correlationId, causationId, payload, now);
        return new OutboxMessage(UUID.fromString(envelope.getEventId()), envelope.getEventType(),
                assignment.getTripId(), eventCodec.encode(envelope), now);
    }

    private OutboxMessage assignmentAcceptedMessage(Assignment assignment, Instant now,
                                                    String correlationId) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", assignment.getTripId().toString());
        payload.put("driverId", assignment.getDriverId().toString());
        payload.put("assignmentId", assignment.getTripId().toString());
        payload.put("assignmentStatus", assignment.getStatus().name());
        payload.put("acceptedAt", assignment.getAcceptedAt().toString());

        EventEnvelope envelope = eventCodec.event(EventTypes.ASSIGNMENT_ACCEPTED,
                assignment.getTripId(), 3, correlationId, null, payload, now);
        return new OutboxMessage(UUID.fromString(envelope.getEventId()), envelope.getEventType(),
                assignment.getTripId(), eventCodec.encode(envelope), now);
    }

    private OutboxMessage assignmentCompletedMessage(Assignment assignment, Instant now,
                                                     String correlationId) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", assignment.getTripId().toString());
        payload.put("driverId", assignment.getDriverId().toString());
        payload.put("assignmentId", assignment.getTripId().toString());
        payload.put("assignmentStatus", assignment.getStatus().name());
        payload.put("assignedAt", assignment.getAssignedAt().toString());
        payload.put("completedAt", assignment.getCompletedAt().toString());

        EventEnvelope envelope = eventCodec.event(EventTypes.ASSIGNMENT_COMPLETED,
                assignment.getTripId(), 4, correlationId, null, payload, now);
        return new OutboxMessage(UUID.fromString(envelope.getEventId()), envelope.getEventType(),
                assignment.getTripId(), eventCodec.encode(envelope), now);
    }

    private OutboxMessage dispatchUnavailableMessage(UUID tripId,
                                                     BigDecimal radiusKm,
                                                     int considered,
                                                     String correlationId,
                                                     String causationId,
                                                     Instant now) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("reason", "NO_DRIVER_AVAILABLE");
        payload.put("detail", "No available driver within " + radiusKm.toPlainString() + " km");
        payload.put("attemptedDrivers", considered);
        payload.put("occurredAt", now.toString());

        EventEnvelope envelope = eventCodec.event(EventTypes.DISPATCH_UNAVAILABLE,
                tripId, 2, correlationId, causationId, payload, now);
        return new OutboxMessage(UUID.fromString(envelope.getEventId()), envelope.getEventType(),
                tripId, eventCodec.encode(envelope), now);
    }

    /**
     * One reservation attempt. The driver is re-read immediately before the
     * transaction because the candidate came from a GSI, and GSI reads are
     * eventually consistent: the index may still list a driver that has just
     * been reserved. The transaction's condition is the real guard; the re-read
     * only avoids sending a write that is certain to fail.
     */
    private ReservationOutcome attemptReservation(UUID tripId,
                                                  GeoPoint pickup,
                                                  BigDecimal radiusKm,
                                                  String fingerprint,
                                                  UUID driverId) {
        ReservationOutcome outcome = ReservationOutcome.TRANSACTION_CONFLICT;
        for (int attempt = 0; attempt < RESERVATION_ATTEMPTS; attempt++) {
            Instant now = Instant.now(clock);
            Driver driver = drivers.findById(driverId).orElse(null);
            if (driver == null || driver.getStatus() != DriverStatus.AVAILABLE
                    || driver.getActiveTripId() != null) {
                return ReservationOutcome.DRIVER_TAKEN;
            }
            driver.reserve(tripId, now);
            Assignment assignment = Assignment.assigned(tripId, driverId, fingerprint, pickup, radiusKm, now);
            outcome = assignments.tryReserve(assignment, driver);
            if (outcome != ReservationOutcome.TRANSACTION_CONFLICT) {
                return outcome;
            }
        }
        return outcome;
    }

    public DispatchResult get(UUID tripId) {
        Assignment assignment = requireAssignment(tripId);
        Driver driver = drivers.findById(assignment.getDriverId())
                .orElseThrow(() -> new DriverNotFoundException(assignment.getDriverId()));
        return DispatchResult.view(assignment, driver, distance(assignment, driver));
    }

    /** Driver RESERVED -> ON_TRIP, assignment ASSIGNED -> ACCEPTED. */
    public DispatchResult accept(UUID tripId) {
        return accept(tripId, CorrelationContext.currentCorrelationIdOrGenerate());
    }

    /** Accept with the caller's correlation id carried into AssignmentAccepted. */
    public DispatchResult accept(UUID tripId, String correlationId) {
        return transitionTo(tripId, AssignmentStatus.ACCEPTED, "accepted",
                (now, assignment) -> assignment.accept(now),
                (now, driver) -> driver.acceptTrip(now),
                (now, assignment, cause) -> assignmentAcceptedMessage(assignment, now, cause),
                correlationId);
    }

    /** Driver RESERVED -> AVAILABLE (released), assignment ASSIGNED -> CANCELLED. */
    public DispatchResult cancel(UUID tripId) {
        return cancel(tripId, CorrelationContext.currentCorrelationIdOrGenerate());
    }

    public DispatchResult cancel(UUID tripId, String correlationId) {
        return transitionTo(tripId, AssignmentStatus.CANCELLED, "cancelled",
                (now, assignment) -> assignment.cancel(now),
                (now, driver) -> driver.release(tripId, now),
                (now, assignment, cause) -> null,
                correlationId);
    }

    /** Driver ON_TRIP -> AVAILABLE, assignment ACCEPTED -> COMPLETED. */
    public DispatchResult complete(UUID tripId) {
        return complete(tripId, CorrelationContext.currentCorrelationIdOrGenerate());
    }

    /** Complete with the caller's correlation id carried into AssignmentCompleted. */
    public DispatchResult complete(UUID tripId, String correlationId) {
        return transitionTo(tripId, AssignmentStatus.COMPLETED, "completed",
                (now, assignment) -> assignment.complete(now),
                (now, driver) -> driver.release(tripId, now),
                (now, assignment, cause) -> assignmentCompletedMessage(assignment, now, cause),
                correlationId);
    }

    /** Builds the event for one transition attempt. */
    private interface EventFactory {
        OutboxMessage create(Instant now, Assignment assignment, String correlationId);
    }

    /**
     * Applies a two-record transition atomically.
     *
     * <p>Repeating the operation that has already been applied returns the
     * current state (idempotent). Repeating it in a state that the lifecycle
     * does not allow is a 409. Losing a race is resolved by re-reading and
     * re-planning, not by guessing: a driver revision conflict means a location
     * update or another mutation landed between the read and the write, so the
     * only safe answer is to start from the fresh state again.</p>
     */
    private DispatchResult transitionTo(UUID tripId,
                                        AssignmentStatus target,
                                        String action,
                                        BiConsumer<Instant, Assignment> assignmentStep,
                                        BiConsumer<Instant, Driver> driverStep,
                                        EventFactory eventFactory,
                                        String correlationId) {
        for (int attempt = 0; attempt < TRANSITION_ATTEMPTS; attempt++) {
            Assignment assignment = requireAssignment(tripId);

            if (assignment.getStatus() == target) {
                return replay(assignment);
            }
            if (!assignment.getStatus().canTransitionTo(target)) {
                throw new InvalidAssignmentStateException(tripId, assignment.getStatus(), action);
            }

            Driver driver = drivers.findById(assignment.getDriverId())
                    .orElseThrow(() -> new DriverNotFoundException(assignment.getDriverId()));

            Instant now = Instant.now(clock);
            Assignment updatedAssignment = assignment.copy();
            assignmentStep.accept(now, updatedAssignment);

            Driver updatedDriver = driver.copy();
            try {
                driverStep.accept(now, updatedDriver);
            } catch (InvalidDriverStateException e) {
                // The driver moved under us — released by a concurrent duplicate of
                // this very operation, or engaged elsewhere. The snapshot the plan
                // was built from is stale, so this is a lost race, not a verdict:
                // re-read and re-plan. If the assignment has since reached the
                // target, the next iteration replays it (a duplicate completion
                // must answer with the completed state, not a 409); otherwise the
                // loop exhausts into a conflict rather than guessing.
                continue;
            }

            // The event describes the state this transaction is about to persist,
            // and is written inside that same transaction: the lifecycle change and
            // its event cannot diverge.
            OutboxMessage event = eventFactory.create(now, updatedAssignment, correlationId);

            TransitionOutcome outcome = assignments.applyTransition(
                    assignment, driver, updatedAssignment, updatedDriver, event);

            if (outcome == TransitionOutcome.APPLIED) {
                return DispatchResult.transitioned(updatedAssignment, updatedDriver,
                        distance(updatedAssignment, updatedDriver));
            }
            if (outcome == TransitionOutcome.ASSIGNMENT_CONFLICT) {
                // The assignment moved on under us: replay if it reached the
                // target, otherwise the lifecycle forbids the transition.
                Assignment latest = requireAssignment(tripId);
                if (latest.getStatus() == target) {
                    return replay(latest);
                }
                throw new InvalidAssignmentStateException(tripId, latest.getStatus(), action);
            }
            // DRIVER_CONFLICT means a location update (or another mutation) won
            // the race and the driver's revision moved on. The snapshot used for
            // this attempt is now worthless, so loop: the next iteration re-reads
            // the assignment and the driver from DynamoDB, re-checks that the
            // transition is still legal for the fresh status, and rebuilds the
            // request from the freshest geoCell / availabilityKey. A genuine
            // invalid state is not retried — re-planning throws
            // InvalidDriverStateException before any write is attempted.
            // TRANSACTION_CONFLICT is DynamoDB asking for the same thing.
        }
        throw new ConcurrentUpdateException(
                "Assignment " + tripId + " could not be " + action
                        + ": the driver kept changing concurrently; retry the request");
    }

    private Assignment requireAssignment(UUID tripId) {
        return assignments.findByTripId(tripId)
                .orElseThrow(() -> new AssignmentNotFoundException(tripId));
    }

    private DispatchResult replayOrConflict(Assignment existing, String fingerprint) {
        if (!existing.matches(fingerprint)) {
            throw new AssignmentConflictException(existing.getTripId());
        }
        return replay(existing);
    }

    private DispatchResult replay(Assignment assignment) {
        Driver driver = drivers.findById(assignment.getDriverId())
                .orElseThrow(() -> new DriverNotFoundException(assignment.getDriverId()));
        return DispatchResult.replayed(assignment, driver, distance(assignment, driver));
    }

    private BigDecimal distance(Assignment assignment, Driver driver) {
        return driver.hasLocation() ? Geo.distanceKm(assignment.pickup(), driver.location()) : null;
    }
}
