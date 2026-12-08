package com.raahi.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.raahi.payment.api.dto.CreatePaymentRequest;
import com.raahi.payment.api.dto.LedgerResponse;
import com.raahi.payment.api.dto.PaymentResponse;
import com.raahi.payment.api.dto.RefundResponse;
import com.raahi.payment.api.error.ApiErrorWriter;
import com.raahi.payment.domain.EntryType;
import com.raahi.payment.domain.LedgerEntry;
import com.raahi.payment.domain.LedgerJournal;
import com.raahi.payment.domain.OperationType;
import com.raahi.payment.domain.Payment;
import com.raahi.payment.metrics.PaymentMetrics;
import com.raahi.payment.domain.PaymentStatus;
import com.raahi.payment.domain.Refund;
import com.raahi.payment.domain.RefundStatus;
import com.raahi.payment.exception.ConcurrentOperationException;
import com.raahi.payment.exception.DuplicatePaymentForTripException;
import com.raahi.payment.exception.GatewayUnavailableException;
import com.raahi.payment.exception.InvalidPaymentStateException;
import com.raahi.payment.exception.TripCancelledException;
import com.raahi.payment.messaging.PaymentTripCancellations;
import com.raahi.payment.exception.PaymentNotFoundException;
import com.raahi.payment.exception.RefundExceedsCapturedException;
import com.raahi.payment.gateway.GatewayOutcome;
import com.raahi.payment.gateway.GatewayResult;
import com.raahi.payment.gateway.PaymentGateway;
import com.raahi.payment.repository.PaymentRepository;
import com.raahi.payment.repository.RefundRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Payment use cases.
 *
 * <p>Provider calls happen outside the database transaction wherever the
 * operation is a single state change (authorize, capture, void): the provider
 * reference is deterministic, so if the application dies after the provider
 * succeeded, the retry reaches the provider as the same operation and then
 * commits the state. Refunds use two short transactions with the provider call
 * in between, because the amount must be reserved against the payment before
 * the provider is asked to move it.</p>
 *
 * <p>Every mutation reserves its Idempotency-Key inside the transaction that
 * performs the financial write, so a key can never be committed without its
 * effect (or the reverse).</p>
 */
@Service
public class PaymentService {

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentGateway gateway;
    private final LedgerService ledger;
    private final IdempotencyService idempotency;
    private final RefundSplitCalculator refundSplit;
    private final TransactionTemplate tx;
    private final ObjectMapper objectMapper;
    private final ApiErrorWriter errorWriter;
    private final PaymentTripCancellations cancellations;
    private final Clock clock;
    private final PaymentMetrics metrics;

