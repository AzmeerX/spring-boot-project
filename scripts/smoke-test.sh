#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Raahi API smoke test.
#
# Exercises the Milestone 1 endpoints (Trip Service, port 8080) and the
# Milestone 2 endpoints (Dispatch Service, port 8081) against a running stack
# and prints each request/response pair. Exits non-zero on the first unexpected
# status.
#
#   docker compose up --build -d
#   ./scripts/smoke-test.sh
#
# Set SKIP_DISPATCH=1 to check only the Trip Service (e.g. when the stack was
# started with `docker compose up trip-service`).
# ---------------------------------------------------------------------------
set -euo pipefail

# --- internal request signing -------------------------------------------------
# Mirrors the services' InternalRequestSigner exactly:
#   METHOD \n path?query \n timestamp \n nonce \n sha256hex(body)
# The secret is only ever passed to openssl via -hmac and never printed.
INTERNAL_SECRET="${RAAHI_INTERNAL_AUTH_SECRET:-raahi-local-internal-signing-secret-dev}"
SIGN_HEADERS=()

sha256_hex() {
  printf '%s' "$1" | openssl dgst -sha256 -hex | sed 's/^.*= //'
}

# prepare_signature METHOD URL [BODY]  -> fills SIGN_HEADERS
prepare_signature() {
  local method="$1" url="$2" body="${3:-}"
  local without_scheme path_query ts nonce canonical signature

  without_scheme="${url#*://}"
  path_query="/${without_scheme#*/}"
  [ "$path_query" = "/$without_scheme" ] && path_query="/"

  ts="$(date +%s)"
  nonce="$(openssl rand -hex 16)"
  canonical="$(printf '%s\n%s\n%s\n%s\n%s' \
    "$method" "$path_query" "$ts" "$nonce" "$(sha256_hex "$body")")"
  signature="$(printf '%s' "$canonical" \
    | openssl dgst -sha256 -hmac "$INTERNAL_SECRET" -hex | sed 's/^.*= //')"

  SIGN_HEADERS=(-H "X-Raahi-Timestamp: ${ts}" -H "X-Raahi-Nonce: ${nonce}" \
    -H "X-Raahi-Signature: ${signature}")
}

BASE_URL="${BASE_URL:-http://localhost:8080}"
DISPATCH_URL="${DISPATCH_URL:-http://localhost:8081}"
RIDER_ID="${RIDER_ID:-3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11}"

# Every dispatch check creates its own driver and trip, so a rerun never collides
# with data left behind by a previous run.
uuid() {
  if [ -r /proc/sys/kernel/random/uuid ]; then
    cat /proc/sys/kernel/random/uuid
  else
    printf '%08x-%04x-4%03x-a%03x-%012x\n' \
      "$RANDOM" "$RANDOM" "$((RANDOM % 4096))" "$((RANDOM % 4096))" \
      "$((RANDOM * 32768 + RANDOM))"
  fi
}

pass() { printf '  [PASS] %s\n' "$1"; }
fail() { printf '  [FAIL] %s\n' "$1"; exit 1; }

show() {
  printf '\n--- %s\n%s\n' "$1" "$2"
}

echo "Raahi smoke test against ${BASE_URL}"

# ---------------------------------------------------------------------------
echo
echo "1) Health check"
health="$(curl -fsS "${BASE_URL}/actuator/health")"
show "GET /actuator/health" "$health"
echo "$health" | grep -q '"status":"UP"' && pass "service health is UP" || fail "service health is not UP"

# ---------------------------------------------------------------------------
echo
echo "2) Create a trip"
headers="$(mktemp)"
created="$(curl -sS -D "$headers" -X POST "${BASE_URL}/api/v1/trips" \
  -H 'Content-Type: application/json' \
  -d '{
        "riderId": "'"${RIDER_ID}"'",
        "pickupLatitude": 25.080000,
        "pickupLongitude": 55.140000,
        "dropoffLatitude": 25.253174,
        "dropoffLongitude": 55.365673
      }')"
show "POST /api/v1/trips" "$created"
grep -qi '^HTTP/.* 201' "$headers" && pass "201 Created" || fail "expected 201"
TRIP_ID="$(printf '%s' "$created" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')"
[ -n "$TRIP_ID" ] && pass "trip id ${TRIP_ID}" || fail "no trip id in response"

