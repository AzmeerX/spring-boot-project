package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * Real HTTP + real PostgreSQL 16 (the payment schema, in the test database).
 *
 * <p>Tables are truncated between tests — TRUNCATE, not DELETE, because the
 * ledger immutability trigger forbids deletes by design. Seeded accounts are
 * kept with RESTART IDENTITY not needed (UUID keys).</p>
 */
// The /ops surface is authenticated and the filter fails closed, so every suite
// that boots the application needs a secret — provided once here for all of them.
@TestPropertySource(properties = {
        "raahi.internal-auth.secret=payment-integration-test-signing-secret-01",
        "raahi.ops.reconcile-initial-delay-ms=3600000"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Payment suites that are not about messaging: keep the consumer quiet so a
        // cached context cannot consume the queue a capture test is about to assert.
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000"})
abstract class AbstractPaymentIT {

    @Autowired
    protected TestRestTemplate rest;

    @Autowired
    protected JdbcTemplate jdbc;

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("TRUNCATE TABLE ledger_entries, ledger_journals, refunds, "
                + "payment_operations, payment_event_inbox, payment_trip_cancellations, "
                + "payments CASCADE");
    }

    protected ResponseEntity<JsonNode> post(String path, String idempotencyKey, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    protected ResponseEntity<JsonNode> get(String path) {
        return rest.getForEntity(path, JsonNode.class);
    }

    protected String createBody(UUID tripId, String amount, String currency) {
        return "{"
                + "\"tripId\":\"" + tripId + "\","
                + "\"riderId\":\"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11\","
                + "\"driverId\":\"9a7b6c5d-4e3f-4210-8a9b-0c1d2e3f4a5b\","
                + "\"amount\":" + amount + ","
                + "\"currency\":\"" + currency + "\""
                + "}";
    }

    protected String createBody(UUID tripId) {
        return createBody(tripId, "1000.00", "AED");
    }

    protected UUID createPayment(String idempotencyKey, String amount) {
        UUID tripId = UUID.randomUUID();
        ResponseEntity<JsonNode> response = post("/api/v1/payments", idempotencyKey,
                createBody(tripId, amount, "AED"));
        if (response.getStatusCodeValue() != 201) {
            throw new AssertionError("Expected 201 from create but got "
                    + response.getStatusCodeValue() + ": " + response.getBody());
        }
        return UUID.fromString(response.getBody().get("id").asText());
    }

    protected UUID createPayment() {
        return createPayment(UUID.randomUUID().toString(), "1000.00");
    }

    protected ResponseEntity<JsonNode> authorize(UUID paymentId, String token, String key) {
        return post("/api/v1/payments/" + paymentId + "/authorize", key,
                "{\"paymentMethodToken\":\"" + token + "\"}");
    }

    protected UUID authorizedPayment(String token) {
        UUID paymentId = createPayment();
        ResponseEntity<JsonNode> response = authorize(paymentId, token, UUID.randomUUID().toString());
        if (response.getStatusCodeValue() != 200) {
            throw new AssertionError("Expected 200 from authorize but got "
                    + response.getStatusCodeValue() + ": " + response.getBody());
        }
        return paymentId;
    }

    protected UUID capturedPayment() {
        UUID paymentId = authorizedPayment("tok_ok");
        ResponseEntity<JsonNode> response =
                post("/api/v1/payments/" + paymentId + "/capture", UUID.randomUUID().toString(), null);
        if (response.getStatusCodeValue() != 200) {
            throw new AssertionError("Expected 200 from capture but got "
                    + response.getStatusCodeValue() + ": " + response.getBody());
        }
        return paymentId;
    }

    protected ResponseEntity<JsonNode> refund(UUID paymentId, String amount, String reason, String key) {
        return post("/api/v1/payments/" + paymentId + "/refund", key,
                "{\"amount\":" + amount + ",\"reason\":\"" + reason + "\"}");
    }

    protected int count(String table, UUID paymentId) {
        Integer value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE payment_id = ?", Integer.class, paymentId);
        return value == null ? 0 : value;
    }
}
