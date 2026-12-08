# M4.4C — Observability and Monitoring

Everything here runs locally and costs nothing: Micrometer, Spring Boot Actuator,
Prometheus and Grafana in Docker. No tracing vendor, no cloud account, no paid
API.

---

## 1. What was added

| Layer | Component | Where |
|---|---|---|
| Correlation | `CorrelationFilter`, `CorrelationContext`, `LogContext` | `*/web/`, `*/logging/` |
| Logging | `JsonLogLayout` + `logback-spring.xml` | `*/logging/`, `*/resources/` |
| Metrics | Micrometer counters/gauges exposed on `/actuator/prometheus` | `*/metrics/` |
| Health | liveness/readiness groups, SQS and DynamoDB indicators | `*/health/`, `application.yml` |
| Access | `ManagementAccessFilter` (bearer token for metrics) | `*/web/` |
| Stack | Prometheus, Grafana, dashboard, provisioning | `docker/prometheus/`, `docker/grafana/` |

The three services each own a copy of these classes, exactly like
`EventEnvelope` and `EventCodec`: the repository has no shared module, and a
copy keeps every service independently buildable.

---

## 2. Correlation and causation

### HTTP entry

`CorrelationFilter` runs at `HIGHEST_PRECEDENCE`, before authentication, so even
a rejected request is traceable.

1. Read `X-Correlation-ID`.
2. Validate against `^[A-Za-z0-9._-]{8,64}$`.
3. If absent or invalid, generate a UUID. An **invalid value is replaced, never
   rejected**: a malformed observability header must not fail a ride, and must
   not be trusted into a log file (log injection) or a metric label.
4. Put it in the SLF4J MDC under `correlationId`; put `X-Causation-ID` under
   `causationId` when present (validated the same way, but optional — absence
   means "this request is the cause").
5. Echo `X-Correlation-ID` on the response.
6. Clear the MDC in a `finally` block.

### Event propagation

`TripService` writes the request's correlation id into the `TripRequested`
envelope. Dispatch reads it from the envelope, and writes it into
`DriverAssigned` / `DispatchUnavailable`; the event id of the cause becomes
`causationId`. Trip, on `AssignmentCompleted`, produces `TripCompleted` with the
same correlation id, which Payment consumes.

```
rider request  X-Correlation-ID: corr-123
  └─ TripRequested      correlationId=corr-123  causationId=null
       └─ DriverAssigned correlationId=corr-123  causationId=<TripRequested.eventId>
            └─ AssignmentCompleted correlationId=corr-123
                 └─ TripCompleted   correlationId=corr-123
                      └─ Payment capture logs correlationId=corr-123
```

Cancellation follows the same rule: `POST /api/v1/trips/{id}/cancel` carries its
own request id into `TripCancelled`.

### Async workers

`LogContext.apply(envelope)` binds `correlationId`, `causationId`, `eventId`,
`eventType`, `aggregateId` and sets `operation = eventType`. Consumers call
`LogContext.clear()` **before** each message and in a `finally` after it, so a
pooled scheduler thread cannot attribute one ride's lines to the next.
Duplicate deliveries re-apply the same envelope, so they log under the same id.

### Policy

| Input | Result |
|---|---|
| valid `X-Correlation-ID` (8–64 chars of `[A-Za-z0-9._-]`) | preserved exactly |
| absent | UUID generated, echoed in response |
| invalid | replaced with a UUID; the unsafe value never reaches a log or label |

---

## 3. Structured logging

One JSON object per line on stdout (`JsonLogLayout`), because Docker already
collects stdout. `SPRING_PROFILES_ACTIVE=text-logs` switches to a human-readable
pattern for local debugging; JSON remains the default.

Fields:

| Field | Source |
|---|---|
| `timestamp` | UTC, ISO-8601 with milliseconds |
| `level` | log level |
| `service` | `spring.application.name` |
| `logger` | logger name |
| `thread` | thread name |
| `correlationId`, `causationId` | request or envelope |
| `eventId`, `eventType`, `aggregateId` | envelope |
| `operation` | `http:<METHOD>` or the event type |
| `outcome` | `APPLIED`, `DUPLICATE`, `INVALID`, `FAILED`, … |
| `message` | formatted message |
| `exception` | class + message when a throwable is attached |

