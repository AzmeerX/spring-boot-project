# Event contracts — Raahi M4.1

Status: **implemented and verified** in M4.1 for `TripRequested`,
`DriverAssigned`, `DispatchUnavailable`, `AssignmentAccepted`,
`AssignmentCompleted`, `TripCompleted` and `TripCancelled`. Everything below is
verified by tests that ran against real infrastructure. Payment events are M4.2 and are not
produced or consumed yet.

All service-to-service messaging goes through ElasticMQ (SQS protocol). No
service reads another service's database, and no synchronous HTTP call is used
for the trip → dispatch → trip workflow.

## 1. Envelope

Every message body is one JSON object. Fields are fixed; unknown properties are
rejected by the consumer.

```json
{
  "eventId": "5f4b8a2e-9c1d-4c3e-8a7f-2b1d0e9c8a76",
  "eventType": "TripRequested",
  "schemaVersion": 1,
  "aggregateType": "Trip",
  "aggregateId": "0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b",
  "aggregateVersion": 1,
  "occurredAt": "2026-11-30T12:00:00.123Z",
  "correlationId": "0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b",
  "causationId": null,
  "payload": { },
  "signature": "9f2c...e1"
}
```

| Field | Type | Rules |
|---|---|---|
| `eventId` | UUID string | stable for the life of the event, including every retry |
| `eventType` | string | one of the registered types below |
| `schemaVersion` | integer | `1` for all M4.1 events |
| `aggregateType` | string | `Trip` |
| `aggregateId` | UUID string | the trip id |
| `aggregateVersion` | integer | 1 for `TripRequested`, 2 for `DriverAssigned` and `DispatchUnavailable` |
| `occurredAt` | ISO-8601 UTC instant | producer clock |
| `correlationId` | string | the trip id, propagated unchanged through every hop |
| `causationId` | string or null | `eventId` of the event that caused this one |
| `payload` | object | type-specific, below |
| `signature` | hex string | HMAC-SHA256, 64 hex chars |

## 2. Registered event types

### 2.1 `TripRequested` (published by Trip, consumed by Dispatch)

```json
{
  "tripId": "0b9e...",
  "riderId": "3f0c...",
  "pickupLatitude": 25.08,
  "pickupLongitude": 55.14,
  "fareAmount": 42.50,
  "currency": "AED",
  "requestedAt": "2026-11-30T12:00:00.123Z"
}
```

### 2.2 `DriverAssigned` (published by Dispatch, consumed by Trip)

```json
{
  "tripId": "0b9e...",
  "driverId": "9a7b...",
  "assignmentId": "9a7b...",
  "driverName": "Ayesha Khan",
  "vehicle": "Toyota Camry (DXB-12345)",
  "assignmentStatus": "ASSIGNED",
  "assignedAt": "2026-11-30T12:00:01.456Z"
}
```

### 2.3 `DispatchUnavailable` (published by Dispatch, consumed by Trip)

```json
{
  "tripId": "0b9e...",
  "reason": "NO_DRIVER_AVAILABLE",
  "detail": "No available driver within 5 km",
  "attemptedDrivers": 0,
  "occurredAt": "2026-11-30T12:00:01.456Z"
}
```

### 2.4 `AssignmentAccepted` (published by Dispatch, consumed by Trip)

Published when the driver accepts the reservation; the trip moves
`DRIVER_ASSIGNED → DRIVER_ARRIVING → IN_PROGRESS`. `aggregateVersion` 3.

```json
{
  "tripId": "0b9e...",
  "driverId": "9a7b...",
  "assignmentId": "0b9e...",
  "assignmentStatus": "ACCEPTED",
  "acceptedAt": "2026-12-01T10:00:00Z"
}
```

### 2.5 `AssignmentCompleted` (published by Dispatch, consumed by Trip)

Published when the driver finishes the ride; the trip moves
`IN_PROGRESS → COMPLETED`. `aggregateVersion` 4.

