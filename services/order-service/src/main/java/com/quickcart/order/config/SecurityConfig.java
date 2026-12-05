package com.quickcart.order.config;

import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import com.quickcart.web.security.QuickcartSecurity;
import com.quickcart.web.security.Roles;

/** Customers place and read their own orders; ops read anyone's. Everything else is denied (ADR-0012). */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, QuickcartSecurity security) {
        return security.build(http, auth -> auth
                .requestMatchers(POST, "/orders").hasRole(Roles.CUSTOMER)
                .requestMatchers(GET, "/orders", "/orders/*").hasAnyRole(Roles.CUSTOMER, Roles.OPS));
    }
}
