import http from 'k6/http';
import { check } from 'k6';
import { PAYMENT, uuid, uniq, jsonHeaders } from './lib.js';

export default function () {
  const created = http.post(PAYMENT + '/api/v1/payments', JSON.stringify({
    tripId: uuid(), riderId: uuid(), driverId: uuid(), amount: 100.00, currency: 'AED',
  }), { headers: jsonHeaders({ 'Idempotency-Key': uniq('pay-idem') }) });
  if (created.status !== 201) {
    check(created, { 'payment created': () => false });
    return;
  }
  const id = created.json('id');
  const auth = http.post(PAYMENT + '/api/v1/payments/' + id + '/authorize',
    JSON.stringify({ paymentMethodToken: 'tok_ok' }),
    { headers: jsonHeaders({ 'Idempotency-Key': uniq('auth-idem') }) });
  check(auth, { 'authorized': (r) => r.status === 200 });
  if (auth.status !== 200) { return; }

  const cap = http.post(PAYMENT + '/api/v1/payments/' + id + '/capture', null,
    { headers: jsonHeaders({ 'Idempotency-Key': uniq('cap-idem') }) });
  check(cap, { 'captured': (r) => r.status === 200 });
}