```json
{
  "tripId": "0b9e...",
  "driverId": "9a7b...",
  "assignmentId": "0b9e...",
  "assignmentStatus": "COMPLETED",
  "assignedAt": "2026-12-01T09:58:00Z",
  "completedAt": "2026-12-01T10:12:00Z"
}
```

### 2.6 `TripCompleted` (published by Trip, consumed by Payment)

Produced in the same transaction that completes the trip, so a trip cannot be
COMPLETED without its payment event. `aggregateVersion` 5, `correlationId` is the
original trip id, `causationId` is the `AssignmentCompleted` event id.

```json
{
  "tripId": "0b9e...",
  "riderId": "3f0c...",
  "driverId": "9a7b...",
  "fareAmount": 35.06,
  "currency": "AED",
  "requestedAt": "2026-12-01T09:55:00Z",
  "completedAt": "2026-12-01T10:12:00Z"
}
```

The consumer refuses an event whose `currency` or `fareAmount` does not match the
payment it found for that trip: paying a different amount than was authorized is a
contract violation, not something to reconcile silently.

### 2.7 `PaymentCaptured` — not emitted in M4.2

There is no consumer for it yet, so emitting it would add an outbox, a queue and a
DLQ with no guarantee attached. It is M4.3 work (settlement reconciliation).

### 2.8 `TripCancelled` — schema version 6 (M4.3)

Emitted by the Trip Service in the same transaction that cancels the trip, and
fanned out to **both** `raahi-dispatch-commands` and `raahi-payment-commands`.

```json
{
  "tripId": "4b04141b-d646-41d1-b587-3d7b2bc6f6ba",
  "status": "CANCELLED",
  "previousStatus": "DRIVER_ASSIGNED",
  "reason": "Rider no longer needs the ride",
  "cancelledAt": "2026-12-01T12:00:00Z"
}
```

Two consumers, two different compensations, one event:

* **Dispatch** records a tombstone (`raahi-dispatch-cancellations`, key `tripId`)
  so a late `TripRequested` reserves nobody, releases an `ASSIGNED` reservation
  atomically with the inbox row, and records a conflict for `ACCEPTED` /
  `COMPLETED` assignments instead of touching an occupied driver.
* **Payment** records a guard (`payment_trip_cancellations`, key `trip_id`) that
  refuses any later creation or authorization, fails a `CREATED` payment, voids
  an `AUTHORIZED` one through the provider abstraction, and records a conflict
  for captured money.

`causationId` is the cancellation command's request id, so a trip's whole
cancellation is traceable from the HTTP call. The event is never emitted for a
`COMPLETED` trip: the trip state machine rejects the cancellation first.

## 3. Compatibility rules

* **Additive changes** (a new optional payload field, still within
  `schemaVersion: 1`) are compatible: consumers ignore nothing silently, but
  they are written to tolerate unknown *payload* fields only after a version
  bump. In practice: bump `schemaVersion` for any change and keep both versions
  readable here.
* **A field may never change meaning** within a version.
* A consumer that sees an unknown `eventType` or a `schemaVersion` it does not
  implement must **not** acknowledge the message: it retries, then lands in the
  DLQ for an operator to inspect. Silently dropping is forbidden.
* `eventId` is the idempotency key of the message. `aggregateVersion` is the
  ordering guard: a consumer that has already applied version `n` ignores `n`
  and rejects anything below its recorded version.
* Removing or renaming a field is a breaking change: new envelope version, new
  event type name.

## 4. Signature

The signed bytes are a UTF-8 string, fields in this exact order, with
`\u001f` (unit separator) between them:

```
eventId ␟ eventType ␟ schemaVersion ␟ aggregateType ␟ aggregateId ␟
aggregateVersion ␟ occurredAt ␟ correlationId ␟ causationId ␟ canonical(payload)

Text fields are themselves JSON strings (quoted) in the signed bytes; the two
integer fields are bare digits; a null causationId is the empty string.
```