# ---------------------------------------------------------------------------
echo
echo "3) Retrieve the trip"
fetched="$(curl -fsS "${BASE_URL}/api/v1/trips/${TRIP_ID}")"
show "GET /api/v1/trips/${TRIP_ID}" "$fetched"
echo "$fetched" | grep -q '"status":"REQUESTED"' && pass "status is REQUESTED" || fail "unexpected status"

# ---------------------------------------------------------------------------
echo
echo "4) Cancel the trip"
cancelled="$(curl -fsS -X POST "${BASE_URL}/api/v1/trips/${TRIP_ID}/cancel" \
  -H 'Content-Type: application/json' \
  -d '{"reason":"Smoke test"}')"
show "POST /api/v1/trips/${TRIP_ID}/cancel" "$cancelled"
echo "$cancelled" | grep -q '"status":"CANCELLED"' && pass "status is CANCELLED" || fail "not cancelled"

# ---------------------------------------------------------------------------
echo
echo "5) Cancelling again must conflict (409)"
status_code="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "${BASE_URL}/api/v1/trips/${TRIP_ID}/cancel")"
show "POST /api/v1/trips/${TRIP_ID}/cancel (again)" "HTTP ${status_code}"
[ "$status_code" = "409" ] && pass "409 Conflict as expected" || fail "expected 409, got ${status_code}"

# ---------------------------------------------------------------------------
echo
echo "6) Validation: latitude out of range must be rejected (400)"
status_code="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "${BASE_URL}/api/v1/trips" \
  -H 'Content-Type: application/json' \
  -d '{"riderId":"'"${RIDER_ID}"'","pickupLatitude":91.0,"pickupLongitude":55.14,
       "dropoffLatitude":25.25,"dropoffLongitude":55.36}')"
show "POST /api/v1/trips (invalid latitude)" "HTTP ${status_code}"
[ "$status_code" = "400" ] && pass "400 Bad Request as expected" || fail "expected 400, got ${status_code}"

# ---------------------------------------------------------------------------
echo
echo "7) Unknown trip must be 404"
status_code="$(curl -sS -o /dev/null -w '%{http_code}' "${BASE_URL}/api/v1/trips/00000000-0000-0000-0000-000000000000")"
show "GET /api/v1/trips/{unknown}" "HTTP ${status_code}"
[ "$status_code" = "404" ] && pass "404 Not Found as expected" || fail "expected 404, got ${status_code}"

# ---------------------------------------------------------------------------
# Milestone 2 — Dispatch Service (port 8081).
#
# Each run registers its own driver at a random point inside the UAE, far from
# any data left behind by earlier runs, and walks the whole assignment
# lifecycle: reserve -> replay -> conflict -> cancel -> dispatchable again.
# ---------------------------------------------------------------------------
if [ "${SKIP_DISPATCH:-0}" = "1" ]; then
  echo
  echo "8) Dispatch Service — SKIPPED (SKIP_DISPATCH=1)"
