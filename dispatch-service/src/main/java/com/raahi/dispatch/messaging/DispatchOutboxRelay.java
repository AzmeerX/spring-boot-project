package com.raahi.dispatch.messaging;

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
 * Publishes Dispatch outbox rows to {@code raahi-trip-events}.
 *
 * <p>Rows are claimed with a lease, sent, and only then marked published. The
 * crash window between send and mark is covered by re-sending the stored
 * envelope: same event id, so the Trip inbox turns the duplicate into a no-op.</p>
 */
@Component
public class DispatchOutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(DispatchOutboxRelay.class);
    private static final long MAX_BACKOFF_SECONDS = 30L;

    private final DispatchOutboxStore store;
    private final SqsClient sqs;
    private final MessagingProperties properties;
    private final DispatchMessagingMetrics metrics;
    private final Clock clock;

    public DispatchOutboxRelay(DispatchOutboxStore store,
                               SqsClient sqs,
                               MessagingProperties properties,
                               DispatchMessagingMetrics metrics,
                               Clock clock) {
        this.store = store;
        this.sqs = sqs;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${raahi.messaging.relay-delay-ms:500}",
            initialDelayString = "${raahi.messaging.relay-initial-delay-ms:0}")
    public void relay() {
        if (!properties.isEnabled()) {
            return;
        }
        String queueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getTripQueue());
        List<DispatchOutboxStore.OutboxRecord> pending;
        try {
            pending = store.pending(properties.getRelayBatchSize(), Instant.now(clock));
        } catch (RuntimeException e) {
            log.warn("dispatch_outbox_scan_failed error={}", e.getMessage());
            return;
        }

        for (DispatchOutboxStore.OutboxRecord record : pending) {
            Instant now = Instant.now(clock);
            Instant leaseUntil = now.plusSeconds(properties.getRelayLeaseSeconds());
            if (!store.claim(record.getEventId(), record.getNextAttemptAt(), leaseUntil)) {
                continue;
            }
            try {
                sqs.sendMessage(SendMessageRequest.builder()
                        .queueUrl(queueUrl)
                        .messageBody(record.getEnvelope())
                        .build());
                store.markPublished(record.getEventId(), Instant.now(clock));
                metrics.published();
                log.info("dispatch_event_published eventId={} type={} queue={}",
                        record.getEventId(), record.getEventType(), properties.getTripQueue());
            } catch (RuntimeException e) {
                int attempts = record.getAttempts() + 1;
                long backoff = Math.min(MAX_BACKOFF_SECONDS, 1L << Math.min(attempts, 5));
                store.release(record.getEventId(), attempts,
                        Instant.now(clock).plusSeconds(backoff), e.getMessage());
                metrics.retry();
                log.warn("dispatch_event_publish_failed eventId={} attempts={} retryInSeconds={} error={}",
                        record.getEventId(), attempts, backoff, e.getMessage());
            }
        }
    }
}
