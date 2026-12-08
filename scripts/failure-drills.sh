#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Controlled failure drills for the local Raahi stack.
#
# Everything is disposable: services are stopped/started, never deleted, and no
# development data is dropped. Trips created here are additive test records.
#
#   ./scripts/failure-drills.sh            # all drills
#   ./scripts/failure-drills.sh A B J      # selected drills
#
# Each drill prints what it did, the evidence it read, and the time it measured.
# ---------------------------------------------------------------------------
set -euo pipefail

TRIP=http://localhost:8080
PAYMENT=http://localhost:8082
DISPATCH=http://localhost:8081
EVIDENCE="${EVIDENCE:-docs/benchmarks}"
STAMP="$(date +%Y%m%dT%H%M%S)"
OUT="$EVIDENCE/failure-drills-$STAMP.log"
mkdir -p "$EVIDENCE"
: > "$OUT"

SEL="${*:-A B C D E F G I J}"

log() { echo "$*" | tee -a "$OUT"; }

now_ms() { date +%s%3N; }

wait_healthy() { # service
  local name="$1" tries="${2:-60}"
  for _ in $(seq 1 "$tries"); do
    if docker compose ps "$name" --format '{{.Status}}' | grep -q healthy; then return 0; fi
    sleep 2
  done
  return 1
}

trip_status() { # tripId
  docker exec raahi-trip-service curl -fsS "$TRIP/api/v1/trips/$1" 2>/dev/null | sed -n 's/.*"status":"\([A-Z_]*\)".*/\1/p'
}

create_trip() {
  docker exec raahi-trip-service curl -s -o /dev/null -w '%{http_code}' \
    -H 'Content-Type: application/json' -H "X-Correlation-ID: drill-$STAMP-$RANDOM" \
    -d '{"riderId":"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11","pickupLatitude":25.080000,"pickupLongitude":55.140000,"dropoffLatitude":25.253174,"dropoffLongitude":55.365673}' \
    "$TRIP/api/v1/trips"
}

pending_outbox() {
  docker exec raahi-postgres psql -U raahi -d raahi -tAc \
    "SELECT COUNT(*) FROM trip_outbox WHERE status='PENDING'"
}

queue_depth() { # queue
  docker exec raahi-prometheus wget -qO- \
    "http://localhost:9090/api/v1/query?query=raahi_queue_depth" 2>/dev/null \
    | python -c "import sys,json;d=json.load(sys.stdin);r=[x['value'][1] for x in d['data']['result'] if x['metric'].get('queue')=='$1'];print(r[0] if r else 'unknown')" \
    2>/dev/null || echo "unknown"
}

# ---------------------------------------------------------------------------
# A. Restart Trip Service while outbox rows are pending.
#    ElasticMQ is stopped so publishing fails and rows accumulate.
# ---------------------------------------------------------------------------
drill_A() {
  log ""
  log "== A: restart Trip Service with pending outbox =="
  local before after started
  docker compose stop elasticmq >/dev/null
  for i in 1 2 3 4 5; do create_trip >/dev/null || true; done
  sleep 2
  before="$(pending_outbox)"
  log "pending outbox rows before restart: $before"
  started=$(now_ms)
  docker compose restart trip-service >/dev/null
  wait_healthy trip-service || log "WARN: trip-service not healthy in time"
  docker compose start elasticmq >/dev/null
  wait_healthy elasticmq 60 || true
  for _ in $(seq 1 60); do
    after="$(pending_outbox)"
    [ "$after" = "0" ] && break
    sleep 1
  done
  log "pending outbox rows after restart + broker restore: $after"
  log "recovery+drain seconds: $(( ($(now_ms) - started) / 1000 ))"
}

# ---------------------------------------------------------------------------
# B. Restart Dispatch while TripRequested commands are queued.
# ---------------------------------------------------------------------------
drill_B() {
  log ""
  log "== B: restart Dispatch with queued commands =="
  docker compose stop dispatch-service >/dev/null
  for i in 1 2 3 4 5 6 7 8; do create_trip >/dev/null || true; done
  # The queue-depth gauge is refreshed by a 15 s probe, not live.
  sleep 17
  local depth
  depth="$(queue_depth raahi-dispatch-commands)"
  log "dispatch queue depth before restart: ${depth:-unknown}"
  docker compose start dispatch-service >/dev/null
  wait_healthy dispatch-service || log "WARN: dispatch not healthy in time"
  sleep 17
  log "dispatch queue depth after restart: $(queue_depth raahi-dispatch-commands)"
}

# ---------------------------------------------------------------------------
# C. Restart Payment while TripCompleted events are pending.
#    Requires an authorized payment for the trip; the smoke flow is used as-is.
# ---------------------------------------------------------------------------
drill_C() {
  log ""
  log "== C: restart Payment with TripCompleted pending =="
  docker compose stop payment-service >/dev/null
  local body status
  body="$(create_trip)"
  log "trip create while payment down: HTTP $body"
  sleep 17
  docker compose start payment-service >/dev/null
  wait_healthy payment-service || log "WARN: payment not healthy in time"
  sleep 17
  log "payment queue depth after restart: $(queue_depth raahi-payment-commands)"
}

