# M4.3 — Cancellation and distributed failure recovery

Status: **implemented and verified** against real PostgreSQL 16, DynamoDB Local
and ElasticMQ, plus both end-to-end scenarios over real HTTP. Test counts and
names are the ones that actually ran (see §5); no scenario here is described as
working because it "should".

---

## 1. Why cancellation is the hard case

Every other flow in this repository starts from a request and moves forward.
Cancellation travels backwards through three services that each keep their own
state, and it can arrive at any point in a ride's life:

* before Dispatch has seen the trip at all,
* between reservation and acceptance,
* after the driver is already on their way,
* after the money has been captured.

Each of those needs a *different* action, so the rule is not "cancel the trip"
but "record precisely what this cancellation could and could not undo". A
cancellation is never acknowledged until that record exists.

## 2. Trip Service (source of truth)

`POST /api/v1/trips/{id}/cancel` runs one transaction:

1. load and lock the trip (`SELECT … FOR UPDATE`);
2. ask the existing state machine whether cancellation is legal — `COMPLETED`
   and already-`CANCELLED` trips are rejected, nothing is invented;
3. set `status = CANCELLED`, `cancelled_at`, `cancellation_reason`, bump
   `version`;
4. insert `TripCancelled` (schema version **6**) into `trip_outbox` with the
   trip's correlation id and `causationId` = the command's request id;
5. commit.

Both the state change and the event commit or neither does. A repeated
cancellation request fails the state-machine guard, so no second event is
produced.

| From | Cancellation allowed | Result |
|---|---|---|
| `REQUESTED` | yes | `CANCELLED` + `TripCancelled` |
| `DRIVER_ASSIGNED` | yes | `CANCELLED` + `TripCancelled` |
| `DRIVER_ARRIVING` | yes | `CANCELLED` + `TripCancelled` |
| `IN_PROGRESS` | no | `409` — a ride already under way is not cancelled by the rider |
| `COMPLETED` | no | `409` |
| `CANCELLED` | no (already) | `409` — idempotent at the business level |

The outbox publisher fans `TripCancelled` out to **both** `raahi-dispatch-commands`
and `raahi-payment-commands`. Dispatch needs it to release a driver; Payment
needs it to avoid charging. Different services, same event, no cross-service
HTTP.

## 3. Dispatch compensation

`DispatchEventConsumer` now dispatches on event type over the existing queue:
`TripRequested` reserves, `TripCancelled` compensates, anything else is an
invalid event (retried, then redlined to the DLQ).

The tombstone is the core of it: `raahi-dispatch-cancellations`, keyed by
`tripId`. It exists because the two commands can arrive in either order, and a
late `TripRequested` must not reserve a driver for a trip that is already dead.

| State found on cancellation | Action | Recorded outcome |
|---|---|---|
| no assignment | tombstone + inbox, **one transaction** | `CANCELLED_BEFORE_ASSIGNMENT` |
| assignment `ASSIGNED` | driver update (revision-guarded) + assignment update + inbox, **one transaction** | `RESERVATION_CANCELLED` |
| assignment `CANCELLED` | inbox only | `ALREADY_CANCELLED` |
| assignment `ACCEPTED` | inbox + conflict, driver **untouched** | `CONFLICT_IN_PROGRESS` |
| assignment `COMPLETED` | inbox + conflict | `CONFLICT_COMPLETED` |
| tombstone already exists | inbox only | `ALREADY_RECORDED` |

Two details that matter:

* **The availability index is restored by rewriting the driver, not by a second
  write.** The driver update already recomputes `availabilityKey` from the new
  status, so releasing the driver also puts it back into the geospatial index.
  Any code that cleared `activeTripId` separately could leave a driver
  `AVAILABLE` but undiscoverable.
* **`ACCEPTED` is never released.** An occupied driver is a real person on a
  real road; releasing them through an ordinary cancellation would let two
  riders book the same car. The conflict is recorded so the message can be
  acknowledged without losing the fact.

Duplicate handling has two layers: the event inbox (same event id) and the
lifecycle state itself (a second cancellation for the same trip finds the
assignment already `CANCELLED`). Neither can produce a second release, and the
driver revision therefore stops moving.

## 4. Payment compensation

`payment_trip_cancellations` (Flyway **V3**) is the durable guard, keyed by
`trip_id`. It is deliberately not just the event inbox: the guard must answer
"may a payment exist for this trip?" and "may this authorization proceed?", and
neither caller knows the cancellation's event id.

Both HTTP paths consult it — `POST /api/v1/payments` and
`POST /api/v1/payments/{id}/authorize` return `409 TRIP_CANCELLED`. That is what
makes a cancellation that arrives *before* the payment still binding, and it
closes the race where a client creates a payment a second after cancelling.

