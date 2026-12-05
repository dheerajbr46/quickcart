package com.quickcart.payment.client;

/** What one PSP call came back with. Only {@link Unavailable} leaves the outcome unknown. */
public sealed interface PspResponse {

    /** 2xx: the PSP has it; the outcome arrives by webhook. */
    record Accepted(int httpStatus, String pspReference) implements PspResponse {
    }

    /** 4xx: the PSP refused the request; it was not processed. */
    record Rejected(int httpStatus, String code) implements PspResponse {
    }

    /** 5xx, timeout or connection failure: the PSP may or may not have processed it. */
    record Unavailable(Integer httpStatus, String reason) implements PspResponse {
    }
}
