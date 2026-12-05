package com.quickcart.web.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.quickcart.web.test.TestTokens;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The shared chain end to end over HTTP: tokens, roles, fail-closed default, ProblemDetail, dispatch types. */
class WebSupportIT {

    static final String CUSTOMER = "01954a5e-2000-7000-8000-000000000001";
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final JsonMapper JSON = JsonMapper.shared();

    @SpringBootApplication
    @RestController
    static class App {
        @Bean
        SecurityFilterChain api(HttpSecurity http, QuickcartSecurity security) {
            return security.build(http, auth -> auth
                    .requestMatchers(GET, "/orders", "/conflict", "/stream").hasRole(Roles.CUSTOMER));
        }

        @GetMapping("/orders")
        String orders(Authentication caller) {
            return caller.getName();
        }

        @GetMapping("/conflict")
        String conflict() {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "busy");
        }

        @GetMapping("/stream")
        SseEmitter stream() throws IOException {
            SseEmitter emitter = new SseEmitter(5_000L);
            Thread.ofVirtual().start(() -> {
                try {
                    emitter.send(SseEmitter.event().name("hello").data("world"));
                    emitter.complete();
                } catch (IOException e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        }

        @GetMapping("/admin/thing")
        String admin() {
            return "admin";
        }

        @GetMapping("/unlisted")
        String unlisted() {
            return "should never be reached";
        }
    }

    static HttpResponse<String> get(int port, String path, String authorization, String correlationId) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (correlationId != null) {
            request.header("X-Correlation-Id", correlationId);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("code").asString()).isEqualTo(code);
    }

    @Nested
    @SpringBootTest(classes = App.class, webEnvironment = WebEnvironment.RANDOM_PORT)
    class Defaults {

        @Value("${local.server.port}")
        int port;

        @Test
        void validToken_withRole_reachesTheEndpoint_andThePrincipalIsTheSubject() throws Exception {
            HttpResponse<String> response = get(port, "/orders", TestTokens.customer(CUSTOMER), null);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(CUSTOMER);
        }

        @Test
        void noToken_is401Problem_withBearerChallenge() throws Exception {
            HttpResponse<String> response = get(port, "/orders", null, null);
            assertProblem(response, 401, "UNAUTHENTICATED");
            assertThat(response.headers().firstValue("WWW-Authenticate")).hasValueSatisfying(v -> assertThat(v).startsWith("Bearer"));
        }

        @Test
        void expiredForeignWrongAudienceOrWrongIssuerTokens_are401InvalidToken() throws Exception {
            for (String token : new String[] {
                    TestTokens.expired(CUSTOMER, "customer"),
                    TestTokens.signedByAnotherKey(CUSTOMER, "customer"),
                    TestTokens.withAudience("account", CUSTOMER, "customer"),
                    TestTokens.withIssuer("http://evil/realms/quickcart", CUSTOMER, "customer"),
                    "not-a-jwt" }) {
                assertProblem(get(port, "/orders", "Bearer " + token, null), 401, "INVALID_TOKEN");
            }
        }

        @Test
        void validToken_withoutTheRole_is403Problem() throws Exception {
            assertProblem(get(port, "/orders", TestTokens.bearer(CUSTOMER, "rider"), null), 403, "FORBIDDEN");
        }

        @Test
        void adminPaths_needOpsOrAdmin() throws Exception {
            assertThat(get(port, "/admin/thing", TestTokens.ops(), null).statusCode()).isEqualTo(200);
            assertThat(get(port, "/admin/thing", TestTokens.bearer("a", "admin"), null).statusCode()).isEqualTo(200);
            assertProblem(get(port, "/admin/thing", TestTokens.customer(CUSTOMER), null), 403, "FORBIDDEN");
        }

        @Test
        void pathsTheServiceDidNotList_areDenied_evenWithAValidToken() throws Exception {
            assertProblem(get(port, "/unlisted", TestTokens.bearer("x", "customer", "rider", "ops", "admin"), null),
                    403, "FORBIDDEN");
        }

        @Test
        void healthIsOpen() throws Exception {
            assertThat(get(port, "/actuator/health", null, null).statusCode()).isEqualTo(200);
        }

        @Test
        void errorDispatch_keepsTheHandlersStatus_insteadOfBecoming403() throws Exception {
            assertThat(get(port, "/conflict", TestTokens.customer(CUSTOMER), null).statusCode()).isEqualTo(409);
        }

        @Test
        void sse_asyncDispatchIsNotReauthorized() throws Exception {
            HttpResponse<String> response = get(port, "/stream", TestTokens.customer(CUSTOMER), null);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("event:hello").contains("data: world");
        }

        @Test
        void queryToken_isIgnoredByDefault() throws Exception {
            String token = TestTokens.token(CUSTOMER, "customer");
            assertProblem(get(port, "/orders?access_token=" + token, null, null), 401, "UNAUTHENTICATED");
        }

        @Test
        void correlationId_isEchoed_generatedWhenMissing_andReplacedWhenUnsafe() throws Exception {
            assertThat(get(port, "/orders", TestTokens.customer(CUSTOMER), "abc-123").headers()
                    .firstValue("X-Correlation-Id")).hasValue("abc-123");
            assertThat(get(port, "/orders", null, null).headers().firstValue("X-Correlation-Id"))
                    .hasValueSatisfying(v -> assertThat(v).hasSize(36));
            assertThat(get(port, "/orders", null, "bad value <script>").headers().firstValue("X-Correlation-Id"))
                    .hasValueSatisfying(v -> assertThat(v).hasSize(36));
        }
    }

    @Nested
    @SpringBootTest(classes = App.class, webEnvironment = WebEnvironment.RANDOM_PORT,
            properties = "quickcart.security.allow-query-token=true")
    class QueryTokenAllowed {

        @Value("${local.server.port}")
        int port;

        @Test
        void queryToken_works_forGet() throws Exception {
            String token = TestTokens.token(CUSTOMER, "customer");
            HttpResponse<String> response = get(port, "/orders?access_token=" + token, null, null);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(CUSTOMER);
        }
    }
}
