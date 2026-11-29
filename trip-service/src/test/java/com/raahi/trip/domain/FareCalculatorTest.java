package com.raahi.trip.domain;

import com.raahi.trip.config.EtaProperties;
import com.raahi.trip.config.FareProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class FareCalculatorTest {

    private static final GeoPoint DUBAI_MARINA = new GeoPoint(new BigDecimal("25.080000"), new BigDecimal("55.140000"));
    private static final GeoPoint DUBAI_AIRPORT = new GeoPoint(new BigDecimal("25.253174"), new BigDecimal("55.365673"));
    private static final GeoPoint NEXT_BLOCK = new GeoPoint(new BigDecimal("-33.8688"), new BigDecimal("151.2093"));
    private static final GeoPoint NEXT_BLOCK_DIAGONAL = new GeoPoint(new BigDecimal("-33.8700"), new BigDecimal("151.2100"));

    /** Same coefficients as the defaults in application.yml. */
    private static FareCalculator defaultCalculator() {
        return calculator("2.00", "0.75", "0.15", "3.50", "AED", "25");
    }

    private static FareCalculator calculator(String base,
                                             String perKm,
                                             String perMinute,
                                             String minimum,
                                             String currency,
                                             String speedKmh) {
        FareProperties fare = new FareProperties(
                new BigDecimal(base), new BigDecimal(perKm), new BigDecimal(perMinute),
                new BigDecimal(minimum), currency);
        return new FareCalculator(fare, new EtaProperties(new BigDecimal(speedKmh)));
    }

    @Test
    @DisplayName("prices base + per-km + per-minute on a realistic trip")
    void pricesBasePerKilometreAndPerMinute() {
        // 29.78 km at 25 km/h = 71.5 min
        // 2.00 + 0.75*29.78 + 0.15*71.5 = 2.00 + 22.335 + 10.725 = 35.06
        FareEstimate estimate = defaultCalculator().estimate(DUBAI_MARINA, DUBAI_AIRPORT);

        assertThat(estimate.getDistanceKm()).isEqualByComparingTo("29.78");
        assertThat(estimate.getEstimatedDurationMinutes()).isEqualByComparingTo("71.5");
        assertThat(estimate.getAmount()).isEqualByComparingTo("35.06");
        assertThat(estimate.getCurrency()).isEqualTo("AED");
    }

    @Test
    @DisplayName("applies the minimum fare to very short trips")
    void appliesMinimumFare() {
        // 0.15 km at 25 km/h = 0.4 min -> raw amount 2.00 + 0.1125 + 0.06 = 2.17
        // which is below the 3.50 minimum.
        FareEstimate estimate = defaultCalculator().estimate(NEXT_BLOCK, NEXT_BLOCK_DIAGONAL);

        assertThat(estimate.getDistanceKm()).isEqualByComparingTo("0.15");
        assertThat(estimate.getAmount()).isEqualByComparingTo("3.50");
    }

    @Test
    @DisplayName("rounds half-up at the cent, not half-even")
    void roundsHalfUpAtTheCent() {
        // 2.00 + 1.00*29.78 + 0.15*71.5 = 42.5050
        // HALF_UP -> 42.51, HALF_EVEN would give 42.50.
        FareCalculator calculator = calculator("2.00", "1.00", "0.15", "0.00", "AED", "25");

        FareEstimate estimate = calculator.estimate(DUBAI_MARINA, DUBAI_AIRPORT);

        assertThat(estimate.getAmount()).isEqualByComparingTo("42.51");
    }

    @Test
    @DisplayName("honours configured rates and currency instead of hardcoded values")
    void honoursConfiguredRatesAndCurrency() {
        // 16.75 km, 40.2 min, 5.00 + 2.00*16.75 + 0.50*40.2 = 58.60
        FareCalculator calculator = calculator("5.00", "2.00", "0.50", "0.00", "PKR", "25");
        GeoPoint clifton = new GeoPoint(new BigDecimal("24.813800"), new BigDecimal("67.030000"));
        GeoPoint airport = new GeoPoint(new BigDecimal("24.906500"), new BigDecimal("67.160800"));

        FareEstimate estimate = calculator.estimate(clifton, airport);

        assertThat(estimate.getDistanceKm()).isEqualByComparingTo("16.75");
        assertThat(estimate.getEstimatedDurationMinutes()).isEqualByComparingTo("40.2");
        assertThat(estimate.getAmount()).isEqualByComparingTo("58.60");
        assertThat(estimate.getCurrency()).isEqualTo("PKR");
    }

    @Test
    @DisplayName("always returns a monetary amount with exactly two decimal places")
    void amountIsAlwaysScaledToTwoDecimals() {
        FareEstimate estimate = defaultCalculator().estimate(DUBAI_MARINA, DUBAI_AIRPORT);

        assertThat(estimate.getAmount().scale()).isEqualTo(FareCalculator.AMOUNT_SCALE);
    }

    @Test
    @DisplayName("a same-point trip is priced at the minimum fare, not rejected here")
    void samePointIsPricedAtMinimum() {
        // Semantic rejection is the service's job; the calculator stays total.
        FareEstimate estimate = defaultCalculator().estimate(DUBAI_MARINA, DUBAI_MARINA);

        assertThat(estimate.getDistanceKm()).isEqualByComparingTo("0.00");
        assertThat(estimate.getEstimatedDurationMinutes()).isEqualByComparingTo("0.0");
        assertThat(estimate.getAmount()).isEqualByComparingTo("3.50");
    }
}
