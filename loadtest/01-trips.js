import http from 'k6/http';
import { check } from 'k6';
import { TRIP, uuid, uniq, jsonHeaders } from './lib.js';

export const options = { discardResponseBodies: false };

export default function () {
  const body = {
    riderId: uuid(),
    pickupLatitude: 25.080000,
    pickupLongitude: 55.140000,
    dropoffLatitude: 25.253174,
    dropoffLongitude: 55.365673,
  };
  const created = http.post(TRIP + '/api/v1/trips', JSON.stringify(body), {
    headers: jsonHeaders({ 'Idempotency-Key': uniq('idem'), 'X-Correlation-ID': uniq('corr') }),
  });
  check(created, { 'create 201': (r) => r.status === 201 });
  if (created.status === 201) {
    const id = created.json('id');
    const got = http.get(TRIP + '/api/v1/trips/' + id);
    check(got, { 'get 200': (r) => r.status === 200 });
  }
}
