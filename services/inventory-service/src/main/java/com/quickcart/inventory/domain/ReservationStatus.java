package com.quickcart.inventory.domain;

/**
 * HELD → CONFIRMED → COMMITTED is the happy path. HELD or CONFIRMED → RELEASED is the
 * compensation; HELD → EXPIRED happens when nobody confirms in time.
 */
public enum ReservationStatus {
    HELD, CONFIRMED, RELEASED, COMMITTED, EXPIRED;

    /** Stock is still claimed by the order. */
    public boolean holdsStock() {
        return this == HELD || this == CONFIRMED;
    }

    public boolean canConfirm() {
        return this == HELD;
    }

    public boolean canRelease() {
        return holdsStock();
    }

    public boolean canCommit() {
        return this == CONFIRMED;
    }
}