The layout is a whitelist: it cannot enumerate headers, environment variables,
bodies or credentials, so a secret has to be explicitly put into a message to
leak. Nothing in the codebase logs the HMAC secret, the internal-auth secret,
`Authorization`, `Idempotency-Key` values or card data. Messages containing
quotes, backslashes or newlines are escaped, so every line parses as JSON.

Example (one line, wrapped here for reading):

```json
{"timestamp":"2026-12-08T06:31:02.114Z","level":"INFO","service":"dispatch-service",
 "logger":"com.raahi.dispatch.messaging.DispatchEventConsumer","thread":"scheduling-1",
 "correlationId":"corr-123","causationId":"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11",
 "eventId":"9a8b7c6d-2222-4b22-8222-222222222222","eventType":"TripRequested",
 "aggregateId":"9a8b7c6d-3333-4c33-8333-333333333333","operation":"TripRequested",
 "outcome":"ASSIGNED","message":"trip_requested_processed tripId=… outcome=ASSIGNED"}
```

Local commands:

```bash
docker logs -f raahi-trip-service
docker logs raahi-trip-service --since 5m | grep '"level":"ERROR"'
docker logs raahi-dispatch-service --since 30m | grep '"correlationId":"corr-123"'
docker logs raahi-trip-service --since 5m | python -c "import sys,json; [json.loads(l) for l in sys.stdin if l.strip()]"
```

---

## 4. Metrics

Prometheus format via `micrometer-registry-prometheus`.

### HTTP (automatic, Spring Boot)

| Metric | Labels |
|---|---|
| `http_server_requests_seconds_count` | `job`, `uri` (templated), `method`, `status`, `outcome` |
| `http_server_requests_seconds_bucket` / `_sum` | same |
| `http_server_request_duration_seconds_*` (Boot 3 equivalent is absent on 2.7) | — |

`uri` is the **template** (`/api/v1/trips/{tripId}`), not the concrete path, so
cardinality stays bounded.

### Messaging

| Metric | Type | Meaning |
|---|---|---|
| `raahi_outbox_pending` / `raahi_dispatch_outbox_pending` | gauge | rows waiting to publish |
| `raahi_outbox_published_total` / `raahi_dispatch_outbox_published_total` | counter | events sent |
| `raahi_outbox_publish_failures_total` | counter | failed send attempts |
| `raahi_outbox_retries_total` / `raahi_dispatch_outbox_retries_total` | counter | retried sends |
| `raahi_messaging_consumed_total` / `raahi_dispatch_consumer_processed_total` / `raahi_payment_consumer_consumed_total` | counter | applied events |
| `raahi_messaging_failed_total` / `raahi_dispatch_consumer_failed_total` / `raahi_payment_consumer_failed_total` | counter | processing failures |
| `raahi_messaging_duplicates_total` / `raahi_dispatch_consumer_duplicates_total` / `raahi_payment_consumer_duplicates_total` | counter | duplicate deliveries |
| `raahi_messaging_invalid_total` / `raahi_dispatch_consumer_invalid_total` / `raahi_payment_consumer_invalid_total` | counter | malformed/unsigned events |
| `raahi_payment_consumer_retries_total` | counter | deliveries left for a later attempt |
| `raahi_queue_depth{queue="…"}` | gauge | visible messages in the service's queue and its `-dlq` |

`raahi.queue.depth` is refreshed by a scheduled probe (default 15 s), not on
scrape: a scrape must not make a network call to the broker. A failed probe keeps
the last value rather than reporting a false zero.

### Dispatch

| Metric | Type |
|---|---|
| `raahi_dispatch_nearby_searches_total` | counter |
| `raahi_dispatch_no_driver_total` | counter |
| `raahi_dispatch_assignment_successes_total` | counter |
| `raahi_dispatch_assignment_failures_total` | counter |
| `raahi_dispatch_reservation_conflicts_total` | counter |

### Payment

