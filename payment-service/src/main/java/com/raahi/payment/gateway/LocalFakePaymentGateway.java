package com.raahi.payment.gateway;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic in-process provider fake. No network, no real money.
 *
 * <p>Tokens drive the outcome, which is how the integration suite covers the
 * decline and timeout paths without a test-only API:</p>
 * <ul>
 *   <li>{@code tok_declined} — authorization declines (402, payment FAILED)</li>
 *   <li>{@code tok_timeout} — authorization times out (502, state unchanged)</li>
 *   <li>{@code tok_timeout_then_ok} — first authorize times out, the retry with
 *       the same provider reference is approved: the "provider processed it,
 *       our process died" case</li>
 *   <li>{@code tok_capture_fails} — authorization approves, capture fails</li>
 *   <li>anything else — approved</li>
 * </ul>
 *
 * <p>Result replay is keyed by provider reference, so a retried call returns the
 * original outcome and never creates a second provider transaction. This is the
 * same contract a real adapter must honour (Stripe idempotency keys, Adyen
 * merchant references, ...).</p>
 */
@Component
public class LocalFakePaymentGateway implements PaymentGateway {

    static final String TOKEN_DECLINED = "tok_declined";
    static final String TOKEN_TIMEOUT = "tok_timeout";
    static final String TOKEN_TIMEOUT_THEN_OK = "tok_timeout_then_ok";
    static final String TOKEN_CAPTURE_FAILS = "tok_capture_fails";

    private final Map<String, GatewayResult> results = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> attempts = new ConcurrentHashMap<>();

    @Override
    public GatewayResult authorize(String providerReference,
                                   String paymentMethodToken,
                                   BigDecimal amount,
                                   String currency) {
        GatewayResult replay = results.get(providerReference);
        if (replay != null && !(TOKEN_TIMEOUT_THEN_OK.equals(paymentMethodToken)
                && replay.getOutcome() == GatewayOutcome.UNKNOWN)) {
            return replay;
        }
        int attempt = attempts
                .computeIfAbsent(providerReference, key -> new AtomicInteger())
                .incrementAndGet();

        GatewayResult result;
        if (TOKEN_DECLINED.equals(paymentMethodToken)) {
            result = GatewayResult.declined(providerReference, "CARD_DECLINED");
        } else if (TOKEN_TIMEOUT.equals(paymentMethodToken)) {
            result = GatewayResult.unknown(providerReference);
        } else if (TOKEN_TIMEOUT_THEN_OK.equals(paymentMethodToken) && attempt == 1) {
            // The provider received the request but our call timed out. The
            // second call finds the recorded transaction and returns it.
            result = GatewayResult.unknown(providerReference);
        } else {
            result = GatewayResult.approved(providerReference, transactionId(providerReference));
        }
        results.put(providerReference, result);
        return result;
    }

    @Override
    public GatewayResult capture(String providerReference,
                                 String paymentMethodToken,
                                 BigDecimal amount,
                                 String currency) {
        GatewayResult replay = results.get(providerReference);
        if (replay != null) {
            return replay;
        }
        GatewayResult result = TOKEN_CAPTURE_FAILS.equals(paymentMethodToken)
                ? GatewayResult.failed(providerReference, "CAPTURE_FAILED")
                : GatewayResult.approved(providerReference, transactionId(providerReference));
        results.put(providerReference, result);
        return result;
    }

    @Override
    public GatewayResult voidAuthorization(String providerReference) {
        GatewayResult replay = results.get(providerReference);
        if (replay != null) {
            return replay;
        }
        GatewayResult result = GatewayResult.approved(providerReference, transactionId(providerReference));
        results.put(providerReference, result);
        return result;
    }

    @Override
    public GatewayResult refund(String providerReference, BigDecimal amount, String currency) {
        GatewayResult replay = results.get(providerReference);
        if (replay != null) {
            return replay;
        }
        GatewayResult result = GatewayResult.approved(providerReference, transactionId(providerReference));
        results.put(providerReference, result);
        return result;
    }

    private static String transactionId(String providerReference) {
        return "txn-" + providerReference;
    }
}
