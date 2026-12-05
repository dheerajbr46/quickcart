package com.quickcart.web.security;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;

import tools.jackson.databind.json.JsonMapper;

/** Assembles {@link QuickcartSecurity} from the package-private pieces. */
public final class SecurityComponents {

    private SecurityComponents() {
    }

    public static QuickcartSecurity create(JwtAuthenticationConverter converter, BearerTokenResolver resolver,
            JsonMapper mapper) {
        ProblemWriter problems = new ProblemWriter(mapper);
        return new QuickcartSecurity(converter, new ProblemAuthenticationEntryPoint(problems),
                new ProblemAccessDeniedHandler(problems), resolver);
    }
}
