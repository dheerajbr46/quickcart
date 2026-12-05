package com.quickcart.payment.config;

import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import com.quickcart.web.security.QuickcartSecurity;
import com.quickcart.web.security.Roles;

/**
 * PSP webhooks carry no JWT: they are authenticated by their HMAC signature (WebhookService). Customers read
 * their own payment, ops any; {@code /admin/**} (ledger, reconciliation, DLT) is ops/admin (ADR-0012).
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, QuickcartSecurity security) {
        return security.build(http, auth -> auth
                .requestMatchers(POST, "/webhooks/psp").permitAll()
                .requestMatchers(GET, "/payments/*").hasAnyRole(Roles.CUSTOMER, Roles.OPS));
    }
}
