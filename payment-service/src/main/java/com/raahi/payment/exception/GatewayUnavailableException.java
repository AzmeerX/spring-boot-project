package com.raahi.payment.exception;

/**
 * The provider did not return a definite outcome (timeout / unknown). The
 * payment state is unchanged, and the same provider reference may be retried:
 * the provider is the idempotency boundary for its own operations.
 */
public class GatewayUnavailableException extends PaymentException {

    public GatewayUnavailableException(String message) {
        super("PAYMENT_GATEWAY_UNAVAILABLE", 502, message);
    }
}
