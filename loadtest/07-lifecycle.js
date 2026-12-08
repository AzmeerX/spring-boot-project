import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend } from 'k6/metrics';
import { TRIP, DISPATCH, PAYMENT, uuid, uniq, jsonHeaders, signed, registerDriver, registerDrivers } from './lib.js';

const assignSeconds = new Trend('lifecycle_assign_seconds', true);
const captureSeconds = new Trend('lifecycle_capture_seconds', true);

export function setup() {
  return { drivers: registerDrivers(30) };
}

export default function () {
  // Supply follows demand: a fixed setup pool is exhausted after N rides, which
  // would measure "no driver available" rather than the asynchronous chain.
  registerDriver(25.08 + (Math.random() - 0.5) * 0.01,
    55.14 + (Math.random() - 0.5) * 0.01);

  const created = http.post(TRIP + '/api/v1/trips', JSON.stringify({
    riderId: uuid(),
    pickupLatitude: 25.080000, pickupLongitude: 55.140000,
    dropoffLatitude: 25.253174, dropoffLongitude: 55.365673,
  }), { headers: jsonHeaders({ 'Idempotency-Key': uniq('idem') }) });
  if (created.status !== 201) {
    check(created, { 'created': () => false });
    return;
  }
  const tripId = created.json('id');
  // Capture validates that the authorized amount equals the trip's fare.
  const fare = created.json('fare.amount');

  // Dispatch assigns asynchronously through the outbox -> queue -> consumer chain.
  const started = Date.now();
  let assigned = false;
  for (let i = 0; i < 80; i++) {
    const trip = http.get(TRIP + '/api/v1/trips/' + tripId);
    const status = trip.status === 200 ? trip.json('status') : '';
    if (status === 'DRIVER_ASSIGNED') { assigned = true; break; }
    if (status === 'DISPATCH_UNAVAILABLE' || status === 'CANCELLED') { break; }
    sleep(0.25);
  }
  if (assigned) { assignSeconds.add((Date.now() - started) / 1000); }
  check(assigned, { 'driver assigned': (a) => a });

  const payment = http.post(PAYMENT + '/api/v1/payments', JSON.stringify({
    tripId: tripId, riderId: uuid(), driverId: uuid(), amount: fare, currency: 'AED',
  }), { headers: jsonHeaders({ 'Idempotency-Key': uniq('pay-idem') }) });
  check(payment, { 'payment created': (r) => r.status === 201 });
  if (payment.status !== 201) { return; }
  const paymentId = payment.json('id');
  const auth = http.post(PAYMENT + '/api/v1/payments/' + paymentId + '/authorize',
    JSON.stringify({ paymentMethodToken: 'tok_ok' }),
    { headers: jsonHeaders({ 'Idempotency-Key': uniq('auth-idem') }) });
  check(auth, { 'authorized': (r) => r.status === 200 });

  if (!assigned) { return; }

  const accepted = signed('POST', DISPATCH + '/internal/v1/dispatch/assignments/' + tripId + '/accept', null);
  check(accepted, { 'accepted': (r) => r.status === 200 });
  const completed = signed('POST', DISPATCH + '/internal/v1/dispatch/assignments/' + tripId + '/complete', null);
  check(completed, { 'completed': (r) => r.status === 200 });

  // TripCompleted -> Payment capture is asynchronous.
  const completedAt = Date.now();
  let captured = false;
  for (let i = 0; i < 80; i++) {
    const p = http.get(PAYMENT + '/api/v1/payments/' + paymentId);
    if (p.status === 200 && p.json('status') === 'CAPTURED') { captured = true; break; }
    sleep(0.25);
  }
  if (captured) { captureSeconds.add((Date.now() - completedAt) / 1000); }
  check(captured, { 'payment captured': (c) => c });
}
