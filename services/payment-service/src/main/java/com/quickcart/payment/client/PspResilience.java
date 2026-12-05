package com.quickcart.payment.client;

import java.util.function.Supplier;

import org.springframework.stereotype.Component;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;

/**
 * Retry (3 attempts, exponential backoff) wrapping a circuit breaker, around one PSP call. The supplier is one
 * attempt, so each attempt is recorded separately in payment_attempt. Only {@link PspResponse.Unavailable} is
 * retried: the PSP may or may not have processed the request, and the same Idempotency-Key makes a retry safe.
 * A 4xx is an answer and is returned at once. An open breaker returns Unavailable without calling the PSP.
 */
@Component
public class PspResilience {

    static final String NAME = "psp";

    private final CircuitBreaker circuitBreaker;
    private final Retry retry;

    PspResilience(CircuitBreakerRegistry circuitBreakers, RetryRegistry retries) {
        this.circuitBreaker = circuitBreakers.circuitBreaker(NAME);
        this.retry = retries.retry(NAME);
    }

    public PspResponse call(Supplier<PspResponse> attempt) {
        Supplier<PspResponse> guarded = () -> {
            PspResponse response = attempt.get();
            if (response instanceof PspResponse.Unavailable unavailable) {
                throw new PspUnavailableException(unavailable);
            }
            return response;
        };
        try {
            return Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(circuitBreaker, guarded)).get();
        } catch (PspUnavailableException e) {
            return e.response();
        } catch (CallNotPermittedException e) {
            return new PspResponse.Unavailable(null, "CIRCUIT_OPEN");
        }
    }
}
