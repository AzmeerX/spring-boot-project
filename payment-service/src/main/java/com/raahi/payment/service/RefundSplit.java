package com.raahi.payment.service;

import java.math.BigDecimal;

/** How one refund is split between the driver payable and platform revenue. */
public final class RefundSplit {

    private final BigDecimal driverShare;
    private final BigDecimal commissionShare;

    public RefundSplit(BigDecimal driverShare, BigDecimal commissionShare) {
        this.driverShare = driverShare;
        this.commissionShare = commissionShare;
    }

    public BigDecimal getDriverShare() {
        return driverShare;
    }

    public BigDecimal getCommissionShare() {
        return commissionShare;
    }

    public BigDecimal getTotal() {
        return driverShare.add(commissionShare);
    }
}
