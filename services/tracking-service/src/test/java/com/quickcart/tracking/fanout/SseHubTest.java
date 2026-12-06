package com.quickcart.tracking.fanout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.context.SmartLifecycle;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Shutdown ends every stream, before the graceful web-server shutdown phase that would wait for them. */
class SseHubTest {

    @Test
    void stop_endsEveryOpenStream() throws Exception {
        SseHub hub = new SseHub(new SimpleMeterRegistry());
        hub.start();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        SseEmitter first = hub.open(a, 60_000);
        SseEmitter second = hub.open(a, 60_000);
        SseEmitter third = hub.open(b, 60_000);

        hub.stop();

        assertThat(hub.isRunning()).isFalse();
        assertThat(hub.count(a)).isZero();
        assertThat(hub.count(b)).isZero();
        for (SseEmitter emitter : new SseEmitter[] {first, second, third}) {
            assertThatThrownBy(() -> emitter.send("x")).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void stopsBeforeGracefulWebServerShutdown() {
        // Boot's WebServerGracefulShutdownLifecycle runs at DEFAULT_PHASE - 1024; higher phases stop first.
        assertThat(new SseHub(new SimpleMeterRegistry()).getPhase()).isGreaterThan(SmartLifecycle.DEFAULT_PHASE - 1024);
    }
}
