package com.quickcart.web;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;

import com.quickcart.web.correlation.CorrelationIdFilter;
import com.quickcart.web.security.QuickcartSecurity;
import com.quickcart.web.security.QuickcartSecurityProperties;
import com.quickcart.web.security.RealmRoleConverter;
import com.quickcart.web.security.SecurityComponents;

import tools.jackson.databind.json.JsonMapper;

/** Servlet services only; the gateway is reactive and has its own configuration. */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(QuickcartSecurityProperties.class)
public class WebSupportAutoConfiguration {

    @Bean
    FilterRegistrationBean<CorrelationIdFilter> correlationIdFilter() {
        FilterRegistrationBean<CorrelationIdFilter> registration = new FilterRegistrationBean<>(new CorrelationIdFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);   // before security, so 401s carry the id too
        return registration;
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HttpSecurity.class)
    static class Security {

        @Bean
        @ConditionalOnMissingBean
        JwtAuthenticationConverter jwtAuthenticationConverter() {
            JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
            converter.setJwtGrantedAuthoritiesConverter(new RealmRoleConverter());
            return converter;   // principal name stays "sub": the customerId / riderId (ADR-0012)
        }

        @Bean
        @ConditionalOnMissingBean
        BearerTokenResolver bearerTokenResolver(QuickcartSecurityProperties properties) {
            DefaultBearerTokenResolver resolver = new DefaultBearerTokenResolver();
            resolver.setAllowUriQueryParameter(properties.allowQueryToken());
            return resolver;
        }

        @Bean
        @ConditionalOnMissingBean
        QuickcartSecurity quickcartSecurity(JwtAuthenticationConverter converter,
                BearerTokenResolver resolver, ObjectProvider<JsonMapper> mapper) {
            return SecurityComponents.create(converter, resolver, mapper.getIfAvailable(JsonMapper::shared));
        }
    }
}
