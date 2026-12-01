package com.raahi.trip.messaging;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * The outbox table, accessed with explicit SQL so the claim is exactly the
 * statement it claims to be.
 *
 * <p>Claiming uses {@code FOR UPDATE SKIP LOCKED} and moves the row's
 * {@code next_attempt_at} forward by a lease. The row is therefore invisible to
 * every other publisher for the lease duration, no lock is held across the SQS
 * call, and a process that dies mid-send simply lets the lease expire — the row
 * is retried with the same {@code eventId} and the same envelope bytes.</p>
 */
@Component
public class OutboxStore {

    private final JdbcTemplate jdbc;

    public OutboxStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Must run inside the caller's transaction: that is the whole point. */
    public void enqueue(UUID id, EventEnvelope envelope, String body, Instant now) {
        jdbc.update("INSERT INTO trip_outbox (id, event_id, event_type, aggregate_id, "
                        + "aggregate_version, envelope, status, attempts, next_attempt_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                id,
                UUID.fromString(envelope.getEventId()),
                envelope.getEventType(),
                UUID.fromString(envelope.getAggregateId()),
                envelope.getAggregateVersion(),
                body,
                timestamp(now),
                timestamp(now));
    }

    public List<ClaimedEvent> claim(int limit, int leaseSeconds, Instant now) {
        Instant leaseUntil = now.plusSeconds(leaseSeconds);
        return jdbc.query("UPDATE trip_outbox SET next_attempt_at = ? "
                        + "WHERE id IN (SELECT id FROM trip_outbox "
                        + "              WHERE status = 'PENDING' AND next_attempt_at <= ? "
                        + "              ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED) "
                        + "RETURNING id, event_id, event_type, envelope, attempts",
                (rs, rowNum) -> new ClaimedEvent(
                        (UUID) rs.getObject("id"),
                        (UUID) rs.getObject("event_id"),
                        rs.getString("event_type"),
                        rs.getString("envelope"),
                        rs.getInt("attempts")),
                timestamp(leaseUntil), timestamp(now), limit);
    }

    public void markPublished(UUID id, Instant now) {
        jdbc.update("UPDATE trip_outbox SET status = 'PUBLISHED', published_at = ?, last_error = NULL "
                + "WHERE id = ?", timestamp(now), id);
    }

    public void markFailed(UUID id, String error, int attempts, Instant nextAttempt) {
        jdbc.update("UPDATE trip_outbox SET attempts = ?, last_error = ?, next_attempt_at = ? "
                + "WHERE id = ?",
                attempts, truncate(error), timestamp(nextAttempt), id);
    }

    public long pendingCount() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM trip_outbox WHERE status = 'PENDING'", Long.class);
        return count == null ? 0 : count;
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 500 ? error : error.substring(0, 500);
    }

    static Timestamp timestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    /** One claimed row, as the publisher sees it. */
    public static final class ClaimedEvent {

        private final UUID id;
        private final UUID eventId;
        private final String eventType;
        private final String envelope;
        private final int attempts;

        public ClaimedEvent(UUID id, UUID eventId, String eventType, String envelope, int attempts) {
            this.id = id;
            this.eventId = eventId;
            this.eventType = eventType;
            this.envelope = envelope;
            this.attempts = attempts;
        }

        public UUID getId() {
            return id;
        }

        public UUID getEventId() {
            return eventId;
        }

        public String getEventType() {
            return eventType;
        }

        public String getEnvelope() {
            return envelope;
        }

        public int getAttempts() {
            return attempts;
        }
    }
}
