# Raahi — Final Architecture Review

Scope: the three-service system at M4.5, reviewed for correctness, operational
behaviour and portfolio readiness. Local simulation only; nothing here is a
production certification.

---

## 1. What the system is

Three Spring Boot 2.7 / Java 8 services over shared local infrastructure:

```
rider ──HTTP──> trip-service (8080) ──outbox──> ElasticMQ ──> dispatch-service (8081)
                     │  PostgreSQL (public schema)                 │ DynamoDB Local
                     │                                            └──outbox──> ElasticMQ
                     └──outbox──> ElasticMQ ──> payment-service (8082) <── TripCompleted
                                      PostgreSQL (payment schema)
```

- Synchronous boundaries are HTTP; cross-service work is asynchronous through a
  transactional outbox, an SQS-compatible queue, and an inbox on the consumer.
- Every event is HMAC-signed; every financial mutation is idempotent and written
  with a balanced double-entry journal.
- Internal endpoints are additionally authenticated per request.

## 2. Correctness strengths

| Area | Evidence |
|---|---|
| Trip creation idempotency | one transaction for reservation, insert and key completion; `ON CONFLICT DO NOTHING`; concurrency IT |
| Dispatch exclusivity | conditional DynamoDB writes + transactions; one driver per active trip; revision guards |
| Event integrity | outbox row commits with the business change; inbox deduplicates by event id and aggregate version |
| Money | unique `trip_id`; range checks; one journal per operation; balance constraint trigger; append-only triggers |
| Cancellation | tombstone prevents late reservation; ACCEPTED drivers are not silently released; conflicts become durable records |
| Observability | correlation through envelopes and MDC; bounded-label metrics; liveness/readiness split |

## 3. Operational model

- Migrations: Flyway, `ddl-auto=validate`; applied migrations never edited.
- Stay-up behaviour: outbox retries with backoff; consumer leaves failures on the
  queue for SQS redrive; DLQs absorb poison messages; replay republishes exact bytes.
- Health: `/actuator/health/liveness` is process-only; readiness includes DB or
  DynamoDB plus messaging. Docker checks liveness so a dependency outage cannot
  restart-loop a container.
- Capacity: measured at 600–1200 req/s for synchronous CRUD at 25 local VUs;
  asynchronous pipeline ~15–20 events/s (DynamoDB-bound). The queue is the
  intended buffer, but its drain rate is the binding constraint under bursts.

## 4. Security posture

Implemented:
- HMAC-SHA256 request signing over `METHOD\npath?query\ntimestamp\nnonce\nsha256(body)`,
  constant-time verification, 300 s skew window, per-instance nonce cache.
- Event HMAC verified before decoding a payload.
- Public `/api/v1/*`; `/internal/*` and `/ops/*` require signatures.
- Management endpoints: health/info open, metrics/prometheus behind a bearer token.
- No string-concatenated SQL with caller input; Bean Validation plus domain guards.
- Application containers run as non-root; secrets come from environment variables.

Known limitations (documented, not hidden):
- `ReplayCache` is in-memory and per instance. Two instances allow a replay to the
  other instance inside the skew window. Shared store (Redis/Postgres) or a
  gateway nonce service is the upgrade path.
- `X-Raahi-Actor` is self-asserted; the audit trail records who *claimed* to act,
  not an authenticated operator identity.
- PostgreSQL, DynamoDB Local, ElasticMQ, Prometheus and Grafana publish host ports;
  this is a local development stack.
- DynamoDB Local runs as root because its named volume is root-owned.
- No TLS, WAF, rate limiting or secret manager locally.
- The local development secrets are committed by design and must never be reused.

## 5. Data and lifecycle

- Trips and payments use UTC `timestamp` columns with Hibernate in UTC.
- Ledger history is append-only at the database level.
- Outbox rows are never deleted after publication; the pending partial index keeps
  the hot set small.
- Payment inbox rows and ops audit are retained; the benchmark run left a large
  number of additive test trips, outbox history and payment rows. Volumes can be
  recreated to reset.

## 6. Test architecture

- 109 Trip unit, 50 Trip integration (3 E2E classes skipped without env),
  150 Dispatch unit, 77 Dispatch integration, 44 Payment unit, 56 Payment
  integration, 4 cross-service E2E scenarios, smoke test.
- Integration tests use real PostgreSQL, real DynamoDB Local and real ElasticMQ;
  no in-memory substitutes for the infrastructure under test.
- Concurrency tests force races with transactions and conditional writes, not
  sleeps.

## 7. Risks, prioritized

1. **Async throughput ceiling** (~15–20 events/s) under sustained burst load.
   Mitigation: batch DynamoDB work or partition consumers; measured before changing.
2. **Per-instance replay cache** blocks safe horizontal scaling of Dispatch.
3. **Self-asserted operator identity** — acceptable for tooling, not for
   multi-tenant operations.
4. **Unexplained 2-minute request outliers** in two 25-VU stages; needs
   connection-pool/DynamoDB latency tracing before any capacity claim.
5. **Dataset growth during benchmarks** confounds cross-stage comparisons; a
   dedicated benchmark database and reset step is the next harness improvement.
6. **No CI**; all verification is manual and local.
7. **No TLS / network policy**; local only.

## 8. Readiness statement

Architecturally coherent, well-tested at the service level, and honest about its
failure modes. Suitable as a portfolio system that demonstrates distributed
correctness, not as a production deployment. The m4 tag should wait for the
final regression on the optimized tree and the documentation set to be committed.
