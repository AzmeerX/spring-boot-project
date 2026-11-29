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

## Milestone 2 — Dispatch Service

Goal: a requested trip can actually be matched to a nearby driver.

**Service**

* Driver aggregate: `id`, `status` (OFFLINE/AVAILABLE/ON_TRIP), vehicle type,
  rating.
* Driver location ingestion: `PUT /api/v1/drivers/{id}/location` (lat, lon,
  timestamp) written to DynamoDB (partition `driverId`, GSI/TTL for staleness).
* `POST /api/v1/drivers/{id}/availability` — go online/offline.
* Matching: candidate search by geohash cell + neighbours, filter by vehicle
  type and status, score by ETA (Haversine / configurable speed), return the
  best candidate.

**Trip Service changes**

* Consume `dispatch-commands`; on `trip.driver-assigned` move
  `REQUESTED → MATCHING → DRIVER_ASSIGNED` through the existing state machine.
* Publish `trip.requested` to `trip-events` — via a **transactional outbox**
  table polled by a scheduler, so a publish failure cannot desynchronise state.
* `POST /api/v1/trips/{id}/assign` (internal) or event-only assignment —
  decided by whether Dispatch owns the write.

**Infrastructure**

* DynamoDB table created by an init job (`driver-locations`, `driverId` PK,
  TTL attribute `expiresAt`).
* ElasticMQ queue consumers with explicit DLQ handling and idempotent handlers.

**Tests**

* Geohash neighbour search correctness (unit), matching scoring (unit),
  end-to-end request → assigned over the emulated queue (integration).
* Concurrency: two riders cannot be assigned the same driver (conditional
  DynamoDB write + test).

---

## Milestone 3 — Payment Service

Goal: a completed trip produces an auditable payment.

**Service**

* Payment aggregate: `id`, `tripId`, `riderId`, `amount`, `currency`, `status`
  (PENDING/AUTHORIZED/CAPTURED/FAILED/REFUNDED), provider reference.
* Double-entry ledger: every state change writes balanced debit/credit rows;
  the ledger sums to zero per transaction (property-based test).
* `POST /api/v1/payments` (idempotent on a client-supplied key),
  `GET /api/v1/payments/{id}`, `POST /api/v1/payments/{id}/refund`.
* Mock payment provider adapter with deterministic failure modes (timeout,
  decline, duplicate) so retry behaviour is testable without a real PSP.

**Trip Service changes**

* Publish `trip.completed` with the fare snapshot; Payment consumes it.
* Nothing in the Trip Service reads the ledger — the boundary stays clean.

---

## Milestone 4 — Production hardening

* **Idempotency keys** on `POST /api/v1/trips` (header + persisted key table).
* **AuthN/AuthZ**: rider identity comes from a signed JWT instead of the body;
  `riderId` is never trusted from the payload.
* **Observability**: Micrometer + Prometheus, structured JSON logs with a
  correlation id propagated across HTTP and SQS.
* **Resilience**: optimistic-locking retry policy, circuit breaker around the
  provider adapter, queue back-pressure metrics.
* **Performance**: index review with `EXPLAIN ANALYZE` on the hot paths; load
  test with k6 or Gatling against the compose stack.
* **CI**: GitHub Actions running `mvn verify` against service containers.
* **Contracts**: OpenAPI 3 spec generated from the controllers, plus a
  consumer-driven contract test between Trip and Dispatch.

---

## Deliberate non-goals

* Real AWS resources, real payment provider, or any paid service.
* Kubernetes in the local loop — Compose is sufficient and reproducible here.
* Event sourcing the trip aggregate: the state machine plus an outbox covers the
  requirements without the operational cost.
* Micro-frontends / mobile clients — this repository is backend-only.
