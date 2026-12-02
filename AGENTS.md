# AGENTS.md — working agreement for this repository

Everything a new session (human or AI) needs before changing code here.
Read this first, then `docs/ARCHITECTURE.md` for the design rationale.

---

## 1. What this repository is

Raahi, a ride-hailing backend built as a portfolio-grade system for a backend
engineering role. It is being built **incrementally, one service per milestone**:

| Milestone | Service | State |
|---|---|---|
| M1 | Trip Service + local infrastructure | implemented |
| M2 | Dispatch Service | implemented and hardened |
| M3 | Payment Service | implemented |
| M4.1 | Reliable Trip ↔ Dispatch messaging (outbox/inbox, HMAC) | implemented |
| M4.2 | Automated payment capture on trip completion | implemented |
| M4.3 | Cancellation and distributed failure recovery | implemented |
| M4.4A | Internal request authentication | implemented |
| M4.4B | Operator tooling, reconciliation, DLQ replay | implemented |
| M4.4C | Observability (metrics, structured logs) | not started |

`docs/ROADMAP.md` holds the detail. **Do not build ahead of the current
milestone** — the value of this repository is that each layer is finished,
tested and explained, not that it has many half-features.

---

## 2. Non-negotiable platform constraints

| Constraint | Value |
|---|---|
| Language level | **Java 8** (`<java.version>1.8</java.version>`) |
| Framework | **Spring Boot 2.7.18** (not 3.x) |
| Build | **Maven** |
| System of record | **PostgreSQL 16**, reached only through Flyway + JPA |
| Hot/geo store | **DynamoDB Local** (milestone 2+) |
| Messaging | **ElasticMQ** (SQS-compatible, milestone 2+) |
| Tests | **JUnit 5 + Mockito** |
| Execution | **Docker only** — the host has no JDK installed |

Hard rules:

* No AWS account, credentials, cloud resources or paid APIs. Everything runs in
  containers on the local machine.
* No Spring Boot 3/4, no Java 11+ language features (no `var`, no records, no
  text blocks, no `List.of`, no `Map.of`, no switch expressions).
* No JavaScript/Node/Python/Go implementation of application logic.
* Never hardcode credentials; everything comes from environment variables.
* The host shell is bash (git-bash/MSYS), not PowerShell.

---

## 3. Commands

The host has no Java, so all builds run in Docker.

```bash
# Start the stack (postgres, dynamodb, elasticmq, trip-service, dispatch-service)
docker compose up --build

# Detached
docker compose up --build -d

# Unit tests only (fast, no database) — run this in a tight loop
MSYS_NO_PATHCONV=1 docker run --rm \
  -v "C:/Users/user/Desktop/java_project/trip-service:/workspace" \
  -v raahi_maven-repository:/root/.m2 -w /workspace \
  maven:3.9.9-eclipse-temurin-8 mvn -B test

# Dispatch Service unit tests: same command, dispatch-service as the mount.
# 129 tests, no DynamoDB needed.
MSYS_NO_PATHCONV=1 docker run --rm \
  -v "C:/Users/user/Desktop/java_project/dispatch-service:/workspace" \
  -v raahi_maven-repository:/root/.m2 -w /workspace \
  maven:3.9.9-eclipse-temurin-8 mvn -B test

# Unit + integration tests (needs PostgreSQL from the compose stack)
docker compose --profile test run --rm trip-tests

# Dispatch unit + integration tests (needs DynamoDB Local; the profile starts it).
# Uses its own table names, so it never touches a running service's data.
docker compose --profile test run --rm dispatch-tests

# Payment unit + integration tests
docker compose --profile test run --rm payment-tests

# Cancellation paths only (fast loop while working on M4.3)
docker compose --profile test run --rm -T dispatch-tests \
  mvn -B -o test-compile failsafe:integration-test failsafe:verify \
  -Dit.test='DispatchCancellationIT'
docker compose --profile test run --rm -T payment-tests \
  mvn -B -o test-compile failsafe:integration-test failsafe:verify \
  -Dit.test='PaymentCancellationIT'

# Both M4.3 end-to-end scenarios over real HTTP (needs the running stack)
docker compose --profile e2e run --rm -T m4-e2e-tests \
  mvn -B -o test-compile failsafe:integration-test failsafe:verify \
  -Dit.test='M4_3EndToEndIT'

# API smoke test against the running stack (Trip + Dispatch; SKIP_DISPATCH=1
# checks only the Trip Service)
./scripts/smoke-test.sh

# Logs / status / teardown
docker compose logs -f trip-service
docker compose logs -f dispatch-service
docker compose ps
docker compose down            # keep volumes
docker compose down -v         # wipe data (also deletes the test database)
```

