package com.quickcart.tracking.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param viewTtl                 lifetime of {@code track:{orderId}} after its last update
 * @param locationPushInterval    at most one location push per order per interval (across instances)
 * @param heartbeatInterval       SSE comment so proxies and clients see the stream is alive
 * @param streamTimeout           an SSE stream is closed after this; the client reconnects
 */
@ConfigurationProperties("quickcart.tracking")
public record TrackingProperties(
        @DefaultValue("2h") Duration viewTtl,
        @DefaultValue("1s") Duration locationPushInterval,
        @DefaultValue("15s") Duration heartbeatInterval,
        @DefaultValue("30m") Duration streamTimeout,
        @DefaultValue Page page) {

    /** What the demo page needs to log in and call the API (served as /config.json). */
    public record Page(
            @DefaultValue("http://localhost:8080/api") String apiBaseUrl,
            @DefaultValue("http://localhost:8180/realms/quickcart") String keycloakUrl,
            @DefaultValue("quickcart-web") String clientId) {
    }
}
