-- V4: operator tooling.
--
-- ops_audit is append-only: every operator action that touches money or messages
-- leaves a row. There is no update or delete path in the application, and the
-- table has no foreign key to money tables, so an audit row can never be the
-- thing that stops a domain operation from committing.

CREATE TABLE ops_audit (
    id           UUID         NOT NULL,
    actor        VARCHAR(120) NOT NULL,
    action       VARCHAR(64)  NOT NULL,
    subject      VARCHAR(120) NOT NULL,
    outcome      VARCHAR(48)  NOT NULL,
    detail       VARCHAR(1024),
    created_at   TIMESTAMP    NOT NULL,

    CONSTRAINT pk_ops_audit PRIMARY KEY (id)
);

CREATE INDEX idx_ops_audit_created ON ops_audit (created_at);
CREATE INDEX idx_ops_audit_subject ON ops_audit (subject, action);

COMMENT ON TABLE ops_audit IS
    'Append-only record of operator actions: who did what, to which subject, with what result';

-- Reconciliation state lives on the guard row, so the claim that hands a conflict
-- to exactly one worker is a single conditional UPDATE.
ALTER TABLE payment_trip_cancellations
    ADD COLUMN reconcile_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN last_reconcile_at  TIMESTAMP,
    ADD COLUMN resolution         VARCHAR(48);

CREATE INDEX idx_payment_trip_cancellations_unresolved
    ON payment_trip_cancellations (outcome)
    WHERE resolution IS NULL;

COMMENT ON COLUMN payment_trip_cancellations.reconcile_attempts IS
    'Bounded automatic retries; a row stops being claimable at the limit';
COMMENT ON COLUMN payment_trip_cancellations.resolution IS
    'Terminal resolution recorded by reconciliation or an operator; NULL while open';
