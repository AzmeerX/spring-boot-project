package com.raahi.payment.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class PaymentConfig {

    /** Time is always injected, never read from {@code Instant.now()} directly. */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
