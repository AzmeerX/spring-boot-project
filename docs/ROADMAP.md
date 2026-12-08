# Raahi — Roadmap

Each milestone is independently shippable, adding exactly one service plus the
integration work it needs. Nothing is built ahead of its milestone.

---

## Milestone 1 — Trip Service foundation ✅ DONE

**Delivered**

* Repository structure, Docker Compose stack (PostgreSQL 16, DynamoDB Local,
  ElasticMQ), Java 8 + Spring Boot 2.7.18 build inside Docker.
* Trip Service: `POST /api/v1/trips`, `GET /api/v1/trips/{id}`,
  `POST /api/v1/trips/{id}/cancel`.
* Haversine distance, configurable fare model, seven-state lifecycle with
  enforced transitions, Flyway migration, bean validation, one error contract.
* Unit tests (JUnit 5 + Mockito) and integration tests against real PostgreSQL.

**Explicitly out of scope for M1** — no driver assignment, no pricing
persistence beyond the estimate, no authentication, no events published yet.

---

## Milestone 2 — Dispatch Service ✅ DONE

**Delivered (independent service, `dispatch-service/`)**

* Driver aggregate in DynamoDB: `OFFLINE / AVAILABLE / RESERVED / ON_TRIP`, vehicle,
  live position, geohash cell, active trip.
* `POST /api/v1/drivers`, `GET /api/v1/drivers/{id}`,
  `PUT /api/v1/drivers/{id}/availability`, `PUT /api/v1/drivers/{id}/location`,
  `GET /api/v1/drivers/nearby`.
* Geospatial search: sparse GSI keyed by `AVAILABLE#<geohash5>`, cells derived from
  the search bounding box (neighbours included), exact Haversine filter, staleness
  window, deterministic ordering.
* Assignment: `POST /internal/v1/dispatch/assignments` plus
  `GET /{tripId}`, `/accept`, `/cancel`, `/complete`.
* Atomic reservation with `TransactWriteItems` (driver conditional update +
  assignment conditional put); duplicate-request replay; conflict detection.
* Concurrency proven against DynamoDB Local: 8 trips racing for one driver, 8
  duplicate requests for one trip, two drivers/two trips.
* Tables and the availability index created automatically at startup, idempotently.
* Verified on this machine: 129 unit tests and 49 integration tests pass
  (`mvn verify` against DynamoDB Local); `./scripts/smoke-test.sh` covers both
  services and passes against the running stack.
* Driver writes carry a revision guard (`RevisionGuard`): every update is
  conditional on the revision the caller read, including the driver leg of
  accept / cancel / complete, so concurrent availability, location and dispatch
  writes cannot overwrite each other with stale state.
* Location-vs-cancel and location-vs-completion races are covered in both
  orders against DynamoDB Local (`DriverTransitionRaceIT`), plus lifecycle
  contention over HTTP (`LifecycleContentionIT`).

**Deliberately deferred to milestone 4** (delivered in 4.1 except where noted)

* Trip Service ↔ Dispatch wiring — **delivered in M4.1** over SQS events with an
  outbox/inbox, instead of the synchronous `/internal` call.
* Service-to-service authentication for the `/internal` namespace — still
  delivered in M4.3 as a cancellation guard table (`payment_trip_cancellations`)
  plus durable conflict records, not as a silent reversal.

### Milestone 4.3 — cancellation and distributed failure recovery (implemented)

* `TripCancelled` (schema v6) is written to `trip_outbox` in the same transaction
  as the trip's own cancellation, and fanned out to Dispatch and Payment.
* Dispatch keeps a tombstone per cancelled trip (`raahi-dispatch-cancellations`),
  releases an `ASSIGNED` reservation atomically (driver revision, availability
  index, assignment, inbox) and refuses to release an `ACCEPTED` driver.
* Payment keeps a guard per cancelled trip (`payment_trip_cancellations`), refuses
  creation and authorization afterwards, fails `CREATED` payments and voids
  `AUTHORIZED` ones through the provider abstraction. Captured money is never
  reversed automatically; a durable conflict is recorded instead.
