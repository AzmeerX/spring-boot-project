package com.raahi.trip.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.domain.TripStatus;
import com.raahi.trip.repository.TripRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end tests over real HTTP against a real PostgreSQL 16 instance, with
 * Flyway having created the schema exactly as it does in production.
 *
 * <p>Run with {@code mvn verify} (bound to failsafe) inside the compose network:
 * {@code docker compose --profile test run --rm trip-tests}. They are excluded
 * from {@code mvn test} because they need the database.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // This suite is about HTTP + PostgreSQL. Background messaging must stay
        // quiet: a live publisher or consumer in a cached context would write to,
        // and drain, the queues the messaging tests own.
        "raahi.messaging.publisher-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.publisher-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000"})
class TripApiIT {

    private static final UUID RIDER_ID = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private TripRepository tripRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanDatabase() {
        // Child first: idempotency_keys has a foreign key to trips, and another
        // IT may have left rows behind.
        jdbcTemplate.update("DELETE FROM idempotency_keys");
        tripRepository.deleteAll();
    }

    private static String createTripBody(UUID riderId) {
        return "{"
                + "\"riderId\":\"" + riderId + "\","
                + "\"pickupLatitude\":25.080000,"
                + "\"pickupLongitude\":55.140000,"
                + "\"dropoffLatitude\":25.253174,"
                + "\"dropoffLongitude\":55.365673"
                + "}";
    }

