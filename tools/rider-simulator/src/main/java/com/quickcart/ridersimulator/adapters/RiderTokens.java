package com.quickcart.ridersimulator.adapters;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.quickcart.ridersimulator.config.SimProperties;
import com.quickcart.ridersimulator.config.WireJson;
import com.quickcart.ridersimulator.sim.DispatchUnavailableException;
import com.quickcart.ridersimulator.sim.RiderFleet;

import tools.jackson.databind.JsonNode;

/**
 * One Keycloak access token per rider (password grant), cached until it is about to expire. A token the gateway
 * rejects is dropped ({@link #invalidate}) so the next call logs in again. Two threads may log the same rider in
 * at once; that only costs an extra token.
 */
@Component
class RiderTokens {

    private static final Logger log = LoggerFactory.getLogger(RiderTokens.class);

    private record Token(String value, Instant expiresAt) {
    }

    private final SimProperties.Auth auth;
    private final HttpClient http;
    private final Clock clock;
    private final java.time.Duration timeout;
    private final Map<UUID, Token> tokens = new ConcurrentHashMap<>();

    RiderTokens(SimProperties properties, Clock clock) {
        this.auth = properties.auth();
        this.clock = clock;
        this.timeout = properties.dispatchTimeout();
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build();
    }

    /** {@code Authorization} header value, or empty when auth is disabled. */
    Optional<String> authorization(UUID riderId) {
        if (!auth.enabled()) {
            return Optional.empty();
        }
        Token token = tokens.get(riderId);
        if (token == null || token.expiresAt().minus(auth.refreshBefore()).isBefore(clock.instant())) {
            token = login(riderId);
            tokens.put(riderId, token);
        }
        return Optional.of("Bearer " + token.value());
    }

    void invalidate(UUID riderId) {
        tokens.remove(riderId);
    }

    private Token login(UUID riderId) {
        String username = auth.usernamePrefix() + RiderFleet.riderNumber(riderId);
        String form = Map.of("grant_type", "password", "client_id", auth.clientId(), "client_secret", auth.clientSecret(),
                "username", username, "password", auth.password(), "scope", "openid").entrySet().stream()
                .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(URI.create(auth.tokenUrl())).timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new DispatchUnavailableException("login " + username + ": " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DispatchUnavailableException("login " + username + ": interrupted", e);
        }
        if (response.statusCode() != 200) {
            // Wrong secret/password is not transient, but the rider loop treats every failure as "retry next tick";
            // the log line says why.
            log.warn("Keycloak login for {} failed: {} {}", username, response.statusCode(), response.body());
            throw new DispatchUnavailableException("login " + username + ": HTTP " + response.statusCode(), null);
        }
        JsonNode body = WireJson.MAPPER.readTree(response.body());
        log.debug("Rider {} logged in as {}", riderId, username);
        return new Token(body.get("access_token").asString(),
                clock.instant().plusSeconds(body.get("expires_in").asLong()));
    }
}
