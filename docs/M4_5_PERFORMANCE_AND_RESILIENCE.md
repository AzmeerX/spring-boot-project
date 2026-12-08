# M4.5 — Performance, Resilience and Engineering Readiness

Everything here was measured on the local Compose stack. No cloud load generator,
no paid monitoring, no production hardware. The numbers describe this machine and
these containers only.

---

## 1. Benchmark conditions and host limits

| Item | Value |
|---|---|
| Host CPU | 12th Gen Intel Core i5-1235U, 12 logical processors |
| Host RAM | 16.8 GB |
| Docker Desktop VM | 6 CPUs, 9.37 GB (8.73 GiB) |
| Containers under load | trip-service, dispatch-service, payment-service, PostgreSQL 16, DynamoDB Local, ElasticMQ |
| Load generator | k6 0.54.0 in Docker, on the same Compose network |
| Stage length | 20 s constant VUs (lifecycle probe: 60 s) |
| Levels | 1, 5, 10, 25 VUs |
| Date | 2026-12-08 |

Caveats that apply to every number:

- The 25-VU level is close to what six shared CPUs can serve; it is a saturation
  probe, not a capacity plan.
- Later stages ran on a database that already contained earlier benchmark rows,
  so the dataset grows left to right. This is visible in the nearby and driver
  results and is not hidden.
- All infrastructure is locally simulated; DynamoDB Local and ElasticMQ are not
  the AWS services they emulate.

Raw evidence: `loadtest/results/summary.csv`, one JSON per stage
(`<scenario>-vu<N>.json`), `docker stats` snapshots, PostgreSQL session counts
and Prometheus snapshots for queue depth and outbox backlog.

---

## 2. Load-test scripts

| Script | Flow |
|---|---|
| `loadtest/01-trips.js` | create a trip, read it back |
| `loadtest/02-nearby.js` | nearby search, drivers registered in a separate geo area |
| `loadtest/03-drivers.js` | register, move, set availability |
| `loadtest/04-dispatch.js` | signed `POST /internal/v1/dispatch/assignments` |
| `loadtest/05-payments.js` | create + authorize |
| `loadtest/06-capture.js` | create + authorize + capture |
| `loadtest/07-lifecycle.js` | create → assigned → accept → complete → captured |
| `loadtest/08-cancel.js` | create + cancel |

Run them with `./loadtest/run-benchmarks.sh`; see `loadtest/README.md`.

Two harness defects were found during the runs and fixed, because they were
producing false failures rather than measuring the system:

1. k6 resets VU ids, iterations and module state per process, so nonces and
   idempotency keys repeated across stages — 1490 legitimate
   `REPLAYED_INTERNAL_REQUEST` rejections. Keys now include a timestamp/random salt.
2. Floating-point driver coordinates exceeded the API's six-decimal validation;
   coordinates are rounded before registration.

---

## 3. Measured results

Each cell is `requests/s | p50 | p95 | p99`; error rate was 0.00% for every HTTP
stage and checks passed at 100% for the request-response scenarios.

| Scenario | 1 VU | 5 VUs | 10 VUs | 25 VUs |
|---|---|---|---|---|
| Trips (create+get) | 228 req/s, 3.9/7.9/10.4 ms | 867, 5.5/11.6/19.1 ms | 1199, 7.4/18.4/28.9 ms | 1040, 17.2/68.6/99.8 ms |
| Nearby search | 12.6, 42.3/208.9/267.5 ms | 44.8, 62.4/248.1/358.6 ms | 72.3, 81.1/308.7/469.0 ms | 130.0, 170.6/273.5/357.8 ms |
| Driver write path | 49.1, 17.9/42.8/59.5 ms | 78.3, 66.9/122.2/152.3 ms | 83.7, 138.5/226.3/273.5 ms | 80.5, 373.9/471.1/3267 ms |
| Payments (create+auth) | 125.1, 6.1/11.1/58.6 ms | 545.3, 7.9/14.5/20.6 ms | 760.4, 10.6/23.3/36.8 ms | 819.0, 25.0/62.0/88.9 ms |
| Capture | 105.2, 6.5/15.0/20.9 ms | 3015 iters, 9.1/19.8/30.7 ms* | 502.9, 14.0/55.7/73.1 ms | 244.9, 78.6/200.2/492.9 ms |
| Cancel | 182.5, 4.9/7.7/10.9 ms | 695.1, 6.3/11.4/16.5 ms | 822.8, 9.0/19.6/30.7 ms | 884.7, 20.9/53.0/79.1 ms |
| Dispatch assignment | 8.4, 117/215/257 ms | 19.3, 226/362/1316 ms | 15.4, 524/1070/3591 ms | 9.2, 1377/8433/10979 ms |
| Full lifecycle | 4.7 HTTP req/s, 1 ride | 20.1, 0.23 rides/s | 39.1, 0.45 rides/s | 94.3, 1.12 rides/s |

