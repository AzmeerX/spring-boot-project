# Raahi — Architecture

Status: **Milestone 1 complete and hardened** (Trip Service) and
**Milestone 2 complete** (Dispatch Service). The Payment Service and the event
integration are still ahead.

---

## 1. Scope of this milestone

Raahi is designed as a three-service system. Only the first service exists
today; the plumbing that the other two need is already in place so they can be
added without reworking the stack.

| Service | Responsibility | Status |
|---|---|---|
| **Trip Service** | Ride creation, trip lifecycle, fare estimation | **implemented** |
| **Dispatch Service** | Driver availability, live locations, matching | **implemented** |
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

Flyway migrations `V1__create_trips_table.sql` and
`V2__create_idempotency_keys_table.sql` (`ddl-auto: validate` means Hibernate
refuses to start if entity and schema disagree).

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

### Idempotency ledger (`idempotency_keys`, V2)

| Column | Type | Notes |
|---|---|---|
| idempotency_key | VARCHAR(255) PK | the client key; the PK *is* the serialisation point |
| rider_id | UUID | who asked (also hashed into the fingerprint) |
| request_fingerprint | VARCHAR(64) | SHA-256 of riderId + normalised coordinates |
| trip_id | UUID FK → trips(id) | written in the same transaction that inserts the trip |
| created_at | TIMESTAMP | UTC; indexed for a future retention job |

Why the guarantee holds:

```
BEGIN
  INSERT INTO idempotency_keys ... ON CONFLICT (idempotency_key) DO NOTHING   -- 1 or 0 rows
  0 rows -> SELECT the winner's row (it committed, otherwise our insert would have won)
            same fingerprint -> return that trip   |  different -> 409
  1 row  -> validate, price, INSERT trip, UPDATE idempotency_keys SET trip_id
COMMIT
```

* The unique primary key serialises concurrent duplicates: the loser's INSERT
  **blocks** until the winner commits or rolls back, then reports 0 rows and can
  read the committed row. A plain duplicate-key error would instead abort the
  loser's transaction (PostgreSQL 25P02) with nothing to read, which is why
  `ON CONFLICT DO NOTHING` is used rather than catching an exception.
* Reservation, trip insert and key completion share one transaction, so the
  intermediate "key without trip" state is never visible and a crash cannot
  leave a key that blocks retries forever.
* Because the ledger is a table, not a cache, the guarantee survives restarts
  and holds across instances.
* `pickup == dropoff` is rejected before the reservation, so an invalid request
  never consumes a key.

---

## 7. API contract

| Method | Path | Success | Errors |
|---|---|---|---|
| POST | `/api/v1/trips` | 201 + `Location` (+ `X-Idempotency-Replayed` on replay) | 400 validation/payload/semantics, 409 idempotency-key conflict |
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
| Idempotency (`TripIdempotencyIT`) | real HTTP, concurrent threads, real PostgreSQL | `mvn verify` | yes |
| Concurrency (`TripConcurrencyIT`) | held row lock + `pg_locks` polling, real HTTP | `mvn verify` | yes |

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

---

## 11. Dispatch Service (Milestone 2)

An independently deployable service (`dispatch-service/`, port **8081**). It owns
drivers, their positions and the assignment of a driver to a trip. It has its own
Maven module, Dockerfile, configuration, error contract and tables; nothing is
shared with the Trip Service except the HTTP boundary.

```
Trip Service (8080)          Dispatch Service (8081)
   PostgreSQL 16                 DynamoDB Local
   trips, idempotency_keys       raahi-drivers (+ GSI), raahi-assignments
```

### 11.1 Layering

```
api/            DriverController, DispatchController, DTOs, ApiError
service/        DriverService, NearbyDriverService, DispatchService
domain/         Driver, Assignment, DriverStatus, AssignmentStatus, Geo, Geohash, GeoGrid
repository/     DriverRepository, AssignmentRepository (+ DynamoDB implementations, item mappers)
config/         DispatchProperties, DynamoDbClient, DynamoDbTableInitializer
```

Same dependency rule as the Trip Service: controllers translate, services
orchestrate, the domain enforces rules, repositories own the store.

### 11.2 DynamoDB schema

**`raahi-drivers`** — partition key `driverId` (S), `PAY_PER_REQUEST`.

| Attribute | Type | Notes |
|---|---|---|
| driverId | S | UUID, partition key |
| name, vehicleType, vehicleModel, vehiclePlate, vehicleColor | S | vehicle snapshot |
| status | S | OFFLINE / AVAILABLE / RESERVED / ON_TRIP |
| latitude, longitude | N | absent until the driver reports a position |
| geoCell | S | geohash, precision 5 |
| locationUpdatedAt | S | ISO-8601 UTC, used for the staleness window |
| availabilityKey | S | **sparse** index key, `AVAILABLE#<geoCell>`; exists only while AVAILABLE |
| activeTripId | S | present only while RESERVED or ON_TRIP |
| revision | N | optimistic-concurrency counter; absent reads as 0 (items written before it existed) |
| createdAt, updatedAt | S | ISO-8601 UTC |

GSI **`availability-index`**: partition key `availabilityKey`, sort key `driverId`,
projection `ALL`. Because `availabilityKey` is removed the moment a driver stops
being AVAILABLE, the index is sparse: offline, reserved and on-trip drivers are
not in it at all. A nearby query therefore reads only dispatchable drivers, and a
reservation that takes a driver out of circulation is the same write that removes
it from the index.

**`raahi-assignments`** — partition key `tripId` (S), `PAY_PER_REQUEST`, no GSI.

| Attribute | Type | Notes |
|---|---|---|
| tripId | S | partition key; **the uniqueness constraint is the key itself** |
| driverId | S | the reserved driver |
| status | S | ASSIGNED / ACCEPTED / CANCELLED / COMPLETED |
| requestFingerprint | S | SHA-256 of tripId + pickup + radius |
| pickupLatitude, pickupLongitude, radiusKm | N | the request that created it |
| assignedAt, updatedAt | S | UTC |
| acceptedAt, cancelledAt, completedAt | S | set by the transition that applied |

