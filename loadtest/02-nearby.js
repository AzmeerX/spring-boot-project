import http from 'k6/http';
import { check } from 'k6';
import { DISPATCH, registerDriver } from './lib.js';

export function setup() {
  // Registered away from the dispatch/lifecycle pools so this benchmark's search
  // cost does not drift as those scenarios add drivers.
  const ids = [];
  for (let i = 0; i < 20; i++) {
    const angle = (i / 20) * 2 * Math.PI;
    ids.push(registerDriver(24.86 + 0.01 * Math.sin(angle), 67.00 + 0.01 * Math.cos(angle)));
  }
  return { drivers: ids.filter((id) => id !== null) };
}

export default function () {
  const res = http.get(DISPATCH + '/api/v1/drivers/nearby?latitude=24.86&longitude=67.00&radiusKm=5');
  check(res, { 'nearby 200': (r) => r.status === 200 });
}
