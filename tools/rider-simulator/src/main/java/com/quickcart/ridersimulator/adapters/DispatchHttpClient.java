package com.quickcart.ridersimulator.adapters;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.ridersimulator.config.SimProperties;
import com.quickcart.ridersimulator.config.WireJson;
import com.quickcart.ridersimulator.sim.DispatchApi;
import com.quickcart.ridersimulator.sim.DispatchUnavailableException;
import com.quickcart.ridersimulator.sim.Offer;

import tools.jackson.databind.JsonNode;

/** The rider app's calls, through the gateway with the rider's own bearer token (see {@link RiderTokens}). */
@Component
class DispatchHttpClient implements DispatchApi {

    private static final Logger log = LoggerFactory.getLogger(DispatchHttpClient.class);

    private final HttpClient http;
    private final String baseUrl;
    private final SimProperties properties;

    private final RiderTokens tokens;

    DispatchHttpClient(SimProperties properties, RiderTokens tokens) {
        this.properties = properties;
        this.tokens = tokens;
        this.baseUrl = properties.dispatchBaseUrl().replaceAll("/+$", "");
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(properties.dispatchTimeout()).build();
    }

    @Override
    public boolean online(UUID riderId) {
        return post(riderId, "/riders/" + riderId + "/online");
    }

    @Override
    public boolean offline(UUID riderId) {
        return post(riderId, "/riders/" + riderId + "/offline");
    }

    @Override
    public Optional<Offer> offer(UUID riderId) {
        HttpResponse<byte[]> response = send("GET", riderId, "/riders/" + riderId + "/offer");
        if (response.statusCode() != 200) {
            return Optional.empty();
        }
        JsonNode body = WireJson.MAPPER.readTree(response.body());
        return Optional.of(new Offer(UUID.fromString(body.get("orderId").asString()), point(body.get("pickup")),
                point(body.get("dropoff"))));
    }

    @Override
    public Optional<Offer> currentAssignment(UUID riderId) {
        HttpResponse<byte[]> response = send("GET", riderId, "/riders/" + riderId + "/assignment");
        if (response.statusCode() != 200) {
            return Optional.empty();
        }
        JsonNode body = WireJson.MAPPER.readTree(response.body());
        return Optional.of(new Offer(UUID.fromString(body.get("orderId").asString()), point(body.get("pickup")),
                point(body.get("dropoff")), "PICKED_UP".equals(body.get("status").asString())));
    }

    @Override
    public boolean accept(UUID riderId, UUID orderId) {
        return post(riderId, "/riders/" + riderId + "/offers/" + orderId + "/accept");
    }

    @Override
    public boolean decline(UUID riderId, UUID orderId) {
        return post(riderId, "/riders/" + riderId + "/offers/" + orderId + "/decline");
    }

    @Override
    public boolean pickup(UUID riderId, UUID orderId) {
        return post(riderId, "/riders/" + riderId + "/orders/" + orderId + "/pickup");
    }

    @Override
    public boolean deliver(UUID riderId, UUID orderId) {
        return post(riderId, "/riders/" + riderId + "/orders/" + orderId + "/deliver");
    }

    private boolean post(UUID riderId, String path) {
        HttpResponse<byte[]> response = send("POST", riderId, path);
        if (response.statusCode() >= 400) {
            log.info("POST {} rejected: {} {}", path, response.statusCode(), new String(response.body()));
            return false;
        }
        return true;
    }

    /** A 401 means the token expired or was revoked early: log in again and retry once. */
    private HttpResponse<byte[]> send(String method, UUID riderId, String path) {
        HttpResponse<byte[]> response = sendOnce(method, riderId, path);
        if (response.statusCode() == 401) {
            tokens.invalidate(riderId);
            response = sendOnce(method, riderId, path);
        }
        return response;
    }

    private HttpResponse<byte[]> sendOnce(String method, UUID riderId, String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(properties.dispatchTimeout())
                .method(method, HttpRequest.BodyPublishers.noBody());
        tokens.authorization(riderId).ifPresent(value -> builder.header("Authorization", value));
        HttpRequest request = builder.build();
        HttpResponse<byte[]> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new DispatchUnavailableException(method + " " + path + ": " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DispatchUnavailableException(method + " " + path + ": interrupted", e);
        }
        if (response.statusCode() >= 500) {
            throw new DispatchUnavailableException(method + " " + path + ": " + response.statusCode(), null);
        }
        return response;
    }

    private static GeoPoint point(JsonNode node) {
        return new GeoPoint(node.get("lat").asDouble(), node.get("lng").asDouble());
    }
}
