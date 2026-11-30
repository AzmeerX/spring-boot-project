package com.raahi.payment.service;

import com.raahi.payment.config.PaymentProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Splits a gross fare into the platform commission and the driver payable.
 *
 * <p>Rounding rule: the commission is rounded HALF_UP to 2 decimals and the
 * driver receives the remainder ({@code gross - commission}). That way the two
 * credits always add up to the gross to the cent, which is the property the
 * ledger depends on.</p>
 */
@Component
public class CommissionCalculator {

    private final PaymentProperties properties;

    public CommissionCalculator(PaymentProperties properties) {
        this.properties = properties;
    }

    public BigDecimal commissionFor(BigDecimal grossAmount) {
        return grossAmount.multiply(properties.getCommissionRate())
                .setScale(2, RoundingMode.HALF_UP);
    }

    public BigDecimal driverShareFor(BigDecimal grossAmount) {
        return grossAmount.subtract(commissionFor(grossAmount))
                .setScale(2, RoundingMode.HALF_UP);
    }

    public BigDecimal getRate() {
        return properties.getCommissionRate();
    }
}
