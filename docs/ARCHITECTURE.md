# Raahi — Architecture

Status: **Milestone 1 complete** (Trip Service only, plus the infrastructure the
Dispatch and Payment services will use).

---

## 1. Scope of this milestone

Raahi is designed as a three-service system. Only the first service exists
today; the plumbing that the other two need is already in place so they can be
added without reworking the stack.

| Service | Responsibility | Status |
|---|---|---|
| **Trip Service** | Ride creation, trip lifecycle, fare estimation | **implemented** |
| Dispatch Service | Driver availability, live locations, matching | milestone 2 |
| Payment Service | Transactions, payment lifecycle, ledger | milestone 3 |

Non-negotiable platform choices: Java 8, Spring Boot 2.7.18, Maven,
PostgreSQL 16, DynamoDB Local, ElasticMQ, Docker Compose, JUnit 5 + Mockito.

---

## 2. Runtime topology

```
                      host: localhost
                             │
   ┌──────────────┬──────────┼───────────────┬────────────────┐
   │ :8080        │ :5432    │ :8000         │ :9324 / :9325  │
   ▼              ▼          ▼               ▼                │
┌──────────────┐ ┌────────┐ ┌─────────────┐ ┌───────────────┐ │
│ trip-service │ │postgres│ │  dynamodb   │ │   elasticmq   │ │
│ (Java 8/JRE) │ │   16   │ │    local    │ │  (SQS-API)    │ │
└──────┬───────┘ └───▲────┘ └──────▲──────┘ └──────▲────────┘ │
       │  JDBC       │             │               │          │
       └─────────────┘             │ (M2: driver   │ (M1: no   │
       └───────────────────────────┴─ locations)   └─ messages,│
                                      M2 consumes them)        │
                            docker network: raahi               │
```

* One bridge network (`raahi`), so containers address each other by service name.
* Application data lives in **named volumes** (`postgres-data`, `dynamodb-data`),
  never in the working tree.
* The host needs Docker only — Java and Maven run inside containers.

### Images

| Service | Image | Why |
|---|---|---|
| postgres | `postgres:16-alpine` | Exact major version required; small and official. |
| dynamodb | `amazon/dynamodb-local:latest` | Official local emulator; `-sharedDb` + on-disk path for persistence. |
| elasticmq | `softwaremill/elasticmq-native:latest` | SQS wire protocol, queues declared in config, no JVM start-up cost. |
| trip-service | built from `trip-service/Dockerfile` | Multi-stage: `maven:3.9.9-eclipse-temurin-8` builds, `eclipse-temurin:8-jre-jammy` runs. |
| trip-tests | `maven:3.9.9-eclipse-temurin-8` | Same toolchain as the build, on the same network as PostgreSQL. |

### Health and start-up ordering

`trip-service` waits for all three dependencies to report **healthy**; the
PostgreSQL check is `pg_isready`, DynamoDB and ElasticMQ checks hit their HTTP
listeners. The service itself exposes `/actuator/health`, which includes a
database check, so `docker compose ps` shows a true readiness signal rather than
"the process started".

---

## 3. Layering inside the Trip Service

```
com.raahi.trip
├── TripServiceApplication        @SpringBootApplication
├── api
│   ├── TripController            HTTP only: bind, validate, delegate, respond
│   ├── dto                       CreateTripRequest, CancelTripRequest, TripResponse
│   └── error                     ApiError, GlobalExceptionHandler
├── config                        ApplicationConfig, FareProperties, EtaProperties
├── domain
│   ├── Trip                      aggregate root, owns lifecycle invariants
│   ├── TripStatus                state machine (single source of truth)
│   ├── GeoPoint                  immutable coordinate value object
│   ├── Haversine                 pure distance function
│   ├── FareEstimate              priced result value object
│   ├── FareCalculator            pricing policy (configurable rates)
│   └── exception                 domain exceptions
├── repository                    TripRepository (Spring Data JPA)
└── service                       TripService: use cases + transaction boundaries
```

Dependency rule, enforced by review rather than tooling:

```
api ──▶ service ──▶ domain ◀── repository
                      ▲
                 (no Spring, no HTTP,
                  no JPA annotations
                  except on the entity)
```

* **Controller** has no business logic and never touches the repository.
* **Service** orchestrates: validate → price → persist, inside a transaction.
* **Domain** enforces the rules (state transitions, coordinate ranges).
* **Repository** is a Spring Data interface; no queries leak into services.

DTOs are separate types from the entity, so persistence changes (new columns,
optimistic-lock versions, associations) cannot silently alter the public API.

---

## 4. Domain model

### Trip lifecycle

