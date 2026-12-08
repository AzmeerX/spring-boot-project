package com.raahi.dispatch.health;

import com.raahi.dispatch.metrics.QueueDepthMetrics;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Messaging readiness: can this service currently reach the queue broker?
 *
 * <p>Deliberately part of the readiness group only. A broker outage means the
 * service cannot publish or consume, which is exactly what readiness is for, but
 * it is not a reason to kill the process — so liveness never includes this
 * indicator.</p>
 *
 * <p>The answer comes from the last queue-depth probe rather than a fresh network
 * call, so a health check stays fast and cannot itself become the load that keeps
 * a struggling broker down. Before the first probe completes the indicator
 * reports UP with {@code probed=false}: a container should not fail readiness
 * merely because it has been running for four seconds.</p>
 */
@Component("messaging")
public class MessagingHealthIndicator implements HealthIndicator {

    private final QueueDepthMetrics queueDepth;

    public MessagingHealthIndicator(QueueDepthMetrics queueDepth) {
        this.queueDepth = queueDepth;
    }

    @Override
    public Health health() {
        Instant lastProbe = queueDepth.lastSuccessfulProbe();
        if (lastProbe == null) {
            return Health.up().withDetail("probed", false).build();
        }
        if (queueDepth.brokerReachable()) {
            return Health.up()
                    .withDetail("probed", true)
                    .withDetail("lastSuccessfulProbe", lastProbe.toString())
                    .build();
        }
        return Health.down()
                .withDetail("probed", true)
                .withDetail("reason", "queue broker unreachable")
                .withDetail("lastSuccessfulProbe", lastProbe.toString())
                .build();
    }
}
