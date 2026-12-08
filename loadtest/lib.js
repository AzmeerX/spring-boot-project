import http from 'k6/http';
import crypto from 'k6/crypto';
import { check } from 'k6';

export const TRIP = __ENV.TRIP_URL || 'http://trip-service:8080';
export const DISPATCH = __ENV.DISPATCH_URL || 'http://dispatch-service:8081';
export const PAYMENT = __ENV.PAYMENT_URL || 'http://payment-service:8082';
export const SECRET = __ENV.INTERNAL_SECRET || 'raahi-local-internal-signing-secret-dev';
export const RUN = __ENV.RUN_ID || 'bench';

let counter = 0;

/** A v4-shaped UUID; uniqueness only needs to hold for one benchmark run. */
export function uuid() {
  const hex = '0123456789abcdef';
  let s = '';
  for (let i = 0; i < 32; i++) {
    s += hex[Math.floor(Math.random() * 16)];
  }
  return s.slice(0, 8) + '-' + s.slice(8, 12) + '-4' + s.slice(13, 16)
    + '-a' + s.slice(17, 20) + '-' + s.slice(20, 32);
}

export function uniq(prefix) {
  counter += 1;
  // setup() runs outside an iteration, where __ITER is not defined.
  const vu = typeof __VU === 'undefined' ? 0 : __VU;
  const iter = typeof __ITER === 'undefined' ? 0 : __ITER;
  // k6 resets VU ids, iterations and module state for every invocation, so a key
  // built only from those replays the previous stage's key (and would hit the
  // nonce cache / idempotency ledger of an earlier run).
  const salt = Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
  return prefix + '-' + RUN + '-' + vu + '-' + iter + '-' + counter + '-' + salt;
}

export function jsonHeaders(extra) {
  const headers = { 'Content-Type': 'application/json' };
  if (extra) {
    for (const k in extra) { headers[k] = extra[k]; }
  }
  return headers;
}

/**
 * Signs a request the way InternalRequestSigner does:
 * METHOD \n path?query \n timestamp \n nonce \n sha256hex(body)
 */
export function signed(method, url, body, expectedStatuses) {
  const path = url.replace(/^https?:\/\/[^/]+/, '');
  const timestamp = Math.floor(Date.now() / 1000);
  const nonce = uniq('nonce');
  const bodyText = body === null || body === undefined ? '' : body;
  const bodyHash = crypto.sha256(bodyText, 'hex');
  const canonical = method + '\n' + path + '\n' + timestamp + '\n' + nonce + '\n' + bodyHash;
  const signature = crypto.hmac('sha256', SECRET, canonical, 'hex');
  const params = {
    headers: {
      'Content-Type': 'application/json',
      'X-Raahi-Timestamp': String(timestamp),
      'X-Raahi-Nonce': nonce,
      'X-Raahi-Signature': signature,
    },
  };
  if (expectedStatuses) {
    params.responseCallback = http.expectedStatuses.apply(null, expectedStatuses);
  }
  return http.request(method, url, bodyText, params);
}

export function createTrip() {
  const body = {
    riderId: uuid(),
    pickupLatitude: 25.080000,
    pickupLongitude: 55.140000,
    dropoffLatitude: 25.253174,
    dropoffLongitude: 55.365673,
  };
  const res = http.post(TRIP + '/api/v1/trips', JSON.stringify(body), {
    headers: jsonHeaders({ 'Idempotency-Key': uniq('trip-idem'), 'X-Correlation-ID': uniq('corr') }),
  });
  check(res, { 'trip created': (r) => r.status === 201 });
  return res;
}

/** The API accepts at most six decimal places. */
function round6(value) {
  return Math.round(value * 1000000) / 1000000;
}

/** Registers a driver at the given point; returns the driver id or null. */
export function registerDriver(lat, lon) {
  const body = {
    name: 'Bench Driver',
    vehicle: {
      type: 'SEDAN',
      model: 'Toyota Camry',
      // The plate is the uniqueness key; a re-used benchmark RUN_ID must not
      // collide with drivers left behind by an earlier run.
      plateNumber: ('B' + Date.now().toString(36) + Math.random().toString(36).slice(2, 8)).slice(0, 20),
      color: 'White',
    },
    latitude: round6(lat),
    longitude: round6(lon),
    status: 'AVAILABLE',
  };
  const res = http.post(DISPATCH + '/api/v1/drivers', JSON.stringify(body), {
    headers: jsonHeaders(),
  });
  if (res.status === 201) {
    return res.json('driverId');
  }
  console.warn('driver_register_failed status=' + res.status + ' body=' + res.body);
  return null;
}

export function registerDrivers(count) {
  const ids = [];
  for (let i = 0; i < count; i++) {
    const angle = (i / count) * 2 * Math.PI;
    const lat = 25.08 + 0.02 * Math.sin(angle);
    const lon = 55.14 + 0.02 * Math.cos(angle);
    const id = registerDriver(lat, lon);
    if (id) { ids.push(id); }
  }
  return ids;
}
