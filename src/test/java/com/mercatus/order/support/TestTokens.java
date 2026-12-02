package com.mercatus.order.support;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jose.jwk.JWKSet;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;

public final class TestTokens {

    public static final String ISSUER = "https://issuer.test/realms/mercatus";
    public static final String CUSTOMER = "CUSTOMER";
    public static final String OPERATOR = "OPERATOR";
    public static final String ADMIN = "ADMIN";
    public static final String SERVICE = "SERVICE";
    public static final String AUDIENCE = "order-service";
    public static final String CUSTOMER_SUBJECT = "00000000-0000-4000-8000-000000000001";
    public static final String OTHER_CUSTOMER_SUBJECT = "00000000-0000-4000-8000-000000000002";
    public static final String OPERATOR_SUBJECT = "00000000-0000-4000-8000-000000000003";
    public static final String ADMIN_SUBJECT = "00000000-0000-4000-8000-000000000004";
    public static final String SERVICE_SUBJECT = "00000000-0000-4000-8000-000000000005";

    private static final RSAKey KEY = generateKey();
    private static final RSAKey UNKNOWN_KEY = generateKey();
    private static final HttpServer JWKS_SERVER = startJwksServer(KEY);

    private TestTokens() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", TestTokens::jwkSetUri);
    }

    public static String[] arguments() {
        return new String[] {
                "--spring.security.oauth2.resourceserver.jwt.issuer-uri=" + ISSUER,
                "--spring.security.oauth2.resourceserver.jwt.jwk-set-uri=" + jwkSetUri()};
    }

    public static String jwkSetUri() {
        return "http://localhost:" + JWKS_SERVER.getAddress().getPort() + "/certs";
    }

    public static String bearer(String token) {
        return "Bearer " + token;
    }

    public static String forRole(String role) {
        return switch (role) {
            case ADMIN -> forSubject(ADMIN_SUBJECT, "admin@mercatus.test", ADMIN, OPERATOR);
            case OPERATOR -> forSubject(OPERATOR_SUBJECT, "operator@mercatus.test", OPERATOR);
            case SERVICE -> forSubject(SERVICE_SUBJECT, null, SERVICE);
            default -> forSubject(CUSTOMER_SUBJECT, "customer@mercatus.test", role);
        };
    }

    public static String otherCustomer() {
        return forSubject(OTHER_CUSTOMER_SUBJECT, "other@mercatus.test", CUSTOMER);
    }

    public static String forSubject(String subject, String email, String... roles) {
        return sign(KEY, claims(ISSUER, Instant.now().plus(Duration.ofHours(1)), subject, email, roles));
    }

    public static String customer() {
        return forRole(CUSTOMER);
    }

    public static String operator() {
        return forRole(OPERATOR);
    }

    public static String admin() {
        return forRole(ADMIN);
    }

    public static String service() {
        return forRole(SERVICE);
    }

    public static String withRoles(String... roles) {
        return forSubject(UUID.randomUUID().toString(), null, roles);
    }

    public static String expired() {
        return sign(KEY, anyoneClaims(ISSUER, Instant.now().minus(Duration.ofMinutes(5)), ADMIN, OPERATOR));
    }

    public static String wrongIssuer() {
        return sign(KEY, anyoneClaims("https://other-issuer.test/realms/mercatus",
                Instant.now().plus(Duration.ofHours(1)), ADMIN, OPERATOR));
    }

    public static String signedByUnknownKey() {
        return sign(UNKNOWN_KEY, anyoneClaims(ISSUER, Instant.now().plus(Duration.ofHours(1)), ADMIN, OPERATOR));
    }

    public static String withAudience(String... audiences) {
        return sign(KEY, audience(anyoneClaims(ISSUER, Instant.now().plus(Duration.ofHours(1)), OPERATOR),
                List.of(audiences)));
    }

    public static String withoutAudience() {
        return sign(KEY, audience(anyoneClaims(ISSUER, Instant.now().plus(Duration.ofHours(1)), OPERATOR),
                List.of()));
    }

    public static String malformed() {
        return "not-a-jwt";
    }

    private static JWTClaimsSet anyoneClaims(String issuer, Instant expiresAt, String... roles) {
        return claims(issuer, expiresAt, UUID.randomUUID().toString(), null, roles);
    }

    private static JWTClaimsSet claims(String issuer, Instant expiresAt, String subject, String email,
            String... roles) {
        Instant issuedAt = expiresAt.isAfter(Instant.now())
                ? Instant.now().minus(Duration.ofMinutes(1))
                : expiresAt.minus(Duration.ofMinutes(10));
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(subject)
                .audience(AUDIENCE)
                .issueTime(Date.from(issuedAt))
                .notBeforeTime(Date.from(issuedAt))
                .expirationTime(Date.from(expiresAt))
                .claim("realm_access", Map.of("roles", List.of(roles)));
        if (email != null) {
            builder.claim("email", email);
        }
        return builder.build();
    }

    private static JWTClaimsSet audience(JWTClaimsSet claims, List<String> audiences) {
        return new JWTClaimsSet.Builder(claims).audience(audiences).build();
    }

    private static String sign(RSAKey key, JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                    claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static RSAKey generateKey() {
        try {
            return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
        } catch (JOSEException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static HttpServer startJwksServer(RSAKey key) {
        byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/certs", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
