package com.quickcart.payment.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Payment lifecycle (docs/services/payment-service.md). Authorize at confirmation, capture at
 * pickup, void as compensation before pickup (ADR-0006).
 */
public enum PaymentStatus {
    AUTH_PENDING, AUTH_UNKNOWN, AUTHORIZED, AUTH_FAILED, CAPTURE_PENDING, CAPTURED, VOID_PENDING, VOIDED;

    /** The authorization outcome is not known yet. */
    public static final Set<PaymentStatus> AWAITING_AUTHORIZATION = EnumSet.of(AUTH_PENDING, AUTH_UNKNOWN);
    /** States a void may start from: money is, or may be, on hold at the PSP. */
    public static final Set<PaymentStatus> VOIDABLE = EnumSet.of(AUTH_PENDING, AUTH_UNKNOWN, AUTHORIZED);

    public boolean isTerminal() {
        return this == AUTH_FAILED || this == CAPTURED || this == VOIDED;
    }

    /** Every transition the service performs; anything else is a bug (checked by a unit test). */
    public boolean canMoveTo(PaymentStatus next) {
        return switch (this) {
            case AUTH_PENDING -> next == AUTH_UNKNOWN || next == AUTHORIZED || next == AUTH_FAILED || next == VOID_PENDING;
            case AUTH_UNKNOWN -> next == AUTHORIZED || next == AUTH_FAILED || next == VOID_PENDING;
            case AUTHORIZED -> next == CAPTURE_PENDING || next == VOID_PENDING;
            case CAPTURE_PENDING -> next == CAPTURED;
            case VOID_PENDING -> next == VOIDED;
            case AUTH_FAILED, CAPTURED, VOIDED -> false;
        };
    }
}
