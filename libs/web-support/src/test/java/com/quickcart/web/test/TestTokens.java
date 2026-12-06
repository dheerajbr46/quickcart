package com.quickcart.web.test;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * Keycloak-shaped access tokens for tests, signed by a key generated per JVM (nothing is checked in). The
 * test-jar's {@link TestJwtDecoderAutoConfiguration} makes every service trust exactly this key, with the same
 * issuer and audience checks as production.
 */
public final class TestTokens {

    public static final String ISSUER = "http://test-keycloak/realms/quickcart";
    public static final String AUDIENCE = "quickcart-api";

    static final RSAKey KEY = generate();
    private static final RSAKey OTHER_KEY = generate();

    private TestTokens() {
    }

    /** {@code Authorization} header value for a user with these realm roles. */
    public static String bearer(String subject, String... roles) {
        return "Bearer " + token(subject, roles);
    }

    public static String customer(String customerId) {
        return bearer(customerId, "customer");
    }

    public static String rider(UUID riderId) {
        return bearer(riderId.toString(), "rider");
    }

    public static String ops() {
        return bearer("01954a5e-3000-7000-8000-000000000001", "ops");
    }

    /** The public key as a JWKS document, for tests that exercise the production decoder (jwk-set-uri). */
    public static String jwks() {
        return new com.nimbusds.jose.jwk.JWKSet(KEY.toPublicJWK()).toString();
    }

    public static String token(String subject, String... roles) {
        return sign(KEY, subject, ISSUER, AUDIENCE, Instant.now().plus(Duration.ofMinutes(5)), roles);
    }

    /** A customer bearer token valid for {@code ttl} only (tests of what happens when a token expires). */
    public static String customerExpiringIn(String customerId, Duration ttl) {
        return "Bearer " + sign(KEY, customerId, ISSUER, AUDIENCE, Instant.now().plus(ttl), "customer");
    }

    public static String expired(String subject, String... roles) {
        return sign(KEY, subject, ISSUER, AUDIENCE, Instant.now().minus(Duration.ofMinutes(5)), roles);
    }

    public static String signedByAnotherKey(String subject, String... roles) {
        return sign(OTHER_KEY, subject, ISSUER, AUDIENCE, Instant.now().plus(Duration.ofMinutes(5)), roles);
    }

    public static String withAudience(String audience, String subject, String... roles) {
        return sign(KEY, subject, ISSUER, audience, Instant.now().plus(Duration.ofMinutes(5)), roles);
    }

    public static String withIssuer(String issuer, String subject, String... roles) {
        return sign(KEY, subject, issuer, AUDIENCE, Instant.now().plus(Duration.ofMinutes(5)), roles);
    }

    private static String sign(RSAKey key, String subject, String issuer, String audience, Instant expiresAt,
            String... roles) {
        Instant issuedAt = expiresAt.minus(Duration.ofMinutes(15));
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(subject).issuer(issuer).audience(audience)
                .issueTime(Date.from(issuedAt)).expirationTime(Date.from(expiresAt))
                .claim("azp", "quickcart-test").claim("preferred_username", "test-" + subject)
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .jwtID(UUID.randomUUID().toString())
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        try {
            jwt.sign(new RSASSASigner(key));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jwt.serialize();
    }

    private static RSAKey generate() {
        try {
            return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}
