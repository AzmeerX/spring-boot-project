package com.raahi.trip.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import com.raahi.trip.logging.LogContext;

/**
 * Long-polls {@code raahi-trip-events} and applies each event.
 *
 * <p>A message is deleted only after {@link TripEventHandler} commits. Anything
 * that cannot be processed — bad signature, malformed payload, unknown trip,
 * illegal transition — leaves the message on the queue; after the queue's
 * redrive limit it is moved to the DLQ. Nothing is ever silently acknowledged.</p>
 */
@Component
public class TripEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(TripEventConsumer.class);

    private final SqsClient sqs;
    private final MessagingProperties properties;
    private final EventCodec codec;
    private final TripEventHandler handler;
    private final MessagingMetrics metrics;

    public TripEventConsumer(SqsClient sqs,
                             MessagingProperties properties,
                             EventCodec codec,
                             TripEventHandler handler,
                             MessagingMetrics metrics) {
        this.sqs = sqs;
        this.properties = properties;
        this.codec = codec;
        this.handler = handler;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${raahi.messaging.consumer-delay-ms:500}",
            initialDelayString = "${raahi.messaging.consumer-initial-delay-ms:0}")
    public void poll() {
        if (!properties.isEnabled()) {
            return;
        }
        String queueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getTripQueue());
        ReceiveMessageResponse response;
        try {
            response = sqs.receiveMessage(ReceiveMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .maxNumberOfMessages(properties.getConsumerMaxMessages())
                    .waitTimeSeconds(10)
                    .visibilityTimeout(properties.getVisibilitySeconds())
                    .build());
        } catch (RuntimeException e) {
            log.warn("trip_queue_receive_failed queue={} error={}", properties.getTripQueue(), e.getMessage());
            return;
        }

        for (Message message : response.messages()) {
            // Cleared first, so a pooled thread can never carry the previous
            // message's identity into this one's log lines.
            LogContext.clear();
            try {
                EventEnvelope envelope = codec.decode(message.body());
                LogContext.apply(envelope);
                TripEventHandler.Outcome outcome = handler.handle(envelope);
                if (outcome == TripEventHandler.Outcome.DUPLICATE) {
                    metrics.duplicate();
                } else {
                    metrics.consumed();
                }
                LogContext.outcome(outcome.name());
                delete(queueUrl, message);
            } catch (InvalidEventException e) {
                metrics.invalid();
                LogContext.outcome("INVALID");
                log.warn("event_rejected eventId={} reason={} (message left on queue for redrive)",
                        message.messageId(), e.getMessage());
            } catch (RuntimeException e) {
                metrics.failed();
                LogContext.outcome("FAILED");
                log.error("event_processing_failed messageId={} error={} (message left on queue)",
                        message.messageId(), e.getMessage());
            } finally {
                // Also cleared after the last message, not only before the next
                // one: the thread goes back to the pool either way.
                LogContext.clear();
            }
        }
    }

    private void delete(String queueUrl, Message message) {
        try {
            sqs.deleteMessage(DeleteMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .receiptHandle(message.receiptHandle())
                    .build());
        } catch (RuntimeException e) {
            // The work is committed; the message will be redelivered and the
            // inbox will turn it into a no-op.
            log.warn("event_delete_failed messageId={} error={}", message.messageId(), e.getMessage());
        }
    }
}
