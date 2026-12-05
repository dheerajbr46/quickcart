package com.quickcart.mockpsp.webhook;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import com.quickcart.mockpsp.chaos.Chaos;
import com.quickcart.mockpsp.config.PspProperties;

import tools.jackson.databind.json.JsonMapper;

/**
 * Delivers signed webhooks asynchronously, like a real PSP: after a delay, retried with backoff on
 * failure (at-least-once), and sometimes twice on purpose (duplicateWebhookRate).
 */
@Component
public class WebhookSender implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);

    private final PspProperties properties;
    private final Chaos chaos;
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4, r -> {
        Thread thread = new Thread(r, "webhook-sender");
        thread.setDaemon(true);
        return thread;
    });

    WebhookSender(PspProperties properties, Chaos chaos, JsonMapper json) {
        this.properties = properties;
        this.chaos = chaos;
        this.json = json;
    }

    /** Schedules {@code event}; {@code beforeSend} runs on the sender thread first and may cancel it. */
    public void send(WebhookEvent event, java.util.function.BooleanSupplier beforeSend) {
        long delay = chaos.settings().webhookDelayMs();
        scheduler.schedule(() -> {
            if (!beforeSend.getAsBoolean()) {
                return;
            }
            byte[] body = json.writeValueAsString(event).getBytes(StandardCharsets.UTF_8);
            deliver(event, body, 1);
            if (chaos.duplicateWebhook()) {
                deliver(event, body, 1);   // same pspEventId: the receiver must dedupe
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private void deliver(WebhookEvent event, byte[] body, int attempt) {
        HttpRequest request = HttpRequest.newBuilder(properties.webhookUrl())
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header(WebhookSigner.HEADER, WebhookSigner.sign(properties.webhookSecret(), body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        int status;
        try {
            status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return;
            }
            status = -1;
        }
        if (status >= 200 && status < 300) {
            return;
        }
        if (attempt >= properties.webhookAttempts()) {
            log.warn("Giving up on webhook {} {} after {} attempts (last status {})", event.type(), event.pspEventId(), attempt, status);
            return;
        }
        long backoff = properties.webhookRetryBackoff().toMillis() << (attempt - 1);
        scheduler.schedule(() -> deliver(event, body, attempt + 1), backoff, TimeUnit.MILLISECONDS);
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}
