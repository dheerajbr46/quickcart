package com.quickcart.web.security;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.quickcart.web.test.TestTokens;

/**
 * Every other test swaps in the test-jar decoder. This one switches it off and uses Boot's own decoder built from
 * the same three properties every service sets (issuer-uri + jwk-set-uri + audiences), with WireMock serving the
 * JWKS as Keycloak would. Proves the production config checks issuer and audience, not just the signature.
 */
@SpringBootTest(classes = WebSupportIT.App.class, webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=com.quickcart.web.test.TestJwtDecoderAutoConfiguration",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=" + TestTokens.ISSUER,
        "spring.security.oauth2.resourceserver.jwt.audiences=" + TestTokens.AUDIENCE })
class ProductionDecoderIT {

    static final WireMockServer keycloak = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        keycloak.start();
        keycloak.stubFor(get("/realms/quickcart/protocol/openid-connect/certs").willReturn(aResponse()
                .withHeader("Content-Type", "application/json").withBody(TestTokens.jwks())));
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
                () -> "http://127.0.0.1:" + keycloak.port() + "/realms/quickcart/protocol/openid-connect/certs");
    }

    @AfterAll
    static void stop() {
        keycloak.stop();
    }

    @Value("${local.server.port}")
    int port;

    @Test
    void keycloakShapedToken_isAccepted() throws Exception {
        assertThat(WebSupportIT.get(port, "/orders", TestTokens.customer(WebSupportIT.CUSTOMER), null).statusCode())
                .isEqualTo(200);
    }

    @Test
    void wrongAudienceOrIssuerOrKey_isRejected() throws Exception {
        for (String token : new String[] {
                TestTokens.withAudience("account", WebSupportIT.CUSTOMER, "customer"),
                TestTokens.withIssuer("http://localhost:8180/realms/other", WebSupportIT.CUSTOMER, "customer"),
                TestTokens.signedByAnotherKey(WebSupportIT.CUSTOMER, "customer") }) {
            WebSupportIT.assertProblem(WebSupportIT.get(port, "/orders", "Bearer " + token, null), 401, "INVALID_TOKEN");
        }
    }
}