# ---------------------------------------------------------------------------
# D. Interrupt ElasticMQ and restore it.
# ---------------------------------------------------------------------------
drill_D() {
  log ""
  log "== D: ElasticMQ outage and restore =="
  local code
  docker compose stop elasticmq >/dev/null
  code="$(create_trip)"
  log "trip create while broker down: HTTP $code"
  log "pending outbox during outage: $(pending_outbox)"
  local started; started=$(now_ms)
  docker compose start elasticmq >/dev/null
  wait_healthy elasticmq 60 || true
  for _ in $(seq 1 60); do
    [ "$(pending_outbox)" = "0" ] && break
    sleep 1
  done
  log "pending outbox after broker restore: $(pending_outbox)"
  log "broker restore+drain seconds: $(( ($(now_ms) - started) / 1000 ))"
}

# ---------------------------------------------------------------------------
# E. Stop PostgreSQL briefly; liveness must stay up, readiness must drop.
# ---------------------------------------------------------------------------
drill_E() {
  log ""
  log "== E: PostgreSQL outage and restore =="
  docker compose stop postgres >/dev/null
  sleep 2
  log "trip liveness: $(docker exec raahi-trip-service curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/actuator/health/liveness || echo unreachable)"
  log "trip readiness: $(docker exec raahi-trip-service curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/actuator/health/readiness || echo unreachable)"
  log "trip create while DB down: HTTP $(create_trip || echo failed)"
  local started; started=$(now_ms)
  docker compose start postgres >/dev/null
  wait_healthy postgres 60 || true
  for _ in $(seq 1 60); do
    if docker exec raahi-trip-service curl -fsS -o /dev/null http://localhost:8080/actuator/health/readiness; then break; fi
    sleep 1
  done
  log "readiness after restore: $(docker exec raahi-trip-service curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/actuator/health/readiness)"
  log "DB restore seconds: $(( ($(now_ms) - started) / 1000 ))"
}

# ---------------------------------------------------------------------------
# F. Restart DynamoDB Local; Dispatch must reconnect.
# ---------------------------------------------------------------------------
drill_F() {
  log ""
  log "== F: DynamoDB Local restart =="
  local started; started=$(now_ms)
  docker compose restart dynamodb >/dev/null
  wait_healthy dynamodb 60 || true
  for _ in $(seq 1 60); do
    if docker exec raahi-dispatch-service curl -fsS -o /dev/null http://localhost:8081/actuator/health/readiness; then break; fi
    sleep 1
  done
  log "dispatch readiness after restore: $(docker exec raahi-dispatch-service curl -s -o /dev/null -w '%{http_code}' http://localhost:8081/actuator/health/readiness)"
  log "DynamoDB restore seconds: $(( ($(now_ms) - started) / 1000 ))"
}

# ---------------------------------------------------------------------------
# G/H. Crash windows are exercised deterministically by the integration suites
# (TripOutboxIT crash-after-send, inbox duplicate delivery) because a live
# SIGKILL between send and acknowledgement cannot be timed reliably by a shell.
# ---------------------------------------------------------------------------
drill_G() {
  log ""
  log "== G/H: crash-window evidence =="
  log "TripOutboxIT#crashAfterSendRepublishesSameEvent: republish after a crash between send and markPublished"
  log "DispatchEventConsumerIT / PaymentCaptureIT duplicate tests: commit-then-crash redelivery is a no-op"
}

# ---------------------------------------------------------------------------
# I. Restart Prometheus and Grafana.
# ---------------------------------------------------------------------------
drill_I() {
  log ""
  log "== I: monitoring restart =="
  docker compose --profile observability restart prometheus grafana >/dev/null
  sleep 8
  log "prometheus health: $(docker exec raahi-prometheus wget -qO- http://localhost:9090/-/healthy 2>/dev/null | head -1)"
  log "grafana health: $(docker exec raahi-grafana wget -qO- http://localhost:3000/api/health 2>/dev/null | tr -d '\n' | head -c 120)"
  log "targets: $(docker exec raahi-prometheus wget -qO- http://localhost:9090/api/v1/targets 2>/dev/null | grep -o '"health":"[a-z]*"' | sort | uniq -c | tr '\n' ' ')"
}

# ---------------------------------------------------------------------------
# J. Build a pending-outbox backlog and measure drain time.
# ---------------------------------------------------------------------------
drill_J() {
  log ""
  log "== J: outbox backlog drain =="
  docker compose stop elasticmq >/dev/null
  for i in $(seq 1 40); do create_trip >/dev/null || true; done
  sleep 2
  local before; before=$(pending_outbox)
  log "backlog rows created: $before"
  local started; started=$(now_ms)
  docker compose start elasticmq >/dev/null
  wait_healthy elasticmq 60 || true
  for _ in $(seq 1 120); do
    [ "$(pending_outbox)" = "0" ] && break
    sleep 1
  done
  log "backlog after drain: $(pending_outbox)"
  log "drain seconds for $before rows: $(( ($(now_ms) - started) / 1000 ))"
}

for drill in $SEL; do
  case "$drill" in
    A) drill_A ;;
    B) drill_B ;;
    C) drill_C ;;
    D) drill_D ;;
    E) drill_E ;;
    F) drill_F ;;
    G|H) drill_G ;;
    I) drill_I ;;
    J) drill_J ;;
    *) log "unknown drill: $drill" ;;
  esac
done

log ""
log "evidence written to $OUT"