```
                 ┌──────────────┐
                 │  REQUESTED   │◀── POST /api/v1/trips
                 └──┬────────┬──┘
                    │        │
        ┌───────────▼──┐     │
        │   MATCHING   │     │
        └──┬────────┬──┘     │
           │        │        │
   ┌───────▼────┐   │        │
   │ DRIVER_    │   │        │
   │ ASSIGNED   │   │        │
   └──┬──────┬──┘   │        │
      │      │      │        │
 ┌────▼────┐ │      │        │
 │ DRIVER_ │ │      │        │
 │ ARRIVING│ │      │        │
 └──┬───┬──┘ │      │        │
    │   │    │      │        │
┌───▼┐  │    │      │        │
│IN_ │  │    │      │        │
│PRO-│  │    │      │        │
│GRES│  │    │      │        │
└─┬──┘  │    │      │        │
  │     │    │      │        │
  ▼     ▼    ▼      ▼        ▼
┌─────────┐   ┌────────────────┐
│COMPLETED│   │   CANCELLED    │
└─────────┘   └────────────────┘
```

Declared in `TripStatus` as an immutable `EnumMap` of allowed successors, so
there is exactly one place to read or change the lifecycle:

| Status | Allowed next |
|---|---|
| REQUESTED | MATCHING, CANCELLED |
| MATCHING | DRIVER_ASSIGNED, CANCELLED |
| DRIVER_ASSIGNED | DRIVER_ARRIVING, CANCELLED |
| DRIVER_ARRIVING | IN_PROGRESS, CANCELLED |
| IN_PROGRESS | COMPLETED |
| COMPLETED, CANCELLED | — (terminal) |

Rationale for the two non-obvious edges:

* **No cancellation once IN_PROGRESS.** The ride has started; a real platform
  models an incident/abort flow (with pricing consequences) rather than reusing
  cancellation.
* **No direct REQUESTED → COMPLETED.** Skipping states would hide dispatch
  bugs; dispatch-driven transitions are exercised in milestone 2.

Illegal transitions raise `InvalidTripStateException` → HTTP **409**, and the
entity is left untouched (verified by `TripTest.illegalTransitionDoesNotMutateState`).

### Value objects

* `GeoPoint` — immutable lat/lon; rejects out-of-range values in its
  constructor, so an invalid coordinate cannot exist in the domain even if the
  API layer is bypassed.
* `FareEstimate` — distance, duration, amount, currency; carried into the
  entity so a stored fare can always be re-derived from its inputs.

---

## 5. Distance and fare

**Distance — Haversine** (`Haversine`, pure static function):

```
a = sin²(Δφ/2) + cos φ1 · cos φ2 · sin²(Δλ/2)
c = 2 · atan2(√a, √(1−a))
d = R · c                                  R = 6371.0088 km
```

`atan2` rather than `asin` because it stays defined for antipodal points and
short hops; `a` is clamped to [0, 1] against floating-point drift. Result is
rounded **once**, to 2 decimals (10 m).

**Fare** (`FareCalculator`, all coefficients from `raahi.fare.*`):

```
distance  = haversine(pickup, dropoff)              [km, 2 dp]
duration  = distance / raahi.eta.average-speed-kmh * 60   [min, 1 dp]
amount    = max(minimum-fare,
                base-fare + per-kilometer·distance + per-minute·duration)
```

* Every monetary value is `BigDecimal`; rounding happens once at the end with
  `HALF_UP`, and `FareCalculatorTest.roundsHalfUpAtTheCent` pins that choice
  (the same input gives 42.51 half-up vs 42.50 half-even).
* No `double` is ever accumulated into a price.
* Rates live in configuration (`application.yml` defaults → environment
  variables), so pricing changes need no rebuild.

---

## 6. Data model

Flyway migration `V1__create_trips_table.sql` (single migration, `ddl-auto:
validate` means Hibernate refuses to start if entity and schema disagree).

| Column | Type | Notes |
|---|---|---|
| id | UUID PK | generated by the application |
| rider_id | UUID | indexed with requested_at |
| pickup_latitude/longitude, dropoff_latitude/longitude | NUMERIC(9,6) | ≈11 cm resolution |
| distance_km | NUMERIC(10,2) | as priced |
| estimated_duration_minutes | NUMERIC(10,1) | as priced |
| fare_amount | NUMERIC(10,2) | as priced |
| currency | VARCHAR(3) | ISO 4217 |
| status | VARCHAR(32) | CHECK constraint mirrors the enum |
| requested_at, updated_at, cancelled_at | TIMESTAMP | UTC |
| cancellation_reason | VARCHAR(255) | optional |
| version | BIGINT | JPA `@Version` optimistic locking |

