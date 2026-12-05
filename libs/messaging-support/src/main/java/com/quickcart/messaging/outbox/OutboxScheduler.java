package com.quickcart.messaging.outbox;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import com.quickcart.messaging.MessagingProperties;

/**
 * Runs the relay and the cleanup on dedicated threads, so a service does not need
 * {@code @EnableScheduling} and a slow broker cannot starve the application's own scheduled jobs.
 */
public class OutboxScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    private final OutboxRelay relay;
    private final OutboxMaintenance maintenance;
    private final MessagingProperties properties;
    private ScheduledExecutorService executor;

    public OutboxScheduler(OutboxRelay relay, OutboxMaintenance maintenance, MessagingProperties properties) {
        this.relay = relay;
        this.maintenance = maintenance;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        MessagingProperties.Relay relayConfig = properties.relay();
        AtomicInteger threadNumber = new AtomicInteger();
        executor = new ScheduledThreadPoolExecutor(relayConfig.threads() + 1, runnable -> {
            Thread thread = new Thread(runnable, "outbox-" + threadNumber.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        long interval = relayConfig.interval().toMillis();
        for (int i = 0; i < relayConfig.threads(); i++) {
            executor.scheduleWithFixedDelay(this::drain, i * interval / relayConfig.threads(), interval,
                    TimeUnit.MILLISECONDS);
        }
        MessagingProperties.Cleanup cleanup = properties.cleanup();
        if (cleanup.enabled()) {
            executor.scheduleWithFixedDelay(this::cleanUp, cleanup.interval().toMillis(),
                    cleanup.interval().toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    /** Keeps passing while there is work, then waits for the next tick. */
    private void drain() {
        try {
            while (relay.publishPending() > 0 && !Thread.currentThread().isInterrupted()) {
                // more may be waiting
            }
        } catch (RuntimeException e) {
            // An exception escaping a scheduled task cancels it for good, so never let one out.
            log.warn("Outbox relay pass failed", e);
        }
    }

    private void cleanUp() {
        try {
            MessagingProperties.Cleanup cleanup = properties.cleanup();
            int outbox = maintenance.deletePublishedOlderThan(cleanup.outboxRetention());
            int processed = maintenance.deleteProcessedEventsOlderThan(cleanup.processedEventsRetention());
            log.info("Outbox cleanup removed {} outbox rows and {} processed_events rows", outbox, processed);
        } catch (RuntimeException e) {
            log.warn("Outbox cleanup failed", e);
        }
    }

    @Override
    public synchronized void stop() {
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }
}
