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
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cancellation across the whole deployed stack: Trip Service (PostgreSQL),
 * Dispatch (DynamoDB Local), Payment (PostgreSQL) and ElasticMQ.
 *
 * <p>Nothing is simulated. The public Trip API starts it, and every assertion
 * reads a different service's own view — the driver from Dispatch, the payment
 * from Payment — so a cancellation that only updated the trip row would fail
 * here. Internal dispatch endpoints are used to <em>read</em> state, never to
 * perform the work that the events are supposed to perform.</p>
 */
@EnabledIfEnvironmentVariable(named = "M4_E2E_TRIP_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "M4_E2E_PAYMENT_URL", matches = ".+")
class M4_3EndToEndIT {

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

    private ResponseEntity<JsonNode> call(HttpMethod method, String url, String body, String key) {
        HttpHeaders headers = new HttpHeaders();
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        return rest.exchange(url, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private JsonNode get(String url) {
        return call(HttpMethod.GET, url, null, null).getBody();
    }

    private JsonNode await(String description, Supplier<Boolean> condition, Supplier<JsonNode> read) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        Boolean last = Boolean.FALSE;
        while (System.nanoTime() < deadline) {
            last = condition.get();
            if (Boolean.TRUE.equals(last)) {
                return read.get();
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("Timed out after " + TIMEOUT.getSeconds() + "s waiting for "
                + description + " (last observed: " + last + ")");
    }

    private String registerDriver(String name, double latitude, double longitude) {
        String plate = "M43-" + UUID.randomUUID().toString().substring(0, 6);
        ResponseEntity<JsonNode> response = call(HttpMethod.POST, dispatchUrl + "/api/v1/drivers",
                "{\"name\":\"" + name + "\",\"latitude\":" + latitude + ",\"longitude\":" + longitude
                        + ",\"status\":\"AVAILABLE\",\"vehicle\":{\"type\":\"SEDAN\","
                        + "\"model\":\"Toyota Camry\",\"plateNumber\":\"" + plate + "\","
                        + "\"color\":\"White\"}}", null);
        assertThat(response.getStatusCodeValue()).isEqualTo(201);
        return response.getBody().get("driverId").asText();
    }

    private String createTrip(double latitude, double longitude) {
        ResponseEntity<JsonNode> response = call(HttpMethod.POST, tripUrl + "/api/v1/trips",
                "{\"riderId\":\"" + RIDER + "\",\"pickupLatitude\":" + latitude
                        + ",\"pickupLongitude\":" + longitude + ",\"dropoffLatitude\":25.253174,"
                        + "\"dropoffLongitude\":55.365673}", UUID.randomUUID().toString());
        assertThat(response.getStatusCodeValue()).isEqualTo(201);
        return response.getBody().get("id").asText();
    }

    private String tripStatus(String tripId) {
        return get(tripUrl + "/api/v1/trips/" + tripId).path("status").asText();
    }

    private String paymentStatus(String paymentId) {
        return get(paymentUrl + "/api/v1/payments/" + paymentId).path("status").asText();
    }

    // ------------------------------------------------------------------ scenario A

    @Test
    @DisplayName("A: cancelling an assigned ride releases the driver, cancels the assignment and voids the payment")
    void assignedRideCancellation() {
        String driverId = registerDriver("e2e-cancel-" + UUID.randomUUID(), 25.08, 55.14);
        String tripId = createTrip(25.08, 55.14);

        JsonNode assigned = await("trip DRIVER_ASSIGNED",
                () -> "DRIVER_ASSIGNED".equals(tripStatus(tripId)),
                () -> get(tripUrl + "/api/v1/trips/" + tripId));

        // The dispatcher picks the nearest free driver, which may not be the one this
        // test just registered if an earlier scenario left a driver nearby. The
        // workflow under test is cancellation, so follow the trip's own assignment.
        String assignedDriverId = assigned.path("assignedDriverId").asText();
        assertThat(assignedDriverId).isNotEmpty();

        // The fare is the trip's own price, not something the test invents: the
        // payment must match what the ride actually costs.
        String amount = assigned.path("fare").path("amount").asText();
        String currency = assigned.path("fare").path("currency").asText();

        ResponseEntity<JsonNode> created = call(HttpMethod.POST, paymentUrl + "/api/v1/payments",
                "{\"tripId\":\"" + tripId + "\",\"riderId\":\"" + RIDER + "\",\"driverId\":\""
                        + assignedDriverId + "\",\"amount\":" + amount + ",\"currency\":\""
                        + currency + "\"}", UUID.randomUUID().toString());
        assertThat(created.getStatusCodeValue()).isEqualTo(201);
        String paymentId = created.getBody().get("id").asText();

        ResponseEntity<JsonNode> authorized = call(HttpMethod.POST,
                paymentUrl + "/api/v1/payments/" + paymentId + "/authorize",
                "{\"paymentMethodToken\":\"tok_ok\"}", UUID.randomUUID().toString());
        assertThat(authorized.getStatusCodeValue()).isEqualTo(200);
        assertThat(authorized.getBody().get("status").asText()).isEqualTo("AUTHORIZED");

        // The rider cancels through the public API — the only action in this test
        // that drives the workflow.
        ResponseEntity<JsonNode> cancelled = call(HttpMethod.POST,
                tripUrl + "/api/v1/trips/" + tripId + "/cancel",
                "{\"reason\":\"Rider no longer needs the ride\"}", null);
        assertThat(cancelled.getStatusCodeValue()).isEqualTo(200);
        assertThat(cancelled.getBody().get("status").asText()).isEqualTo("CANCELLED");

        // Dispatch released the driver: this is the compensation, not the trip row.
        JsonNode driver = await("driver AVAILABLE",
                () -> "AVAILABLE".equals(
                        get(dispatchUrl + "/api/v1/drivers/" + assignedDriverId)
                                .path("status").asText()),
                () -> get(dispatchUrl + "/api/v1/drivers/" + assignedDriverId));
        assertThat(driver.get("status").asText()).isEqualTo("AVAILABLE");

        JsonNode assignment = await("assignment CANCELLED",
                () -> "CANCELLED".equals(get(dispatchUrl
                        + "/internal/v1/dispatch/assignments/" + tripId).path("status").asText()),
                () -> get(dispatchUrl + "/internal/v1/dispatch/assignments/" + tripId));
        assertThat(assignment.get("status").asText()).isEqualTo("CANCELLED");

        // Payment voided the authorization rather than capturing it.
        JsonNode payment = await("payment VOIDED",
                () -> "VOIDED".equals(paymentStatus(paymentId)),
                () -> get(paymentUrl + "/api/v1/payments/" + paymentId));
        assertThat(payment.get("status").asText()).isEqualTo("VOIDED");
        assertThat(payment.path("capturedAmount").asDouble(0.0)).isZero();

        // No capture journal exists: the ledger never saw money move.
        JsonNode ledger = get(paymentUrl + "/api/v1/payments/" + paymentId + "/ledger");
        JsonNode journals = ledger.path("journals");
        for (JsonNode journal : journals) {
            assertThat(journal.path("operation").asText())
                    .as("a voided payment must have no capture journal")
                    .isNotEqualTo("CAPTURE");
        }
    }

    // ------------------------------------------------------------------ scenario B

    @Test
    @DisplayName("B: a trip cancelled before assignment never gains a driver and can never be paid")
    void cancellationBeforeAssignment() {
        String tripId = createTrip(25.40, 55.50);

        // Cancel straight away: this is the "before Dispatch reserves" case. If the
        // reservation wins the race the compensation path handles it instead, so the
        // assertions below hold for either interleaving.
        ResponseEntity<JsonNode> cancelled = call(HttpMethod.POST,
                tripUrl + "/api/v1/trips/" + tripId + "/cancel",
                "{\"reason\":\"Requested by mistake\"}", null);
        assertThat(cancelled.getStatusCodeValue()).isEqualTo(200);
        assertThat(cancelled.getBody().get("status").asText()).isEqualTo("CANCELLED");

        // Give Dispatch every chance to create an assignment. Whether it does or not,
        // the invariant is the same: no ACTIVE assignment may survive, and a driver
        // that was reserved must be back on the road.
        String assignmentUrl = dispatchUrl + "/internal/v1/dispatch/assignments/" + tripId;
        await("no active assignment for the cancelled trip",
                () -> {
                    ResponseEntity<JsonNode> current = call(HttpMethod.GET, assignmentUrl, null, null);
                    return current.getStatusCodeValue() == 404
                            || "CANCELLED".equals(current.getBody().path("status").asText());
                },
                () -> call(HttpMethod.GET, assignmentUrl, null, null).getBody());

        ResponseEntity<JsonNode> assignment = call(HttpMethod.GET, assignmentUrl, null, null);
        if (assignment.getStatusCodeValue() == 404) {
            // The tombstone path: Dispatch never reserved anything for this trip.
            assertThat(assignment.getStatusCodeValue()).isEqualTo(404);
        } else {
            // The compensation path: a reservation existed and was released.
            assertThat(assignment.getBody().path("status").asText()).isEqualTo("CANCELLED");
            String driverId = assignment.getBody().path("driverId").asText();
            JsonNode driver = await("driver AVAILABLE after compensation",
                    () -> "AVAILABLE".equals(get(dispatchUrl + "/api/v1/drivers/" + driverId)
                            .path("status").asText()),
                    () -> get(dispatchUrl + "/api/v1/drivers/" + driverId));
            assertThat(driver.path("status").asText()).isEqualTo("AVAILABLE");
        }

        // No payment may ever move money for this trip. Creation can still win a
        // momentary race (the guard is written when the Payment Service consumes the
        // event, not when the trip row was updated), so the invariant that actually
        // matters is asserted instead of a timing-dependent status code: whatever the
        // create answered, the payment is never authorizable and never captures.
        ResponseEntity<JsonNode> payment = call(HttpMethod.POST, paymentUrl + "/api/v1/payments",
                "{\"tripId\":\"" + tripId + "\",\"riderId\":\"" + RIDER + "\",\"driverId\":\""
                        + UUID.randomUUID() + "\",\"amount\":42.50,\"currency\":\"AED\"}",
                UUID.randomUUID().toString());

        if (payment.getStatusCodeValue() == 409) {
            // The guard had already landed: creation itself is refused.
            assertThat(payment.getBody().path("code").asText()).isEqualTo("TRIP_CANCELLED");
        } else {
            assertThat(payment.getStatusCodeValue()).isEqualTo(201);
            String paymentId = payment.getBody().get("id").asText();

            // The cancellation reached the payment afterwards and failed it.
            JsonNode settled = await("payment for a cancelled trip becomes terminal",
                    () -> {
                        String status = paymentStatus(paymentId);
                        return "FAILED".equals(status) || "VOIDED".equals(status);
                    },
                    () -> get(paymentUrl + "/api/v1/payments/" + paymentId));
            assertThat(settled.path("status").asText()).isIn("FAILED", "VOIDED");

            // And it can never be authorized afterwards.
            ResponseEntity<JsonNode> authorize = call(HttpMethod.POST,
                    paymentUrl + "/api/v1/payments/" + paymentId + "/authorize",
                    "{\"paymentMethodToken\":\"tok_ok\"}", UUID.randomUUID().toString());
            assertThat(authorize.getStatusCodeValue()).isEqualTo(409);
            assertThat(paymentStatus(paymentId)).isIn("FAILED", "VOIDED");
            assertThat(get(paymentUrl + "/api/v1/payments/" + paymentId)
                    .path("capturedAmount").asDouble(0.0)).isZero();
        }
    }
}
