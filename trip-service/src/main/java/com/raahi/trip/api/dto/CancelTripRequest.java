package com.raahi.trip.api.dto;

import javax.validation.constraints.Size;

/**
 * Optional body of {@code POST /api/v1/trips/{id}/cancel}.
 *
 * <p>The request body itself is optional; when supplied it may carry a reason,
 * which is stored for support and analytics. Length is validated here and again
 * in the domain so the column can never overflow.</p>
 */
public class CancelTripRequest {

    @Size(max = 255, message = "must be at most 255 characters")
    private String reason;

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }
}
