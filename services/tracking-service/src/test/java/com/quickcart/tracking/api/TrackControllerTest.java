package com.quickcart.tracking.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

class TrackControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    private static final Duration MAX = Duration.ofMinutes(30);

    @Test
    void aStreamEndsWhenItsTokenExpires() {
        assertThat(TrackController.streamTimeoutMillis(MAX, NOW.plusSeconds(600), NOW)).isEqualTo(600_000);
    }

    @Test
    void aLongLivedTokenStillGetsTheConfiguredMaximum() {
        assertThat(TrackController.streamTimeoutMillis(MAX, NOW.plus(Duration.ofHours(2)), NOW)).isEqualTo(MAX.toMillis());
    }

    @Test
    void aTokenAboutToExpireStillGetsOneSecond_noReconnectStorm() {
        assertThat(TrackController.streamTimeoutMillis(MAX, NOW.plusMillis(200), NOW)).isEqualTo(1_000);
        assertThat(TrackController.streamTimeoutMillis(MAX, NOW.minusSeconds(5), NOW)).isEqualTo(1_000);
    }

    @Test
    void aTokenWithoutExpiryGetsTheMaximum() {
        assertThat(TrackController.streamTimeoutMillis(MAX, null, NOW)).isEqualTo(MAX.toMillis());
    }
}
