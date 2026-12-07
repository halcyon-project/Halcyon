# Implemented Specifications

Standards, RFCs, and other named specifications that the **Halcyon Project** implements — in full or in
part — across its **six** reactor modules:

| Module | Role |
|---|---|
| `jena-permissions` | In-house Apache Jena fork (upstream deprecated & removed the module in Jena 6.x): a triple/graph-level authorization engine that enforces access control by rewriting SPARQL algebra. |
| `halcyon-core` | Digital-pathology core: medical-imaging file readers, RDF metadata extraction, and the shared vocabulary/namespace classes. |
| `HalcyonLWS` | A standalone, conformant **W3C Linked Web Storage** protocol server (`lws10-core` / `lws10-index` / `lws10-notifications-webhook`) with an embedded LWS authorization server and its own OpenID Connect / CID authentication stack. |
| `HalcyonLWS-S3` | An **Amazon S3** (and S3-compatible) `ContentStore` backend that plugs into the `HalcyonLWS` storage SPI (AWS SDK v2). |
| `HalcyonMCP` | A **Model Context Protocol** server: a Streamable-HTTP `/mcp` endpoint (Spring AI) that exposes Halcyon's data as agent tools, each acting as the caller. |
| `Halcyon` | The Spring Boot web application: Wicket UI, SPARQL endpoint, authentication, servlet host, and the LWS Storage UI (an LWS *client*). |

Many of these standards are realized through well-known libraries (Apache Jena / Fuseki for RDF & SPARQL;
dcm4che + TwelveMonkeys + the cygnus ImageIO plug-ins for imaging; `pac4j-oidc` + `jjwt` plus a bespoke
LWS OpenID Connect (CID) + Dynamic-Client-Registration stack for auth; the Spring AI MCP SDK for MCP; AWS SDK v2
for S3; Jetty for HTTP/TLS; Titanium for JSON-LD); where that is the case it is noted. The OpenID Provider
itself is **Keycloak** — external to this codebase, reverse-proxied at `/auth` with its realm config
bundled — so Halcyon implements only the *relying-party* / *resource-server* / *login-client* sides.

**Coverage:** ● full (the parts the project needs are implemented and functional) · ◐ partial (a
subset — e.g. read-only, one profile, or client-of) · ○ vocabulary / reference only, or present-but-inactive.

