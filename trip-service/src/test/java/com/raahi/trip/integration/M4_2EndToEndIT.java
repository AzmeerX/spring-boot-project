package com.raahi.trip.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The complete M4.2 ride, through the deployed stack only:
 *
 * <p>register driver → create trip → DRIVER_ASSIGNED → accept → IN_PROGRESS →
 * create + authorize payment → complete assignment → trip COMPLETED → payment
 * CAPTURED → exactly one balanced capture journal.</p>
 *
 * <p>It starts no Spring context of its own, never calls the dispatch internal
 * API to assign, and never calls the payment capture endpoint: the capture must
 * happen because the Trip Service emitted TripCompleted and the Payment Service
 * consumed it. Polling has an explicit deadline; nothing asserts on a sleep.</p>
 */
@EnabledIfEnvironmentVariable(named = "M4_E2E_TRIP_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "M4_E2E_PAYMENT_URL", matches = ".+")
class M4_2EndToEndIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final long POLL_INTERVAL_MS = 250L;
    private static final String RIDER = "3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11";

    // Internal calls must be signed; public calls carry headers the server
    // ignores, so one template is enough.
    private final TestRestTemplate rest = InternalSigning.signedRestTemplate();
    private final String tripUrl = env("M4_E2E_TRIP_URL", "http://localhost:8080");
    private final String dispatchUrl = env("M4_E2E_DISPATCH_URL", "http://localhost:8081");
    private final String paymentUrl = env("M4_E2E_PAYMENT_URL", "http://localhost:8082");

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private ResponseEntity<JsonNode> exchange(HttpMethod method, String url, String body,
                                              String idempotencyKey) {
        HttpHeaders headers = new HttpHeaders();
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return rest.exchange(url, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> post(String url, String body) {
        return exchange(HttpMethod.POST, url, body, null);
    }

    private ResponseEntity<JsonNode> postIdempotent(String url, String body, String key) {
        return exchange(HttpMethod.POST, url, body, key);
    }

    private JsonNode await(String description, java.util.function.Supplier<JsonNode> read,
                           java.util.function.Predicate<JsonNode> done) throws Exception {
        Instant deadline = Instant.now().plus(TIMEOUT);
        JsonNode last = null;
        while (Instant.now().isBefore(deadline)) {
            last = read.get();
            if (last != null && done.test(last)) {
                return last;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        throw new AssertionError(description + " did not happen within " + TIMEOUT + "; last=" + last);
    }

    @Test
    @DisplayName("M: a completed ride is captured automatically, once, and booked in one balanced journal")
    void fullRideToCapturedPayment() throws Exception {
        // --- driver available -------------------------------------------------
        String plate = "M42-" + UUID.randomUUID().toString().substring(0, 6);
        ResponseEntity<JsonNode> driver = post(dispatchUrl + "/api/v1/drivers", "{"
                + "\"name\":\"M4.2 Driver\","
                + "\"vehicle\":{\"type\":\"SEDAN\",\"model\":\"Toyota Camry\","
                + "\"plateNumber\":\"" + plate + "\",\"color\":\"White\"},"
                + "\"latitude\":25.080000,\"longitude\":55.140000,"
                + "\"status\":\"AVAILABLE\"}");
        assertThat(driver.getStatusCodeValue()).isEqualTo(201);
        String driverId = driver.getBody().get("driverId").asText();

        // --- trip, dispatched through the queue -------------------------------
        ResponseEntity<JsonNode> created = post(tripUrl + "/api/v1/trips", "{"
                + "\"riderId\":\"" + RIDER + "\","
                + "\"pickupLatitude\":25.080000,\"pickupLongitude\":55.140000,"
                + "\"dropoffLatitude\":25.253174,\"dropoffLongitude\":55.365673}");
        assertThat(created.getStatusCodeValue()).isEqualTo(201);
        String tripId = created.getBody().get("id").asText();

        JsonNode assigned = await("trip DRIVER_ASSIGNED",
                () -> exchange(HttpMethod.GET, tripUrl + "/api/v1/trips/" + tripId, null, null).getBody(),
                t -> "DRIVER_ASSIGNED".equals(t.get("status").asText()));
        // The dispatcher picks the nearest free driver; an earlier scenario may have
        // left one closer. The ride's own assignment is what the rest of the flow must
        // follow, so read it from the trip instead of assuming this test's driver won.
        String assignedDriverId = assigned.get("assignedDriverId").asText();
        assertThat(assignedDriverId).isNotBlank();

        // --- payment created and authorized while the ride runs ---------------
        String amount = assigned.get("fare").get("amount").asText();
        String currency = assigned.get("fare").get("currency").asText();
        ResponseEntity<JsonNode> payment = postIdempotent(paymentUrl + "/api/v1/payments",
                "{\"tripId\":\"" + tripId + "\",\"riderId\":\"" + RIDER + "\","
                        + "\"driverId\":\"" + assignedDriverId + "\","
                        + "\"amount\":" + amount + ",\"currency\":\"" + currency + "\"}",
                "m42-create-" + tripId);
        assertThat(payment.getStatusCodeValue()).isEqualTo(201);
        String paymentId = payment.getBody().get("id").asText();

        ResponseEntity<JsonNode> authorized = postIdempotent(
                paymentUrl + "/api/v1/payments/" + paymentId + "/authorize",
                "{\"paymentMethodToken\":\"tok_ok\"}", "m42-auth-" + tripId);
        assertThat(authorized.getStatusCodeValue()).isEqualTo(200);
        assertThat(authorized.getBody().get("status").asText()).isEqualTo("AUTHORIZED");

        // --- accept, then complete: both are Dispatch lifecycle actions --------
        ResponseEntity<JsonNode> accepted = exchange(HttpMethod.POST,
                dispatchUrl + "/internal/v1/dispatch/assignments/" + tripId + "/accept", null, null);
        assertThat(accepted.getStatusCodeValue()).isEqualTo(200);

        JsonNode inProgress = await("trip IN_PROGRESS",
                () -> exchange(HttpMethod.GET, tripUrl + "/api/v1/trips/" + tripId, null, null).getBody(),
                t -> "IN_PROGRESS".equals(t.get("status").asText()));
        assertThat(inProgress.get("status").asText()).isEqualTo("IN_PROGRESS");

        ResponseEntity<JsonNode> completed = exchange(HttpMethod.POST,
                dispatchUrl + "/internal/v1/dispatch/assignments/" + tripId + "/complete", null, null);
        assertThat(completed.getStatusCodeValue()).isEqualTo(200);
        assertThat(completed.getBody().get("status").asText()).isEqualTo("COMPLETED");

        // --- trip completes, then payment captures on its own ------------------
        JsonNode trip = await("trip COMPLETED",
                () -> exchange(HttpMethod.GET, tripUrl + "/api/v1/trips/" + tripId, null, null).getBody(),
                t -> "COMPLETED".equals(t.get("status").asText()));
        assertThat(trip.get("completedAt")).isNotNull();

        JsonNode captured = await("payment CAPTURED",
                () -> exchange(HttpMethod.GET, paymentUrl + "/api/v1/payments/" + paymentId, null, null).getBody(),
                p -> "CAPTURED".equals(p.get("status").asText()));
        assertThat(captured.get("capturedAmount").decimalValue()).isEqualByComparingTo(amount);

        // --- financial evidence: one capture journal, balanced ----------------
        JsonNode ledger = exchange(HttpMethod.GET,
                paymentUrl + "/api/v1/payments/" + paymentId + "/ledger", null, null).getBody();
        assertThat(ledger.get("balanced").asBoolean()).isTrue();
        int captures = 0;
        for (JsonNode journal : ledger.get("journals")) {
            if ("CAPTURE".equals(journal.get("operation").asText())) {
                captures++;
                assertThat(journal.get("totalDebit").decimalValue())
                        .isEqualByComparingTo(journal.get("totalCredit").decimalValue());
            }
        }
        assertThat(captures).as("exactly one CAPTURE journal").isEqualTo(1);
    }
}