Indexes: `(rider_id, requested_at DESC)` for rider history,
`(status)` for open-trip sweeps. CHECK constraints mirror the application rules
(coordinate ranges, non-negative money, status domain, cancelled fields only set
when CANCELLED) — verified by
`TripApiIT.databaseRejectsInvalidStatus`.

**Timestamps.** `Instant` everywhere; the column is `timestamp` (no zone)
holding UTC, and `hibernate.jdbc.time_zone=UTC` pins the JDBC conversion. A
round trip through the database is therefore identical in every time zone.
`timestamptz` was rejected because Hibernate 5.6 maps `Instant` to `timestamp`
and schema validation compares JDBC type codes strictly. Two tests defend this:
`TripApiIT.timestampsAreStoredInUtc` compares the stored value with the
database's own `now()`, and the suites force the JVM to `Asia/Karachi`
(`-Duser.timezone`), so a local-zone leak fails instead of silently passing.

---

## 7. API contract

| Method | Path | Success | Errors |
|---|---|---|---|
| POST | `/api/v1/trips` | 201 + `Location` | 400 validation/payload/semantics |
| GET | `/api/v1/trips/{id}` | 200 | 400 malformed id, 404 unknown |
| POST | `/api/v1/trips/{id}/cancel` | 200 | 400 validation, 404 unknown, 409 illegal transition |

One error shape for every failure:

```json
{
  "timestamp": "2026-11-28T16:02:11.482Z",
  "status": 400,
  "error": "Bad Request",
  "code": "VALIDATION_FAILED",
  "message": "Request validation failed",
  "path": "/api/v1/trips",
  "fieldErrors": [{ "field": "pickupLatitude", "message": "must be less than or equal to 90" }]
}
```

`code` is the stable discriminator for clients; `message` is human-readable and
may change. Unexpected exceptions are logged with a stack trace and returned as
a generic `INTERNAL_ERROR` — internals never leak. Unknown JSON properties are
rejected (`fail-on-unknown-properties`), so a typo in a client is a 400 instead
of a silently ignored field.

---

## 8. Configuration

Twelve-factor: everything environment-specific is injected.

| Variable | Default (local) | Purpose |
|---|---|---|
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/raahi` | JDBC URL (compose: `...@postgres:5432/...`) |
| `SPRING_DATASOURCE_USERNAME` / `_PASSWORD` | `raahi` / `raahi_local_password` | Credentials |
| `DB_POOL_MAX_SIZE` | `10` | Hikari pool size |
| `FARE_BASE_FARE` | `2.00` | Base fare |
| `FARE_PER_KILOMETER` | `0.75` | Per-km rate |
| `FARE_PER_MINUTE` | `0.15` | Per-minute rate |
| `FARE_MINIMUM_FARE` | `3.50` | Fare floor |
| `FARE_CURRENCY` | `AED` | ISO 4217 |
| `ETA_AVERAGE_SPEED_KMH` | `25` | Distance → duration |
| `RAAHI_SQS_ENDPOINT` / `RAAHI_DYNAMODB_ENDPOINT` | container URLs | For milestone 2/3 (unused today) |

No credential appears in source control; `.env` is gitignored and
`.env.example` documents every key.

---

## 9. Testing strategy

| Layer | Type | Tests run by | Needs infrastructure |
|---|---|---|---|
| Domain (`Haversine`, `FareCalculator`, `Trip`, `TripStatus`) | pure unit | `mvn test` (surefire) | no |
| Service (`TripService`) | unit + Mockito | `mvn test` | no |
| Web (`TripController`) | `@WebMvcTest` slice | `mvn test` | no |
| API (`TripApiIT`) | `@SpringBootTest` + real HTTP + real PostgreSQL | `mvn verify` (failsafe) | yes |

Why the split: `mvn test` stays fast enough to run on every edit, while the
integration suite exercises the parts a mock cannot — Flyway migrations against
PostgreSQL 16, the JPA mapping, the CHECK constraints, UTC round trips, real
HTTP status codes and the `Location` header. Integration tests are named `*IT`
and bound to failsafe, so they can never be silently skipped by a `mvn test`
that looks green.

---

## 10. How the next services plug in

* **Events.** ElasticMQ already declares `trip-events`, `dispatch-commands` and
  `payment-commands`, each with a DLQ (5 receives). The Trip Service will
  publish `trip.requested` / `trip.completed` from the same transaction using an
  outbox table (see roadmap), so a queue outage cannot lose or duplicate state.
* **Driver locations.** DynamoDB Local with `-sharedDb` and an on-disk path is
  the store for the Dispatch Service's hot path (geohash partition key, TTL on
  stale pings).
* **Payments.** Money movement stays in the Payment Service and its own ledger;
  the Trip Service only carries the `fare_amount` it estimated.
* **No shared database.** Each service owns its schema; cross-service reads go
  through APIs or events.
