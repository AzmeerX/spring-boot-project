package com.raahi.trip.api;

import com.raahi.trip.api.dto.CancelTripRequest;
import com.raahi.trip.api.dto.CreateTripRequest;
import com.raahi.trip.api.dto.TripResponse;
import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.service.TripService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import javax.validation.Valid;
import java.net.URI;
import java.util.UUID;

/**
 * HTTP boundary of the Trip Service.
 *
 * <p>Responsibilities deliberately limited to transport concerns: bind and
 * validate the request, translate it into domain value objects, delegate to
 * {@link TripService}, and translate the result back into a response. There is
 * no pricing, no state logic and no persistence here.</p>
 */
@RestController
@RequestMapping(path = "/api/v1/trips", produces = MediaType.APPLICATION_JSON_VALUE)
public class TripController {

    private final TripService tripService;

    public TripController(TripService tripService) {
        this.tripService = tripService;
    }

    /**
     * Requests a ride.
     *
     * @return 201 Created with a {@code Location} header pointing at the new trip
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TripResponse> createTrip(@Valid @RequestBody CreateTripRequest request) {
        GeoPoint pickup = new GeoPoint(request.getPickupLatitude(), request.getPickupLongitude());
        GeoPoint dropoff = new GeoPoint(request.getDropoffLatitude(), request.getDropoffLongitude());

        Trip trip = tripService.createTrip(request.getRiderId(), pickup, dropoff);

        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(trip.getId())
                .toUri();
        return ResponseEntity.created(location).body(TripResponse.from(trip));
    }

    /**
     * Fetches a trip by id.
     */
    @GetMapping("/{tripId}")
    public TripResponse getTrip(@PathVariable("tripId") UUID tripId) {
        return TripResponse.from(tripService.getTrip(tripId));
    }

    /**
     * Cancels a trip. The body is optional: {@code {"reason": "..."}} is stored
     * when present, otherwise the cancellation is recorded without one.
     *
     * <p>No {@code consumes} restriction here for exactly that reason — a client
     * cancelling without a reason sends no body and no content type.</p>
     */
    @PostMapping(path = "/{tripId}/cancel")
    public TripResponse cancelTrip(@PathVariable("tripId") UUID tripId,
                                   @Valid @RequestBody(required = false) CancelTripRequest request) {
        String reason = request == null ? null : request.getReason();
        return TripResponse.from(tripService.cancelTrip(tripId, reason));
    }
}
