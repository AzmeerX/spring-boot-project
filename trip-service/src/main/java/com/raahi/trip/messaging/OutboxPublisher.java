package com.raahi.trip.messaging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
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
        int maxBatches = Math.max(1, properties.getPublisherMaxBatchesPerTick());
        int published = 0;
        int batches = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            List<OutboxStore.ClaimedEvent> claimed;
            try {
                claimed = store.claim(properties.getPublisherBatchSize(),
                        properties.getSendLeaseSeconds(), Instant.now(clock));
            } catch (RuntimeException e) {
                log.warn("Outbox claim failed: {}", e.getMessage());
                return;
            }
            if (claimed == null || claimed.isEmpty()) {
                break;
            }
            batches += 1;
            for (OutboxStore.ClaimedEvent event : claimed) {
                // One outbox, three destinations. TripCompleted is the payment trigger;
                // TripCancelled must reach BOTH consumers (Dispatch releases the driver
                // and records a tombstone, Payment voids or refuses), so it is published
                // to both queues with the same eventId — each consumer deduplicates in
                // its own inbox. Anything else is a dispatch command.
                List<String> destinations = destinationsFor(event.getEventType());
                try {
                    for (String destination : destinations) {
                        sqs.sendMessage(SendMessageRequest.builder()
                                .queueUrl(MessagingConfig.queueUrl(properties.getSqsEndpoint(), destination))
                                .messageBody(event.getEnvelope())
                                .build());
                    }
                    store.markPublished(event.getId(), Instant.now(clock));
                    metrics.published();
                    // Per-event detail at DEBUG: at benchmark rates this line is the
                    // dominant logging cost. The batch summary below stays at INFO.
                    log.debug("outbox_published eventId={} type={} queues={}",
                            event.getEventId(), event.getEventType(), destinations);
                } catch (RuntimeException e) {
                    int attempts = event.getAttempts() + 1;
                    long backoff = Math.min(MAX_BACKOFF_MS, 500L * (1L << Math.min(attempts, 6)));
                    store.markFailed(event.getId(), e.getMessage(), attempts,
                            Instant.now(clock).plusMillis(backoff));
                    metrics.retry();
                    metrics.publishFailed();
                    log.warn("outbox_send_failed eventId={} attempts={} retryInMs={} error={}",
                            event.getEventId(), attempts, backoff, e.getMessage());
                }
            }
            published += claimed.size();
            // A short page means the backlog was fully claimed; do not pay for an
            // extra round-trip in the same tick.
            if (claimed.size() < properties.getPublisherBatchSize()) {
                break;
            }
        }
        if (published > 0) {
            log.info("outbox_batch_published count={} batches={}", published, batches);
        }
    }

    /**
     * Queue names for one event type. TripCancelled fans out to two consumers;
     * every other event has exactly one destination.
     */
    List<String> destinationsFor(String eventType) {
        if (EventTypes.TRIP_COMPLETED.equals(eventType)) {
            return Collections.singletonList(properties.getPaymentQueue());
        }
        if (EventTypes.TRIP_CANCELLED.equals(eventType)) {
            return Arrays.asList(properties.getDispatchQueue(), properties.getPaymentQueue());
        }
        return Collections.singletonList(properties.getDispatchQueue());
    }
}
