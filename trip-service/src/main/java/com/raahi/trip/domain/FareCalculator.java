package com.raahi.trip.domain;

import com.raahi.trip.config.EtaProperties;
import com.raahi.trip.config.FareProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Prices a ride from its geometry.
 *
 * <p>Pricing model (all coefficients configurable):
 * <pre>
 *   distance  = haversine(pickup, dropoff)            km, 2 dp
 *   duration  = distance / averageSpeed * 60          minutes, 1 dp
 *   amount    = max(minimumFare, baseFare + perKm*distance + perMinute*duration)
 * </pre>
 * Monetary values are {@link BigDecimal} end to end and rounded only once, at
 * the end, with HALF_UP — never accumulated in {@code double}.</p>
 */
@Component
public class FareCalculator {

    public static final int AMOUNT_SCALE = 2;

    private final FareProperties fare;
    private final EtaProperties eta;

    public FareCalculator(FareProperties fare, EtaProperties eta) {
        this.fare = fare;
        this.eta = eta;
    }

    public FareEstimate estimate(GeoPoint pickup, GeoPoint dropoff) {
        BigDecimal distanceKm = Haversine.distanceKm(pickup, dropoff);
        BigDecimal durationMinutes = eta.toMinutes(distanceKm);

        BigDecimal amount = fare.getBaseFare()
                .add(fare.getPerKilometer().multiply(distanceKm))
                .add(fare.getPerMinute().multiply(durationMinutes));

        if (amount.compareTo(fare.getMinimumFare()) < 0) {
            amount = fare.getMinimumFare();
        }

        return new FareEstimate(
                distanceKm,
                durationMinutes,
                amount.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP),
                fare.getCurrency());
    }
}
