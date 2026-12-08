package com.raahi.dispatch.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.repository.AssignmentRepository;
import com.raahi.dispatch.service.CancellationOutcome;
import com.raahi.dispatch.service.DispatchService;
import com.raahi.dispatch.service.DispatchWorkflowOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import com.raahi.dispatch.logging.LogContext;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Consumes {@code raahi-dispatch-commands} (TripRequested).
 *
 * <p>Order of checks matches the failure taxonomy: signature and shape first
 * (poison -> redrive to DLQ, never acknowledged), then the inbox (duplicate ->
 * acknowledge), then the business call (no driver is an outcome, not a failure).
 * The message is deleted only after the assignment transaction committed.</p>
 */
@Component
public class DispatchEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(DispatchEventConsumer.class);

    private final SqsClient sqs;
    private final MessagingProperties properties;
    private final EventCodec codec;
    private final DispatchService dispatch;
    private final AssignmentRepository assignments;
    private final DispatchMessagingMetrics metrics;

    public DispatchEventConsumer(SqsClient sqs,
                                 MessagingProperties properties,
                                 EventCodec codec,
                                 DispatchService dispatch,
                                 AssignmentRepository assignments,
                                 DispatchMessagingMetrics metrics) {
        this.sqs = sqs;
        this.properties = properties;
        this.codec = codec;
        this.dispatch = dispatch;
        this.assignments = assignments;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${raahi.messaging.consumer-delay-ms:500}",
            initialDelayString = "${raahi.messaging.consumer-initial-delay-ms:0}")
    public void poll() {
        if (!properties.isEnabled()) {
            return;
        }
        String queueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getDispatchQueue());
        int maxBatches = Math.max(1, properties.getConsumerMaxBatchesPerPoll());
        for (int batch = 0; batch < maxBatches; batch++) {
            ReceiveMessageResponse response;
            try {
                response = sqs.receiveMessage(ReceiveMessageRequest.builder()
                        .queueUrl(queueUrl)
                        .maxNumberOfMessages(properties.getConsumerMaxMessages())
                        // The first receive may wait; subsequent ones only run when the
                        // previous page was full, so a short wait drains a backlog fast
                        // without holding a thread for 10 s per empty page.
                        .waitTimeSeconds(batch == 0 ? 10 : 1)
                        .visibilityTimeout(properties.getVisibilitySeconds())
                        .build());
            } catch (RuntimeException e) {
                log.warn("dispatch_queue_receive_failed queue={} error={}",
                        properties.getDispatchQueue(), e.getMessage());
                return;
            }

            if (response.messages().isEmpty()) {
                return;
            }

            for (Message message : response.messages()) {
                // Cleared first, so a pooled thread can never carry the previous
                // message's identity into this one's log lines.
                LogContext.clear();
                try {
                    EventEnvelope envelope = codec.decode(message.body());
                    LogContext.apply(envelope);
                    UUID tripId = requiredUuid(envelope.getPayload(), "tripId");
                    if (!tripId.toString().equals(envelope.getAggregateId())) {
                        throw new InvalidEventException("aggregateId does not match payload.tripId");
                    }

                    // Two commands share this queue: TripRequested dispatches, and
                    // TripCancelled compensates. Ordering is not guaranteed, so both
                    // paths must be safe to apply in either order.
                    if (EventTypes.TRIP_CANCELLED.equals(envelope.getEventType())) {
                        handleCancellation(queueUrl, message, envelope, tripId);
                        continue;
                    }
                    if (!EventTypes.TRIP_REQUESTED.equals(envelope.getEventType())) {
                        throw new InvalidEventException("Unexpected eventType " + envelope.getEventType());
                    }
                    GeoPoint pickup = new GeoPoint(
                            requiredDecimal(envelope.getPayload(), "pickupLatitude"),
                            requiredDecimal(envelope.getPayload(), "pickupLongitude"));
                    BigDecimal radius = envelope.getPayload().hasNonNull("radiusKm")
                            ? envelope.getPayload().get("radiusKm").decimalValue()
                            : null;

                    if (assignments.inboxContains(envelope.getEventId())) {
                        metrics.duplicate();
                        LogContext.outcome("DUPLICATE");
                        log.info("dispatch_command_duplicate tripId={} eventId={} correlationId={}",
                                tripId, envelope.getEventId(), envelope.getCorrelationId());
                        delete(queueUrl, message);
                        continue;
                    }

                    DispatchWorkflowOutcome outcome = dispatch.assignForEvent(tripId, pickup, radius,
                            envelope.getEventId(), envelope.getCorrelationId(), envelope.getOccurredAt());

                    switch (outcome) {
                        case ASSIGNED:
                            metrics.processed();
                            break;
                        case REPLAYED:
                        case DUPLICATE:
                            metrics.duplicate();
                            break;
                        case UNAVAILABLE:
                            metrics.processed();
                            break;
                        case CANCELLED:
                            // The tombstone absorbed a command for an already-cancelled
                            // trip: consumed, nothing reserved, nothing emitted.
                            metrics.processed();
                            break;
                        default:
                            metrics.processed();
                    }
                    LogContext.outcome(outcome.name());
                    log.info("trip_requested_processed tripId={} eventId={} correlationId={} outcome={}",
                            tripId, envelope.getEventId(), envelope.getCorrelationId(), outcome);
                    delete(queueUrl, message);
                } catch (InvalidEventException e) {
                    metrics.invalid();
                    LogContext.outcome("INVALID");
                    log.warn("dispatch_command_rejected messageId={} reason={} (left on queue for redrive)",
                            message.messageId(), e.getMessage());
                } catch (RuntimeException e) {
                    metrics.failed();
                    LogContext.outcome("FAILED");
                    log.error("dispatch_command_failed messageId={} error={} (left on queue)",
                            message.messageId(), e.getMessage());
                } finally {
                    LogContext.clear();
                }
            }

            if (response.messages().size() < properties.getConsumerMaxMessages()) {
                return;
            }
        }
    }

    /**
     * One TripCancelled delivery.
     *
     * <p>The outcome is always recorded durably before the message is deleted — a
     * cancellation that must not release an occupied driver still leaves a
     * conflict record instead of vanishing.</p>
     */
    private void handleCancellation(String queueUrl, Message message,
                                    EventEnvelope envelope, UUID tripId) {
        if (assignments.inboxContains(envelope.getEventId())) {
            metrics.duplicate();
            delete(queueUrl, message);
            return;
        }

        String reason = envelope.getPayload().path("reason").asText(null);
        CancellationOutcome outcome = dispatch.cancelForEvent(tripId, envelope.getEventId(), reason);
        LogContext.outcome(outcome.name());

        if (outcome == CancellationOutcome.CONFLICT_IN_PROGRESS
                || outcome == CancellationOutcome.CONFLICT_COMPLETED) {
            log.warn("trip_cancellation_conflict tripId={} outcome={} eventId={}",
                    tripId, outcome, envelope.getEventId());
        } else if (outcome == CancellationOutcome.ALREADY_RECORDED
                || outcome == CancellationOutcome.ALREADY_CANCELLED) {
            metrics.duplicate();
            log.info("trip_cancellation_duplicate tripId={} outcome={} eventId={}",
                    tripId, outcome, envelope.getEventId());
        } else {
            metrics.processed();
            log.info("trip_cancelled tripId={} outcome={} eventId={} correlationId={}",
                    tripId, outcome, envelope.getEventId(), envelope.getCorrelationId());
        }
        delete(queueUrl, message);
    }

    private void delete(String queueUrl, Message message) {
        try {
            sqs.deleteMessage(DeleteMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .receiptHandle(message.receiptHandle())
                    .build());
        } catch (RuntimeException e) {
            // The state is committed; redelivery is absorbed by the inbox.
            log.warn("dispatch_command_delete_failed messageId={} error={}",
                    message.messageId(), e.getMessage());
        }
    }

    private static UUID requiredUuid(JsonNode payload, String field) {
        String value = payload.path(field).asText(null);
        if (value == null) {
            throw new InvalidEventException("payload." + field + " is required");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new InvalidEventException("payload." + field + " must be a UUID");
        }
    }

    private static BigDecimal requiredDecimal(JsonNode payload, String field) {
        JsonNode node = payload.get(field);
        if (node == null || !node.isNumber()) {
            throw new InvalidEventException("payload." + field + " must be a number");
        }
        BigDecimal value = node.decimalValue();
        double asDouble = value.doubleValue();
        boolean latitude = field.endsWith("Latitude");
        if (latitude ? asDouble < -90 || asDouble > 90 : asDouble < -180 || asDouble > 180) {
            throw new InvalidEventException("payload." + field + " is out of range");
        }
        return value;
    }
}
