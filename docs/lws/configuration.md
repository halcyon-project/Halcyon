# Configuration & operation

Everything the LWS module needs is declared in Halcyon's `settings.ttl` (which is git-ignored, so it is
local to each deployment). This document covers the storage declarations, the owner bootstrap, the
Keycloak setup the tokens require, and how the servlets are mounted.

## settings.ttl

The relevant block (namespaces `lws:` = `https://www.w3.org/ns/lws#`, `:` = the Halcyon settings
namespace):

```turtle
    # The module's own TDB2 (resource metadata + ACP security data), separate from
    # Halcyon's :RDFStoreLocation. Keep it on fast storage — see the note below.
    :LWSStoreLocation "lws-tdb2" ;

    # CID URL of the storage controller. If omitted, the bootstrap grants full control
    # to ANY authenticated agent (a warning is logged). Anonymous is never granted.
    :LWSOwner <https://alice.example/profile#me> ;

    # Two storages, differing only in how a resource URI is minted.
    :hasLWSStorage [ a lws:Storage ; :urlPath "/W3Clws" ;
                     :storageRoot <file:///E:/W3CLWS/noslash/> ; :namingPolicy "uuid" ] ;
    :hasLWSStorage [ a lws:Storage ; :urlPath "/W3ClwsSlash" ;
                     :storageRoot <file:///E:/W3CLWS/slash/> ;   :namingPolicy "slug" ] ;

    # Optional spec MAYs, all default false (omit to leave off):
    # :LWSIncludeActor       true ;   # put the acting agent's identifier as `actor` on a notification
    # :LWSBatchNotifications true ;   # a bulk op's activities in one envelope (`activity` → array)
    # :LWSSetLinkset         true ;   # honour `Prefer: set-linkset` (combined content + linkset update)

    # Moving resources by their `up` link: both kinds by default; "" turns it off. Also per storage.
    # :LWSMoveAppliesTo "DataResource Container" ;
```

### Properties

