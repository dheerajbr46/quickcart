package com.quickcart.mockpsp.domain;

import java.time.Instant;
import java.util.Objects;

/** One authorization and what happened to it since. Transitions are synchronized on the instance. */
public final class PspAuthorization {

    private final String pspReference;
    private final String idempotencyKey;
    private final long amountMinor;
    private final String currency;
    private final String token;
    private final boolean willDecline;
    private PspStatus status = PspStatus.PENDING;
    private Instant capturedAt;

    public PspAuthorization(String pspReference, String idempotencyKey, long amountMinor, String currency, String token,
            boolean willDecline) {
        this.pspReference = pspReference;
        this.idempotencyKey = idempotencyKey;
        this.amountMinor = amountMinor;
        this.currency = currency;
        this.token = token;
        this.willDecline = willDecline;
    }

    /** Same key must mean same request; a different body under the same key is a client bug. */
    public boolean sameRequest(long amountMinor, String currency, String token) {
        return this.amountMinor == amountMinor && this.currency.equals(currency) && Objects.equals(this.token, token);
    }

    /** Resolves a pending authorization. Returns false if it was voided first (nothing to announce). */
    public synchronized boolean resolve() {
        if (status != PspStatus.PENDING) {
            return false;
        }
        status = willDecline ? PspStatus.DECLINED : PspStatus.AUTHORIZED;
        return true;
    }

    /** Returns true if this call captured it, false if it was already captured; throws if it cannot be. */
    public synchronized boolean capture(Instant at) {
        if (status == PspStatus.CAPTURED) {
            return false;
        }
        if (status != PspStatus.AUTHORIZED) {
            throw new IllegalPspStateException("Cannot capture an authorization in " + status);
        }
        status = PspStatus.CAPTURED;
        capturedAt = at;
        return true;
    }

    /** A void may overtake the authorization outcome: a PENDING authorization is voided directly. */
    public synchronized boolean voidIt() {
        if (status == PspStatus.VOIDED) {
            return false;
        }
        if (status != PspStatus.PENDING && status != PspStatus.AUTHORIZED) {
            throw new IllegalPspStateException("Cannot void an authorization in " + status);
        }
        status = PspStatus.VOIDED;
        return true;
    }

    public String pspReference() { return pspReference; }
    public String idempotencyKey() { return idempotencyKey; }
    public long amountMinor() { return amountMinor; }
    public String currency() { return currency; }
    public synchronized PspStatus status() { return status; }
    public synchronized Instant capturedAt() { return capturedAt; }
}
