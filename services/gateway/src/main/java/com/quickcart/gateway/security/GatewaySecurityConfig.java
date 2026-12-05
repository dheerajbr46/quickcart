package com.quickcart.gateway.security;

import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.OPTIONS;
import static org.springframework.http.HttpMethod.POST;

import java.net.InetSocketAddress;
import java.security.Principal;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;

import com.quickcart.gateway.web.Problems;
import com.quickcart.web.security.RealmRoleConverter;
import com.quickcart.web.security.Roles;

import reactor.core.publisher.Mono;

/** Route-level authorization at the edge (docs/services/gateway.md). Services check again (ADR-0012). */
@Configuration(proxyBeanMethods = false)
class GatewaySecurityConfig {

    @Bean
    SecurityWebFilterChain gatewaySecurity(ServerHttpSecurity http, Problems problems,
            @Value("${quickcart.gateway.allow-query-token-on-track}") boolean queryTokenOnTrack) {
        JwtAuthenticationConverter jwt = new JwtAuthenticationConverter();
        jwt.setJwtGrantedAuthoritiesConverter(new RealmRoleConverter());
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .requestCache(ServerHttpSecurity.RequestCacheSpec::disable)
                .authorizeExchange(exchanges -> exchanges
                        .pathMatchers(OPTIONS, "/api/**").permitAll()           // CORS preflight carries no token
                        .pathMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        .pathMatchers(POST, "/webhooks/psp").permitAll()         // HMAC checked by payment-service
                        .pathMatchers(GET, "/api/stores/**").permitAll()         // catalog browsing
                        .pathMatchers("/api/stores/**").hasRole(Roles.ADMIN)
                        .pathMatchers("/api/orders", "/api/orders/**").hasAnyRole(Roles.CUSTOMER, Roles.OPS)
                        .pathMatchers("/api/payments/**").hasAnyRole(Roles.CUSTOMER, Roles.OPS)
                        .pathMatchers("/api/riders/**").hasRole(Roles.RIDER)
                        .pathMatchers(GET, "/api/track/**").hasAnyRole(Roles.CUSTOMER, Roles.OPS)
                        .anyExchange().denyAll())                                // incl. /fallback/** and /admin/**
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(spec -> spec.jwtAuthenticationConverter(new ReactiveJwtAuthenticationConverterAdapter(jwt)))
                        .bearerTokenConverter(tokenConverter(queryTokenOnTrack))
                        .authenticationEntryPoint((exchange, e) -> {
                            exchange.getResponse().getHeaders().set("WWW-Authenticate", "Bearer");
                            boolean bearer = exchange.getRequest().getHeaders().containsHeader("Authorization");
                            return problems.write(exchange, HttpStatus.UNAUTHORIZED,
                                    bearer ? "INVALID_TOKEN" : "UNAUTHENTICATED",
                                    bearer ? "The bearer token is invalid or expired" : "A bearer token is required");
                        })
                        .accessDeniedHandler((exchange, e) -> problems.write(exchange, HttpStatus.FORBIDDEN,
                                "FORBIDDEN", "The token does not grant access to this resource")))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((exchange, e) -> {
                            exchange.getResponse().getHeaders().set("WWW-Authenticate", "Bearer");
                            return problems.write(exchange, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                                    "A bearer token is required");
                        })
                        .accessDeniedHandler((exchange, e) -> problems.write(exchange, HttpStatus.FORBIDDEN,
                                "FORBIDDEN", "The token does not grant access to this resource")))
                .build();
    }

    /** Header tokens everywhere; {@code ?access_token=} only on GET /api/track/** and only when enabled. */
    private static ServerAuthenticationConverter tokenConverter(boolean queryTokenOnTrack) {
        ServerBearerTokenAuthenticationConverter headerOnly = new ServerBearerTokenAuthenticationConverter();
        ServerBearerTokenAuthenticationConverter withQuery = new ServerBearerTokenAuthenticationConverter();
        withQuery.setAllowUriQueryParameter(true);
        return exchange -> queryTokenOnTrack && exchange.getRequest().getPath().value().startsWith("/api/track/")
                ? withQuery.convert(exchange) : headerOnly.convert(exchange);
    }

    /** Rate-limit bucket: the caller's JWT subject, or the client IP for anonymous calls. */
    @Bean
    KeyResolver principalOrIpKeyResolver() {
        return exchange -> exchange.getPrincipal().map(Principal::getName).map(sub -> "sub:" + sub)
                .switchIfEmpty(Mono.fromSupplier(() -> "ip:" + Optional.ofNullable(exchange.getRequest().getRemoteAddress())
                        .map(InetSocketAddress::getAddress).map(Object::toString).orElse("unknown")));
    }
}
