package com.raahi.trip.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Pattern;
import java.math.BigDecimal;

/**
 * Fare configuration. Every rate is externalised so pricing can change without
 * a code change or a rebuild — the values below are dev defaults supplied by
 * {@code application.yml}, not constants compiled into the domain.
 */
@Validated
@ConstructorBinding
@ConfigurationProperties(prefix = "raahi.fare")
public class FareProperties {

    @NotNull
    @DecimalMin(value = "0.0", message = "must not be negative")
    private final BigDecimal baseFare;

    @NotNull
    @DecimalMin(value = "0.0", message = "must not be negative")
    private final BigDecimal perKilometer;

    @NotNull
    @DecimalMin(value = "0.0", message = "must not be negative")
    private final BigDecimal perMinute;

    @NotNull
    @DecimalMin(value = "0.0", message = "must not be negative")
    private final BigDecimal minimumFare;

    @NotBlank
    @Pattern(regexp = "[A-Z]{3}", message = "must be a 3-letter ISO 4217 code")
    private final String currency;

    public FareProperties(BigDecimal baseFare,
                          BigDecimal perKilometer,
                          BigDecimal perMinute,
                          BigDecimal minimumFare,
                          String currency) {
        this.baseFare = baseFare;
        this.perKilometer = perKilometer;
        this.perMinute = perMinute;
        this.minimumFare = minimumFare;
        this.currency = currency;
    }

    public BigDecimal getBaseFare() {
        return baseFare;
    }

    public BigDecimal getPerKilometer() {
        return perKilometer;
    }

    public BigDecimal getPerMinute() {
        return perMinute;
    }

    public BigDecimal getMinimumFare() {
        return minimumFare;
    }

    public String getCurrency() {
        return currency;
    }
}
