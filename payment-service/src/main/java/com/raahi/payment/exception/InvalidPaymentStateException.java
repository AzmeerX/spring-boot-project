package com.raahi.payment.exception;

import com.raahi.payment.domain.PaymentStatus;

import java.util.UUID;

/**
 * The requested operation is not legal in the payment's current state.
 * Always a 409: the request is well-formed, it just contradicts the lifecycle.
 */
public class InvalidPaymentStateException extends PaymentException {

    public InvalidPaymentStateException(UUID paymentId, PaymentStatus current, PaymentStatus target) {
        super("INVALID_PAYMENT_STATE", 409, target == null
                ? "Payment " + paymentId + " is " + current + " and does not allow this operation"
                : "Payment " + paymentId + " cannot move from " + current + " to " + target);
    }
}