| Payment state | Action | Recorded outcome |
|---|---|---|
| none | guard only | `NO_PAYMENT` |
| `CREATED` | → `FAILED`, `failure_code = TRIP_CANCELLED` | `PAYMENT_FAILED` |
| `AUTHORIZED` | void via `LocalFakePaymentGateway`, then → `VOIDED` | `VOIDED` |
| `AUTHORIZED`, provider refused | unchanged, refusal recorded | `VOID_DECLINED` |
| `AUTHORIZED`, provider unknown | unchanged, message left on the queue | (retried) |
| `VOIDED` | nothing | `ALREADY_VOIDED` |
| `CAPTURED` / `PARTIALLY_REFUNDED` | nothing reversed; conflict recorded | `CONFLICT_CAPTURED` |
| `REFUNDED` | nothing | `ALREADY_REFUNDED` |
| `FAILED` | nothing | `ALREADY_FAILED` |

`CREATED` goes to `FAILED` rather than `VOIDED` because the state machine has no
`CREATED → VOIDED` transition: an unauthorized payment has no authorization to
void. Inventing the edge would have been the easier code and the worse model.

**Captured money is never reversed automatically.** A capture has already posted
double-entry journals; unwinding them in a consumer would bypass the refund
workflow, its limits and its audit trail. A `CONFLICT_CAPTURED` record is the
signal for an operator to refund.

### Gateway recovery

* The provider call happens **outside** the transaction. No row lock is held
  across a network call.
* The reference is derived from the payment id (`operationReference(id, "VOID")`),
  so a retry is the *same* provider operation. The fake gateway replays its
  stored answer, which is what a real provider does with an idempotency key.
* `UNKNOWN` leaves the message on the queue untouched: no state change on an
  answer we do not have.
* The void itself is recorded through the existing idempotency table
  (`trip-cancelled:<tripId>`, `VOID`), so a redelivery cannot create a second
  void operation row.

Exactly-once **delivery** is not claimed; exactly-once **financial effect** is
what the inbox, the guard, the operation record and the provider reference
together provide.

## 5. Verified scenarios

Executed against real PostgreSQL 16, DynamoDB Local and ElasticMQ.

| Scenario | Test | Result |
|---|---|---|
| Cancellation before the payment exists writes the guard | `PaymentCancellationIT.cancellationBeforePaymentIsPersisted` | pass |
| Creation cannot bypass the guard | `PaymentCancellationIT.guardBlocksCreateAndAuthorize` | pass |
| Authorization cannot bypass the guard | `PaymentCancellationIT.guardBlocksAuthorization` | pass |
| `CREATED → FAILED`, no ledger entries | `PaymentCancellationIT.createdPaymentFails` | pass |
| `AUTHORIZED → VOIDED` once | `PaymentCancellationIT.authorizedPaymentIsVoidedOnce` | pass |
| Duplicate cancellation does not void twice | `PaymentCancellationIT.authorizedPaymentIsVoidedOnce` | pass |
| Captured payment produces a conflict, not a reversal | `PaymentCancellationIT.capturedPaymentProducesConflict` | pass |
| Tampered signature writes no guard | `PaymentCancellationIT.invalidSignatureIsRejected` | pass |
| Commit then lost acknowledgement | `PaymentCancellationIT.commitBeforeDeleteIsAbsorbedOnRedelivery` | pass |
| Cancellation before `TripRequested` | `DispatchCancellationIT.cancellationBeforeRequestLeavesTombstone` | pass |
| Reservation released: driver, assignment, inbox | `DispatchCancellationIT.assignedReservationIsReleased` | pass |
| Revision and availability index restored | `DispatchCancellationIT.assignedReservationIsReleased` | pass |
| Cancellation wins the reservation race | `DispatchCancellationIT.cancellationWinsRace` | pass |
| `ACCEPTED` never releases an occupied driver | `DispatchCancellationIT.acceptedAssignmentIsNotReleased` | pass |
| Duplicate cancellation is idempotent | `DispatchCancellationIT.duplicateCancellationIsIdempotent` | pass |
| Tombstone survives a new request | `DispatchCancellationIT.tombstoneSurvivesANewRequest` | pass |
| Assigned ride cancelled over HTTP: driver released, assignment cancelled, payment voided, no capture journal | `M4_3EndToEndIT.assignedRideCancellation` | pass |
| Trip cancelled before assignment: never paid, whichever way the race lands | `M4_3EndToEndIT.cancellationBeforeAssignment` | pass |

## 6. Known limitations

* **ElasticMQ has no DLQ redrive API.** `maxReceiveCount` and the redrive policy
  work, so poison messages do land in `<queue>-dlq`, but there is no local
  equivalent of `StartMessageMoveTask`; a redrive test performs the operator's
  move explicitly and verifies the body byte-for-byte.
* **`LocalFakePaymentGateway` has no "void fails" token.** Its void path always
  approves, so `VOID_DECLINED` is exercised only at the handler level, not
  end-to-end. A declined void is therefore *implemented but not proven over
  HTTP*.
* **No reconciliation job.** A cancellation whose payment never appears leaves
  `NO_PAYMENT`; the guard stops future money, but nothing revisits the row after
  a long delay.
* The Dispatch conflict outcomes (`CONFLICT_IN_PROGRESS`) are recorded but there
  is no operator endpoint yet to act on them.
