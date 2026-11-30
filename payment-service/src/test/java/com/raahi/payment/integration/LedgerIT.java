package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The accounting ledger, inspected in PostgreSQL itself — not through the API
 * response, which would only prove what the service intended to write.
 */
class LedgerIT extends AbstractPaymentIT {

    private BigDecimal sum(UUID paymentId, String code, String entryType) {
        BigDecimal value = jdbc.queryForObject(
                "SELECT COALESCE(SUM(e.amount), 0) "
                        + "FROM ledger_entries e "
                        + "JOIN ledger_journals j ON j.id = e.journal_id "
                        + "JOIN ledger_accounts a ON a.id = e.account_id "
                        + "WHERE j.payment_id = ? AND a.code = ? AND e.entry_type = ?",
                BigDecimal.class, paymentId, code, entryType);
        return value == null ? BigDecimal.ZERO : value;
    }

    @Test
    @DisplayName("capture posts a balanced journal: 1000 debit, 850 driver credit, 150 revenue credit")
    void capturePostsBalancedJournal() {
        UUID paymentId = capturedPayment();

        assertThat(sum(paymentId, "PROCESSOR_CLEARING", "DEBIT")).isEqualByComparingTo("1000.00");
        assertThat(sum(paymentId, "DRIVER_PAYABLE", "CREDIT")).isEqualByComparingTo("850.00");
        assertThat(sum(paymentId, "PLATFORM_COMMISSION_REVENUE", "CREDIT")).isEqualByComparingTo("150.00");

        List<Map<String, Object>> journals = jdbc.queryForList(
                "SELECT total_debit, total_credit FROM ledger_journals WHERE payment_id = ?", paymentId);
        assertThat(journals).hasSize(1);
        assertThat((BigDecimal) journals.get(0).get("total_debit")).isEqualByComparingTo("1000.00");
        assertThat((BigDecimal) journals.get(0).get("total_credit")).isEqualByComparingTo("1000.00");

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id "
                        + "WHERE j.payment_id = ?", Integer.class, paymentId)).isEqualTo(3);
    }

    @Test
    @DisplayName("partial refund reverses driver and commission proportionally")
    void partialRefundSplitsProportionally() {
        UUID paymentId = capturedPayment();

        ResponseEntity<JsonNode> refund = refund(paymentId, "400.00", "rider complaint", "key-refund-1");
        assertThat(refund.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refund.getBody().get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(refund.getBody().get("driverShare").decimalValue()).isEqualByComparingTo("340.00");
        assertThat(refund.getBody().get("commissionShare").decimalValue()).isEqualByComparingTo("60.00");

        assertThat(sum(paymentId, "PROCESSOR_CLEARING", "CREDIT")).isEqualByComparingTo("400.00");
        assertThat(sum(paymentId, "DRIVER_PAYABLE", "DEBIT")).isEqualByComparingTo("340.00");
        assertThat(sum(paymentId, "PLATFORM_COMMISSION_REVENUE", "DEBIT")).isEqualByComparingTo("60.00");

        JsonNode payment = get("/api/v1/payments/" + paymentId).getBody();
        assertThat(payment.get("status").asText()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(payment.get("refundedAmount").decimalValue()).isEqualByComparingTo("400.00");
        assertThat(payment.get("refundableAmount").decimalValue()).isEqualByComparingTo("600.00");
    }

    @Test
    @DisplayName("cumulative refunds reverse the capture exactly, including rounding")
    void fullRefundReversesExactly() {
        UUID paymentId = capturedPayment();

        assertThat(refund(paymentId, "333.33", "part 1", "key-full-1").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refund(paymentId, "333.33", "part 2", "key-full-2").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<JsonNode> last = refund(paymentId, "333.34", "part 3", "key-full-3");
        assertThat(last.getStatusCode()).isEqualTo(HttpStatus.OK);

        // The capture credited 850.00 driver and 150.00 revenue; the refunds must
        // debit exactly those totals, to the cent, and credit the gross back.
        assertThat(sum(paymentId, "DRIVER_PAYABLE", "DEBIT")).isEqualByComparingTo("850.00");
        assertThat(sum(paymentId, "PLATFORM_COMMISSION_REVENUE", "DEBIT")).isEqualByComparingTo("150.00");
        assertThat(sum(paymentId, "PROCESSOR_CLEARING", "CREDIT")).isEqualByComparingTo("1000.00");

        assertThat(sum(paymentId, "DRIVER_PAYABLE", "CREDIT")
                .subtract(sum(paymentId, "DRIVER_PAYABLE", "DEBIT"))).isEqualByComparingTo("0.00");
        assertThat(sum(paymentId, "PLATFORM_COMMISSION_REVENUE", "CREDIT")
                .subtract(sum(paymentId, "PLATFORM_COMMISSION_REVENUE", "DEBIT"))).isEqualByComparingTo("0.00");
        assertThat(sum(paymentId, "PROCESSOR_CLEARING", "DEBIT")
                .subtract(sum(paymentId, "PROCESSOR_CLEARING", "CREDIT"))).isEqualByComparingTo("0.00");

        JsonNode payment = get("/api/v1/payments/" + paymentId).getBody();
        assertThat(payment.get("status").asText()).isEqualTo("REFUNDED");
        assertThat(payment.get("refundedAmount").decimalValue()).isEqualByComparingTo("1000.00");

        // Every journal in the history balances.
        List<Map<String, Object>> unbalanced = jdbc.queryForList(
                "SELECT j.id FROM ledger_journals j "
                        + "JOIN ledger_entries e ON e.journal_id = j.id "
                        + "WHERE j.payment_id = ? "
                        + "GROUP BY j.id, j.total_debit, j.total_credit "
                        + "HAVING SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE 0 END) "
                        + "     <> SUM(CASE WHEN e.entry_type = 'CREDIT' THEN e.amount ELSE 0 END)",
                paymentId);
        assertThat(unbalanced).isEmpty();
    }

    @Test
    @DisplayName("an over-refund is 409 and writes no ledger rows")
    void overRefundRejected() {
        UUID paymentId = capturedPayment();
        long entriesBefore = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id "
                        + "WHERE j.payment_id = ?", Long.class, paymentId);

        ResponseEntity<JsonNode> response = refund(paymentId, "1000.01", "too much", "key-over-1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asText()).isEqualTo("REFUND_EXCEEDS_CAPTURED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ?", Integer.class, paymentId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_journals j ON j.id = e.journal_id "
                        + "WHERE j.payment_id = ?", Long.class, paymentId)).isEqualTo(entriesBefore);
        assertThat(get("/api/v1/payments/" + paymentId).getBody().get("refundedAmount").decimalValue())
                .isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("a refund before capture is 409 and posts nothing")
    void refundBeforeCaptureRejected() {
        UUID paymentId = authorizedPayment("tok_ok");
        ResponseEntity<JsonNode> response = refund(paymentId, "10.00", "early", "key-early-1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_PAYMENT_STATE");
        assertThat(count("ledger_journals", paymentId)).isZero();
    }

    @Test
    @DisplayName("ledger history is immutable at the database level: UPDATE and DELETE are rejected")
    void ledgerIsImmutableAtDatabaseLevel() {
        UUID paymentId = capturedPayment();
        UUID journalId = jdbc.queryForObject(
                "SELECT id FROM ledger_journals WHERE payment_id = ?", UUID.class, paymentId);
        UUID entryId = jdbc.queryForObject(
                "SELECT e.id FROM ledger_entries e WHERE e.journal_id = ? LIMIT 1", UUID.class, journalId);

        assertThatThrownBy(() -> jdbc.update(
                "UPDATE ledger_entries SET amount = 0.01 WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_entries WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbc.update(
                "UPDATE ledger_journals SET total_debit = 1, total_credit = 1 WHERE id = ?", journalId))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE id = ?", Integer.class, entryId)).isEqualTo(1);
    }

    @Test
    @DisplayName("replaying a refund with the same key posts exactly one journal")
    void refundReplayPostsOnce() {
        UUID paymentId = capturedPayment();

        ResponseEntity<JsonNode> first = refund(paymentId, "100.00", "duplicate test", "key-refund-replay");
        ResponseEntity<JsonNode> second = refund(paymentId, "100.00", "duplicate test", "key-refund-replay");

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getHeaders().getFirst("Idempotency-Replayed")).isEqualTo("true");
        assertThat(second.getBody().get("id").asText()).isEqualTo(first.getBody().get("id").asText());

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? AND operation = 'REFUND'",
                Integer.class, paymentId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM refunds WHERE payment_id = ?", Integer.class, paymentId)).isEqualTo(1);
        assertThat(get("/api/v1/payments/" + paymentId).getBody().get("refundedAmount").decimalValue())
                .isEqualByComparingTo("100.00");
    }

    @Test
    @DisplayName("the ledger endpoint returns every journal with balanced totals")
    void ledgerEndpoint() {
        UUID paymentId = capturedPayment();
        refund(paymentId, "250.00", "partial", "key-ledger-1");

        ResponseEntity<JsonNode> response = get("/api/v1/payments/" + paymentId + "/ledger");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode body = response.getBody();
        assertThat(body.get("balanced").asBoolean()).isTrue();
        assertThat(body.get("totalDebit").decimalValue())
                .isEqualByComparingTo(body.get("totalCredit").decimalValue());
        assertThat(body.get("journals")).hasSize(2);
        assertThat(body.get("journals").get(0).get("operation").asText()).isEqualTo("CAPTURE");
        assertThat(body.get("journals").get(1).get("operation").asText()).isEqualTo("REFUND");
        assertThat(body.get("journals").get(1).get("entries")).hasSize(3);
    }
}
