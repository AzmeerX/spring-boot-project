package com.raahi.payment.messaging;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * The durable inbox for consumed integration events.
 *
 * <p>Rows live in the payment schema and are written inside the same transaction
 * as the capture, so "this event was consumed" and "this money moved" are one
 * fact. The unique (trip_id, event_type) constraint is the second guard: even a
 * producer bug that emitted two different event ids for one completion cannot
 * buy two captures.</p>
 */
@Component
public class PaymentEventInbox {

    private final JdbcTemplate jdbc;

    public PaymentEventInbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims an event id for processing.
     *
     * @return false when the event was already claimed (a duplicate delivery)
     */
    public boolean claim(String eventId, String eventType, UUID tripId, Instant now) {
        int inserted = jdbc.update(
                "INSERT INTO payment_event_inbox "
                        + "(event_id, event_type, trip_id, outcome, received_at) "
                        + "VALUES (?, ?, ?, 'RECEIVED', ?) "
                        + "ON CONFLICT DO NOTHING",
                UUID.fromString(eventId), eventType, tripId, timestamp(now));
        return inserted == 1;
    }

    /** Records what the claim led to. Must run inside the claim's transaction. */
    public void complete(String eventId, UUID paymentId, String outcome) {
        jdbc.update("UPDATE payment_event_inbox SET payment_id = ?, outcome = ? WHERE event_id = ?",
                paymentId,
                outcome,
                UUID.fromString(eventId));
    }

    public boolean contains(String eventId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_event_inbox WHERE event_id = ?",
                Integer.class, UUID.fromString(eventId));
        return count != null && count > 0;
    }

    public String outcomeOf(String eventId) {
        return jdbc.queryForObject("SELECT outcome FROM payment_event_inbox WHERE event_id = ?",
                String.class, UUID.fromString(eventId));
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }
}