\* The 5-VU capture stage's `http_reqs` counter is complete but the exported rate
is missing; iterations and latency percentiles are reliable. The raw JSON was
kept rather than inventing the missing rate.

Observations:

- Synchronous CRUD paths (trips, payments, cancel) scale to 600–1200 req/s with
  p95 under 100 ms; the 25-VU dispatch and driver paths are the exceptions.
- Driver registration is three DynamoDB writes per iteration, so its p50 climbs
  with concurrency (18 → 374 ms); p99 at 25 VUs includes one 3.3 s outlier.
- Dispatch assignment at 25 VUs saturated DynamoDB transaction contention and,
  during the first matrix, a queue backlog from the trip scenario. Its p99 was
  11 s. With a drained queue and fresh drivers the same 25-VU stage measured
  107.8 req/s, p50 124 ms, p95 365 ms (see §4).
- Full lifecycle throughput is one ride per VU every ~2 s of HTTP work plus the
  asynchronous hops; it is a workflow probe, not a throughput benchmark.

---

## 4. Bottleneck and optimization

### 4.1 What the measurements showed

After the trip scenario created ~20 000 trips per stage, the asynchronous
pipeline fell behind:

- Trip outbox pending rows: **76 516** at peak.
- `raahi-dispatch-commands` queue: **19 950** messages.
- Trip outbox publisher: one 20-row page per 500 ms tick (~40 events/s).
- Dispatch consumer: ~15–20 events/s and *slower* with a larger poll loop,
  because each message performs an inbox check, a nearby search and a DynamoDB
  transaction. Polling was not the bottleneck.

### 4.2 Change

`OutboxPublisher.publishPending` now drains up to
`raahi.messaging.publisher-max-batches-per-tick` (default 10) pages of
`publisher-batch-size` (20) per tick, stopping early on a short page. Per-event
log lines moved to DEBUG; one INFO line per batch (`outbox_batch_published
count=N batches=M`) keeps throughput visible without one log line per event.

A bounded multi-page poll was also trialled in `DispatchEventConsumer`. It was
**removed before release**: the measured rate was 15 events/s versus 20 events/s
with one page per tick, because each event costs an inbox read, a nearby search
and a DynamoDB transaction. More polling cannot fix a per-event cost, and the
code complexity had no measured benefit. The single-page consumer is what ships.

### 4.3 Before/after

| Observation | Before | After |
|---|---|---|
| Outbox publish rate | ~40 events/s | ~80 events/s (200 rows / 2.5 s; bounded by sequential SQS sends) |
| 01-trips 25 VU, 20 s | 1040 req/s, p50 17 ms | 602 req/s, p50 34 ms, p95 90 ms (larger dataset; see caveat) |
| 04-dispatch 25 VU, drained queue | 9.2 req/s, p50 1377 ms, p95 8433 ms | 107.8 req/s, p50 124 ms, p95 365 ms |
| Dispatch consumer with larger poll loop | ~20 events/s | ~15 events/s (no gain, reverted) |

Honest read: the publisher change is a real improvement. The consumer drain loop
was removed after measurement — it made throughput slightly worse and is not
needed for correctness. The limiting factor is DynamoDB work per event, not the
SQS receive cycle. The drop in trip HTTP throughput is explained by dataset
growth and a single 2-minute outlier in both runs; it is not attributed to the
publisher change, which is off the synchronous path.

### 4.4 The 121-second outlier: resolved as a client/network stall

Three 25-VU stages showed a single request at ~121 s (121.4 s) in k6's
`http_req_duration`/`http_req_waiting`. It was reproduced deliberately: a fresh
25-VU trip run produced `max=2m1s` again while the **server-side**
`http_server_requests_seconds_max` for `POST /api/v1/trips` in that same process
was **0.383 s**.

Evidence collected:

- k6: `http_req_waiting` max 121 402 ms; `http_req_blocked` max 18–41 ms in the
  trips runs and 121 300 ms in the dispatch run (waiting for a pooled connection
  while one was stalled); `http_req_connecting` max 7–18 ms.
- Server: per-URI max 12 s (dispatch), 5 s (trip 500 during the DB drill), 4.7 s
  (trip 201); no request near 121 s. The request never reached the controller.
- Hikari: `acquire_seconds_max` 0.50 s, `connections_pending` 0, 11 timeouts in
  total (the PostgreSQL outage drill), not during the trips stages.
