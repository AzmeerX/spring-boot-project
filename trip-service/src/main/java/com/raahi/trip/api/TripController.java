package com.raahi.trip.api;

import com.raahi.trip.api.dto.CancelTripRequest;
import com.raahi.trip.api.dto.CreateTripRequest;
import com.raahi.trip.api.dto.TripResponse;
import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.service.TripCreationResult;
import com.raahi.trip.service.TripService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import javax.validation.Valid;
import javax.validation.constraints.Size;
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
@Validated
@RequestMapping(path = "/api/v1/trips", produces = MediaType.APPLICATION_JSON_VALUE)
public class TripController {

    /** Response header marking a response replayed from an idempotency key. */
    public static final String REPLAYED_HEADER = "X-Idempotency-Replayed";

    private final TripService tripService;

    public TripController(TripService tripService) {
        this.tripService = tripService;
    }

    /**
     * Requests a ride.
     *
     * <p>Supplying {@code Idempotency-Key} makes the call safe to retry: the
     * first request with a given key creates the trip, every later request with
     * the same key (and the same payload) returns that same trip instead of
     * creating a second one — including requests that arrive concurrently.</p>
     *
     * @return 201 Created with a {@code Location} header pointing at the new trip;
     *         replayed responses carry {@code X-Idempotency-Replayed: true}
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TripResponse> createTrip(
            @Valid @RequestBody CreateTripRequest request,
            @RequestHeader(name = "Idempotency-Key", required = false)
            @Size(max = 255, message = "must be at most 255 characters") String idempotencyKey) {

        GeoPoint pickup = new GeoPoint(request.getPickupLatitude(), request.getPickupLongitude());
        GeoPoint dropoff = new GeoPoint(request.getDropoffLatitude(), request.getDropoffLongitude());

        TripCreationResult result = tripService.createTrip(request.getRiderId(), pickup, dropoff, idempotencyKey);
        Trip trip = result.getTrip();

        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{id}")
                .buildAndExpand(trip.getId())
                .toUri();

        ResponseEntity.BodyBuilder response = ResponseEntity.created(location);
        if (result.isReplayed()) {
            response.header(REPLAYED_HEADER, "true");
        }
        return response.body(TripResponse.from(trip));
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
