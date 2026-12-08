package com.ebremer.halcyon.server;

import com.ebremer.lws.auth.oidc.CidOidcLogin;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code GET /cid-login} (and its deprecated alias {@code /webid-login}) — the interactive CID URL
 * login entry point (Option B).
 *
 * <p>With a {@code cid} parameter (or the deprecated {@code webid}) it discovers the OpenID Provider
 * that CID document names, stashes the PKCE/state in the session, and redirects the browser to the OP.
 * With an {@code issuer} parameter instead — one of the providers {@code :AllowedIssuer} names — it
 * starts the same flow at that provider with no CID URL (issuer-first): someone whose CID URL does not
 * exist until their first sign-in there, or who cannot know it, signs in and the callback learns it
 * from the ID Token. With neither it serves a minimal page offering both.
 * Anonymous by design (not in {@code URLControl.getSecuredURLs()}); off unless {@code lws-oidc.json}
 * enables it. The existing Keycloak login is untouched.
 */
public class CidLoginServlet extends HttpServlet {

    private static final Logger logger = LoggerFactory.getLogger(CidLoginServlet.class);

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!CidLogin.enabled()) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND, "CID URL login is not enabled");
            return;
        }
        String cidUrl = request.getParameter("cid");
        if (cidUrl == null || cidUrl.isBlank()) {
            cidUrl = request.getParameter("webid"); // the pre-rename parameter, still accepted
        }
        String issuer = request.getParameter("issuer");
        if ((cidUrl == null || cidUrl.isBlank()) && (issuer == null || issuer.isBlank())) {
            serveForm(response, CidLogin.issuerLogins());
            return;
        }
        boolean issuerFirst = cidUrl == null || cidUrl.isBlank();
        try {
            CidOidcLogin.Redirect redirect = issuerFirst
                    ? CidLogin.flow().beginAtIssuer(issuer.trim())
                    : CidLogin.flow().begin(cidUrl.trim());
            request.getSession(true).setAttribute(CidLogin.PENDING, redirect.pending());
            response.sendRedirect(redirect.authorizationUrl());
        } catch (CidOidcLogin.CidLoginException e) {
            logger.warn("CID URL login could not start for {}: {}", issuerFirst ? issuer : cidUrl, e.getMessage());
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "CID URL login failed: " + e.getMessage());
        }
    }

    private static void serveForm(HttpServletResponse response, List<String> issuers) throws IOException {
        response.setContentType("text/html");
        response.setCharacterEncoding("UTF-8");
        StringBuilder providers = new StringBuilder();
        if (!issuers.isEmpty()) {
            providers.append("<h2>Sign in</h2>\n");
            for (String issuer : issuers) {
                providers.append("""
                        <form method="get" action="/cid-login" style="margin:.5em 0">
                          <input type="hidden" name="issuer" value="%s">
                          <button type="submit" style="padding:.5em 1em">Sign in with %s</button>
                        </form>
                        """.formatted(html(issuer), html(label(issuer))));
            }
            providers.append("""
                    <p>New here? Signing in creates your account at that provider, which may offer
                    further ways in, such as your own institution's sign-in. Your CID URL is then shown
                    on your account page.</p>
                    """);
        }
        String heading = issuers.isEmpty() ? "Log in with your CID URL" : "Or log in with your CID URL";
        response.getWriter().write("""
                <!doctype html><html><head><meta charset="utf-8"><title>%s</title></head>
                <body style="font-family:sans-serif;max-width:40em;margin:3em auto">
                %s<h2>%s</h2>
                <form method="get" action="/cid-login">
                  <input type="text" name="cid" size="50" %s
                         placeholder="https://you.example/profile#me"
                         style="padding:.5em;width:100%%;box-sizing:border-box">
                  <p><button type="submit" style="padding:.5em 1em">Continue</button></p>
                </form>
                <p>You'll be sent to the OpenID Provider your CID document names, then back here.</p>
                </body></html>
                """.formatted(issuers.isEmpty() ? "Log in with your CID URL" : "Sign in",
                        providers, heading, issuers.isEmpty() ? "autofocus" : ""));
    }

    /**
     * A provider's button label: its host, and the last segment of its path when it has one — a
     * Keycloak realm issuer {@code https://idp.example/auth/realms/Halcyon} reads
     * {@code idp.example (Halcyon)}.
     */
    static String label(String issuer) {
        try {
            URI u = URI.create(issuer);
            String host = u.getHost() == null ? issuer : u.getHost();
            String path = u.getPath() == null ? "" : u.getPath().replaceAll("/+$", "");
            int slash = path.lastIndexOf('/');
            String last = slash >= 0 ? path.substring(slash + 1) : path;
            return last.isEmpty() ? host : host + " (" + last + ")";
        } catch (IllegalArgumentException e) {
            return issuer;
        }
    }

    private static String html(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
