package com.raahi.payment.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

@Component
@ConfigurationProperties(prefix = "raahi.payments")
public class PaymentProperties {

    /**
     * Platform commission as a fraction of the gross fare (0.15 = 15%).
     * Validated at startup: a rate of 1 or more would leave the driver with
     * nothing, and a negative rate would create money out of a refund.
     */
    private BigDecimal commissionRate = new BigDecimal("0.15");

    /** Gateway selection; only {@code local-fake} ships in this repository. */
    private String gateway = "local-fake";

    public BigDecimal getCommissionRate() {
        return commissionRate;
    }

    public void setCommissionRate(BigDecimal commissionRate) {
        if (commissionRate == null
                || commissionRate.signum() < 0
                || commissionRate.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException(
                    "raahi.payments.commission-rate must be in [0, 1); got " + commissionRate);
        }
        this.commissionRate = commissionRate;
    }

    public String getGateway() {
        return gateway;
    }

    public void setGateway(String gateway) {
        this.gateway = gateway;
    }
}
