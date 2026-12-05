package com.quickcart.inventory.config;

import static org.springframework.http.HttpMethod.GET;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import com.quickcart.web.security.QuickcartSecurity;
import com.quickcart.web.security.Roles;

/**
 * Catalog reads are public (customers browse before logging in; order-service calls them for prices without a
 * token). Stock writes are admin only, narrower than the shared ops/admin rule for {@code /admin/**}.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, QuickcartSecurity security) {
        return security.build(http, auth -> auth
                .requestMatchers(GET, "/stores/**").permitAll()
                .requestMatchers("/admin/stores/**").hasRole(Roles.ADMIN));
    }
}
