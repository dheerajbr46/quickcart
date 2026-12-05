package com.quickcart.dispatch.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("quickcart.dispatch")
public record DispatchProperties(
        @DefaultValue("3000") double searchRadiusMetres,
        @DefaultValue("10") int maxCandidates,
        @DefaultValue("30s") Duration offerTtl,
        @DefaultValue("10m") Duration searchTimeout,
        @DefaultValue("60s") Duration locationTtl,
        /** Rider speed used for ETAs. */
        @DefaultValue("20") double riderSpeedKmh,
        /** How often the jobs run: search retry (spec: 5s) and offer expiry (spec: 2s). */
        @DefaultValue("5s") Duration retryInterval,
        @DefaultValue("2s") Duration expiryInterval,
        @DefaultValue("50") int jobBatchSize,
        /** The scheduled jobs; tests switch them off and run them by hand. */
        @DefaultValue("true") boolean jobsEnabled) {
}
