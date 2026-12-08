package com.raahi.trip.messaging;

import com.raahi.trip.service.TripService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.logging.LogContext;
import com.raahi.trip.metrics.TripMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Applies Trip-side events in one transaction: inbox claim, state change, done.
 *
 * <p>A duplicate is detected by the inbox primary key and acknowledged without
 * touching the trip. An event that references an unknown trip throws, the
 * transaction rolls back, the message is not deleted, and SQS redelivers it;
 * after the queue's receive limit it lands in the DLQ instead of looping.</p>
 */
@Service
public class TripEventHandler {

    private static final Logger log = LoggerFactory.getLogger(TripEventHandler.class);

    /** Trip event sequence: 1 requested, 2 assigned, 3 started, 4 completed, 5 paid. */
    private static final int TRIP_COMPLETED_VERSION = 5;

    private final TripService trips;
    private final InboxStore inbox;
    private final OutboxStore outbox;
    private final EventCodec codec;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TripMetrics metrics;

    public TripEventHandler(TripService trips, InboxStore inbox, OutboxStore outbox,
                            EventCodec codec, ObjectMapper objectMapper, Clock clock,
                            TripMetrics metrics) {
        this.trips = trips;
        this.inbox = inbox;
        this.outbox = outbox;
        this.codec = codec;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional
    public Outcome handle(EventEnvelope envelope) {
        Instant now = Instant.now(clock);
        UUID aggregateId = UUID.fromString(envelope.getAggregateId());

        boolean fresh = inbox.claim(envelope.getEventId(), envelope.getEventType(),
                aggregateId, envelope.getAggregateVersion(), now);
        if (!fresh) {
            LogContext.outcome("DUPLICATE");
            log.info("event_duplicate eventId={} type={} correlationId={}",
                    envelope.getEventId(), envelope.getEventType(), envelope.getCorrelationId());
            return Outcome.DUPLICATE;
        }

        switch (envelope.getEventType()) {
            case EventTypes.DRIVER_ASSIGNED:
                applyDriverAssigned(envelope, aggregateId, now);
                metrics.dispatchAssigned();
                LogContext.outcome("APPLIED");
                return Outcome.APPLIED;
            case EventTypes.DISPATCH_UNAVAILABLE:
                applyDispatchUnavailable(envelope, aggregateId, now);
                metrics.dispatchUnavailable();
                LogContext.outcome("APPLIED");
                return Outcome.APPLIED;
            case EventTypes.ASSIGNMENT_ACCEPTED:
                applyAssignmentAccepted(envelope, aggregateId, now);
                LogContext.outcome("APPLIED");
                return Outcome.APPLIED;
            case EventTypes.ASSIGNMENT_COMPLETED:
                applyAssignmentCompleted(envelope, aggregateId, now);
                metrics.completed();
                LogContext.outcome("APPLIED");
                return Outcome.APPLIED;
            default:
                throw new InvalidEventException("Unknown eventType " + envelope.getEventType());
        }
    }

    private void applyDriverAssigned(EventEnvelope envelope, UUID tripId, Instant now) {
        LogContext.outcome("APPLIED");
        UUID driverId = uuid(envelope, "driverId");
        Instant assignedAt = envelope.getPayload().hasNonNull("assignedAt")
                ? Instant.parse(envelope.getPayload().get("assignedAt").asText())
                : now;
        trips.applyDriverAssigned(tripId, driverId, assignedAt);
        log.info("trip_assigned tripId={} driverId={} eventId={} correlationId={}",
                tripId, driverId, envelope.getEventId(), envelope.getCorrelationId());
    }

    private void applyDispatchUnavailable(EventEnvelope envelope, UUID tripId, Instant now) {
        LogContext.outcome("APPLIED");
        String reason = envelope.getPayload().path("reason").asText("UNKNOWN");
        boolean changed = trips.applyDispatchUnavailable(tripId, reason, now);
        log.info("trip_dispatch_unavailable tripId={} reason={} changed={} eventId={} correlationId={}",
                tripId, reason, changed, envelope.getEventId(), envelope.getCorrelationId());
    }

    private void applyAssignmentAccepted(EventEnvelope envelope, UUID tripId, Instant now) {
        LogContext.outcome("APPLIED");
        Instant acceptedAt = instant(envelope, "acceptedAt", now);
        trips.applyAssignmentAccepted(tripId, acceptedAt);
        log.info("trip_started tripId={} eventId={} correlationId={}",
                tripId, envelope.getEventId(), envelope.getCorrelationId());
    }

    private void applyAssignmentCompleted(EventEnvelope envelope, UUID tripId, Instant now) {
        LogContext.outcome("APPLIED");
        Instant completedAt = instant(envelope, "completedAt", now);
        Trip trip = trips.applyAssignmentCompleted(tripId, completedAt);
        enqueueTripCompleted(trip, envelope, now);
        log.info("trip_completed tripId={} driverId={} eventId={} correlationId={}",
                tripId, trip.getAssignedDriverId(), envelope.getEventId(),
                envelope.getCorrelationId());
    }

    /**
     * The event that triggers payment capture.
     *
     * <p>Its own eventId, the producer's correlationId carried through, and the
     * arriving event's id as causationId — so the whole ride can be followed from
     * one id and Payment can deduplicate on a stable key.</p>
     */
    private void enqueueTripCompleted(Trip trip, EventEnvelope arriving, Instant now) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", trip.getId().toString());
        payload.put("riderId", trip.getRiderId().toString());
        if (trip.getAssignedDriverId() != null) {
            payload.put("driverId", trip.getAssignedDriverId().toString());
        }
        payload.put("fareAmount", trip.getFareAmount());
        payload.put("currency", trip.getCurrency());
        payload.put("requestedAt", trip.getRequestedAt().toString());
        payload.put("completedAt", trip.getCompletedAt().toString());

        EventEnvelope event = codec.event(EventTypes.TRIP_COMPLETED, trip.getId(),
                TRIP_COMPLETED_VERSION, arriving.getCorrelationId(), arriving.getEventId(),
                payload, now);
        outbox.enqueue(UUID.randomUUID(), event, codec.encode(event), now);
    }

    private static Instant instant(EventEnvelope envelope, String field, Instant fallback) {
        return envelope.getPayload().hasNonNull(field)
                ? Instant.parse(envelope.getPayload().get(field).asText())
                : fallback;
    }

    private static UUID uuid(EventEnvelope envelope, String field) {
        String value = envelope.getPayload().path(field).asText(null);
        if (value == null) {
            throw new InvalidEventException("payload." + field + " is required");
        }
        return UUID.fromString(value);
    }

    public enum Outcome {
        APPLIED,
        DUPLICATE
    }
}
