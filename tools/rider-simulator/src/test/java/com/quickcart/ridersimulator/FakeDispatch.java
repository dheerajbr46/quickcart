package com.quickcart.ridersimulator;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.quickcart.contracts.GeoPoint;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Just enough of dispatch-service's rider API, recording every state-changing call. */
final class FakeDispatch {

    final List<String> calls = new CopyOnWriteArrayList<>();
    private final Map<UUID, String> offers = new ConcurrentHashMap<>();
    private final HttpServer server;

    FakeDispatch() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/riders/", this::handle);
        server.createContext("/token", this::token);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    static final String CLIENT_SECRET = "test-secret";
    static final String PASSWORD = "test-password";
    final List<String> logins = new CopyOnWriteArrayList<>();
    private final Map<String, UUID> validTokens = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger tokenSeq = new java.util.concurrent.atomic.AtomicInteger();

    /** The gateway stops accepting every token issued so far to this rider (as after a key rotation). */
    void revokeTokensOf(UUID rider) {
        validTokens.values().removeIf(rider::equals);
    }

    /** Keycloak's token endpoint: password grant for riderN, checked like the real realm. */
    private void token(HttpExchange exchange) throws IOException {
        try (exchange) {
            Map<String, String> form = new java.util.HashMap<>();
            for (String pair : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
                String[] kv = pair.split("=", 2);
                form.put(kv[0], java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
            }
            String username = form.getOrDefault("username", "");
            if (!"password".equals(form.get("grant_type")) || !"quickcart-loadtest".equals(form.get("client_id"))
                    || !CLIENT_SECRET.equals(form.get("client_secret")) || !PASSWORD.equals(form.get("password"))
                    || !username.matches("rider[0-9]+")) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            UUID rider = com.quickcart.ridersimulator.sim.RiderFleet.riderId(Integer.parseInt(username.substring(5)));
            String token = "tok-" + username + "-" + tokenSeq.incrementAndGet();
            validTokens.put(token, rider);
            logins.add(username);
            byte[] body = ("{\"access_token\":\"" + token + "\",\"expires_in\":900,\"token_type\":\"Bearer\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void offer(UUID rider, UUID order, GeoPoint pickup, GeoPoint dropoff) {
        offers.put(rider, """
                {"orderId":"%s","pickup":{"lat":%s,"lng":%s},"dropoff":{"lat":%s,"lng":%s},"status":"OFFERED"}"""
                .formatted(order, pickup.lat(), pickup.lng(), dropoff.lat(), dropoff.lng()));
    }

    List<String> callsOf(UUID rider) {
        return calls.stream().filter(call -> call.contains(rider.toString())).toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String[] path = exchange.getRequestURI().getPath().split("/");   // "", riders, {id}, action, ...
            UUID rider = UUID.fromString(path[2]);
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            UUID tokenRider = authorization == null || !authorization.startsWith("Bearer ") ? null
                    : validTokens.get(authorization.substring(7));
            if (tokenRider == null) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if (!rider.equals(tokenRider)) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (exchange.getRequestMethod().equals("GET") && path[3].equals("offer")) {
                String offer = offers.get(rider);
                if (offer == null) {
                    exchange.sendResponseHeaders(204, -1);
                } else {
                    byte[] body = offer.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
                return;
            }
            switch (path[3]) {
                case "online", "offline" -> calls.add(path[3] + " " + rider);
                case "offers" -> {
                    offers.remove(rider);
                    calls.add(path[5] + " " + rider + " " + path[4]);
                }
                case "orders" -> calls.add(path[5] + " " + rider + " " + path[4]);
                default -> {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
            }
            exchange.sendResponseHeaders(204, -1);
        }
    }
}