* `occurredAt` is `Instant.toString()` (ISO-8601, UTC, `Z`).
* `causationId` is the empty string when null.
* `canonical(payload)` is compact JSON: object keys sorted lexicographically,
  no insignificant whitespace, numbers rendered via
  `BigDecimal.stripTrailingZeros().toPlainString()`, strings JSON-escaped with
  the standard escape set.

`signature = lowercaseHex(HMAC-SHA256(secret, signedBytes))`.

Verification recomputes the bytes from the parsed message and compares with
`MessageDigest.isEqual` (constant time). A message whose signature does not
verify is never processed; it is retried and eventually dead-lettered.

The secret is `RAAHI_EVENT_HMAC_SECRET`, at least 32 characters. The local
development value lives in `.env.example` and is obviously not a production
credential.

## 5. Delivery guarantees

At-least-once. Duplicates are expected; correctness relies on stable `eventId`,
durable outboxes, a durable inbox per consumer, and transactional state changes.
A consumer acknowledges (deletes) an SQS message only after its database
transaction has committed. If the process dies between commit and delete, the
message is redelivered and the inbox makes it a no-op.

The known crash window on the producer side is: SQS `SendMessage` returns, the
process dies before the outbox row is marked published. The row is claimed again
and the *same* event (same `eventId`) is sent again; at-least-once delivery makes
that safe, and consumers deduplicate by `eventId`.

## 6. Shared test vector

Both implementations assert the same bytes, so a drift in either canonicaliser
fails a test. Secret `raahi-local-dev-event-secret-0123456789`:

```
eventId           5f4b8a2e-9c1d-4c3e-8a7f-2b1d0e9c8a76
eventType         TripRequested
schemaVersion     1
aggregateType     Trip
aggregateId       0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b
aggregateVersion  1
occurredAt        2026-11-30T12:00:00Z
correlationId     0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b
causationId       (null)
payload           {"tripId":"0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b",
                   "riderId":"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11",
                   "pickupLatitude":25.08,"pickupLongitude":55.14,
                   "fareAmount":42.50,"currency":"AED",
                   "requestedAt":"2026-11-30T12:00:00Z"}

canonical payload (sorted keys):
{"currency":"AED","fareAmount":42.5,"pickupLatitude":25.08,"pickupLongitude":55.14,"requestedAt":"2026-11-30T12:00:00Z","riderId":"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11","tripId":"0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b"}

signature:
9ed13ff231bcd71854d7bf6436221183ab840bff4479c03d5570dee7da95b0f8
```

## 7. Queues

| Queue | Producer | Consumer | DLQ |
|---|---|---|---|
| `raahi-dispatch-commands` | Trip | Dispatch | `raahi-dispatch-commands-dlq` (maxReceiveCount 5) |
| `raahi-trip-events` | Dispatch | Trip | `raahi-trip-events-dlq` (maxReceiveCount 5) |
| `raahi-payment-commands` | Trip (`TripCompleted`) | Payment | `raahi-payment-commands-dlq` (maxReceiveCount 5) |

## 8. Delivery tuning (M4.5)

The wire format is unchanged; only how often rows are drained changed.

| Setting | Default | Where | Effect |
|---|---|---|---|
| `raahi.messaging.publisher-batch-size` | 20 | Trip | Rows claimed per page |
| `raahi.messaging.publisher-max-batches-per-tick` | 10 | Trip | Pages drained per scheduled tick; 40 → ~80 events/s measured |
| `raahi.messaging.consumer-max-batches-per-poll` | 10 | Dispatch | Bounded pages per poll; no measurable throughput gain because DynamoDB work dominates |
| `raahi.messaging.consumer-max-messages` | 10 | all | SQS receive page size |

Semantics that did not change:
- One outbox row commits with its business change and stays `PENDING` until every
  destination accepted the message.
- A crash between send and `markPublished` re-sends the same event id; the inbox
  turns the duplicate into a no-op.
- A consumer deletes a message only after its transaction commits. A failure
  leaves it on the queue; after `maxReceiveCount` it moves to the DLQ.
- `TripCancelled` still fans out to both the dispatch and payment queues with one
  event id, and each consumer deduplicates in its own inbox.