| Metric | Type / labels |
|---|---|
| `raahi_payment_operations_total` | counter, `operation` = `authorize`\|`capture`\|`void`, `outcome` = `success`\|`failure` |
| `raahi_payment_reconciliation_backlog` | gauge — unresolved conflict rows |
| `raahi_payment_conflicts_outstanding` | gauge — unresolved rows that exhausted automatic reconciliation |

### Trip

| Metric | Type |
|---|---|
| `raahi_trip_created_total` | counter (replays excluded) |
| `raahi_trip_completed_total` | counter |
| `raahi_trip_cancelled_total` | counter |
| `raahi_trip_dispatch_outcomes_total{outcome="assigned"\|"unavailable"}` | counter |
| `raahi_trip_idempotent_replays_total` | counter |

### Cardinality rule

Labels are only `service`/`job`, `operation`, `outcome`, `status`, `method`,
`uri` (templated) and `queue` (fixed names). No trip, driver, payment, rider or
event id is ever a label — those belong in logs, where they can be searched
without exploding the time series count.

---

## 5. Monitoring stack

Optional `observability` profile. The six application containers start without
it; Prometheus and Grafana are not dependencies of any request path.

```bash
docker compose --profile observability up -d prometheus grafana
```

| Endpoint | URL |
|---|---|
| Prometheus | http://localhost:9090 |
| Prometheus health | http://localhost:9090/-/healthy |
| Grafana | http://localhost:3000 (admin/admin by default) |
| Dashboard | Grafana → folder **Raahi** → **Raahi — service overview** |

Prometheus scrapes `trip-service:8080`, `dispatch-service:8081` and
`payment-service:8082` every 15 s at `/actuator/prometheus`, sending
`Authorization: Bearer raahi-local-management-token`. The token is set through
`RAAHI_MANAGEMENT_TOKEN`; changing it requires editing
`docker/prometheus/prometheus.yml` too (Prometheus's static config does not read
environment variables).

Grafana is provisioned from files, so a fresh clone works with no clicking, no
account and no internet: datasource in `docker/grafana/provisioning/datasources/`,
dashboard provider in `.../dashboards/raahi.yml`, panel definition in
`docker/grafana/dashboards/raahi-overview.json`.

Panels:

1. Service up (per job).
2. HTTP requests per second by status.
3. HTTP p95 latency.
4. Events published / consumed per second.
5. Outbox backlog (Trip and Dispatch).
6. DLQ depth per queue.
7. Duplicate deliveries.
8. Outbox publish retries and failures.
9. Dispatch: no-driver rate.
10. Dispatch: searches, assignments, failures, reservation conflicts.
11. Payment: reconciliation backlog and exhausted conflicts.
12. Payment operations per second by outcome.
13. Trip lifecycle (created / completed / cancelled).
14. JVM heap used.

Stop the monitoring stack without touching the application:

```bash
docker compose --profile observability stop prometheus grafana
```

Useful PromQL:

```promql
sum by (job, status) (rate(http_server_requests_seconds_count[1m]))
histogram_quantile(0.95, sum by (job, le) (rate(http_server_requests_seconds_bucket[5m])))
raahi_queue_depth{queue=~".*-dlq"}
raahi_outbox_pending or raahi_dispatch_outbox_pending
rate(raahi_payment_operations_total[5m])
raahi_payment_reconciliation_backlog
```

---

## 6. Health and readiness

| Group | Contains | Question |
|---|---|---|
| `liveness` | `livenessState` | is the process able to keep running? |
| `readiness` | `readinessState`, `db`, `messaging` (Trip/Payment) or `dynamodb`, `messaging` (Dispatch) | can this instance serve traffic and process events? |
| composite `/actuator/health` | every indicator | the full picture for a human |

- `db` is Spring Boot's `DataSourceHealthIndicator` (a real connection check).
- `dynamodb` lists/describes the driver table through the SDK.
- `messaging` reports the last queue-depth probe. Before the first probe it is
  `UP` with `probed=false`, so a container that has been up for four seconds is
  not failed for not having probed yet.

