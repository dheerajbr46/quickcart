package com.quickcart.payment.client;

/** Carries an {@link PspResponse.Unavailable} through Resilience4j, which counts and retries exceptions. */
public class PspUnavailableException extends RuntimeException {

    private final transient PspResponse.Unavailable response;

    PspUnavailableException(PspResponse.Unavailable response) {
        super(response.reason(), null, false, false);
        this.response = response;
    }

    PspResponse.Unavailable response() {
        return response;
    }
}
