package com.raahi.trip;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Entry point of the Raahi Trip Service.
 *
 * <p>Milestone 1 scope: ride creation, trip retrieval, trip cancellation and the
 * infrastructure (PostgreSQL, DynamoDB Local, ElasticMQ) the Dispatch and Payment
 * services will plug into later.</p>
 */
@SpringBootApplication
public class TripServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(TripServiceApplication.class, args);
    }
}
