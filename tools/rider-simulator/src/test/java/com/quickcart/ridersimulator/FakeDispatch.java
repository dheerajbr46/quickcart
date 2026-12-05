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
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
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
            if (!rider.toString().equals(exchange.getRequestHeaders().getFirst("X-Rider-Id"))) {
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
