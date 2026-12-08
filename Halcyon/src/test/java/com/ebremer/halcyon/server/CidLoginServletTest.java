package com.ebremer.halcyon.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The label {@link CidLoginServlet} puts on an issuer-first "Sign in with …" button: the provider's
 * host, plus the last path segment (a Keycloak realm's name) when there is one.
 */
class CidLoginServletTest {

    @Test
    void aKeycloakRealmIssuerReadsAsItsHostAndRealm() {
        assertEquals("hellion.bmi.stonybrook.edu (Halcyon)",
                CidLoginServlet.label("https://hellion.bmi.stonybrook.edu/auth/realms/Halcyon"));
        assertEquals("idp.example (Halcyon)", CidLoginServlet.label("https://idp.example/realms/Halcyon/"));
    }

    @Test
    void aBareIssuerReadsAsItsHost() {
        assertEquals("accounts.example", CidLoginServlet.label("https://accounts.example"));
        assertEquals("127.0.0.1", CidLoginServlet.label("http://127.0.0.1:8080"));
    }

    @Test
    void somethingThatIsNotAUriIsShownAsItIs() {
        assertEquals("not a uri", CidLoginServlet.label("not a uri"));
    }
}
