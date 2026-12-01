-- V2: durable inbox for consumed payment events, plus capture evidence.
--
-- Why an inbox: TripCompleted is delivered at-least-once. The inbox row is
-- written in the same transaction as the capture, so the second delivery of the
-- same event finds the event id already claimed and does nothing. The unique
-- (trip_id, event_type) constraint is the second guard: a trip can have at most
-- one TripCompleted consumed, even if a producer bug emitted two different event
-- ids for the same completion.
--
-- Why the capture columns: the provider reference is the idempotency key at the
-- provider boundary. Storing it makes "what did we send to the provider" and
-- "which journal booked it" auditable after the fact, instead of inferrable
-- from a recomputed string.

CREATE TABLE payment_event_inbox (
    event_id    UUID         NOT NULL,
    event_type  VARCHAR(64)  NOT NULL,
    trip_id     UUID         NOT NULL,
    payment_id  UUID,
    outcome     VARCHAR(32)  NOT NULL,
    received_at TIMESTAMP    NOT NULL,

    CONSTRAINT pk_payment_event_inbox PRIMARY KEY (event_id),
    CONSTRAINT uq_payment_event_inbox_trip UNIQUE (trip_id, event_type)
);

CREATE INDEX idx_payment_event_inbox_received ON payment_event_inbox (received_at);

COMMENT ON TABLE payment_event_inbox IS
    'Consumed integration events: at-least-once delivery becomes one financial effect';
COMMENT ON COLUMN payment_event_inbox.outcome IS
    'CAPTURED, ALREADY_CAPTURED, NOT_CAPTURABLE or PAYMENT_NOT_FOUND';

ALTER TABLE payments ADD COLUMN provider_capture_reference VARCHAR(120);
ALTER TABLE payments ADD COLUMN capture_journal_id UUID;

COMMENT ON COLUMN payments.provider_capture_reference IS
    'Deterministic reference sent to the provider for the capture (one per payment)';
COMMENT ON COLUMN payments.capture_journal_id IS
    'The CAPTURE journal this payment was booked with; at most one per payment';
