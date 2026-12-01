-- V3: transactional outbox, inbox and the dispatch projection on trips.
--
-- Why an outbox: publishing to SQS inside the request transaction would mean a
-- failed publish loses the event, and publishing before commit would mean the
-- consumer can see a trip that does not exist yet. Writing the event row in the
-- same transaction as the trip makes "trip exists" and "TripRequested is
-- durable" one atomic fact; a separate poller moves rows to the queue.
--
-- Why an inbox: SQS is at-least-once. `event_id` is the primary key of what was
-- consumed, and (aggregate_id, aggregate_version) is unique so a later event can
-- never be applied twice or before an earlier one.

CREATE TABLE trip_outbox (
    id                UUID         NOT NULL,
    event_id          UUID         NOT NULL,
    event_type        VARCHAR(64)  NOT NULL,
    aggregate_id      UUID         NOT NULL,
    aggregate_version INTEGER      NOT NULL,
    envelope          TEXT         NOT NULL,
    status            VARCHAR(16)  NOT NULL,
    attempts          INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at   TIMESTAMP    NOT NULL,
    last_error        VARCHAR(512),
    created_at        TIMESTAMP    NOT NULL,
    published_at      TIMESTAMP,

    CONSTRAINT pk_trip_outbox PRIMARY KEY (id),
    CONSTRAINT uq_trip_outbox_event UNIQUE (event_id),
    CONSTRAINT ck_trip_outbox_status CHECK (status IN ('PENDING', 'PUBLISHED')),
    CONSTRAINT ck_trip_outbox_attempts CHECK (attempts >= 0)
);

-- The publisher's claim query: pending rows whose backoff has elapsed, oldest
-- first. Partial index keeps it small once the backlog is drained.
CREATE INDEX idx_trip_outbox_pending
    ON trip_outbox (next_attempt_at, created_at)
    WHERE status = 'PENDING';

COMMENT ON TABLE trip_outbox IS
    'Transactional outbox: one row per event that must reach ElasticMQ';
COMMENT ON COLUMN trip_outbox.envelope IS
    'Signed event envelope, exactly as it will be sent (signature included)';

CREATE TABLE trip_inbox (
    event_id          UUID         PRIMARY KEY,
    event_type        VARCHAR(64)  NOT NULL,
    aggregate_id      UUID         NOT NULL,
    aggregate_version INTEGER      NOT NULL,
    received_at       TIMESTAMP    NOT NULL,

    CONSTRAINT uq_trip_inbox_aggregate_version UNIQUE (aggregate_id, aggregate_version)
);

COMMENT ON TABLE trip_inbox IS
    'Consumed event ids: at-least-once delivery becomes effectively-once application';

ALTER TABLE trips ADD COLUMN assigned_driver_id UUID;
ALTER TABLE trips ADD COLUMN assigned_at TIMESTAMP;
ALTER TABLE trips ADD COLUMN dispatch_status VARCHAR(16);
ALTER TABLE trips ADD COLUMN dispatch_failure_reason VARCHAR(255);

ALTER TABLE trips ADD CONSTRAINT ck_trips_dispatch_status
    CHECK (dispatch_status IS NULL OR dispatch_status IN ('PENDING', 'ASSIGNED', 'UNAVAILABLE'));

COMMENT ON COLUMN trips.assigned_driver_id IS
    'Projection of the DriverAssigned event (Dispatch owns the real assignment)';
COMMENT ON COLUMN trips.dispatch_status IS
    'Projection of the dispatch outcome; the lifecycle status stays authoritative';
