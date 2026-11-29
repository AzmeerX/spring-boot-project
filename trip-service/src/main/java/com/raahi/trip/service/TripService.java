package com.raahi.trip.service;

import com.raahi.trip.domain.FareCalculator;
import com.raahi.trip.domain.FareEstimate;
import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.domain.exception.InvalidTripRequestException;
import com.raahi.trip.domain.exception.TripNotFoundException;
import com.raahi.trip.repository.TripRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Application service for the trip lifecycle.
 *
 * <p>Owns the use cases, the transaction boundaries and the ordering of the
 * steps (validate -> price -> persist). Everything business-shaped lives in
 * {@link Trip} / {@link TripStatus} / {@link FareCalculator}; everything
 * HTTP-shaped lives in the controller. This class is the only place that knows
 * about both.</p>
 */
@Service
public class TripService {

    private final TripRepository tripRepository;
    private final FareCalculator fareCalculator;
    private final Clock clock;

    public TripService(TripRepository tripRepository, FareCalculator fareCalculator, Clock clock) {
        this.tripRepository = tripRepository;
        this.fareCalculator = fareCalculator;
        this.clock = clock;
    }

    /**
     * Requests a ride and prices it.
     *
     * @throws InvalidTripRequestException when pickup and dropoff are the same point
     */
    @Transactional
    public Trip createTrip(UUID riderId, GeoPoint pickup, GeoPoint dropoff) {
        Objects.requireNonNull(riderId, "riderId");
        Objects.requireNonNull(pickup, "pickup");
        Objects.requireNonNull(dropoff, "dropoff");

        if (pickup.isSameAs(dropoff)) {
            throw new InvalidTripRequestException("Pickup and dropoff locations must be different");
        }

        FareEstimate estimate = fareCalculator.estimate(pickup, dropoff);
        Trip trip = Trip.request(riderId, pickup, dropoff, estimate, Instant.now(clock));
        return tripRepository.save(trip);
    }

    /**
     * @throws TripNotFoundException when no trip has the given id
     */
    @Transactional(readOnly = true)
    public Trip getTrip(UUID tripId) {
        return tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
    }

    /**
     * Cancels a trip, enforcing the lifecycle rules.
     *
     * @param reason optional free-text reason
     * @throws TripNotFoundException    when no trip has the given id
     * @throws com.raahi.trip.domain.exception.InvalidTripStateException
     *                                  when the trip can no longer be cancelled
     */
    @Transactional
    public Trip cancelTrip(UUID tripId, String reason) {
        Trip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new TripNotFoundException(tripId));
        trip.cancel(reason, Instant.now(clock));
        // Managed entity: the state change is flushed on commit. save() is kept
        // explicit so the returned instance is unambiguously the persisted one.
        return tripRepository.save(trip);
    }
}
