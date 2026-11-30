package com.raahi.payment.service;

import com.raahi.payment.domain.OperationState;
import com.raahi.payment.domain.OperationType;
import com.raahi.payment.domain.PaymentOperation;
import com.raahi.payment.exception.ConcurrentOperationException;
import com.raahi.payment.exception.IdempotencyKeyConflictException;
import com.raahi.payment.repository.PaymentOperationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * PostgreSQL-backed idempotency for every mutating payment request.
 *
 * <pre>
 *   begin(key)  -- INSERT ... ON CONFLICT (idempotency_key) DO NOTHING
 *     inserted -> NEW      : we own the key, perform the operation
 *     conflict -> read row :
 *          same fingerprint -> REPLAY (stored status + body) or RESUME (refund only)
 *          other fingerprint -> 409 IDEMPOTENCY_KEY_CONFLICT
 * </pre>
 *
 * <p>The insert is the serialisation point: a concurrent duplicate blocks on the
 * unique index until the winner commits, then reads the committed row in the
 * same transaction. A failed operation rolls the reservation back with the
 * financial writes, so the key can be retried; a successful one commits the key
 * and the money together, so the guarantee survives a restart.</p>
 *
 * <p>Must run inside the caller's transaction ({@code MANDATORY}): a key that is
 * committed without its financial effect would be worse than no idempotency.</p>
 */
@Service
public class IdempotencyService {

    private final PaymentOperationRepository repository;
    private final Clock clock;

    public IdempotencyService(PaymentOperationRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public BeginResult begin(String key,
                             OperationType operation,
                             UUID paymentId,
                             String fingerprint,
                             boolean allowResume) {
        Instant now = Instant.now(clock);
        int inserted = repository.tryReserve(UUID.randomUUID(), key, operation.name(),
                paymentId, fingerprint, timestamp(now));
        if (inserted == 1) {
            return BeginResult.fresh();
        }

        PaymentOperation existing = repository.findByOperationKey(key)
                .orElseThrow(() -> new IllegalStateException(
                        "Idempotency key " + key + " is taken but cannot be read"));

        if (existing.getOperation() != operation
                || !existing.getRequestFingerprint().equals(fingerprint)) {
            throw new IdempotencyKeyConflictException(key);
        }
        if (existing.getState() == OperationState.COMPLETED) {
            return BeginResult.replay(new StoredResponse(
                    existing.getResponseStatus(), existing.getResponseBody()));
        }
        if (allowResume) {
            return BeginResult.resume();
        }
        throw new ConcurrentOperationException(
                "Another request is still completing idempotency key '" + key + "'; retry shortly");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(String key, UUID paymentId, int status, String body) {
        int updated = repository.complete(key, paymentId, status, body, timestamp(Instant.now(clock)));
        if (updated != 1) {
            throw new IllegalStateException(
                    "Idempotency key " + key + " could not be completed (rows updated: " + updated + ")");
        }
    }

    static Timestamp timestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }
}