| Property | Meaning |
|---|---|
| `:LWSStoreLocation` | Directory for the module's TDB2 (metadata + access control policies + internal graphs). A path relative to the working directory or absolute. |
| `:LWSAccessControl` | Optional (default `"odrl"`). The policy language access control speaks, for every storage of the server: `"odrl"` — ODRL policies in the LWS ODRL access profile — or `"acp"` — Solid ACP. Anything else refuses to start. See [Access control](#access-control). |
| `:LWSOwner` | **Required.** CID URL granted every operation on the storage root, inherited to everything. A storage without one refuses to start — see [Owner bootstrap](#owner-bootstrap). |
| `:AllowedIssuer` / `:DeniedIssuer` | Optional, repeatable. Whole issuer URIs of the OpenID Providers that may vouch for an agent. Unset allows every provider a CID document names; denied wins over allowed. Reloadable without a restart. |
| `:AllowedCidHost` / `:DeniedCidHost` | Optional, repeatable. Hosts that may serve the CID documents agents present, checked before any is fetched. Unset allows all. The older names `:AllowedWebIdHost` / `:DeniedWebIdHost` still count, with a deprecation warning. Reloadable without a restart. |
| `:hasLWSStorage` | One blank node per storage. Repeat it to mount more storages. |
| `:urlPath` | The mount path. `/W3Clws` and `/W3ClwsSlash` in the default deployment. |
| `:storageRoot` | A `file://` URI for the directory the sharded content blobs live under. For a storage with a pluggable backend (`:hasBackend`, below) this is the **local materialization-cache root** instead — the blobs themselves rest in the backend. |
| `:hasBackend` | Optional. A blank node describing a pluggable content backend (SPI: `ContentStoreProvider`); omit it for the two built-in disk stores. The node's `rdf:type` selects the provider — see [S3-backed storages](#s3-backed-storages-halcyonlws-s3). A declared backend no provider on the classpath recognises is refused at boot (that one storage is not mounted; the app boots on). |
| `:namingPolicy` | `"uuid"` — the flat, **TDB2-authoritative** object store: no trailing slash, opaque sharded-UUID blobs; the `Slug` is honored best-effort as a flat, storage-unique name (disambiguated `name-1`/`-2`, UUID fallback). Or `"slug"` — the hierarchical, **disk-authoritative** file gateway: the URI mirrors to a real path, PUT creates (with implicit parent containers), and files dropped straight onto disk are adopted by the reconciler + watcher. See [architecture.md](architecture.md). |
| `:LWSIncludeActor` | Optional (default `false`). Include the acting agent's identifier as `actor` on a notification. The spec says omit it by default (it discloses who touched a resource) but MAY be configurable. See [notifications.md](notifications.md). |
| `:LWSBatchNotifications` | Optional (default `false`). Deliver a bulk operation's activities as one batched envelope (`activity` becomes an array). A recursive `DELETE` then announces the whole removed subtree at once, each subscriber filtered to what it may read. |
| `:LWSSetLinkset` | Optional (default `false`). Honor `Prefer: set-linkset`: a `PUT`/`PATCH` to a resource carrying `Link` headers updates the content **and** the linkset atomically. Off → the preference is ignored (spec-permitted). See [http-api.md](http-api.md). |
| `:LWSAuthorizationServer` | Optional (default `true`). Run this instance's embedded LWS authorization server: RFC 8414 metadata at `/.well-known/lws-configuration`, an RFC 8693 token endpoint at `/lws-as/token`, and its `jwks_uri` at `/lws-as/jwks`. lws10-core makes an authorization server the baseline way to obtain an access token, so leave it on unless a **separate** authorization server fronts these storages. Inert when no storage is mounted. Each storage's protected resource metadata (RFC 9728, `/.well-known/oauth-protected-resource{urlPath}/…`) names this issuer in `authorization_servers`, and is mounted whether this is on or off (off, it names the issuer discovered from Keycloak). See [security.md](security.md). |
| `:LWSMoveAppliesTo` | Optional (default both kinds). Which resources may be moved between containers by changing the `up` link in their linkset (lws10-core since w3c/lws-protocol#237): `"DataResource"` and/or `"Container"` (terms or full IRIs, as separate literals or one comma/space-separated literal). `""` or `"none"` turns moves off: no `MoveResource` capability, and a changed `up` is refused `403` as before. On the settings node it applies to every storage; on a `:hasLWSStorage` node it applies to that storage and wins. An unknown value is logged and ignored, so a typo narrows what may move rather than widening it. E.g. `:hasLWSStorage [ … ; :LWSMoveAppliesTo "DataResource" ]` lets that storage move data resources but not containers. See [http-api.md](http-api.md#moving-a-resource). |
| `:LWSLegacyChallenge` | Optional (default `true`). Keep `as_uri` and `realm` in the `401` challenge, after the `resource_metadata` parameter the drafts of 19 October 2026 require — for clients written against earlier drafts, which read the authorization server from `as_uri`. Set `false` to send only `resource_metadata` (and `error`). See [http-api.md](http-api.md#protected-resource-metadata). |
| `:LWSAccessTokenLifetime` | Optional (default `300`). Seconds an issued access token lives — lws10-core's RECOMMENDED ceiling. A token never outlives the credential it was exchanged for, whatever this says. |
| `:LWSReconcileThreads` | Optional (default `1`, at most `32`). How many files a disk-mirror (`slug`) storage's startup and periodic reconcile hashes at once. Adopting a file reads all of it for its SHA-256 entity tag, so a first pass over a large tree (a slide archive) is bound by one reader's throughput; a RAID or network volume often serves several readers far faster than one. Each adoption still registers in its own write transaction, re-checked against disk and index, so the result is the same as one by one. More threads read the volume harder, at the expense of anything else on it. The watcher's own small passes stay one at a time. |
| `:LWSAcceptAuthenticationCredentials` | Optional (default `true`). Also accept an authentication credential (an ID Token, a Keycloak access token) presented directly as the bearer token, alongside exchanged access tokens. lws10-core permits it as an additional mechanism. Set `false` to require the exchange — which is what makes an access token's audience confinement actually bite, at the cost of invalidating every credential existing clients hold. |

### Where to put the TDB2

**Do not co-locate `:LWSStoreLocation` with `:storageRoot` on a slow disk.** TDB2 fsyncs its journal on
every commit, which is the whole cost of a `POST`. On a spinning SATA disk that measured ~2 s per write;
on NVMe SSD it is ~40 ms. Put the transactional metadata store on the SSD and leave the bulk blobs
(whole-slide images, etc.) on the large HDD.

### Naming policies illustrated

`/W3Clws` (uuid): every resource is flat regardless of how deep it sits in the containment tree.

```
POST /W3Clws/                      -> 201  Location: {site}/W3Clws/3f2a…    (a data resource)
POST /W3Clws/  Link: …#Container   -> 201  Location: {site}/W3Clws/9c4b…    (a sub-container, no slash)
POST {site}/W3Clws/9c4b…           -> 201  Location: {site}/W3Clws/71de…    (child of 9c4b…, still flat)
```

`/W3ClwsSlash` (slug): the URI nests under its parent and honors `Slug`.

```
POST /W3ClwsSlash/  Slug: notes  Link: …#Container  -> 201  Location: {site}/W3ClwsSlash/notes/
POST {site}/W3ClwsSlash/notes/  Slug: list.txt      -> 201  Location: {site}/W3ClwsSlash/notes/list.txt
```

Slugs are sanitized even though disk traversal is impossible (blobs never take a slug-derived path):
`/`, `\`, `..`, control characters, trailing dots/spaces, leading dots, and Windows device names
(`CON`, `PRN`, `AUX`, `NUL`, `COM1`–`COM9`, `LPT1`–`LPT9`) are stripped or rejected, and a slug can
never forge a `.meta`/`.acr` suffix or a reserved `.`-prefixed name.

## S3-backed storages (HalcyonLWS-S3)

A storage's bytes can rest in Amazon S3 (or any S3-compatible service — MinIO, Ceph RGW, …)
instead of a local directory. Over the protocol nothing changes: the storage description, ACP
authorization, notifications, the IIIF endpoint and the Storage UI all behave identically,
because only the content-store layer under the servlet is swapped.

```turtle
    :hasLWSStorage [ a lws:Storage ; :urlPath "/bremerstore" ;
                     # LOCAL side: the materialization cache (tiles, metadata scans read from here)
                     :storageRoot <file:///E:/W3CLWS/s3cache/> ;
                     :namingPolicy "uuid" ;   # required: S3 objects are opaque, TDB2-authoritative
                     :hasBackend [ a :S3 ;
                                   :s3Bucket "bremerstore" ;
                                   :s3Region "us-east-1" ;
                                   # optional:
                                   # :s3Prefix "pods/main" ;            # key prefix inside the bucket
                                   # :s3Endpoint <http://minio:9000> ;  # S3-compatible service
                                   # :s3ForcePathStyle true             # default: true when :s3Endpoint is set
                                 ] ] ;
```

| Property | Meaning |
|---|---|
| `a :S3` | Selects the S3 provider (module `HalcyonLWS-S3`, which must be on the classpath). |
| `:s3Bucket` | Required. The bucket name. |
| `:s3Region` | The bucket's region. Required unless `:s3Endpoint` is given (then defaults to `us-east-1`, which S3-compatibles ignore). |
| `:s3Prefix` | Optional key prefix — lets one bucket host several storages side by side. |
| `:s3Endpoint` | Optional endpoint override for S3-compatible services. IRI or string. |
| `:s3ForcePathStyle` | Optional. Path-style addressing; defaults to `true` when `:s3Endpoint` is set, `false` otherwise. |

**Credentials have no vocabulary on purpose.** The client uses the AWS default provider chain —
environment variables (`AWS_ACCESS_KEY_ID`/`AWS_SECRET_ACCESS_KEY`), a profile, or an instance
role — so secrets never sit in `settings.ttl`.

How it behaves, operationally:

- **Writes spool locally, then PUT.** An upload streams to `{storageRoot}/.spool` (hashed on the
  way), then uploads from the file — a replayable body, so the SDK can retry a flaky transfer.
  Single-PUT uploads cap at S3's 5 GiB object limit; multipart is the upgrade path beyond that.
- **The crash contract is unchanged.** The object is durable in S3 *before* the metadata commits
  to TDB2, so a crash can only leave an unreferenced object, and the periodic orphan sweep
  (a `LIST` under the prefix, same grace period as the disk stores) reaps it.
- **`:storageRoot` is a cache, and it is safe to lose.** Tile serving, metadata scanning and
  SPARQL ingest need a real local file; the blob is materialized there on first touch and reused
  after that. Keys are minted per content generation, so a cached file can never be stale; the
  sweep prunes entries whose resource is gone. Deleting the whole cache directory costs re-downloads,
  nothing else. Expect the first IIIF touch of a large slide to pay one full download.
- **Refusal is loud and scoped.** A bad declaration (unknown backend type, missing bucket,
  slug naming) logs one clear error at boot and that storage alone is not mounted.

Removing the `HalcyonLWS-S3` dependency from `Halcyon/pom.xml` removes the AWS SDK from the
classpath entirely; `:hasBackend [ a :S3 … ]` declarations are then refused at boot.

## Access control

```turtle
<http://localhost> :LWSAccessControl "odrl" .   # the default; or "acp"
```

The setting chooses the policy language of every storage's access control ([security.md](security.md#authorization)):

- **`"odrl"`** (the default) — ODRL 2.2 policies in the LWS ODRL access profile, kept in `urn:lws:odrl`. A
  resource's own policy is served at `{resource}.acr` as the profile's JSON (`application/ld+json`) or as
  Turtle; an access grant installs an ODRL `Agreement`.
- **`"acp"`** — Solid Access Control Policies, kept in `urn:lws:acp`. A resource's access control resource is
  served at `{resource}.acr` as Turtle; an access grant installs an ACP node.

Read at startup. The two languages keep their policies apart and **only the configured one is enforced**:
switching does not translate policies across. A store that has run in one language and is started in the
other logs a warning naming how many of the other's policies it holds and that they are not enforced — the
root's seeded policy is written afresh in the new language, but every other policy (each resource's own,
each grant's) must be re-made in it, or the setting switched back. Deleting a resource purges, and a move
renames, its policies in both languages, so nothing left from before a switch can come back into force at
a reused URI.

> **Upgrading a storage that ran ACP.** ODRL is the default since 7 December 2026. A deployment whose
> policies were written in ACP — every ACR edited by hand or by the access editor, every outstanding access
> grant — keeps them in force only with `:LWSAccessControl "acp"`.

## Owner bootstrap

At storage initialization, the storage root's policy is seeded in the configured language, idempotently —
a root that already has one keeps it, so an owner's edits survive a restart:

- **ODRL** (`OdrlBootstrap.seed()`): the policy `{root}.acr` permits `read`, `modify`, `create`, `delete`
  and `grantUse` over the root's asset collection — the root and everything in it — to `:LWSOwner`, and
  the same to `acp:CreatorAgent`, so whoever creates a resource may do anything to it.
- **ACP** (`AcpBootstrap.seed()`): the root ACR grants `:LWSOwner` full `Read`/`Write`/`Append`/`Control`,
  applied both to the root (`acp:accessControl`) and to all descendants (`acp:memberAccessControl`), and
  `acp:CreatorAgent` `Read`/`Write`/`Control` on what it creates.

**`:LWSOwner` is required.** A storage without one refuses to start (`UnownedStorageException`), because
the alternative is a root policy granting full control — inherited by everything — to someone it cannot
name. **Anonymous requests are never granted anything by the bootstrap.** Public access is a policy an
owner must add deliberately.

> **The seed runs once.** The root policy is created only if it does not already exist, so changing
> `:LWSOwner` *after* a storage has booted has no retroactive effect. To change the owner on an
> already-initialized storage, edit the root policy (`PUT {root}.acr`, requires control) rather than the
> setting, or start from a fresh TDB2. (One exception: an ACP root seeded, before `:LWSOwner` was
> required, with `acp:AuthenticatedAgent` as its owner is repaired to the configured owner at startup.)

## Keycloak

### Turning it off (and back on)

Keycloak is switched by a single line in `settings.ttl`:

```turtle
    :AuthServer  "https://vulcan.bmi.stonybrook.edu/auth" ;   # present -> Keycloak ON
  # :AuthServer  "https://vulcan.bmi.stonybrook.edu/auth" ;   # commented -> Keycloak OFF
```

With it **commented out**, `HalcyonSettings.isKeycloakEnabled()` is false and nothing Keycloak-shaped
is constructed:

| Off | Consequence |
|---|---|
| pac4j `KeycloakOidcClient`, `Config`, `/callback` + logout filters, and the security filters over `URLControl.getSecuredURLs()`/`getAdminURLs()` | Wicket pages are guarded by `HalcyonAuthorizationStrategy` alone, off the CID URL seated by the interactive login |
| the `/auth/*` reverse proxy to `localhost:8080` | the path is not mounted at all, rather than 502-ing |
| `BearerTokenVerifier` in every storage's `CredentialChain` | no OIDC discovery at startup — which is the real reason to skip it, since that call would otherwise hang waiting on a Keycloak that is not running |
| the "Login" menu item, the Account page's Keycloak console link, and the logout redirect to the end-session endpoint | "CID URL Login" is the way in; logout invalidates the session and goes home |

Authentication then runs entirely on the LWS stack — LWS OpenID Connect, enabled in `lws-oidc.json` — for
both bearer tokens (`LwsOidcVerifier`) and interactive sign-in (`/cid-login`). With the embedded
authorization server on (the default) a client still gets its token there, and the protected resource
metadata names it. Only if `:LWSAuthorizationServer` is off as well does the metadata's
`authorization_servers` (and the legacy `as_uri`) become `{site}/cid-login` — or the site, with
`lws-oidc.json` off too — because under LWS OpenID Connect the issuer is whichever OP the agent's own CID
document nominates and cannot be named before one is presented; that value is not an issuer, so a client
following lws10-core's discovery cannot get a token in that configuration.

**Nothing is deleted.** Every class, bean and filter is still there; restoring the `:AuthServer` line
brings the whole subsystem back exactly as it was. The gate is `@Conditional(KeycloakEnabled.class)`,
which reads the settings singleton (loaded by `INIT.init()` before the Spring context is built) and
logs once at startup which stack is live.

Note that a `settings.ttl` which never had an `:AuthServer` now also starts with Keycloak off. That
line previously fell back to `http://localhost:8888` — this server's own address, not an
authorization server's — so such a deployment was pointing the OIDC client and the bearer verifier at
Halcyon itself and failing at discovery. It was never working; now it says so.

If **both** Keycloak and `lws-oidc.json` are off the credential chain is empty: no credential is
accepted, every request is `PUBLIC`, and a presented token is `invalid_token`. That is the
fail-closed direction — an unconfigured server authenticates nobody rather than everybody.

### Realm and mappers

Tokens are validated per storage by `BearerTokenValidator`. The realm is **`Halcyon`** (read from
`keycloak.json`; note the module deliberately does **not** use `HalcyonSettings.getRealm()`, which
returns a hardcoded `"master"` that does not describe this deployment).

The `account` client needs two protocol mappers for LWS tokens to be accepted and to carry the agent's
CID URL:

| Mapper | Purpose |
|---|---|
| `webid` | Maps the user's `webid` attribute to a `webid` token claim. This becomes the agent identifier in access control policies. The mapper, attribute and claim keep the Solid-OIDC name `webid`; the value is the user's CID URL. |
| `halcyon-audience` | Adds `https://localhost:8888` (the site) to the token's `aud`. Without it a token names no audience the storage covers and is rejected `401`. |

Token endpoint (password grant, for scripts/tests):

```
POST {site}/auth/realms/Halcyon/protocol/openid-connect/token
Content-Type: application/x-www-form-urlencoded

grant_type=password&client_id=account&username=<user>&password=<pw>
```

The issuer and JWKS URI are found by OIDC discovery at
`{authServer}/realms/Halcyon/.well-known/openid-configuration` at startup (with a constructed fallback
if discovery is unreachable). See [security.md](security.md) for how the agent identifier, audience, and issuer are
validated.

## Servlet mounting & Wicket

The two servlets are registered by `com.ebremer.halcyon.server.LwsStorageConfiguration` (a
component-scanned `@Configuration` in the `Halcyon` module) — no edit to `Main.java`. Because Wicket's
filter is mounted on `/*`, the two storage paths are added to `URLControl.getWicketIgnores()`; otherwise
Wicket would answer the home page (HTTP 200 HTML) instead of letting the request reach the servlet.

> Wicket's `ignorePaths` is a raw prefix match with **no segment boundary**, so `/W3Clws` already
> ignores `/W3ClwsSlash` — but keep both listed for clarity, and never mount a Wicket page at a path
> that starts with a storage prefix.

The same configuration mounts the embedded authorization server's three endpoints when
`:LWSAuthorizationServer` is on, and `/lws-as/` and `/.well-known/` are both in the Wicket ignores for
the same reason: a token request answered with the home page would fail every client's login with
HTTP 200.

It also mounts each storage's **protected resource metadata** (RFC 9728), the document every `401`
points to, at `/.well-known/oauth-protected-resource{urlPath}/*` — one servlet per storage, never one on
the whole `/.well-known/oauth-protected-resource/` tree, which would shadow the MCP endpoint's metadata at
`/.well-known/oauth-protected-resource/mcp` (a Spring MVC route in HalcyonMCP).

**Behind a proxy that maps a path** (`:ProxyHostName` `https://host/app`, the proxy stripping `/app`),
RFC 9728 puts a resource's metadata *outside* that path: the metadata of `https://host/app/W3Clws/x` is
`https://host/.well-known/oauth-protected-resource/app/W3Clws/x`. Route
`/.well-known/oauth-protected-resource/app/` to this server's `/.well-known/oauth-protected-resource/`,
stripping `/app`, exactly as `/.well-known/lws-configuration/app` is routed to
`/.well-known/lws-configuration`.

## A trap to know: the `?query=` filter

Halcyon registers `CustomFilter` on `/*`, which forwards **any** request carrying a `?query=` parameter
to `/raptor`. No LWS URL may ever use a `query` query-parameter. Pagination therefore uses **`?cursor=`**.

## Logging

`application.yml` sets `logging.level.root: ERROR`, which silences everything without an explicit level
entry. The module logs under `com.ebremer.lws`; add a level entry there to see its output:

```yaml
logging:
  level:
    com.ebremer.lws: INFO
```
