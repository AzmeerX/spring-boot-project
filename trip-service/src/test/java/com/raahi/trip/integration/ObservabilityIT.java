package com.raahi.trip.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.raahi.trip.messaging.MessagingConfig;
import com.raahi.trip.messaging.MessagingProperties;
import com.raahi.trip.metrics.QueueDepthMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.metrics.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Observability contracts against the real application context: PostgreSQL,
 * a real signed outbox, ElasticMQ for queue depth, and the actual Actuator
 * endpoints.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.publisher-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.publisher-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.observability.queue-depth-initial-delay-ms=3600000",
        // Details are needed to prove the groups contain the right components.
        "management.endpoint.health.show-details=always"})
@AutoConfigureMetrics
class ObservabilityIT {

    private static final UUID RIDER_ID = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SqsClient sqs;

    @Autowired
    private MessagingProperties messagingProperties;

    @Autowired
    private QueueDepthMetrics queueDepth;

    @Autowired
    private MeterRegistry registry;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.update("DELETE FROM idempotency_keys");
        jdbcTemplate.update("DELETE FROM trip_outbox");
        jdbcTemplate.update("DELETE FROM trip_inbox");
        jdbcTemplate.update("DELETE FROM trips");
    }

    private ResponseEntity<JsonNode> createTrip(String correlationHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (correlationHeader != null) {
            headers.set("X-Correlation-ID", correlationHeader);
        }
        String body = "{\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":25.080000,\"pickupLongitude\":55.140000,"
                + "\"dropoffLatitude\":25.253174,\"dropoffLongitude\":55.365673}";
        return rest.exchange("/api/v1/trips", HttpMethod.POST,
                new HttpEntity<>(body, headers), JsonNode.class);
    }

    private JsonNode latestOutboxEnvelope() throws Exception {
        String raw = jdbcTemplate.queryForObject(
                "SELECT envelope FROM trip_outbox ORDER BY created_at DESC LIMIT 1", String.class);
        return mapper.readTree(raw);
    }

    @Test
    @DisplayName("the request's correlation id is written into TripRequested, not the trip id")
    void correlationIsPropagatedIntoTheEvent() throws Exception {
        ResponseEntity<JsonNode> response = createTrip("corr-trip-9f2a-0001");

        assertThat(response.getStatusCodeValue()).isEqualTo(201);
        assertThat(response.getHeaders().getFirst("X-Correlation-ID")).isEqualTo("corr-trip-9f2a-0001");

        JsonNode envelope = latestOutboxEnvelope();
        assertThat(envelope.path("eventType").asText()).isEqualTo("TripRequested");
        assertThat(envelope.path("correlationId").asText()).isEqualTo("corr-trip-9f2a-0001");
        assertThat(envelope.path("aggregateId").asText()).isNotEqualTo("corr-trip-9f2a-0001");
    }

    @Test
    @DisplayName("a generated id is echoed and is the one carried by the event")
    void generatedCorrelationIsCarried() throws Exception {
        ResponseEntity<JsonNode> response = createTrip(null);

        String generated = response.getHeaders().getFirst("X-Correlation-ID");
        assertThat(UUID.fromString(generated)).isNotNull();
        assertThat(latestOutboxEnvelope().path("correlationId").asText()).isEqualTo(generated);
    }

    @Test
    @DisplayName("an unsafe inbound id is replaced, never logged or propagated")
    void invalidCorrelationIsReplaced() throws Exception {
        ResponseEntity<JsonNode> response = createTrip("bad id;\nforged=1");

        String issued = response.getHeaders().getFirst("X-Correlation-ID");
        assertThat(issued).isNotEqualTo("bad id;\nforged=1");
        assertThat(latestOutboxEnvelope().path("correlationId").asText()).isEqualTo(issued);
    }

    @Test
    @DisplayName("cancellation carries the cancelling request's correlation id")
    void cancellationCarriesCorrelation() throws Exception {
        ResponseEntity<JsonNode> created = createTrip("corr-before-cancel");
        String tripId = created.getBody().path("id").asText();

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Correlation-ID", "corr-cancel-0002");
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<JsonNode> cancelled = rest.exchange("/api/v1/trips/" + tripId + "/cancel",
                HttpMethod.POST, new HttpEntity<>("{\"reason\":\"changed plans\"}", headers), JsonNode.class);

        assertThat(cancelled.getStatusCodeValue()).isEqualTo(200);
        jdbcTemplate.update("DELETE FROM trip_outbox WHERE event_type = 'TripRequested'");
        JsonNode envelope = latestOutboxEnvelope();
        assertThat(envelope.path("eventType").asText()).isEqualTo("TripCancelled");
        assertThat(envelope.path("correlationId").asText()).isEqualTo("corr-cancel-0002");
    }

    @Test
    @DisplayName("Prometheus exposes the custom meters and the management surface needs the token")
    void prometheusEndpointExposesMetrics() {
        createTrip("corr-metrics-0003");

        ResponseEntity<String> anonymous = rest.getForEntity("/actuator/prometheus", String.class);
        assertThat(anonymous.getStatusCodeValue()).isEqualTo(401);

        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer raahi-local-management-token");
        ResponseEntity<String> scraped = rest.exchange("/actuator/prometheus", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertThat(scraped.getStatusCodeValue())
                .as("prometheus response: %s", scraped.getBody())
                .isEqualTo(200);
        String body = scraped.getBody();
        assertThat(body).contains("raahi_trip_created_total");
        assertThat(body).contains("raahi_outbox_pending");
        assertThat(body).contains("raahi_queue_depth");
        assertThat(body).contains("http_server_requests_seconds_count");
    }

    @Test
    @DisplayName("liveness contains only the process; readiness contains db and messaging")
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
        // A broker that has not been probed yet must not fail readiness.
        assertThat(readiness.path("components").path("messaging").path("status").asText()).isEqualTo("UP");
    }

    @Test
    @DisplayName("the queue-depth gauge reflects what is actually in the dead-letter queue")
    void dlqGaugeReflectsQueueState() throws Exception {
        String dlq = messagingProperties.getTripQueue() + "-dlq";
        String url = MessagingConfig.queueUrl(messagingProperties.getSqsEndpoint(), dlq);
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(url).messageBody("{\"poison\":true}").build());

        try {
            queueDepth.refresh();
            double gauge = registry.get("raahi.queue.depth").tag("queue", dlq).gauge().value();
            assertThat(gauge).isEqualTo(1.0d);
        } finally {
            for (Message message : sqs.receiveMessage(ReceiveMessageRequest.builder()
                    .queueUrl(url).maxNumberOfMessages(10).waitTimeSeconds(1).build()).messages()) {
                sqs.deleteMessage(DeleteMessageRequest.builder()
                        .queueUrl(url).receiptHandle(message.receiptHandle()).build());
            }
            queueDepth.refresh();
        }
    }
}
