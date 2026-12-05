package com.quickcart.tracking;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Minimal text/event-stream reader for tests: events (name + JSON data), comments, and end of stream. */
final class SseClient implements AutoCloseable {

    record Event(String name, JsonNode data) {
    }

    static final Event END = new Event("<end>", null);
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    final int status;
    final List<String> comments = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final BlockingQueue<Event> events = new LinkedBlockingQueue<>();
    private final CompletableFuture<?> reading;
    final String errorBody;

    private SseClient(int status, String errorBody, CompletableFuture<?> reading) {
        this.status = status;
        this.errorBody = errorBody;
        this.reading = reading;
    }

    static SseClient open(int port, String path, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Accept", "text/event-stream");
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        HttpResponse<java.util.stream.Stream<String>> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() != 200) {
            String body = String.join("\n", response.body().toList());
            return new SseClient(response.statusCode(), body, CompletableFuture.completedFuture(null));
        }
        SseClient[] holder = new SseClient[1];
        CompletableFuture<Void> reading = new CompletableFuture<>();
        SseClient client = new SseClient(200, null, reading);
        holder[0] = client;
        Thread.ofVirtual().start(() -> {
            String name = "message";
            StringBuilder data = new StringBuilder();
            try {
                for (String line : (Iterable<String>) response.body()::iterator) {
                    if (line.isEmpty()) {
                        if (!data.isEmpty()) {
                            client.events.add(new Event(name, JsonMapper.shared().readTree(data.toString())));
                        }
                        name = "message";
                        data.setLength(0);
                    } else if (line.startsWith(":")) {
                        client.comments.add(line.substring(1));
                    } else if (line.startsWith("event:")) {
                        name = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        data.append(line.substring(5).trim());
                    }
                }
            } catch (RuntimeException e) {
                // stream cancelled by close()
            } finally {
                client.events.add(END);
                reading.complete(null);
            }
        });
        return client;
    }

    Event next() throws InterruptedException {
        Event event = events.poll(20, TimeUnit.SECONDS);
        if (event == null) {
            throw new AssertionError("no SSE event within 20s");
        }
        return event;
    }

    /** Events received until {@code duration} passes with nothing new. */
    List<Event> drain(Duration quiet) throws InterruptedException {
        List<Event> drained = new ArrayList<>();
        Event event;
        while ((event = events.poll(quiet.toMillis(), TimeUnit.MILLISECONDS)) != null) {
            drained.add(event);
        }
        return drained;
    }

    @Override
    public void close() {
        reading.cancel(true);
    }
}
