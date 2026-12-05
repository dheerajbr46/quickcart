package com.quickcart.ridersimulator.config;

import tools.jackson.databind.json.JsonMapper;

/**
 * The mapper for Kafka payloads and dispatch responses. Deliberately not a bean: a {@code JsonMapper} bean
 * replaces Spring Boot's auto-configured one, and the web layer then loses Boot's customizations (the
 * ProblemDetail mixin among them; error properties came out nested under "properties").
 */
public final class WireJson {

    public static final JsonMapper MAPPER = JsonMapper.builder().build();

    private WireJson() {
    }
}
