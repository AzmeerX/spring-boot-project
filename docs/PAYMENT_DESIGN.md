# Payment Service — design notes (Milestone 3)

This document explains **why** the Payment Service is built the way it is. The
API reference lives in `README.md`; the cross-service architecture is in
`docs/ARCHITECTURE.md`.

---

## 1. Scope and boundaries

The Payment Service is an independent Spring Boot application with its own
schema (`payment`) inside the shared PostgreSQL 16 container. It never reads or
writes the Trip Service's tables: `tripId`, `riderId` and `driverId` are opaque
references. Cross-service integration (Trip → Payment over HTTP or SQS) is
deliberately deferred to Milestone 4, as is authentication.

Nothing in this service talks to a real payment provider. The provider boundary
is an interface (`PaymentGateway`) with one in-process implementation,
`LocalFakePaymentGateway`, which is deterministic and never performs I/O.

---

## 2. Payment lifecycle

```
CREATED ──authorize(approved)──► AUTHORIZED ──capture──► CAPTURED ──refund(partial)──► PARTIALLY_REFUNDED
   │                                │                        │                                   │
   └──authorize(declined)──► FAILED └──void──► VOIDED         └──refund(full)──► REFUNDED ◄────────┘
                                    └──capture(failed)──► FAILED
```

The transition table lives in `PaymentStatus.allowedNext()` and is the only
place that decides legality. Two properties are structural:

* **No path into `CAPTURED` except from `AUTHORIZED`, and no self-loop** — a
  payment cannot be captured twice.
* **`REFUNDED`, `VOIDED` and `FAILED` are terminal** — a voided authorization
  cannot be captured, a fully refunded payment cannot be refunded again.

Every illegal request is `409 INVALID_PAYMENT_STATE`; the message names the
current status and the attempted target.

A provider *decline* is not an illegal request: the payment becomes `FAILED`
and the API answers `402 PAYMENT_DECLINED`. A *timeout* changes nothing: the
API answers `502 PAYMENT_GATEWAY_UNAVAILABLE` and the same request can be
retried.

---

## 3. Schema

All tables live in schema `payment`, created and owned by Flyway
(`V1__create_payment_schema.sql`). Hibernate runs with `ddl-auto: validate`; it
never creates or alters anything.

| Table | Purpose | Notable constraints |
|---|---|---|
| `payments` | one row per trip | `UNIQUE (trip_id)`; `amount > 0`; `captured_amount` in `[0, amount]`; `refunded_amount` in `[0, captured_amount]`; status CHECK; currency `^[A-Z]{3}$`; `@Version` |
| `payment_operations` | idempotency records + stored responses | `UNIQUE (idempotency_key)`; state CHECK tying COMPLETED to a stored status/body |
| `ledger_accounts` | chart of accounts | `UNIQUE (code, currency)`; code CHECK; seeded for AED |
| `ledger_journals` | one balanced journal per financial operation | `total_debit = total_credit > 0`; `UNIQUE (operation, operation_reference)` |
| `ledger_entries` | the postings | `amount > 0`; type CHECK; FK to journal and account |
| `refunds` | refund intents and outcomes | `amount > 0`; `driver_share + commission_share = amount`; `UNIQUE (provider_reference)` |

Two triggers make history tamper-evident:

* `BEFORE UPDATE OR DELETE` on `ledger_entries` and `ledger_journals` raises
  `ledger history is append-only`. Corrections are new, compensating journals.
* A **deferred** constraint trigger on `ledger_entries` verifies at COMMIT that
  every journal's entry sums equal each other and its stored totals. A journal
  is inserted before its entries, so the check has to be deferred; any
  transaction that leaves it unbalanced is aborted.

---

## 4. Double-entry rules

Accounts (per currency):

| Code | Type | Meaning |
|---|---|---|
| `PROCESSOR_CLEARING` | ASSET | money held by the payment processor |
| `DRIVER_PAYABLE` | LIABILITY | money owed to the driver |
| `PLATFORM_COMMISSION_REVENUE` | REVENUE | commission earned by the platform |

**Capture** of a gross fare `G` with commission rate `r`:

