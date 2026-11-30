package com.raahi.payment.gateway;

import java.math.BigDecimal;

/**
 * The provider boundary.
 *
 * <p>Every method takes a deterministic {@code providerReference} derived from
 * the payment and the operation (and, for refunds, from the idempotency key).
 * A retry therefore reaches the provider as the *same* operation rather than as
 * a second charge, which is what makes "provider succeeded, application failed"
 * recoverable: retry the request, the provider replays its result, and the
 * ledger is written once.</p>
 *
 * <p>Implementations must never be called while holding a database row lock for
 * longer than necessary, and never make a real network call in this repository.</p>
 */
public interface PaymentGateway {

    GatewayResult authorize(String providerReference,
                            String paymentMethodToken,
                            BigDecimal amount,
                            String currency);

    GatewayResult capture(String providerReference,
                          String paymentMethodToken,
                          BigDecimal amount,
                          String currency);

    GatewayResult voidAuthorization(String providerReference);

    GatewayResult refund(String providerReference, BigDecimal amount, String currency);
}
