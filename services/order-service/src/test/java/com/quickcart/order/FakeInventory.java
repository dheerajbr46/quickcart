package com.quickcart.order;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A real HTTP server standing in for inventory-service, so the client's timeouts, retries and
 * circuit breaker are exercised over a socket. One instance per JVM; tests reset it.
 */
public final class FakeInventory {

    public static final UUID STORE = UUID.fromString("01954a5e-0000-7000-8000-000000000001");
    public static final double STORE_LAT = 17.4401;
    public static final double STORE_LNG = 78.3489;
    public static final FakeInventory INSTANCE = new FakeInventory();

    private final HttpServer server;
    private final Map<String, long[]> catalog = new ConcurrentHashMap<>();   // sku → {priceMinor, available}
    private final AtomicInteger nearestCalls = new AtomicInteger();
    private final AtomicInteger priceCalls = new AtomicInteger();
    private volatile boolean storeInRange;
    private final AtomicInteger failuresLeft = new AtomicInteger();
    private volatile int failureStatus;
    private volatile Duration delay;

    private FakeInventory() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "fake-inventory");
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/stores/", this::handle);
        server.start();
        reset();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void reset() {
        catalog.clear();
        catalog.put("FLASH-001", new long[] {9900, 100});
        catalog.put("DAIRY-001", new long[] {3200, 50});
        catalog.put("VEG-001", new long[] {4000, 1});
        storeInRange = true;
        failuresLeft.set(0);
        failureStatus = 500;
        delay = Duration.ZERO;
        nearestCalls.set(0);
        priceCalls.set(0);
    }

    public void noStoreInRange() {
        storeInRange = false;
    }

    /** The next {@code count} requests fail with {@code status}. */
    public void failNext(int count, int status) {
        failureStatus = status;
        failuresLeft.set(count);
    }

    public void delayEveryResponse(Duration delay) {
        this.delay = delay;
    }

    public int nearestCalls() {
        return nearestCalls.get();
    }

    public int priceCalls() {
        return priceCalls.get();
    }

    public int calls() {
        return nearestCalls() + priceCalls();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/stores/nearest")) {
                nearestCalls.incrementAndGet();
            } else {
                priceCalls.incrementAndGet();
            }
            if (!delay.isZero()) {
                Thread.sleep(delay);
            }
            if (failuresLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                respond(exchange, failureStatus, "application/problem+json", "{\"status\":" + failureStatus + "}");
                return;
            }
            if (path.equals("/stores/nearest")) {
                if (storeInRange) {
                    respond(exchange, 200, "application/json", "{\"id\":\"%s\",\"name\":\"Fake\",\"lat\":%s,\"lng\":%s,\"serviceRadiusMetres\":3000,\"distanceMetres\":120}"
                            .formatted(STORE, STORE_LAT, STORE_LNG));
                } else {
                    respond(exchange, 404, "application/problem+json", "{\"status\":404,\"code\":\"NO_STORE_IN_RANGE\"}");
                }
                return;
            }
            respond(exchange, 200, "application/json", prices(exchange.getRequestURI().getRawQuery()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String prices(String query) {
        String skus = URLDecoder.decode(query.substring(query.indexOf("skus=") + 5), StandardCharsets.UTF_8);
        List<String> prices = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String sku : skus.split(",")) {
            long[] entry = catalog.get(sku);
            if (entry == null) {
                unknown.add("\"" + sku + "\"");
            } else {
                prices.add("{\"sku\":\"%s\",\"priceMinor\":%d,\"currency\":\"INR\",\"available\":%d}".formatted(sku, entry[0], entry[1]));
            }
        }
        return "{\"storeId\":\"%s\",\"prices\":[%s],\"unknownSkus\":[%s]}".formatted(STORE, String.join(",", prices), String.join(",", unknown));
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
