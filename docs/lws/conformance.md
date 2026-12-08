# Conformance to the LWS Protocol drafts

## Specification baseline

HalcyonLWS is tracked against the **W3C LWS Protocol specifications as they stood on 3 December 2026** —
[`w3c/lws-protocol`](https://github.com/w3c/lws-protocol) @ `c301ba4`: the core Working Draft
[`WD-lws10-core-20261203`](https://www.w3.org/TR/2026/WD-lws10-core-20261203/), the OpenID Connect suite's
Working Draft of the same day
([`WD-lws10-authn-openid-20261203`](https://www.w3.org/TR/2026/WD-lws10-authn-openid-20261203/)), the other
authentication suites' Working Drafts of 16 November, and the editor's drafts of the **LWS OAuth Profile**
(`lws10-oauth`), the new **LWS Access Requests and Grants** (`lws10-access`) and **LWS ODRL Access Profile**
(`lws10-odrl-profile`), the vocabulary, the index services and the webhook suite. These are unofficial
proposals, not Recommendations: they change, and this document records *which* revision the code follows
so that a future reader can tell a deliberate divergence from a stale implementation.

Three changes since the previous baseline, `81768d3` (30 November), all merged on 3 December
([the section below](#after-30-november-to-3-december)). One is normative for a storage and needed code:
an ID Token's **`aud` MUST include its client identifier** (#315), which the OpenID verifier and the CID URL
login now check. One turned a SHOULD into a MUST this server already met: an authorization server MUST
support, and list, the **`https` subject identifier type** (#312). And core's **Access Requests and Grants
moved**, unchanged, into two documents of their own, `lws10-access` and `lws10-odrl-profile` (#310).

The baseline before, `81768d3` (30 November), brought three changes over `db64f56` (9 November), each
normative for a storage and each needing code ([its section](#after-9-november-to-30-november)): every LWS
document is **JSON-LD in the LWS profile**, `application/ld+json; profile="https://www.w3.org/ns/lws/v1"`,
instead of `application/lws+json` (#307); the storage description is **`application/cid`** (#306); and a
container member describes its **`representations`** (#277). Core's Authentication and Authorization
moved, unchanged, into the LWS OAuth Profile (#299).

Earlier, `db64f56` (9 November) brought one normative change over `9a08ff6` (19 October),
which needed no code ([its section](#after-19-october-to-9-november)): #263 made a create in a container that does not
exist the **Target Not Found** outcome, `404`. Checking it turned up an undocumented extension, the disk
mirror's creating `PUT`, now divergence 17.

Before that, `9a08ff6` brought three changes over `ef02548` (5 October) that reach the wire, all three
implemented ([its section](#after-5-october-to-19-october)): **authorization-server discovery by
RFC 9728 protected resource metadata** (#256), **the LWS profile** for container representations (#253),
and **moving resources** between containers by their `up` link (#237). Before that, `ef02548` had
brought one change, #255 (JSON Patch replaces JSON Merge Patch); the normative text at `9b03b32`
(28 September) was identical to `3ddc642` (21 September), and what that re-check *did* turn up is
recorded below: a change inside the old baseline (#228) that had been only half applied here, and the
core test suite the README then linked (#213).

| Specification | Document | Followed |
|---|---|---|
| [lws10-core](https://w3c.github.io/lws-protocol/lws10-core/) | Resources, containers, operations, metadata, discovery, notifications, media types, pagination | ● |
| [lws10-oauth](https://w3c.github.io/lws-protocol/lws10-oauth/) | The LWS OAuth Profile: authentication credentials and the **authorization** framework (RFC 9728 discovery, token exchange, token validation), core's Authentication and Authorization until 23 November 2026 | ● |
| [lws10-access](https://w3c.github.io/lws-protocol/lws10-access/) | Access requests and grants: discovery (`AccessRequestService`, `AccessGrantService`), the data model, the JSON-LD serialization, the endpoints, notifications; core's Access Requests and Grants until 3 December 2026 | ● `sharing/AccessSharing` |
| [lws10-odrl-profile](https://w3c.github.io/lws-protocol/lws10-odrl-profile/) | The ODRL access profile (`https://www.w3.org/ns/lws#AccessProfile`): types, actions, assignee, targets, constraints; core's Access Profile until 3 December 2026 | ● every constraint enforced, `purpose` never satisfied (divergences 6, 7) |
| [lws10-odrl-profile, `odrl-profile` proposal](https://raw.githack.com/w3c/lws-protocol/odrl-profile/lws10-odrl-profile/index.html) | The proposed rewrite of the profile as an ODRL profile (`https://www.w3.org/TR/lws10-odrl-profile/`): `Request`/`Agreement` policies, `permission`, single-resource and asset-collection targets, `refinement`, `client`/`purpose`/`dateTime` constraints, `format`/`type` refinements | ◐ the policy language of the storage's own access control ([below](#access-control-in-odrl-7-december-2026)); access grants still take the 3 December shape |
| [lws10-index](https://w3c.github.io/lws-protocol/lws10-index/) | Type Index Service, Type Search Service | ● |
| [lws10-notifications-webhook](https://w3c.github.io/lws-protocol/lws10-notifications-webhook/) | Webhook subscriptions, RFC 9421 signed delivery | ● |
| [lws10-authn-openid](https://w3c.github.io/lws-protocol/lws10-authn-openid/) | ID Token as an authentication credential, CID URL → CID document → OpenID Provider; `azp` the client, which `aud` MUST include | ● |
| [lws10-vocab](https://w3c.github.io/lws-protocol/lws10-vocab/) | The LWS vocabulary and the terms the JSON-LD context maps | ● |
| [lws10-authn-ssi-cid](https://w3c.github.io/lws-protocol/lws10-authn-ssi-cid/) | Self-signed controlled-identifier credentials (HTTPS, `did:key`, `did:web` subjects) | ● `auth/cid/SelfIssuedCidVerifier` |
| [lws10-authn-saml](https://w3c.github.io/lws-protocol/lws10-authn-saml/) | SAML 2.0 assertions as credentials | ○ not implemented |
| [lws10-authn-ssi-did-key](https://w3c.github.io/lws-protocol/lws10-authn-ssi-did-key/) | — | ○ **discontinued upstream** (w3c/lws-protocol#229); folded into ssi-cid |

An authentication suite is a separate specification precisely so that a server can implement the
ones its deployment needs; lws10-core requires the *authorization framework* (the LWS OAuth Profile, since
23 November 2026), not every suite. The
two unimplemented suites are recorded as open items below rather than as divergences. Nor does it require
access requests and grants: a storage MAY advertise their services (lws10-access), and this one does, with
the ODRL profile.

## Access control in ODRL (7 December 2026)

lws10-core leaves the access control policy language to the server (divergence 12). Since 7 December 2026
this one speaks **ODRL** by default — the LWS ODRL access profile as the `odrl-profile` proposal of
w3c/lws-protocol writes it (an unofficial proposal, read on 7 December 2026) — and ACP with
`:LWSAccessControl "acp"` ([configuration.md](configuration.md#access-control)). The proposal defines the
policies of access requests and grants; this storage uses the same policies, evaluated by `OdrlEngine`, as
the access control of every resource, with each resource's own policy at `{resource}.acr`.

What it follows, by section of the proposal:

| Section | Here |
|---|---|
| Policies: Type, Identifier, Profile, Permissions | A resource's own policy is an ODRL `Set` (a `Policy` or `Agreement` is accepted; a `Request` or `Offer`, which grant nothing, is refused) whose `id` is `{resource}.acr`; `profile` is `https://www.w3.org/TR/lws10-odrl-profile/`, and another profile is refused. |
| Actions | `read`, `modify`, `create` (`lws:create`), `delete` supported and enforced on GET/HEAD, PUT/PATCH, POST, DELETE; a `create` on a single resource is into that container, on a collection into any container of it, for a resource that would satisfy its refinements. |
| Assignee | A URI; `foaf:Agent` is every agent, the unauthenticated included. |
| Assigner | Recorded (an access grant's policy names the granting agent); not consulted. |
| Targets, Single Resources, Asset Collections | As written: a URI governs that resource alone; an `AssetCollection`'s `source` container governs it and everything within it, each member subject to the refinements. |
| Constraints | `client`, `purpose`, `dateTime` (MUST), all of which must hold; `purpose` is never satisfied (no request states one). |
| Refinements | `format`, `type` (MUST), evaluated against each member and, for `create`, against the resource the request describes (its `Content-Type`, its `Link: <T>; rel="type"`). |
| JSON-LD Context | Both contexts are written on every policy served; neither is fetched — the terms are mapped directly (`OdrlJson`). |

And beyond it, each an ODRL 2.2 construct the proposal does not exclude, enforced rather than ignored:

- **Prohibitions and the conflict strategy.** An applicable prohibition beats an applicable permission
  unless every policy with an applicable rule says `conflict: perm`; ODRL's default, `invalid`, and
  `prohibit` both refuse (ODRL Information Model 2.2 §2.10).
- **Control is `grantUse`**, ODRL's "grant the use of the Asset to third parties"; and `use`, which every
  action is `includedIn`, permits or prohibits all of them.
- **Party collections** for the seeded root policy and the editor: `acp:AuthenticatedAgent`,
  `acp:CreatorAgent`, `acp:OwnerAgent`, with ACP's meaning.
- **`format` and `type` as constraints**, asked of the resource the action is on, which is how an access
  grant in the 3 December shape carries them; and `and`/`or`/`xone` logical constraints.
- **Three-valued conditions**: an unknowable condition never lets a permission apply and never stops a
  prohibition applying.

Anything else — a duty, a refined party or action, another action, operand or operator, an unknown key —
is refused `422` rather than dropped.

## What changed in the 21 September revision, and what it changed here

Everything in this table was a real difference on the wire, not a rewording.

| Upstream | Change | Here |
|---|---|---|
| [#45](https://github.com/w3c/lws-protocol/pull/45), [#169](https://github.com/w3c/lws-protocol/pull/169) | The authorization framework: an OAuth 2.0 authorization server, RFC 8693 token exchange, RFC 9068 access tokens | Implemented: `com.ebremer.lws.oauth`, `auth/AccessTokenValidator` |
| [#179](https://github.com/w3c/lws-protocol/pull/179) | HTTP `QUERY` replaces the GET and POST forms of Type Search | `QUERY` only; `Allow: OPTIONS, QUERY`; page links carry a sealed filter |
| [#183](https://github.com/w3c/lws-protocol/pull/183) | The storage description is a CID document, served as `application/lws+cid` from the storage URI | `LwsJson.storageDescription`, `LwsServlet.sendDescription` |
| [#185](https://github.com/w3c/lws-protocol/pull/185) | The notification data model moved from the notifications suite into core | Envelope already matched; citations corrected |
| [#219](https://github.com/w3c/lws-protocol/pull/219) | Activity Streams terms → Dublin Core / schema.org / LWS: `mediaType` → `format`, `modified` → `dcterms:modified`, `totalItems` → `lws:totalItems` | `vocab/Terms`, `ResourceRegistry`, `LwsJson`, `LwsRdf`; the in-tree clients read `format` |
| [#221](https://github.com/w3c/lws-protocol/pull/221) | `subject_token_types_supported` in AS metadata | `AuthorizationServerMetadataServlet` |
| [#224](https://github.com/w3c/lws-protocol/pull/224) | `Slug` mentions removed from the create operation | `Slug` documented as this storage's choice of identity-hint header |
| [#227](https://github.com/w3c/lws-protocol/pull/227) | `subject_identifier_types_supported` in AS metadata | Published as `["https"]` — the identifiers the OpenID suite can verify |
| [#228](https://github.com/w3c/lws-protocol/pull/228) | `ETag` REQUIRED on GET/HEAD; **both `428` mandates removed** — conditional writes are a client SHOULD, and a precondition that is sent and fails is `412` | Strong ETags were already everywhere. The `428` removal was missed when this baseline was first recorded, and was still enforced until the re-check against the 28 September drafts; now every write lws10-core defines may be unconditional, and preconditions are evaluated per RFC 9110 §13.2.2, `If-None-Match` included (`http/Preconditions.evaluate`) |
| [#229](https://github.com/w3c/lws-protocol/pull/229) | The `did:key` suite discontinued | Nothing to remove: it was never implemented; did:key subjects are verified under ssi-cid |
| [#233](https://github.com/w3c/lws-protocol/pull/233) | SSI-CID supports DID URIs | `did:key` and `did:web` subjects resolved by `auth/cid/Dids` |
| [#234](https://github.com/w3c/lws-protocol/pull/234) | `lws:StorageResource` as the common supertype and a target matcher | `vocab/LWS`; enforced in `sharing/AccessSharing` |
| [#244](https://github.com/w3c/lws-protocol/pull/244) | CID context in the webhook storage-description snippet | The description carries both contexts |
| [#249](https://github.com/w3c/lws-protocol/pull/249) | `lws10-searchindex` renamed `lws10-index` | Citations corrected |
| — | The webhook `keyid` MUST be a URL with a fragment | `{storage}#{thumbprint}`, matching the published verification method |

### After the 21 September baseline, to 28 September

| Upstream | Change | Here |
|---|---|---|
| [#251](https://github.com/w3c/lws-protocol/pull/251), [#252](https://github.com/w3c/lws-protocol/pull/252) | The `did:key` suite's Discontinued Draft snapshot, dated for publication 29 September 2026 | Nothing: never implemented (#229) |
| [#213](https://github.com/w3c/lws-protocol/pull/213) | The README links a core test suite, [`lws-contrib/lws-test-suite`](https://github.com/lws-contrib/lws-test-suite) | Run against a live storage — see [The LWS test suite](#the-lws-test-suite) |
| [#248](https://github.com/w3c/lws-protocol/pull/248) | Wiki notes on the HTTP `QUERY` method (non-normative) | Nothing: Type Search is already `QUERY` only (#179) |

### After 28 September, to 5 October

| Upstream | Change | Here |
|---|---|---|
| [#255](https://github.com/w3c/lws-protocol/pull/255) | Servers MUST support and advertise **JSON Patch** (RFC 6902, `application/json-patch+json`) as the baseline patch format, for PATCH on resources and on linksets, replacing JSON Merge Patch (and its citation of RFC 7386, which RFC 7396 obsoletes). The storage description example lists JSON Patch first; merge patch stays an optional alternative | JSON data resources already took both. A linkset took merge patch only, and now takes JSON Patch, applied to the document a GET returns (`LwsServlet.patchLinkset`, `LinksetJson.userLinks`): the result must be a linkset document for this resource (`422`) whose server-managed relations are unchanged (`403`), a failed operation is a `409` with nothing applied, and a malformed one a `400`. Merge patch is still accepted on both. `Accept-Patch` and the `PatchSupport` capability list `application/json-patch+json` first |

### After 5 October, to 19 October

| Upstream | Change | Here |
|---|---|---|
| [#256](https://github.com/w3c/lws-protocol/pull/256) | **Authorization-server discovery by RFC 9728.** A `401` MUST carry a challenge with `resource_metadata`, the protected resource metadata URL of the requested resource, and MUST carry the `lws#storage` `Link`; `as_uri` and `realm` are gone. The metadata conforms to RFC 9728, with `authorization_servers` REQUIRED (at least one issuer) and `resource` the requested URI. The token request's `resource` is the storage from the `Link`, and a token's `aud` MUST *include* it (it had to hold exactly one value). Clients validate what they discover (same scheme and authority, `resource` identical, the storage's `StorageRoot` on the same origin). The AS metadata example spells `urn:ietf:params:oauth:token-type:id_token` | Every `401` leads with `resource_metadata` (`auth/BearerTokenValidator`, computed from the request as the problem is written), and keeps `as_uri`/`realm` after it under `:LWSLegacyChallenge` (default `true`) for older clients. Each storage's metadata is served by `oauth/ProtectedResourceMetadataServlet`, mounted per storage at `/.well-known/oauth-protected-resource{urlPath}/*` — anonymous, no store consulted, `authorization_servers` the issuer `CredentialChain` trusts. `AccessTokenValidator` accepts an `aud` that includes the storage (either spelling, other values allowed); the token endpoint mints `aud` as the client spelled `resource`. `id_token` was already the advertised spelling; the hyphenated alias is still accepted. No client in this repository performs discovery |
| [#253](https://github.com/w3c/lws-protocol/pull/253) | **The LWS profile.** `https://www.w3.org/ns/lws/v1` identifies it; a container representation conforms when its RDF is isomorphic to that of the `application/lws+json` representation read as JSON-LD. Only `application/lws+json` is required of a container (the equivalence of lws+json, ld+json and json is removed, and so is the IANA SHOULD treating ld+json with the profile as lws+json). A client asks with the `profile` parameter of an RDF media type; a response in such a type MUST be in the profile and name it in its `Content-Type`, and a server MUST NOT select such a type if it cannot | `http/Negotiation`: RFC 9110 q-value negotiation, most specific range first, `profile` read as a URI list. A container is offered as lws+json, ld+json and json (the same bytes) and as Turtle, N-Triples, N-Quads and TriG, every one in the profile: the RDF is the lws+json page read back by Jena's JSON-LD 1.1 reader with the Working Group's context bundled (`LwsRdf.profileRdf`), so isomorphic by construction. The `Content-Type` names the profile when the client asked for it; a range naming only other profiles matches nothing. The previous hand mapping was not isomorphic (`https://schema.org/size` for `http://schema.org/size`, `totalItems` as `xsd:long`, a sub-container's `modified`) |
| [#237](https://github.com/w3c/lws-protocol/pull/237) | **Moving resources.** A resource moves to another container when a client changes the `up` link in its linkset with a JSON Patch (there is no `MOVE` method). A server that allows it MUST describe a `MoveResource` capability (`appliesTo` — absent means data resources only — and `preservesIdentifier`), and one that does not MUST refuse with a 4xx and describe none. The destination MUST be an existing container; no `up` left, a cycle, or a container move a server does not support MUST be refused; the change is atomic on both `items` lists and both containers' ETags; links the client may not modify are preserved; authorization is delete (recursive, for a container) on the resource plus create in the destination, for the whole subtree, never partially applied. Identifiers SHOULD be preserved; a server that does not MUST answer `200` with the new linkset and a `Content-Location`, and SHOULD `301` the previous URIs. A move SHOULD be one `Move` activity (`origin`, `target`, `object` after the move) | Every MUST, on both storage kinds (`http/MoveHandler`, a linkset JSON Patch or merge patch whose result changes `up`; `:LWSMoveAppliesTo`, both kinds by default, per storage or global). **Flat storages** (`uuid`, and S3) preserve the identifier — the spec's preferred case: `ResourceRegistry.reparent`, `204`, `preservesIdentifier: true`. **The disk mirror** cannot, since its URI is its path and the disk is authoritative: the subtree is renamed on disk atomically and every URI-keyed fact rewritten (`ResourceRegistry.rename`, `AcrStore.rename`, subscription topics), `200` + `Content-Location`, `301` from every previous URI (and its `.meta`/`.acr`) to an agent that may read the new one, `preservesIdentifier: false`; a name taken in the destination becomes `name-N` as a taken `Slug` does. All refusals are `409`, authorization failures `403`/`401`. One `Move` activity per move, a `Delete` to subscribers who can no longer read it. Cross-storage moves are refused (`409`), which the draft allows. The harness's `aJsonPatchCannotRedirectUp` (an `up` into another storage) now gets that `409` where it got `403` |
| [#274](https://github.com/w3c/lws-protocol/pull/274), [#265](https://github.com/w3c/lws-protocol/pull/265), [#268](https://github.com/w3c/lws-protocol/pull/268) | Vocabulary: `MoveResource`, `appliesTo`, `preservesIdentifier`, `as:Move` and `AccessRequest` defined; scopes for the notification and access terms; `xsd:anyURI` ranges become IRIs; spec references corrected | The bundled context is the Working Group's build of this vocabulary |
| [#275](https://github.com/w3c/lws-protocol/pull/275), [#264](https://github.com/w3c/lws-protocol/pull/264), [#269](https://github.com/w3c/lws-protocol/pull/269), [#270](https://github.com/w3c/lws-protocol/pull/270), [#271](https://github.com/w3c/lws-protocol/pull/271), [#273](https://github.com/w3c/lws-protocol/pull/273), [#257](https://github.com/w3c/lws-protocol/pull/257) | Editorial: core consistency edits and new Privacy/Security considerations text, a leftover name hint dropped from the create example, OpenID and SAML terminology, the SAML example's XML, SSI-CID wording, implementation reports | Nothing on the wire |

### After 19 October, to 9 November

| Upstream | Change | Here |
|---|---|---|
| [#263](https://github.com/w3c/lws-protocol/pull/263) (23 October; the core Working Draft of that day) | **A create in a container that does not exist.** "MUST return a 404 error status unless another status code is more appropriate" is gone. The create operation reports the **Target Not Found** outcome (now a defined term), and an example shows its `404`. The status table gains `401` Unknown Requester (`WWW-Authenticate` says how to authenticate), `403` Not Permitted and `404` Target Not Found, each with optional RFC 9457 details. A server that does not want to reveal whether a resource exists to a client not permitted to access it MAY answer `404` for `403`. A note: a create adds a resource to one existing container, and creating several levels of containers in one operation is not defined | **Nothing to change.** A `POST` into a missing container is `404` with problem details, to every agent that may be told: the owner, any authenticated agent (this storage answers a resource an agent holds nothing on as one that is not there, `LwsServlet.hidden`, which is the new MAY), and an anonymous one on a storage whose root grants the public anything. Elsewhere an anonymous agent gets the `401` challenge, as for every resource. Nothing is created on the way. Pinned by `createInAMissingContainerIsTargetNotFound`. The disk mirror's `PUT`, a write to a path that creates the missing containers above it, is outside the create operation; it was undocumented, and is now divergence 17 |
| [#281](https://github.com/w3c/lws-protocol/pull/281) | Section references made dynamic (the numbering did not change); the IANA registrations cite the core's Authorization section | Nothing on the wire |
| [#298](https://github.com/w3c/lws-protocol/pull/298) | The SAML example's closing `</ds:Signature>` | Nothing: SAML is not implemented |
| [#300](https://github.com/w3c/lws-protocol/pull/300), [#302](https://github.com/w3c/lws-protocol/pull/302) | The preview's TODO link; CI actions | Nothing |

### After 9 November, to 30 November

| Upstream | Change | Here |
|---|---|---|
| [#307](https://github.com/w3c/lws-protocol/pull/307) (23 November; the core Working Draft of that day) | **JSON-LD in the LWS profile.** `application/ld+json; profile="https://www.w3.org/ns/lws/v1"` replaces `application/lws+json` wherever the drafts named it: container representations (the one media type a server MUST honour on a container), subscription requests and responses, webhook deliveries, access requests and grants, and the index services' answers. A JSON-LD document conforms to the profile when it is compacted with the LWS context; a container in another RDF media type, when it is isomorphic to that. The `Content-Type` MUST include the profile parameter | **Code.** `Negotiation` offers `application/ld+json` first, always naming the profile, then `application/lws+json`, `application/json` and the RDF syntaxes; every LWS document's JSON-LD is in the profile (an RDF syntax only for a container, when asked for); no `Accept` gets JSON-LD in the profile. Deliveries are signed and sent as it, and the listings' members are described as it. Request bodies are still taken as `application/lws+json` and `application/json` too (divergence 18) |
| [#306](https://github.com/w3c/lws-protocol/pull/306) | **`application/cid`**, CID 1.0's media type, replaces `application/lws+cid` for the storage description | **Code.** The storage URI and `.description` answer `application/cid` by default; `application/lws+cid` to a client that names it (divergence 18) |
| [#277](https://github.com/w3c/lws-protocol/pull/277) | **Representations.** A data resource's contained resource description MUST include `representations`, a list of representation descriptions with a `format` (MUST) and a `size` (SHOULD), one of them in the media type the resource was last created or replaced with; it MAY describe others content negotiation produces. The vocabulary adds `Representation` and `representations`, and the context scopes `format` and `size` inside them | **Code.** A data resource member carries `"representations": [{"format", "size"}]`, the one representation it is stored in, and no `format` or `size` of its own; its RDF in the profile has the representation as a blank node, through the bundled context, now the Working Group's build of 30 November (sha256 `e9cbd524…`). `LwsJson.formatOf`/`sizeOf` read a listing from any draft, for the app and the MCP tools |
| [#299](https://github.com/w3c/lws-protocol/pull/299) | **The LWS OAuth Profile.** Core's Authentication and Authorization sections moved, with their numbering, into `lws10-oauth`; core requires a server to conform to it and allows additional authorization mechanisms | Nothing on the wire: citations name the profile |
| [#301](https://github.com/w3c/lws-protocol/pull/301), [#293](https://github.com/w3c/lws-protocol/pull/293), [#316](https://github.com/w3c/lws-protocol/pull/316), [#319](https://github.com/w3c/lws-protocol/pull/319) | The `401` example names `invalid_token` alone; editorial; tooling | Nothing |

Verified: HalcyonLWS's 602 tests (538 + 49 + 15), with new and changed ones for every row above, and the MCP
module's LWS tests. Touchstone `78802a6` (its D-0115/D-0116 definitions, these specifications, 221 tests), run
locally by its `targetservers/run-all.sh` against a target image of this branch's jar: run `ceaf2bf9`,
**203 passed, 1 failed, 17 inapplicable, conformant**. The failure is a MAY, `type-search-safe`: the
container's entity tag moved between two searches, and the same test passed when the index module ran alone
(run `96048049`, 37 passed), so it is a write made in the background (the metadata scanner finishing after
the type was indexed) racing the test under load, not the search.

### After 30 November, to 3 December

| Upstream | Change | Here |
|---|---|---|
| [#315](https://github.com/w3c/lws-protocol/pull/315) (3 December; the OpenID Connect suite's Working Draft of that day) | **An ID Token's audience includes its client.** "The `aud` claim MUST include the client identifier and any additional target audience such as an authorization server", where it SHOULD. The client identifier is `azp`, and the validation section already required the JWT to be validated as OpenID Connect Core §3.1.3.7 describes, whose step 3 is the same rule for a client | **Code.** `LwsOidcVerifier` refuses (`invalid_token`) a credential that names a client (`azp`, else `client_id`) whose `aud`, a string or an array, does not include it, at the token endpoint and wherever a credential is presented directly: a token issued to one client would otherwise satisfy an `acp:client` matcher, or a grant's client constraint, for a client the agent never signed in with. A credential that names no client is verified, as before, with none (divergence 2). `CidOidcLogin`, the relying party whose ID Token Halcyon then presents to storages as an LWS credential, now checks what §3.1.3.7 asks of a client and it did not: `aud` contains the `client_id` the code was exchanged as, and an `azp`, if present, is that client, on login and on refresh. Pinned by ten new tests in `LwsOidcVerifierTest` and `CidOidcLoginTest`; the six refusals fail against the previous code |
| [#312](https://github.com/w3c/lws-protocol/pull/312) | **The `https` subject identifier type.** Each value of `subject_identifier_types_supported` is a URI scheme name (`"https"`, where the text suggested `"https:"`) or `did:` and a method; an authorization server MUST support the `https` type, and the member, when present, MUST include `"https"` | **Nothing to change.** The metadata lists `["https", "did:key", "did:web"]`: `https` first and unconditionally, since the CID suite, configured on every instance, verifies HTTPS subjects, as the OpenID suite does when it is enabled. `AuthorizationServerServletTest` and the conformance harness pin the list and now cite the MUST; Touchstone's new `authz-metadata-subject-identifier-types-include-https` asks only that `"https"` be among the values |
| [#310](https://github.com/w3c/lws-protocol/pull/310) (the core Working Draft of 3 December) | **Access requests and grants leave core.** Core's Access Requests and Grants section is now two editor's drafts: the **LWS Access Requests and Grants** (`lws10-access`: discovery, the data model, serialization, the endpoints, notifications) and the **LWS ODRL Access Profile** (`lws10-odrl-profile`: types, actions, assignee, targets, constraints), each with its own conformance classes and with the security and privacy considerations core had for them. Every normative sentence moved unchanged; the service types, the profile URI `https://www.w3.org/ns/lws#AccessProfile`, the vocabulary and the context are as they were | **Nothing on the wire.** Citations name the new documents and their sections (`AccessSharing`, `AcpEngine`, `LwsJson`, `LwsServlet`, `LwsStorageConfig`, `LWS`, the access grant tests, and these documents) in place of core's 11.2 and 11.3. The access request and grant services are advertised as before, with `conformsTo` the profile URI |

Verified: HalcyonLWS's 612 tests (548 + 49 + 15), ten of them new, the MCP module's 23 LWS tests, and
Halcyon and HalcyonMCP compiled against the changed module. The LWS test suite has not moved since
`7a2ba98`. Touchstone `f236958` (its re-baseline on these specifications, D-0127 and D-0128: the access
tests out of `core/`, the new MUST above; 262 tests), run locally by its `targetservers/run-all.sh`
against a target image of this branch (`cb847f3`, built from a `git archive` of it): run `c1626141`,
**237 passed, 1 failed, 24 inapplicable, conformant**. The new MUST,
`authz-metadata-subject-identifier-types-include-https`, passed, and so did the OpenID suite's six tests,
whose provider's ID Tokens carry their client in `aud`. The failure is a SHOULD added since the last
run, `move-preserves-identifier`, which asks every storage that moves resources to keep the identifier,
whatever it advertises: the target is the disk mirror, which renames a moved resource and says so
(`preservesIdentifier: false`, so the MUST twin is inapplicable), divergence 15. A first run, made while
another harness run was testing a different server, ended three index tests `cantTell` (run `006b27aa`,
235/1/3/23): their setup `POST`s timed out queued for the store's one writer, under a suite that now runs
more tests at once. The index module alone passed them (run `51d63331`, 39 passed, 4 inapplicable), as
did the full run above on a quiet machine. On an idle target a type search answers in about 10 ms and a
typed create is found by the first search after it.

## The LWS test suite

The suite was a declarative manifest with no runner: `lws10/manifest.yaml` @ `b8cb134`, every entry
`mf:Proposed`. `LwsTestSuiteConformanceTest` is its runner — one test per entry, named after it,
issuing the entry's request against a real `LwsServlet` and the embedded authorization server over a
real socket. It runs in `mvn test` as the `lws-conformance` surefire execution, in its own JVM, and
since the 19 October baseline it also exercises what that baseline added: the full discovery loop
(401 → `Link` → `resource_metadata` → authorization server metadata → a did:key credential exchanged
for the `Link`'s storage → a token whose `aud` includes it), the protected resource metadata of every
challenge it asserts, and the LWS profile over HTTP.

**Upstream reset the suite on 11 October** (`84aea55`, "reset lws10 to empty directory"): the YAML
manifest and its resources are gone, replaced by a Turtle manifest of 39 step-based tests contributed
from LWS.net (`0345523`, `2bc7d43`, `7a2ba98`, to 19 October), one of them deliberately failing
("Delete returns 999"). The entries below are therefore those of `b8cb134`, kept as regression tests;
porting the new manifest is an open item.

Every entry passes. Where an entry is stale — it predates the drafts it cites — its test asserts the
normative text instead, and says why:

| Entry | The suite expects | The drafts require (and this storage does) |
|---|---|---|
| `discovery-unauthorized-response-headers`, `discovery-get-links-storageDescription` | `Link rel="storageDescription"` → a separate description URI | `rel="https://www.w3.org/ns/lws#storage"` → the storage URI (#183) |
| `discovery-storage-description` | `GET /alice/description`, `application/lws+json`, `StorageDescription` and `AuthorizationServer` services | `GET` the storage URI: a CID document, `application/lws+cid`, with a `StorageRoot` service (#183); the authorization server is discovered from the 401 |
| `getContainer-containmentIntegrity` | A member's media type as `contentType` | `format` (#219) |
| `getContainer` | A body with no `totalItems` | `totalItems` REQUIRED |
| `deleteDataResource` | `200` | "MUST respond with `204 No Content`" |
| `authz-token-exchange-invalid-resource` | `"error": "invalid_request"` | Any RFC 6749 §5.2 error; RFC 8693 §2.2.2 says `invalid_target` SHOULD be used for an unknown `resource`, and it is |

`authz-token-exchange-valid` needs a live OpenID provider to mint the subject token, so it is not in
the harness as the entry wrote it; the exchange is pinned by `TokenExchangeTest` and
`AuthorizationServerServletTest`, and the discovery test above exchanges a self-issued did:key
credential end to end. The suite's `auth/*` manifests were empty.

Running the suite is what found the #228 divergence above: `updateDataResource` sends an unconditional
`PUT`, and it was refused `428`.

## Deliberate divergences

Each of these is a choice, with the reason it was made. None is an oversight.

1. **The storage URI is the storage root container, and `Accept` chooses between them.**
   lws10-core requires a request for the storage URI to return the storage description, and
   separately requires the storage root to be a container with a listing. Here they are one
   resource — the storage's canonical URI prefixes every resource it contains, which is what lets a
   token whose `aud` names the storage cover each of them — so `Accept` chooses. lws10-core settles
   the default ("MUST return a document that conforms to the storage description resource data model
   with a media type of `application/cid`, unless content negotiation requires a different
   format"): no `Accept`, a wildcard, a browser's default and `application/cid` (or the earlier
   drafts' `application/lws+cid`) get the description, and a request that names one of the
   container's own formats (`application/ld+json`, `lws+json`, `json`, or an RDF syntax) and not a CID
   type gets the root listing — every
   container client names its format. The description is also served at the reserved `.description`
   path, which predates the requirement and is kept for existing clients. (Until the 19 October
   re-check this paragraph said the opposite of the code — that a wildcard got the listing; the code
   has served the description since #183.)

2. **Authentication credentials are still accepted directly at a storage**, alongside access tokens
   from the embedded authorization server, under `:LWSAcceptAuthenticationCredentials` (default
   `true`). lws10-core permits it — "a server MAY support additional authorization mechanisms beyond
   this baseline" — and the default is on because turning it off invalidates every credential
   existing clients of a deployment hold. Setting it `false` is what makes an exchanged token's
   audience confinement actually bite. An OpenID credential presented this way that names no client
   (no `azp`) is accepted without one, although the suite requires `azp`: OpenID Connect Core makes it
   optional when the client is the ID Token's sole audience, and providers that follow it there omit
   it. It then satisfies no client constraint, and the token endpoint will not exchange it. One that
   names a client must have it in `aud` (#315), here as at the token endpoint.

3. **One authorization server per instance, not per storage.** lws10-core allows either. RFC 8414
   fixes the metadata at `{issuer}/.well-known/lws-configuration`, so the issuer is the instance's
   origin and a token's `aud` is the storage it was minted for. A token for one storage is refused
   by every other storage of the same instance.

4. **The Keycloak bearer verifier is not a subject-token suite.** It validates an access token
   Keycloak minted for this resource server, not an authentication credential about an agent;
   exchanging one would launder a token issued for one audience into a token for another. A
   Keycloak-authenticated client exchanges its ID Token through the OpenID suite instead.

5. **A page of a Type Search result set is fetched with `GET`.** The endpoint itself accepts only
   `OPTIONS` and `QUERY`, as lws10-index's own example shows, but a page link is a different URI —
   it carries the filter, sealed — and lws10-index says page URIs "are dereferenced to retrieve
   subsequent pages". A page link this server did not seal is answered `404`, and the client
   re-sends its `QUERY`.

6. **A `purpose` constraint is accepted and never satisfied.** All five of lws10-core's
   `leftOperand` values are supported, as the access profile requires: a single `client eq` is an
   `acp:client` matcher, `dateTime` the ACP validity window, and `format`, `type` and further
   `client` constraints are checked per request against the resource as it is then. The draft does
   not say how a request states its purpose, so no request can show it meets one; a grant
   constrained by `purpose` is created but grants nothing. An operand or operator outside the
   profile is refused (422).

7. **An access grant must name a concrete `target.value`, and its `target.type` must match what
   those resources are.** The spec makes `target` optional; a grant with no target would be a
   policy over an unknown extent, which this storage will not install.

8. **`Slug` is the identity-hint header.** lws10-core's create operation describes "an optional
   suggestion for the new resource's identifier" and names no header for it (#224 removed the `Slug`
   mentions). `Slug` is the long-established spelling and is what this storage reads; the server
   still decides the final URI.

9. **The JSON-LD context is bundled, never fetched.** `https://www.w3.org/ns/lws/v1` is not
   published yet and returns 404. The context URI is emitted, as required, and a copy of the Working
   Group's CI build of the vocabulary after `9a08ff6` (sha256 `b2dda589…`, the copy Touchstone judges
   with) is bundled at `json/lws-v1.jsonld`: it is the only context the JSON-LD reader that produces a
   container's RDF in the LWS profile may load (`LwsRdf.profileRdf`). That is what lws10-core's own
   note advises ("Production systems are advised not to fetch remote JSON-LD context documents at
   runtime"). The other documents' RDF (description, type index, search, subscriptions, sharing),
   which no profile governs, still comes from `LwsRdf`'s explicit term mapping.

10. **`PATCH` is advertised only where a patch could succeed.** A non-JSON data resource omits
    `Accept-Patch` and leaves `PATCH` out of `Allow`, rather than advertising a method that would
    answer 415. lws10-core requires JSON Patch on linksets (#255), which is honoured everywhere.

11. **`:LWSSetLinkset` (`Prefer: set-linkset`) is off by default.** The combined
    content-and-metadata update is OPTIONAL, and a server that does not support it "MUST ignore the
    preference"; off is that ignore path.

12. **The authorization model is ODRL by default, or ACP** (`:LWSAccessControl`), not a scheme the
    protocol names — lws10-core deliberately leaves the policy language to the server, requiring only
    that access decisions be enforced. ODRL is the LWS ODRL access profile as the `odrl-profile`
    proposal writes it ([above](#access-control-in-odrl-7-december-2026)); ACP is Solid's. Either is
    evaluated, for queries, through the in-house `jena-permissions` fork, which is what makes the Type
    Index, Type Search and the SPARQL views authorization-filtered by construction rather than by a
    post-filter that could be forgotten.

13. **Replacing an access-control resource requires a precondition (`428` without one).** Every
    write lws10-core defines may be unconditional (#228), and here it may. The `.acr` is not one of
    them: it is this storage's access control policy (ODRL or ACP), outside the protocol, and a lost update there is not a
    lost edit but a silently changed authorization decision — a revocation that evaporates. So an
    agent cannot rewrite a policy without having read the one it replaces.

14. **The `401` challenge still carries `as_uri` and `realm`**, after `resource_metadata`, while
    `:LWSLegacyChallenge` is on (the default). #256 replaced them, but lws10-core still lets a
    challenge carry "other headers and parameters", and every client written against the earlier
    drafts finds its authorization server through `as_uri`. Turning it off sends `resource_metadata`
    (and `error`) only.

15. **A move on the disk mirror changes the resource's URI.** lws10-core says servers SHOULD preserve the
    identifier of a moved resource. On the hierarchical storage the URI *is* the file's path and the
    disk is the source of truth — a file renamed by hand is a resource renamed — so a resource that moved
    on disk has a new URI. The storage says so (`preservesIdentifier: false`), answers the move with the
    new linkset and `Content-Location`, and `301`s every previous URI, as the draft asks of a server that
    does not preserve identifiers. Link targets clients wrote, and stored content, are not rewritten (the
    `301`s cover them); neither are access grant and request documents, which stay a record of what was
    granted while the policies they installed move with the resource. The flat storages keep the
    identifier.

16. **A move cannot cross storages, mounts or file systems.** The draft lets a server refuse a move into
    another storage, and Halcyon's do (`409`). On the disk mirror a move is one atomic rename, so it is
    also refused (`409`) when it would cross a mount (`:hasMount`) or a file system, or when the resource
    is or holds a mount point — a copy-then-delete across disks would give up the atomicity the draft
    requires.

17. **On the disk mirror, `PUT` creates, and makes the missing containers above the path.** lws10-core's
    create operation is a `POST` into an existing container (a container that does not exist is *Target
    Not Found*, `404`, as it is here), and the core of 9 November 2026 notes that it does not define
    creating several levels of containers in one operation. `PUT` it defines only as an update: a `PUT`
    meant to update a resource that does not exist is `404`, as it is on the flat storages. On the mirror
    the URI is the file's path and the disk is the source of truth, so a `PUT` there is a write to a
    path, the way the disk itself works and the way Halcyon's own clients place files: it creates the
    resource and every missing container above it, authorized as an append on the nearest existing
    ancestor (`LwsServlet.putMirror`). A client that follows lws10-core never meets it, as it creates
    with `POST`, one level at a time.

18. **The media types of the drafts before 23 November 2026 are still answered.** A client that ranks
    `application/lws+json` above JSON-LD gets the same document under that name, a client that names
    `application/lws+cid` gets the storage description under it, and subscriptions and access documents
    are still accepted as `application/lws+json` (and `application/json`). Halcyon's own clients, the
    other LWS servers and the deployed lws-client libraries moved at different times, and a storage that
    stopped answering the old names would cut off every client not yet updated; nothing changes for a
    client of the current drafts, which gets JSON-LD in the profile and `application/cid`.

## Open items

- **lws10-authn-saml** — SAML 2.0 assertions. Not implemented, and there is no SAML relying party
  anywhere in this repo (`pac4j-saml` is not a dependency).
- **RFC 9449 DPoP** — not implemented. The authorization server issues bearer tokens only, and the
  metadata advertises no `dpop_signing_alg_values_supported`. A sender-constrained token would be
  worth having once a client can produce proofs; `CredentialVerifier.tryAuthenticate` already takes
  the request for exactly this.
- **The JSON-LD context digest** — lws10-core §JSON-LD Context will publish a SHA-256 of the context
  document ([#216](https://github.com/w3c/lws-protocol/issues/216)). Nothing to pin until it exists.
- **The reset LWS test suite.** `lws-contrib/lws-test-suite` restarted on 11 October as a Turtle
  manifest of step-based tests (`lws10/manifest.ttl` @ `7a2ba98`); `LwsTestSuiteConformanceTest` still
  runs the entries of the YAML manifest it replaced. Port the new entries once the manifest settles —
  on 7 December it was still `7a2ba98`, with its deliberately failing test.
- **Moves on the disk mirror, the edges.** A crash between the rename on disk and the TDB2 commit (a
  window of milliseconds) leaves a rename the reconciler takes for an external one: the content is kept,
  the subtree's types, links, ACR and owner are not. A `POST`/`PUT` into a container *while* it is being
  moved can re-create its old directory, which is then adopted as an empty container. And a moved
  resource takes a fresh sequence number, so a client paging through a type search during a move can meet
  it twice. In the Halcyon app, open handles in the reader and BeakGraph pools (kept a few minutes) can
  make a rename fail on Windows (`409`), and UI state that remembers a URI — a Zephyr page's stack, a
  colour-class document, the storage tree, a bookmark — goes stale when that resource is renamed.
- **Two spellings of schema.org.** The store's own graphs say `https://schema.org/` (`Terms.SCHEMA`:
  `size`, `expires`, `validFrom`), as does `LwsRdf`'s mapping for the documents no profile governs; the
  LWS context, and so a container's RDF in the LWS profile, says `http://schema.org/`. A SPARQL query
  over the store and the profile RDF of a listing therefore name `size` differently. Aligning the
  store needs a migration of every resource graph.
- **Access grants in the proposal's shape.** The `odrl-profile` proposal makes each `access` item an ODRL
  policy — `type` `Request` or `Agreement`, `permission` objects, the profile URI
  `https://www.w3.org/TR/lws10-odrl-profile/` — where the 3 December documents have an `AccessPolicy` with
  a target matcher and `value`s. Requests and grants still take the 3 December shape (and advertise
  `lws:AccessProfile` in `conformsTo`); under ODRL a grant is *installed* as the proposal's `Agreement`.
  Accept the proposal's shape, and advertise its profile, if it is merged.
- **ODRL `type` from `Link` headers.** The proposal says a resource's types are "the type URLs expressed
  in the HTTP `Link` headers of a Storage Resource"; a resource here advertises only its LWS type there,
  while a `type` refinement also sees the types declared for it with `Link: <T>; rel="type"` on create or
  PUT (kept in `urn:lws:system`). Advertising those in its `Link` headers would make the two agree.
- **Re-check against newer drafts.** Clone `w3c/lws-protocol` fresh and
  `git log c301ba4..` over `lws10-core`, `lws10-oauth`, `lws10-access`, `lws10-odrl-profile`,
  `lws10-index`, `lws10-notifications-webhook`, `lws10-authn-*` and `lws10-vocab` — and read each PR's
  *whole* diff, not its title: #228 was recorded here by its headline and its second half was missed. Then pull
  `lws-contrib/lws-test-suite` and `git log 7a2ba98..` over `lws10/`; a new or changed entry belongs
  in `LwsTestSuiteConformanceTest`.
