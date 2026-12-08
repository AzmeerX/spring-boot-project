#!/usr/bin/env bash
# Runs every k6 scenario at 1, 5, 10 and 25 virtual users and records raw
# evidence next to the scripts. Intended to be run from the repository root with
# the normal stack up (docker compose up -d).
#
#   ./loadtest/run-benchmarks.sh              # full matrix
#   DURATION=60s ./loadtest/run-benchmarks.sh # longer, steadier stages
#   SCENARIOS="01-trips 02-nearby" ./loadtest/run-benchmarks.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
RESULTS="$HERE/results"
mkdir -p "$RESULTS"

K6_IMAGE="${K6_IMAGE:-grafana/k6:0.54.0}"
DURATION="${DURATION:-20s}"
SCENARIOS="${SCENARIOS:-01-trips 02-nearby 03-drivers 04-dispatch 05-payments 06-capture 07-lifecycle 08-cancel}"
LEVELS="${LEVELS:-1 5 10 25}"
RUN_ID="${RUN_ID:-bench-$(date +%Y%m%dT%H%M%S)}"

echo "run=$RUN_ID duration=$DURATION levels=$LEVELS"
printf "scenario,vus,http_reqs,http_rps,p50_ms,p90_ms,p95_ms,p99_ms,http_failed_rate,checks_rate,iterations\n" > "$RESULTS/summary.csv"

for scenario in $SCENARIOS; do
  for vus in $LEVELS; do
    label="${scenario}-vu${vus}"
    echo "=== $label ==="
    MSYS_NO_PATHCONV=1 docker run --rm --network raahi_raahi \
      -v "$ROOT/loadtest:/scripts" \
      -e RUN_ID="$RUN_ID" \
      -e TRIP_URL="http://trip-service:8080" \
      -e DISPATCH_URL="http://dispatch-service:8081" \
      -e PAYMENT_URL="http://payment-service:8082" \
      -e INTERNAL_SECRET="raahi-local-internal-signing-secret-dev" \
      "$K6_IMAGE" run "/scripts/${scenario}.js" \
      --vus "$vus" --duration "$DURATION" \
      --no-connection-reuse \
      --summary-trend-stats "avg,min,med,max,p(90),p(95),p(99)" \
      --summary-export "/scripts/results/${label}.json" \
      > "$RESULTS/${label}.log" 2>&1 || echo "k6 exited non-zero for $label (see log)"

    # Resource snapshot taken at the end of the stage.
    docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}}' \
      raahi-trip-service raahi-dispatch-service raahi-payment-service \
      > "$RESULTS/${label}.stats.csv" || true

    docker exec raahi-postgres psql -U raahi -d raahi -tAc \
      "select count(*) from pg_stat_activity where datname='raahi'" \
      > "$RESULTS/${label}.db_connections" 2>/dev/null || echo "0" > "$RESULTS/${label}.db_connections"

    docker exec raahi-prometheus wget -qO- \
      "http://localhost:9090/api/v1/query?query=raahi_outbox_pending" \
      > "$RESULTS/${label}.outbox_pending.json" 2>/dev/null || true
    docker exec raahi-prometheus wget -qO- \
      "http://localhost:9090/api/v1/query?query=raahi_queue_depth" \
      > "$RESULTS/${label}.queue_depth.json" 2>/dev/null || true

    ( cd "$ROOT" && python "loadtest/summarize.py" "loadtest/results/${label}.json" "$scenario" "$vus" ) >> "$RESULTS/summary.csv" 2>/dev/null || true
  done
done

echo "wrote $RESULTS/summary.csv"
column -s, -t < "$RESULTS/summary.csv" 2>/dev/null || cat "$RESULTS/summary.csv"
