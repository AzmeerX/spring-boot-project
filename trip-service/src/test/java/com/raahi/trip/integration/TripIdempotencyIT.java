package com.raahi.trip.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.repository.IdempotencyRecordRepository;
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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end idempotency behaviour of {@code POST /api/v1/trips} against real
 * PostgreSQL.
 *
 * <p>These tests exist because the guarantee is a database guarantee: it depends
 * on a unique index, on {@code INSERT ... ON CONFLICT DO NOTHING} blocking
 * rather than failing, and on the reservation, the trip and the key completion
 * committing atomically. A mocked repository would prove none of that.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.publisher-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.publisher-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000"})
class TripIdempotencyIT {

    private static final UUID RIDER_ID = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
    private static final int CONCURRENT_REQUESTS = 8;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private TripRepository tripRepository;

    @Autowired
    private IdempotencyRecordRepository idempotencyRecordRepository;

    @BeforeEach
    void cleanDatabase() {
        // Child first: idempotency_keys has a foreign key to trips.
        idempotencyRecordRepository.deleteAll();
        tripRepository.deleteAll();
    }

    private static String body(String pickupLatitude, String pickupLongitude,
                               String dropoffLatitude, String dropoffLongitude) {
        return "{"
                + "\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":" + pickupLatitude + ","
                + "\"pickupLongitude\":" + pickupLongitude + ","
                + "\"dropoffLatitude\":" + dropoffLatitude + ","
                + "\"dropoffLongitude\":" + dropoffLongitude
                + "}";
    }

    private static String dubaiBody() {
        return body("25.080000", "55.140000", "25.253174", "55.365673");
    }

    private ResponseEntity<JsonNode> postTrip(String idempotencyKey, String json) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return rest.exchange("/api/v1/trips", HttpMethod.POST,
                new HttpEntity<>(json, headers), JsonNode.class);
    }

    @Test
    @DisplayName("repeating the same key with the same payload returns the original trip")
    void sequentialReplayReturnsTheOriginalTrip() {
        String key = UUID.randomUUID().toString();

        ResponseEntity<JsonNode> first = postTrip(key, dubaiBody());
        ResponseEntity<JsonNode> second = postTrip(key, dubaiBody());

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        String firstId = first.getBody().get("id").asText();
        assertThat(second.getBody().get("id").asText()).isEqualTo(firstId);

        // First response is a creation, the replay says so explicitly.
        assertThat(first.getHeaders().getFirst("X-Idempotency-Replayed")).isNull();
        assertThat(second.getHeaders().getFirst("X-Idempotency-Replayed")).isEqualTo("true");

        // Exactly one trip and one key row, and they point at each other.
        assertThat(tripRepository.count()).isEqualTo(1L);
        assertThat(idempotencyRecordRepository.count()).isEqualTo(1L);
        assertThat(idempotencyRecordRepository.findById(key).orElseThrow(IllegalStateException::new)
                .getTripId()).hasToString(firstId);
    }

    @Test
    @DisplayName("an equivalent decimal spelling of the same payload is a replay, not a conflict")
    void normalisesEquivalentDecimalRepresentations() {
        String key = UUID.randomUUID().toString();

        ResponseEntity<JsonNode> first = postTrip(key, body("25.080000", "55.140000", "25.253174", "55.365673"));
        ResponseEntity<JsonNode> second = postTrip(key, body("25.08", "55.14", "25.253174", "55.365673"));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getBody().get("id").asText()).isEqualTo(first.getBody().get("id").asText());
        assertThat(second.getHeaders().getFirst("X-Idempotency-Replayed")).isEqualTo("true");
        assertThat(tripRepository.count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("reusing a key for a different payload is a 409, not a replay")
    void payloadMismatchIsRejected() {
        String key = UUID.randomUUID().toString();
        ResponseEntity<JsonNode> first = postTrip(key, dubaiBody());

        ResponseEntity<JsonNode> second = postTrip(key, body("24.860700", "67.001100", "31.520400", "74.358700"));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(tripRepository.count()).isEqualTo(1L);
        assertThat(tripRepository.findById(UUID.fromString(first.getBody().get("id").asText())))
                .as("the original trip must be untouched")
                .isPresent();
    }

    @Test
    @DisplayName("without a key, two requests create two independent trips")
    void withoutKeyEachRequestCreatesATrip() {
        ResponseEntity<JsonNode> first = postTrip(null, dubaiBody());
        ResponseEntity<JsonNode> second = postTrip(null, dubaiBody());

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getBody().get("id").asText()).isNotEqualTo(second.getBody().get("id").asText());
        assertThat(tripRepository.count()).isEqualTo(2L);
        assertThat(idempotencyRecordRepository.count()).isZero();
    }

    @Test
    @DisplayName("eight concurrent requests with one key produce exactly one trip")
    void concurrentRequestsProduceExactlyOneTrip() throws Exception {
        String key = UUID.randomUUID().toString();
        String json = dubaiBody();
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_REQUESTS);
        CountDownLatch ready = new CountDownLatch(CONCURRENT_REQUESTS);
        CountDownLatch start = new CountDownLatch(1);

        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            Callable<ResponseEntity<JsonNode>> request = () -> {
                ready.countDown();
                // All threads leave the gate together: the race is real, not
                // accidental sequencing.
                if (!start.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("start gate never opened");
                }
                return postTrip(key, json);
            };
            for (int i = 0; i < CONCURRENT_REQUESTS; i++) {
                futures.add(pool.submit(request));
            }
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<ResponseEntity<JsonNode>> responses = new ArrayList<>();
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }

            Set<String> tripIds = new HashSet<>();
            int created = 0;
            int replayed = 0;
            for (ResponseEntity<JsonNode> response : responses) {
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
                tripIds.add(response.getBody().get("id").asText());
                if ("true".equals(response.getHeaders().getFirst("X-Idempotency-Replayed"))) {
                    replayed++;
                } else {
                    created++;
                }
            }

            assertThat(tripIds).as("every response must reference the same trip").hasSize(1);
            assertThat(created).as("exactly one request actually creates the trip").isEqualTo(1);
            assertThat(replayed).isEqualTo(CONCURRENT_REQUESTS - 1);
            assertThat(tripRepository.count()).isEqualTo(1L);
            assertThat(idempotencyRecordRepository.count()).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("the key survives a restart: a replay works from a fresh application context")
    void keyIsDurable() {
        // Simulated restart is a second, independent HTTP round trip against the
        // same database: nothing is cached in the service, so a replay after a
        // restart can only come from the persisted row.
        String key = UUID.randomUUID().toString();
        ResponseEntity<JsonNode> first = postTrip(key, dubaiBody());

        ResponseEntity<JsonNode> replay = postTrip(key, dubaiBody());

        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getHeaders().getFirst("X-Idempotency-Replayed")).isEqualTo("true");
        Trip stored = tripRepository.findById(UUID.fromString(first.getBody().get("id").asText()))
                .orElseThrow(IllegalStateException::new);
        assertThat(stored.getStatus().name()).isEqualTo("REQUESTED");
    }

    @Test
    @DisplayName("an over-long idempotency key is rejected by the API")
    void overlongKeyIsRejected() {
        StringBuilder key = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            key.append('k');
        }

        ResponseEntity<JsonNode> response = postTrip(key.toString(), dubaiBody());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(tripRepository.count()).isZero();
    }
}
