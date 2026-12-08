# M4.4B — Operator tooling, reconciliation and DLQ management

Status: **implemented and verified** against real PostgreSQL 16, DynamoDB Local and
ElasticMQ. Counts and names below are the tests that actually ran.

---

## 1. The problem this solves

M4.3 made every failure *durable*: a declined void left `VOID_DECLINED`, a
cancellation against an occupied driver left `CONFLICT_IN_PROGRESS`, and a poison
message sat in a DLQ. Durable is not the same as usable — nothing could read
those records, retry them, or explain them to a customer.

This milestone adds the operator surface, and three constraints shape all of it:

1. **No endpoint can rewrite financial history.** There is no way to post,
   delete or edit a ledger entry from `/ops`, and captured money is never
   voided — the only accepted resolution for it refers it to the refund
   workflow.
2. **Every action is attributable.** Actions write to `ops_audit`, in the same
   transaction as the change they describe.
3. **Retries are bounded and single-owner.** A conflict is claimed with one
   conditional `UPDATE`, so two operators (or an operator and the background
   worker) cannot both call the provider.

## 2. Payment conflicts

`GET /ops/v1/payments/conflicts`

```json
{
  "unresolved": 1,
  "conflicts": [
    {"trip_id": "...", "outcome": "VOID_DECLINED", "reason": "rider cancelled",
     "reconcile_attempts": 1, "resolution": null,
     "payment_id": "...", "payment_status": "AUTHORIZED", "amount": 1000.00}
  ]
}
```

Included outcomes: `VOID_DECLINED`, `VOID_UNKNOWN`, `CONFLICT_CAPTURED`,
`CONFLICT_PENDING_VOID`, excluding anything already resolved.

## 3. Reconciliation

`POST /ops/v1/payments/{paymentId}/reconcile` (header `X-Raahi-Actor`)

One attempt, always with the **same provider reference**, so a provider that
already acted replays instead of acting twice:

| Payment state | What happens | Audit action |
|---|---|---|
| `AUTHORIZED`, provider approves | `-> VOIDED`, guard resolved `RECONCILED_VOIDED` | `RECONCILE_VOIDED` |
| `AUTHORIZED`, provider declines again | unchanged, attempt counted | `RECONCILE_DECLINED` |
| anything else | unchanged | `RECONCILE_REFUSED` |
| already resolved / limit reached / held by someone else | unchanged | `RECONCILE_SKIPPED` |

The claim is the whole concurrency story:

```sql
UPDATE payment_trip_cancellations
   SET reconcile_attempts = reconcile_attempts + 1, last_reconcile_at = ?
 WHERE trip_id = ? AND resolution IS NULL AND reconcile_attempts < 3
```

Zero rows means somebody else owns it, it is done, or it has exhausted its
attempts. That is what makes concurrent operators and multiple service instances
safe without a lock, and it is why the background worker and the HTTP endpoint
can share one code path (`PaymentOpsService.reconcile`).

`PaymentReconciliationJob` runs the same method over the oldest open conflicts
every 60 s, in batches of 10, capped at 3 attempts, with a 5-minute initial delay
so a short-lived process never surprises anyone. Its actor is
`system:reconciliation`.

### External outcomes

`POST /ops/v1/payments/{paymentId}/resolution` with
`{"resolution": "VOIDED_EXTERNALLY" | "REFUND_REQUIRED", "note": "..."}`.

* `VOIDED_EXTERNALLY` — only for `AUTHORIZED`; records that the provider
  confirmed the void and moves the payment to `VOIDED`. No ledger entry, because
  a void never had one.
* `REFUND_REQUIRED` — only for `CAPTURED` / `PARTIALLY_REFUNDED`; changes **no
  money**, marks the conflict as referred, and leaves the refund workflow as the
  only path that can move the funds.

`VOID_UNKNOWN` is not a stored outcome: an unknown provider answer leaves the
message on the queue, where SQS redelivery retries it with the same reference
until it either succeeds or reaches the DLQ. Assuming "unknown" means "failed"
would be the one unrecoverable mistake, so nothing does.

## 4. Dispatch incidents

`GET /ops/v1/dispatch/incidents`

A cancellation that must not release a driver (assignment `ACCEPTED`, or the ride
already `COMPLETED`) records an incident in DynamoDB
(`raahi-dispatch-incidents`) at the same moment the outcome is recorded in the
inbox:

