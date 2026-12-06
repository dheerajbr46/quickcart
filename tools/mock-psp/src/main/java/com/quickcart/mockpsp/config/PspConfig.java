package com.quickcart.mockpsp.config;

import java.time.Clock;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PspProperties.class)
class PspConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Thread-safe and java.base only. (Was {@code RandomGenerator.of("L64X128MixRandom")}: not thread-safe although
     * shared by request threads, and its module {@code jdk.random} is absent from the Paketo JRE, so the container
     * did not start — bug-log B34.) Every other method of RandomGenerator derives from nextLong().
     */
    @Bean
    RandomGenerator random() {
        return () -> ThreadLocalRandom.current().nextLong();
    }
}
