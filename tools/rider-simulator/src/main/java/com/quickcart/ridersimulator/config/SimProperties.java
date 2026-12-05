package com.quickcart.ridersimulator.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import com.quickcart.contracts.GeoPoint;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;

/**
 * Rider N (1-based) is dispatch's seeded rider {@code 01954a5e-1000-7000-8000-0000000000NN}; its home
 * store is {@code stores[(N - 1) % stores.size()]}, the same mapping as the dispatch seed.
 */
@Validated
@ConfigurationProperties("quickcart.sim")
public record SimProperties(
        @DefaultValue("20") @Min(0) @Max(SimProperties.MAX_RIDERS) int riders,
        @DefaultValue("http://localhost:8084") @NotBlank String dispatchBaseUrl,
        @DefaultValue("2s") Duration dispatchTimeout,
        @DefaultValue("2s") Duration pingInterval,
        @DefaultValue("2s") Duration pollInterval,
        @DefaultValue("0.9") @DecimalMin("0") @DecimalMax("1") double acceptRate,
        @DefaultValue("1s") Duration decisionDelayMin,
        @DefaultValue("5s") Duration decisionDelayMax,
        @DefaultValue("20") @Positive double speedKmh,
        /** Simulated time runs this many times faster than real time for movement. */
        @DefaultValue("10") @Positive double speedMultiplier,
        /** Idle riders wander within this distance of their home store. */
        @DefaultValue("1000") @Positive double idleRadiusMetres,
        @NotEmpty List<GeoPoint> stores) {

    /** Dispatch seeds 30 riders. */
    public static final int MAX_RIDERS = 30;
}
