package com.quickcart.payment.client;

/** The PSP's view of an authorization, looked up by its idempotency key. */
public sealed interface PspLookup {

    /** status: PENDING | AUTHORIZED | DECLINED | CAPTURED | VOIDED */
    record Found(String status, String pspReference) implements PspLookup {
    }

    /** The PSP answered AUTHORIZATION_NOT_FOUND: it never received the authorization. */
    record NotFound() implements PspLookup {
    }

    /** No usable answer (network, 5xx, or a 404 that is not the PSP's "no such authorization"). */
    record Unavailable(String reason) implements PspLookup {
    }
}