```
commission = round(G * r, 2, HALF_UP)
DEBIT  PROCESSOR_CLEARING          G
CREDIT DRIVER_PAYABLE              G - commission
CREDIT PLATFORM_COMMISSION_REVENUE commission
```

Example, AED 1,000 at 15%:

```
DEBIT  PROCESSOR_CLEARING           1000.00
CREDIT DRIVER_PAYABLE                850.00
CREDIT PLATFORM_COMMISSION_REVENUE   150.00
```

**Refund** reverses the same split proportionally, as a *new* journal:

```
CREDIT PROCESSOR_CLEARING           R
DEBIT  DRIVER_PAYABLE               R - commissionShare
DEBIT  PLATFORM_COMMISSION_REVENUE  commissionShare
```

Zero-value legs are omitted (entries must be positive); the journal still
balances because the other leg carries the full amount.

Authorize and void move no money, so they post no journal. That is deliberate:
a ledger that records authorizations would double-count money that never moved.

---

## 5. Refund arithmetic and rounding

Commission must be reversed against the **cumulative** refunded amount, not
per-refund, or the rounding residual is lost:

```
targetCommission = round((refundedSoFar + refund) * r, 2, HALF_UP)
commissionShare  = targetCommission - commissionReversed
driverShare      = refund - commissionShare
```

`refundedSoFar` is the sum of credits to `PROCESSOR_CLEARING` for the payment;
`commissionReversed` is the sum of debits to `PLATFORM_COMMISSION_REVENUE`. Both
are read from the ledger, so the calculation cannot drift from what was posted.

Worked example, 100.00 captured at 10%, refunded as 33.33 + 33.33 + 33.34:

| Refund | Cumulative | Target commission | Share | Driver |
|---|---|---|---|---|
| 33.33 | 33.33 | 3.33 | 3.33 | 30.00 |
| 33.33 | 66.66 | 6.67 | 3.34 | 29.99 |
| 33.34 | 100.00 | 10.00 | 3.33 | 30.01 |
| **Total** | | **10.00** | | **90.00** |

The driver's cumulative debit equals the original credit exactly, so a full
refund leaves every account at zero without a residual line.

---

## 6. Idempotency

Every mutating endpoint requires `Idempotency-Key`. The record lives in
PostgreSQL (`payment_operations`) and stores the exact response.

```
begin:  INSERT ... ON CONFLICT (idempotency_key) DO NOTHING
  inserted  -> we own the key; perform the operation and complete(key, status, body)
  0 rows    -> read the row:
                 same fingerprint  -> replay stored status + body (Idempotency-Replayed: true)
                 other fingerprint -> 409 IDEMPOTENCY_KEY_CONFLICT
                 IN_PROGRESS       -> 409 CONCURRENT_OPERATION (refund may instead resume)
```

Why this is safe under concurrency: the unique index is the serialisation
point. A competing INSERT blocks until the winner's transaction ends; if the
winner committed, the loser's INSERT reports 0 rows and its next SELECT (a new
statement, new snapshot under READ COMMITTED) sees the committed row. If the
winner rolled back, the loser's INSERT succeeds and becomes the winner. The key
and the financial write commit together, so a key can never exist without its
effect, and a crash cannot leave a key blocking retries.

A **failed** request (validation, conflict) rolls the reservation back with the
transaction, so the client may retry with the same key. A **provider decline**
is a different matter: the payment becomes `FAILED`, so the 402 is stored and
replayed like any other outcome.

---

## 7. Provider abstraction and failure recovery

`PaymentGateway` has four operations. Each takes a deterministic provider
reference:

* authorize / capture / void: `pay-<paymentId>-<operation>`
* refund: `refund-<sha256(idempotencyKey)[0..40]>`

The provider is the idempotency boundary for its own operations, so a retry
after "provider succeeded, application died" reaches the provider as the *same*
operation. The integration suite proves this with the `tok_timeout_then_ok`
token: the first authorize times out (502, payment unchanged), the retry is
approved by the provider and the payment moves to `AUTHORIZED`.

Transaction placement:

* `authorize`, `capture`, `void` — provider call **outside** the database
  transaction, then a short transaction that locks the payment row, re-checks
  the lifecycle, writes the state and (for capture) the ledger.
