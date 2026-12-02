package com.raahi.payment.messaging;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * The durable "this trip was cancelled" guard.
 *
 * <p>Written inside the consumer's transaction and consulted by the HTTP paths,
 * so a cancellation that arrives before the payment exists still stops the
 * payment later being created or authorized. The HTTP path does not trust the
 * absence of a row silently: an existing guard is a 409, never a warning.</p>
 */
@Component
public class PaymentTripCancellations {

    private final JdbcTemplate jdbc;

    public PaymentTripCancellations(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true when this call inserted the guard (false = already cancelled) */
    public boolean record(UUID tripId, UUID eventId, String reason, Instant now) {
        int inserted = jdbc.update(
                "INSERT INTO payment_trip_cancellations "
                        + "(trip_id, event_id, outcome, reason, cancelled_at, recorded_at) "
                        + "VALUES (?, ?, 'RECEIVED', ?, ?, ?) "
                        + "ON CONFLICT DO NOTHING",
                tripId, eventId, truncate(reason), timestamp(now), timestamp(now));
        return inserted == 1;
    }

    /** Records what the cancellation did. Must run in the recording transaction. */
    public void complete(UUID tripId, String outcome) {
        jdbc.update("UPDATE payment_trip_cancellations SET outcome = ? WHERE trip_id = ?",
                outcome, tripId);
    }

    public boolean exists(UUID tripId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_trip_cancellations WHERE trip_id = ?",
                Integer.class, tripId);
        return count != null && count > 0;
    }

    public String outcomeOf(UUID tripId) {
        return jdbc.queryForObject(
                "SELECT outcome FROM payment_trip_cancellations WHERE trip_id = ?",
                String.class, tripId);
    }

    private static String truncate(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() <= 255 ? reason : reason.substring(0, 255);
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }
}
