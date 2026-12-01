package com.raahi.trip.messaging;

import com.raahi.trip.service.TripService;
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

    private final TripService trips;
    private final InboxStore inbox;
    private final Clock clock;

    public TripEventHandler(TripService trips, InboxStore inbox, Clock clock) {
        this.trips = trips;
        this.inbox = inbox;
        this.clock = clock;
    }

    @Transactional
    public Outcome handle(EventEnvelope envelope) {
        Instant now = Instant.now(clock);
        UUID aggregateId = UUID.fromString(envelope.getAggregateId());

        boolean fresh = inbox.claim(envelope.getEventId(), envelope.getEventType(),
                aggregateId, envelope.getAggregateVersion(), now);
        if (!fresh) {
            log.info("event_duplicate eventId={} type={} correlationId={}",
                    envelope.getEventId(), envelope.getEventType(), envelope.getCorrelationId());
            return Outcome.DUPLICATE;
        }

        switch (envelope.getEventType()) {
            case EventTypes.DRIVER_ASSIGNED:
                applyDriverAssigned(envelope, aggregateId, now);
                return Outcome.APPLIED;
            case EventTypes.DISPATCH_UNAVAILABLE:
                applyDispatchUnavailable(envelope, aggregateId, now);
                return Outcome.APPLIED;
            default:
                throw new InvalidEventException("Unknown eventType " + envelope.getEventType());
        }
    }

    private void applyDriverAssigned(EventEnvelope envelope, UUID tripId, Instant now) {
        UUID driverId = uuid(envelope, "driverId");
        Instant assignedAt = envelope.getPayload().hasNonNull("assignedAt")
                ? Instant.parse(envelope.getPayload().get("assignedAt").asText())
                : now;
        trips.applyDriverAssigned(tripId, driverId, assignedAt);
        log.info("trip_assigned tripId={} driverId={} eventId={} correlationId={}",
                tripId, driverId, envelope.getEventId(), envelope.getCorrelationId());
    }

    private void applyDispatchUnavailable(EventEnvelope envelope, UUID tripId, Instant now) {
        String reason = envelope.getPayload().path("reason").asText("UNKNOWN");
        boolean changed = trips.applyDispatchUnavailable(tripId, reason, now);
        log.info("trip_dispatch_unavailable tripId={} reason={} changed={} eventId={} correlationId={}",
                tripId, reason, changed, envelope.getEventId(), envelope.getCorrelationId());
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
