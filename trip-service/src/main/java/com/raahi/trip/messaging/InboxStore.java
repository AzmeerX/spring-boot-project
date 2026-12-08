package com.raahi.trip.messaging;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * The inbox: one row per consumed event, committed in the same transaction as
 * the state change it caused.
 *
 * <p>Two constraints make redelivery harmless: {@code event_id} is unique (the
 * same message twice) and {@code (aggregate_id, aggregate_version)} is unique (a
 * republished or out-of-order event for the same state). Both are resolved with
 * {@code ON CONFLICT DO NOTHING}; zero inserted rows means "already applied".</p>
 */
@Component
public class InboxStore {

    private final JdbcTemplate jdbc;

    public InboxStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @return true when this event is new and the caller must apply it
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean claim(String eventId,
                         String eventType,
                         UUID aggregateId,
                         int aggregateVersion,
                         Instant receivedAt) {
        int inserted = jdbc.update("INSERT INTO trip_inbox "
                        + "(event_id, event_type, aggregate_id, aggregate_version, received_at) "
                        + "VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                UUID.fromString(eventId), eventType, aggregateId, aggregateVersion,
                Timestamp.valueOf(LocalDateTime.ofInstant(receivedAt, ZoneOffset.UTC)));
        return inserted == 1;
    }
}
