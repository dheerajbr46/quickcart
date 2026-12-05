package com.quickcart.dispatch.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import com.quickcart.web.security.QuickcartSecurity;
import com.quickcart.web.security.Roles;

/** Rider app API, role rider; RiderController also checks the path's riderId is the token's subject (ADR-0012). */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, QuickcartSecurity security) {
        return security.build(http, auth -> auth.requestMatchers("/riders/**").hasRole(Roles.RIDER));
    }
}