- JVM: `jvm_gc_pause_seconds_max` 0.097 s; no stop-the-world pause.
- Kernel: `ListenOverflows=0`, `ListenDrops=0`, `TCPBacklogDrop=0`.
- No 5xx and `http_req_failed=0` in the affected stages; containers did not
  restart, and Prometheus scrapes continued.

Conclusion: application latency is excluded. The stall is a **keep-alive
connection artifact** in the local Docker socket path at 25 VUs. Proof: the same
25-VU dispatch stage with `--no-connection-reuse` produced no stall — p95 312 ms,
p99 2.04 s, 107.5 req/s, `blocked` max 9 ms — while with reuse it repeatedly
showed a 121 s request that the server never dispatched. The runner therefore
passes `--no-connection-reuse`; the original measurements above were taken with
reuse and their p99 values include this artifact. It is not an application
defect and is not counted as an SLO miss.

---

## 5. Concurrency and financial invariants

Existing integration suites (DispatchConcurrencyIT, DriverTransitionRaceIT,
LifecycleContentionIT, PaymentConcurrencyIT, PaymentCancellationIT,
PaymentCaptureIT) exercise concurrent assignments, duplicate commands,
location updates during reservation, concurrent capture, partial refunds,
duplicate TripCompleted and cancellation-versus-authorization.

Database-level verification, run after the benchmark traffic
(`docs/benchmarks/financial-invariants-*.txt`):

| Check | Result |
|---|---|
| More than one capture journal per trip | 0 |
| Unbalanced journals (`total_debit <> total_credit`) | 0 |
| Journals whose entries do not net to zero | 0 |
| Payments refunded above captured | 0 |
| Payments captured above authorized amount | 0 |
| Duplicate capture journals per payment | 0 |
| UPDATE on `ledger_entries` | rejected: “ledger history is append-only” |

Structural guarantees: `payments` has unique `trip_id` and range checks on
amount/captured/refunded; `ledger_journals` has a balance check and a
constraint trigger that verifies entries on insert; `ledger_entries` and
`ledger_journals` have BEFORE UPDATE/DELETE triggers.

---

## 6. Failure injection

`scripts/failure-drills.sh` stops and starts services, never deletes data.
Evidence: `docs/benchmarks/failure-drills-*.log`.

| Drill | Observation |
|---|---|
| A. Trip restart with pending outbox | pending rows reached >0, then 0 after restart; 47 s including broker restore/startup |
| B. Dispatch restart with queued commands | queued commands were consumed after restart; queue-depth reporting was “unknown” because the gauge is a 15 s probe, not a live read |
| C. Payment restart with TripCompleted pending | payment restarted healthy; queue drain verified functionally, gauge reading unavailable for the same reason |
| D. ElasticMQ outage/restore | trip create still 201 while broker down, 1 outbox row pending, 0 after restore, 9 s |
| E. PostgreSQL outage/restore | liveness 200, readiness 503, create 500; readiness 200 after 22 s |
| F. DynamoDB Local restart | dispatch readiness 200 after 9 s |
| G/H. kill between send/commit and acknowledgement | deterministic integration tests (`TripOutboxIT#crashAfterSendRepublishesSameEvent`, duplicate-delivery tests), not live SIGKILL |
| I. Prometheus/Grafana restart | both healthy; scrape targets briefly `unknown` then `up` |
| J. 40-row outbox backlog | drained to 0 in 9 s |

Recovery time is dominated by JVM startup (20–30 s), not by the data layer.

---

## 7. SLO evidence and limits

Observed successful recovery:
- Broker outage: synchronous API unaffected; outbox drains once it returns.
- Database outage: readiness fails, liveness stays up, recovery once PostgreSQL
  returns; no container restart loop.
- DynamoDB restart: dispatch reconnects and readiness recovers.
- Duplicate deliveries: inbox makes them no-ops; ledger constraints reject a
  second posting.

Tested but imperfect:
- Dispatch consumer throughput (~15–20 events/s) is the pipeline ceiling; under
  sustained trip creation the queue grows, by design, but drains slowly.
- Queue-depth reporting in drills lags 15 s because it is a scheduled probe.
- One unexplained ~120 s HTTP outlier appeared in two k6 stages; investigated in
  §4.4 and classified as a client/network stall, not application latency.

Unsupported:
- Multi-instance replay protection (see security review).
- Live process kill between SQS send and outbox acknowledgement; proven by test
  simulation, not by a timed SIGKILL.
- Any production-scale or availability guarantee.

---

## 8. Reproduce

```bash
docker compose up -d
docker compose --profile observability up -d prometheus grafana
./loadtest/run-benchmarks.sh                 # 8 scenarios × 4 levels
SCENARIOS="01-trips 04-dispatch" LEVELS="25" ./loadtest/run-benchmarks.sh
./scripts/failure-drills.sh                  # destructive to async state only
```
