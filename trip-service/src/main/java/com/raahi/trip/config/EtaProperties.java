package com.raahi.trip.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * ETA configuration: the average door-to-door speed used to turn a
 * great-circle distance into an estimated travel time.
 */
@Validated
@ConstructorBinding
@ConfigurationProperties(prefix = "raahi.eta")
public class EtaProperties {

    public static final int DURATION_SCALE = 1;

    @NotNull
    @DecimalMin(value = "1.0", message = "must be at least 1 km/h")
    private final BigDecimal averageSpeedKmh;

    public EtaProperties(BigDecimal averageSpeedKmh) {
        this.averageSpeedKmh = averageSpeedKmh;
    }

    public BigDecimal getAverageSpeedKmh() {
        return averageSpeedKmh;
    }

    /**
     * @param distanceKm distance in kilometres
     * @return estimated travel time in minutes, rounded to one decimal
     */
    public BigDecimal toMinutes(BigDecimal distanceKm) {
        return distanceKm
                .divide(averageSpeedKmh, MathContext.DECIMAL64)
                .multiply(BigDecimal.valueOf(60))
                .setScale(DURATION_SCALE, RoundingMode.HALF_UP);
    }
}
