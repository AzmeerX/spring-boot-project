package com.raahi.trip.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Moves pending outbox rows to ElasticMQ.
 *
 * <p>Each row is claimed with a lease before the network call and marked
 * published only after the broker accepted it. The crash window between
 * {@code SendMessage} and {@code markPublished} is therefore real and expected:
 * the row is retried and the same bytes — same {@code eventId} — are sent again.
 * Consumers deduplicate, which is exactly why the event id lives in the row
 * rather than being generated per attempt.</p>
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final long MAX_BACKOFF_MS = 30_000L;

    private final OutboxStore store;
    private final SqsClient sqs;
    private final MessagingProperties properties;
    private final MessagingMetrics metrics;
    private final Clock clock;

    public OutboxPublisher(OutboxStore store,
                           SqsClient sqs,
                           MessagingProperties properties,
                           MessagingMetrics metrics,
                           Clock clock) {
        this.store = store;
        this.sqs = sqs;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${raahi.messaging.publisher-delay-ms:500}",
            initialDelayString = "${raahi.messaging.publisher-initial-delay-ms:0}")
    public void publishPending() {
        if (!properties.isEnabled()) {
            return;
        }
        String dispatchQueueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getDispatchQueue());
        String paymentQueueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getPaymentQueue());
        List<OutboxStore.ClaimedEvent> claimed;
        try {
            claimed = store.claim(properties.getPublisherBatchSize(),
                    properties.getSendLeaseSeconds(), Instant.now(clock));
        } catch (RuntimeException e) {
            log.warn("Outbox claim failed: {}", e.getMessage());
            return;
        }

        for (OutboxStore.ClaimedEvent event : claimed) {
            // One outbox, several destinations: dispatch receives trip lifecycle
            // commands, payment receives TripCompleted. Routing is by event type so
            // a new consumer needs no new table.
            boolean forPayment = EventTypes.TRIP_COMPLETED.equals(event.getEventType());
            String queueUrl = forPayment ? paymentQueueUrl : dispatchQueueUrl;
            String queueName = forPayment ? properties.getPaymentQueue() : properties.getDispatchQueue();
            try {
                sqs.sendMessage(SendMessageRequest.builder()
                        .queueUrl(queueUrl)
                        .messageBody(event.getEnvelope())
                        .build());
                store.markPublished(event.getId(), Instant.now(clock));
                metrics.published();
                log.info("outbox_published eventId={} type={} queue={}",
                        event.getEventId(), event.getEventType(), queueName);
            } catch (RuntimeException e) {
                int attempts = event.getAttempts() + 1;
                long backoff = Math.min(MAX_BACKOFF_MS, 500L * (1L << Math.min(attempts, 6)));
                store.markFailed(event.getId(), e.getMessage(), attempts,
                        Instant.now(clock).plusMillis(backoff));
                metrics.retry();
                log.warn("outbox_send_failed eventId={} attempts={} retryInMs={} error={}",
                        event.getEventId(), attempts, backoff, e.getMessage());
            }
        }
    }
}
