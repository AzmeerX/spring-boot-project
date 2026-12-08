package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.metrics.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/** Actuator surface for Payment: DB + messaging readiness, protected metrics. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.observability.queue-depth-initial-delay-ms=3600000",
        "raahi.observability.payment-backlog-initial-delay-ms=3600000",
        // The context refuses to start with internal auth enabled and no secret.
        "raahi.internal-auth.secret=payment-integration-test-signing-secret-01",
        "management.endpoint.health.show-details=always"})
@AutoConfigureMetrics
class ObservabilityIT {

    @Autowired
    private TestRestTemplate rest;

    @Test
    @DisplayName("readiness covers the payment schema and the queue; liveness covers the process")
    void healthGroupsAreDistinct() {
        JsonNode liveness = rest.getForObject("/actuator/health/liveness", JsonNode.class);
        assertThat(liveness.path("status").asText()).isEqualTo("UP");
        java.util.Set<String> liveComponents = new java.util.HashSet<>();
        liveness.path("components").fieldNames().forEachRemaining(liveComponents::add);
        assertThat(liveComponents).containsExactly("livenessState");

        JsonNode readiness = rest.getForObject("/actuator/health/readiness", JsonNode.class);
        assertThat(readiness.path("status").asText()).isEqualTo("UP");
        assertThat(readiness.path("components").has("db")).isTrue();
        assertThat(readiness.path("components").has("messaging")).isTrue();
    }

    @Test
    @DisplayName("Prometheus needs the management token and exposes payment meters")
    void prometheusEndpointExposesMetrics() {
        assertThat(rest.getForEntity("/actuator/prometheus", String.class).getStatusCodeValue())
                .isEqualTo(401);

        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer raahi-local-management-token");
        ResponseEntity<String> scraped = rest.exchange("/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertThat(scraped.getStatusCodeValue()).isEqualTo(200);
        assertThat(scraped.getBody()).contains("raahi_payment_operations_total");
        assertThat(scraped.getBody()).contains("raahi_payment_reconciliation_backlog");
        assertThat(scraped.getBody()).contains("raahi_payment_conflicts_outstanding");
        assertThat(scraped.getBody()).contains("raahi_payment_consumer_consumed_total");
        assertThat(scraped.getBody()).contains("raahi_queue_depth");
    }
}
