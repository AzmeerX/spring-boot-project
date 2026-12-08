package com.raahi.dispatch.integration;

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

/** Actuator surface: readiness components, liveness isolation, protected metrics. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.relay-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.relay-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.observability.queue-depth-initial-delay-ms=3600000",
        "management.endpoint.health.show-details=always"})
@AutoConfigureMetrics
class ObservabilityIT {

    @Autowired
    private TestRestTemplate rest;

    @Test
    @DisplayName("readiness covers DynamoDB and messaging; liveness covers only the process")
    void healthGroupsAreDistinct() {
        JsonNode liveness = rest.getForObject("/actuator/health/liveness", JsonNode.class);
        assertThat(liveness.path("status").asText()).isEqualTo("UP");
        java.util.Set<String> liveComponents = new java.util.HashSet<>();
        liveness.path("components").fieldNames().forEachRemaining(liveComponents::add);
        assertThat(liveComponents).containsExactly("livenessState");

        JsonNode readiness = rest.getForObject("/actuator/health/readiness", JsonNode.class);
        assertThat(readiness.path("status").asText()).isEqualTo("UP");
        assertThat(readiness.path("components").has("dynamodb")).isTrue();
        assertThat(readiness.path("components").has("messaging")).isTrue();
        assertThat(readiness.path("components").path("dynamodb").path("status").asText())
                .isEqualTo("UP");
    }

    @Test
    @DisplayName("Prometheus needs the management token and exposes dispatch meters")
    void prometheusEndpointExposesMetrics() {
        assertThat(rest.getForEntity("/actuator/prometheus", String.class).getStatusCodeValue())
                .isEqualTo(401);

        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer raahi-local-management-token");
        ResponseEntity<String> scraped = rest.exchange("/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertThat(scraped.getStatusCodeValue()).isEqualTo(200);
        assertThat(scraped.getBody()).contains("raahi_dispatch_outbox_pending");
        assertThat(scraped.getBody()).contains("raahi_dispatch_nearby_searches_total");
        assertThat(scraped.getBody()).contains("raahi_dispatch_assignment_successes_total");
        assertThat(scraped.getBody()).contains("raahi_queue_depth");
        assertThat(scraped.getBody()).contains("http_server_requests_seconds_count");
    }
}
