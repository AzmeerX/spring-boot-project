package com.raahi.payment.api.dto;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.Pattern;
import javax.validation.constraints.Size;

/**
 * Only a tokenized identifier is accepted. A card number would fail the
 * pattern; nothing in this service has a field for a PAN or a CVV.
 */
public class AuthorizePaymentRequest {

    @NotBlank
    @Size(max = 64)
    @Pattern(regexp = "^[A-Za-z0-9_-]{4,64}$",
            message = "must be a provider-issued token, not card data")
    private String paymentMethodToken;

    public String getPaymentMethodToken() {
        return paymentMethodToken;
    }

    public void setPaymentMethodToken(String paymentMethodToken) {
        this.paymentMethodToken = paymentMethodToken;
    }
}