No secondary index on assignments on purpose: the only access pattern is "by
trip", which the primary key serves. Adding one would cost write capacity and buy
nothing today.

Tables and the index are created by `DynamoDbTableInitializer` at startup:
`CreateTable` (idempotent — `ResourceInUseException` means "already there"), then
a bounded `DescribeTable` poll until the table **and the index** report ACTIVE. A
startup that cannot reach DynamoDB fails loudly instead of serving 500s later.

### 11.3 Spatial indexing strategy

* **Cell size.** Geohash precision 5: 13 longitude bits, 12 latitude bits, so a
  cell is 0.043945° × 0.043945° (≈ 4.9 km × 4.4 km at Dubai's latitude). Stored
  cell and queried cell always use the same configured precision — mixing them
  would produce empty results, which is why precision is configuration and not a
  per-query choice.
* **Candidate cells come from the bounding box, not the centre cell.** For radius
  *r* the service computes the lat/lon box that contains the circle (the longitude
  span is widened by `1/cos(latitude)`) and enumerates every precision-5 cell
  intersecting it on an integer row/column grid. Neighbouring cells and edge cases
  therefore fall out of the geometry: a driver 5 m outside the centre cell is
  still found.
* **Antimeridian.** Longitude columns are enumerated modulo the column count, so a
  box crossing ±180 yields cells on both sides instead of an empty set.
* **Cell budget.** `maxCellsPerSearch` (default 64) caps the fan-out. A 5 km search
  needs 9 cells, a 10 km search 30; a radius that would need more is rejected with
  a 400 rather than turned into a table scan. `maxRadiusKm` (default 10) bounds the
  request itself.
* **Exact filter.** Every candidate is then measured with Haversine and dropped if
  it is outside the radius, so cells never leak a driver beyond the requested
  distance.
* **Staleness.** A driver whose `locationUpdatedAt` is older than
  `staleLocationAfter` (default 5 min) is excluded: an ETA from an old position is
  a promise nobody can keep. Drivers with no position are excluded too.
* **Ordering.** Distance ascending, then `driverId` — deterministic ties make both
  tests and repeat assignments reproducible.

Limitations, stated plainly: one precision means one index; a much larger radius
needs many cell queries (that is what the budget rejects), a much denser fleet per
cell needs pagination (implemented, 20 pages capped), and a production system at
scale would move to a multi-resolution index (quadtree / hex) or a dedicated geo
service.

### 11.4 Driver lifecycle

```
OFFLINE --goAvailable--> AVAILABLE --reserve--> RESERVED --accept--> ON_TRIP
   ^                        |                     |                    |
   +-----goOffline----------+                     |                    |
                            |                     |                    |
                            +-----cancel----------+-----complete-------+
```

`AVAILABLE` and `OFFLINE` are driver-controlled (`PUT .../availability`).
`RESERVED` and `ON_TRIP` are system-controlled: the endpoint rejects them with a
400, and they are only reachable through a dispatch transaction. A driver that is
RESERVED or ON_TRIP cannot take itself offline (409) — otherwise a trip would
exist with nobody driving it.

Location updates never touch status, assignment or trip fields. An update older
than the stored `locationUpdatedAt` is ignored (returned unchanged), so a
reconnecting device cannot teleport a driver backwards; a timestamp more than a
minute in the future is rejected.

**Every driver write carries a revision guard.** The driver item holds a
`revision` counter, and each conditional write requires the revision the caller
read and stores `revision + 1` (see §11.8). This is what makes concurrent
availability, location and dispatch writes safe against each other: a location
write built from a snapshot taken before a reservation cannot land, because the
reservation already moved the revision on. Guarding on `locationUpdatedAt` alone
would not have covered that case — a stale availability write could still have
rewritten `geoCell` / `availabilityKey` from an older position.

### 11.5 The assignment transaction

`POST /internal/v1/dispatch/assignments` with `{tripId, pickup, radiusKm}`:

1. Resolve the radius (default/maximum) and compute the request fingerprint.
2. If an assignment already exists for the trip: same fingerprint → replay (200,
   `X-Assignment-Replayed: true`); different → 409 `ASSIGNMENT_CONFLICT`.
3. Rank nearby AVAILABLE drivers by exact distance.
4. For each candidate, in order, attempt **one** transaction:

```
TransactWriteItems
  Update raahi-drivers      Key: driverId
    SET    status = RESERVED, activeTripId = <tripId>, updatedAt = now
    REMOVE availabilityKey
    IF     status = AVAILABLE AND attribute_not_exists(activeTripId)

  Put    raahi-assignments  Item: {tripId, driverId, ASSIGNED, fingerprint, ...}
    IF     attribute_not_exists(tripId)
```

5. Interpret the outcome: `RESERVED` → done; `DRIVER_TAKEN` → next candidate;
   `TRIP_ALREADY_ASSIGNED` → re-read and replay; `TRANSACTION_CONFLICT` → retry the
   same candidate once, then move on.
6. If every candidate fails → 409 `NO_DRIVER_AVAILABLE` (with how many candidates
   were considered).

The driver is re-read immediately before the transaction because the candidate came
from a GSI and GSI reads are eventually consistent; the transaction's conditions,
not that read, are what actually decide the outcome.

Lifecycle transitions use the same shape — one transaction, two conditional
updates:

| Action | Driver | Assignment |
|---|---|---|
| accept | RESERVED → ON_TRIP (same trip) | ASSIGNED → ACCEPTED |
| cancel | RESERVED → AVAILABLE, clear trip, restore index key | ASSIGNED → CANCELLED |
| complete | ON_TRIP → AVAILABLE, clear trip, restore index key | ACCEPTED → COMPLETED |

Repeating an operation that is already applied returns the current state (200,
idempotent); repeating it in a state the lifecycle forbids is a 409. Losing a race
is resolved by re-reading the assignment, never by guessing.

### 11.6 Why this is concurrency-safe

* Two trips cannot reserve one driver: the driver condition (`status = AVAILABLE
  AND attribute_not_exists(activeTripId)`) fails for the loser, and its transaction
  is cancelled as a whole.
* One trip cannot get two drivers: the assignment `Put` is conditional on
  `attribute_not_exists(tripId)`, and `tripId` is the partition key.
* No partial reservations: DynamoDB applies a transaction entirely or not at all,
  so "driver reserved, assignment missing" cannot exist.
* No Java locks, no `synchronized`, no in-memory state: correctness is enforced by
  the database, so it holds across instances and restarts.
* All reads that drive decisions are `consistentRead = true`, except the GSI query
  which cannot be — and whose staleness the conditions already absorb.

The tests that prove it (real DynamoDB Local, real HTTP, latch-released threads):

| Test | Setup | Asserted outcome |
|---|---|---|
| A | 1 driver, 8 different trips, 8 concurrent | exactly one 201; seven 409 `NO_DRIVER_AVAILABLE`; one assignment row; driver RESERVED by the winner |
| B | 1 driver, 8 identical requests, same trip | all succeed; exactly one 201 and seven 200 replays; one assignment row; driver reserved once |
| C | 2 drivers, 2 trips, concurrent | both 201, on different drivers, two assignment rows |

### 11.7 Configuration

| Variable | Default | Purpose |
|---|---|---|
| `RAAHI_DYNAMODB_ENDPOINT` | `http://localhost:8000` | DynamoDB Local endpoint (compose: `http://dynamodb:8000`) |
| `AWS_REGION`, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` | `us-east-1`, `local`, `local` | dummy local credentials |
| `DISPATCH_DRIVERS_TABLE` / `DISPATCH_ASSIGNMENTS_TABLE` | `raahi-drivers` / `raahi-assignments` | table names |
| `DISPATCH_DEFAULT_RADIUS_KM` / `DISPATCH_MAX_RADIUS_KM` | `5` / `10` | search radius default and ceiling |
| `DISPATCH_STALE_LOCATION_AFTER` | `5m` | positions older than this are not dispatched |
| `DISPATCH_CELL_PRECISION` | `5` | geohash precision (index AND query) |
| `DISPATCH_TABLE_READY_TIMEOUT` | `60s` | how long startup waits for table/index ACTIVE |

### 11.8 Optimistic concurrency on the driver item

Dispatch is not the only writer of a driver. A driver going online, a device
reporting a position and a reservation can all be in flight at the same instant,
and each of them is a read-modify-write over the same item. The guard is a single
mechanism, `RevisionGuard`, applied by every write path:

```
SET ..., #revision = :newRevision
IF  <status/location conditions> AND #revision = :expectedRevision
```

* The caller reads the driver (revision *r*), plans the change, and the write
  carries `expectedRevision = r` and stores `r + 1`.
* If anything else wrote the item in between, the condition fails, the write does
  nothing, and the repository reports "lost the race" instead of throwing — for
  driver traffic that is an expected outcome, not an error.
* The service reacts by re-reading and re-planning: `DriverService` up to three
  times for availability and location, `DispatchService` up to three times for a
  lifecycle transition. Exhausting the budget is a 409 `CONCURRENT_UPDATE`, never
  a silent overwrite.
* Revision 0 is the migration path: items written before the counter existed carry
  no attribute, so the condition accepts `attribute_not_exists(revision)` exactly
  once and the write initialises the field. Two writers that both read "missing"
  cannot both land — the first one creates it.
* A reservation and a transition are transactions over two items; both driver
  legs carry the same guard, so a stale `availabilityKey` can never be written
  back over a fresh one. The transition leg's condition is
  `#s = :expectedStatus AND <activeTripId condition> AND #revision = :expectedRevision`,
  and its update stores `#revision = :newRevision`.

The guard is not optional per path, and the tests hold it to that:

* `DriverTransitionRaceIT` forces each order of a location update against a
  cancel and against a completion (four tests), plus three consecutive stale
  transition attempts. In every case the stale write is refused, the persisted
  revision, coordinates, `geoCell`, `availabilityKey` and assignment status are
  asserted, and the nearby-search result is checked over HTTP.
* `LifecycleContentionIT` releases concurrent accept/cancel, two admits of the
  same accept and four completions from a latch, and asserts mutual exclusion
  plus exactly one revision increment.
* `DriverServiceTest` / `DispatchServiceTest` prove the retry and exhaustion
  semantics at unit level: a revision conflict is re-planned, and exhausting the
  bounded budget is a 409 `CONCURRENT_UPDATE`.

Classification order matters: a transaction that touches both records reports
the assignment condition before the driver's, so a fully stale snapshot reads as
`ASSIGNMENT_CONFLICT` (no retry possible), while a driver-only conflict reads as
`DRIVER_CONFLICT` (retry with a fresh read).

The unit tests assert the guard itself (the write carries the revision that was
read; a conflict is re-planned and eventually reported), and the integration
tests exercise it end to end: `DriverApiIT.outOfOrderLocationIsIgnored` and the
concurrency suite run real conditional writes against DynamoDB Local.

---

## 12. Payment Service

`docs/PAYMENT_DESIGN.md` is the full treatment. The decisions that matter at
the architecture level:

**Own schema, shared container.** The service uses the `payment` schema of the
same PostgreSQL 16 instance (`currentSchema=payment` in the JDBC URL, Flyway
`default-schema: payment`, Hibernate `default_schema`). No cross-schema read or
write: `trip_id` is an opaque reference, deliberately not a foreign key, so the
Trip Service's storage could move without touching this one.

**Money is never a float and never an aggregate-only number.** `NUMERIC(12,2)`
in the database and `BigDecimal` in Java, rounded once with HALF_UP at the
boundary. The ledger, not the payment row, is the record of what moved: a
payment's `refunded_amount` is a balance for the API, while every cent that
moved exists as an entry.

**The ledger is the audit trail.** Journals and entries are append-only
(`BEFORE UPDATE OR DELETE` triggers). A refund is a new, reversing journal.
Balance is enforced three times: by construction in `LedgerJournal.balanced`,
by a CHECK on the journal's stored totals, and by a deferred constraint trigger
that recomputes the entry sums at COMMIT. One operation can post at most one
journal (`UNIQUE (operation, operation_reference)`).

**Provider calls sit outside database transactions.** Authorize, capture and
void call the provider first, then commit a short, row-locked transaction. The
provider reference is derived deterministically from the payment and operation,
so a retry after "provider succeeded, application died" reaches the provider as
the same operation. Refunds reserve the amount in a first short transaction,
call the provider, then post the ledger in a second one; an interrupted refund
is resumed by the same idempotency key.

**Idempotency is a table, not a cache.** `payment_operations` stores the exact
response per key; the unique index serialises concurrent duplicates, and the
record commits with the financial write. Losing that atomicity would allow a
key without its effect (or the reverse).

**Lock ordering matters.** The row lock on `payments` is taken *before* the
idempotency insert. The insert carries a foreign key to that row, so it takes a
`KEY SHARE` lock; taking `FOR UPDATE` afterwards deadlocks against a concurrent
request doing the same in the opposite order. This was found by the concurrency
suite, not by review.

**Lifecycle and HTTP.** `PaymentStatus.allowedNext()` is the only transition
table; the service and the controller contain no `if` on status. Illegal moves
are 409; a provider decline is 402 with a committed `FAILED` state; an unknown
provider outcome is 502 with the state untouched, because guessing would be
worse than asking the client to retry.

---

## 13. Trip → Dispatch messaging (M4.1)

The first asynchronous workflow. Trip creation and driver assignment are two
transactions in two services, connected by two SQS queues on ElasticMQ. No
service reads the other's storage and no synchronous HTTP call is involved.

### 13.1 The flow

```
POST /api/v1/trips
  └─ one PostgreSQL transaction: trips row + trip_outbox row (TripRequested)
       └─ outbox publisher (scheduled) ──> raahi-dispatch-commands
             └─ Dispatch consumer: verify HMAC, validate, inbox check
                  └─ one DynamoDB transaction:
                       driver -> RESERVED, assignment, dispatch-inbox, dispatch-outbox
                          └─ relay (scheduled) ──> raahi-trip-events (DriverAssigned)
                                └─ Trip consumer: verify, inbox, trip -> DRIVER_ASSIGNED
```

`DispatchUnavailable` takes the same return path when no candidate can be
reserved; the trip stays `REQUESTED` with `dispatchStatus=UNAVAILABLE`, so a
later attempt can be started without pretending the ride was assigned.

### 13.2 Outbox

**Trip (PostgreSQL).** `trip_outbox` is written in the same transaction as the
trip. The publisher claims work with
`UPDATE … WHERE id IN (SELECT … FOR UPDATE SKIP LOCKED) RETURNING …`, which
moves `next_attempt_at` forward by a lease. The row is invisible to other
publishers for the lease, no lock is held over the network call, and a process
that dies mid-send lets the lease expire: the stored envelope is retried with
the same `eventId`. Failed sends get exponential backoff (0.5 s doubling, capped
at 30 s) and a bounded attempt count is visible in the row.

**Dispatch (DynamoDB).** The outbox item is part of the assignment transaction,
so an assignment cannot exist without its `DriverAssigned` record, and an inbox
record cannot be acknowledged without the assignment. The relay claims a row by
a conditional update on `nextAttemptAt` (optimistic lease), sends, then marks
`PUBLISHED`. Two relays cannot claim the same row; a crashed relay's row becomes
eligible when the lease expires.

### 13.3 Inbox

**Trip (PostgreSQL).** `trip_inbox` has `event_id` as primary key and
`(aggregate_id, aggregate_version)` unique. Both constraints are resolved with
`ON CONFLICT DO NOTHING` inside the same transaction as the state change, so the
same message twice, or a stale version of the same state, applies once.

**Dispatch (DynamoDB).** The inbox item is written inside the assignment
transaction with `attribute_not_exists(eventId)`. A redelivered command cannot
reserve a second driver because the condition cancels the whole transaction,
which is reported as `DUPLICATE_EVENT` and acknowledged.

### 13.4 Delivery, crashes and ordering

At-least-once, as documented in `docs/EVENT_CONTRACTS.md`. The two crash windows
this design accepts are:

* **Publisher:** `SendMessage` succeeded, process died before `PUBLISHED`, the
  row is published again with the same `eventId`. Consumers deduplicate.
* **Consumer:** the transaction committed, process died before `DeleteMessage`;
  the message is redelivered and the inbox makes it a no-op.

Ordering is enforced per aggregate: a consumer that has applied version *n*
cannot apply an older version because of the unique constraint, and an event
that contradicts the lifecycle is rejected by the domain (and retried, then
dead-lettered) rather than silently ignored. Version gaps are not possible in
M4.1 because consumed events are all version 2; an unknown or unsupported
version is a validation failure, never an acknowledgement.

### 13.5 Signing

Envelopes are signed with HMAC-SHA256 over a canonical string (sorted-key JSON
payload plus fixed metadata fields, unit-separated). Both services implement the
codec independently — no shared module — and both assert the same published test
vector, so a divergence in canonicalisation fails a test rather than producing
messages the other side silently rejects. The secret comes from
`RAAHI_EVENT_HMAC_SECRET`, must be at least 32 characters, and the service
refuses to start without it; the local value in `.env.example` is explicitly a
development placeholder.

### 13.6 Failure taxonomy

| Situation | Handling |
|---|---|
| Bad signature / malformed JSON / unknown type / bad payload | not acknowledged; retried; DLQ after the queue's receive limit |
| Duplicate event id | acknowledged, no state change |
| Trip already assigned (different event id) | inbox recorded, acknowledged |
| No driver available | `DispatchUnavailable` recorded atomically with the inbox, acknowledged |
| DynamoDB conditional conflict on the driver | next candidate, then `DispatchUnavailable` |
| Unexpected outbox conflict | hard failure, not retried as "driver taken" |
| Unknown trip on the Trip side | not acknowledged; retried; DLQ |

### 13.7 Queues

`raahi-dispatch-commands` (Trip → Dispatch) and `raahi-trip-events`
(Dispatch → Trip), each with a DLQ at `maxReceiveCount=5`. The test runners use
`*-test` queues with the same shape (DLQ at 2) so a test run cannot steal or leak
messages from the running services.

### 13.8 Verified against real infrastructure

No mocked broker, database or queue in these tests. Each row was executed against
PostgreSQL 16, DynamoDB Local and ElasticMQ in Compose.

| Scenario | Test |
|---|---|
| Trip + outbox commit together; a rollback leaves neither | `TripOutboxIT` A |
| Publish reaches the dispatch queue and marks the row | `TripOutboxIT` B |
| Publisher crash after send → same bytes, same `eventId` resent | `TripOutboxIT` C |
| Four concurrent publishers publish each event once | `TripOutboxIT` K |
| Driver + assignment + inbox + outbox are one transaction | `DispatchEventConsumerIT` D/E |
| `DispatchUnavailable` recorded atomically | `DispatchEventConsumerIT` F |
| Duplicate command reserves one driver | `DispatchEventConsumerIT` D |
| Duplicate `DriverAssigned` applies once | `TripEventConsumerIT` J |
| Stale and contradicting aggregate versions | `TripEventConsumerIT` H |
| Consumer crash before commit leaves no trace; redelivery applies | `TripEventConsumerIT` L |
| Consumer crash after commit, before `DeleteMessage` | `TripEventConsumerIT` L, `DispatchEventConsumerIT` L |
| Invalid HMAC never acknowledged | `TripEventConsumerIT`, `DispatchEventConsumerIT` I |
| Malformed payload / unknown schema never acknowledged | `TripEventConsumerIT` I |
| Repeatedly failing message parked in the DLQ byte-for-byte, redrive works | `TripEventConsumerIT` I |
| HTTP → SQS → DynamoDB → SQS → HTTP | `M4EndToEndIT` L |

Synchronisation is explicit: bounded polling with deadlines, `ChangeMessage-
Visibility`/purge where the broker state matters, and real transactions. No
assertion depends on a fixed sleep.

**ElasticMQ limitation.** ElasticMQ implements the dead-letter *policy*
(`maxReceiveCount` → `<queue>-dlq`) but has no redrive API — the AWS
`StartMessageMoveTask`/console redrive has no local equivalent. The redrive test
therefore performs the operator action explicitly: it reads the dead message,
verifies the body byte-for-byte, re-sends the corrected event and deletes the DLQ
entry. What cannot be exercised locally is the broker-side bulk move itself.

## 14. Trip → Payment messaging (M4.2)

Completes the ride: the driver finishes, Dispatch says so, Trip completes the
trip, and Payment captures the authorization it already holds. Same three pieces
as §13 — signed envelope, transactional outbox, durable inbox — applied one hop
further.

### 14.1 The extra hops

```
POST /internal/v1/dispatch/assignments/{tripId}/accept
  └─ DynamoDB tx: driver ON_TRIP, assignment ACCEPTED, outbox AssignmentAccepted (v3)
       └─ raahi-trip-events → Trip: DRIVER_ASSIGNED → DRIVER_ARRIVING → IN_PROGRESS

POST .../complete
  └─ DynamoDB tx: driver AVAILABLE, assignment COMPLETED, completedAt, revision+1,
     outbox AssignmentCompleted (v4)
       └─ raahi-trip-events → Trip: IN_PROGRESS → COMPLETED (completedAt)
            └─ PostgreSQL tx: trips row + trip_inbox row + outbox TripCompleted (v5)
                 └─ raahi-payment-commands → Payment: capture
```

### 14.2 Why the completion transaction is three records

`applyTransition` writes the driver, the assignment and the outbox item in one
`TransactWriteItems`. Adding a fourth writer (a separate "publish" step) would
reintroduce exactly the gap M4.1 closed: a completed assignment with no event.
The repository therefore takes an optional `OutboxMessage` and appends its `Put`
to the same transaction; `null` means "this transition produces no event"
(cancellation).

### 14.3 Two legal steps from one acceptance event

`TripStatus` has no shortcut from `DRIVER_ASSIGNED` to `IN_PROGRESS`. Rather than
invent a Dispatch state machine that does not exist, `Trip.startTrip` applies
`DRIVER_ASSIGNED → DRIVER_ARRIVING → IN_PROGRESS`, each validated by the same
transition table. `DRIVER_ARRIVING` is therefore transient in M4.2 — a real
"driver started the ride" action is M4.3 work.

### 14.4 Capture: where the transaction stops

The provider is called between two transactions, deliberately:

1. read the payment (no lock) and verify it is AUTHORIZED for this trip/amount/currency;
2. `gateway.capture(operationReference(paymentId, "CAPTURE"), …)` — outside any transaction;
3. one transaction: lock the payment row, claim the inbox, re-check the status,
   post the journal, move the payment to CAPTURED, complete the operation row;
4. delete the SQS message.

Crash between 2 and 3: the provider has the capture, the database has nothing;
the retry presents the identical reference and the provider replays its approval,
so exactly one capture is booked. Crash between 3 and 4: the inbox already holds
the event id, so the redelivery is a no-op. Two concurrent deliveries: both call
the provider with the same reference, the row lock serialises them, and the loser
finds the claimed inbox or a CAPTURED payment.

Exactly-once **financial effect** is the guarantee. Exactly-once delivery is not
claimed anywhere.

### 14.5 Verified against real infrastructure

| Scenario | Test |
|---|---|
| Completion writes exactly one event in the lifecycle transaction | `AssignmentCompletionEventIT.completionEmitsOneEvent` |
| Acceptance emits once; repeating emits nothing | `AssignmentCompletionEventIT.acceptanceEmitsOneEventAndIsIdempotent` |
| An illegal completion emits no event | `AssignmentCompletionEventIT.illegalCompletionEmitsNoEvent` |
| Trip consumes acceptance → IN_PROGRESS | `TripEventConsumerIT.assignmentAcceptedStartsTheRide` |
| TripCompleted atomic with trip completion + inbox | `TripEventConsumerIT.assignmentCompletedCompletesTripAndEnqueuesPaymentEvent` |
| Out-of-order completion rejected, not applied | `TripEventConsumerIT.completionBeforeStartIsRejected` |
| Payment consumes TripCompleted and captures | `PaymentCaptureIT.consumesTripCompletedAndCaptures` |
| Non-AUTHORIZED payment never captured | `PaymentCaptureIT.doesNotCapturePaymentInInvalidState` |
| Duplicate TripCompleted → one capture | `PaymentCaptureIT.duplicateDeliveryDoesNotCaptureTwice` |
| Provider succeeded, app crashed before commit, retry recovers | `PaymentCaptureIT.gatewaySucceededButCommitCrashedThenRecovers` |
| Commit then crash before delete → harmless redelivery | `PaymentCaptureIT.commitBeforeDeleteIsAbsorbedOnRedelivery` |
| Two concurrent deliveries → one capture, one journal | `PaymentCaptureIT.concurrentDeliveriesCaptureOnce` |
| Invalid HMAC rejected | `PaymentCaptureIT.invalidSignatureIsRejected` |
| Unauthorized payment leaves the event on the queue | `PaymentCaptureIT.unauthorizedPaymentLeavesEventOnQueue` |
| Full ride, HTTP only, capture never called | `M4_2EndToEndIT.fullRideToCapturedPayment` |

---

## 15. Cancellation and compensation (M4.3)

Cancellation is the only flow that travels backwards through all three services,
and it can arrive at any point in a ride's life. The rule is therefore not
"cancel the trip" but "record precisely what this cancellation could and could
not undo" — and no message is acknowledged until that record is durable.

### 15.1 One event, two compensations

The Trip Service writes `TripCancelled` (schema v6) into `trip_outbox` inside the
same transaction that moves the trip to `CANCELLED`. The publisher fans it out to
`raahi-dispatch-commands` and `raahi-payment-commands`. Neither consumer knows
about the other, and neither is called synchronously.

### 15.2 Dispatch: tombstone before reservation

`TripRequested` and `TripCancelled` share a queue, so they can arrive in either
order. The tombstone table `raahi-dispatch-cancellations` (key `tripId`) is what
makes ordering irrelevant:

* cancellation with no assignment → tombstone + inbox in one `TransactWriteItems`;
* a later `TripRequested` reads the tombstone first and returns `CANCELLED`
  without touching a driver;
* cancellation of an `ASSIGNED` reservation → driver update (revision-guarded),
  assignment update and inbox put in one transaction;
* `ACCEPTED` assignment → conflict recorded, driver untouched.

The availability index needs no separate write: the driver update already
recomputes `availabilityKey`, so releasing the driver restores its place in the
geospatial index by construction. A second write could leave a driver
`AVAILABLE` but undiscoverable.

### 15.3 Payment: guard before money

`payment_trip_cancellations` (Flyway V3, key `trip_id`) answers two questions the
event inbox cannot: *may a payment exist for this trip* and *may this
authorization proceed*. Both HTTP paths (`POST /payments`, `POST
/payments/{id}/authorize`) consult it and answer `409 TRIP_CANCELLED`.

| Payment state | Cancellation does | Outcome |
|---|---|---|
| none | writes the guard | `NO_PAYMENT` |
| `CREATED` | → `FAILED` | `PAYMENT_FAILED` |
| `AUTHORIZED` | provider void, then → `VOIDED` | `VOIDED` |
| `VOIDED` / `FAILED` / `REFUNDED` | nothing | recorded |
| `CAPTURED` / `PARTIALLY_REFUNDED` | nothing reversed | `CONFLICT_CAPTURED` |

`CREATED → FAILED` is deliberate: the state machine has no `CREATED → VOIDED`
edge, because an unauthorized payment has no authorization to void.

### 15.4 The window that remains by design

Propagation is asynchronous, so a payment can be *created* in the milliseconds
between the trip being cancelled and the guard being written. That window is
closed for money, not for rows: the cancellation consumer fails or voids whatever
payment it finds, and authorization is refused once the guard lands. No flow can
end with money moved for a cancelled trip, which is the guarantee that matters.
`M4_3EndToEndIT.cancellationBeforeAssignment` asserts exactly that, on either
side of the race.

### 15.5 Verified against real infrastructure

| Scenario | Test |
|---|---|
| cancellation before the payment exists | `PaymentCancellationIT.cancellationBeforePaymentIsPersisted` |
| creation and authorization blocked | `PaymentCancellationIT.guardBlocksCreateAndAuthorize`, `guardBlocksAuthorization` |
| `CREATED → FAILED`, no ledger entries | `PaymentCancellationIT.createdPaymentFails` |
| `AUTHORIZED → VOIDED` exactly once | `PaymentCancellationIT.authorizedPaymentIsVoidedOnce` |
| captured → conflict, no reversal | `PaymentCancellationIT.capturedPaymentProducesConflict` |
| tampered signature writes no guard | `PaymentCancellationIT.invalidSignatureIsRejected` |
| commit then lost acknowledgement | `PaymentCancellationIT.commitBeforeDeleteIsAbsorbedOnRedelivery` |
| tombstone before `TripRequested` | `DispatchCancellationIT.cancellationBeforeRequestLeavesTombstone` |
| release: driver, revision, index, inbox | `DispatchCancellationIT.assignedReservationIsReleased` |
| cancellation wins the reservation race | `DispatchCancellationIT.cancellationWinsRace` |
| `ACCEPTED` never released | `DispatchCancellationIT.acceptedAssignmentIsNotReleased` |
| duplicate cancellation idempotent | `DispatchCancellationIT.duplicateCancellationIsIdempotent` |
| full assigned-ride cancellation over HTTP | `M4_3EndToEndIT.assignedRideCancellation` |
| cancelled-before-assignment cannot be paid | `M4_3EndToEndIT.cancellationBeforeAssignment` |

---

## 16. Internal request authentication (M4.4)

The public API is open by design; `/internal/**` and `/ops/**` are not. Those
endpoints move drivers and complete rides, so a caller has to prove it holds the
shared signing secret on every request.

### 16.1 What is signed

```
METHOD \n path?query \n timestamp \n nonce \n sha256hex(body)
```

Signed with HMAC-SHA256 and sent as `X-Raahi-Signature` alongside
`X-Raahi-Timestamp` (epoch seconds) and `X-Raahi-Nonce` (one-time value).

Every part that can change the meaning of a request is covered: the verb, the
exact target, when it was made, a value used once, and the exact body bytes. A
signature lifted from one endpoint cannot be replayed against another, and a body
swapped in flight invalidates it. Signatures are compared with
`MessageDigest.isEqual`, so a wrong value cannot be discovered byte by byte.

### 16.2 Why 401 and 403 mean different things

| Condition | Status | Code |
|---|---|---|
| headers missing | 401 | `MISSING_INTERNAL_SIGNATURE` |
| signature does not match | 401 | `INVALID_INTERNAL_SIGNATURE` |
| timestamp outside the window | 403 | `STALE_INTERNAL_REQUEST` |
| nonce already used | 403 | `REPLAYED_INTERNAL_REQUEST` |

401 says "you are not who you claim"; 403 says "this request is no longer
valid". A caller can tell a clock problem from a key problem without reading
logs.

### 16.3 Fail-closed configuration

`raahi.internal-auth.enabled` defaults to `true` and
`raahi.internal-auth.secret` to empty; a `@PostConstruct` refuses to start when
authentication is enabled with a secret shorter than 32 characters. The failure
mode of a missing configuration is therefore "does not start", never "accepts
anybody". The secret is read from `RAAHI_INTERNAL_AUTH_SECRET` and is never
logged: rejections log the path, method, status and code only.

### 16.4 Replay protection is per instance

`ReplayCache` keeps nonces in a bounded, TTL'd map inside the process. With one
instance that is sufficient. **With two or more instances behind a load
balancer, a replay aimed at a different instance would pass** — the timestamp
window (300 s by default) is the only remaining defence. Closing it properly
means a shared store (the DynamoDB table the service already talks to, or the
PostgreSQL instance) with the claim written before the request is served. That
is deliberately deferred rather than faked with an in-memory "shared" cache.

### 16.5 Bodies are re-served, not consumed

The filter reads the body to hash it and then hands a wrapper downstream, so
controllers still see the exact bytes. Reading without re-serving would break
every POST on an internal endpoint in a way that looks like a binding bug.

### 16.6 Callers

* `InternalSigningInterceptor` in the dispatch suite and `InternalSigning` in the
  trip E2E tests sign the same way the production filter verifies.
* `scripts/smoke-test.sh` signs with OpenSSL from the same canonical string.
* The E2E and smoke callers prove the implementation is not Java-specific: the
  shell path exercises exactly the same bytes.

---

## 17. Operator tooling (M4.4B)

`/ops/v1` turns the durable failure records of M4.3 into something a human can
act on, without giving that human a way to rewrite history.

### 17.1 Three rules

1. **No financial rewrite.** No endpoint posts, edits or deletes a ledger entry.
   A captured payment can only be marked `REFUND_REQUIRED`; moving money remains
   the refund workflow's job, with its own journals and limits.
2. **Attributable.** Every action writes `ops_audit` in the same transaction as
   the change it describes, with the actor from `X-Raahi-Actor`.
3. **Single owner per retry.** A conflict is claimed by one conditional UPDATE,
   so an operator and the background worker cannot both call the provider.

### 17.2 Reconciliation

`PaymentOpsService.reconcile` is the one code path for both the HTTP endpoint and
`PaymentReconciliationJob`. The claim:

```sql
UPDATE payment_trip_cancellations
   SET reconcile_attempts = reconcile_attempts + 1, last_reconcile_at = ?
 WHERE trip_id = ? AND resolution IS NULL AND reconcile_attempts < 3
```

Zero rows = not mine to do. Three attempts is the cap; after that a conflict
waits for a human rather than being retried forever. The provider call happens
outside any transaction and always uses the same reference, so a provider that
already acted replays.

`VOID_UNKNOWN` is deliberately absent from this loop: an unknown provider answer
is not stored as an outcome, the message stays on the queue and SQS redelivery
retries it. Treating "unknown" as "failed" would be the one unrecoverable error.

### 17.3 DLQ replay

Replay republishes the **exact bytes** from the DLQ, so event id, correlation id,
schema version and signature survive by construction. Decoding verifies the HMAC
first, so a tampered message cannot be pushed back in; it stays in the DLQ and is
reported. A message id that was already replayed once is quarantined rather than
cycled. The DLQ copy is deleted only after the publish succeeded, and the queue is
taken from configuration — an operator cannot name an arbitrary queue.

### 17.4 What is visible where

| Question | Endpoint |
|---|---|
| Which payments are stuck? | `GET /ops/v1/payments/conflicts` |
| Retry this one | `POST /ops/v1/payments/{id}/reconcile` |
| The provider says otherwise | `POST /ops/v1/payments/{id}/resolution` |
| Which cancellations hit an occupied driver? | `GET /ops/v1/dispatch/incidents` |
| What died in the DLQ, and why? | `GET /ops/v1/messaging/dlq` |
| Push it back | `POST /ops/v1/messaging/dlq/replay` |
| Who did what? | `GET /ops/v1/audit` |


---

## 18. Observability (M4.4C)

The goal is one ride traceable across three services without adding a tracing
vendor. Correlation ids in envelopes plus structured logs answer the question
"what happened to trip X, and in which service" with only the local stack.

### 18.1 Correlation contract

`CorrelationFilter` runs before authentication and is the only producer of
request identity:

1. `X-Correlation-ID` is accepted when it matches `^[A-Za-z0-9._-]{8,64}$`.
2. Otherwise a UUID is generated. An invalid value is **replaced, not
   rejected** — observability must not break a ride, and an attacker-controlled
   string must not enter a log file or a label.
3. The value goes into the MDC, is echoed on the response, and is removed in a
   `finally` block.

`X-Causation-ID` is separate and optional: it names the event or request that
caused this one. `causationId` is therefore never generated — "no cause" is a
real answer.

Trip passes the request id into `TripRequested`; Dispatch copies it into
`DriverAssigned` and sets `causationId` to the TripRequested event id; Trip's
`AssignmentCompleted` handling copies it into `TripCompleted`; Payment's consumer
restores it from the envelope before touching the payment. A duplicate delivery
re-applies the same envelope, so redelivery does not create a second identity.

### 18.2 Why the MDC is cleared twice

Consumers clear before each message *and* in a `finally`. The first clear protects
against a value leaked by something outside the loop; the second protects the
thread pool from the message just handled. Both are cheap; one without the other
leaves a path where a pooled thread logs under another ride's id.

### 18.3 JSON logging

`JsonLogLayout` is a whitelist: timestamp (UTC), level, service, logger, thread,
correlationId, causationId, eventId, eventType, aggregateId, operation, outcome,
message and exception class/message. It never enumerates headers, bodies or the
environment, which is what makes "no secrets in logs" a property of the design
rather than a review checklist. The layout escapes quotes, backslashes and
control characters, so a stack trace or a payload fragment cannot break the
one-object-per-line contract.

The `text-logs` Spring profile swaps the appender for a human-readable pattern;
the JSON appender remains the default because Docker output is consumed by tools.

### 18.4 Metrics and cardinality

Micrometer counters are registered once per bounded label set. Business ids are
never labels: a trip id as a label would create a new time series per ride and
make the scrape endpoint grow without bound. The ids stay in logs, where they are
searched by value.

Queue depth and payment backlog are refreshed by scheduled probes rather than
evaluated during a scrape. A scrape-time callback would turn Prometheus's interval
into broker or database load, and a failing callback would make the metrics
endpoint itself unhealthy. A failed probe keeps the last value: reporting zero
would read as "the backlog drained".

HTTP metrics come from Boot's `http_server_requests_seconds_*`, whose `uri` label
is the controller template (`/api/v1/trips/{tripId}`), not the concrete path.

### 18.5 Health: alive versus ready

| Group | Contents | Failure means |
|---|---|---|
| liveness | `livenessState` | the process cannot make progress; restart it |
| readiness | `readinessState`, `db`, `messaging`, `dynamodb` | do not send traffic or expect event processing yet |

Docker health checks use **liveness**. If they used the composite health, an
ElasticMQ restart would mark three healthy containers unhealthy and, with a
restart policy, produce a restart loop that fixes nothing. Readiness is the
signal a load balancer or an orchestrator should use.

The `messaging` indicator reports the last queue-depth probe and is `UP` before
the first probe (`probed=false`), so start-up ordering does not flap.

### 18.6 Management surface

`/actuator/health` and `/actuator/info` are open for health checks.
`/actuator/metrics` and `/actuator/prometheus` require a bearer token
(`RAAHI_MANAGEMENT_TOKEN`, constant-time comparison). No `env`, `beans`,
`heapdump`, `threaddump`, `configprops` or `shutdown` endpoint is exposed.
Prometheus carries the token in its scrape configuration.

### 18.7 Monitoring stack

Prometheus and Grafana are an optional Compose profile. Prometheus scrapes the
three services over the compose network; Grafana is provisioned from files
(datasource + dashboard provider + dashboard JSON), so a fresh clone renders the
dashboard with no account and no internet. The application containers have no
dependency on either.


---

## 19. Performance and resilience (M4.5)

Measured, not asserted. Eight k6 scenarios ran at 1/5/10/25 VUs against the real
Compose stack; raw evidence is in `loadtest/results/`.

### 19.1 Where the time goes

Synchronous CRUD (trip create/read, payment create/authorize, cancel) scales to
600–1200 req/s at 25 local VUs with p95 below 100 ms. Dispatch assignment and
driver registration are DynamoDB-write-bound: p50 grows from ~20 ms to ~140–370 ms
as concurrency rises, and one 25-VU stage produced an 11 s p99 while a 20k-message
queue backlog existed.

The asynchronous pipeline is the binding constraint. Each dispatch command costs
an inbox read, a nearby search and a conditional transaction, settling at ~15–20
events/s. A trip-creation burst therefore accumulates outbox rows and queue
messages; the queue is the designed buffer, but its drain rate sets recovery time.

### 19.2 The one change the measurements justified

`OutboxPublisher` previously claimed one 20-row page per 500 ms tick. It now
drains up to `publisher-max-batches-per-tick` pages, stopping on a short page.
Publish throughput roughly doubled (40 → 80 events/s, limited by sequential SQS
sends). Per-event logs moved to DEBUG with one batch summary at INFO, so a 76k-row
backlog does not multiply log volume. `DispatchEventConsumer` also gained a
bounded multi-page poll, but measurement showed the consumer is limited by
DynamoDB work per event, not by polling; that change is recorded as unjustified.

### 19.3 Failure behaviour

Service restarts recover in 9–47 s including JVM start. ElasticMQ and PostgreSQL
outages leave the HTTP API alive (liveness) while readiness fails; outbox rows
accumulate and drain once dependencies return, with no restart loop. DynamoDB
restart reconnects within 9 s. Ledger triggers and unique constraints make a
duplicate financial effect impossible even under redelivery.

### 19.4 Not claimed

No availability target, no production throughput, no multi-instance replay
protection, and no explanation yet for two isolated ~120 s request outliers.
