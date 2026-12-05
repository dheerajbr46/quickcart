package com.quickcart.ridersimulator.config;

import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.quickcart.contracts.EnvelopeFactory;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SimProperties.class)
@EnableScheduling
class SimConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Safe to share: every call uses the calling thread's own generator. */
    @Bean
    RandomGenerator random() {
        return ThreadLocalRandom.current();
    }

    @Bean
    EnvelopeFactory envelopeFactory(Clock clock) {
        return new EnvelopeFactory(WireJson.MAPPER, clock, UUID::randomUUID);
    }
}
