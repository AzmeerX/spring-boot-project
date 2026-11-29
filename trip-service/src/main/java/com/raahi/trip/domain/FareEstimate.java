package com.raahi.trip.domain;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Immutable result of a fare estimation: the geometry the price was derived
 * from plus the priced amount. Carrying the inputs alongside the price makes
 * stored trips auditable — you can always re-derive the amount from the
 * distance, the duration and the configured rates.
 */
public final class FareEstimate {

    private final BigDecimal distanceKm;
    private final BigDecimal estimatedDurationMinutes;
    private final BigDecimal amount;
    private final String currency;

    public FareEstimate(BigDecimal distanceKm,
                        BigDecimal estimatedDurationMinutes,
                        BigDecimal amount,
                        String currency) {
        this.distanceKm = Objects.requireNonNull(distanceKm, "distanceKm");
        this.estimatedDurationMinutes = Objects.requireNonNull(estimatedDurationMinutes, "estimatedDurationMinutes");
        this.amount = Objects.requireNonNull(amount, "amount");
        this.currency = Objects.requireNonNull(currency, "currency");
    }

    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    public BigDecimal getEstimatedDurationMinutes() {
        return estimatedDurationMinutes;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof FareEstimate)) {
            return false;
        }
        FareEstimate that = (FareEstimate) o;
        return distanceKm.compareTo(that.distanceKm) == 0
                && estimatedDurationMinutes.compareTo(that.estimatedDurationMinutes) == 0
                && amount.compareTo(that.amount) == 0
                && currency.equals(that.currency);
    }

    @Override
    public int hashCode() {
        return Objects.hash(distanceKm, estimatedDurationMinutes, amount, currency);
    }

    @Override
    public String toString() {
        return "FareEstimate{distanceKm=" + distanceKm
                + ", estimatedDurationMinutes=" + estimatedDurationMinutes
                + ", amount=" + amount + ' ' + currency + '}';
    }
}
