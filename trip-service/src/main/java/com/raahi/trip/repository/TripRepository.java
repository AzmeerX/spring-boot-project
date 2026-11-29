package com.raahi.trip.repository;

import com.raahi.trip.domain.Trip;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/**
 * Persistence port for trips. Deliberately narrow: no query logic leaks into
 * the service, and no business rules leak in here.
 */
@Repository
public interface TripRepository extends JpaRepository<Trip, UUID> {

    List<Trip> findByRiderIdOrderByRequestedAtDesc(UUID riderId);
}
