package com.raahi.payment.service;

import com.raahi.payment.config.PaymentProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Proportionally reverses commission on a refund, without ever leaving a
 * rounding residual behind.
 *
 * <p>The naive rule — "commission share = round(refund * rate)" — is wrong for
 * cumulative refunds: three refunds of 33.33 on a 100.00 capture round to 5.00,
 * 5.00 and 5.00 (15.00), while the original commission was 15.00, so it happens
 * to work; but 100.00 at 10% refunded as 33.33 + 33.33 + 33.34 gives 3.33 +
 * 3.33 + 3.33 = 9.99 against 10.00 charged. The missing cent has to go
 * somewhere.</p>
 *
 * <p>This class computes the commission against the <em>cumulative</em> refunded
 * amount and subtracts what has already been reversed:</p>
 * <pre>
 *   target   = round((refundedSoFar + refund) * rate, 2)
 *   share    = target - commissionAlreadyReversed
 *   driver   = refund - share
 * </pre>
 *
 * <p>On the final refund the target equals the commission originally posted, so
 * the driver's cumulative debit equals the original credit exactly and the
 * journal reverses the capture to the cent.</p>
 */
@Component
public class RefundSplitCalculator {

    private final PaymentProperties properties;

    public RefundSplitCalculator(PaymentProperties properties) {
        this.properties = properties;
    }

    /**
     * @param refundAmount         the refund being attempted, scale 2
     * @param commissionReversed   commission already reversed for this payment
     *                             (sum of debits to the revenue account)
     * @param refundedSoFar        refunds already posted (sum of credits to clearing)
     */
    public RefundSplit split(BigDecimal refundAmount,
                             BigDecimal commissionReversed,
                             BigDecimal refundedSoFar) {
        BigDecimal cumulative = refundedSoFar.add(refundAmount).setScale(2, RoundingMode.HALF_UP);
        BigDecimal targetCommission = cumulative.multiply(properties.getCommissionRate())
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal share = targetCommission.subtract(commissionReversed)
                .setScale(2, RoundingMode.HALF_UP);

        // Defensive clamps: never reverse more commission than the refund itself,
        // and never a negative amount (which would mean a refund increased revenue).
        if (share.signum() < 0) {
            share = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        if (share.compareTo(refundAmount) > 0) {
            share = refundAmount.setScale(2, RoundingMode.HALF_UP);
        }

        BigDecimal driverShare = refundAmount.subtract(share).setScale(2, RoundingMode.HALF_UP);
        return new RefundSplit(driverShare, share);
    }
}
