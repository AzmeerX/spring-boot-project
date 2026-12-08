import { check } from 'k6';
import { Counter } from 'k6/metrics';
import { DISPATCH, uuid, signed } from './lib.js';
import { registerDrivers } from './lib.js';

const assigned = new Counter('bench_dispatch_assigned');
const unassigned = new Counter('bench_dispatch_unavailable');

export function setup() {
  return { drivers: registerDrivers(60) };
}

export default function () {
  const body = JSON.stringify({
    tripId: uuid(),
    pickupLatitude: 25.08,
    pickupLongitude: 55.14,
    radiusKm: 5,
  });
  const res = signed('POST', DISPATCH + '/internal/v1/dispatch/assignments', body, [200, 201, 409]);
  check(res, { 'assignment answered': (r) => r.status === 201 || r.status === 200 || r.status === 409 });
  if (res.status === 201 || res.status === 200) { assigned.add(1); }
  if (res.status === 409) { unassigned.add(1); }
}