    public PaymentService(PaymentRepository payments,
                          RefundRepository refunds,
                          PaymentGateway gateway,
                          LedgerService ledger,
                          IdempotencyService idempotency,
                          RefundSplitCalculator refundSplit,
                          TransactionTemplate tx,
                          ObjectMapper objectMapper,
                          ApiErrorWriter errorWriter,
                          PaymentTripCancellations cancellations,
                          Clock clock,
                          PaymentMetrics metrics) {
        this.payments = payments;
        this.refunds = refunds;
        this.gateway = gateway;
        this.ledger = ledger;
        this.idempotency = idempotency;
        this.refundSplit = refundSplit;
        this.tx = tx;
        this.objectMapper = objectMapper;
        this.errorWriter = errorWriter;
        this.cancellations = cancellations;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * The trip state is authoritative for money: a cancelled trip may neither
     * receive a payment nor move money through one.
     */
    private void requireNotCancelled(UUID tripId) {
        if (cancellations.exists(tripId)) {
            throw new TripCancelledException(tripId, cancellations.outcomeOf(tripId));
        }
    }

    // ------------------------------------------------------------------ create

    @Transactional
    public OperationResult create(CreatePaymentRequest request, String idempotencyKey) {
        String fingerprint = RequestFingerprint.of("CREATE",
                request.getTripId().toString(),
                request.getRiderId().toString(),
                request.getDriverId().toString(),
                request.getAmount().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString(),
                request.getCurrency());

        BeginResult begin = idempotency.begin(idempotencyKey, OperationType.CREATE, null, fingerprint, false);
        if (begin.isReplay()) {
            return OperationResult.replay(begin.getReplay());
        }

        Optional<Payment> existing = payments.findByTripId(request.getTripId());
        if (existing.isPresent()) {
            throw new DuplicatePaymentForTripException(request.getTripId());
        }

        // A cancellation may have been consumed before this request arrived. The
        // guard is the authority: without this check the payment would be created
        // and could later be authorized, charging a ride that never happened.
        requireNotCancelled(request.getTripId());

        Payment payment = Payment.create(UUID.randomUUID(),
                request.getTripId(), request.getRiderId(), request.getDriverId(),
                request.getAmount(), request.getCurrency(), Instant.now(clock));
        payments.saveAndFlush(payment);

        String body = json(new PaymentResponse(payment));
        idempotency.complete(idempotencyKey, payment.getId(), 201, body);
        return OperationResult.fresh(201, body, payment.getId());
    }

    // ------------------------------------------------------------------ authorize

    public OperationResult authorize(UUID paymentId, String paymentMethodToken, String idempotencyKey) {
        Payment snapshot = requirePayment(paymentId);
        requireNotCancelled(snapshot.getTripId());
        if (snapshot.getStatus() != PaymentStatus.CREATED) {
            throw new InvalidPaymentStateException(paymentId, snapshot.getStatus(), PaymentStatus.AUTHORIZED);
        }

        String fingerprint = RequestFingerprint.of("AUTHORIZE",
                paymentId.toString(), paymentMethodToken);
        GatewayResult result = gateway.authorize(
                RequestFingerprint.operationReference(paymentId, "AUTHORIZE"),
                paymentMethodToken, snapshot.getAmount(), snapshot.getCurrency());

        if (result.getOutcome() == GatewayOutcome.UNKNOWN) {
            metrics.authorizationFailed();
            throw new GatewayUnavailableException(
                    "The payment provider did not confirm the authorization; the payment is unchanged and retrying is safe");
        }

        return tx.execute(status -> {
            // Lock the payment row BEFORE reserving the key. The key insert takes
            // a KEY SHARE lock on this row through its foreign key; taking FOR
            // UPDATE afterwards would then deadlock against a concurrent request
            // doing the same thing in the opposite order.
            Payment payment = lock(paymentId);
            BeginResult begin = idempotency.begin(idempotencyKey, OperationType.AUTHORIZE,
                    paymentId, fingerprint, false);
            if (begin.isReplay()) {
                return OperationResult.replay(begin.getReplay());
            }
            if (payment.getStatus() != PaymentStatus.CREATED) {
                throw new InvalidPaymentStateException(paymentId, payment.getStatus(), PaymentStatus.AUTHORIZED);
            }

            if (result.getOutcome() == GatewayOutcome.APPROVED) {
                payment.authorize(paymentMethodToken, result.getProviderReference(), Instant.now(clock));
                String body = json(new PaymentResponse(payment));
                idempotency.complete(idempotencyKey, paymentId, 200, body);
                metrics.authorizationSucceeded();
                return OperationResult.fresh(200, body, paymentId);
            }

            payment.fail(result.getFailureCode(), Instant.now(clock));
            String body = errorWriter.json(HttpStatus.PAYMENT_REQUIRED, "PAYMENT_DECLINED",
                    "The payment provider declined the authorization");
            idempotency.complete(idempotencyKey, paymentId, 402, body);
            metrics.authorizationFailed();
            return OperationResult.fresh(402, body, paymentId);
        });
    }

    // ------------------------------------------------------------------ capture

    public OperationResult capture(UUID paymentId, String idempotencyKey) {
        Payment snapshot = requirePayment(paymentId);
        if (snapshot.getStatus() != PaymentStatus.AUTHORIZED) {
            throw new InvalidPaymentStateException(paymentId, snapshot.getStatus(), PaymentStatus.CAPTURED);
        }

        String fingerprint = RequestFingerprint.of("CAPTURE", paymentId.toString());
        GatewayResult result = gateway.capture(
                RequestFingerprint.operationReference(paymentId, "CAPTURE"),
                snapshot.getPaymentMethodToken(), snapshot.getAmount(), snapshot.getCurrency());

        if (result.getOutcome() == GatewayOutcome.UNKNOWN) {
            metrics.captureFailed();
            throw new GatewayUnavailableException(
                    "The payment provider did not confirm the capture; retrying with the same key is safe");
        }

        return tx.execute(status -> {
            Payment payment = lock(paymentId);
            BeginResult begin = idempotency.begin(idempotencyKey, OperationType.CAPTURE,
                    paymentId, fingerprint, false);
            if (begin.isReplay()) {
                return OperationResult.replay(begin.getReplay());
            }
            if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
                throw new InvalidPaymentStateException(paymentId, payment.getStatus(), PaymentStatus.CAPTURED);
            }

            if (result.getOutcome() == GatewayOutcome.APPROVED) {
                ledger.postCapture(payment);
                payment.capture(Instant.now(clock));
                String body = json(new PaymentResponse(payment));
                idempotency.complete(idempotencyKey, paymentId, 200, body);
                metrics.captureSucceeded();
                return OperationResult.fresh(200, body, paymentId);
            }

            payment.fail(result.getFailureCode(), Instant.now(clock));
            String body = errorWriter.json(HttpStatus.PAYMENT_REQUIRED, "CAPTURE_FAILED",
                    "The payment provider failed to capture the authorized amount");
            idempotency.complete(idempotencyKey, paymentId, 402, body);
            metrics.captureFailed();
            return OperationResult.fresh(402, body, paymentId);
        });
    }

