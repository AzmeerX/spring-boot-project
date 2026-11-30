package com.raahi.payment.exception;

import java.util.UUID;

public class PaymentNotFoundException extends PaymentException {

    public PaymentNotFoundException(UUID paymentId) {
        super("PAYMENT_NOT_FOUND", 404, "Payment " + paymentId + " was not found");
    }
}