else
  SMOKE_LAT="$(awk -v r="${RANDOM}" 'BEGIN { printf "%.6f", 24.0 + (r / 32768) * 0.4 }')"
  SMOKE_LON="$(awk -v r="${RANDOM}" 'BEGIN { printf "%.6f", 54.0 + (r / 32768) * 0.4 }')"
  D_DRIVER_ID="$(uuid)"
  TRIP_ID="$(uuid)"

  # -------------------------------------------------------------------------
  echo
  echo "8) Dispatch health check"
  dispatch_health="$(curl -fsS "${DISPATCH_URL}/actuator/health")"
  show "GET ${DISPATCH_URL}/actuator/health" "$dispatch_health"
  echo "$dispatch_health" | grep -q '"status":"UP"' && pass "dispatch health is UP" || fail "dispatch health is not UP"

  # -------------------------------------------------------------------------
  echo
  echo "9) Register an AVAILABLE driver at ${SMOKE_LAT}, ${SMOKE_LON}"
  driver_body='{
        "driverId": "'"${D_DRIVER_ID}"'",
        "name": "Smoke Driver",
        "vehicle": {"type": "SEDAN", "model": "Toyota Camry",
                    "plateNumber": "SMOKE-'"${RANDOM}"'", "color": "White"},
        "latitude": '"${SMOKE_LAT}"',
        "longitude": '"${SMOKE_LON}"',
        "status": "AVAILABLE"
      }'
  registered="$(curl -sS -D "$headers" -X POST "${DISPATCH_URL}/api/v1/drivers" \
    -H 'Content-Type: application/json' -d "$driver_body")"
  show "POST ${DISPATCH_URL}/api/v1/drivers" "$registered"
  grep -qi '^HTTP/.* 201' "$headers" && pass "201 Created" || fail "expected 201"
  echo "$registered" | grep -q "\"driverId\":\"${D_DRIVER_ID}\"" \
    && pass "driver ${D_DRIVER_ID}" || fail "driver id missing from response"

  # -------------------------------------------------------------------------
  echo
  echo "10) Nearby search finds that driver, nearest first"
  nearby="$(curl -fsS "${DISPATCH_URL}/api/v1/drivers/nearby?latitude=${SMOKE_LAT}&longitude=${SMOKE_LON}&radiusKm=2")"
  show "GET ${DISPATCH_URL}/api/v1/drivers/nearby (2 km)" "$nearby"
  nearest="$(printf '%s' "$nearby" | sed -n 's/^\[{"driverId":"\([^"]*\)".*/\1/p')"
  [ "$nearest" = "$D_DRIVER_ID" ] \
    && pass "nearest driver is the one just registered" \
    || fail "unexpected nearest driver: ${nearest:-none}"

  # -------------------------------------------------------------------------
  echo
  echo "11) Reserve the driver for a trip"
  assignment_body='{
        "tripId": "'"${TRIP_ID}"'",
        "pickupLatitude": '"${SMOKE_LAT}"',
        "pickupLongitude": '"${SMOKE_LON}"',
        "radiusKm": 2
      }'
  prepare_signature POST "${DISPATCH_URL}/internal/v1/dispatch/assignments" "$assignment_body"
  assigned="$(curl -sS -D "$headers" -X POST "${DISPATCH_URL}/internal/v1/dispatch/assignments" \
    "${SIGN_HEADERS[@]}" -H 'Content-Type: application/json' -d "$assignment_body")"
  show "POST ${DISPATCH_URL}/internal/v1/dispatch/assignments" "$assigned"
  grep -qi '^HTTP/.* 201' "$headers" && pass "201 Created" || fail "expected 201"
  echo "$assigned" | grep -q "\"driverId\":\"${D_DRIVER_ID}\"" \
    && pass "reserved the expected driver" || fail "wrong driver in assignment"
  echo "$assigned" | grep -q '"status":"ASSIGNED"' \
    && pass "assignment status is ASSIGNED" || fail "unexpected assignment status"

  # -------------------------------------------------------------------------
  echo
  echo "12) The same request again is replayed, not duplicated (200 + header)"
  prepare_signature POST "${DISPATCH_URL}/internal/v1/dispatch/assignments" "$assignment_body"
  replayed="$(curl -sS -D "$headers" -X POST "${DISPATCH_URL}/internal/v1/dispatch/assignments" \
    "${SIGN_HEADERS[@]}" -H 'Content-Type: application/json' -d "$assignment_body")"
  show "POST .../assignments (identical request)" "$replayed"
  grep -qi '^HTTP/.* 200' "$headers" && pass "200 OK" || fail "expected 200"
  grep -qi '^x-assignment-replayed: true' "$headers" \
    && pass "X-Assignment-Replayed: true" || fail "replay header missing"
  echo "$replayed" | grep -q "\"driverId\":\"${D_DRIVER_ID}\"" \
    && pass "same driver returned" || fail "replay returned a different driver"

  # -------------------------------------------------------------------------
  echo
  echo "13) A different pickup for the same trip must conflict (409)"
  other_lat="$(awk -v lat="${SMOKE_LAT}" 'BEGIN { printf "%.6f", lat + 0.05 }')"
  conflict_body="$(mktemp)"
  conflict_payload='{"tripId": "'"${TRIP_ID}"'", "pickupLatitude": '"${other_lat}"',
         "pickupLongitude": '"${SMOKE_LON}"', "radiusKm": 2}'
  # The signature covers this exact body, so it is built once and reused.
  prepare_signature POST "${DISPATCH_URL}/internal/v1/dispatch/assignments" "$conflict_payload"
  conflict_code="$(curl -sS -o "$conflict_body" -w '%{http_code}' \
    -X POST "${DISPATCH_URL}/internal/v1/dispatch/assignments" \
    "${SIGN_HEADERS[@]}" \
    -H 'Content-Type: application/json' \
    -d "$conflict_payload")"
  show "POST .../assignments (different pickup)" "$(cat "$conflict_body")"
  [ "$conflict_code" = "409" ] && pass "409 Conflict as expected" || fail "expected 409, got ${conflict_code}"
  grep -q '"code":"ASSIGNMENT_CONFLICT"' "$conflict_body" \
    && pass "error code is ASSIGNMENT_CONFLICT" || fail "unexpected error code"
  rm -f "$conflict_body"

  # -------------------------------------------------------------------------
  echo
  echo "14) A reserved driver is no longer dispatchable"
  nearby_after="$(curl -fsS "${DISPATCH_URL}/api/v1/drivers/nearby?latitude=${SMOKE_LAT}&longitude=${SMOKE_LON}&radiusKm=2")"
  show "GET .../drivers/nearby (2 km) again" "$nearby_after"
  if printf '%s' "$nearby_after" | grep -q "\"driverId\":\"${D_DRIVER_ID}\""; then
    fail "reserved driver is still listed as available"
  else
    pass "reserved driver is not returned by the search"
  fi

  # -------------------------------------------------------------------------
  echo
  echo "15) Retrieve the assignment"
  prepare_signature GET "${DISPATCH_URL}/internal/v1/dispatch/assignments/${TRIP_ID}" ""
  assignment="$(curl -fsS "${SIGN_HEADERS[@]}" \
    "${DISPATCH_URL}/internal/v1/dispatch/assignments/${TRIP_ID}")"
  show "GET .../assignments/${TRIP_ID}" "$assignment"
  echo "$assignment" | grep -q '"status":"ASSIGNED"' \
    && pass "assignment is ASSIGNED" || fail "unexpected assignment status"

  # -------------------------------------------------------------------------
  echo
  echo "16) Cancel the assignment; the driver becomes dispatchable again"
  prepare_signature POST "${DISPATCH_URL}/internal/v1/dispatch/assignments/${TRIP_ID}/cancel" ""
  cancelled_assignment="$(curl -fsS -X POST "${SIGN_HEADERS[@]}" \
    "${DISPATCH_URL}/internal/v1/dispatch/assignments/${TRIP_ID}/cancel")"
  show "POST .../assignments/${TRIP_ID}/cancel" "$cancelled_assignment"
  echo "$cancelled_assignment" | grep -q '"status":"CANCELLED"' \
    && pass "assignment is CANCELLED" || fail "assignment not cancelled"
  nearby_released="$(curl -fsS "${DISPATCH_URL}/api/v1/drivers/nearby?latitude=${SMOKE_LAT}&longitude=${SMOKE_LON}&radiusKm=2")"
  show "GET .../drivers/nearby (2 km) after cancel" "$nearby_released"
  printf '%s' "$nearby_released" | grep -q "\"driverId\":\"${D_DRIVER_ID}\"" \
    && pass "released driver is dispatchable again" || fail "released driver is still hidden"

  # -------------------------------------------------------------------------
  echo
  echo "17) A radius beyond the configured maximum must be rejected (400)"
  status_code="$(curl -sS -o /dev/null -w '%{http_code}' \
    "${DISPATCH_URL}/api/v1/drivers/nearby?latitude=${SMOKE_LAT}&longitude=${SMOKE_LON}&radiusKm=50")"
  show "GET .../drivers/nearby (50 km)" "HTTP ${status_code}"
  [ "$status_code" = "400" ] && pass "400 Bad Request as expected" || fail "expected 400, got ${status_code}"

  # -------------------------------------------------------------------------
  echo
  echo "18) Unknown driver must be 404"
  status_code="$(curl -sS -o /dev/null -w '%{http_code}' \
    "${DISPATCH_URL}/api/v1/drivers/00000000-0000-0000-0000-000000000000")"
  show "GET /api/v1/drivers/{unknown}" "HTTP ${status_code}"
  [ "$status_code" = "404" ] && pass "404 Not Found as expected" || fail "expected 404, got ${status_code}"

  # Leave the fleet as we found it: the driver goes offline again.
  curl -fsS -o /dev/null -X PUT "${DISPATCH_URL}/api/v1/drivers/${D_DRIVER_ID}/availability" \
    -H 'Content-Type: application/json' -d '{"status":"OFFLINE"}'
