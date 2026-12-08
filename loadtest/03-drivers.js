import http from 'k6/http';
import { check } from 'k6';
import { DISPATCH, registerDriver, uniq, jsonHeaders } from './lib.js';

export default function () {
  const driverId = registerDriver(25.08, 55.14);
  check(driverId, { 'driver created': (id) => id !== null });
  if (!driverId) { return; }

  const loc = http.put(DISPATCH + '/api/v1/drivers/' + driverId + '/location',
    JSON.stringify({ latitude: 25.080123, longitude: 55.140123 }),
    { headers: jsonHeaders() });
  check(loc, { 'location 200': (r) => r.status === 200 });

  const avail = http.put(DISPATCH + '/api/v1/drivers/' + driverId + '/availability',
    JSON.stringify({ status: 'AVAILABLE' }),
    { headers: jsonHeaders() });
  check(avail, { 'availability 200': (r) => r.status === 200 });
}
