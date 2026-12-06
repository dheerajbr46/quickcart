package com.quickcart.messaging;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("quickcart.messaging")
public record MessagingProperties(
        @DefaultValue Outbox outbox,
        @DefaultValue Relay relay,
        @DefaultValue Cleanup cleanup) {

    /**
     * @param buckets must be identical on every instance of a service, and changed only while the
     *                outbox is drained: rows already written keep the bucket they were given.
     */
    public record Outbox(@DefaultValue("8") int buckets) {

        public Outbox {
            if (buckets < 1 || buckets > Short.MAX_VALUE) {
                throw new IllegalArgumentException("quickcart.messaging.outbox.buckets must be 1.." + Short.MAX_VALUE);
            }
        }
    }

    /**
     * @param enabled     run the relay on a schedule; tests switch it off and drive it directly
     * @param interval    pause between passes once the outbox is empty
     * @param batchSize   rows taken from one bucket per transaction
     * @param sendTimeout how long to wait for the broker to acknowledge one record
     * @param threads     relay worker threads per instance
     * @param wakeOnCommit also run a pass for a bucket as soon as a transaction that wrote to it commits
     *                     (ADR-0019); the interval then only bounds the delay when a wake-up is missed
     */
    public record Relay(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("100ms") Duration interval,
            @DefaultValue("200") int batchSize,
            @DefaultValue("10s") Duration sendTimeout,
            @DefaultValue("2") int threads,
            @DefaultValue("true") boolean wakeOnCommit) {

        public Relay {
            if (batchSize < 1 || threads < 1) {
                throw new IllegalArgumentException("quickcart.messaging.relay batch-size and threads must be >= 1");
            }
        }
    }

    /**
     * processedEventsRetention must exceed the longest Kafka retention (7 days), otherwise a
     * redelivered message could arrive after its dedupe row is gone.
     */
    public record Cleanup(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("1h") Duration interval,
            @DefaultValue("3d") Duration outboxRetention,
            @DefaultValue("14d") Duration processedEventsRetention,
            @DefaultValue("10000") int batchSize) {
    }
}