* Verified by `DispatchCancellationIT` (6), `PaymentCancellationIT` (8) and
  `M4_3EndToEndIT` (2 scenarios). See `docs/M4_3_CANCELLATION_RECOVERY.md`.

### Milestone 4.4B — operator tooling (implemented)

* `/ops/v1` on Payment and Dispatch, behind the same signed-request filter as
  `/internal/**`, with `X-Raahi-Actor` and an append-only `ops_audit` trail.
* Payment conflict view, bounded reconciliation (atomic claim, same provider
  reference, 3 attempts), and externally confirmed resolutions that can never
  post a ledger entry.
* Dispatch incidents for cancellations that must not release an occupant.
* DLQ inspection and controlled replay: signature verified before republishing,
  exact bytes preserved, DLQ copy deleted only after the publish succeeded, and
  repeated messages quarantined instead of looped.
* Verified by `PaymentOpsIT` (6) and `DispatchIncidentIT` (2).

### Deferred beyond 4.4B

* Reconciliation job for `NO_PAYMENT` guards and operator endpoints for the
  dispatch/payment conflict records.
* The `/internal` service-to-service auth still pending (M4.4).

### Milestone 4.4C — observability and monitoring (implemented)

* One correlation id per ride: accepted or generated at the HTTP edge, validated
  (`^[A-Za-z0-9._-]{8,64}$`), echoed in `X-Correlation-ID`, written into every
  event envelope, and restored into the MDC when a consumer handles a message.
  `causationId` is tracked separately. MDC is cleared before and after every
  message so pooled threads cannot cross-attribute log lines.
* One JSON object per line on stdout in all three services: timestamp, level,
  service, logger, thread, correlationId, causationId, eventId, eventType,
  aggregateId, operation, outcome, message, exception. A `text-logs` profile
  provides a human-readable console.
* Micrometer meters on `/actuator/prometheus`: outbox pending/published/
  failures/retries, consumer consumed/failed/invalid/duplicates, queue and DLQ
  depth, dispatch searches/no-driver/assignment/reservation conflicts, payment
  operations by bounded outcome, reconciliation backlog and outstanding
  conflicts, trip created/completed/cancelled/dispatch outcomes. No business id
  is ever a label.
* Health groups separate liveness (process only) from readiness (db, DynamoDB,
  messaging); Docker checks liveness so a queue outage cannot restart-loop a
  container. `/actuator/metrics` and `/actuator/prometheus` need a management
  bearer token; health and info stay open.
* Prometheus and Grafana under an optional `observability` profile, with a
  provisioned Raahi dashboard (health, HTTP throughput/latency, event
  throughput, outbox backlog, DLQ depth, duplicates, retries, dispatch,
  payment conflicts, trip lifecycle, JVM).
* Verified by unit tests (correlation filter, JSON layout, MDC), integration
  tests in all three services (Prometheus endpoint, health groups, DLQ gauge,
  correlation through TripRequested/DriverAssigned/TripCompleted/TripCancelled)
  and the full regression suite. See `docs/M4_4C_OBSERVABILITY.md`.

### Milestone 4.5 — performance, resilience and readiness (implemented)

* Eight k6 scenarios (trips, nearby, drivers, dispatch, payments, capture,
  full lifecycle, cancellation) at 1/5/10/25 virtual users, with raw summaries,
  docker stats, DB session counts and Prometheus snapshots.
* Measured baseline: synchronous paths 600–1200 req/s at 25 VUs with p95 under
  100 ms; asynchronous pipeline 15–20 events/s, DynamoDB-bound.
* One measurement-driven optimization: the outbox publisher drains up to ten
  pages per tick instead of one, roughly doubling publish throughput (~40 to
  ~80 events/s) and keeping per-event logs out of the hot path. A multi-page
  consumer poll was measured at 15 events/s versus 20 events/s and removed.
* Financial invariants checked in PostgreSQL: no duplicate capture journals, no
  unbalanced journals, no refund above capture, ledger updates rejected.
* Ten controlled failure drills (service/broker/DB restarts, queued work,
  backlog drain, monitoring restart) with measured recovery.
