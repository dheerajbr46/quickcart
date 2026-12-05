package com.quickcart.messaging.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;

class OutboxWriterTest {

    @Test
    void bucketOf_isStableAndFollowsStringHashCode() {
        assertThat("abc".hashCode()).isEqualTo(96354);
        assertThat(OutboxWriter.bucketOf("abc", 8)).isEqualTo(2);
    }

    @Test
    void bucketOf_staysInRangeForNegativeHashes() {
        assertThat("polygenelubricants".hashCode()).isEqualTo(Integer.MIN_VALUE);

        assertThat(OutboxWriter.bucketOf("polygenelubricants", 8)).isBetween(0, 7);
        for (int i = 0; i < 10_000; i++) {
            assertThat(OutboxWriter.bucketOf(UUID.randomUUID().toString(), 8)).isBetween(0, 7);
        }
    }
}
