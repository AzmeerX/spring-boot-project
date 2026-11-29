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
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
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
    private final IdempotencyGuard idempotencyGuard;
    private final Clock clock;

    public TripService(TripRepository tripRepository,
                       FareCalculator fareCalculator,
                       IdempotencyGuard idempotencyGuard,
                       Clock clock) {
        this.tripRepository = tripRepository;
        this.fareCalculator = fareCalculator;
        this.idempotencyGuard = idempotencyGuard;
        this.clock = clock;
    }

    /**
     * Requests a ride, optionally guarded by an idempotency key.
     *
     * <p>Everything happens in one transaction: the idempotency reservation, the
     * trip insert and the completion of the key. Either all three are committed
     * or none is, which is what makes a retry after a failure safe.</p>
     *
     * @param idempotencyKey client-supplied key; blank or {@code null} means
     *                       "not idempotent" (documented behaviour)
     * @throws InvalidTripRequestException      when pickup and dropoff are the same point
     * @throws com.raahi.trip.domain.exception.IdempotencyKeyConflictException
     *                                          when the key was used with a different payload
     */
    @Transactional
    public TripCreationResult createTrip(UUID riderId, GeoPoint pickup, GeoPoint dropoff, String idempotencyKey) {
        Objects.requireNonNull(riderId, "riderId");
        Objects.requireNonNull(pickup, "pickup");
        Objects.requireNonNull(dropoff, "dropoff");

        // Reject impossible requests before touching the idempotency table: a
        // semantic error must not consume a key (and must not make concurrent
        // invalid requests queue behind each other).
        if (pickup.isSameAs(dropoff)) {
            throw new InvalidTripRequestException("Pickup and dropoff locations must be different");
        }

        Instant now = Instant.now(clock);

        if (!StringUtils.hasText(idempotencyKey)) {
            return TripCreationResult.created(createTripEntity(riderId, pickup, dropoff, now));
        }

        String key = idempotencyKey.trim();
        String fingerprint = RequestFingerprint.of(riderId, pickup, dropoff);

        Optional<UUID> replayOf = idempotencyGuard.reserve(key, riderId, fingerprint, now);
        if (replayOf.isPresent()) {
            UUID tripId = replayOf.get();
            Trip existing = tripRepository.findById(tripId)
                    .orElseThrow(() -> new TripNotFoundException(tripId));
            return TripCreationResult.replayed(existing);
        }

        Trip trip = createTripEntity(riderId, pickup, dropoff, now);
        idempotencyGuard.complete(key, trip.getId());
        return TripCreationResult.created(trip);
    }

    /**
     * Convenience overload for callers that do not need idempotency.
     */
    @Transactional
    public Trip createTrip(UUID riderId, GeoPoint pickup, GeoPoint dropoff) {
        return createTrip(riderId, pickup, dropoff, null).getTrip();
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

    private Trip createTripEntity(UUID riderId, GeoPoint pickup, GeoPoint dropoff, Instant now) {
        FareEstimate estimate = fareCalculator.estimate(pickup, dropoff);
        return tripRepository.save(Trip.request(riderId, pickup, dropoff, estimate, now));
    }
}
