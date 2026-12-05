package com.quickcart.messaging.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.quickcart.messaging.MessagingProperties;

class OutboxSchedulerTest {

    private final OutboxRelay relay = mock(OutboxRelay.class);
    private final OutboxMaintenance maintenance = mock(OutboxMaintenance.class);

    @Test
    void keepsPassingWhileThereIsWork_andSurvivesAFailedPass() {
        when(relay.publishPending())
                .thenThrow(new IllegalStateException("broker down"))
                .thenReturn(200, 200, 0)
                .thenReturn(0);
        OutboxScheduler scheduler = new OutboxScheduler(relay, maintenance, properties(true));

        scheduler.start();
        try {
            // fail, then 200, 200, 0 drained back to back, then at least one later tick
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(relay, atLeast(5)).publishPending());
        } finally {
            scheduler.stop();
        }
        assertThat(scheduler.isRunning()).isFalse();
    }

    @Test
    void runsCleanupWithTheConfiguredRetention() {
        when(relay.publishPending()).thenReturn(0);
        OutboxScheduler scheduler = new OutboxScheduler(relay, maintenance, properties(true));

        scheduler.start();
        try {
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                verify(maintenance, atLeast(1)).deletePublishedOlderThan(Duration.ofDays(3));
                verify(maintenance, atLeast(1)).deleteProcessedEventsOlderThan(Duration.ofDays(14));
            });
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void cleanupCanBeSwitchedOff() {
        when(relay.publishPending()).thenReturn(0);
        OutboxScheduler scheduler = new OutboxScheduler(relay, maintenance, properties(false));

        scheduler.start();
        try {
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> verify(relay, atLeast(3)).publishPending());
        } finally {
            scheduler.stop();
        }
        Mockito.verify(maintenance, Mockito.never()).deletePublishedOlderThan(any());
    }

    private static MessagingProperties properties(boolean cleanup) {
        return new MessagingProperties(
                new MessagingProperties.Outbox(8),
                new MessagingProperties.Relay(true, Duration.ofMillis(20), 200, Duration.ofSeconds(10), 1),
                new MessagingProperties.Cleanup(cleanup, Duration.ofMillis(50), Duration.ofDays(3), Duration.ofDays(14), 10_000));
    }
}
