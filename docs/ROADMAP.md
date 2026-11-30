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

**Deliberately deferred to milestone 4**

* Trip Service ↔ Dispatch wiring. The services are independent today: the Trip
  Service does not call the internal dispatch API and no SQS events are published
  (the requirement reserved SQS integration for M4). The integration point is
  `POST /internal/v1/dispatch/assignments` with the trip id, which is already
  idempotent per trip — exactly what an event consumer needs.
* Service-to-service authentication for the `/internal` namespace.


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
