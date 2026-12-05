package com.quickcart.mockpsp.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/** The webhook secret has no default: it comes from PSP_WEBHOOK_SECRET, and startup fails without it. */
@Validated
@ConfigurationProperties("quickcart.psp")
public record PspProperties(
        @NotNull URI webhookUrl,
        @NotBlank String webhookSecret,
        @DefaultValue("3") int webhookAttempts,
        @DefaultValue("500ms") Duration webhookRetryBackoff,
        @DefaultValue("3s") Duration timeoutSleep,
        @DefaultValue @Valid Chaos chaos) {

    /** Failure injection. All default to 0 here; demo profiles raise them (docs/services/tools.md). */
    public record Chaos(
            @DefaultValue("0") double declineRate,
            @DefaultValue("0") double errorRate,
            @DefaultValue("0") double timeoutRate,
            @DefaultValue("0") int latencyMinMs,
            @DefaultValue("0") int latencyMaxMs,
            @DefaultValue("0") double duplicateWebhookRate,
            @DefaultValue("200") int webhookDelayMs,
            @DefaultValue("0") double dropSettlementRate) {

        public Chaos {
            for (double rate : new double[] {declineRate, errorRate, timeoutRate, duplicateWebhookRate, dropSettlementRate}) {
                if (rate < 0 || rate > 1) {
                    throw new IllegalArgumentException("Rates must be between 0 and 1: " + rate);
                }
            }
            if (latencyMinMs < 0 || latencyMaxMs < latencyMinMs || webhookDelayMs < 0) {
                throw new IllegalArgumentException("Invalid latency or delay settings");
            }
        }
    }
}
