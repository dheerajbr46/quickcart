package com.quickcart.mockpsp.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;

import org.junit.jupiter.api.Test;

/** B34: the chaos RNG must work in the container JRE (no {@code jdk.random}) and under concurrent requests. */
class PspConfigRandomTest {

    final RandomGenerator random = new PspConfig().random();

    @Test
    void isNotAJdkRandomAlgorithm_soItNeedsOnlyJavaBase() {
        // RandomGenerator.of(...) implementations live in the optional jdk.random module, absent from the Paketo JRE.
        assertThat(random.getClass().getModule().getName()).isNotEqualTo("jdk.random");
        assertThat(random.getClass().getModule().isNamed()).isFalse();   // our own (unnamed-module) class
    }

    @Test
    void boundedValues_fromManyThreads_stayInRange() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        var seen = ConcurrentHashMap.<Long>newKeySet();
        for (int t = 0; t < 8; t++) {
            pool.submit(() -> {
                for (int i = 0; i < 10_000; i++) {
                    long v = random.nextLong(10, 21);
                    assertThat(v).isBetween(10L, 20L);
                    assertThat(random.nextDouble()).isBetween(0.0, 1.0);
                    seen.add(v);
                }
            });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        assertThat(seen).hasSize(11);   // every value of the range shows up: not stuck
    }
}
