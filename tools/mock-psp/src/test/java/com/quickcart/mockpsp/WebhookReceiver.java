package com.quickcart.mockpsp;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

/** Collects webhooks over a real socket; can fail the first N deliveries. */
public final class WebhookReceiver {

    public static final WebhookReceiver INSTANCE = new WebhookReceiver();

    public record Received(String body, String signature) {
    }

    private final HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final AtomicInteger failuresLeft = new AtomicInteger();

    private WebhookReceiver() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/webhooks/psp", exchange -> {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                int status = failuresLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0 ? 503 : 200;
                if (status == 200) {
                    received.add(new Received(new String(body, java.nio.charset.StandardCharsets.UTF_8),
                            exchange.getRequestHeaders().getFirst("X-PSP-Signature")));
                }
                exchange.sendResponseHeaders(status, -1);
            }
        });
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/webhooks/psp";
    }

    public List<Received> received() {
        return received;
    }

    public void failNext(int count) {
        failuresLeft.set(count);
    }

    public void reset() {
        received.clear();
        failuresLeft.set(0);
    }
}
