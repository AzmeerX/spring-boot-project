package com.raahi.dispatch.domain.exception;

import com.raahi.dispatch.domain.AssignmentStatus;

import java.util.UUID;

/** The assignment cannot move to the requested status. Mapped to HTTP 409. */
public class InvalidAssignmentStateException extends RuntimeException {

    private final AssignmentStatus currentStatus;

    public InvalidAssignmentStateException(UUID tripId, AssignmentStatus currentStatus, String action) {
        super("Assignment for trip " + tripId + " is " + currentStatus + " and cannot be " + action
                + "; allowed next statuses are " + currentStatus.allowedNextStatuses());
        this.currentStatus = currentStatus;
    }

    public AssignmentStatus getCurrentStatus() {
        return currentStatus;
    }
}
