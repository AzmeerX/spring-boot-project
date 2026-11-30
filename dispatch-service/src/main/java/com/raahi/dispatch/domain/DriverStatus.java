package com.raahi.dispatch.domain;

/**
 * Lifecycle of a driver.
 *
 * <pre>
 *   OFFLINE --goAvailable--> AVAILABLE --reserve--> RESERVED --accept--> ON_TRIP
 *      ^                        |                     |                     |
 *      +------goOffline---------+                     |                     |
 *                               |                     |                     |
 *                               +----release----------+------complete-------+
 * </pre>
 *
 * <p>AVAILABLE and OFFLINE are driver-controlled (the {@code /availability}
 * endpoint). RESERVED and ON_TRIP are system-controlled: they are only reached
 * through a dispatch transaction, never by asking the API to set them.</p>
 */
public enum DriverStatus {

    OFFLINE,
    AVAILABLE,
    RESERVED,
    ON_TRIP;

    /** Only a free driver can take itself off the road. */
    public boolean canGoOffline() {
        return this == OFFLINE || this == AVAILABLE;
    }

    /** A driver can only be advertised to riders when it is free. */
    public boolean isSearchable() {
        return this == AVAILABLE;
    }

    public boolean isEngaged() {
        return this == RESERVED || this == ON_TRIP;
    }
}
