package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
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
 * Concurrency over real HTTP and real PostgreSQL.
 *
 * <p>Requests are released together from a latch. The assertions are about what
 * the database ended up holding, so no test depends on thread timing: exactly
 * one capture journal, at most one refund, one payment row, and a ledger that
 * still balances.</p>
 */
class PaymentConcurrencyIT extends AbstractPaymentIT {

    private List<ResponseEntity<JsonNode>> together(int count,
                                                    Callable<ResponseEntity<JsonNode>> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start gate never opened");
                    }
                    return task.call();
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<ResponseEntity<JsonNode>> responses = new ArrayList<>();
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    private static String summary(List<ResponseEntity<JsonNode>> responses) {
        StringBuilder text = new StringBuilder("responses: ");
        for (ResponseEntity<JsonNode> response : responses) {
            text.append('[').append(response.getStatusCodeValue()).append("] ")
                    .append(response.getBody()).append("  ");
        }
        return text.toString();
    }

    private long captureJournals(UUID paymentId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? AND operation = 'CAPTURE'",
                Long.class, paymentId);
    }

    @Test
    @DisplayName("duplicate capture with the same idempotency key captures once and both callers get 200")
    void concurrentDuplicateCaptureWithSameKey() throws Exception {
        UUID paymentId = authorizedPayment("tok_ok");

        List<ResponseEntity<JsonNode>> responses = together(2,
                () -> post("/api/v1/payments/" + paymentId + "/capture", "key-concurrent-cap", null));

        assertThat(responses).allSatisfy(response -> {
            assertThat(response.getStatusCodeValue()).isEqualTo(200);
            assertThat(response.getBody().get("status").asText()).isEqualTo("CAPTURED");
        });
        assertThat(captureJournals(paymentId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_operations WHERE idempotency_key = ?",
                Integer.class, "key-concurrent-cap")).isEqualTo(1);
    }

    @Test
    @DisplayName("two different capture keys: exactly one capture wins, the other is 409")
    void concurrentCaptureDifferentKeys() throws Exception {
        UUID paymentId = authorizedPayment("tok_ok");
        java.util.concurrent.atomic.AtomicInteger slot = new java.util.concurrent.atomic.AtomicInteger();

        List<ResponseEntity<JsonNode>> responses = together(2, () -> {
            int index = slot.getAndIncrement();
            return post("/api/v1/payments/" + paymentId + "/capture", "key-concurrent-cap-" + index, null);
        });

        long successes = responses.stream().filter(r -> r.getStatusCodeValue() == 200).count();
        long conflicts = responses.stream().filter(r -> r.getStatusCodeValue() == 409).count();

        assertThat(successes).as(summary(responses)).isEqualTo(1);
        assertThat(conflicts).as(summary(responses)).isEqualTo(1);
        assertThat(captureJournals(paymentId)).isEqualTo(1);
        assertThat(get("/api/v1/payments/" + paymentId).getBody().get("status").asText())
                .isEqualTo("CAPTURED");
    }

    @Test
    @DisplayName("two refunds that would together exceed the captured amount: one succeeds, one is 409")
    void concurrentRefundsCannotExceedCaptured() throws Exception {
        UUID paymentId = capturedPayment();
        java.util.concurrent.atomic.AtomicInteger slot = new java.util.concurrent.atomic.AtomicInteger();

        List<ResponseEntity<JsonNode>> responses = together(2, () -> {
            int index = slot.getAndIncrement();
            return refund(paymentId, "600.00", "concurrent " + index, "key-concurrent-refund-" + index);
        });

        long successes = responses.stream().filter(r -> r.getStatusCodeValue() == 200).count();
        long conflicts = responses.stream().filter(r -> r.getStatusCodeValue() == 409).count();
        assertThat(successes).as(summary(responses)).isEqualTo(1);
        assertThat(conflicts).as(summary(responses)).isEqualTo(1);

        BigDecimal credited = jdbc.queryForObject(
                "SELECT COALESCE(SUM(e.amount), 0) FROM ledger_entries e "
                        + "JOIN ledger_journals j ON j.id = e.journal_id "
                        + "JOIN ledger_accounts a ON a.id = e.account_id "
                        + "WHERE j.payment_id = ? AND a.code = 'PROCESSOR_CLEARING' AND e.entry_type = 'CREDIT'",
                BigDecimal.class, paymentId);
        assertThat(credited).isEqualByComparingTo("600.00");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM refunds WHERE payment_id = ?", Integer.class, paymentId)).isEqualTo(1);

        JsonNode payment = get("/api/v1/payments/" + paymentId).getBody();
        assertThat(payment.get("refundedAmount").decimalValue()).isEqualByComparingTo("600.00");
        assertThat(payment.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
    }

    @Test
    @DisplayName("two identical create requests with one key produce one payment")
    void concurrentDuplicateCreate() throws Exception {
        UUID tripId = UUID.randomUUID();
        String body = createBody(tripId);

        List<ResponseEntity<JsonNode>> responses = together(2,
                () -> post("/api/v1/payments", "key-concurrent-create", body));

        assertThat(responses).allSatisfy(response -> {
            assertThat(response.getStatusCodeValue()).isEqualTo(201);
            assertThat(response.getBody().get("id").asText())
                    .isEqualTo(responses.get(0).getBody().get("id").asText());
        });
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE trip_id = ?", Integer.class, tripId)).isEqualTo(1);
    }

    @Test
    @DisplayName("a duplicate concurrent refund of the whole amount never double-posts")
    void concurrentFullRefund() throws Exception {
        UUID paymentId = capturedPayment();

        List<ResponseEntity<JsonNode>> responses = together(2,
                () -> refund(paymentId, "1000.00", "full", "key-full-concurrent"));

        assertThat(responses).allSatisfy(response ->
                assertThat(response.getStatusCodeValue()).isEqualTo(200));
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? AND operation = 'REFUND'",
                Integer.class, paymentId)).isEqualTo(1);
        assertThat(get("/api/v1/payments/" + paymentId).getBody().get("status").asText())
                .isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("concurrent authorize + void cannot both apply")
    void authorizeRacingVoid() throws Exception {
        UUID paymentId = createPayment();
        java.util.concurrent.atomic.AtomicInteger slot = new java.util.concurrent.atomic.AtomicInteger();

        List<ResponseEntity<JsonNode>> responses = together(2, () -> {
            int index = slot.getAndIncrement();
            return index == 0
                    ? authorize(paymentId, "tok_ok", "key-race-auth")
                    : post("/api/v1/payments/" + paymentId + "/void", "key-race-void", null);
        });

        long voided = responses.stream()
                .filter(r -> r.getStatusCodeValue() == 200)
                .filter(r -> "VOIDED".equals(r.getBody().get("status").asText()))
                .count();
        // Either the void wins (200 VOIDED) or the authorize wins and the void is
        // rejected as an illegal transition (409). Both are consistent outcomes;
        // what must never happen is losing money or an invalid final state.
        JsonNode payment = get("/api/v1/payments/" + paymentId).getBody();
        assertThat(payment.get("status").asText()).isIn("AUTHORIZED", "VOIDED");

        long failures = responses.stream().filter(r -> r.getStatusCodeValue() >= 400).count();
        if (voided == 0) {
            assertThat(failures).isGreaterThanOrEqualTo(1);
        }
        assertThat(count("ledger_journals", paymentId)).isZero();
    }
}