* Security review and final architecture review, including the per-instance
  replay-cache limitation. See `docs/M4_5_PERFORMANCE_AND_RESILIENCE.md` and
  `docs/FINAL_ARCHITECTURE_REVIEW.md`.


---

## Milestone 3 — Payment Service ✅ DONE

Goal: a completed trip produces an auditable payment.

**Delivered (`payment-service/`, own `payment` schema in the shared PostgreSQL)**

* Payment aggregate with a strict lifecycle: `CREATED / AUTHORIZED / CAPTURED /
  PARTIALLY_REFUNDED / REFUNDED / VOIDED / FAILED`, transitions centralised in
  `PaymentStatus.allowedNext()`; illegal moves are 409.
* Provider boundary (`PaymentGateway`) with a deterministic in-process fake
  (`LocalFakePaymentGateway`): approve, decline, capture failure, timeout and
  "timeout then approved on retry". No network, no card data.
* Double-entry ledger (`ledger_accounts`, `ledger_journals`, `ledger_entries`):
  balanced journals, append-only (UPDATE/DELETE rejected by trigger), deferred
  balance check at commit, one journal per operation.
* Capture splits the gross into driver payable and platform commission (15% by
  default, configurable); refunds reverse the split proportionally with
  cumulative rounding, so a full refund reverses the capture to the cent.
* Every mutating endpoint requires `Idempotency-Key`, backed by PostgreSQL
  (`payment_operations`) storing the exact response; concurrent duplicates
  serialise on the unique index, and replays are marked with a header.
* Concurrency: `SELECT ... FOR UPDATE` on the payment row before reserving the
  key (this ordering avoids the FK/`FOR UPDATE` deadlock found by the tests),
  refund reservations, unique constraints.
* Tests against real PostgreSQL 16: lifecycle, declines, double capture, void,
  partial/full/over refunds, ledger balance and immutability, idempotent
  replay/mismatch, timeout recovery, concurrent capture/refund/create.

**Deliberately deferred to milestone 4**

* Trip → Payment wiring (HTTP call or SQS event on `trip.completed`).
* Authentication on the payment API; provider webhooks; settlement
  reconciliation; a sweeper for abandoned idempotency keys.

---

## Milestone 4.1 — Reliable Trip ↔ Dispatch messaging ✅ DONE

Goal: a trip created over HTTP ends up `DRIVER_ASSIGNED` without the two services
sharing storage or calling each other synchronously.

**Delivered**

* `V3__create_outbox_and_inbox.sql`: `trip_outbox` (one row per event, signed
  envelope stored before sending) and `trip_inbox` (primary key `event_id`,
  unique `(aggregate_id, aggregate_version)`), plus the dispatch projection
  columns on `trips`.
* Trip Service publishes `TripRequested` in the same PostgreSQL transaction as
  the trip insert; a scheduled `OutboxPublisher` claims rows with
  `FOR UPDATE SKIP LOCKED` and a lease, sends, then marks published. A crash
  between send and mark republishes the identical bytes (same `eventId`).
* Dispatch Service consumes `TripRequested`: HMAC verification, contract
  validation, inbox check, then one `TransactWriteItems` covering the driver
  reservation, the assignment, the dispatch inbox and the `DriverAssigned`
  outbox item. No candidate produces `DispatchUnavailable`, also atomic.
* `DispatchOutboxRelay` publishes `DriverAssigned` / `DispatchUnavailable` to
  `raahi-trip-events` with the same lease-and-retry contract.
* Trip Service consumes those events: inbox claim + state change in one
  transaction, message deleted only after commit.
* HMAC-SHA256 over a canonical signing string, implemented independently in both
  services, pinned by a shared test vector (`9ed13ff2…b0f8`) that both sides
  assert.
* Failure taxonomy: bad signature, malformed payload, unknown schema, unknown
  aggregate and contradicting versions are never acknowledged; they retry and are
  dead-lettered. Duplicates and replays are acknowledged without a state change.
