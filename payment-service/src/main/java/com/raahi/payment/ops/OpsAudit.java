package com.raahi.payment.ops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Append-only record of operator actions.
 *
 * <p>Written in the same transaction as the state change it describes, so an
 * action that committed always has a record and a record never describes
 * something that rolled back. Nothing in the application updates or deletes
 * these rows.</p>
 *
 * <p>The actor is asserted by the caller in {@code X-Raahi-Actor}, and the caller
 * is authenticated by the internal signature. That makes the actor attribution,
 * not authorization: anyone holding the signing secret can claim any name. Real
 * per-operator identity would need per-operator credentials, which this
 * milestone deliberately does not build.</p>
 */
@Component
public class OpsAudit {

    private final JdbcTemplate jdbc;

    public OpsAudit(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String actor, String action, String subject, String outcome, String detail) {
        jdbc.update("INSERT INTO ops_audit (id, actor, action, subject, outcome, detail, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), truncate(actor, 120), truncate(action, 64),
                truncate(subject, 120), truncate(outcome, 48), truncate(detail, 1024),
                Timestamp.valueOf(LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC)));
    }

    public List<Map<String, Object>> recent(int limit) {
        return jdbc.queryForList("SELECT id, actor, action, subject, outcome, detail, created_at "
                + "FROM ops_audit ORDER BY created_at DESC LIMIT ?", limit);
    }

    /** Whether this message id was replayed before — the DLQ loop guard. */
    public boolean wasReplayed(String messageId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_audit WHERE action = 'DLQ_REPLAY' AND subject = ?",
                Integer.class, messageId);
        return count != null && count > 0;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
