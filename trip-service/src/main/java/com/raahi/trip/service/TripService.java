package com.raahi.trip.service;

import com.raahi.trip.domain.FareCalculator;
import com.raahi.trip.domain.FareEstimate;
import com.raahi.trip.domain.GeoPoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.domain.exception.InvalidTripRequestException;
import com.raahi.trip.messaging.EventCodec;
import com.raahi.trip.messaging.EventEnvelope;
import com.raahi.trip.messaging.EventTypes;
import com.raahi.trip.messaging.OutboxStore;
import com.raahi.trip.domain.exception.TripNotFoundException;
import com.raahi.trip.logging.CorrelationContext;
import com.raahi.trip.metrics.TripMetrics;
import com.raahi.trip.repository.TripRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Application service for the trip lifecycle.
 *
 * <p>Owns the use cases, the transaction boundaries and the ordering of the
 * steps (validate -> price -> persist). Everything business-shaped lives in
 * {@link Trip} / {@link TripStatus} / {@link FareCalculator}; everything
 * HTTP-shaped lives in the controller. This class is the only place that knows
 * about both.</p>
 */
@Service
public class TripService {

    /** Terminal slot in the trip-scoped event sequence (1..5 are the lifecycle). */
    private static final int TRIP_CANCELLED_VERSION = 6;

    private final TripRepository tripRepository;
    private final FareCalculator fareCalculator;
    private final IdempotencyGuard idempotencyGuard;
    private final OutboxStore outbox;
    private final EventCodec eventCodec;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TripMetrics metrics;

    public TripService(TripRepository tripRepository,
                       FareCalculator fareCalculator,
                       IdempotencyGuard idempotencyGuard,
                       OutboxStore outbox,
                       EventCodec eventCodec,
                       ObjectMapper objectMapper,
                       Clock clock,
                       TripMetrics metrics) {
        this.tripRepository = tripRepository;
        this.fareCalculator = fareCalculator;
        this.idempotencyGuard = idempotencyGuard;
        this.outbox = outbox;
        this.eventCodec = eventCodec;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * Requests a ride, optionally guarded by an idempotency key.
     *
     * <p>Everything happens in one transaction: the idempotency reservation, the
     * trip insert and the completion of the key. Either all three are committed
     * or none is, which is what makes a retry after a failure safe.</p>
     *
     * @param idempotencyKey client-supplied key; blank or {@code null} means
     *                       "not idempotent" (documented behaviour)
     * @throws InvalidTripRequestException      when pickup and dropoff are the same point
     * @throws com.raahi.trip.domain.exception.IdempotencyKeyConflictException
     *                                          when the key was used with a different payload
     */
    @Transactional
    public TripCreationResult createTrip(UUID riderId, GeoPoint pickup, GeoPoint dropoff, String idempotencyKey) {
        return createTrip(riderId, pickup, dropoff, idempotencyKey,
                CorrelationContext.currentCorrelationIdOrGenerate());
    }

    /**
     * Same use case, with the caller's correlation id made explicit.
     *
     * <p>The id is the one the HTTP request was given; it is written into the
     * TripRequested envelope so Dispatch and Payment log the same ride under the
     * same value. Passing it in (rather than reading MDC inside the domain flow)
     * keeps the service callable from a test or a scheduled job without a request
     * context.</p>
     */
    @Transactional
    public TripCreationResult createTrip(UUID riderId, GeoPoint pickup, GeoPoint dropoff,
                                         String idempotencyKey, String correlationId) {
        Objects.requireNonNull(riderId, "riderId");
        Objects.requireNonNull(pickup, "pickup");
        Objects.requireNonNull(dropoff, "dropoff");

        // Reject impossible requests before touching the idempotency table: a
        // semantic error must not consume a key (and must not make concurrent
        // invalid requests queue behind each other).
        if (pickup.isSameAs(dropoff)) {
            throw new InvalidTripRequestException("Pickup and dropoff locations must be different");
        }

        Instant now = Instant.now(clock);
        String resolvedCorrelation = correlationId == null || correlationId.isEmpty()
                ? CorrelationContext.currentCorrelationIdOrGenerate() : correlationId;

        if (!StringUtils.hasText(idempotencyKey)) {
            return TripCreationResult.created(
                    createTripEntity(riderId, pickup, dropoff, now, resolvedCorrelation));
        }

        String key = idempotencyKey.trim();
        String fingerprint = RequestFingerprint.of(riderId, pickup, dropoff);

        Optional<UUID> replayOf = idempotencyGuard.reserve(key, riderId, fingerprint, now);
        if (replayOf.isPresent()) {
            UUID tripId = replayOf.get();
            Trip existing = tripRepository.findById(tripId)
                    .orElseThrow(() -> new TripNotFoundException(tripId));
            metrics.idempotentReplay();
            return TripCreationResult.replayed(existing);
        }

        Trip trip = createTripEntity(riderId, pickup, dropoff, now, resolvedCorrelation);
        idempotencyGuard.complete(key, trip.getId());
        return TripCreationResult.created(trip);
    }

    /**
     * Convenience overload for callers that do not need idempotency.
     */
    @Transactional
    public Trip createTrip(UUID riderId, GeoPoint pickup, GeoPoint dropoff) {
        return createTrip(riderId, pickup, dropoff, null).getTrip();
    }

    /**
     * @throws TripNotFoundException when no trip has the given id
     */
    @Transactional(readOnly = true)
    public Trip getTrip(UUID tripId) {
        return tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
    }

    /**
     * Cancels a trip, enforcing the lifecycle rules.
     *
     * @param reason optional free-text reason
     * @throws TripNotFoundException    when no trip has the given id
     * @throws com.raahi.trip.domain.exception.InvalidTripStateException
     *                                  when the trip can no longer be cancelled
     */
    @Transactional
    public Trip cancelTrip(UUID tripId, String reason) {
        return cancelTrip(tripId, reason, CorrelationContext.currentCorrelationIdOrGenerate());
    }

    /** Cancellation with the caller's correlation id carried into TripCancelled. */
    @Transactional
    public Trip cancelTrip(UUID tripId, String reason, String correlationId) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
        Instant now = Instant.now(clock);
        String resolvedCorrelation = correlationId == null || correlationId.isEmpty()
                ? CorrelationContext.currentCorrelationIdOrGenerate() : correlationId;

        // Throws (409) for a terminal trip, so the outbox row below is only written
        // when the cancellation actually happened. A repeated request therefore has
        // no business effect and emits no second event.
        trip.cancel(reason, now);

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", trip.getId().toString());
        payload.put("riderId", trip.getRiderId().toString());
        if (trip.getAssignedDriverId() != null) {
            payload.put("driverId", trip.getAssignedDriverId().toString());
        }
        payload.put("status", trip.getStatus().name());
        payload.put("reason", reason == null ? "" : reason);
        payload.put("cancelledAt", trip.getCancelledAt().toString());

        // Cancellation is the terminal fact about this trip, so it gets the last
        // slot in the trip-scoped sequence. `causationId` is null: the rider's
        // request is the cause, and it has no event of its own.
        EventEnvelope event = eventCodec.event(EventTypes.TRIP_CANCELLED, trip.getId(),
                TRIP_CANCELLED_VERSION, resolvedCorrelation, null, payload, now);
        outbox.enqueue(UUID.randomUUID(), event, eventCodec.encode(event), now);
        metrics.cancelled();

        // Managed entity: the state change is flushed on commit. save() is kept
        // explicit so the returned instance is unambiguously the persisted one.
        return tripRepository.save(trip);
    }

