package com.raahi.payment.service;

import com.raahi.payment.config.PaymentProperties;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class CommissionCalculatorTest {

    private CommissionCalculator calculator(String rate) {
        PaymentProperties properties = new PaymentProperties();
        properties.setCommissionRate(new BigDecimal(rate));
        return new CommissionCalculator(properties);
    }

    @Test
    void splitsAThousandAtFifteenPercent() {
        CommissionCalculator calculator = calculator("0.15");
        assertThat(calculator.commissionFor(new BigDecimal("1000.00")))
                .isEqualByComparingTo("150.00");
        assertThat(calculator.driverShareFor(new BigDecimal("1000.00")))
                .isEqualByComparingTo("850.00");
    }

    @Test
    void roundsCommissionHalfUp() {
        CommissionCalculator calculator = calculator("0.15");
        // 33.33 * 0.15 = 4.9995 -> 5.00, driver gets the remainder
        assertThat(calculator.commissionFor(new BigDecimal("33.33"))).isEqualByComparingTo("5.00");
        assertThat(calculator.driverShareFor(new BigDecimal("33.33"))).isEqualByComparingTo("28.33");
    }

    @Test
    void tinyFareHasNoCommission() {
        CommissionCalculator calculator = calculator("0.15");
        assertThat(calculator.commissionFor(new BigDecimal("0.01"))).isEqualByComparingTo("0.00");
        assertThat(calculator.driverShareFor(new BigDecimal("0.01"))).isEqualByComparingTo("0.01");
    }

    @Test
    void zeroRateGivesDriverEverything() {
        CommissionCalculator calculator = calculator("0");
        assertThat(calculator.commissionFor(new BigDecimal("100.00"))).isEqualByComparingTo("0.00");
        assertThat(calculator.driverShareFor(new BigDecimal("100.00"))).isEqualByComparingTo("100.00");
    }
}
