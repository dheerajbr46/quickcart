package com.quickcart.messaging.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.messaging.TestInfrastructure;

@SpringBootTest
@Import(TestInfrastructure.class)
class IdempotentHandlerIT {

    @Autowired
    IdempotentHandler handler;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    DataSource dataSource;

    @Test
    void duplicateEvent_runsWorkOnce() {
        EventEnvelope envelope = newEnvelope();
        AtomicInteger runs = new AtomicInteger();

        boolean first = handler.handle(envelope, runs::incrementAndGet);
        boolean second = handler.handle(envelope, runs::incrementAndGet);

        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(runs).hasValue(1);
    }

    @Test
    void failedWork_rollsBackTheDedupeRow_soRedeliveryRunsItAgain() {
        EventEnvelope envelope = newEnvelope();

        assertThatThrownBy(() -> handler.handle(envelope, () -> {
            throw new IllegalStateException("downstream failure");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(processedRows(envelope)).isZero();
        assertThat(handler.handle(envelope, () -> { })).isTrue();
        assertThat(processedRows(envelope)).isOne();
    }

    @Test
    void concurrentDeliveriesOfOneEvent_runWorkOnce() throws Exception {
        EventEnvelope envelope = newEnvelope();
        int deliveries = 6;
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(deliveries);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < deliveries; i++) {
                results.add(pool.submit(() -> handler.handle(envelope, () -> {
                    runs.incrementAndGet();
                    firstStarted.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);   // hold the transaction open
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                })));
            }
            assertThat(firstStarted.await(30, TimeUnit.SECONDS)).isTrue();
            // Every other delivery is now blocked on the uncommitted primary-key insert.
            await().atMost(Duration.ofSeconds(30)).until(() -> blockedOnLocks() >= deliveries - 1);
            release.countDown();

            int ran = 0;
            for (Future<Boolean> result : results) {
                ran += result.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(ran).isOne();
            assertThat(runs).hasValue(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private EventEnvelope newEnvelope() {
        UUID order = UUID.randomUUID();
        return envelopes.wrap(new CommitStock(order), order.toString(), order, null);
    }

    private int processedRows(EventEnvelope envelope) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select count(*) from processed_events where event_id = ?", Integer.class, envelope.eventId());
    }

    private int blockedOnLocks() {
        return new JdbcTemplate(dataSource).queryForObject(
                "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
                Integer.class);
    }
}
