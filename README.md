# Raahi — Ride-Hailing Backend

A production-quality ride-hailing backend, built one service at a time.

**Milestone 1 (this milestone): the Trip Service**, plus the local
infrastructure the Dispatch and Payment services will plug into.

Everything runs on your machine, in Docker, for free: no AWS account, no cloud
hosting, no paid APIs, no external databases.

---

## Table of contents

1. [What is implemented](#what-is-implemented)
2. [Technology](#technology)
3. [Prerequisites](#prerequisites)
4. [Quick start](#quick-start)
5. [Verify it works](#verify-it-works)
6. [API reference](#api-reference)
7. [Running the tests](#running-the-tests)
8. [Configuration](#configuration)
9. [Project layout](#project-layout)
10. [Design highlights](#design-highlights)
11. [Troubleshooting](#troubleshooting)
12. [Known limitations](#known-limitations)
13. [Next milestone](#next-milestone)

---

## What is implemented

| Service | Endpoints | Notes |
|---|---|---|
| Trip (8080) | `POST/GET /api/v1/trips`, `POST /api/v1/trips/{id}/cancel` | fare estimate, lifecycle, idempotent creation |
| Dispatch (8081) | `/api/v1/drivers`, `/api/v1/drivers/nearby`, `/internal/v1/dispatch/assignments…` | geohash index, atomic reservation, revision guard |
| Payment (8082) | `/api/v1/payments` (+ authorize/capture/void/refund/ledger) | lifecycle, PG idempotency, double-entry ledger |

Infrastructure running locally:

* **PostgreSQL 16** — system of record for Trip (`public` schema) and Payment
  (`payment` schema), persistent volume, `pg_isready` health check.
* **DynamoDB Local** — hot/geo store for driver locations and assignments, on-disk persistence.
* **ElasticMQ** — SQS-compatible queues with a dead-letter queue each:
  `raahi-dispatch-commands` (Trip → Dispatch), `raahi-trip-events`
  (Dispatch → Trip) and `raahi-payment-commands` (reserved for 4.2).
* **Trip, Dispatch and Payment services** — Java 8 / Spring Boot 2.7.18, built and
  run by Maven inside Docker.
* **Reliable messaging (M4.1)** — transactional outbox + inbox on both sides,
  HMAC-signed envelopes, at-least-once delivery with consumer-side deduplication.
  `POST /api/v1/trips` now ends with `DRIVER_ASSIGNED` without either service
  calling the other.
* **Automated payment capture (M4.2)** — completing the ride emits
  `AssignmentCompleted`, the Trip Service completes the trip and emits
  `TripCompleted`, and the Payment Service captures the authorized payment by
  itself. Exactly one capture and one balanced ledger journal per trip.
* **Operator tooling (M4.4B)** — `/ops/v1` exposes unresolved payment
  conflicts, reconciliation with bounded retries, dispatch incidents, the audit
  trail and controlled DLQ replay. Every action is signed, attributed to
  `X-Raahi-Actor`, and recorded in `ops_audit`. Captured money can only be
  referred to the refund workflow — no endpoint can reverse it. See
  [docs/M4_4B_OPERATOR_TOOLING.md](docs/M4_4B_OPERATOR_TOOLING.md).
* **Observability (M4.4C)** — one correlation id per ride, carried in
  `X-Correlation-ID`, through every event envelope and into every log line.
  All services emit one JSON object per line; Micrometer exposes business and
  messaging meters on `/actuator/prometheus`, with liveness/readiness groups and
  a protected management surface. Prometheus + Grafana run under an optional
  `observability` profile with a provisioned Raahi dashboard. See
  [docs/M4_4C_OBSERVABILITY.md](docs/M4_4C_OBSERVABILITY.md).
* **Performance and resilience (M4.5)** — eight k6 scenarios measured at 1, 5,
  10 and 25 virtual users on this machine, one measured bottleneck fixed, and ten
  controlled failure drills. Synchronous paths reached 600–1200 req/s with p95
  under 100 ms; the asynchronous pipeline is DynamoDB-bound at ~15–20 events/s.
  See [docs/M4_5_PERFORMANCE_AND_RESILIENCE.md](docs/M4_5_PERFORMANCE_AND_RESILIENCE.md)
  and [docs/FINAL_ARCHITECTURE_REVIEW.md](docs/FINAL_ARCHITECTURE_REVIEW.md).

> **Internal authentication (M4.4)** — `/internal/**` and `/ops/**` require an
> HMAC-signed request: `X-Raahi-Timestamp`, `X-Raahi-Nonce` and
> `X-Raahi-Signature`. Unsigned calls get `401`, a reused nonce or an old
> timestamp gets `403`. The public API is unchanged. See
> [docs/ARCHITECTURE.md §16](docs/ARCHITECTURE.md). The secret comes from
> `RAAHI_INTERNAL_AUTH_SECRET`; enabling authentication without a secret fails
> startup rather than running open.

* **Cancellation and compensation (M4.3)** — cancelling a trip emits
  `TripCancelled`, which releases the reserved driver in Dispatch and stops the
  payment in Payment. A trip cancelled before dispatch leaves a tombstone so a
  late `TripRequested` cannot reserve anyone; an `ACCEPTED` driver is never
  released by an ordinary cancellation, and captured money is never reversed
  automatically — both produce durable conflict records instead.

---

## Technology

| Concern | Choice | Version |
|---|---|---|
| Language | Java | 8 (`1.8`) |
| Framework | Spring Boot (web, data-jpa, validation, actuator) | 2.7.18 |
| Build | Maven (`maven:3.9.9-eclipse-temurin-8` in Docker) | 3.9.9 |
| Database | PostgreSQL | 16 (alpine) |
| Migrations | Flyway | 9.22.3 (last line supporting Java 8) |
| NoSQL (local) | DynamoDB Local | `latest` |
| Messaging (local) | ElasticMQ (SQS API) | `elasticmq-native` |
| Tests | JUnit 5 + Mockito + AssertJ, Spring `MockMvc`, `TestRestTemplate` | Boot-managed |
| Metrics | Micrometer + Spring Boot Actuator (Prometheus registry) | Boot-managed |
| Monitoring (local) | Prometheus + Grafana (optional `observability` profile) | 2.51 / 10.4 |
| Orchestration | Docker Compose | v2 |

---

## Prerequisites

* **Docker Desktop** (or Docker Engine + Compose v2) with the daemon running.
* That is all. **Java and Maven are not required on the host** — the build and
  the tests run in containers.
* Optional: `curl` for the smoke test, Postman for the included collection.

Ports used on the host (all overridable in `.env`):
`8080` (trip-service), `5432` (postgres), `8000` (dynamodb), `9324`/`9325` (elasticmq).

---

## Quick start

```bash
# from the repository root
docker compose up --build
```

Wait for `raahi-trip-service` to become healthy, then the API is at
<http://localhost:8080>.

```bash
docker compose ps                      # every service should be "healthy"
curl http://localhost:8080/actuator/health
```

Detached mode and logs:

```bash
docker compose up --build -d
docker compose logs -f trip-service
```

Stop:

```bash
docker compose down          # keeps data
docker compose down -v       # also deletes volumes (database + Maven cache)
```

### Changing configuration

```bash
cp .env.example .env         # edit ports, credentials, fare rates
docker compose up --build
```

`docker compose up` works without a `.env` file: every value has a default in
`docker-compose.yml`.

---

## Verify it works

```bash
./scripts/smoke-test.sh
```

The script exercises the health endpoint, a full create → read → cancel cycle,
a second cancellation (expects 409) and two validation failures (expects 400 and
404), then the dispatch flow: driver registration, nearby search, assignment,
replay (200 + `X-Assignment-Replayed`), conflicting request (409), the reserved
driver disappearing from search, cancel, the driver reappearing, and the radius
and unknown-driver rejections. It prints each request and response and exits
non-zero on the first unexpected status. `SKIP_DISPATCH=1` restricts it to the
Trip Service when only that container is running.

### Recorded run (Milestone 1, on this machine)

Stack: `docker compose up --build -d` — four containers healthy
(`raahi-postgres`, `raahi-dynamodb`, `raahi-elasticmq`, `raahi-trip-service`).

```
GET /actuator/health                        -> 200 {"status":"UP","groups":["liveness","readiness"]}

POST /api/v1/trips                          -> 201, Location: http://localhost:8080/api/v1/trips/9116dac1-...
{"id":"9116dac1-59c8-4391-85d0-f17dc9f05383","riderId":"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11",
 "status":"REQUESTED","pickup":{"latitude":25.080000,"longitude":55.140000},
 "dropoff":{"latitude":25.253174,"longitude":55.365673},"distanceKm":29.78,
 "estimatedDurationMinutes":71.5,"fare":{"amount":35.06,"currency":"AED"},
 "requestedAt":"2026-11-29T07:32:38.480Z","updatedAt":"2026-11-29T07:32:38.480Z",
 "allowedNextStatuses":["MATCHING","CANCELLED"]}

GET /api/v1/trips/{id}                      -> 200, status REQUESTED (same trip)

POST /api/v1/trips/{id}/cancel              -> 200
 "status":"CANCELLED","cancelledAt":"2026-11-29T07:32:47.518Z",
 "cancellationReason":"Rider changed plans","allowedNextStatuses":[]

POST /api/v1/trips/{id}/cancel  (again)     -> 409
{"code":"INVALID_TRIP_STATE","message":"Trip 9116dac1-... is already CANCELLED;
 allowed next statuses are []","path":"/api/v1/trips/9116dac1-.../cancel"}

POST /api/v1/trips  (lat 91, lon 181)       -> 400 VALIDATION_FAILED
 "fieldErrors":[{"field":"dropoffLongitude","message":"must be less than or equal to 180"},
                {"field":"pickupLatitude","message":"must be less than or equal to 90"}]

POST /api/v1/trips  (only pickupLatitude)   -> 400 VALIDATION_FAILED, 4 missing fields listed

POST /api/v1/trips  (pickup == dropoff)     -> 400 INVALID_TRIP_REQUEST
 "Pickup and dropoff locations must be different"

GET /api/v1/trips/00000000-0000-0000-0000-000000000000 -> 404 TRIP_NOT_FOUND

GET /api/v1/trips/not-a-uuid                -> 400 INVALID_PARAMETER (not a 500)
```

Persisted state after the run:

```
flyway_schema_history:  version 1 | create trips table | success = t
trips: id=9116dac1-..., status=CANCELLED, distance_km=29.78, fare_amount=35.06,
       currency=AED, requested_at=2026-11-29 07:32:38.48,
       cancelled_at=2026-11-29 07:32:47.518, version=1
```

Infrastructure checks:

```
ElasticMQ  GET /?Action=ListQueues -> 6 queues: trip-events, dispatch-commands,
           payment-commands (+ -dlq each)
DynamoDB   POST ListTables          -> {"TableNames":[]}   (reachable; tables arrive in M2)
```

### Recorded run (Milestone 2, on this machine)

Stack: `docker compose up --build -d` — five containers healthy (adds
`raahi-dispatch-service` on port 8081). Sections 8–18 of `./scripts/smoke-test.sh`
against it:

```
GET  /actuator/health (8081)                 -> 200 {"status":"UP"}

POST /api/v1/drivers                         -> 201
 {"driverId":"47657ed8-...","status":"AVAILABLE","geoCell":"thq93",
  "location":{"latitude":24.137500,"longitude":54.225842},
  "locationUpdatedAt":"2026-11-29T17:24:59.347Z"}

GET  /api/v1/drivers/nearby?radiusKm=2       -> 200, the new driver first, distanceKm 0.000

POST /internal/v1/dispatch/assignments       -> 201 ASSIGNED, driver 47657ed8-..., distanceKm 0.000

POST .../assignments (identical body)        -> 200, X-Assignment-Replayed: true

POST .../assignments (same trip, pickup +0.05) -> 409 ASSIGNMENT_CONFLICT

GET  /api/v1/drivers/nearby (driver reserved) -> 200 []

GET  .../assignments/{tripId}                -> 200 ASSIGNED

POST .../assignments/{tripId}/cancel         -> 200 CANCELLED, driver AVAILABLE again

GET  /api/v1/drivers/nearby                  -> 200, the driver is dispatchable again

GET  /api/v1/drivers/nearby?radiusKm=50      -> 400 INVALID_REQUEST "radiusKm must not exceed 10 km"

GET  /api/v1/drivers/{unknown}               -> 404 DRIVER_NOT_FOUND
```

Manual check — see [API reference](#api-reference) for request bodies:

```bash
# create
curl -i -X POST http://localhost:8080/api/v1/trips \
  -H 'Content-Type: application/json' \
  -d '{"riderId":"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11",
       "pickupLatitude":25.080000,"pickupLongitude":55.140000,
       "dropoffLatitude":25.253174,"dropoffLongitude":55.365673}'
```

Postman: import `postman/Raahi-Trip-Service.postman_collection.json` (port 8080)
and `postman/Raahi-Dispatch-Service.postman_collection.json` (port 8081). Each
"create" request stores the new id in a collection variable, so the follow-up
requests work without copy/paste.

---

## API reference

Base path: `/api/v1`. All requests and responses are `application/json`.
All timestamps are UTC ISO-8601 (`2026-11-28T16:02:11Z`). Identifiers are UUIDs.

### `POST /api/v1/trips` — request a ride

| Field | Type | Rules |
|---|---|---|
| `riderId` | UUID | required |
| `pickupLatitude` | decimal | required, −90 … 90, max 6 decimals |
| `pickupLongitude` | decimal | required, −180 … 180, max 6 decimals |
| `dropoffLatitude` | decimal | required, −90 … 90, max 6 decimals |
| `dropoffLongitude` | decimal | required, −180 … 180, max 6 decimals |

Responses: **201** with a `Location` header; **400** `VALIDATION_FAILED`
(field errors per field), `INVALID_PAYLOAD` (malformed JSON, unknown property),
or `INVALID_TRIP_REQUEST` (pickup identical to dropoff).

**Optional `Idempotency-Key` header** (max 255 characters) makes the call safe to
retry:

| Situation | Result |
|---|---|
| key + same payload as before | **201** with the *original* trip, `X-Idempotency-Replayed: true`, no new row |
| key + different payload | **409** `IDEMPOTENCY_KEY_CONFLICT` (a key identifies one request, not a channel) |
| same key sent concurrently | exactly one trip is created; every caller receives that trip, one without the replay header and the rest with it |
| no key | normal behaviour: each request creates its own trip |

```bash
curl -i -X POST http://localhost:8080/api/v1/trips \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 4d0f8c1e-2c3a-4b5d-9e6f-7a8b9c0d1e2f' \
  -d '{"riderId":"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11", ... }'
```

Keys are persisted in PostgreSQL (`idempotency_keys`), so a replay still works
after a restart or against a second instance. Keys are trimmed, and equivalent
decimal spellings of the same coordinates (`25.080000` vs `25.08`) hash to the
same fingerprint — a retry with reformatted numbers is a replay, not a conflict.

### `GET /api/v1/trips/{id}` — retrieve a trip

**200** with the trip; **400** `INVALID_PARAMETER` for a non-UUID id;
**404** `TRIP_NOT_FOUND`.

### `POST /api/v1/trips/{id}/cancel` — cancel a trip

Body is optional: `{"reason": "..."}` (max 255 chars) is stored when supplied.
**200** with the updated trip; **404** `TRIP_NOT_FOUND`;
**409** `INVALID_TRIP_STATE` when the lifecycle does not allow cancelling
(e.g. already cancelled, or completed).

### Trip lifecycle

```
REQUESTED → MATCHING → DRIVER_ASSIGNED → DRIVER_ARRIVING → IN_PROGRESS → COMPLETED
     ↘          ↘              ↘                 ↘
      └──────────┴──────────────┴─────────────────┴──→ CANCELLED
```

`COMPLETED` and `CANCELLED` are terminal. Cancellation is possible up to and
including `DRIVER_ARRIVING`; once a ride is `IN_PROGRESS` it must run to
`COMPLETED`. The response's `allowedNextStatuses` tells a client what is legal
right now, so the lifecycle is not duplicated in UI code.

### Trip representation

```json
{
  "id": "8f14e45f-ea3a-4c2d-9e3f-2b6a1d4c7e90",
  "riderId": "3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11",
  "status": "REQUESTED",
  "pickup":     { "latitude": 25.080000, "longitude": 55.140000 },
  "dropoff":    { "latitude": 25.253174, "longitude": 55.365673 },
  "distanceKm": 29.78,
  "estimatedDurationMinutes": 71.5,
  "fare": { "amount": 35.06, "currency": "AED" },
  "requestedAt": "2026-11-28T16:02:11.482Z",
  "updatedAt": "2026-11-28T16:02:11.482Z",
  "allowedNextStatuses": ["MATCHING", "CANCELLED"]
}
```

`cancelledAt` and `cancellationReason` appear only once a trip is cancelled.

### Error representation

Every failure uses one shape, with a stable machine-readable `code`:

```json
{
  "timestamp": "2026-11-28T16:02:11.482Z",
  "status": 400,
  "error": "Bad Request",
  "code": "VALIDATION_FAILED",
  "message": "Request validation failed",
  "path": "/api/v1/trips",
  "fieldErrors": [
    { "field": "pickupLatitude", "message": "must be less than or equal to 90" }
  ]
}
```

| Status | `code` | Meaning |
|---|---|---|
| 400 | `VALIDATION_FAILED` | bean validation failed, see `fieldErrors` |
| 400 | `INVALID_PAYLOAD` | body missing/malformed, or unknown property |
| 400 | `INVALID_PARAMETER` | path/query parameter failed to parse |
| 400 | `INVALID_TRIP_REQUEST` | valid shape, impossible request (same pickup/dropoff) |
| 404 | `TRIP_NOT_FOUND` | no trip with that id |
| 409 | `INVALID_TRIP_STATE` | lifecycle does not allow the transition |
| 409 | `CONCURRENT_MODIFICATION` | another request changed the trip first (`@Version` conflict); reload and retry |
| 409 | `IDEMPOTENCY_KEY_CONFLICT` | the idempotency key was already used for a different payload |
| 500 | `INTERNAL_ERROR` | unexpected server error (details logged, not returned) |

### How the fare is computed

```
distance  = haversine(pickup, dropoff)                        [km, 2 dp]
duration  = distance / average-speed-kmh * 60                 [min, 1 dp]
amount    = max(minimum-fare,
                base-fare + per-kilometer·distance + per-minute·duration)
```

Defaults (all configurable through `.env`): base `2.00`, per km `0.75`,
per minute `0.15`, minimum `3.50`, currency `AED`, average speed `25` km/h.
Monetary values are `BigDecimal` rounded once, half-up.

---

## Dispatch Service (Milestone 2)

`dispatch-service/` is an independent Spring Boot service on **port 8081**: driver
availability, live positions, geospatial search and the assignment of a driver to
a trip. It stores everything in **DynamoDB Local** and shares nothing with the Trip
Service except the HTTP boundary. It can be started on its own:

```bash
docker compose up --build dispatch-service
```

### Driver API (`/api/v1/drivers`)

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/v1/drivers` | register a driver (optionally with a position and initial status) |
| GET | `/api/v1/drivers/{driverId}` | retrieve a driver |
| PUT | `/api/v1/drivers/{driverId}/availability` | driver goes `AVAILABLE` or `OFFLINE` |
| PUT | `/api/v1/drivers/{driverId}/location` | report a position (optional `timestamp`) |
| GET | `/api/v1/drivers/nearby?latitude=&longitude=&radiusKm=` | AVAILABLE drivers inside the radius, nearest first |

```bash
# register an available driver
curl -i -X POST http://localhost:8081/api/v1/drivers \
  -H 'Content-Type: application/json' \
  -d '{"name":"Ayesha Khan",
       "vehicle":{"type":"SEDAN","model":"Toyota Camry","plateNumber":"DXB-12345","color":"White"},
       "latitude":25.081,"longitude":55.14,"status":"AVAILABLE"}'

# find drivers within 5 km of a pickup point
curl 'http://localhost:8081/api/v1/drivers/nearby?latitude=25.08&longitude=55.14&radiusKm=5'
```

A driver goes `OFFLINE`/`AVAILABLE` freely; `RESERVED` and `ON_TRIP` are
system-controlled and rejected by that endpoint (400). A reserved or on-trip driver
cannot go offline (409) — the trip would be left with nobody driving it.

### Internal dispatch API (`/internal/v1/dispatch/assignments`)

| Method | Path | Purpose |
|---|---|---|
| POST | `/internal/v1/dispatch/assignments` | reserve the nearest available driver for a trip |
| GET | `/{tripId}` | current assignment |
| POST | `/{tripId}/accept` | driver takes the trip: `RESERVED → ON_TRIP`, `ASSIGNED → ACCEPTED` |
| POST | `/{tripId}/cancel` | release an `ASSIGNED` reservation: driver back to `AVAILABLE` |
| POST | `/{tripId}/complete` | finish an `ACCEPTED` trip: driver back to `AVAILABLE` |

```bash
curl -i -X POST http://localhost:8081/internal/v1/dispatch/assignments \
  -H 'Content-Type: application/json' \
  -d '{"tripId":"22222222-2222-4222-8222-222222222222",
       "pickupLatitude":25.08,"pickupLongitude":55.14,"radiusKm":5}'
```

| Situation | Result |
|---|---|
| driver reserved | **201** with the assignment (driver, distance, `Location`) |
| same trip requested again, same details | **200** with the original assignment, `X-Assignment-Replayed: true` |
| same trip, different pickup/radius | **409** `ASSIGNMENT_CONFLICT` |
| no candidate could be reserved | **409** `NO_DRIVER_AVAILABLE` (states how many were tried) |

Assignment errors use the same `ApiError` shape as the Trip Service. Full schema,
the geohash index design and the transaction diagram are in
`docs/ARCHITECTURE.md` §11.

### Dispatch error codes

| Status | `code` | Meaning |
|---|---|---|
| 400 | `VALIDATION_FAILED` / `INVALID_PAYLOAD` / `INVALID_PARAMETER` | malformed request |
| 400 | `INVALID_REQUEST` | valid shape, invalid request (radius too large, no position to go online) |
| 404 | `DRIVER_NOT_FOUND` / `ASSIGNMENT_NOT_FOUND` | unknown id |
| 409 | `DRIVER_ALREADY_EXISTS` | id already registered |
| 409 | `INVALID_DRIVER_STATE` | e.g. going offline while reserved |
| 409 | `INVALID_ASSIGNMENT_STATE` | lifecycle does not allow the transition |
| 409 | `ASSIGNMENT_CONFLICT` | trip already assigned from a different request |
| 409 | `NO_DRIVER_AVAILABLE` | no candidate could be reserved |
| 409 | `CONCURRENT_UPDATE` | repeated optimistic write failure; retry |

---

## Payment Service (Milestone 3)

Independent service on port 8082, owning the `payment` schema of the same
PostgreSQL container. It never reads the Trip or Dispatch tables: `tripId`,
`riderId` and `driverId` are opaque references. Provider calls are simulated
locally; no card data, no network, no real money.

Design rationale: [`docs/PAYMENT_DESIGN.md`](docs/PAYMENT_DESIGN.md).

### Payment API (`/api/v1/payments`)

Every mutating request requires an `Idempotency-Key` header. Replays return the
original status and body with `Idempotency-Replayed: true`.

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/v1/payments` | create a payment for a trip (201, Location) |
| POST | `/api/v1/payments/{id}/authorize` | authorize with a provider token |
| POST | `/api/v1/payments/{id}/capture` | capture the full authorized amount |
| POST | `/api/v1/payments/{id}/void` | release an authorization |
| POST | `/api/v1/payments/{id}/refund` | partial or full refund with reason |
| GET | `/api/v1/payments/{id}` | current state and allowed next statuses |
| GET | `/api/v1/payments/{id}/ledger` | every journal with its entries and totals |

```bash
# create (1000.00 AED for a trip)
curl -i -X POST http://localhost:8082/api/v1/payments \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: create-1' \
  -d '{"tripId":"0b9e...","riderId":"3f0c...","driverId":"9a7b...",
       "amount":1000.00,"currency":"AED"}'

# authorize (token only — never a card number)
curl -i -X POST http://localhost:8082/api/v1/payments/$PAYMENT_ID/authorize \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: auth-1' \
  -d '{"paymentMethodToken":"tok_ok"}'

# capture, then partially refund 250.00
curl -i -X POST http://localhost:8082/api/v1/payments/$PAYMENT_ID/capture \
  -H 'Idempotency-Key: capture-1'
curl -i -X POST http://localhost:8082/api/v1/payments/$PAYMENT_ID/refund \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: refund-1' \
  -d '{"amount":250.00,"reason":"rider complaint"}'
```

Deterministic provider tokens for the local fake gateway:

| Token | Outcome |
|---|---|
| `tok_ok` | authorization approved |
| `tok_declined` | 402 `PAYMENT_DECLINED`, payment `FAILED` |
| `tok_timeout` | 502, payment unchanged, retry is safe |
| `tok_timeout_then_ok` | first call times out, retry (new key) is approved |
| `tok_capture_fails` | authorization approved, capture fails (402, `FAILED`) |

### Payment lifecycle

```
CREATED ──authorize──► AUTHORIZED ──capture──► CAPTURED ──refund──► PARTIALLY_REFUNDED
   │                        │                     │                        │
   └──decline──► FAILED     └──void──► VOIDED     └──refund (full)──► REFUNDED ◄┘
```

Illegal moves are `409 INVALID_PAYMENT_STATE`. A payment cannot be captured
twice, a voided authorization cannot be captured, and a fully refunded payment
cannot be refunded again.

### Ledger

Capture of 1,000.00 AED at 15% commission posts one balanced journal:

```
DEBIT  PROCESSOR_CLEARING           1000.00
CREDIT DRIVER_PAYABLE                850.00
CREDIT PLATFORM_COMMISSION_REVENUE   150.00
```

A refund posts a new, reversing journal (never an edit). Commission is reversed
against the cumulative refunded amount, so a sequence of partial refunds that
ends at the full amount reverses the capture to the cent, rounding residual
included. `ledger_entries` and `ledger_journals` reject UPDATE and DELETE with a
database trigger, and a deferred constraint trigger rejects any unbalanced
journal at commit.

### Payment error codes

| Code | Status | Meaning |
|---|---|---|
| `PAYMENT_NOT_FOUND` | 404 | unknown payment id |
| `INVALID_PAYMENT_STATE` | 409 | the lifecycle forbids this operation |
| `REFUND_EXCEEDS_CAPTURED` | 409 | more than the remaining refundable amount |
| `DUPLICATE_PAYMENT_FOR_TRIP` | 409 | one payment per trip |
| `IDEMPOTENCY_KEY_CONFLICT` | 409 | same key, different payload |
| `CONCURRENT_OPERATION` | 409 | the same key is still being completed |
| `MISSING_IDEMPOTENCY_KEY` | 400 | header absent |
| `PAYMENT_DECLINED` | 402 | provider declined the authorization |
| `CAPTURE_FAILED` | 402 | provider failed the capture |
| `PAYMENT_GATEWAY_UNAVAILABLE` | 502 | timeout/unknown outcome; state unchanged |

---

## Trip → Dispatch messaging (Milestone 4.1)

Trip creation and driver assignment are two transactions in two services. They
are connected by two SQS queues on ElasticMQ; neither service reads the other's
storage and no synchronous HTTP call is involved.

```
POST /api/v1/trips
  └─ one PostgreSQL transaction: trips row + trip_outbox row (TripRequested)
       └─ outbox publisher ──> raahi-dispatch-commands
             └─ Dispatch consumer: HMAC verify, validate, inbox check
                  └─ one DynamoDB transaction:
                       driver RESERVED + assignment + dispatch-inbox + dispatch-outbox
                          └─ relay ──> raahi-trip-events (DriverAssigned)
                                └─ Trip consumer: inbox claim + trip DRIVER_ASSIGNED
```

`DispatchUnavailable` takes the same return path when no driver can be reserved;
the trip stays `REQUESTED` with `dispatchStatus=UNAVAILABLE`.

What makes it reliable:

* **Outbox** — the event row is written in the same transaction as the state
  change, then a poller moves it to the queue. `trip_outbox` claims work with
  `FOR UPDATE SKIP LOCKED` plus a lease, so a crashed publisher's rows are picked
  up again and the *same* `eventId` and bytes are re-sent.
* **Inbox** — `trip_inbox.event_id` is a primary key and
  `(aggregate_id, aggregate_version)` is unique; the DynamoDB inbox item is
  written inside the assignment transaction with `attribute_not_exists`. A
  duplicate applies nothing, a stale version cannot be applied twice.
* **Order of acknowledgement** — a consumer deletes the message only after its
  database transaction commits. A crash in between merely causes a redelivery
  that the inbox reduces to a no-op.
* **Signing** — HMAC-SHA256 over a canonical byte string (sorted-key JSON payload
  plus fixed envelope fields). Both services implement it independently and both
  assert the same published vector, so canonicalisation drift fails a test.

Event shapes, the signing algorithm and the failure taxonomy are specified in
[`docs/EVENT_CONTRACTS.md`](docs/EVENT_CONTRACTS.md); the design rationale is in
[`docs/ARCHITECTURE.md` §13](docs/ARCHITECTURE.md).

Useful knobs: `RAAHI_EVENT_HMAC_SECRET` (min 32 chars, required),
`RAAHI_DISPATCH_QUEUE`, `RAAHI_TRIP_QUEUE`, `RAAHI_MESSAGING_ENABLED`, and the
`*-delay-ms` / `*-initial-delay-ms` scheduler intervals.

---

## Automated payment capture (Milestone 4.2)

The ride completes itself. The driver finishes, Dispatch records the completion,
Trip completes the trip, and Payment captures the authorization it already holds —
no operator, no manual `/capture` call.

```
POST /internal/v1/dispatch/assignments/{tripId}/accept
  └─ one DynamoDB transaction: driver ON_TRIP, assignment ACCEPTED,
     outbox AssignmentAccepted
       └─ raahi-trip-events → Trip: DRIVER_ASSIGNED → DRIVER_ARRIVING → IN_PROGRESS

POST /internal/v1/dispatch/assignments/{tripId}/complete
  └─ one DynamoDB transaction: driver AVAILABLE, assignment COMPLETED,
     completedAt, revision+1, outbox AssignmentCompleted
       └─ raahi-trip-events → Trip: IN_PROGRESS → COMPLETED
            └─ one PostgreSQL transaction: trips + trip_inbox + outbox TripCompleted
                 └─ raahi-payment-commands → Payment: capture
                      └─ inbox + payment CAPTURED + journal + 3 postings + operation
```

Why the payment can be trusted after a crash:

* **The provider call happens between two transactions.** The reference sent to
  the provider is derived from the payment id, so a retry is the *same* provider
  operation: the fake (like a real PSP idempotency key) replays its original
  result instead of charging twice.
* **Three independent guards against a second capture:** the payment status, the
  inbox unique `(trip_id, event_type)`, and
  `uq_ledger_journals_operation (CAPTURE, payment_id)` in the database.
* **Commit before acknowledge.** The message is deleted only after the capture,
  the journal and the inbox row commit together; a crash before that leaves the
  message on the queue and the database untouched.

What is guaranteed is exactly-once **financial effect**, not exactly-once
delivery.

Design detail and the full failure taxonomy:
[`docs/M4_2_PAYMENT_INTEGRATION.md`](docs/M4_2_PAYMENT_INTEGRATION.md).

---

## Observability (Milestone 4.4C)

Every request gets a correlation id: send `X-Correlation-ID` (8–64 characters
of `[A-Za-z0-9._-]`) or let the service generate a UUID. It is echoed on the
response, carried through `TripRequested → DriverAssigned → AssignmentCompleted
→ TripCompleted`, and printed on every log line, so one id finds the whole ride:

```bash
docker logs raahi-trip-service     --since 10m | grep '"correlationId":"corr-123"'
docker logs raahi-dispatch-service --since 10m | grep '"correlationId":"corr-123"'
docker logs raahi-payment-service  --since 10m | grep '"correlationId":"corr-123"'
```

Logs are JSON (`jq` or any parser works). For a human-readable console:

```bash
SPRING_PROFILES_ACTIVE=text-logs docker compose up --build -d trip-service
```

Metrics are on `/actuator/prometheus` and require the management token:

```bash
docker exec raahi-trip-service curl -s \
  -H "Authorization: Bearer raahi-local-management-token" \
  http://localhost:8080/actuator/prometheus | grep '^raahi_'
```

Health separates "alive" from "ready":

```bash
docker exec raahi-trip-service curl -s http://localhost:8080/actuator/health/liveness
docker exec raahi-trip-service curl -s http://localhost:8080/actuator/health/readiness
```

Start the optional monitoring stack (it does not start with the six normal
containers):

```bash
docker compose --profile observability up -d prometheus grafana
# Prometheus: http://localhost:9090
# Grafana:    http://localhost:3000  (admin / admin)
#             folder "Raahi" -> "Raahi — service overview"
```

The dashboard shows service up, HTTP throughput and p95 latency, event
throughput, outbox backlog, DLQ depth, duplicate deliveries, publish retries,
dispatch no-driver rate, payment conflicts and backlog, payment operations, trip
lifecycle and JVM heap. Prometheus and Grafana use named volumes; stop them
without touching the application with
`docker compose --profile observability stop prometheus grafana`.

Full design notes, metric names, labels and test coverage:
[docs/M4_4C_OBSERVABILITY.md](docs/M4_4C_OBSERVABILITY.md).

---

## Performance and resilience (Milestone 4.5)

Eight k6 scenarios live in `loadtest/`. Run the matrix against the normal stack:

```bash
docker compose up -d
./loadtest/run-benchmarks.sh
# raw summaries, docker stats and Prometheus snapshots: loadtest/results/
```

Measured on this host (6 CPUs / 8.7 GiB for Docker; 1–25 VUs, 20 s stages):

| Path | 25 VUs |
|---|---|
| Create + read trip | 1040 req/s, p95 68 ms |
| Payment create + authorize | 819 req/s, p95 62 ms |
| Cancel trip | 885 req/s, p95 53 ms |
| Nearby search | 130 req/s, p95 274 ms |
| Dispatch assignment (drained queue) | 108 req/s, p50 124 ms, p95 365 ms |

The asynchronous pipeline is the binding constraint: the Dispatch consumer does
per-event DynamoDB work and settles at ~15–20 events/s. Under a 20 000-trip burst
the outbox reached 76 516 pending rows and the dispatch queue 19 950 messages;
the measured publisher fix raised outbox drain from ~40 to ~80 events/s. Full
numbers, caveats and the failure drills are in
[docs/M4_5_PERFORMANCE_AND_RESILIENCE.md](docs/M4_5_PERFORMANCE_AND_RESILIENCE.md).

Failure drills stop and start real containers:

```bash
./scripts/failure-drills.sh        # A–J; never deletes data
```

---

## Running the tests

```bash
# Unit tests: domain, service and web layer. No database needed.
docker run --rm \
  -v "$PWD/trip-service:/workspace" -w /workspace \
  -v raahi_maven-repository:/root/.m2 \
  maven:3.9.9-eclipse-temurin-8 mvn -B test

# Unit + integration tests, against the real PostgreSQL 16 container.
docker compose --profile test run --rm trip-tests
```

The split is deliberate:

| Suite | Trigger | Infrastructure |
|---|---|---|
| `HaversineTest`, `FareCalculatorTest`, `TripTest`, `TripStatusTest` | `mvn test` | none |
| `TripServiceTest` (Mockito) | `mvn test` | none |
| `TripControllerTest` (`@WebMvcTest`) | `mvn test` | none |
| `TripApiIT` (`@SpringBootTest`, real HTTP + real PostgreSQL) | `mvn verify` | PostgreSQL 16 |

Integration tests are suffixed `*IT` and bound to Maven Failsafe, so `mvn test`
can never report green while silently skipping them. Both suites run with
`-Duser.timezone=Asia/Karachi` (see `pom.xml`) so any timestamp handling that
leaks the JVM zone fails instead of passing by accident in a UTC container.

### Recorded result (final code)

```
docker compose --profile test run --rm trip-tests      -> BUILD SUCCESS

com.raahi.trip.api.TripControllerTest         19 tests   0 failures
com.raahi.trip.domain.FareCalculatorTest       6 tests   0 failures
com.raahi.trip.domain.HaversineTest           10 tests   0 failures
com.raahi.trip.domain.TripStatusTest          14 tests   0 failures
com.raahi.trip.domain.TripTest                10 tests   0 failures
com.raahi.trip.messaging.EventSignatureTest    7 tests   0 failures
com.raahi.trip.messaging.SignatureVectorTest   1 tests   0 failures
com.raahi.trip.service.IdempotencyGuardTest    8 tests   0 failures
com.raahi.trip.service.RequestFingerprintTest  7 tests   0 failures
com.raahi.trip.service.TripServiceTest        16 tests   0 failures
                                            ---------
                                              98 tests   0 failures / 0 errors / 0 skipped   (surefire)

com.raahi.trip.integration.TripApiIT          11 tests   0 failures / 0 errors / 0 skipped
com.raahi.trip.integration.TripConcurrencyIT   2 tests   0 failures / 0 errors / 0 skipped
com.raahi.trip.integration.TripEventConsumerIT 15 tests  0 failures / 0 errors / 0 skipped
com.raahi.trip.integration.TripIdempotencyIT   7 tests   0 failures / 0 errors / 0 skipped
com.raahi.trip.integration.TripOutboxIT        5 tests   0 failures / 0 errors / 0 skipped
com.raahi.trip.integration.M4EndToEndIT        1 test    skipped here; executed by the e2e profile
com.raahi.trip.integration.M4_2EndToEndIT      1 test    skipped here; executed by the e2e profile
                                            ---------
                                              42 tests   0 failures / 2 skipped   (failsafe)
```

What the integration suite actually covers, end to end: full
create → retrieve → cancel cycle over HTTP and PostgreSQL, persisted state and
`@Version` bump, duplicate cancellation (409), out-of-range coordinates,
missing fields, identical endpoints, unknown id (404), malformed id (400),
Flyway history, UTC storage checked against the database's own `now()`, and the
`ck_trips_status` CHECK constraint rejecting a status the enum does not know.

Test reports land in `trip-service/target/surefire-reports` (unit) and
`trip-service/target/failsafe-reports` (integration).

### Dispatch Service suite

```bash
# Unit tests only: no DynamoDB needed.
docker run --rm \
  -v "$PWD/dispatch-service:/workspace" -w /workspace \
  -v raahi_maven-repository:/root/.m2 \
  maven:3.9.9-eclipse-temurin-8 mvn -B test

# Unit + integration tests, against DynamoDB Local (the profile starts it).
docker compose --profile test run --rm dispatch-tests
```

```
docker compose --profile test run --rm dispatch-tests   -> BUILD SUCCESS

com.raahi.dispatch.api.DispatchControllerTest          8 tests   0 failures
com.raahi.dispatch.api.DriverControllerTest           12 tests   0 failures
com.raahi.dispatch.domain.AssignmentStatusTest        15 tests   0 failures
com.raahi.dispatch.domain.DriverTest                  16 tests   0 failures
com.raahi.dispatch.domain.GeoGridTest                  6 tests   0 failures
com.raahi.dispatch.domain.GeoTest                     11 tests   0 failures
com.raahi.dispatch.domain.GeohashTest                 10 tests   0 failures
com.raahi.dispatch.service.DispatchServiceTest        20 tests   0 failures
com.raahi.dispatch.service.DriverServiceTest          14 tests   0 failures
com.raahi.dispatch.service.NearbyDriverServiceTest     9 tests   0 failures
com.raahi.dispatch.messaging.EventSignatureTest        7 tests   0 failures
com.raahi.dispatch.messaging.SignatureVectorTest       1 tests   0 failures
com.raahi.dispatch.service.RequestFingerprintTest      8 tests   0 failures
                                                    ---------
                                                     137 tests   0 failures / 0 errors / 0 skipped   (surefire)

com.raahi.dispatch.integration.DispatchAssignmentIT   16 tests   0 failures / 0 errors / 0 skipped
com.raahi.dispatch.integration.DispatchConcurrencyIT   4 tests   0 failures / 0 errors / 0 skipped
com.raahi.dispatch.integration.DispatchEventConsumerIT 6 tests  0 failures / 0 errors / 0 skipped
com.raahi.dispatch.integration.DriverApiIT            10 tests   0 failures / 0 errors / 0 skipped
com.raahi.dispatch.integration.DriverTransitionRaceIT  5 tests   0 failures / 0 errors / 0 skipped
com.raahi.dispatch.integration.LifecycleContentionIT   4 tests   0 failures / 0 errors / 0 skipped
com.raahi.dispatch.integration.NearbySearchIT         10 tests   0 failures / 0 errors / 0 skipped
com.raahi.dispatch.integration.AssignmentCompletionEventIT 3 tests  0 failures / 0 errors / 0 skipped
                                                    ---------
                                                      58 tests   0 failures / 0 errors / 0 skipped   (failsafe)
```

The integration tests run the real application against DynamoDB Local over HTTP:
real table and index creation, real conditional writes, real transactions. Each
test empties the test-scoped tables first, so a run is repeatable and never
touches a running service's data. `DispatchConcurrencyIT` releases eight
requests from a latch at the same instant — one driver with eight competing
trips, one driver with eight duplicate requests, and two drivers with two trips —
and asserts the persisted outcome, which is what makes the guarantee real rather
than a mock.

`DriverTransitionRaceIT` forces the four orders of a location update against a
cancel and a completion (stale snapshot held across the competing write, then
the transition submitted), and asserts the persisted revision, coordinates,
`geoCell`, `availabilityKey`, assignment status and the nearby-search result.
`LifecycleContentionIT` covers accept racing cancel, concurrent accepts and four
concurrent completions, asserting mutual exclusion and exactly one revision
increment.

### Payment Service suite

```bash
# Unit tests only: no database needed.
docker run --rm \
  -v "$PWD/payment-service:/workspace" -w /workspace \
  -v raahi_maven-repository:/root/.m2 \
  maven:3.9.9-eclipse-temurin-8 mvn -B test

# Unit + integration tests, against the real PostgreSQL test database.
docker compose --profile test run --rm payment-tests
```

```
docker compose --profile test run --rm payment-tests      -> BUILD SUCCESS

com.raahi.payment.domain.PaymentStatusTest              5 tests   0 failures
com.raahi.payment.domain.PaymentTest                    8 tests   0 failures
com.raahi.payment.gateway.LocalFakePaymentGatewayTest   6 tests   0 failures
com.raahi.payment.service.CommissionCalculatorTest      4 tests   0 failures
com.raahi.payment.service.RefundSplitCalculatorTest     4 tests   0 failures
com.raahi.payment.service.RequestFingerprintTest        4 tests   0 failures
                                                    ---------
                                                      31 tests   0 failures / 0 errors / 0 skipped   (surefire)

com.raahi.payment.integration.PaymentLifecycleIT       13 tests   0 failures / 0 errors / 0 skipped
com.raahi.payment.integration.LedgerIT                  8 tests   0 failures / 0 errors / 0 skipped
com.raahi.payment.integration.PaymentConcurrencyIT      6 tests   0 failures / 0 errors / 0 skipped
com.raahi.payment.integration.PaymentCaptureIT          8 tests   0 failures / 0 errors / 0 skipped
                                                    ---------
                                                      35 tests   0 failures / 0 errors / 0 skipped   (failsafe)
```

The integration tests use the real service over HTTP and a real PostgreSQL 16
schema created by Flyway: ledger rows and journal totals are asserted with SQL,
not through the API. `LedgerIT` also proves the immutability trigger by trying
to UPDATE and DELETE a posting. `PaymentConcurrencyIT` releases duplicate
captures, over-reaching refunds and duplicate creates from a latch and asserts
the database outcome.

---

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `POSTGRES_DB` / `POSTGRES_USER` / `POSTGRES_PASSWORD` | `raahi` / `raahi` / `raahi_local_password` | database and credentials (dev only) |
| `POSTGRES_PORT` | `5432` | host port for PostgreSQL |
| `POSTGRES_TEST_DB` | `raahi_test` | database used by the integration suite |
| `DYNAMODB_PORT` | `8000` | host port for DynamoDB Local |
| `SQS_PORT` / `SQS_UI_PORT` | `9324` / `9325` | host ports for ElasticMQ |
| `TRIP_SERVICE_PORT` | `8080` | host port for the API |
| `DB_POOL_MAX_SIZE` | `10` | HikariCP pool size |
| `FARE_BASE_FARE` | `2.00` | base fare |
| `FARE_PER_KILOMETER` | `0.75` | per-km rate |
| `FARE_PER_MINUTE` | `0.15` | per-minute rate |
| `FARE_MINIMUM_FARE` | `3.50` | fare floor |
| `FARE_CURRENCY` | `AED` | ISO 4217 code |
| `ETA_AVERAGE_SPEED_KMH` | `25` | distance → duration |
| `DISPATCH_SERVICE_PORT` | `8081` | host port for the dispatch API |
| `DISPATCH_DEFAULT_RADIUS_KM` / `DISPATCH_MAX_RADIUS_KM` | `5` / `10` | nearby-search radius |
| `PAYMENT_SERVICE_PORT` | `8082` | host port for the payment API |
| `PAYMENT_DB_SCHEMA` | `payment` | schema owned by the Payment Service |
| `PAYMENT_COMMISSION_RATE` | `0.15` | platform commission fraction |
| `RAAHI_SQS_ENDPOINT` / `RAAHI_DYNAMODB_ENDPOINT` | container URLs | local emulator endpoints |
| `RAAHI_EVENT_HMAC_SECRET` | dev placeholder (39 chars) | HMAC-SHA256 key shared by Trip and Dispatch; **required**, min 32 chars, service refuses to start without it |
| `RAAHI_DISPATCH_QUEUE` / `RAAHI_TRIP_QUEUE` | `raahi-dispatch-commands` / `raahi-trip-events` | queue names; the test runners use the `-test` variants |
| `RAAHI_MESSAGING_ENABLED` | `true` | disables publishers/consumers without removing the beans |
| `DISPATCH_OUTBOX_TABLE` / `DISPATCH_INBOX_TABLE` | `raahi-dispatch-outbox` / `raahi-dispatch-inbox` | DynamoDB inbox/outbox tables |
| `RAAHI_PUBLISHER_DELAY_MS` / `RAAHI_CONSUMER_DELAY_MS` | `500` | scheduler intervals |
| `RAAHI_*_INITIAL_DELAY_MS` | `0` | first-tick delay; the integration suites set it far out so only explicit polls run |

Spring Boot's own overrides work too, e.g. `SPRING_DATASOURCE_URL`,
`SPRING_PROFILES_ACTIVE`.

---

## Project layout

```
.
├── docker-compose.yml            # postgres, dynamodb, elasticmq, trip-service,
│                                 # dispatch-service, payment-service + 3 test runners
├── .env.example                  # every configurable value, documented
├── README.md / AGENTS.md
├── docs/
│   ├── ARCHITECTURE.md           # design decisions and rationale
│   ├── PAYMENT_DESIGN.md         # payment lifecycle, ledger, idempotency
│   └── ROADMAP.md                # milestones 3–4
├── docker/
│   ├── postgres/init/            # creates raahi_test on first boot
│   └── elasticmq/elasticmq.conf  # queues + DLQs
├── postman/
│   ├── Raahi-Trip-Service.postman_collection.json
│   ├── Raahi-Dispatch-Service.postman_collection.json
│   └── Raahi-Payment-Service.postman_collection.json
├── scripts/smoke-test.sh         # Trip + Dispatch + Payment
├── dispatch-service/
│   ├── Dockerfile                # multi-stage: Maven build → Java 8 JRE runtime
│   ├── pom.xml
│   └── src
│       ├── main/java/com/raahi/dispatch/{api,config,domain,repository,service}
│       ├── main/resources/application.yml
│       └── test/java/com/raahi/dispatch/{domain,service,api,integration}
├── payment-service/
│   ├── Dockerfile                # multi-stage, non-root, port 8082
│   ├── pom.xml
│   └── src
│       ├── main/java/com/raahi/payment/{api,config,domain,exception,gateway,repository,service}
│       ├── main/resources/application.yml
│       ├── main/resources/db/migration/V1__create_payment_schema.sql
│       └── test/java/com/raahi/payment/{domain,gateway,service,integration}
└── trip-service/
    ├── Dockerfile                # multi-stage: Maven build → Java 8 JRE runtime
    ├── pom.xml
    └── src
        ├── main/java/com/raahi/trip/{api,config,domain,repository,service}
        ├── main/resources/application.yml
        ├── main/resources/db/migration/V1__create_trips_table.sql
        └── test/java/com/raahi/trip/{domain,service,api,integration}
```

---

## Design highlights

* **Controller / service / repository separation with a real domain layer.**
  The lifecycle lives in `Trip` + `TripStatus` (an immutable transition table),
  not in the controller or in SQL triggers. Controllers only translate.
* **DTOs, never entities, on the wire.** The persistence model can change
  without breaking clients.
* **One error contract** (`ApiError`) with stable codes, produced in a single
  `@RestControllerAdvice`; unexpected exceptions are logged and returned as a
  generic 500 without internals.
* **Money is `BigDecimal`, time is `Instant`.** `Clock` is injected so
  time-dependent behaviour is deterministic in tests.
* **Configurable pricing** — rates are environment variables, not constants.
* **Schema owned by Flyway** (`ddl-auto: validate`): the application refuses to
  start if entity and schema diverge.
* **Database as a second line of defence** — CHECK constraints mirror the
  application rules (coordinate ranges, allowed statuses, non-negative money).
* **Optimistic locking** (`@Version`) on trips, so concurrent cancellations from
  two devices cannot both win.
* **Persistence for everything** — PostgreSQL, DynamoDB and ElasticMQ all use
  named volumes; `docker compose down` keeps data.

`docs/ARCHITECTURE.md` explains the reasoning behind each of these.

---

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `port is already allocated` on 5432 | a local PostgreSQL is running — set `POSTGRES_PORT=5433` in `.env` |
| `trip-service` restarts, logs show `Connection refused` | PostgreSQL was not healthy yet; Compose waits for the health check, so check `docker compose ps` and the postgres logs |
| `Schema-validation: missing table [trips]` | Flyway did not run — check `SPRING_DATASOURCE_*` and the `flyway_schema_history` table |
| Integration tests fail with `relation "trips" does not exist` | the `raahi_test` database was never created: init scripts only run on an empty volume — `docker compose down -v` once |
| First `docker compose up --build` is slow | Maven downloads dependencies into a build cache; later builds are fast |
| `docker compose` says the command is unknown | Compose v2 is required (`docker compose`, not `docker-compose`) |
| Container exits with `Improperly specified VM option 'MaxRAMPercentage=75'` | on Java 8 that flag is a `double`; the value must be `75.0` (already correct in the Dockerfile — relevant only if you edit `JAVA_OPTS`) |

---

## Known limitations

* **No authentication/authorisation.** `riderId` is taken from the request body
  and the payment API is open; milestone 4.3 replaces that with a JWT subject.
* **Payment emits no events.** `PaymentCaptured` is not produced yet; there is no
  consumer for it, so emitting one would add a queue and a DLQ for no guarantee.
  Settlement reconciliation is milestone 4.3.
* **ElasticMQ has no redrive API.** It implements the dead-letter policy
  (`maxReceiveCount` → `<queue>-dlq`) but not the AWS `StartMessageMoveTask`
  equivalent, so a redrive is an explicit operator action in the test rather
  than a broker-managed bulk move.
* **Fare is an estimate only**: straight-line distance, no traffic, surge,
  tolls, waiting charges or cancellation fees.
* **No pagination/list endpoints** (rider history is deferred to milestone 4).
* **Single currency per payment**, configured per request rather than per market.
* **The payment provider is a local fake.** No real PSP, no webhooks, no
  settlement reconciliation.
* **Interrupted refunds are recovered by retrying the same idempotency key**;
  there is no background sweeper for abandoned keys.
* **Flyway logs an upgrade warning on PostgreSQL 16.** Flyway 9.22.3 is the last
  line that runs on Java 8 and it officially supports PostgreSQL 15. Against 16
  it warns (`Flyway upgrade recommended: PostgreSQL 16 is newer...`) and applies
  migrations correctly — verified: `V1` applied on PostgreSQL 16.16. Flyway 10+
  supports 16 but needs Java 17, which the platform constraints rule out.
* **DynamoDB Local runs as root in Compose** because the named volume is created
  root-owned; acceptable for a local emulator only.
* **No rate limiting, no request tracing, no metrics export** yet (milestone 4).
* **Idempotency rows are never pruned.** The `idx_idempotency_keys_created_at`
  index exists for a retention job (drop keys older than the replay window,
  e.g. 24 h); until that job exists the table grows with traffic.
* **Idempotency covers `POST /api/v1/trips` only.** Cancel is naturally
  idempotent in effect (CANCELLED is terminal) but returns 409 on repeat rather
  than replaying the original response.

---

## Next milestone

**Milestone 4.3 — production hardening (pending)**: authentication on the payment
and dispatch APIs, Trip → Payment wiring over SQS (completing the event
backbone), provider webhooks, settlement reconciliation, and observability
(metrics, traces, structured logs) across all three services.

See `docs/ROADMAP.md` for the full plan. M4.1 (reliable Trip ↔ Dispatch
messaging) is complete.
