-- V4: trip completion, and the payment-facing projection of it.
--
-- Why a column: AssignmentCompleted is applied inside the Trip consumer's
-- transaction, and TripCompleted is produced from the trip row in that same
-- transaction. Storing completed_at is what lets the event carry the moment the
-- ride actually ended rather than the moment the message was handled.

ALTER TABLE trips ADD COLUMN completed_at TIMESTAMP;

COMMENT ON COLUMN trips.completed_at IS
    'When AssignmentCompleted was applied; the completedAt carried by TripCompleted';
