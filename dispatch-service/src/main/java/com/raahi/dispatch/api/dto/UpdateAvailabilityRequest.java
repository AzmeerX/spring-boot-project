package com.raahi.dispatch.api.dto;

import com.raahi.dispatch.domain.DriverStatus;

import javax.validation.constraints.NotNull;

/**
 * Body of {@code PUT /api/v1/drivers/{id}/availability}.
 *
 * <p>Only OFFLINE and AVAILABLE are accepted here; RESERVED and ON_TRIP are
 * produced by dispatch transitions and rejected by the service if sent.</p>
 */
public class UpdateAvailabilityRequest {

    @NotNull(message = "is required")
    private DriverStatus status;

    public DriverStatus getStatus() {
        return status;
    }

    public void setStatus(DriverStatus status) {
        this.status = status;
    }
}
