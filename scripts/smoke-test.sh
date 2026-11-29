#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Raahi API smoke test.
#
# Exercises the three Milestone 1 endpoints against a running stack and prints
# each request/response pair. Exits non-zero on the first unexpected status.
#
#   docker compose up --build -d
#   ./scripts/smoke-test.sh
# ---------------------------------------------------------------------------
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
RIDER_ID="${RIDER_ID:-3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11}"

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

rm -f "$headers"
printf '\nAll smoke checks passed.\n'
