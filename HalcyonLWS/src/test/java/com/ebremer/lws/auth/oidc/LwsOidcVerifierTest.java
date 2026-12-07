package com.ebremer.lws.auth.oidc;

import com.ebremer.lws.auth.AgentContext;
import com.ebremer.lws.auth.InvalidBearerTokenException;
import com.ebremer.lws.auth.PresentedToken;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link LwsOidcVerifier} end to end: a real RS256 ID Token whose CID (served from a loopback
 * server) names the token's issuer as its OpenID Provider verifies to an AgentContext carrying
 * the CID URL; a token with a non-URL {@code sub} is not this verifier's kind; a CID that names a
 * different issuer, an expired token, and one whose {@code aud} does not include its client
 * identifier (lws10-authn-openid, w3c/lws-protocol#315) are rejected.
 */
class LwsOidcVerifierTest {

    private static final String KID = "k1";
    private static final KeyPair RSA = genRsa();

    private final LwsOidcVerifier verifier =
            new LwsOidcVerifier(new LwsOidcSettings(true, Set.of("127.0.0.1")));
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void verifiesAnLwsCredentialToItsCidUrl() throws IOException {
        String base = start(null); // CID names `base` (== iss) as its OpenID Provider
        String sub = base + "/cid";
        String token = mint(base, sub, Date.from(Instant.now().plusSeconds(300)));

        AgentContext ctx = verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null);

        assertEquals(sub, ctx.cidUrl(), "the CID URL sub becomes the authenticated identity");
        assertEquals(base, ctx.issuer());
        assertEquals("client-x", ctx.clientId());
    }

    @Test
    void aNonUrlSubIsNotThisVerifiersKind() {
        String token = mint("https://issuer.example", "urn:uuid:not-a-cid-url",
                Date.from(Instant.now().plusSeconds(300)));
        assertNull(verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null),
                "an opaque sub must fall through to the next verifier, not be rejected");
    }

    @Test
    void rejectsWhenTheCidNamesADifferentIssuer() throws IOException {
        String base = start("https://someone-else.example"); // CID points elsewhere
        String token = mint(base, base + "/cid", Date.from(Instant.now().plusSeconds(300)));
        assertThrows(InvalidBearerTokenException.class,
                () -> verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null));
    }

    @Test
    void rejectsAnExpiredCredential() throws IOException {
        String base = start(null);
        String token = mint(base, base + "/cid", Date.from(Instant.now().minusSeconds(3600)));
        assertThrows(InvalidBearerTokenException.class,
                () -> verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null));
    }

    @Test
    void rejectsACredentialWhoseAudienceOmitsItsClient() throws IOException {
        // "The aud claim MUST include the client identifier" (lws10-authn-openid of 3 December 2026):
        // a token issued to another client, presented under this azp, would act as this client.
        String base = start(null);
        String token = sign(Jwts.builder().issuer(base).subject(base + "/cid").claim("azp", "client-x")
                .audience().add("client-y").add("https://as.example").and());
        InvalidBearerTokenException e = assertThrows(InvalidBearerTokenException.class,
                () -> verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null));
        assertEquals("invalid_token", e.error());
    }

    @Test
    void rejectsACredentialWithAClientAndNoAudience() throws IOException {
        String base = start(null);
        String token = sign(Jwts.builder().issuer(base).subject(base + "/cid").claim("azp", "client-x"));
        assertThrows(InvalidBearerTokenException.class,
                () -> verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null));
    }

    @Test
    void acceptsAnAudienceThatIncludesTheClientAmongOthers() throws IOException {
        // The suite's own example: aud is the client and an authorization server.
        String base = start(null);
        String token = sign(Jwts.builder().issuer(base).subject(base + "/cid").claim("azp", "client-x")
                .audience().add("client-x").add("https://as.example").and());
        assertEquals("client-x",
                verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null).clientId());
    }

    @Test
    void acceptsASingleStringAudienceThatIsTheClient() throws IOException {
        String base = start(null);
        String token = sign(Jwts.builder().issuer(base).subject(base + "/cid").claim("azp", "client-x")
                .audience().single("client-x"));
        assertEquals("client-x",
                verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null).clientId());
    }

    @Test
    void aClientIdClaimIsBoundToTheAudienceToo() throws IOException {
        // With no azp, the client_id claim names the client, and the same rule holds for it.
        String base = start(null);
        String bound = sign(Jwts.builder().issuer(base).subject(base + "/cid").claim("client_id", "client-x")
                .audience().add("client-x").and());
        assertEquals("client-x",
                verifier.tryAuthenticate(PresentedToken.parse("Bearer " + bound), null).clientId());
        String unbound = sign(Jwts.builder().issuer(base).subject(base + "/cid").claim("client_id", "client-x")
                .audience().add("client-y").and());
        assertThrows(InvalidBearerTokenException.class,
                () -> verifier.tryAuthenticate(PresentedToken.parse("Bearer " + unbound), null));
    }

    @Test
    void aCredentialNamingNoClientIsNotBoundToOne() throws IOException {
        // No azp and no client_id: nothing for aud to include. Verified, as before, with no client,
        // so it satisfies no client constraint and the token endpoint will not exchange it.
        String base = start(null);
        String token = sign(Jwts.builder().issuer(base).subject(base + "/cid")
                .audience().add("some-client").and());
        AgentContext ctx = verifier.tryAuthenticate(PresentedToken.parse("Bearer " + token), null);
        assertEquals(base + "/cid", ctx.cidUrl());
        assertNull(ctx.clientId());
    }

    // --- fixtures -------------------------------------------------------------------------

    /** An LWS credential issued to client-x: its {@code azp}, and its {@code aud}. */
    private String mint(String iss, String sub, Date exp) {
        return Jwts.builder()
                .header().keyId(KID).and()
                .issuer(iss).subject(sub).claim("azp", "client-x")
                .audience().add("client-x").and()
                .expiration(exp)
                .signWith(RSA.getPrivate(), Jwts.SIG.RS256)
                .compact();
    }

    /** Signs with the provider's key, expiring in five minutes. */
    private static String sign(io.jsonwebtoken.JwtBuilder b) {
        return b.header().keyId(KID).and()
                .expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(RSA.getPrivate(), Jwts.SIG.RS256)
                .compact();
    }

    /** Serve /cid, discovery and /jwks. The CID's OpenIdProvider endpoint is {@code base} unless overridden. */
    private String start(String cidEndpointOverride) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        String cidEndpoint = cidEndpointOverride != null ? cidEndpointOverride : base;
        String cid = "<" + base + "/cid> <https://www.w3.org/ns/did#service> [ "
                + "a <https://www.w3.org/ns/lws#OpenIdProvider> ; "
                + "<https://www.w3.org/ns/did#serviceEndpoint> <" + cidEndpoint + "> ] .";
        String discovery = "{\"issuer\":\"" + base + "\",\"jwks_uri\":\"" + base + "/jwks\"}";
        String jwks = rsaJwks(KID, (RSAPublicKey) RSA.getPublic());
        server.createContext("/cid", ex -> respond(ex, cid, "text/turtle"));
        server.createContext("/.well-known/openid-configuration", ex -> respond(ex, discovery, "application/json"));
        server.createContext("/jwks", ex -> respond(ex, jwks, "application/json"));
        server.start();
        return base;
    }

    private static void respond(HttpExchange ex, String body, String contentType) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static String rsaJwks(String kid, RSAPublicKey k) {
        return "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"" + kid + "\",\"n\":\""
                + uint(k.getModulus()) + "\",\"e\":\"" + uint(k.getPublicExponent()) + "\"}]}";
    }

    private static String uint(BigInteger bi) {
        byte[] b = bi.toByteArray();
        int i = 0;
        while (i < b.length - 1 && b[i] == 0) {
            i++;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOfRange(b, i, b.length));
    }

    private static KeyPair genRsa() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
