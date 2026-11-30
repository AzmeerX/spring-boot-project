package com.raahi.dispatch.api;

import com.raahi.dispatch.api.dto.AssignmentRequest;
import com.raahi.dispatch.api.dto.AssignmentResponse;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.service.DispatchResult;
import com.raahi.dispatch.service.DispatchService;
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
 * Internal dispatch API, called by the Trip Service (or by an operator script).
 *
 * <p>Marked {@code /internal} because it is not a rider-facing contract: it
 * trusts its caller and has no authentication yet. Milestone 4 puts both behind
 * service-to-service auth.</p>
 */
@RestController
@RequestMapping(path = "/internal/v1/dispatch/assignments", produces = MediaType.APPLICATION_JSON_VALUE)
public class DispatchController {

    /** Marks a response that replayed an existing assignment instead of creating one. */
    public static final String REPLAYED_HEADER = "X-Assignment-Replayed";

    private final DispatchService dispatchService;

    public DispatchController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    /**
     * Assigns a driver to a trip.
     *
     * @return 201 with a Location header for a new assignment; 200 with
     *         {@code X-Assignment-Replayed: true} when the same trip is requested
     *         again with the same details
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AssignmentResponse> assign(@Valid @RequestBody AssignmentRequest request) {
        GeoPoint pickup = new GeoPoint(request.getPickupLatitude(), request.getPickupLongitude());

        DispatchResult result = dispatchService.assign(request.getTripId(), pickup, request.getRadiusKm());

        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{tripId}")
                .buildAndExpand(result.getAssignment().getTripId())
                .toUri();

        if (result.isReplayed()) {
            return ResponseEntity.ok()
                    .header(REPLAYED_HEADER, "true")
                    .body(AssignmentResponse.from(result));
        }
        return ResponseEntity.created(location).body(AssignmentResponse.from(result));
    }

    @GetMapping("/{tripId}")
    public AssignmentResponse get(@PathVariable("tripId") UUID tripId) {
        return AssignmentResponse.from(dispatchService.get(tripId));
    }

    @PostMapping("/{tripId}/accept")
    public AssignmentResponse accept(@PathVariable("tripId") UUID tripId) {
        return AssignmentResponse.from(dispatchService.accept(tripId));
    }

    @PostMapping("/{tripId}/cancel")
    public AssignmentResponse cancel(@PathVariable("tripId") UUID tripId) {
        return AssignmentResponse.from(dispatchService.cancel(tripId));
    }

    @PostMapping("/{tripId}/complete")
    public AssignmentResponse complete(@PathVariable("tripId") UUID tripId) {
        return AssignmentResponse.from(dispatchService.complete(tripId));
    }
}