> _Compiled 2026-07-23 for git branch `next` by scanning the source for RFC/spec citations, RDF
> vocabulary namespaces (`NS = "http…"`), spec URLs, and declared `pom.xml` dependencies across all six
> modules. Third-party bundled JavaScript (three.js, moment.js, YASGUI, dwv, rhino3dm, fflate) is excluded
> except where it is the delivery vehicle for a standard the app itself exposes._
>
> _Revised 2026-09-22: the LWS, authentication and CID rows were brought in line with the LWS editor's
> drafts of 21 September 2026 (`w3c/lws-protocol` @ `3ddc642`), which added the authorization framework
> this module now implements. See [`docs/lws/conformance.md`](docs/lws/conformance.md)._
>
> _Revised 2026-09-30: re-checked against the drafts as of 28 September 2026 (`w3c/lws-protocol` @
> `9b03b32`) — no normative change since `3ddc642` — and against the core test suite the README now
> links (`lws-contrib/lws-test-suite` @ `b8cb134`), which HalcyonLWS now runs. Conditional writes follow
> #228: optional, `412` when a sent precondition fails._
>
> _Revised 2026-10-05: brought to the drafts of 5 October 2026 (`w3c/lws-protocol` @ `ef02548`, published
> as `WD-lws10-core-20261005`), whose one change, #255, makes JSON Patch the required patch format in
> place of JSON Merge Patch. Linksets now take it; both formats are accepted._
>
> _Revised 2026-10-19: brought to the drafts of 19 October 2026 (`w3c/lws-protocol` @ `9a08ff6`, published
> as `WD-lws10-core-20261019`): authorization-server discovery by RFC 9728 protected resource metadata
> (#256), the LWS profile for container representations (#253), and moving resources between containers
> (#237)._
>
> _Revised 2026-11-09: checked against the drafts of 9 November 2026 (`w3c/lws-protocol` @ `db64f56`,
> published as `WD-lws10-core-20261109`). Their one normative change, #263 (a create in a container that
> does not exist is *Target Not Found*, `404`), needed no code; the disk mirror's creating `PUT` is now
> recorded as a divergence._
>
> _Revised 2026-12-01: brought to the specifications as they stood on 30 November 2026
> (`w3c/lws-protocol` @ `81768d3`, core `WD-lws10-core-20261123` and the new LWS OAuth Profile): every LWS
> document is JSON-LD in the LWS profile instead of `application/lws+json` (#307), the storage description
> is `application/cid` (#306), and a container member describes its `representations` (#277); the earlier
> drafts' media types are still answered to clients that ask for them._
>
> _Revised 2026-12-07: brought to the specifications of 3 December 2026 (`w3c/lws-protocol` @ `c301ba4`,
> core `WD-lws10-core-20261203` and the OpenID Connect suite's WD of the same day): an ID Token's `aud`
> MUST include its client identifier (#315), now checked by the verifier and by the CID URL login; an
> authorization server MUST support, and list, the `https` subject identifier type (#312), which it
> already did; and core's Access Requests and Grants moved, unchanged, into the LWS Access Requests and
> Grants and the LWS ODRL Access Profile (#310)._

---

## W3C Linked Web Storage (LWS) Protocol

`HalcyonLWS` is a conformant LWS server (`pom.xml` description: *"lws10-core, lws10-index,
lws10-notifications-webhook"*); the `Halcyon` web app is an LWS *client* (the Storage UI,
`com.ebremer.halcyon.lws.*`).

The LWS drafts are unofficial proposals and they move. The revision the code follows —
[`w3c/lws-protocol`](https://github.com/w3c/lws-protocol) @ `c301ba4`, **3 December 2026** — together
with every deliberate divergence from it, and how the
[LWS 1.0 test suite](https://github.com/lws-contrib/lws-test-suite) fares against it, is recorded in
[`docs/lws/conformance.md`](docs/lws/conformance.md).

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| [LWS 1.0 Core](https://w3c.github.io/lws-protocol/lws10-core/) | ● | HalcyonLWS | Data resources & containers; `GET`/`HEAD`/`OPTIONS`/`POST`/`PUT`/`PATCH`/`DELETE`/`QUERY`; content negotiation; conditional requests; byte ranges; keyset pagination; the storage description as a CID document; linksets (`.meta`) & access-control resources (`.acr`); the `lws#storage` discovery link. `LwsServlet`, `capability/*`. |
| **[LWS OAuth Profile](https://w3c.github.io/lws-protocol/lws10-oauth/) — the authorization framework** (core's until 23 November 2026) | ● | HalcyonLWS | An embedded OAuth 2.0 authorization server: RFC 8414 metadata at `/.well-known/lws-configuration`, RFC 8693 token exchange, RFC 9068 `at+jwt` access tokens, and storage-side validation (`aud` includes the storage). Discovery by RFC 9728: every `401` carries `resource_metadata` and the `lws#storage` link, and each storage serves its protected resource metadata (`as_uri`/`realm` kept behind `:LWSLegacyChallenge`). `oauth/*`, `auth/AccessTokenValidator`, `auth/BearerTokenValidator`. |
| [LWS 1.0 Notifications (webhook)](https://w3c.github.io/lws-protocol/lws10-notifications-webhook/) | ● | HalcyonLWS | Webhook subscriptions with signed delivery (RFC 9421), `keyid` a resolvable `{storage}#{thumbprint}` URL; the notification data model itself is lws10-core. `notify/Notifications`, `notify/HttpMessageSignatures`. |
| [LWS 1.0 Search and Type Index](https://w3c.github.io/lws-protocol/lws10-index/) | ● | HalcyonLWS | Type Index (`GET`) + Type Search over the HTTP `QUERY` method only, authorization-filtered by construction; page links carry a sealed filter. |
| [LWS 1.0 Authentication Suite: OpenID Connect](https://w3c.github.io/lws-protocol/lws10-authn-openid/) | ● | HalcyonLWS | An ID Token as an authentication credential: `sub` dereferenced to a controlled identifier document that names `iss` as its `lws:OpenIdProvider`, `azp` as the client identifier, which `aud` must include (#315). Exchangeable at the token endpoint, and (optionally) presentable directly. `auth/oidc/*`. |
| [LWS 1.0 Authentication Suite: Self-signed Identity using Controlled Identifiers](https://w3c.github.io/lws-protocol/lws10-authn-ssi-cid/) | ● | HalcyonLWS | A JWT the subject signs itself (`sub` = `iss` = `client_id`), subject token type `...:jwt`: the subject dereferenced to its controlled identifier document (HTTPS fetched and SSRF-checked, `did:web` from its HTTPS URL, `did:key` derived locally), the `kid` selecting an `authentication` method (`JsonWebKey` or `Multikey`, not revoked or expired), `aud` naming the authorization server (or the storage, when presented directly). `auth/cid/*`. |
| [LWS Access Requests and Grants](https://w3c.github.io/lws-protocol/lws10-access/) and [LWS ODRL Access Profile](https://w3c.github.io/lws-protocol/lws10-odrl-profile/) (core's until 3 December 2026, #310) | ◐ | HalcyonLWS | ODRL access requests and grants that install/remove real policies — an ODRL `Agreement` under the default ODRL access control, an ACP node under ACP — with the target matcher checked and every access-profile constraint enforced (`purpose` fails closed). `sharing/AccessSharing`. |
| LWS JSON-LD in the LWS profile (`application/ld+json; profile="https://www.w3.org/ns/lws/v1"`, #307) and `application/cid` representations (and the earlier drafts' `application/lws+json`, `application/lws+cid`) | ● | HalcyonLWS | Native (no runtime `@context` fetch — the normative context URI is not yet published, which lws10-core also advises against relying on). Containers also in the **LWS profile** (#253) as Turtle, N-Triples, N-Quads and TriG: the JSON-LD read with the bundled Working Group context, so isomorphic by construction. `json/LwsJson`, `json/LwsRdf`, `http/Negotiation`, `vocab/Terms`. |
| LWS ContentStore SPI (S3 backend) | ◐ | HalcyonLWS-S3 | An out-of-tree `ContentStoreProvider` implementation; in-house SPI, not a public standard. `S3ContentStoreProvider`. |

---

## HTTP & Web (IETF)

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| RFC 9110 — HTTP Semantics | ● | HalcyonLWS, Halcyon | Methods, status codes, conditional/precedence & cacheability rules; Jetty transport. |
| RFC 9112 — HTTP/1.1 | ● | Halcyon | Jetty. |
| RFC 9113 — HTTP/2 | ● | Halcyon | Enabled (`server.http2.enabled: true` in `defaultapplication.yml`; `jetty-http2-server`; HPACK). |
| RFC 7301 — TLS ALPN | ● | Halcyon | `h2` negotiation (`jetty-alpn-java-server`, `jetty-alpn-conscrypt-server`). |
| RFC 9114 / RFC 9000 — HTTP/3 & QUIC | ○ | Halcyon | `jetty-http3-server` is on the classpath, but the `HTTP3ServerConnector` in `JettyConfiguration` is **commented out** — not served. |
| RFC 7232 — Conditional Requests | ● | HalcyonLWS | Strong `ETag`, `If-Match`/`If-None-Match`/`If-Modified-Since`; writes evaluated per RFC 9110 §13.2.2 — compare-and-swap (`412`), unconditional allowed (`428` only on an ACR write). `http/Preconditions`. |
| RFC 7233 — Range Requests | ● | HalcyonLWS | Single and multiple byte ranges (`206`, `multipart/byteranges`, `416`). |
| RFC 5789 — PATCH | ● | HalcyonLWS | `PATCH` on data resources and linksets; `Accept-Patch`. |
| RFC 6902 — JSON Patch | ● | HalcyonLWS | The required patch format since w3c/lws-protocol#255 (`application/json-patch+json`), on JSON data resources and linksets (add/remove/replace/move/copy/test), applied via `Json.createPatch`; a failed op rejects the whole patch (409), a malformed one is a 400. `LwsServlet.applyPatch`, `LwsServlet.patchLinkset`, `json/LinksetJson.userLinks`, `JsonPatchTest`. |
| RFC 7396 — JSON Merge Patch | ● | HalcyonLWS | `application/merge-patch+json`, the required format before #255 (which cited RFC 7386, obsoleted by RFC 7396), still accepted on JSON data resources and linksets. `LwsServlet`, `json/LinksetJson`. |
| RFC 7240 — Prefer | ◐ | HalcyonLWS | `Prefer: set-linkset` on writes. |
| RFC 8288 — Web Linking | ● | HalcyonLWS | `Link` headers (`up`, `linkset`, `acl`, `type`, pagination, storage description); parsed & emitted. `http/LinkHeader`, `client/LwsClient`. |
| RFC 9264 — Linkset (`application/linkset+json`) | ● | HalcyonLWS | A resource's metadata as a linkset document at `{resource}.meta`. `json/LinksetJson`, `http/Target`. |
| RFC 9457 — Problem Details for HTTP APIs | ● | HalcyonLWS, Halcyon, HalcyonMCP | `application/problem+json` error bodies (server-side in HalcyonLWS; rendered client-side in the Storage UI and MCP tools). `http/Problem`. |
| **RFC 9530 — Digest Fields** | ● | HalcyonLWS | `Content-Digest`/`Repr-Digest` (sha-256, sha-512), `Want-*` negotiation, inbound verification; advertised as a storage capability. `http/DigestFields` (committed `b9f3650`), wired into `LwsServlet`, advertised in `LwsJson`. |
| RFC 10008 — HTTP QUERY method | ◐ | HalcyonLWS, Halcyon | Server dispatches `QUERY` for Type Search — the only form the service accepts — and for the SPARQL 1.2 Protocol query operation; `Accept-Query` advertises the filter format; the LWS client issues it. `LwsServlet`, `BeakGraphQueryCapability`. |
| RFC 6839 — Media-type structured-syntax suffixes (`+json`) | ◐ | HalcyonLWS | Suffix-aware media-type handling. `http/MediaTypes`. |
| RFC 1123 — HTTP-date | ● | HalcyonLWS | `Last-Modified` / `If-Modified-Since` formatting. |
| RFC 3986 — URI | ◐ | HalcyonLWS | Slug/percent-encoding & unreserved-character handling. `store/naming/Slugs`. |
| CORS (WHATWG Fetch) | ◐ | Halcyon | Cross-origin headers on the Fuseki/Keycloak proxy servlets (`smiley-http-proxy-servlet`). |
| Server-Sent Events (HTML5) | ◐ | HalcyonMCP | MCP Streamable-HTTP responses are SSE-framed. |
| Jakarta Servlet | ● | HalcyonLWS, Halcyon | Raw servlets (required because Spring's `RequestMethod` enum has no `QUERY`). |

---

## Authentication & Identity

The default OpenID Provider is Keycloak (external; realm config bundled and reverse-proxied at `/auth`).
Halcyon implements the relying-party, resource-server, and CID-URL-login-client sides — a **fuller** stack than
a plain bearer check: OIDC discovery, dynamic client registration, PKCE, refresh, and JWKS rotation.

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| OpenID Connect Core 1.0 | ● | Halcyon, HalcyonLWS, HalcyonMCP | RP login via `pac4j-oidc` + `KeycloakOidcConfiguration` (`Halcyon`); an interactive **CID URL** Authorization-Code login (`auth/oidc/CidOidcLogin`); bearer resource-server validation with nonce/issuer/exp/audience checks (`auth/oidc/LwsOidcVerifier`, `auth/BearerTokenVerifier`); §3.1.3.7's `aud` ∋ client (and `azp`) on the CID URL login's ID Token, and `aud` ∋ `azp` on a presented LWS credential. |
| OpenID Connect Discovery 1.0 | ● | HalcyonLWS, HalcyonMCP | `/.well-known/openid-configuration` fetch with issuer self-consistency check; `kid`-keyed JWKS cache with rotation. `auth/oidc/OidcDiscovery`, `auth/oidc/OidcKeys`, `auth/JwksCache`. |
| **RFC 8693 — OAuth 2.0 Token Exchange** | ● | HalcyonLWS | The grant lws10-oauth requires of an LWS authorization server: an authentication credential as `subject_token`, a storage as `resource`, an access token out. `oauth/TokenExchange`, `oauth/TokenEndpointServlet`. |
| **RFC 9068 — JWT Profile for OAuth 2.0 Access Tokens** | ● | HalcyonLWS | Issued `typ: at+jwt`, `ES256`, with every claim lws10-oauth makes REQUIRED; validated on presentation. `oauth/AccessTokenKeys`, `auth/AccessTokenValidator`. |
| **RFC 8414 — OAuth 2.0 Authorization Server Metadata** | ● | HalcyonLWS | Served at `/.well-known/lws-configuration` (the path lws10-oauth fixes), with the LWS-specific `subject_token_types_supported` and `subject_identifier_types_supported` (`https` always, and first: an LWS authorization server MUST support it, #312). `oauth/AuthorizationServerMetadataServlet`. |
| OpenID Connect / OAuth 2.0 Dynamic Client Registration (RFC 7591) | ● | HalcyonLWS | Registers a public client (PKCE, `token_endpoint_auth_method: none`, code grant) at the OP a user's CID document names; caches `client_id` per issuer. `auth/oidc/DynamicClientRegistrar`. |
| RFC 7636 — PKCE | ● | HalcyonLWS, Halcyon | `code_challenge`/`code_verifier`, `code_challenge_method=S256`, on every Authorization-Code flow. `auth/oidc/CidOidcLogin`, `server/CidLoginServlet`; Keycloak realm pins `pkce.code.challenge.method: S256`. |
| RFC 6749 — OAuth 2.0 | ● | HalcyonLWS, Halcyon | Authorization-Code grant + refresh-token grant (`§6`); `state` (CSRF) & `nonce` (replay) defenses. `auth/oidc/CidOidcLogin`. |
| RFC 6750 — OAuth 2.0 Bearer Token Usage | ● | HalcyonLWS, HalcyonMCP, Halcyon | `Authorization: Bearer`; `WWW-Authenticate` challenge with `error=` / `resource_metadata` semantics; no `error` code when nothing presented. `auth/InvalidBearerTokenException`, `mcp/McpBearerAuth`. |
| RFC 9728 — OAuth 2.0 Protected Resource Metadata | ● | HalcyonLWS, HalcyonMCP, Halcyon | Served anonymously for every LWS storage at `/.well-known/oauth-protected-resource{storage path}/…` (lws10-core since #256: `authorization_servers` REQUIRED, `resource` the URL requested) and for MCP at `/.well-known/oauth-protected-resource/mcp`; every 401 challenge points clients at it with `resource_metadata`. `oauth/ProtectedResourceMetadataServlet`, `server/LwsStorageConfiguration`, `mcp/HalcyonMcpAutoConfiguration`, `server/URLControl`. |
| RFC 7519 — JSON Web Token (JWT) | ● | HalcyonLWS, HalcyonMCP, Halcyon | Parse/validate access & ID tokens (`jjwt` 0.13). |
| RFC 7515 — JSON Web Signature (JWS) | ● | HalcyonLWS, Halcyon | Token signature verification (RS256/ES256). |
| RFC 7517 — JSON Web Key / JWK Set | ● | HalcyonLWS, Halcyon | Consume the realm/OP JWKS (`kid`-aware, rotation) to obtain signing keys. `auth/oidc/OidcKeys`, `auth/JwksCache`, `fuseki/shiro/KeycloakPublicKeyFetcher`. |
| RFC 7638 — JWK Thumbprint | ● | HalcyonLWS | The `kid` of both published keys — the webhook signing key and the access-token signing key — is the canonical JWK thumbprint. `auth/EcJwk`. |
| RFC 9421 — HTTP Message Signatures | ● | HalcyonLWS | Signs outbound webhook deliveries (ECDSA P-256 / `ES256`); key published in the storage description. |
| Solid-OIDC (WebID-OIDC profile) | ◐ | HalcyonLWS, Halcyon | Interop only. Login binds a typed **CID URL** to the OP its controlled identifier document names as `lws:OpenIdProvider` (the LWS mechanism; `solid:oidcIssuer` is not read), and accepts an ID Token that asserts that CID URL as `sub` or as the Solid-OIDC `webid` claim. An LWS profile ported from the `lws-authn` Keycloak extension. `auth/oidc/CidOidcLogin`, `auth/oidc/CidResolver`. |
| WebID | ◐ | HalcyonLWS, Halcyon | Interop only. Agent identity is a URI (a CID URL under LWS), the identifier used in WAC/ACP policies; a Solid `webid` claim is honoured, and a WebID profile is read only as a CID document. |
| W3C Controlled Identifiers 1.0 (CID) | ◐ | HalcyonLWS | Two roles: the **storage description is a CID document** (`application/cid`, `@context [cid/v1, lws/v1]`, `verificationMethod` + `authentication`), and CID URL→OP resolution reads a subject's `service` / `serviceEndpoint` of type `lws:OpenIdProvider` (Turtle/JSON-LD/RDF-XML). `json/LwsJson`, `auth/oidc/CidResolver`. |
| W3C Verifiable Credentials (data model) | ○ | HalcyonLWS | Only as an ACP matcher attribute (`acp:vc`) — VC identifiers usable when scoping a policy. `vocab/ACP`. |
| SSRF-hardened outbound fetch | ◐ | HalcyonLWS | Every discovery/registration/CID fetch is guarded (private/loopback/CGN ranges refused, no redirects). *In-house control.* `auth/oidc/SsrfGuard`. |

_**Not a login path here:** SAML — see *Notably NOT implemented*._

---

## Access Control & Authorization

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| W3C Web Access Control (WAC / `acl:`) | ● | Halcyon, HalcyonLWS | `acl:accessTo`/`acl:mode`/`acl:agent` enforced at SPARQL-query time; modes `acl:Read`/`Append`/`Write`/`Control`. `data/WACSecurityEvaluator`, `data/SecuredDatasetGraph`, `ns/WAC`. |
| Solid Access Control Policy (ACP, `acp:`) | ● | HalcyonLWS | One of the LWS server's two authorization models (policies, matchers, ACRs), with `:LWSAccessControl "acp"`; its `acp:AuthenticatedAgent`/`CreatorAgent`/`OwnerAgent` are also party collections in ODRL policies. `acp/AcpEngine`, `vocab/ACP`. |
| ODRL 2.2 (Information Model, Vocabulary) and the LWS ODRL access profile (`odrl-profile` proposal) | ◐ | HalcyonLWS | The LWS server's default authorization model: policies with permissions and prohibitions, single-asset and asset-collection targets with refinements, constraints (and/or/xone), the conflict strategy and `includedIn`, evaluated by `odrl/OdrlEngine` and filtering SPARQL through `jena-permissions`; access requests/grants in the `odrl:` namespace. Duties, refined parties and actions, and policy inheritance are refused. `odrl/*`, `sharing/AccessSharing`. |
| jena-permissions Security Evaluator | ● | jena-permissions | Graph- and triple-level CRUD authorization via SPARQL algebra rewriting, fail-closed. *In-house SPI, not a public standard.* `SecurityEvaluator`, `query/rewriter/OpRewriter`. |

---

## RDF & Semantic Web

Backed by Apache Jena (6.1.0) across all modules.

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| RDF 1.1 (data model) | ● | all | |
| RDF 1.1 Turtle | ● | all | Read & write. |
| JSON-LD 1.1 | ● | halcyon-core, Halcyon, HalcyonLWS | Titanium JSON-LD (expand/frame); HalcyonLWS reads a container's JSON-LD with the bundled LWS context (the LWS profile) and maps its other documents to RDF by hand, never fetching a context. |
| RDF/XML | ● | halcyon-core, HalcyonLWS | Read & write (incl. XMP packets; CID documents). |
| N-Triples / N-Quads, TriG | ● | halcyon-core, HalcyonLWS | Via Jena RIOT. |
| RDF Schema (RDFS) | ○ | Halcyon, halcyon-core | Vocabulary + RDF container/collection model. |
| OWL 2 | ○ | Halcyon | Vocabulary (`owl:` in assembler/test configs). |
| W3C SHACL | ● | halcyon-core, Halcyon | Shape authoring + validation (`geosparqlshacl.ttl`, `vandegraph/shapes.ttl`); SHACL-driven forms in the UI (via the `vandegraph` dependency). `lib/shacl/GeoSPARQL`. |
| W3C PROV-O | ○ | halcyon-core, Halcyon | Provenance vocabulary. `ns/PROVO`. |
| W3C RDF Data Cube (QB) | ○ | halcyon-core | Vocabulary. `ns/QB`. |
| W3C ActivityStreams 2.0 | ◐ | HalcyonLWS | Notification activities (`Create`/`Update`/`Delete`/`Move`) and the JSON-LD terms `totalItems`/`mediaType`/`modified`. `vocab/AS`. |
| schema.org | ○–◐ | all | Widely used (`schema:ImageObject`, `schema:size`, `schema:validFrom`/`expires`, `schema:name`). |
| DCMI Metadata Terms (Dublin Core) | ○ | halcyon-core | `dc:` / `dcterms:` (IIIF context, GeoSPARQL SHACL). |
| FOAF | ○ | halcyon-core, HalcyonLWS | `foaf:Agent` (the ODRL profile's public party, and the ACP public agent), `foaf:` in IIIF context. |
| W3C EXIF RDF vocabulary | ○ | halcyon-core, Halcyon | Image width/height/resolution as RDF. `ns/EXIF`. |
| W3C Solid terms (`solid:`) | ○ | halcyon-core | Vocabulary. `ns/SOLID`. |
| XSD Datatypes | ○ | all | Typed literals. |
| Others (vocabulary only) | ○ | halcyon-core | W3C POSIX `stat:`, W3C `reg:` assignments, IANA media-types namespace, DASH (SHACL UI), LoC crypto-hash-function vocabulary. `ns/STAT`, `ns/REG`, `ns/IANA`, `ns/DASH`, `ns/LOC`. |

### SPARQL

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| SPARQL 1.1 Query | ● | jena-permissions, halcyon-core, Halcyon | Query engine (Jena ARQ); `jena-permissions` rewrites the algebra to enforce access control. |
| SPARQL 1.1 Update | ● | halcyon-core, Halcyon | Via Jena/Fuseki. |
| SPARQL 1.1 / 1.2 Protocol | ● | Halcyon, HalcyonLWS | A served endpoint (Fuseki) with a YASGUI/YASQE UI; the `QUERY` method binds the SPARQL 1.2 Protocol query operation. `server/LwsSparqlServlet`, `BeakGraphQueryCapability`. |
| SPARQL 1.1 Service Description | ◐ / ○ | halcyon-core, HalcyonLWS | `sd:` vocabulary; the LWS storage description advertises its SPARQL endpoint as an `sd:Service`. `ns/SD`. |

---

## Geospatial (OGC)

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| OGC GeoSPARQL 1.1 | ◐ | halcyon-core | Feature collections, `geo:asWKT`/`geo:wktLiteral`, SHACL targets. `ns/GEO`, `lib/GeoSPARQL/FeatureCollection`, `geosparqlshacl.ttl`. |
| OGC Simple Features / WKT (ISO 19125) | ◐ | halcyon-core | WKT parse + geometry ops via JTS (intersect, concave/convex hull, perimeter). |
| GeoJSON / GeoJSON-LD 1.1 | ○ | halcyon-core | Vocabulary/context. `ns/GEOJSON`. |

---

## Imaging & Medical

Read/decode (no encoders) unless noted; headers are lifted into RDF. Readers live in
`halcyon-core/…/filereaders/`.

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| DICOM (NEMA PS3), incl. VL Whole Slide Microscopy | ◐ | halcyon-core, Halcyon | Read WSM slides, header → RDF, frame decode (dcm4che + OpenCV codec + `dcm2rdf`); DICOMweb viewing in the UI (`gui/DICOM`, dwv.js). `DICOMImageReader`. |
| SNOMED CT | ◐ | halcyon-core | Concept IRIs (`http://snomed.info/id/…`) as classification vocabulary. `ns/SNO`. |
| TIFF 6.0 / BigTIFF | ◐ | halcyon-core | Pyramidal read (TwelveMonkeys `imageio-tiff`). `TiffImageReader`. |
| ISO/IEC 15444 — JPEG 2000 | ◐ | halcyon-core | Codestream/`.jp2` decode (also Aperio tiles, DICOM frames). `JPEG2000ImageReader`, cygnus `jpeg2000`. |
| ISO/IEC 18181 — JPEG XL | ◐ | halcyon-core | `.jxl` decode. `JPEGXLImageReader`, cygnus `jpegxl`. |
| ISO/IEC 10918 — JPEG | ◐ | halcyon-core | Baseline JPEG (e.g. NDPI restart-interval tiles). |
| Aperio SVS (Leica) | ◐ | halcyon-core | Vendor whole-slide read (TIFF-based). `SVSImageReader`, cygnus `svs`. |
| Hamamatsu NDPI | ◐ | halcyon-core | Vendor whole-slide read. `NDPIImageReader`, cygnus `ndpi`. |
| Adobe Photoshop PSD/PSB | ◐ | halcyon-core | Large Document Format read (TwelveMonkeys `imageio-psd`). `PSBImageReader`. |
| Adobe XMP | ◐ | halcyon-core | Parse XMP packet → RDF (magnification, ICC) in the imaging readers. |
| IIIF Image API 2.0 (level 2) + Presentation API 2.0 | ◐–● | halcyon-core, Halcyon | Image `info.json`/tiles + presentation vocabulary (`iiif`/`sc` = `http://iiif.io/api/image/2#` and `/presentation/2#`). `ns/IIIF`, `imagebox/IIIFProcessor`. |
| ICC color profiles | ○ | halcyon-core | Profile bytes extracted from image metadata. |

---

## TLS & Certificates

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| RFC 8446 — TLS 1.3 | ● | Halcyon | Pinned (`server.ssl.enabled-protocols: TLSv1.3` in `defaultapplication.yml`; Conscrypt provider). |
| RFC 5280 — X.509 / PKIX | ◐ | Halcyon | Certificate/trust handling; JKS keystores & truststores (`server` SSL bundle); a custom `X509TrustManager` in the LWS client. |

_Not present: **ACME (RFC 8555)** / automated issuance — TLS uses static JKS keystores._

---

## Model Context Protocol & Agent Tooling

`HalcyonMCP` mounts a Spring AI MCP server (`spring-ai-starter-mcp-server-webmvc`) into the Halcyon app.

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| Model Context Protocol (MCP) — server | ● | HalcyonMCP | Streamable-HTTP transport at `/mcp`; tools, resources, prompts, sessions, per-call principal; every tool acts as the caller. `HalcyonMcpAutoConfiguration`, `Lws*Tools`, `SparqlTools`. |
| MCP Authorization | ● | HalcyonMCP | Bearer gate (`McpBearerAuthFilter`) reusing the LWS `BearerTokenVerifier`; RFC 9728 metadata + RFC 6750 challenge (see *Authentication*). |
| JSON-RPC 2.0 | ◐ | HalcyonMCP | The MCP wire protocol; framing handled by the MCP SDK. |

---

## Cloud Object Storage

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| Amazon S3 REST API | ◐ | HalcyonLWS-S3 | *Client of* S3 via AWS SDK v2 (`software.amazon.awssdk:s3`): `PutObject`/`GetObject`/`HeadObject`/`DeleteObject`/`ListObjectsV2`. Works against S3-compatible endpoints (e.g. MinIO), path-style, per-region. `AwsS3Blobs`, `S3ContentStore`. |
| AWS Signature Version 4 (request signing) | ◐ | HalcyonLWS-S3 | Performed by the AWS SDK using the default credentials provider chain (env/profile/instance role); not hand-rolled. |

---

## Operational / Data Formats

| Specification | Coverage | Module | Notes |
|---|---|---|---|
| Prometheus exposition format | ◐ | halcyon-core, Halcyon | Metrics via Micrometer (`micrometer-registry-prometheus`); MCP tool-call timers. |
| YAML 1.x | ● | Halcyon | Configuration/logging (`snakeyaml`, `jackson-dataformat-yaml`). |

---

## Notably NOT implemented

Commonly assumed for a stack like this, but absent or inactive in this repo (grepped and confirmed on
branch `next`):

- **SAML 2.0** — no login path. Only `pac4j-oidc` is wired (no `pac4j-saml`). The `saml-*` mappers and the
  "saml ecp" flow in `defaultkeycloak-realm-config.json` are **Keycloak's own realm defaults**, and the lone
  `RelyingPartyRegistrationRepository` string in `reachability-metadata.json` is GraalVM boilerplate — neither
  is a configured relying party.
- **OAuth 2.0 DPoP (RFC 9449)** — not implemented. The embedded authorization server issues bearer
  tokens only and its metadata advertises no `dpop_signing_alg_values_supported`; no proof is created or
  validated. `CredentialVerifier.tryAuthenticate` takes the request for exactly this, and the short token
  lifetime and single-storage audience are what stand in for sender constraining meanwhile. (There is no
  DPoP-passthrough proxy in this checkout.)
- **LWS SAML authentication suite** (`lws10-authn-saml`) — not implemented. lws10-core requires the
  authorization framework, not every suite; it would slot in as another `CredentialVerifier` and another
  subject-token type. See [`docs/lws/conformance.md`](docs/lws/conformance.md).
- **ACME / Let's Encrypt (RFC 8555)** — certificates are static JKS keystores.
- **HTTP/3 & QUIC (RFC 9114 / 9000)** — the `jetty-http3-server` dependency is present but the connector in
  `JettyConfiguration` is commented out; HTTP/3 is not served.
- **OAuth 2.0 Resource Indicators (RFC 8707)** — the `resource` parameter of the LWS token exchange does
  the same job for the one case that matters here (which storage a token is for), so RFC 8707's
  `resource` on the *authorization* request is not implemented. RFC 8693 Token Exchange **is** now
  implemented — see *Authentication & Identity*.

---

## Notes

- **A separate, non-standard `/lws/**` path** exists in the `Halcyon` web app
  (`com.ebremer.halcyon.server.lws.*`) that backs the legacy Zephyr annotation save/fetch flow. It is
  **not** the W3C LWS Protocol and is unrelated to the `HalcyonLWS` module (whose Storage UI lives under
  `com.ebremer.halcyon.lws.*`).
- **Halcyon's own vocabularies** (`hal:` at `https://halcyon.is/ns/`, `zeph:` at
  `https://halcyon.is/zephyr/ns/`, a private DICOM namespace, and the `:S3` backend settings terms) and the
  **BeakGraph** columnar RDF format are in-house, not external standards.
- The **`vandegraph`** library (an external dependency, not a reactor module) provides the SHACL-form UI and
  additional SHACL machinery consumed by the `Halcyon` web app.
- The OpenID Provider is **Keycloak**, run externally and reverse-proxied at `/auth`; Halcyon bundles its
  default realm/config files (`INIT.java` seeds `keycloak-realm-config.json` from
  `defaultkeycloak-realm-config.json`) but does not implement the OP protocol itself.
