package com.raahi.payment.exception;

import java.util.UUID;

public class DuplicatePaymentForTripException extends PaymentException {

    public DuplicatePaymentForTripException(UUID tripId) {
        super("DUPLICATE_PAYMENT_FOR_TRIP", 409,
                "Trip " + tripId + " already has a payment");
    }
}
