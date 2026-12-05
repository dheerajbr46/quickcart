package com.quickcart.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class IdsTest {

    @Test
    void newId_isVersion7WithRfcVariant() {
        UUID id = Ids.newId();

        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
    }

    @Test
    void newId_startsWithTheMillisecondTimestamp() {
        long millis = 1_796_414_841_960L;

        UUID id = Ids.newId(millis);

        assertThat(id.getMostSignificantBits() >>> 16).isEqualTo(millis);
    }

    @Test
    void newId_sortsByTimeAcrossMilliseconds() {
        UUID earlier = Ids.newId(1_796_414_841_960L);
        UUID later = Ids.newId(1_796_414_841_961L);

        assertThat(earlier).isLessThan(later);
    }

    @Test
    void newId_isUnique() {
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            ids.add(Ids.newId());
        }

        assertThat(ids).hasSize(100_000);
    }
}
