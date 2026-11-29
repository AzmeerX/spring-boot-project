-- V2: idempotency ledger for POST /api/v1/trips.
--
-- Why a table instead of an in-memory cache: an idempotency guarantee that does
-- not survive a restart (or a second instance) is not a guarantee. The row and
-- the trip it produced commit in the same transaction, so a client can never
-- observe "key recorded but trip missing" or the reverse.
--
-- Concurrency: the primary key is the idempotency key, so two simultaneous
-- requests with the same key serialise on that unique index.
-- `INSERT ... ON CONFLICT DO NOTHING` makes the loser wait for the winner and
-- then observe its committed row, instead of failing the transaction (a plain
-- duplicate-key error would abort the whole transaction in PostgreSQL).

CREATE TABLE idempotency_keys (
    idempotency_key     VARCHAR(255) NOT NULL,
    rider_id            UUID         NOT NULL,
    -- SHA-256 of the normalised request payload: same key + different body is a
    -- client bug, not a retry, and is rejected instead of replaying the old trip.
    request_fingerprint VARCHAR(64)  NOT NULL,
    -- Set in the same transaction that inserts the trip; NULL only for the
    -- duration of that transaction, never visible to another session.
    trip_id             UUID,
    created_at          TIMESTAMP    NOT NULL,

    CONSTRAINT pk_idempotency_keys PRIMARY KEY (idempotency_key),
    CONSTRAINT fk_idempotency_keys_trip FOREIGN KEY (trip_id) REFERENCES trips (id)
);

-- Replay lookup: key -> trip (covers the FK check as well).
CREATE INDEX idx_idempotency_keys_trip_id ON idempotency_keys (trip_id);

-- Housekeeping: a retention job will prune rows older than the replay window.
CREATE INDEX idx_idempotency_keys_created_at ON idempotency_keys (created_at);

COMMENT ON TABLE idempotency_keys IS
    'Idempotency keys for POST /api/v1/trips: one row per completed request';
COMMENT ON COLUMN idempotency_keys.request_fingerprint IS
    'SHA-256 over riderId + normalised coordinates; detects key reuse with a different body';
COMMENT ON COLUMN idempotency_keys.trip_id IS
    'Trip produced by the request that owns this key (written in the same transaction)';
