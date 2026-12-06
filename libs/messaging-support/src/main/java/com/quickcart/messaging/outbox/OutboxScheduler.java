package com.quickcart.messaging.outbox;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import com.quickcart.messaging.MessagingProperties;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;

/**
 * Runs the relay and the cleanup on dedicated threads, so a service does not need
 * {@code @EnableScheduling} and a slow broker cannot starve the application's own scheduled jobs.
 */
public class OutboxScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    private final OutboxRelay relay;
    private final OutboxMaintenance maintenance;
    private final MessagingProperties properties;
    /** 1 while a wake-up pass for that bucket is queued and not yet started: wake-ups coalesce. */
    private final AtomicIntegerArray wakeUpQueued;
    private volatile ScheduledExecutorService executor;

    public OutboxScheduler(OutboxRelay relay, OutboxMaintenance maintenance, MessagingProperties properties) {
        this.relay = relay;
        this.maintenance = maintenance;
        this.properties = properties;
        this.wakeUpQueued = new AtomicIntegerArray(properties.outbox().buckets());
    }

    /**
     * Publishes {@code bucket} now instead of at the next poll; called after a transaction that wrote to it
     * commits (ADR-0019). Many commits in a row queue at most one pass per bucket, and the flag is cleared
     * before the pass starts, so a row committed during a pass gets a pass of its own. If another relay holds
     * the bucket's lock the pass does nothing: that relay, or the next poll, sends the row.
     */
    public void wakeUp(int bucket) {
        ScheduledExecutorService current = executor;
        if (current == null || !wakeUpQueued.compareAndSet(bucket, 0, 1)) {
            return;
        }
        // Submitted from the committing request's thread: the OpenTelemetry agent would carry that request's trace
        // into the task, and every SQL statement and send of the pass would become spans of an unrelated order's
        // trace (measured: trace volume up enough to OOM-kill Tempo). A pass runs in no trace, like a polled one;
        // the relay restores each row's own trace when it sends.
        try (Scope ignored = Context.root().makeCurrent()) {
            current.execute(() -> {
                wakeUpQueued.set(bucket, 0);
                drainBucket(bucket);
            });
        } catch (RejectedExecutionException e) {
            wakeUpQueued.set(bucket, 0);   // stopping: the next start polls everything anyway
        }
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

    private void drainBucket(int bucket) {
        try {
            while (relay.publishBucket(bucket) > 0 && !Thread.currentThread().isInterrupted()) {
                // more may be waiting
            }
        } catch (RuntimeException e) {
            log.warn("Outbox relay pass for bucket {} failed", bucket, e);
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
