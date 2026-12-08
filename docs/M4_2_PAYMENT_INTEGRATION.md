# M4.2 — Automated payment capture on trip completion

How a finished ride becomes a captured payment with no operator in the loop, and
what guarantees the implementation actually provides.

---

## 1. The flow

```
Driver accepts                 PUT /internal/v1/dispatch/assignments/{tripId}/accept
  └─ ONE DynamoDB transaction: driver RESERVED→ON_TRIP, assignment ASSIGNED→ACCEPTED,
     outbox: AssignmentAccepted (v3)
       └─ relay ──> raahi-trip-events
             └─ Trip consumer: inbox claim + DRIVER_ASSIGNED→DRIVER_ARRIVING→IN_PROGRESS

Driver completes               PUT /internal/v1/dispatch/assignments/{tripId}/complete
  └─ ONE DynamoDB transaction: driver ON_TRIP→AVAILABLE, assignment ACCEPTED→COMPLETED,
     completedAt, revision+1, outbox: AssignmentCompleted (v4)
       └─ relay ──> raahi-trip-events
             └─ Trip consumer: inbox claim + IN_PROGRESS→COMPLETED, completedAt
                  └─ ONE PostgreSQL transaction: trip update + inbox row +
                     outbox row TripCompleted (v5)
                       └─ publisher ──> raahi-payment-commands
                             └─ Payment consumer: verify, find payment by tripId,
                                gateway.capture(providerRef) OUTSIDE the transaction
                                  └─ ONE PostgreSQL transaction: inbox row, payment
                                     CAPTURED, capture journal + 3 postings,
                                     payment_operations row
                                       └─ delete message only after commit
```

Two independent transactions meet at each hop, and every hop has an outbox on the
producing side and an inbox on the consuming side. No service reads another's
storage and no synchronous HTTP call is involved.

---

## 2. State transitions (from the actual code)

### Trip — `TripStatus`

```
REQUESTED -> MATCHING -> DRIVER_ASSIGNED -> DRIVER_ARRIVING -> IN_PROGRESS -> COMPLETED
     \           |              |                 |
      +----------+--------------+-----------------+-----> CANCELLED
```

* `AssignmentAccepted` → `startTrip()` applies **DRIVER_ASSIGNED → DRIVER_ARRIVING**
  and then **DRIVER_ARRIVING → IN_PROGRESS**, both validated by `TripStatus`.
  DRIVER_ARRIVING is transient in M4.2 because Dispatch has no separate "ride
  started" action; inventing one would be worse than recording the two transitions
  the domain already allows. `startTrip()` also accepts an already-IN_PROGRESS trip
  (idempotent).
* `AssignmentCompleted` → `completeTrip()` applies **IN_PROGRESS → COMPLETED** and
  records `completed_at`. From DRIVER_ASSIGNED it is refused by the state machine,
  so an out-of-order completion cannot skip the start of the ride.
* COMPLETED and CANCELLED are terminal.

### Assignment — `AssignmentStatus`

```
ASSIGNED --accept--> ACCEPTED --complete--> COMPLETED
    |
    +-----cancel-----> CANCELLED
```

### Payment — `PaymentStatus`

```
CREATED -> AUTHORIZED -> CAPTURED -> (PARTIALLY_REFUNDED | REFUNDED)
   |            |
   +-> FAILED <-+        AUTHORIZED -> VOIDED / FAILED
```

Only `AUTHORIZED` is capturable. The consumer never calls the gateway for any
other state.

---

## 3. Event schemas (schemaVersion 1)

Envelope fields are unchanged from M4.1: `eventId`, `eventType`, `schemaVersion`,
`aggregateType`, `aggregateId`, `aggregateVersion`, `occurredAt`, `correlationId`,
`causationId`, `payload`, `signature`.

### 3.1 `AssignmentAccepted` — Dispatch → Trip

`aggregateVersion: 3`, `correlationId` = tripId, `causationId` = null.

```json
{
  "tripId": "0b9e...",
  "driverId": "9a7b...",
  "assignmentId": "0b9e...",
  "assignmentStatus": "ACCEPTED",
  "acceptedAt": "2026-12-01T10:00:00Z"
}
```

### 3.2 `AssignmentCompleted` — Dispatch → Trip

`aggregateVersion: 4`, `correlationId` = tripId, `causationId` = null.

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

### 3.3 `TripCompleted` — Trip → Payment

`aggregateVersion: 5`, `correlationId` = the original trip id, `causationId` = the
`eventId` of the `AssignmentCompleted` that caused it.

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

### 3.4 `PaymentCaptured` — not emitted in M4.2

Deliberate: nothing consumes it yet, and emitting an event with no consumer would
mean a second outbox, a queue and a DLQ for no guarantee. It is M4.3 work along
with settlement reconciliation.

### 3.5 Aggregate version sequence

| Version | Event | Producer |
|---|---|---|
| 1 | `TripRequested` | Trip |
| 2 | `DriverAssigned` / `DispatchUnavailable` | Dispatch |
| 3 | `AssignmentAccepted` | Dispatch |
| 4 | `AssignmentCompleted` | Dispatch |
| 5 | `TripCompleted` | Trip |

`(aggregate_id, aggregate_version)` is unique in `trip_inbox`, so a replayed or
stale version cannot be applied twice.

