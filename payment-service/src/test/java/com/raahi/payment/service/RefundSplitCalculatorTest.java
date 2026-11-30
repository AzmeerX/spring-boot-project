package com.raahi.payment.service;

import com.raahi.payment.config.PaymentProperties;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class RefundSplitCalculatorTest {

    private RefundSplitCalculator calculator(String rate) {
        PaymentProperties properties = new PaymentProperties();
        properties.setCommissionRate(new BigDecimal(rate));
        return new RefundSplitCalculator(properties);
    }

    private static BigDecimal bd(String value) {
        return new BigDecimal(value);
    }

    @Test
    void firstPartialRefundSplitsProportionally() {
        RefundSplit split = calculator("0.15").split(bd("33.33"), bd("0.00"), bd("0.00"));
        assertThat(split.getCommissionShare()).isEqualByComparingTo("5.00");
        assertThat(split.getDriverShare()).isEqualByComparingTo("28.33");
        assertThat(split.getTotal()).isEqualByComparingTo("33.33");
    }

    @Test
    void thirdRefundInA15PercentSequenceLeavesNoResidual() {
        RefundSplitCalculator calculator = calculator("0.15");
        BigDecimal commissionReversed = bd("0.00");
        BigDecimal refunded = bd("0.00");
        BigDecimal driverTotal = bd("0.00");

        for (String amount : new String[]{"33.33", "33.33", "33.34"}) {
            RefundSplit split = calculator.split(bd(amount), commissionReversed, refunded);
            commissionReversed = commissionReversed.add(split.getCommissionShare());
            refunded = refunded.add(bd(amount));
            driverTotal = driverTotal.add(split.getDriverShare());
        }

        assertThat(refunded).isEqualByComparingTo("100.00");
        assertThat(commissionReversed).isEqualByComparingTo("15.00");
        assertThat(driverTotal).isEqualByComparingTo("85.00");
    }

    @Test
    void tenPercentSequenceAlsoReversesExactly() {
        RefundSplitCalculator calculator = calculator("0.10");
        BigDecimal commissionReversed = bd("0.00");
        BigDecimal refunded = bd("0.00");
        BigDecimal driverTotal = bd("0.00");

        for (String amount : new String[]{"33.33", "33.33", "33.34"}) {
            RefundSplit split = calculator.split(bd(amount), commissionReversed, refunded);
            commissionReversed = commissionReversed.add(split.getCommissionShare());
            refunded = refunded.add(bd(amount));
            driverTotal = driverTotal.add(split.getDriverShare());
        }

        assertThat(commissionReversed).isEqualByComparingTo("10.00");
        assertThat(driverTotal).isEqualByComparingTo("90.00");
    }

    @Test
    void commissionShareNeverExceedsTheRefund() {
        // Degenerate input: commission accounting already ahead of the target.
        RefundSplit split = calculator("0.15").split(bd("1.00"), bd("15.00"), bd("0.00"));
        assertThat(split.getCommissionShare()).isEqualByComparingTo("0.00");
        assertThat(split.getDriverShare()).isEqualByComparingTo("1.00");
    }
}
