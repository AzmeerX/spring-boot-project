import http from 'k6/http';
import { check } from 'k6';
import { PAYMENT, uuid, uniq, jsonHeaders } from './lib.js';

export default function () {
  const body = {
    tripId: uuid(),
    riderId: uuid(),
    driverId: uuid(),
    amount: 100.00,
    currency: 'AED',
  };
  const created = http.post(PAYMENT + '/api/v1/payments', JSON.stringify(body), {
    headers: jsonHeaders({ 'Idempotency-Key': uniq('pay-idem') }),
  });
  check(created, { 'payment created': (r) => r.status === 201 });
  if (created.status !== 201) { return; }
  const id = created.json('id');
  const auth = http.post(PAYMENT + '/api/v1/payments/' + id + '/authorize',
    JSON.stringify({ paymentMethodToken: 'tok_ok' }),
    { headers: jsonHeaders({ 'Idempotency-Key': uniq('auth-idem') }) });
  check(auth, { 'authorized': (r) => r.status === 200 });
}