**A queue outage must not restart-loop a container.** Docker health checks use
`/actuator/health/liveness`, which never includes the broker or the database.
Liveness fails only when the application itself cannot progress (for example a
dead event loop), which is the only case a restart can fix.

### Protection

`health` and `info` are open. `/actuator/metrics` and `/actuator/prometheus`
require `Authorization: Bearer <RAAHI_MANAGEMENT_TOKEN>` (constant-time
comparison) or `X-Raahi-Management-Token`. No `env`, `beans`, `threaddump`,
`heapdump`, `configprops` or `shutdown` endpoint is exposed. The Prometheus
scrape configuration carries the token.

```bash
docker exec raahi-trip-service curl -s http://localhost:8080/actuator/health/liveness
docker exec raahi-trip-service curl -s -H "Authorization: Bearer raahi-local-management-token" \
  http://localhost:8080/actuator/prometheus | head
```

---

## 7. Tests

| Concern | Test |
|---|---|
| generated id when absent | `CorrelationFilterTest` (×3 services), `ObservabilityIT` |
| valid id preserved | `CorrelationFilterTest`, `ObservabilityIT` |
| invalid id replaced | `CorrelationFilterTest`, `ObservabilityIT` |
| survives TripRequested | `trip/ObservabilityIT#correlationIsPropagatedIntoTheEvent` |
| survives DriverAssigned | `dispatch/DispatchEventConsumerIT#correlationPropagatesIntoDriverAssigned` |
| survives TripCompleted | `payment/PaymentCaptureIT#correlationSurvivesTripCompletedAndMdcIsCleared` |
| survives TripCancelled | `trip/ObservabilityIT#cancellationCarriesCorrelation` |
| survives duplicate delivery | `DispatchEventConsumerIT` duplicate tests + inbox correlation |
| MDC cleared between messages | `LogContextTest`, `PaymentCaptureIT` (asserts null after poll) |
| JSON format valid | `JsonLogLayoutTest` (parses every line, checks field set) |
| secrets absent | `JsonLogLayoutTest#onlyEmitsWhitelistedFields`, plus a source scan in the final report |
| Prometheus exposes metrics | `ObservabilityIT` in all three services |
| custom counters increment | `ObservabilityIT` (created trip → `raahi_trip_created_total`) |
| outbox gauge reflects backlog | `raahi_outbox_pending` present and `ObservabilityIT` |
| DLQ metric reflects queue | `trip/ObservabilityIT#dlqGaugeReflectsQueueState` (sends a real message) |
| liveness vs readiness | `ObservabilityIT` in all three services |
| monitoring profile starts | manual: `docker compose --profile observability up -d` |
| dashboard loads with data | manual: Grafana panel queries return series |

---

## 8. Local commands

```bash
# Six application containers
docker compose up --build -d
docker compose ps

# Unit tests per service
MSYS_NO_PATHCONV=1 docker run --rm \
  -v "C:/Users/user/Desktop/java_project/trip-service:/workspace" \
  -v raahi_maven-repository:/root/.m2 -w /workspace \
  maven:3.9.9-eclipse-temurin-8 mvn -B test

# Integration suites
docker compose --profile test run --rm trip-tests
docker compose --profile test run --rm dispatch-tests
docker compose --profile test run --rm payment-tests

# Monitoring stack
docker compose --profile observability up -d prometheus grafana
docker compose --profile observability logs -f prometheus

# A real correlation id across all three services
docker logs raahi-trip-service     --since 10m | grep '"correlationId":"corr-demo-1"'
docker logs raahi-dispatch-service --since 10m | grep '"correlationId":"corr-demo-1"'
docker logs raahi-payment-service  --since 10m | grep '"correlationId":"corr-demo-1"'
```

---

## 9. Deliberate non-goals

- **No distributed tracing** (Jaeger/OTel). Correlation ids plus structured logs
  answer the same question in this project without another component to run.
- **No log aggregation** (ELK/Loki). `docker logs` plus JSON is enough locally.
- **No alerts**. The dashboard shows the signals; wiring Alertmanager would add
  a component without a person to page.
- **No metric labels for business ids**, by design.