Windows note: when passing absolute host paths to `docker run -v`, use
`MSYS_NO_PATHCONV=1` and forward-slash Windows paths (`C:/Users/...`) so MSYS
does not rewrite the container-side path.

---

## 4. Code layout and the dependency rule

```
trip-service/src/main/java/com/raahi/trip/
├── api/          HTTP adapters: controller, DTOs, error handling
├── config/       typed configuration + Clock bean
├── domain/       entities, value objects, state machine, pricing, exceptions
├── repository/   Spring Data interfaces only
└── service/      use cases and transaction boundaries
```

| Layer | May depend on | Must never |
|---|---|---|
| `api` | `service`, `domain` value objects, `api.dto` | touch `repository`, contain business rules, expose entities |
| `service` | `domain`, `repository` | know about HTTP, `Request`/`ResponseEntity` |
| `domain` | JDK (+ JPA annotations on the entity) | depend on Spring services, HTTP, DTOs |
| `repository` | `domain` | contain business logic |

Concrete expectations when adding an endpoint:

1. DTO in `api/dto` with Bean Validation annotations **and** a domain-level
   guard for anything the annotations cannot express.
2. Controller method that only maps DTO → domain values, calls one service
   method, and maps the result back. No `if` on business state.
3. Service method with `@Transactional` (or `readOnly = true`) owning the use
   case.
4. Domain rule enforced inside the entity/value object, throwing a domain
   exception.
5. Mapping exception → HTTP status in `GlobalExceptionHandler` (one place).
6. Tests at the layer you changed; add an integration test if the change touches
   SQL, mapping or the wire format.

---

## 5. Conventions

**Money and time**
* Money: `BigDecimal`, `NUMERIC(10,2)`, round once at the end with `HALF_UP`.
  Never `double`/`float` for an amount.
* Time: `java.time.Instant` only. Never `Date`, `Calendar`, or `LocalDateTime`
  for a point in time. Never call `Instant.now()` inside domain code — inject
  `Clock` (already a bean).
* Every timestamp stored or returned is UTC.

**Identity**
* UUIDs for entity ids, generated in the application (no sequences).

**Persistence**
* Schema changes go through Flyway (`src/main/resources/db/migration/V<n>__*.sql`).
  Never edit an applied migration; add a new one.
* `ddl-auto` stays `validate`. If it fails at startup, the migration is wrong —
  do not switch to `update`.
* Entities keep a `protected` no-arg constructor for JPA and static factories
  for creation. Enum columns use `@Enumerated(EnumType.STRING)`.

**API**
* Versioned paths: `/api/v1/...`.
* Errors: always the `ApiError` shape with a stable `code`.
  400 invalid input, 404 missing resource, 409 state conflict, 500 unexpected.
* Validate at the boundary; semantic rules in the domain.

**Style**
* Constructor injection, `final` fields, no field injection, no Lombok.
* Small classes with one reason to change.
* Javadoc explains *why* a rule exists, not *what* the line does.
* Method and variable names read as prose; no abbreviations except `km`, `eta`,
  `id`.

---

## 6. Testing rules

* Tests must assert behaviour, not coverage. A test that would still pass with
  the feature deleted is not a test.
* Cover the interesting cases: boundaries (0, ±90, ±180), rounding, terminal
  states, missing data, concurrent state changes.
* Unit tests use fixed `Clock` values; integration tests use real HTTP and real
  PostgreSQL.
* Integration tests are `*IT` and run under failsafe (`mvn verify`). Never point
  them at the development database — they use `raahi_test`.
* Do not weaken an assertion to make a test pass. If it fails, find out why.
* Never claim a suite passed without running it; report real numbers.

---

## 7. Infrastructure rules

* `docker-compose.yml` is the single entry point. `docker compose up --build`
  must always bring up a healthy Trip Service at <http://localhost:8080>.
* New infrastructure goes into Compose with a health check and a named volume
  for data. No host bind mounts for database files.
* Images must be public and free. Pin major versions (`postgres:16-alpine`);
  avoid `latest` for anything whose schema or protocol matters.
* ElasticMQ queues are declared in `docker/elasticmq/elasticmq.conf`, each with
  a DLQ. Do not create queues ad hoc from application code.
* New environment variables: add them to `application.yml` (with a safe
  default), `docker-compose.yml`, and `.env.example`, in that order.

---

## 8. Definition of done for any change

1. `docker compose up --build` succeeds and `docker compose ps` shows all
   services healthy.
2. `mvn test` and `mvn verify` (via the `trip-tests` profile) pass — quote the
   real counts.
3. `./scripts/smoke-test.sh` passes against the running stack.
4. New behaviour is reachable through HTTP and documented in `README.md` /
   `docs/ARCHITECTURE.md`.
