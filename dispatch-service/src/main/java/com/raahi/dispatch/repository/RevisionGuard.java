package com.raahi.dispatch.repository;

import java.util.HashMap;
import java.util.Map;

/**
 * The one definition of the driver revision guard.
 *
 * <p>Every write that touches a driver item carries this condition and stores
 * {@code expectedRevision + 1}: the four single-item writes (availability,
 * location, and both legs of a reservation's transaction) and the driver leg of
 * the three lifecycle transitions (accept, cancel, complete). Keeping the
 * expression in one place is deliberate: a mutation path that forgot it would
 * be able to overwrite a newer position — or write a stale
 * {@code availabilityKey} over a fresh one — which is exactly the defect this
 * mechanism exists to prevent.</p>
 *
 * <p>A failed condition is not an error at the storage layer: the caller re-reads
 * the item and re-plans a bounded number of times. {@code DispatchService}
 * distinguishes the two failure modes the transaction reports — a driver
 * revision conflict (re-read and retry) and an assignment state conflict
 * (answer 409, because retrying cannot help).</p>
 *
 * <p>Revision 0 is the initialisation path for items written before revisions
 * existed. {@code attribute_not_exists} accepts them once, and the write itself
 * stores revision 1, so two writers that both read "missing" cannot both land:
 * the second one's condition no longer holds.</p>
 */
final class RevisionGuard {

    /** Attribute-name placeholder for the revision attribute. */
    static final String PLACEHOLDER = "#revision";

    private RevisionGuard() {
    }

    /** Condition that requires the caller to have read the current revision. */
    static String condition(long expectedRevision) {
        if (expectedRevision == 0) {
            return "(attribute_not_exists(" + PLACEHOLDER + ") OR "
                    + PLACEHOLDER + " = :expectedRevision)";
        }
        return PLACEHOLDER + " = :expectedRevision";
    }

    /**
     * Expression attribute names for a write that uses the guard.
     *
     * @param extraPlaceholder another placeholder the expression needs, or null
     * @param extraAttribute   the attribute it stands for
     */
    static Map<String, String> names(String extraPlaceholder, String extraAttribute) {
        Map<String, String> names = new HashMap<>();
        names.put(PLACEHOLDER, DriverItemMapper.REVISION);
        if (extraPlaceholder != null) {
            names.put(extraPlaceholder, extraAttribute);
        }
        return names;
    }
}