* Queues (ElasticMQ, declared in `docker/elasticmq/elasticmq.conf`, each with a
  DLQ): `raahi-dispatch-commands` + `-dlq`, `raahi-trip-events` + `-dlq`, plus
  `-test` variants used only by the integration suites.
* Integration tests drive real PostgreSQL, real DynamoDB Local and real
  ElasticMQ: outbox atomicity and rollback, publish, publisher crash after send,
  concurrent publishers, duplicate delivery, atomic dispatch transaction,
  `DispatchUnavailable`, consumer crash before commit, consumer crash after
  commit before delete, stale/out-of-order versions, invalid HMAC, malformed
  payload, unknown schema, DLQ parking and redrive, and the full
  HTTP → SQS → DynamoDB → SQS → HTTP workflow.

**Known limitation:** ElasticMQ implements the dead-letter *policy* but exposes no
redrive API, so redrive is performed explicitly in the test (read the dead
message, re-send the corrected event, delete the DLQ entry) rather than through a
broker-managed operation.

---

## Milestone 4.2 — Automated payment capture ✅ DONE

Goal: a completed ride captures its authorized payment with no operator in the
loop.

**Delivered**

* Dispatch publishes `AssignmentAccepted` and `AssignmentCompleted` **inside the
  same `TransactWriteItems`** as the driver/assignment change, so a completion
  cannot be persisted without its event (or the reverse).
* Trip consumes both, applying only legal lifecycle steps
  (`DRIVER_ASSIGNED → DRIVER_ARRIVING → IN_PROGRESS → COMPLETED`) and writing
  `TripCompleted` in the same PostgreSQL transaction as the trip update and the
  inbox row.
* Trip's outbox routes by event type: trip lifecycle to `raahi-dispatch-commands`,
  `TripCompleted` to `raahi-payment-commands`.
* Payment consumes `TripCompleted`: verifies HMAC and the contract, checks the
  payment is AUTHORIZED for that trip, amount and currency, calls the provider
  **outside** the transaction, then commits inbox + payment + journal + ledger +
  operation row together and only then deletes the message.
* Capture recovery: the provider reference is derived from the payment id, so a
  retry after a crash is the same provider operation; the fake replays its result.
* One capture per trip is enforced three ways: payment status, the inbox unique
  `(trip_id, event_type)`, and `uq_ledger_journals_operation (CAPTURE, payment)`.
* Verified: 3 dispatch completion-event ITs, 3 trip completion ITs, 8 payment
  capture ITs, plus a full HTTP→SQS→DynamoDB→SQS→PostgreSQL→SQS→PostgreSQL
  end-to-end test that never calls `/capture`.

**Known limitation:** `PaymentCaptured` is not emitted (no consumer yet), and
ElasticMQ still has no redrive API.

---

## Milestone 4.3 — Production hardening (partly delivered)

* **Idempotency keys** on `POST /api/v1/trips` (header + persisted key table). — **delivered in M1**
* **AuthN/AuthZ**: rider identity comes from a signed JWT instead of the body;
  `riderId` is never trusted from the payload. — still pending
* **Observability**: Micrometer + Prometheus, structured JSON logs with a
  correlation id propagated across HTTP and SQS. — **delivered in M4.4C**
* **Resilience**: optimistic-locking retry policy, circuit breaker around the
  provider adapter, queue back-pressure metrics. — partly delivered (retries,
  conflict handling); a circuit breaker is still pending
* **Performance**: index review with `EXPLAIN ANALYZE` on the hot paths; load
  test with k6 or Gatling against the compose stack. — pending
* **CI**: GitHub Actions running `mvn verify` against service containers. — pending
* **Contracts**: OpenAPI 3 spec generated from the controllers, plus a
  consumer-driven contract test between Trip and Dispatch. — pending

---

## Deliberate non-goals

* Real AWS resources, real payment provider, or any paid service.
* Kubernetes in the local loop — Compose is sufficient and reproducible here.
* Event sourcing the trip aggregate: the state machine plus an outbox covers the
  requirements without the operational cost.
* Micro-frontends / mobile clients — this repository is backend-only.
