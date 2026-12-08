# Raahi load tests (k6)

Everything here runs in Docker against the local Compose stack. No cloud load
generator, no paid service.

```
docker compose up -d
docker compose --profile observability up -d prometheus grafana
./loadtest/run-benchmarks.sh
```

Each stage is a constant number of virtual users for 20 seconds (override with
`DURATION=`). The runner passes `--no-connection-reuse`: with reused keep-alive
sockets, a small number of 25-VU requests stalled for ~121 s in the local
Docker socket path while the server never saw them (server-side max stayed under
7 s). Disabling reuse removes the artifact and makes percentiles reproducible;
the trade-off is one TCP handshake per request, which is visible in
`http_req_connecting` but does not change throughput materially. Results land in `loadtest/results/`:

- `<scenario>-vu<N>.json` — raw k6 summary (percentiles, rates, counts)
- `<scenario>-vu<N>.log` — k6 console output
- `<scenario>-vu<N>.stats.csv` — docker stats snapshot for the three services
- `<scenario>-vu<N>.db_connections` — PostgreSQL sessions at the end of the stage
- `<scenario>-vu<N>.outbox_pending.json`, `.queue_depth.json` — Prometheus
  snapshots (async state at the end of the stage)
- `summary.csv` — one row per stage

Scenarios:

| Script | Flow |
|---|---|
| 01-trips | create a trip, read it back |
| 02-nearby | nearby-driver search with 20 drivers registered in setup |
| 03-drivers | register a driver, move it, set availability |
| 04-dispatch | signed `POST /internal/v1/dispatch/assignments` for fresh trips |
| 05-payments | create a payment and authorize it |
| 06-capture | create, authorize, capture |
| 07-lifecycle | full ride: create -> assigned -> accept -> complete -> captured |
| 08-cancel | create then cancel |

The dispatch scenario signs requests with the same canonical string as
`InternalRequestSigner`; the secret defaults to the local development value and
can be overridden with `INTERNAL_SECRET`.

The benchmark data is additive and uses per-run unique ids. Recreate volumes
(`docker compose down -v`) to remove it. Do not run destructive failure tests
against a dataset you care about.
