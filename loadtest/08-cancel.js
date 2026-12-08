import http from 'k6/http';
import { check } from 'k6';
import { TRIP, uuid, uniq, jsonHeaders } from './lib.js';

export default function () {
  const created = http.post(TRIP + '/api/v1/trips', JSON.stringify({
    riderId: uuid(),
    pickupLatitude: 25.080000, pickupLongitude: 55.140000,
    dropoffLatitude: 25.253174, dropoffLongitude: 55.365673,
  }), { headers: jsonHeaders({ 'Idempotency-Key': uniq('idem') }) });
  if (created.status !== 201) {
    check(created, { 'created': () => false });
    return;
  }
  const id = created.json('id');
  const cancelled = http.post(TRIP + '/api/v1/trips/' + id + '/cancel',
    JSON.stringify({ reason: 'benchmark' }),
    { headers: jsonHeaders({ 'Idempotency-Key': uniq('cancel-idem') }) });
  check(cancelled, { 'cancelled': (r) => r.status === 200 });
}