    private Trip createTripEntity(UUID riderId, GeoPoint pickup, GeoPoint dropoff,
                                  Instant now, String correlationId) {
        FareEstimate estimate = fareCalculator.estimate(pickup, dropoff);
        // dispatchStatus starts as PENDING in the entity itself, so this insert is
        // the only write: the outbox row below commits with it or not at all.
        Trip trip = tripRepository.save(Trip.request(riderId, pickup, dropoff, estimate, now));

        // Same transaction as the trip insert: either the trip exists and its
        // TripRequested event is durable, or neither does. The publisher is a
        // separate process (thread) and cannot see the row before commit.
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", trip.getId().toString());
        payload.put("riderId", trip.getRiderId().toString());
        payload.put("pickupLatitude", trip.getPickup().getLatitude());
        payload.put("pickupLongitude", trip.getPickup().getLongitude());
        payload.put("fareAmount", trip.getFareAmount());
        payload.put("currency", trip.getCurrency());
        payload.put("requestedAt", trip.getRequestedAt().toString());

        EventEnvelope envelope = eventCodec.event(EventTypes.TRIP_REQUESTED, trip.getId(), 1,
                correlationId, null, payload, now);
        outbox.enqueue(UUID.randomUUID(), envelope, eventCodec.encode(envelope), now);
        metrics.created();
        return trip;
    }

    /**
     * Applies a DriverAssigned event. Called by the consumer inside its own
     * transaction, through the normal domain methods.
     */
    @Transactional
    public Trip applyDriverAssigned(UUID tripId, UUID driverId, Instant assignedAt) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
        trip.assignDriver(driverId, assignedAt);
        return tripRepository.save(trip);
    }

    /**
     * @return false when the trip had already moved past dispatch, in which case
     *         the event is stale and must not undo a real assignment
     */
    @Transactional
    public boolean applyDispatchUnavailable(UUID tripId, String reason, Instant now) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
        boolean changed = trip.markDispatchUnavailable(reason, now);
        tripRepository.save(trip);
        return changed;
    }

    /**
     * Applies AssignmentAccepted: the driver accepted, so the ride starts.
     *
     * @throws com.raahi.trip.domain.exception.InvalidTripStateException when the
     *         trip cannot be started from its current state
     */
    @Transactional
    public Trip applyAssignmentAccepted(UUID tripId, Instant acceptedAt) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
        trip.startTrip(acceptedAt);
        return tripRepository.save(trip);
    }

    /**
     * Applies AssignmentCompleted: the ride is over.
     *
     * <p>Only legal from IN_PROGRESS, so an out-of-order completion cannot skip
     * the start of the ride. Repeating it is a no-op at the domain level; the
     * inbox is what prevents a second TripCompleted from being produced.</p>
     */
    @Transactional
    public Trip applyAssignmentCompleted(UUID tripId, Instant completedAt) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
        trip.completeTrip(completedAt);
        return tripRepository.save(trip);
    }
}