5. No secrets, no commented-out code, no `TODO` left behind without a matching
   entry in `docs/ROADMAP.md`.
6. `git status` shows only intended files (build output and `.env` are ignored).

---

## 9. Traps worth knowing before you start

* **Java 8 VM flags.** `-XX:MaxRAMPercentage` is a *double* flag on Java 8, so
  `75` is rejected with "Improperly specified VM option"; it must be `75.0`.
  This crash-looped the container once.
* **Flyway version.** Spring Boot 2.7 manages Flyway 8.5.x, which predates
  PostgreSQL 15/16. The POM pins `flyway.version=9.22.3` (the last line that
  still supports Java 8); on PostgreSQL 16 it logs "Flyway upgrade recommended"
  and migrates correctly. Do not downgrade it, and do not expect Flyway 10 (it
  needs Java 17).
* **`timestamp` vs `timestamptz`.** Hibernate 5.6 maps `Instant` to `timestamp`
  and schema validation compares JDBC type codes strictly, so the migration uses
  `timestamp` + `hibernate.jdbc.time_zone=UTC`. Switching the column to
  `timestamptz` without changing the mapping breaks startup validation.
* **`@Version` and `save()`.** `TripService.cancelTrip` returns
  `repository.save(trip)` on purpose: it makes the persisted instance explicit
  and keeps the version accurate in the response.
* **Java 8 `Duration`.** `Duration.toSeconds()` is Java 9+; on Java 8 use
  `getSeconds()`. The service Dockerfiles compile tests even with `-DskipTests`,
  so this fails the image build, not just a test run.
* **A 404 body has a `status` field too.** The `ApiError` shape puts the HTTP
  status in `status`, so `body.path("status").asText()` on a 404 reads `"404"`.
  Branch on `ResponseEntity.getStatusCodeValue()`, not on the body, when absence
  is one of the outcomes you are testing.
* **E2E needs a clean dispatch state.** The dispatcher picks the nearest free
  driver, so a driver left `AVAILABLE` by an earlier run can win the assignment
  and break an assertion of the form "my driver was chosen". Read
  `assignedDriverId` from the trip instead, or reset DynamoDB before the run.
* **Internal calls must be signed.** `/internal/**` and `/ops/**` reject an
  unsigned request with 401. New tests use `AbstractDispatchIT`'s `post/get/put`
  helpers (they sign) or `InternalSigningInterceptor`; shell callers use
  `prepare_signature` in `scripts/smoke-test.sh`. The canonical string is
  `METHOD \n path?query \n timestamp \n nonce \n sha256hex(body)` — signing the
  body before serialising it, or a path without the query, produces 401.
* **`setInterceptors`, not `getInterceptors().add(...)`.** RestTemplate only
  rebuilds its request factory inside the setter, so mutating the returned list
  silently sends unsigned requests.
* **Port 5432 may already be taken** by a local PostgreSQL. Change
  `POSTGRES_PORT` in `.env` if `docker compose up` reports a bind error.
* **DynamoDB Local runs as root** in Compose because named volumes are created
  root-owned; the image's default user cannot write to `-dbPath`.
* **The Maven cache** is the named volume `raahi_maven-repository` (test runner)
  and a BuildKit cache mount (image build); the first run downloads
  dependencies, later runs are fast.

### Idempotency and concurrency traps

* **One transaction, or the guarantee is gone.** Reservation, trip insert and
  key completion must stay inside the single `@Transactional` method
  `TripService.createTrip(...)`. Splitting them (e.g. `REQUIRES_NEW` for the
  reservation) reintroduces the window where a key exists without a trip.
* **`ON CONFLICT DO NOTHING`, not a caught duplicate-key error.** In PostgreSQL
  a failed INSERT aborts the whole transaction (25P02), so "insert, catch, then
  read" cannot work inside one transaction. `ON CONFLICT DO NOTHING` returns 0
  rows instead of throwing, which is what lets the loser read the winner's row.
* **`ON CONFLICT DO NOTHING` makes the loser wait.** That is the intended
  serialisation, not a hang: the loser blocks until the winner commits or rolls
  back. Do not "fix" it with `SKIP LOCKED` — that would let two trips through.
* **`ObjectOptimisticLockingFailureException` lives in `org.springframework.orm`;
  the handler in `GlobalExceptionHandler` catches its parent
  `org.springframework.dao.OptimisticLockingFailureException`** so version
  mismatches detected at flush and at commit map to the same 409.
* **Test cleanup order.** `idempotency_keys.trip_id` has a foreign key to
  `trips`, so delete idempotency rows before trips, or cleanup fails.
* **Concurrency tests must not sleep.** `TripConcurrencyIT` holds a row lock and
  polls `pg_locks` for an ungranted lock before releasing it; that is the
  deterministic way to force a stale write.
