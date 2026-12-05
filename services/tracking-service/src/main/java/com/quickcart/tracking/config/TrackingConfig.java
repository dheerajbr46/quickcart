package com.quickcart.tracking.config;

import static org.springframework.http.HttpMethod.GET;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import com.quickcart.web.security.QuickcartSecurity;
import com.quickcart.web.security.Roles;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TrackingProperties.class)
@EnableScheduling
class TrackingConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** The demo page and its config are public; streams need the order's customer or ops (checked per order). */
    @Bean
    SecurityFilterChain api(HttpSecurity http, QuickcartSecurity security) {
        return security.build(http, auth -> auth
                .requestMatchers(GET, "/", "/index.html", "/app.js", "/app.css", "/config.json", "/favicon.ico").permitAll()
                .requestMatchers(GET, "/orders/*/track").hasAnyRole(Roles.CUSTOMER, Roles.OPS));
    }
}
