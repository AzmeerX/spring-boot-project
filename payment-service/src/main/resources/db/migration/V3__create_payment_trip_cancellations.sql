-- V3: the cancellation guard.
--
-- Why a table of its own rather than only the event inbox: the guard is keyed by
-- TRIP, and it has to answer two questions that happen outside the consumer —
-- "may a payment be created for this trip?" and "may this authorization
-- proceed?". Neither caller knows the cancellation's event id, so the inbox
-- cannot answer them.
--
-- The row is inserted BEFORE the cancellation is acted on and updated with the
-- outcome afterwards, in the same transaction. A crash therefore leaves either
-- no guard and no inbox row, or a guard that already says what happened.

CREATE TABLE payment_trip_cancellations (
    trip_id      UUID         NOT NULL,
    event_id     UUID         NOT NULL,
    -- RECEIVED while being processed; then CANCELLED_NO_PAYMENT, VOIDED,
    -- FAILED_PAYMENT, ALREADY_VOIDED, CONFLICT_CAPTURED, VOID_DECLINED, ...
    outcome      VARCHAR(48)  NOT NULL,
    reason       VARCHAR(255),
    cancelled_at TIMESTAMP    NOT NULL,
    recorded_at  TIMESTAMP    NOT NULL,

    CONSTRAINT pk_payment_trip_cancellations PRIMARY KEY (trip_id)
);

CREATE INDEX idx_payment_trip_cancellations_recorded
    ON payment_trip_cancellations (recorded_at);

COMMENT ON TABLE payment_trip_cancellations IS
    'One row per cancelled trip: blocks create/authorize and records what the cancellation did';
COMMENT ON COLUMN payment_trip_cancellations.outcome IS
    'Durable result of the cancellation (or CONFLICT_CAPTURED when money already moved)';