---

## 4. Capture recovery — the provider reference

The provider call is made **outside** any database transaction, with a reference
derived only from the payment id:

```
providerReference = operationReference(paymentId, "CAPTURE")
```

The same payment therefore always presents the *same* reference to the provider,
whatever caused the retry. `LocalFakePaymentGateway` keys its results by that
reference and replays the original outcome, which is the contract a real adapter
must honour (Stripe idempotency key, Adyen merchant reference).

The crash window:

| Step | After this step, a crash means |
|---|---|
| provider captured, no commit | provider holds the capture; the application has nothing. Retry sends the *same* reference, the provider replays "approved", and the transaction commits one capture |
| commit done, no `DeleteMessage` | the message returns; the inbox has the event id, so the redelivery is acknowledged with no second capture |
| two concurrent deliveries | both call the provider with the same reference; the payment row lock serialises them; the loser sees the claimed inbox (or a CAPTURED payment) and books nothing |

What is guaranteed is exactly-once **financial effect**, not exactly-once
delivery. Nothing in this design claims a single network delivery.

---

## 5. Financial correctness

| Rule | How it is enforced |
|---|---|
| Only AUTHORIZED can be captured | consumer checks status before calling the gateway; `Payment.transition` re-checks inside the transaction |
| A captured payment cannot be captured twice | status is terminal-ish for capture; `uq_ledger_journals_operation (operation, operation_reference)` allows one `CAPTURE` journal per payment |
| Ledger posting is atomic with the state change | `ledger.postCapture` and `payment.capture` run in one `@Transactional` method |
| Every capture journal balances | `LedgerJournal.balanced(...)` + `assertBalanced` before persisting; the DB trigger checks the balance at commit |
| Duplicate events do not duplicate entries | inbox `event_id` PK plus unique `(trip_id, event_type)` |
| Gateway retries use the same reference | reference derived from the payment id only |
| Refunds unchanged | no refund code path was modified |
| M3 idempotency still works | `payment_operations` is reused, keyed `trip-completed:<tripId>` for the event path, while the HTTP path keeps its `Idempotency-Key` |

Capture operation state machine (reused, unchanged):
`IN_PROGRESS → COMPLETED`, one row per operation key.

---

## 6. Failure handling

| Situation | Behaviour |
|---|---|
| Bad signature / malformed payload / wrong currency or fare | never acknowledged; retried then dead-lettered |
| Payment not found for the trip | left on the queue (a payment may still be created); eventually DLQ |
| Payment CREATED (not authorized yet) | left on the queue; capturing would bypass the state machine |
| Payment FAILED or VOIDED | inbox records `NOT_CAPTURABLE:<status>`, acknowledged, no capture |
| Payment already CAPTURED (new event id) | inbox records `ALREADY_CAPTURED`, acknowledged |
| Provider returns UNKNOWN | left on the queue; retry reuses the same reference |
| Provider declines | payment → FAILED, inbox `NOT_CAPTURABLE`, acknowledged |

---

## 7. Queues

| Queue | Producer | Consumer | DLQ |
|---|---|---|---|
| `raahi-trip-events` | Dispatch | Trip | `-dlq`, maxReceiveCount 5 |
| `raahi-payment-commands` | Trip | Payment | `-dlq`, maxReceiveCount 5 |
| `raahi-*-test` | test runners | test runners | `-dlq`, maxReceiveCount 2 |

Trip's outbox routes by event type: everything except `TripCompleted` goes to the
dispatch queue, `TripCompleted` goes to the payment queue. One outbox, two
destinations, no extra table.

---

## 8. Running it locally

```bash
docker compose up --build -d                     # postgres, dynamodb, elasticmq, trip, dispatch, payment
docker compose --profile test run --rm payment-tests
docker compose --profile e2e run --rm m4-e2e-tests # M4EndToEndIT + M4_2EndToEndIT
./scripts/smoke-test.sh

# or drive it by hand
curl -X POST localhost:8081/api/v1/drivers -H 'Content-Type: application/json' -d '{...}'   # driver
curl -X POST localhost:8080/api/v1/trips   -H 'Content-Type: application/json' -d '{...}'   # trip
curl -X PUT  localhost:8081/internal/v1/dispatch/assignments/$TRIP/accept                    # ride starts
curl -X POST localhost:8082/api/v1/payments -H "Idempotency-Key: k1" -d '{...}'              # payment
curl -X POST localhost:8082/api/v1/payments/$PAYMENT/authorize -H "Idempotency-Key: k2" -d '{"paymentMethodToken":"tok_ok"}'
curl -X PUT  localhost:8081/internal/v1/dispatch/assignments/$TRIP/complete                  # ride ends
curl localhost:8080/api/v1/trips/$TRIP          # COMPLETED
curl localhost:8082/api/v1/payments/$PAYMENT    # CAPTURED  (nobody called /capture)
```

No AWS account, no PSP, no paid infrastructure: ElasticMQ is the broker, DynamoDB
Local the hot store, PostgreSQL 16 the system of record, and the provider is an
in-process fake.

---

## 9. Verification

See `README.md` for the recorded suites and `docs/ARCHITECTURE.md` §14 for the
scenario-to-test mapping. The end-to-end test drives only public APIs and asserts
that the payment reaches `CAPTURED` without ever calling `/capture`.
