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

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves that a lost update is detected by {@code @Version} and reported as
 * HTTP 409 {@code CONCURRENT_MODIFICATION} instead of being silently dropped or
 * surfacing as a 500.
 *
 * <p>The first test is made deterministic rather than racy: a separate
 * connection takes a row lock on the trip and holds it, the HTTP request is
 * allowed to read the old version and then block on the update, and the test
 * waits until PostgreSQL reports that waiter before releasing the lock. There is
 * no sleep and no assumption about thread speed.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.publisher-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.publisher-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000"})
class TripConcurrencyIT {

    private static final UUID RIDER_ID = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
    private static final Duration LOCK_WAIT_TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private TripRepository tripRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.update("DELETE FROM idempotency_keys");
        tripRepository.deleteAll();
    }

    private UUID createTrip() {
        String json = "{"
                + "\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":25.080000,"
                + "\"pickupLongitude\":55.140000,"
                + "\"dropoffLatitude\":25.253174,"
                + "\"dropoffLongitude\":55.365673"
                + "}";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1/trips", HttpMethod.POST,
                new HttpEntity<>(json, headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(response.getBody().get("id").asText());
    }

    private ResponseEntity<JsonNode> cancelTrip(UUID tripId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange("/api/v1/trips/" + tripId + "/cancel", HttpMethod.POST,
                new HttpEntity<>(null, headers), JsonNode.class);
    }

    /**
     * Blocks until some transaction in this database is waiting for a lock.
     * At that point the HTTP request has already read the row and is blocked on
     * the UPDATE, so committing the blocker guarantees a version mismatch.
     */
    private void awaitBlockedWriter() throws InterruptedException {
        Instant deadline = Instant.now().plus(LOCK_WAIT_TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            Integer waiting = jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM pg_locks l "
                            + "JOIN pg_stat_activity a ON a.pid = l.pid "
                            + "WHERE NOT l.granted AND a.datname = current_database()",
                    Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("the competing request never blocked on the row lock");
    }

    @Test
    @DisplayName("a stale write is rejected with 409 CONCURRENT_MODIFICATION and loses nothing")
    void staleWriteIsReportedAsConflict() throws Exception {
        UUID tripId = createTrip();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (Statement statement = blocker.createStatement()) {
                // Someone else gets there first: the row's version moves to 1
                // while the HTTP request will have read version 0.
                statement.executeUpdate("UPDATE trips SET version = version + 1 WHERE id = '" + tripId + "'");
            }

            Future<ResponseEntity<JsonNode>> pending = executor.submit((Callable<ResponseEntity<JsonNode>>)
                    () -> cancelTrip(tripId));

            awaitBlockedWriter();
            blocker.commit();

            ResponseEntity<JsonNode> response = pending.get(30, TimeUnit.SECONDS);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(response.getBody().get("code").asText()).isEqualTo("CONCURRENT_MODIFICATION");
            assertThat(response.getBody().get("status").asInt()).isEqualTo(409);
            assertThat(response.getBody().get("error").asText()).isEqualTo("Conflict");
            assertThat(response.getBody().get("path").asText())
                    .isEqualTo("/api/v1/trips/" + tripId + "/cancel");
        } finally {
            executor.shutdownNow();
        }

        // The losing write changed nothing: no half-cancelled trip.
        Trip stored = tripRepository.findById(tripId).orElseThrow(IllegalStateException::new);
        assertThat(stored.getStatus()).isEqualTo(TripStatus.REQUESTED);
        assertThat(stored.getCancelledAt()).isNull();
        assertThat(stored.getCancellationReason()).isNull();
        assertThat(stored.getVersion()).isEqualTo(1L);
    }

    @Test
    @DisplayName("two simultaneous cancels: exactly one wins, the other gets 409")
    void simultaneousCancelsCannotBothWin() throws Exception {
        UUID tripId = createTrip();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<ResponseEntity<JsonNode>> cancelWhenReleased = () -> {
                if (!start.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("start gate never opened");
                }
                return cancelTrip(tripId);
            };
            Future<ResponseEntity<JsonNode>> first = pool.submit(cancelWhenReleased);
            Future<ResponseEntity<JsonNode>> second = pool.submit(cancelWhenReleased);
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            statuses.add(first.get(30, TimeUnit.SECONDS).getStatusCodeValue());
            statuses.add(second.get(30, TimeUnit.SECONDS).getStatusCodeValue());

            assertThat(statuses).as("exactly one cancellation may succeed")
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }

        // One successful transition, so the version moved exactly once.
        Trip stored = tripRepository.findById(tripId).orElseThrow(IllegalStateException::new);
        assertThat(stored.getStatus()).isEqualTo(TripStatus.CANCELLED);
        assertThat(stored.getVersion()).isEqualTo(1L);
    }
}
