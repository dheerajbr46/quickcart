package com.quickcart.order.config;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.quickcart.order.domain.SagaTimeouts;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OrderProperties.class)
@EnableScheduling
class OrderConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    SagaTimeouts sagaTimeouts(OrderProperties properties) {
        return properties.saga().timeouts();
    }
}