    // ------------------------------------------------------------------ void

    public OperationResult voidAuthorization(UUID paymentId, String idempotencyKey) {
        Payment snapshot = requirePayment(paymentId);
        if (snapshot.getStatus() != PaymentStatus.AUTHORIZED) {
            throw new InvalidPaymentStateException(paymentId, snapshot.getStatus(), PaymentStatus.VOIDED);
        }

        String fingerprint = RequestFingerprint.of("VOID", paymentId.toString());
        GatewayResult result = gateway.voidAuthorization(
                RequestFingerprint.operationReference(paymentId, "VOID"));

        if (result.getOutcome() == GatewayOutcome.UNKNOWN) {
            metrics.voidFailed();
            throw new GatewayUnavailableException(
                    "The payment provider did not confirm the void; retrying with the same key is safe");
        }

        return tx.execute(status -> {
            Payment payment = lock(paymentId);
            BeginResult begin = idempotency.begin(idempotencyKey, OperationType.VOID,
                    paymentId, fingerprint, false);
            if (begin.isReplay()) {
                return OperationResult.replay(begin.getReplay());
            }
            if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
                throw new InvalidPaymentStateException(paymentId, payment.getStatus(), PaymentStatus.VOIDED);
            }
            payment.voidAuthorization(Instant.now(clock));
            String body = json(new PaymentResponse(payment));
            idempotency.complete(idempotencyKey, paymentId, 200, body);
            metrics.voidSucceeded();
            return OperationResult.fresh(200, body, paymentId);
        });
    }

    // ------------------------------------------------------------------ refund

    public OperationResult refund(UUID paymentId,
                                  BigDecimal requestedAmount,
                                  String reason,
                                  String idempotencyKey) {
        Payment snapshot = requirePayment(paymentId);
        requireRefundable(snapshot);

        BigDecimal amount = requestedAmount.setScale(2, java.math.RoundingMode.HALF_UP);
        if (amount.signum() <= 0) {
            throw new RefundExceedsCapturedException(paymentId, snapshot.refundableRemaining(), amount);
        }
        if (amount.compareTo(snapshot.refundableRemaining()) > 0) {
            throw new RefundExceedsCapturedException(paymentId, snapshot.refundableRemaining(), amount);
        }

        String fingerprint = RequestFingerprint.of("REFUND",
                paymentId.toString(), amount.toPlainString(), reason);
        String providerReference = RequestFingerprint.refundReference(idempotencyKey);

        Reservation reservation = tx.execute(status ->
                reserveRefund(paymentId, amount, reason, idempotencyKey, fingerprint, providerReference));
        if (reservation.replay != null) {
            return OperationResult.replay(reservation.replay);
        }

        GatewayResult result = gateway.refund(providerReference, reservation.amount, reservation.currency);
        if (result.getOutcome() == GatewayOutcome.UNKNOWN) {
            // The reservation and the PENDING refund are committed; the same
            // idempotency key resumes here and repeats the provider call with the
            // same reference, so no second refund can be created.
            throw new GatewayUnavailableException(
                    "The payment provider did not confirm the refund; retry with the same idempotency key");
        }

        return tx.execute(status ->
                finalizeRefund(paymentId, reservation.refundId, idempotencyKey, result));
    }

    private Reservation reserveRefund(UUID paymentId,
                                      BigDecimal amount,
                                      String reason,
                                      String idempotencyKey,
                                      String fingerprint,
                                      String providerReference) {
        // Same lock-before-key ordering as the other mutations: the key insert
        // carries a foreign key to this payment row.
        Payment payment = lock(paymentId);
        BeginResult begin = idempotency.begin(idempotencyKey, OperationType.REFUND,
                paymentId, fingerprint, true);
        if (begin.isReplay()) {
            return Reservation.replay(begin.getReplay());
        }

        if (begin.isResume()) {
            Refund existing = refunds.findByProviderReference(providerReference)
                    .orElseThrow(() -> new ConcurrentOperationException(
                            "Idempotency key '" + idempotencyKey + "' is in progress but no refund was reserved"));
            if (existing.getStatus() == RefundStatus.SUCCEEDED) {
                String body = json(new RefundResponse(existing));
                idempotency.complete(idempotencyKey, paymentId, 200, body);
                return Reservation.replay(new StoredResponse(200, body));
            }
            if (existing.getStatus() == RefundStatus.FAILED) {
                String body = errorWriter.json(HttpStatus.BAD_GATEWAY, "REFUND_FAILED",
                        "The payment provider failed to process the refund");
                idempotency.complete(idempotencyKey, paymentId, 502, body);
                return Reservation.replay(new StoredResponse(502, body));
            }
            return Reservation.pending(existing.getId(), existing.getAmount(), existing.getCurrency());
        }

        requireRefundable(payment);

        BigDecimal commissionReversed = ledger.commissionPosted(paymentId);
        BigDecimal refundedPosted = ledger.refundedPosted(paymentId);
        RefundSplit split = refundSplit.split(amount, commissionReversed, refundedPosted);

        payment.reserveRefund(amount);
        Refund refund = Refund.pending(UUID.randomUUID(), paymentId, amount, payment.getCurrency(),
                reason, providerReference, split.getDriverShare(), split.getCommissionShare(),
                Instant.now(clock));
        refunds.saveAndFlush(refund);
        return Reservation.pending(refund.getId(), refund.getAmount(), refund.getCurrency());
    }

    private OperationResult finalizeRefund(UUID paymentId,
                                           UUID refundId,
                                           String idempotencyKey,
                                           GatewayResult result) {
        Payment payment = lock(paymentId);
        Refund refund = refunds.findByIdForUpdate(refundId)
                .orElseThrow(() -> new IllegalStateException("Reserved refund " + refundId + " disappeared"));

        if (refund.getStatus() != RefundStatus.PENDING) {
            // A concurrent retry already finished this refund.
            if (refund.getStatus() == RefundStatus.SUCCEEDED) {
                String body = json(new RefundResponse(refund));
                idempotency.complete(idempotencyKey, paymentId, 200, body);
                return OperationResult.replay(new StoredResponse(200, body));
            }
            String body = errorWriter.json(HttpStatus.BAD_GATEWAY, "REFUND_FAILED",
                    "The payment provider failed to process the refund");
            idempotency.complete(idempotencyKey, paymentId, 502, body);
            return OperationResult.replay(new StoredResponse(502, body));
        }

        if (result.getOutcome() == GatewayOutcome.APPROVED) {
            LedgerJournal journal = ledger.postRefund(payment, refund,
                    new RefundSplit(refund.getDriverShare(), refund.getCommissionShare()));
            refund.succeed(journal.getId(), Instant.now(clock));
            payment.applyRefund(Instant.now(clock));
            String body = json(new RefundResponse(refund));
            idempotency.complete(idempotencyKey, paymentId, 200, body);
            return OperationResult.fresh(200, body, paymentId);
        }

        refund.fail(Instant.now(clock));
        payment.releaseRefund(refund.getAmount());
        String body = errorWriter.json(HttpStatus.BAD_GATEWAY, "REFUND_FAILED",
                "The payment provider failed to process the refund");
        idempotency.complete(idempotencyKey, paymentId, 502, body);
        return OperationResult.fresh(502, body, paymentId);
    }

    // ------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public PaymentResponse get(UUID paymentId) {
        return new PaymentResponse(requirePayment(paymentId));
    }

    @Transactional(readOnly = true)
    public LedgerResponse ledgerView(UUID paymentId) {
        Payment payment = requirePayment(paymentId);
        List<LedgerJournal> paymentJournals = ledger.journals(paymentId);
        List<LedgerEntry> entries = ledger.entriesFor(paymentJournals);
        Map<UUID, String> codes = ledger.accountCodes();

        LedgerResponse response = new LedgerResponse(payment.getId(), payment.getCurrency(),
                payment.getStatus().name(), new ArrayList<>(), BigDecimal.ZERO, BigDecimal.ZERO);
        BigDecimal totalDebit = BigDecimal.ZERO;
        BigDecimal totalCredit = BigDecimal.ZERO;

        for (LedgerJournal journal : paymentJournals) {
            LedgerResponse.Journal view = new LedgerResponse.Journal(journal.getId(),
                    journal.getOperation().name(), journal.getOperationReference(),
                    journal.getDescription(), journal.getTotalDebit(), journal.getTotalCredit(),
                    journal.getCreatedAt());
            for (LedgerEntry entry : entries) {
                if (!entry.getJournalId().equals(journal.getId())) {
                    continue;
                }
                view.add(new LedgerResponse.Entry(entry.getId(),
                        codes.getOrDefault(entry.getAccountId(), "UNKNOWN"),
                        entry.getEntryType().name(), entry.getAmount(), entry.getCurrency()));
                if (entry.getEntryType() == EntryType.DEBIT) {
                    totalDebit = totalDebit.add(entry.getAmount());
                } else {
                    totalCredit = totalCredit.add(entry.getAmount());
                }
            }
            response.getJournals().add(view);
        }
        return new LedgerResponse(payment.getId(), payment.getCurrency(), payment.getStatus().name(),
                response.getJournals(), totalDebit, totalCredit);
    }

    // ------------------------------------------------------------------ helpers

    private Payment lock(UUID paymentId) {
        return payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
    }

    private Payment requirePayment(UUID paymentId) {
        return payments.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));
    }

    private void requireRefundable(Payment payment) {
        PaymentStatus status = payment.getStatus();
        if (status != PaymentStatus.CAPTURED && status != PaymentStatus.PARTIALLY_REFUNDED) {
            throw new InvalidPaymentStateException(payment.getId(), status, PaymentStatus.PARTIALLY_REFUNDED);
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Response must be serialisable", e);
        }
    }

    private static final class Reservation {

        private final UUID refundId;
        private final BigDecimal amount;
        private final String currency;
        private final StoredResponse replay;

        private Reservation(UUID refundId, BigDecimal amount, String currency, StoredResponse replay) {
            this.refundId = refundId;
            this.amount = amount;
            this.currency = currency;
            this.replay = replay;
        }

        static Reservation pending(UUID refundId, BigDecimal amount, String currency) {
            return new Reservation(refundId, amount, currency, null);
        }

        static Reservation replay(StoredResponse response) {
            return new Reservation(null, null, null, response);
        }
    }
}
