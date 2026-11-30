package com.raahi.dispatch.api;

import com.raahi.dispatch.api.dto.DriverResponse;
import com.raahi.dispatch.api.dto.NearbyDriverResponse;
import com.raahi.dispatch.api.dto.RegisterDriverRequest;
import com.raahi.dispatch.api.dto.UpdateAvailabilityRequest;
import com.raahi.dispatch.api.dto.UpdateLocationRequest;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import com.raahi.dispatch.service.DriverService;
import com.raahi.dispatch.service.NearbyDriverService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import javax.validation.Valid;
import javax.validation.constraints.DecimalMax;
import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Driver-facing HTTP API.
 *
 * <p>Transport only: validate, map to domain value objects, delegate, map back.
 * The state rules live in {@link Driver} and the availability transitions are
 * enforced again by conditional writes.</p>
 */
@RestController
@Validated
@RequestMapping(path = "/api/v1/drivers", produces = MediaType.APPLICATION_JSON_VALUE)
public class DriverController {

    private final DriverService driverService;
    private final NearbyDriverService nearbyDriverService;

    public DriverController(DriverService driverService, NearbyDriverService nearbyDriverService) {
        this.driverService = driverService;
        this.nearbyDriverService = nearbyDriverService;
    }

    /** Registers a driver. Returns 201 with a Location header. */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<DriverResponse> register(@Valid @RequestBody RegisterDriverRequest request) {
        if (!request.hasCompleteLocation()) {
            throw new InvalidRequestException(
                    "latitude and longitude must be supplied together (or both omitted)");
        }
        GeoPoint location = request.getLatitude() == null
                ? null
                : new GeoPoint(request.getLatitude(), request.getLongitude());

        Driver driver = driverService.register(
                request.getDriverId(),
                request.getName(),
                request.getVehicle().toDomain(),
                request.getStatus(),
                location);

        URI uri = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{driverId}")
                .buildAndExpand(driver.getDriverId())
                .toUri();
        return ResponseEntity.created(uri).body(DriverResponse.from(driver));
    }

    @GetMapping("/{driverId}")
    public DriverResponse get(@PathVariable("driverId") UUID driverId) {
        return DriverResponse.from(driverService.get(driverId));
    }

    /** Driver goes AVAILABLE or OFFLINE. Reserved/on-trip drivers get a 409. */
    @PutMapping(path = "/{driverId}/availability", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DriverResponse updateAvailability(@PathVariable("driverId") UUID driverId,
                                             @Valid @RequestBody UpdateAvailabilityRequest request) {
        return DriverResponse.from(driverService.setAvailability(driverId, request.getStatus()));
    }

    /** Records the driver's latest position. Never changes availability or assignment. */
    @PutMapping(path = "/{driverId}/location", consumes = MediaType.APPLICATION_JSON_VALUE)
    public DriverResponse updateLocation(@PathVariable("driverId") UUID driverId,
                                         @Valid @RequestBody UpdateLocationRequest request) {
        GeoPoint location = new GeoPoint(request.getLatitude(), request.getLongitude());
        return DriverResponse.from(
                driverService.updateLocation(driverId, location, request.getTimestamp()));
    }

    /**
     * AVAILABLE drivers inside the radius, nearest first (ties broken by driver
     * id). Never returns drivers outside the radius, by construction rather than
     * by trust in the index.
     */
    @GetMapping("/nearby")
    public List<NearbyDriverResponse> nearby(
            @RequestParam("latitude")
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") BigDecimal latitude,
            @RequestParam("longitude")
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") BigDecimal longitude,
            @RequestParam(name = "radiusKm", required = false) BigDecimal radiusKm) {

        GeoPoint center = new GeoPoint(latitude, longitude);
        List<NearbyDriverResponse> response = new ArrayList<>();
        nearbyDriverService.findNearby(center, radiusKm)
                .forEach(candidate -> response.add(NearbyDriverResponse.from(candidate)));
        return response;
    }
}
