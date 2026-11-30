package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Payment creation and the authorization/capture/void lifecycle over HTTP. */
class PaymentLifecycleIT extends AbstractPaymentIT {

    @Test
    @DisplayName("create a payment: 201, Location header, CREATED, no money moved")
    void createPaymentReturns201AndLocation() {
        UUID tripId = UUID.randomUUID();
        ResponseEntity<JsonNode> response = post("/api/v1/payments", "key-create-1", createBody(tripId));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getHeaders().getLocation()).isNotNull();
        JsonNode body = response.getBody();
        UUID paymentId = UUID.fromString(body.get("id").asText());

        assertThat(response.getHeaders().getLocation().getPath())
                .isEqualTo("/api/v1/payments/" + paymentId);
        assertThat(body.get("status").asText()).isEqualTo("CREATED");
        assertThat(body.get("amount").decimalValue()).isEqualByComparingTo("1000.00");
        assertThat(body.get("capturedAmount").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(body.get("refundedAmount").decimalValue()).isEqualByComparingTo("0.00");
        assertThat(body.get("tripId").asText()).isEqualTo(tripId.toString());
        assertThat(body.get("allowedNextStatuses").toString()).contains("AUTHORIZED");
    }

    @Test
    @DisplayName("authorize then capture moves CREATED -> AUTHORIZED -> CAPTURED and posts one journal")
    void authorizeThenCapture() {
        UUID paymentId = createPayment();

        ResponseEntity<JsonNode> authorized = authorize(paymentId, "tok_ok", "key-auth-1");
        assertThat(authorized.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(authorized.getBody().get("status").asText()).isEqualTo("AUTHORIZED");

        ResponseEntity<JsonNode> captured =
                post("/api/v1/payments/" + paymentId + "/capture", "key-cap-1", null);
        assertThat(captured.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(captured.getBody().get("status").asText()).isEqualTo("CAPTURED");
        assertThat(captured.getBody().get("capturedAmount").decimalValue())
                .isEqualByComparingTo("1000.00");

        JsonNode fetched = get("/api/v1/payments/" + paymentId).getBody();
        assertThat(fetched.get("status").asText()).isEqualTo("CAPTURED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? AND operation = 'CAPTURE'",
                Integer.class, paymentId)).isEqualTo(1);
    }

    @Test
    @DisplayName("a declined authorization is 402 and leaves the payment FAILED")
    void declinedAuthorization() {
        UUID paymentId = createPayment();
        ResponseEntity<JsonNode> response = authorize(paymentId, "tok_declined", "key-auth-declined");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(response.getBody().get("code").asText()).isEqualTo("PAYMENT_DECLINED");

        JsonNode payment = get("/api/v1/payments/" + paymentId).getBody();
        assertThat(payment.get("status").asText()).isEqualTo("FAILED");
        assertThat(payment.get("allowedNextStatuses")).isEmpty();
    }

    @Test
    @DisplayName("a payment cannot be captured twice: second capture is 409 and posts nothing")
    void doubleCaptureIsRejected() {
        UUID paymentId = capturedPayment();

        ResponseEntity<JsonNode> second =
                post("/api/v1/payments/" + paymentId + "/capture", "key-cap-2", null);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code").asText()).isEqualTo("INVALID_PAYMENT_STATE");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? AND operation = 'CAPTURE'",
                Integer.class, paymentId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id "
                        + "WHERE j.payment_id = ?", Integer.class, paymentId)).isEqualTo(3);
    }

    @Test
    @DisplayName("void releases the authorization; capture after void is 409")
    void voidPreventsCapture() {
        UUID paymentId = authorizedPayment("tok_ok");

        ResponseEntity<JsonNode> voided =
                post("/api/v1/payments/" + paymentId + "/void", "key-void-1", null);
        assertThat(voided.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(voided.getBody().get("status").asText()).isEqualTo("VOIDED");

        ResponseEntity<JsonNode> capture =
                post("/api/v1/payments/" + paymentId + "/capture", "key-void-cap", null);
        assertThat(capture.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("ledger_journals", paymentId)).isZero();
    }

    @Test
    @DisplayName("one payment per trip is enforced by the database")
    void duplicatePaymentForSameTrip() {
        UUID tripId = UUID.randomUUID();
        ResponseEntity<JsonNode> first = post("/api/v1/payments", "key-trip-1", createBody(tripId));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<JsonNode> second = post("/api/v1/payments", "key-trip-2", createBody(tripId));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code").asText()).isEqualTo("DUPLICATE_PAYMENT_FOR_TRIP");

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE trip_id = ?", Integer.class, tripId)).isEqualTo(1);
    }

    @Test
    @DisplayName("same key + same payload replays the original response byte for byte")
    void idempotentReplay() {
        UUID tripId = UUID.randomUUID();
        String body = createBody(tripId);

        ResponseEntity<JsonNode> first = post("/api/v1/payments", "key-replay-1", body);
        ResponseEntity<JsonNode> second = post("/api/v1/payments", "key-replay-1", body);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(second.getBody().toString()).isEqualTo(first.getBody().toString());
        assertThat(second.getHeaders().getLocation()).isNotNull();

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE trip_id = ?", Integer.class, tripId)).isEqualTo(1);
    }

    @Test
    @DisplayName("same key + different payload is 409 IDEMPOTENCY_KEY_CONFLICT")
    void idempotencyPayloadMismatch() {
        UUID tripId = UUID.randomUUID();
        post("/api/v1/payments", "key-mismatch", createBody(tripId, "100.00", "AED"));

        ResponseEntity<JsonNode> second = post("/api/v1/payments", "key-mismatch",
                createBody(UUID.randomUUID(), "200.00", "AED"));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
    }

    @Test
    @DisplayName("a mutating request without Idempotency-Key is 400")
    void missingIdempotencyKey() {
        ResponseEntity<JsonNode> response =
                post("/api/v1/payments", null, createBody(UUID.randomUUID()));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("MISSING_IDEMPOTENCY_KEY");
    }

    @Test
    @DisplayName("unknown payment is 404")
    void unknownPayment() {
        ResponseEntity<JsonNode> response = get("/api/v1/payments/" + UUID.randomUUID());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("code").asText()).isEqualTo("PAYMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("a provider timeout is 502 and changes nothing; the retry recovers")
    void timeoutIsRetryable() {
        UUID paymentId = createPayment();

        ResponseEntity<JsonNode> timedOut = authorize(paymentId, "tok_timeout", "key-timeout-1");
        assertThat(timedOut.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(timedOut.getBody().get("code").asText()).isEqualTo("PAYMENT_GATEWAY_UNAVAILABLE");
        assertThat(get("/api/v1/payments/" + paymentId).getBody().get("status").asText())
                .isEqualTo("CREATED");

        // The provider had already processed the request; the retry finds it.
        ResponseEntity<JsonNode> recovered =
                authorize(paymentId, "tok_timeout_then_ok", "key-timeout-2");
        assertThat(recovered.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(recovered.getBody().get("status").asText()).isEqualTo("AUTHORIZED");
    }

    @Test
    @DisplayName("a failed capture is 402 and leaves the payment FAILED")
    void captureFailure() {
        UUID paymentId = authorizedPayment("tok_capture_fails");

        ResponseEntity<JsonNode> response =
                post("/api/v1/payments/" + paymentId + "/capture", "key-cap-fail", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
        assertThat(response.getBody().get("code").asText()).isEqualTo("CAPTURE_FAILED");
        assertThat(get("/api/v1/payments/" + paymentId).getBody().get("status").asText())
                .isEqualTo("FAILED");
    }

    @Test
    @DisplayName("validation rejects a non-positive amount and an invalid currency")
    void validation() {
        ResponseEntity<JsonNode> zero = post("/api/v1/payments", "key-zero",
                createBody(UUID.randomUUID(), "0.00", "AED"));
        assertThat(zero.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(zero.getBody().get("code").asText()).isEqualTo("VALIDATION_FAILED");

        ResponseEntity<JsonNode> badCurrency = post("/api/v1/payments", "key-currency",
                createBody(UUID.randomUUID(), "10.00", "aed"));
        assertThat(badCurrency.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
