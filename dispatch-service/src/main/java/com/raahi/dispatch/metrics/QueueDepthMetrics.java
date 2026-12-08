package com.raahi.dispatch.metrics;

import com.raahi.dispatch.messaging.MessagingConfig;
import com.raahi.dispatch.messaging.MessagingProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Depth of this service's queue and its dead-letter queue.
 *
 * <p>Prometheus scrapes cannot make an AWS call per scrape: it would turn a
 * monitoring read into blocking network I/O on the scrape thread and make the
 * endpoint's latency depend on the broker. Instead a short scheduled probe
 * refreshes an {@link AtomicLong} and the gauges read that value.</p>
 *
 * <p>The label is the queue name, and only the two queues this service owns are
 * exported, so cardinality is fixed. A failed probe keeps the last known value
 * and marks the broker unreachable — reported through the readiness health
 * indicator rather than by breaking the metrics endpoint.</p>
 */
@Component
public class QueueDepthMetrics {

    private static final Logger log = LoggerFactory.getLogger(QueueDepthMetrics.class);

    private final SqsClient sqs;
    private final MessagingProperties properties;
    private final Map<String, AtomicLong> depths = new LinkedHashMap<>();
    private final AtomicLong lastSuccessfulProbe = new AtomicLong(0L);
    private volatile boolean reachable = true;

    public QueueDepthMetrics(MeterRegistry registry, SqsClient sqs, MessagingProperties properties) {
        this.sqs = sqs;
        this.properties = properties;
        register(registry, properties.getDispatchQueue());
        register(registry, properties.getDispatchQueue() + "-dlq");
    }

    private void register(MeterRegistry registry, String queue) {
        AtomicLong depth = new AtomicLong(0L);
        depths.put(queue, depth);
        Gauge.builder("raahi.queue.depth", depth, AtomicLong::doubleValue)
                .tag("queue", queue)
                .description("Approximate number of visible messages in the queue")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${raahi.observability.queue-depth-refresh-ms:15000}",
            initialDelayString = "${raahi.observability.queue-depth-initial-delay-ms:5000}")
    public void refresh() {
        if (!properties.isEnabled()) {
            return;
        }
        boolean any = false;
        for (Map.Entry<String, AtomicLong> entry : depths.entrySet()) {
            try {
                String value = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                                .queueUrl(MessagingConfig.queueUrl(properties.getSqsEndpoint(), entry.getKey()))
                                .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES)
                                .build())
                        .attributes()
                        .get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES);
                entry.getValue().set(parse(value));
                any = true;
            } catch (RuntimeException e) {
                // Keep the last value: a gauge dropping to zero during an outage
                // would read as "the backlog drained", which is the opposite of true.
                log.debug("queue_depth_probe_failed queue={} error={}", entry.getKey(), e.getMessage());
            }
        }
        if (any) {
            lastSuccessfulProbe.set(System.currentTimeMillis());
            reachable = true;
        } else {
            reachable = false;
        }
    }

    private static long parse(String value) {
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** @return true while the last probe reached the broker */
    public boolean brokerReachable() {
        return reachable;
    }

    public java.time.Instant lastSuccessfulProbe() {
        long epoch = lastSuccessfulProbe.get();
        return epoch == 0L ? null : java.time.Instant.ofEpochMilli(epoch);
    }
}