* `refund` — two short transactions with the provider call between them:
  1. lock the payment, validate against the remaining amount, reserve it,
     insert a `PENDING` refund row; commit;
  2. provider refund; then lock again, post the ledger journal, mark the refund
     `SUCCEEDED`, apply the refund to the payment, complete the idempotency key.

If the process dies between the two, retrying with the **same idempotency key**
resumes: the refund row is found by its deterministic provider reference, the
provider replays its result, and the ledger is posted once. A provider failure
releases the reservation and marks the refund `FAILED`.

---

## 8. Concurrency strategy

* A `SELECT ... FOR UPDATE` row lock on `payments` serialises every financial
  mutation of one payment, across instances and including rollback. No JVM
  lock is used anywhere.
* `@Version` on `Payment` remains as a second line of defence for updates that
  bypass the lock.
* Unique constraints do the rest: one payment per trip, one journal per
  operation, one row per idempotency key, one provider refund per reference.
* Refund reservations count against the remaining amount, so two concurrent
  refunds cannot both pass the check. The loser sees `409
  REFUND_EXCEEDS_CAPTURED` and writes nothing.

---

## 9. API examples

```bash
# create (idempotent)
curl -i -X POST http://localhost:8082/api/v1/payments \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: 5b1c8a2e-create-1' \
  -d '{"tripId":"0b9e...","riderId":"3f0c...","driverId":"9a7b...",
       "amount":1000.00,"currency":"AED"}'

# authorize with a provider token (never a card number)
curl -i -X POST http://localhost:8082/api/v1/payments/$PAYMENT_ID/authorize \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: auth-1' \
  -d '{"paymentMethodToken":"tok_ok"}'

# capture
curl -i -X POST http://localhost:8082/api/v1/payments/$PAYMENT_ID/capture \
  -H 'Idempotency-Key: capture-1'

# partial refund
curl -i -X POST http://localhost:8082/api/v1/payments/$PAYMENT_ID/refund \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: refund-1' \
  -d '{"amount":250.00,"reason":"rider complaint"}'

# history and ledger
curl -s http://localhost:8082/api/v1/payments/$PAYMENT_ID
curl -s http://localhost:8082/api/v1/payments/$PAYMENT_ID/ledger
```

Numbers are JSON numbers with two decimals; the service stores `NUMERIC(12,2)`
and never uses floating point. `amount` must be positive and at most 2 decimal
places (Bean Validation + the domain factory).

---

## 10. Tests

* **Unit** (31): state machine, entity rules, commission split, refund split
  and cumulative rounding, gateway outcomes and replay, fingerprinting.
* **Integration** (real PostgreSQL 16, real HTTP, Flyway-created schema):
  lifecycle, declines, double capture, void-then-capture, one-payment-per-trip,
  idempotent replay and payload mismatch, timeout/retry recovery, ledger
  balance and immutability, partial/full refunds with residual, over-refund,
  concurrent duplicate capture, concurrent refunds exceeding the amount,
  concurrent duplicate create, concurrent authorize/void.

Run them with:

```bash
docker compose --profile test run --rm payment-tests
```

---

## 11. Known limitations

* **No real provider.** The gateway is a deterministic local fake. A real
  adapter must implement the same provider-reference idempotency and return
  `UNKNOWN` rather than pretending a timeout is a failure.
* **No authentication.** `/api/v1/payments/**` is open in Milestone 3; service
  auth belongs to Milestone 4.
* **No Trip → Payment wiring.** Nothing calls this service automatically yet;
  a trip's fare is supplied by the caller. Events and/or an HTTP call are M4.
* **No reconciliation job.** Provider settlements are not imported or compared
  against the ledger.
* **Refund crash recovery is key-bound.** A refund interrupted between the two
  transactions is completed by retrying with the same `Idempotency-Key`; there
  is no background sweeper for abandoned keys.
* **Ledger reads are not paginated.** A payment has at most a handful of
  journals in practice (one capture plus refunds); the endpoint returns all of
  them.
* **One currency per payment, accounts per currency.** Multi-currency payments
  within one journal are rejected by design; cross-currency conversion is out
  of scope.
* **No partial capture.** Capture always captures the full authorized amount,
  matching the fare model; partial capture would be a new transition.