```json
{"tripId": "...", "eventId": "...", "outcome": "CONFLICT_ACCEPTED",
 "assignmentStatus": "ACCEPTED", "reason": "rider cancelled", "createdAt": "..."}
```

The endpoint is read-only. Releasing an occupied driver stays impossible by
design; the incident exists so a human can decide what the rider is owed.

## 5. DLQ inspection and replay

`GET /ops/v1/messaging/dlq?max=10` — peeks, never acknowledges:

```json
{"messages": [{"messageId": "...", "receiveCount": "3", "signatureValid": true,
               "eventType": "TripCancelled", "eventId": "...",
               "correlationId": "...", "schemaVersion": 6}]}
```

An invalid message reports `signatureValid: false` and the decode failure, which
is usually the reason it died.

`POST /ops/v1/messaging/dlq/replay?max=10` (header `X-Raahi-Actor`):

1. receive a bounded batch (max 20);
2. `codec.decode(body)` — **decoding verifies the HMAC**, so a tampered message
   cannot be pushed back in; it is left in the DLQ with `SKIPPED_INVALID_SIGNATURE`;
3. if the message id was already replayed once, it is left in place as
   `QUARANTINED_REPEAT` (loop protection);
4. otherwise the **exact bytes** are republished, so event id, correlation id,
   schema version and signature survive by construction;
5. the DLQ copy is deleted only after the publish succeeded;
6. every outcome is written to `ops_audit`.

Only this service's own queue can be named — the queue is taken from
configuration, not from the request, so an operator cannot ask the service to
drain somebody else's DLQ.

## 6. Authentication and audit

`/ops/**` is behind the same signed-request filter as `/internal/**` (M4.4A):
`X-Raahi-Timestamp`, `X-Raahi-Nonce`, `X-Raahi-Signature`, 401 for bad
credentials, 403 for stale/replayed.

`X-Raahi-Actor` is required on every action and is recorded verbatim. It is
**attribution, not authorization**: anyone holding the signing secret can claim
any name. Real per-operator identity would need per-operator credentials, which
this milestone deliberately does not build.

`ops_audit` is append-only in the application: there is no update or delete path,
and it has no foreign key to money tables, so an audit row can never block a
domain commit.

## 7. Verified scenarios

| Scenario | Test | Result |
|---|---|---|
| `/ops` rejects unsigned callers | `PaymentOpsIT.opsRequiresSignature` | pass |
| A declined void is visible as a conflict | `PaymentOpsIT.conflictIsListedThenReconciled` | pass |
| Reconcile voids with the same reference, audited | `PaymentOpsIT.conflictIsListedThenReconciled` | pass |
| Two operators reconciling void exactly once | `PaymentOpsIT.concurrentReconcileAppliesOnce` | pass |
| Externally confirmed void is recorded, not inferred | `PaymentOpsIT.externalResolutionIsAudited` | pass |
| Captured money can only be referred to refunds | `PaymentOpsIT.capturedMoneyIsNeverReversedByAnOperator` | pass |
| DLQ inspect shows type, id, schema, signature validity | `PaymentOpsIT.dlqInspectAndReplay` | pass |
| DLQ replay republishes byte-for-byte and consumes it | `PaymentOpsIT.dlqInspectAndReplay` | pass |
| Occupied-driver cancellation becomes an incident | `DispatchIncidentIT.acceptedCancellationIsRecordedAsIncident` | pass |
| Incident view rejects unsigned callers | `DispatchIncidentIT.incidentsRequireSignature` | pass |
| Poison message quarantines instead of looping | `PaymentDeadLetterIT.poisonMessageReachesDeadLetterQueue` | pass |

## 8. Known limitations

* **`X-Raahi-Actor` is self-asserted.** Auditable, not tamper-proof.
* **Replay protection is per instance** (unchanged from M4.4A): a replay aimed at
  another instance of the same service would pass; the timestamp window is the
  backstop.
* **DLQ replay is implemented for the payment queue only.** The dispatch and trip
  DLQs still need the same treatment; the code is written to be copied, and the
  queue name is configuration-driven rather than request-driven.
* **No incident resolution endpoint.** Incidents are visible, not actionable —
  which is honest, because releasing an occupied driver is not something an HTTP
  call should do without a policy.
* **`VOID_UNKNOWN` relies on SQS redelivery**, not on the reconciliation worker,
  because an unknown answer is not stored as an outcome.
