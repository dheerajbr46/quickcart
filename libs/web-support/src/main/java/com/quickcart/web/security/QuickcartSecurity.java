package com.quickcart.web.security;

import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

import jakarta.servlet.DispatcherType;

/**
 * The resource-server chain every servlet service shares (ADR-0012). A service passes only its own rules:
 *
 * <pre>
 * &#64;Bean SecurityFilterChain api(HttpSecurity http, QuickcartSecurity security) {
 *     return security.build(http, auth -> auth.requestMatchers(POST, "/orders").hasRole(Roles.CUSTOMER));
 * }
 * </pre>
 *
 * Around them: health probes and error/async dispatches are open; {@code /admin/**} needs {@code ops} or
 * {@code admin} unless the service's rules matched first; anything not mentioned is denied (fail closed).
 * Stateless, no CSRF (no cookies), JWT with Keycloak realm roles, 401/403 as ProblemDetail.
 */
public final class QuickcartSecurity {

    private final JwtAuthenticationConverter jwtConverter;
    private final AuthenticationEntryPoint entryPoint;
    private final AccessDeniedHandler accessDenied;
    private final BearerTokenResolver tokenResolver;

    QuickcartSecurity(JwtAuthenticationConverter jwtConverter, AuthenticationEntryPoint entryPoint,
            AccessDeniedHandler accessDenied, BearerTokenResolver tokenResolver) {
        this.jwtConverter = jwtConverter;
        this.entryPoint = entryPoint;
        this.accessDenied = accessDenied;
        this.tokenResolver = tokenResolver;
    }

    public SecurityFilterChain build(HttpSecurity http,
            Customizer<AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry> rules) {
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    // ERROR: without this a handler's 4xx/5xx is re-authorized on the /error dispatch and turns into
                    // a 403 (WebSupportIT). ASYNC: SSE completes on an async dispatch of an already-authorized request.
                    auth.dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll();
                    auth.requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info",
                            "/actuator/prometheus").permitAll();
                    rules.customize(auth);
                    auth.requestMatchers("/admin/**").hasAnyRole(Roles.OPS, Roles.ADMIN);
                    auth.anyRequest().denyAll();
                })
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtConverter))
                        .bearerTokenResolver(tokenResolver)
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDenied))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(entryPoint).accessDeniedHandler(accessDenied));
        return http.build();
    }
}
