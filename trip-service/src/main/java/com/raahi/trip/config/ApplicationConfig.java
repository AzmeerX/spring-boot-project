package com.raahi.trip.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Wires typed configuration and the application clock.
 *
 * <p>{@link Clock} is injected instead of calling {@code Instant.now()} in the
 * domain/service code so time-dependent behaviour (cancellation timestamps,
 * lifecycle transitions) is deterministic under test.</p>
 */
@Configuration
@EnableConfigurationProperties({FareProperties.class, EtaProperties.class})
public class ApplicationConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