fi

# ---------------------------------------------------------------------------
if [ "${SKIP_PAYMENT:-0}" != "1" ]; then
  echo
  echo "19) Payment Service (port 8082)"
  payment_url="${PAYMENT_URL:-http://localhost:8082}"
  pay_health="$(curl -fsS "${payment_url}/actuator/health")"
  show "GET ${payment_url}/actuator/health" "$pay_health"
  echo "$pay_health" | grep -q '"status":"UP"' && pass "payment health is UP" || fail "payment health is not UP"

  P_TRIP="$(uuid)"
  pay_headers="$(mktemp)"
  created_pay="$(curl -sS -D "$pay_headers" -X POST "${payment_url}/api/v1/payments" \
    -H 'Content-Type: application/json' \
    -H "Idempotency-Key: smoke-${P_TRIP}-create" \
    -d "{
          \"tripId\": \"${P_TRIP}\",
          \"riderId\": \"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11\",
          \"driverId\": \"9a7b6c5d-4e3f-4210-8a9b-0c1d2e3f4a5b\",
          \"amount\": 1000.00,
          \"currency\": \"AED\"
        }")"
  show "POST /api/v1/payments" "$created_pay"
  grep -qi '^HTTP/.* 201' "$pay_headers" && pass "201 Created" || fail "expected 201"
  PAYMENT_ID="$(printf '%s' "$created_pay" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')"
  [ -n "$PAYMENT_ID" ] && pass "payment id ${PAYMENT_ID}" || fail "no payment id in response"

  authorized_pay="$(curl -fsS -X POST "${payment_url}/api/v1/payments/${PAYMENT_ID}/authorize" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: smoke-${P_TRIP}-authorize" \
    -d '{"paymentMethodToken":"tok_ok"}')"
  show "POST .../authorize" "$authorized_pay"
  echo "$authorized_pay" | grep -q '"status":"AUTHORIZED"' && pass "status is AUTHORIZED" || fail "not authorized"

  captured_pay="$(curl -fsS -X POST "${payment_url}/api/v1/payments/${PAYMENT_ID}/capture" \
    -H "Idempotency-Key: smoke-${P_TRIP}-capture")"
  show "POST .../capture" "$captured_pay"
  echo "$captured_pay" | grep -q '"status":"CAPTURED"' && pass "status is CAPTURED" || fail "not captured"

  refunded_pay="$(curl -fsS -X POST "${payment_url}/api/v1/payments/${PAYMENT_ID}/refund" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: smoke-${P_TRIP}-refund" \
    -d '{"amount":250.00,"reason":"smoke test"}')"
  show "POST .../refund" "$refunded_pay"
  echo "$refunded_pay" | grep -q '"commissionShare":37.50' && pass "commission share is 37.50" || fail "unexpected commission split"
  echo "$refunded_pay" | grep -q '"driverShare":212.50' && pass "driver share is 212.50" || fail "unexpected driver split"

  ledger="$(curl -fsS "${payment_url}/api/v1/payments/${PAYMENT_ID}/ledger")"
  show "GET .../ledger" "$ledger"
  echo "$ledger" | grep -q '"balanced":true' && pass "ledger is balanced" || fail "ledger is not balanced"

  replayed_pay="$(curl -sS -D "$pay_headers" -o /dev/null -w '%{http_code}' -X POST "${payment_url}/api/v1/payments" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: smoke-${P_TRIP}-create" \
    -d "{
          \"tripId\": \"${P_TRIP}\",
          \"riderId\": \"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11\",
          \"driverId\": \"9a7b6c5d-4e3f-4210-8a9b-0c1d2e3f4a5b\",
          \"amount\": 1000.00,
          \"currency\": \"AED\"
        }")"
  show "POST /api/v1/payments (same Idempotency-Key)" "HTTP ${replayed_pay}"
  [ "$replayed_pay" = "201" ] && pass "replayed without creating a second payment" || fail "expected 201 replay, got ${replayed_pay}"
  grep -qi '^Idempotency-Replayed: true' "$pay_headers" && pass "Idempotency-Replayed header present" || fail "replay header missing"
  rm -f "$pay_headers"
fi

rm -f "$headers"
printf '\nAll smoke checks passed.\n'
