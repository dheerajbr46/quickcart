package com.quickcart.payment.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

@Validated
@ConfigurationProperties("quickcart.payment")
public record PaymentProperties(
        @NotNull URI pspBaseUrl,
        @DefaultValue("2s") Duration pspTimeout,
        /** From PSP_WEBHOOK_SECRET; empty when unset, which fails startup. */
        @NotBlank String webhookSecret,
        /** Platform commission in basis points of the items subtotal (1000 = 10%). Integer: no floating point near money. */
        @DefaultValue("1000") @Min(0) @Max(10_000) int commissionBps,
        @DefaultValue Resolver resolver) {

    /**
     * The job that settles payments whose outcome we don't know: AUTH_UNKNOWN at once; AUTH_PENDING,
     * CAPTURE_PENDING and VOID_PENDING once they have waited {@code staleAfter} for a webhook.
     */
    public record Resolver(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("10s") Duration interval,
            @DefaultValue("30s") Duration staleAfter,
            @DefaultValue("50") int batchSize) {
    }
}