    private ResponseEntity<JsonNode> postRaw(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> createTrip() {
        return postRaw("/api/v1/trips", createTripBody(RIDER_ID));
    }

    @Test
    @DisplayName("request -> retrieve -> cancel over real HTTP and PostgreSQL")
    void fullLifecycle() {
        // --- create -------------------------------------------------------
        ResponseEntity<JsonNode> created = createTrip();

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getHeaders().getLocation()).isNotNull();

        JsonNode body = created.getBody();
        assertThat(body).isNotNull();
        UUID tripId = UUID.fromString(body.get("id").asText());
        assertThat(created.getHeaders().getLocation().toString()).endsWith("/api/v1/trips/" + tripId);

        assertThat(body.get("riderId").asText()).isEqualTo(RIDER_ID.toString());
        assertThat(body.get("status").asText()).isEqualTo("REQUESTED");
        assertThat(new BigDecimal(body.get("distanceKm").asText())).isEqualByComparingTo("29.78");
        assertThat(new BigDecimal(body.get("fare").get("amount").asText())).isEqualByComparingTo("35.06");
        assertThat(body.get("fare").get("currency").asText()).isEqualTo("AED");
        assertThat(body.get("cancelledAt")).isNull();

        // persisted, not just echoed back
        assertThat(tripRepository.count()).isEqualTo(1L);
        Optional<Trip> stored = tripRepository.findById(tripId);
        assertThat(stored).isPresent();
        assertThat(stored.get().getStatus()).isEqualTo(TripStatus.REQUESTED);
        assertThat(stored.get().getVersion()).isZero();

        // --- retrieve -----------------------------------------------------
        ResponseEntity<JsonNode> fetched = rest.getForEntity("/api/v1/trips/" + tripId, JsonNode.class);

        assertThat(fetched.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(fetched.getBody().get("id").asText()).isEqualTo(tripId.toString());
        assertThat(new BigDecimal(fetched.getBody().get("fare").get("amount").asText()))
                .isEqualByComparingTo("35.06");

        // --- cancel -------------------------------------------------------
        ResponseEntity<JsonNode> cancelled = postRaw(
                "/api/v1/trips/" + tripId + "/cancel", "{\"reason\":\"Rider changed plans\"}");

        assertThat(cancelled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cancelled.getBody().get("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.getBody().get("cancelledAt")).isNotNull();
        assertThat(cancelled.getBody().get("cancellationReason").asText()).isEqualTo("Rider changed plans");
        assertThat(cancelled.getBody().get("allowedNextStatuses")).isEmpty();

        // cancellation is durable and bumped the optimistic-lock version
        Trip afterCancel = tripRepository.findById(tripId).orElseThrow(IllegalStateException::new);
        assertThat(afterCancel.getStatus()).isEqualTo(TripStatus.CANCELLED);
        assertThat(afterCancel.getCancelledAt()).isNotNull();
        assertThat(afterCancel.getVersion()).isEqualTo(1L);

        // --- second cancel is a conflict, not a second cancellation -------
        ResponseEntity<JsonNode> secondCancel = postRaw(
                "/api/v1/trips/" + tripId + "/cancel", "{\"reason\":\"again\"}");

        assertThat(secondCancel.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(secondCancel.getBody().get("code").asText()).isEqualTo("INVALID_TRIP_STATE");
        assertThat(tripRepository.findById(tripId).orElseThrow(IllegalStateException::new)
                .getCancellationReason()).isEqualTo("Rider changed plans");
    }

    @Test
    @DisplayName("out-of-range coordinates are rejected and nothing is persisted")
    void rejectsInvalidCoordinates() {
        String body = "{"
                + "\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":95.0,"
                + "\"pickupLongitude\":55.14,"
                + "\"dropoffLatitude\":25.25,"
                + "\"dropoffLongitude\":181.0"
                + "}";

        ResponseEntity<JsonNode> response = postRaw("/api/v1/trips", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("VALIDATION_FAILED");

        List<String> fields = new java.util.ArrayList<>();
        response.getBody().get("fieldErrors").forEach(node -> fields.add(node.get("field").asText()));
        assertThat(fields).containsExactlyInAnyOrder("pickupLatitude", "dropoffLongitude");

        assertThat(tripRepository.count()).isZero();
    }

    @Test
    @DisplayName("missing required fields are rejected and nothing is persisted")
    void rejectsMissingFields() {
        ResponseEntity<JsonNode> response = postRaw("/api/v1/trips", "{\"pickupLatitude\":25.08}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(response.getBody().get("fieldErrors")).hasSize(4);
        assertThat(tripRepository.count()).isZero();
    }

    @Test
    @DisplayName("identical pickup and dropoff is a 400, not a zero-kilometre trip")
    void rejectsIdenticalEndpoints() {
        String body = "{"
                + "\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":25.08,"
                + "\"pickupLongitude\":55.14,"
                + "\"dropoffLatitude\":25.08,"
                + "\"dropoffLongitude\":55.14"
                + "}";

        ResponseEntity<JsonNode> response = postRaw("/api/v1/trips", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_TRIP_REQUEST");
        assertThat(tripRepository.count()).isZero();
    }

    @Test
    @DisplayName("unknown trip id returns 404")
    void returns404ForUnknownTrip() {
        ResponseEntity<JsonNode> response =
                rest.getForEntity("/api/v1/trips/" + UUID.randomUUID(), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("code").asText()).isEqualTo("TRIP_NOT_FOUND");
    }

    @Test
    @DisplayName("malformed trip id returns 400, not 500")
    void returns400ForMalformedTripId() {
        ResponseEntity<JsonNode> response = rest.getForEntity("/api/v1/trips/not-a-uuid", JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_PARAMETER");
    }

    @Test
    @DisplayName("cancelling an unknown trip returns 404")
    void cancelReturns404ForUnknownTrip() {
        ResponseEntity<JsonNode> response =
                postRaw("/api/v1/trips/" + UUID.randomUUID() + "/cancel", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("Flyway applied the V1 migration")
    void flywayMigrationIsApplied() {
        Map<String, Object> migration = jdbcTemplate.queryForMap(
                "SELECT version, description, success FROM flyway_schema_history WHERE version = '1'");

        assertThat(migration.get("version")).isEqualTo("1");
        assertThat(migration.get("success")).isEqualTo(Boolean.TRUE);
    }

    @Test
    @DisplayName("timestamps are stored in UTC regardless of the JVM time zone")
    void timestampsAreStoredInUtc() {
        // The test JVM runs with -Duser.timezone=Asia/Karachi (see pom.xml), so a
        // wall-clock write instead of an Instant would land 5 hours in the past.
        createTrip();

        Double secondsFromDatabaseNow = jdbcTemplate.queryForObject(
                "SELECT abs(extract(epoch FROM ((requested_at AT TIME ZONE 'UTC') - now()))) FROM trips",
                Double.class);

        assertThat(secondsFromDatabaseNow)
                .as("requested_at must hold a UTC instant close to the database clock")
                .isLessThan(60.0);
    }

    @Test
    @DisplayName("the database enforces invariant checks even if the application is bypassed")
    void databaseRejectsInvalidStatus() {
        createTrip();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE trips SET status = 'PICKED_UP'"))
                .hasMessageContaining("ck_trips_status");
    }

    @Test
    @DisplayName("API and database agree on utc instants within a request round trip")
    void apiTimestampsAreUtcInstants() {
        ResponseEntity<JsonNode> created = createTrip();
        Instant requestedAt = Instant.parse(created.getBody().get("requestedAt").asText());

        assertThat(Duration.between(requestedAt, Instant.now()).abs())
                .isLessThan(Duration.ofMinutes(2));
    }
}
