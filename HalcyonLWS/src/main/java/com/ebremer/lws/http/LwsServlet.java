package com.ebremer.lws.http;

import com.ebremer.lws.acp.AcrStore;
import com.ebremer.lws.authz.AccessControl;
import com.ebremer.lws.authz.AccessEngine;
import com.ebremer.lws.authz.NewResource;
import com.ebremer.lws.authz.Operation;
import com.ebremer.lws.authz.ResourceAttributes;
import com.ebremer.lws.auth.AgentContext;
import com.ebremer.lws.auth.BearerTokenValidator;
import com.ebremer.lws.capability.CapabilityRequest;
import com.ebremer.lws.capability.CapabilitySet;
import com.ebremer.lws.capability.EndpointCapability;
import com.ebremer.lws.capability.ResourceCapability;
import com.ebremer.lws.config.LwsSettings;
import com.ebremer.lws.config.LwsStorageConfig;
import com.ebremer.lws.json.LinksetJson;
import com.ebremer.lws.json.LwsJson;
import com.ebremer.lws.json.LwsRdf;
import com.ebremer.lws.odrl.Odrl;
import com.ebremer.lws.odrl.OdrlJson;
import com.ebremer.lws.odrl.OdrlPolicyStore;
import com.ebremer.lws.odrl.OdrlRdf;
import com.ebremer.lws.notify.Notifications;
import com.ebremer.lws.scan.LwsMetadataScanner;
import com.ebremer.lws.scan.MediaTypeFormats;
import com.ebremer.lws.search.Cursor;
import com.ebremer.lws.search.LwsQuery;
import com.ebremer.lws.search.SearchService;
import com.ebremer.lws.store.ContentStore;
import com.ebremer.lws.store.LinksetStore;
import com.ebremer.lws.store.LwsResource;
import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.store.PathKeyedStore;
import com.ebremer.lws.store.ResourceRegistry;
import com.ebremer.lws.store.ResourceType;
import com.ebremer.lws.store.naming.NamingPolicy;
import com.ebremer.lws.store.naming.Slugs;
import com.ebremer.lws.vocab.LWS;
import com.ebremer.lws.vocab.LWSX;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import jakarta.json.JsonWriter;
import jakarta.json.stream.JsonParsingException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The W3C Linked Web Storage server.
 *
 * <p><strong>Why this is a raw servlet and not a Spring {@code @RestController}.</strong>
 * The Type Search Service is driven by the HTTP {@code QUERY} method (RFC 10008).
 * Nothing in this stack knows that method: Jetty 12.1.10's {@code HttpMethod} enum
 * has no {@code QUERY}, Spring 7's {@code RequestMethod} enum has no {@code QUERY},
 * and Spring's {@code FrameworkServlet.service()} hands any method it does not
 * recognise to {@code HttpServlet.service()}, which answers <em>501 Not
 * Implemented</em>. Overriding {@link #service} bypasses that method table and
 * dispatches on the raw method string. Jetty is fine with it: its parser keeps an
 * unrecognised method as {@code _methodString} rather than rejecting the request.
 *
 * <p>One servlet class serves both configured storages. They differ only in how they
 * mint resource URIs; see {@link NamingPolicy}.
 */
public class LwsServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;
    private static final Logger LOG = LoggerFactory.getLogger(LwsServlet.class);

    private static final int PAGE_SIZE = 100;

    /**
     * The most members a container listing will ACP-check exhaustively to produce an exact
     * {@code totalItems} and last-page link. Beyond this the listing checks only the page window,
     * and {@code totalItems} becomes the (cheap, unfiltered) member count — which the spec sanctions:
     * it relaxed {@code totalItems} from MUST-accurate to SHOULD "precisely because an exact count
     * can be infeasible". Comfortably above any realistic container, so ordinary listings are
     * unaffected; it exists only to keep a pathologically large one from running one authorization
     * evaluation per member on every request.
     */
    private static final int LIST_EXACT_CAP = 2000;

    /** Cap on an inbound ACR document; policies are small and this is a parser guard. */
    private static final int MAX_ACR_BYTES = 1 << 20;

    /** Cap on an inbound patch. A patch names only what changes, so it is small. */
    private static final int MAX_PATCH_BYTES = 1 << 20;

    /**
     * The largest resource a patch will be applied to.
     *
     * <p>Not a limit better engineering could lift. Both patch formats are defined over whole
     * documents — the patch is walked against, or points into, the target's tree — so both have
     * to be parsed into memory, and there is no such thing as a streaming patch. Parsing, applying and
     * re-serializing an N-byte document costs several times N in transient heap, and it costs
     * it <em>per concurrent request</em>, so this is deliberately far below what any single
     * request could survive.
     *
     * <p>It is also kept comfortably under Parsson's own guard, which gives up at 15,000,000
     * parsed characters. That guard would otherwise fire first — and it reports a document the
     * server simply will not read as though the client had uploaded something that is not JSON.
     * Better that our limit is the one a client meets, because ours can say what it is.
     */
    private static final long MAX_PATCHABLE_BYTES = 8L << 20;

    /**
     * How deep a recursive delete will descend. Matches the ancestor walk in
     * the access engines: a resource nested deeper than this cannot inherit a policy from the
     * storage root anyway, so it could not be authorized even if it were reached.
     */
    private static final int MAX_TREE_DEPTH = 256;

    /**
     * How long a blob must have been unreferenced before the sweeper reclaims it.
     *
     * <p>This is the safety margin around the atomicity protocol. A POST writes the blob and moves
     * it into place <em>before</em> committing the TDB2 transaction that references it, so for a
     * brief window a perfectly good blob is on disk with nothing yet pointing at it. Reaping only
     * what has been unreferenced for longer than any plausible request closes that window — an hour
     * is far longer than even a whole-slide-image upload followed by its commit.
     */
    private static final long SWEEP_GRACE_MILLIS = Duration.ofHours(1).toMillis();

    /**
     * How often the orphan sweep runs, and how soon after startup the first one does. The first
     * sweep is deliberately early — a crash mid-POST leaves an orphan, and a restart is exactly when
     * you want to reclaim it — but not immediate, so it does not contend with the rest of boot.
     */
    private static final long SWEEP_PERIOD_SECONDS = Duration.ofHours(1).toSeconds();
    private static final long SWEEP_INITIAL_DELAY_SECONDS = 30;

    /**
     * One daemon thread, shared by every storage, that reclaims orphaned blobs.
     *
     * <p>Daemon so it never holds the JVM open; single-threaded because sweeping is background
     * hygiene with no deadline and there is no reason to run two at once. Static so the two storages
     * share it rather than each spinning up their own.
     */
    private static final ScheduledExecutorService SWEEPER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread th = new Thread(r, "lws-orphan-sweeper");
                th.setDaemon(true);
                return th;
            });

    private final transient LwsStorageConfig cfg;
    private transient LwsStore store;
    private transient ContentStore content;
    /** Non-null iff this storage's keys are URI paths (the {@code /W3ClwsSlash} model). */
    private transient com.ebremer.lws.store.PathKeyedStore mirror;
    /** Non-null iff this is the mirror storage: watches disk for real-time adopt/de-register. */
    private transient com.ebremer.lws.store.MirrorWatcher watcher;
    private transient NamingPolicy naming;
    private transient BearerTokenValidator auth;
    private transient Notifications notify;
    private transient com.ebremer.lws.sharing.AccessSharing sharing;
    /** The policy language this storage's access control speaks, read once from the settings at init. */
    private transient AccessControl language;
    /** Moves resources between containers when a linkset PATCH changes their {@code up} link. */
    private transient MoveHandler moves;

    /**
     * Capabilities installed on this storage — the per-resource SPARQL endpoint, the IIIF Image
     * service, the store-wide SPARQL advertisement, and future ones. Never {@code null}
     * ({@link CapabilitySet#EMPTY} when none), consulted per request in
     * {@link #serveResourceCapability} and {@link #serveEndpointCapability}, and for the storage
     * description via {@link CapabilitySet#descriptors}. See PLAN-CAPABILITY.md.
     */
    private final CapabilitySet capabilities;

    public LwsServlet(LwsStorageConfig cfg) {
        this(cfg, CapabilitySet.EMPTY);
    }

    /**
     * @param capabilities the installed capabilities (per-resource query, IIIF, store-wide SPARQL
     *     advertisement, …), or {@link CapabilitySet#EMPTY} for none.
     */
    public LwsServlet(LwsStorageConfig cfg, CapabilitySet capabilities) {
        this.cfg = cfg;
        this.capabilities = capabilities == null ? CapabilitySet.EMPTY : capabilities;
    }

    @Override
    public void init() {
        this.store = LwsStore.get();
        this.content = store.contentStore(cfg);
        this.mirror = content instanceof com.ebremer.lws.store.PathKeyedStore p ? p : null;
        this.naming = NamingPolicy.of(cfg);

        // Load the persistent secrets now, at startup, so they are in hand before any request —
        // a first-use lazy load could need a write transaction while a paginating request already
        // holds a read one, which cannot be done. Idempotent across the storages. (M3.)
        // The authorization server is among them (its signing key is persisted too) and must be up
        // before the validator below, which names it in the storage's protected resource metadata
        // and holds its verification key.
        com.ebremer.lws.search.Cursor.init(store);
        com.ebremer.lws.notify.HttpMessageSignatures.init(store);
        com.ebremer.lws.oauth.LwsAuthorizationServer.init(store);

        this.auth = new BearerTokenValidator(cfg);
        this.language = AccessControl.configured();
        this.notify = new Notifications(store, cfg, language);
        this.sharing = new com.ebremer.lws.sharing.AccessSharing(store, cfg, notify, language);
        this.moves = new MoveHandler(store, cfg, content, notify, LwsSettings.get().moveAppliesTo(cfg));
        store.initStorage(cfg);
        language.seed(store, cfg);
        notify.backfillSeqs();

        // Re-derive metadata for anything scanned by an older reader (grandfathering the
        // never-stamped without re-reading them). Cheap when there is nothing to do. (M7.)
        LwsMetadataScanner.rescanStale(store, cfg, content);

        // Reclaim orphaned blobs on a schedule. The whole atomicity design leans on something
        // doing this: a crash between a blob landing on disk and its TDB2 commit leaves an orphan,
        // and that is only *safe* because it is meant to be collected. Nothing collected it — the
        // sweeper was written and never called (M1). It also closes the Windows delete race: an
        // unlink that fails because a reader still holds the file open (NTFS refuses it, where POSIX
        // would not) leaves an unreferenced blob, and the next sweep is the retry — so no separate
        // tombstone/grace bookkeeping is needed, the reference-counted sweep subsumes it.
        SWEEPER.scheduleWithFixedDelay(this::sweepOrphans,
                SWEEP_INITIAL_DELAY_SECONDS, SWEEP_PERIOD_SECONDS, TimeUnit.SECONDS);

        // The mirror storage is disk-authoritative: reconcile at startup so anything dropped onto disk
        // while we were down is adopted, and anything removed is de-registered. Do it off the init()
        // thread — a very large mirror tree can take a while to walk and hash, and servlet init (and
        // therefore app startup) must not block on it. Runs on the shared sweeper thread at zero delay,
        // so it is serialized with the periodic reconcile rather than racing it, and the watcher we
        // start now catches anything that changes while this first pass is still in flight. The one
        // cost is a brief window where a while-down drop 404s until the pass reaches it — it self-heals
        // within that single pass, which is exactly the disk-authoritative contract.
        if (content instanceof com.ebremer.lws.store.MirrorContentStore mc) {
            SWEEPER.schedule(this::sweepOrphans, 0, TimeUnit.SECONDS);
            this.watcher = new com.ebremer.lws.store.MirrorWatcher(store, cfg, mc, content);
            this.watcher.start();
        }

        LOG.info("LWS storage {} ready", cfg.baseUri());
    }

    @Override
    public void destroy() {
        if (watcher != null) {
            watcher.stop();
        }
        super.destroy();
    }

    /**
     * Reclaim blobs in this storage's content root that TDB2 no longer references.
     *
     * <p>The set of live keys is read once, inside a read transaction; the file walk then happens
     * <em>outside</em> it. Holding a transaction across a directory tree walk would pin it open for
     * the whole sweep, and TDB2's writers must never wait on background hygiene.
     *
     * <p>Storage keys are globally unique, so the live set spans both storages and neither sweep can
     * mistake the other's blobs for orphans — though each only ever walks its own root regardless.
     */
    private void sweepOrphans() {
        try {
            if (content instanceof com.ebremer.lws.store.MirrorContentStore mc) {
                // The mirror storage is disk-authoritative, so its background hygiene is the reverse
                // of reaping: adopt files that appeared on disk, drop entries whose file is gone.
                // (Gated on the concrete disk mirror: a third-party PathKeyedStore decides its own
                // hygiene through sweepOrphans below.)
                new com.ebremer.lws.store.MirrorReconciler(store, cfg, mc, content).reconcile();
                return;
            }
            Set<String> live = store.read(this::liveStorageKeys);
            int reaped = content.sweepOrphans(live::contains, SWEEP_GRACE_MILLIS);
            if (reaped > 0) {
                LOG.info("orphan sweep of {} reclaimed {} blob(s)", content.root(), reaped);
            }
        } catch (RuntimeException e) {
            // Background hygiene: a failed sweep is logged and retried next period, never fatal.
            LOG.warn("background hygiene for {} failed", cfg.baseUri(), e);
        }
    }

    /** Every storage key TDB2 currently references, across all storages. Needs a read txn. */
    private Set<String> liveStorageKeys() {
        Set<String> keys = new HashSet<>();
        Model sys = store.system();
        for (var it = sys.listObjectsOfProperty(LWSX.storageKey); it.hasNext();) {
            RDFNode n = it.next();
            if (n.isLiteral()) {
                keys.add(n.asLiteral().getString());
            }
        }
        return keys;
    }

    public LwsStorageConfig config() {
        return cfg;
    }

    /**
     * The issuer whose access tokens this storage accepts, which its protected resource metadata
     * names ({@link com.ebremer.lws.oauth.ProtectedResourceMetadataServlet}); {@code null} until
     * {@link #init()} has run.
     */
    public String authorizationServer() {
        BearerTokenValidator a = auth;
        return a == null ? null : a.authorizationServer();
    }

    private ResourceRegistry registry() {
        return new ResourceRegistry(store, cfg);
    }

    /**
     * Everything one request needs to make an authorization decision.
     *
     * <p>Built fresh per request, never shared. The engine memoises its decisions, and
     * those decisions are specific to this agent — reusing it across requests on a
     * pooled thread would hand one user's answers to another.
     */
    private record Req(AgentContext agent, AccessEngine authz) {
    }

    /** A fresh engine in the configured policy language: one per request, and per re-check. */
    private AccessEngine engine() {
        return language.engine(store);
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        try {
            AgentContext agent = auth.authenticate(req);
            dispatch(new Req(agent, engine()), req, resp);
        } catch (Problem p) {
            p.writeTo(req, resp);
        } catch (RuntimeException | IOException e) {
            LOG.error("LWS {} {} failed", req.getMethod(), req.getRequestURI(), e);
            Problem.internal(null).writeTo(resp);
        } finally {
            // A leaked transaction would poison every *subsequent* request served by
            // this pooled Jetty thread, not merely this one.
            var ds = store.raw();
            if (ds.isInTransaction()) {
                LOG.error("transaction leaked by {} {} — aborting",
                        req.getMethod(), req.getRequestURI());
                ds.abort();
                ds.end();
            }
        }
    }

    private void dispatch(Req rq, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        // Endpoint capabilities own a reserved dot-led sub-path (e.g. .iiif), checked before
        // Target — which is about stable identity and does not know the pluggable set. The slug
        // sanitiser strips leading dots, so no client resource can collide with a reserved path.
        if (capabilities.hasEndpointCapabilities()) {
            String path = req.getPathInfo();
            String rel = (path == null || path.isEmpty() || "/".equals(path))
                    ? null : (path.startsWith("/") ? path.substring(1) : path);
            EndpointCapability endpoint = capabilities.endpointFor(rel);
            if (endpoint != null) {
                serveEndpointCapability(rq, endpoint, req, resp);
                return;
            }
        }
        Target t = Target.resolve(cfg, req);
        String method = req.getMethod().toUpperCase(Locale.ROOT);
        if (method.equals("GET") || method.equals("HEAD")) {
            // "All responses to GET and HEAD requests targeting storage resources MUST include a
            // Link header whose target is the canonical URI of the storage" — set once here, for
            // every kind of target, so no individual responder can forget it. An error response
            // resets the headers (see Problem.send) and carries its own; the 401 challenge adds
            // this link itself, which is where the spec's SHOULD for 401 is met.
            addStorageLink(resp);
            if (redirectMoved(rq, t, resp)) {
                return;
            }
        }
        switch (method) {
            case "GET" -> get(rq, t, req, resp, true);
            case "HEAD" -> get(rq, t, req, resp, false);
            case "OPTIONS" -> options(rq, t, req, resp);
            case "POST" -> post(rq, t, req, resp);
            case "PUT" -> put(rq, t, req, resp);
            case "DELETE" -> delete(rq, t, req, resp);
            case "QUERY" -> query(rq, t, req, resp);
            case "PATCH" -> patch(rq, t, req, resp);
            default -> throw Problem.notImplemented("unsupported method " + req.getMethod());
        }
    }

    // --- Linkset (RFC 9264) -------------------------------------------------

    /**
     * A resource's metadata, as a standalone linkset resource.
     *
     * <p>Server-managed relations are derived on every read rather than stored, so they
     * cannot drift from the truth: {@code up} always reflects the actual parent, and
     * {@code type} the actual type, whatever a client may once have tried to write.
     */
    private void getLinkset(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp,
            boolean body) throws IOException {
        record View(LwsResource r, java.util.Map<String, List<String>> links, String etag) {
        }
        View v = store.read(() -> {
            LwsResource r = known(rq, t.uri());
            demandOn(rq, r, Operation.READ);
            var links = serverLinks(r);
            links.putAll(LinksetStore.read(store, t.uri()));
            return new View(r, links, LinksetStore.etag(store, t.uri()));
        });

        // A linkset has one representation. A request that will not take it is a 406, rather than
        // being handed application/linkset+json under a Content-Type it said it would not accept.
        if (!MediaTypes.admits(req.getHeader("Accept"), MediaTypes.LINKSET_JSON)) {
            throw Problem.notAcceptable("the linkset is available only as " + MediaTypes.LINKSET_JSON);
        }

        agentSpecific(resp);
        resp.addHeader("Vary", "Accept");
        resp.setHeader("ETag", v.etag());
        resp.setHeader("Allow", "OPTIONS, HEAD, GET, PATCH");
        resp.setHeader("Accept-Patch", MediaTypes.ACCEPT_PATCH_JSON);
        resp.addHeader("Link", LinkHeader.link(t.uri(), "describes"));

        if (Preconditions.isNotModified(req, v.etag(), null)) {
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }
        byte[] bytes = LinksetJson.build(t.uri(), v.links()).toString()
                .getBytes(StandardCharsets.UTF_8);
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType(MediaTypes.LINKSET_JSON);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentLength(bytes.length);
        addBytesDigests(req, resp, bytes);
        if (body) {
            resp.getOutputStream().write(bytes);
        }
    }

    /** The server-managed relations of a resource's linkset, derived from the resource itself. */
    private java.util.LinkedHashMap<String, List<String>> serverLinks(LwsResource r) {
        var links = new java.util.LinkedHashMap<String, List<String>>();
        links.put(LWS.REL_STORAGE, List.of(cfg.storageRootUri()));
        links.put(LinkHeader.REL_TYPE, List.of(r.isContainer()
                ? LWS.Container.getURI() : LWS.DataResource.getURI()));
        if (r.parent() != null) {
            links.put(LinkHeader.REL_UP, List.of(r.parent()));
        }
        links.put(LinkHeader.REL_ACL, List.of(r.uri() + LwsStorageConfig.ACR_SUFFIX));
        return links;
    }

    /**
     * PATCH applies to two different things, and they are genuinely different operations.
     *
     * <p>{@code PATCH {resource}.meta} edits the resource's <em>metadata</em> — the links in
     * its linkset. {@code PATCH {resource}} edits its <em>content</em>, the bytes themselves.
     * Both take JSON Patch, the format lws10-core requires a server to support at minimum
     * (w3c/lws-protocol#255), and JSON Merge Patch, which it required before; but they touch
     * different stores and fail in different ways.
     */
    private void patch(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        switch (t.kind()) {
            case LINKSET -> patchLinkset(rq, t, req, resp);
            case RESOURCE -> patchContent(rq, t, req, resp);
            default -> throw Problem.methodNotAllowed(
                    "PATCH is defined on a data resource and on any resource's linkset",
                    allowFor(t.kind(), null));
        }
    }

    /**
     * Update a resource's metadata with a JSON Patch or a JSON Merge Patch.
     *
     * <p>A JSON Patch (RFC 6902), the format lws10-core requires (w3c/lws-protocol#255), applies to
     * the linkset document a GET returns, so its operations point where the client read: {@code
     * /linkset/0/license} is the resource's own link context object. What it leaves must still be
     * a linkset document for this resource with its server-managed links unchanged, and its other
     * relations become the resource's user-managed links ({@link LinksetJson#userLinks}). A merge
     * patch, still accepted, overlays relations one at a time ({@link LinksetJson#relations}).
     *
     * <p>A patch that changes {@code up} asks to move the resource to another container
     * (w3c/lws-protocol#237). Where this storage moves resources it is applied by {@link MoveHandler}
     * in this same transaction, atomically with the patch's other link changes, and answered
     * {@code 204} where the resource keeps its URI and {@code 200} with the linkset at its new place
     * where it does not; elsewhere {@code up} stays server-managed, and changing it a {@code 403}.
     *
     * <p>Metadata is the one thing several actors touch concurrently — a scanner adding types
     * while an owner adds a license — and lws10-core asks clients to make these writes
     * conditional (SHOULD), rejecting a stale {@code If-Match} with 412. It no longer lets a
     * server demand one (#228 removed the 428), and an unconditional patch loses nothing
     * here: it is read, applied and replaced in one write transaction, so it applies to the
     * linkset as it stands, never to a copy the client read earlier.
     */
    private void patchLinkset(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        String ct = MediaTypes.bare(req.getContentType());
        boolean jsonPatch = MediaTypes.JSON_PATCH.equals(ct);
        if (!jsonPatch && !MediaTypes.MERGE_PATCH_JSON.equals(ct)) {
            throw Problem.unsupportedMediaType("the linkset accepts " + MediaTypes.ACCEPT_PATCH_JSON)
                    .header("Accept-Patch", MediaTypes.ACCEPT_PATCH_JSON);
        }

        byte[] raw = readBounded(req.getInputStream(), MAX_PATCH_BYTES);
        DigestFields.verify(req.getHeader("Content-Digest"), raw);
        JsonValue patch = parsePatch(raw);
        JsonArray operations = jsonPatch ? jsonPatchOperations(patch) : null;
        if (!jsonPatch && patch.getValueType() != JsonValue.ValueType.OBJECT) {
            throw Problem.badRequest("a merge patch of a linkset is a JSON object");
        }

        // Everything is decided inside the write, in RFC 9110's order: the precondition first
        // (a stale If-Match is a 412 whatever the body says), then the body. A refusal throws
        // before anything is replaced, and a throw aborts the transaction, so a rejected patch
        // leaves the linkset -- and its entity tag -- exactly as they were.
        record Outcome(String etag, MoveHandler.Moved moved, JsonObject linkset) {
        }
        Outcome out = moves.write(() -> {
            LwsResource r = known(rq, t.uri());
            demandOn(rq, r, Operation.MODIFY);
            // Compared inside the write transaction, so this is a compare-and-swap.
            Preconditions.evaluate(req, LinksetStore.etag(store, t.uri()));

            // Server-managed metadata "MUST NOT be overridden by client-provided links".
            var server = serverLinks(r);
            var current = LinksetStore.read(store, t.uri());
            List<String> serverManaged = new ArrayList<>();
            Map<String, List<String>> updated;
            JsonValue result = null;
            if (jsonPatch) {
                var links = new LinkedHashMap<>(server);
                links.putAll(current);
                try {
                    result = Json.createPatch(operations).apply(LinksetJson.build(t.uri(), links));
                } catch (JsonException e) {
                    throw Problem.conflict("the JSON Patch could not be applied to the linkset: "
                            + e.getMessage());
                }
                try {
                    updated = LinksetJson.userLinks(result, t.uri(), server, serverManaged);
                } catch (IllegalArgumentException e) {
                    throw Problem.unprocessable(e.getMessage());
                }
            } else {
                JsonObject relations;
                try {
                    relations = LinksetJson.relations(patch.asJsonObject(), t.uri(), server, serverManaged);
                } catch (IllegalArgumentException e) {
                    throw Problem.unprocessable(e.getMessage());
                }
                updated = LinksetJson.mergePatch(current, relations, new ArrayList<>());
            }
            // A changed up link is a move where this storage moves resources (lws10-core, Moving
            // Resources), and stays a server-managed relation everywhere else.
            List<String> up = null;
            if (serverManaged.contains(LinkHeader.REL_UP) && moves.enabled()) {
                serverManaged.remove(LinkHeader.REL_UP);
                up = jsonPatch ? LinksetJson.targets(result, LinkHeader.REL_UP)
                        : LinksetJson.mergeTargets(patch.asJsonObject(), LinkHeader.REL_UP)
                                .orElse(server.getOrDefault(LinkHeader.REL_UP, List.of()));
            }
            if (!serverManaged.isEmpty()) {
                throw Problem.forbidden("these relations are server-managed and cannot be set: "
                        + String.join(", ", serverManaged));
            }
            MoveHandler.Moved moved = up == null ? null
                    : moves.move(r, up, t.linksetUri(), authority(rq), rq.agent().cidUrl());
            String anchor = moved == null ? t.uri() : moved.uri();
            String etag = LinksetStore.replace(store, anchor, updated);
            JsonObject linkset = null;
            if (moved != null && moved.renamed()) {
                LwsResource now = registry().find(anchor)
                        .orElseThrow(() -> Problem.internal("the resource vanished on move"));
                var links = serverLinks(now);
                links.putAll(LinksetStore.read(store, anchor));
                linkset = LinksetJson.build(anchor, links);
            }
            return new Outcome(etag, moved, linkset);
        });

        if (out.moved() != null) {
            // Posted after the commit, so a notification describes a move that happened; planned
            // inside the transaction, on the state before and after it.
            notify.deliver(out.moved().plan());
            resp.addHeader("Link", LinkHeader.link(out.moved().parent(), LinkHeader.REL_UP));
        }
        resp.setHeader("ETag", out.etag());
        if (out.linkset() == null) {
            resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        // "A server that does not preserve the identifier of a moved resource MUST respond with 200
        // OK and a representation of the updated linkset resource whose anchor is the new identifier
        // of the resource, and MUST include a Content-Location header field carrying the new
        // identifier of the linkset resource itself."
        byte[] bytes = out.linkset().toString().getBytes(StandardCharsets.UTF_8);
        agentSpecific(resp);
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setHeader("Content-Location", out.moved().uri() + LwsStorageConfig.LINKSET_SUFFIX);
        resp.setContentType(MediaTypes.LINKSET_JSON);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
    }

    /**
     * Answer a request for a renamed resource's previous URI, or its linkset's or ACR's, with
     * {@code 301} and the URI it has now, when the agent may read it there (see
     * {@link MoveHandler#redirect}); otherwise leave the request to be answered as for any URI where
     * nothing lives. Agent-specific, as every authorized response here is.
     */
    private boolean redirectMoved(Req rq, Target t, HttpServletResponse resp) {
        String to = moves.redirect(t, uri -> may(rq, uri, Operation.READ));
        if (to == null) {
            return false;
        }
        agentSpecific(resp);
        resp.setStatus(HttpServletResponse.SC_MOVED_PERMANENTLY);
        resp.setHeader("Location", to);
        resp.setContentLength(0);
        return true;
    }

    /** The agent of a request, as {@link MoveHandler} asks about it: the modes it holds, and the refusal. */
    private MoveHandler.Authority authority(Req rq) {
        return new MoveHandler.Authority(uri -> rq.authz().operations(rq.agent(), uri),
                (container, created) -> rq.authz().allowsCreate(rq.agent(), container, created),
                (op, what) -> refusal(rq, op, what));
    }

    // --- Authorization ------------------------------------------------------

    /**
     * The one answer given both for "this resource does not exist" and for "you hold no
     * access to it".
     *
     * <p>They have to be the <em>same</em> answer. If a resource the agent may not touch
     * answered 403 while a resource that was never there answered 404, the difference
     * between the two would be an oracle: an agent could walk a URI space and read off
     * exactly which resources exist purely from the status codes, without ever being
     * allowed to see one. The search-index spec names this directly — a client "must not be
     * able to discover the existence of a specific resource instance … without the required
     * authorization" — and the core spec's delete section grants the licence to do it:
     * "In cases where revealing resource existence poses a security risk, the server MAY
     * return 404 Not Found instead." Since 9 November 2026 its status table says the same of
     * every operation: a server "MAY respond with 404 Not Found instead of 403 Forbidden".
     *
     * <p>Which answer an anonymous agent gets turns on whether a challenge could tell it
     * anything. On a storage that grants the public nothing, 401 is the useful reply: it
     * names where to authenticate, and authenticating is indeed what would change the
     * answer — which is the entire purpose of a challenge. On a storage that already
     * grants the public access, it is a lie of omission. That agent is not short of
     * credentials; the resource it addressed is simply not there, and lws10-core wants that
     * said plainly — a POST into a container that does not exist is the <em>Target Not
     * Found</em> outcome, 404 (#263; until 9 November 2026 "MUST return a 404 error status
     * unless another status code is more appropriate").
     *
     * <p>The standing test is taken against the storage ROOT, never the resource in hand,
     * and that is what keeps the oracle shut. Asked of the resource it would answer 401 for
     * the ones the public may not see and 404 for the ones that were never there — exactly
     * the distinction this method exists to erase, rebuilt one level down. Asked of the
     * root it returns the same answer for every URI in the storage, so it discloses nothing
     * about any of them.
     *
     * <p>Assumes an ambient transaction.
     */
    private Problem hidden(Req rq) {
        if (!rq.agent().isAuthenticated() && !publicHasStanding(rq)) {
            return auth.unauthenticated("authentication is required to access this resource");
        }
        return Problem.notFound("no such resource");
    }

    /**
     * Whether this storage grants the anonymous public anything at all.
     *
     * <p>Any mode on the root will do, for the reason {@link #known} gives at greater
     * length: an agent holding nothing but {@code acl:Append} has still been let in, even
     * though it may not look inside.
     *
     * <p>Assumes an ambient transaction.
     */
    private boolean publicHasStanding(Req rq) {
        return !rq.authz().operations(rq.agent(), cfg.storageRootUri()).isEmpty();
    }

    /**
     * Resolve a resource the agent is entitled to know exists, or fail without saying which
     * of the two reasons applied.
     *
     * <p>An agent is entitled to know a resource exists iff it holds <strong>at least one
     * access mode</strong> on it.
     *
     * <p>Note that the test is "any mode", not "Read", and the distinction is load-bearing.
     * An agent granted only {@code acl:Append} on a container holds the inbox pattern — it
     * may post there but not look inside — and it plainly already knows that container
     * exists, because somebody granted it that access. Gating on {@code Read} would hide the
     * container from it, and hiding the container would refuse the POST, which is the one
     * operation the grant was made for.
     *
     * <p>Assumes an ambient transaction.
     */
    private LwsResource known(Req rq, String uri) {
        LwsResource r = registry().find(uri).orElse(null);
        if (r == null || rq.authz().operations(rq.agent(), uri).isEmpty()) {
            throw hidden(rq);
        }
        return r;
    }

    /** {@link #known}, for a caller that is not already inside a transaction. */
    private LwsResource knownNow(Req rq, String uri) {
        return store.read(() -> known(rq, uri));
    }

    /**
     * Demand a mode on a resource the agent has already been shown to know about.
     *
     * <p>403 is safe here, and better than 404. The agent holds <em>some</em> access, so the
     * resource's existence is not a secret from it, and saying plainly which operation is
     * refused is more useful — and no less safe — than pretending the resource is not there.
     *
     * <p>Assumes an ambient transaction.
     */
    private void demandOn(Req rq, LwsResource r, Operation op) {
        demand(rq, r.uri(), op);
    }

    /**
     * Demand a mode on a URI the agent already knows exists.
     *
     * <p>Used where existence has been established some other way — a resource's parent, for
     * instance, whose URI the agent was handed in the {@code rel="up"} link of the child it
     * can already see.
     *
     * <p>Assumes an ambient transaction: an authorization decision taken in a separate read
     * transaction is a decision about a state the subsequent write may no longer be operating
     * on.
     */
    private void demand(Req rq, String uri, Operation op) {
        refuseUnless(rq, may(rq, uri, op), op, "this resource");
    }

    /**
     * Demand that the agent may create {@code created} directly within {@code container}, a
     * container it already knows exists. What is created matters: an ODRL create permission on an
     * asset collection holds only for a resource that satisfies the collection's refinements.
     *
     * <p>Assumes an ambient transaction.
     */
    private void demandCreate(Req rq, LwsResource container, NewResource created) {
        refuseUnless(rq, rq.authz().allowsCreate(rq.agent(), container.uri(), created),
                Operation.CREATE, "this resource");
    }

    /**
     * The resource a create request describes, as a policy refining a create sees it: its media
     * type and its types, the LWS type and those declared with {@code Link: <T>; rel="type"}.
     */
    private static NewResource newResource(HttpServletRequest req, boolean container, String mediaType) {
        Set<String> types = new LinkedHashSet<>();
        types.add(container ? LWS.Container.getURI() : LWS.DataResource.getURI());
        types.addAll(LinkHeader.declaredTypes(LinkHeader.parse(req)));
        String format = container ? ResourceAttributes.CONTAINER_FORMAT
                : mediaType == null ? null : ResourceAttributes.mediaTypeEssence(mediaType);
        return new NewResource(format, types);
    }

    /** Non-throwing form, for filtering a listing rather than rejecting a request. */
    private boolean may(Req rq, String uri, Operation op) {
        return rq.authz().allows(rq.agent(), uri, op);
    }

    private void refuseUnless(Req rq, boolean granted, Operation op, String what) {
        if (granted) {
            return;
        }
        throw refusal(rq, op, what);
    }

    /** The refusal of {@code op}: a challenge for an anonymous agent, 403 for one we know. */
    private Problem refusal(Req rq, Operation op, String what) {
        String verb = op.verb();
        if (!rq.agent().isAuthenticated()) {
            return auth.unauthenticated("authentication is required to " + verb + " " + what);
        }
        return Problem.forbidden("the agent may not " + verb + " " + what);
    }

    // --- Read ---------------------------------------------------------------

    private void get(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp,
            boolean body) throws IOException {
        switch (t.kind()) {
            // The storage description is how a client discovers where to authenticate, so it
            // cannot itself require authentication -- and it is the one response here that is
            // identical for every caller. Sharing it is the point of a discovery document, so
            // it is the only one marked public. The max-age stays short because the storage's
            // webhook verification key is published in it.
            case DESCRIPTION -> sendDescription(req, resp, body);
            case TYPE_INDEX -> typeIndex(rq, req, resp, body);
            // A search is a QUERY, not a GET (w3c/lws-protocol#179). A GET is honoured only on
            // a page link, which carries the filter it belongs to in the sealed `q` token; the
            // bare endpoint answers 405 and names QUERY, so a client that followed a page link
            // can page on while one that tried to search by URL is told how to.
            case TYPE_SEARCH -> {
                String token = req.getParameter(SEARCH_FILTER_PARAM);
                if (token == null) {
                    throw Problem.methodNotAllowed("a search is an HTTP QUERY with an "
                            + MediaTypes.LWS_QUERY_JSON + " filter", ALLOW_SEARCH)
                            .header("Accept-Query", MediaTypes.LWS_QUERY_JSON);
                }
                typeSearch(rq, LwsQuery.decode(token), req, resp, body);
            }
            case ACR -> getAcr(rq, t, req, resp, body);
            case LINKSET -> getLinkset(rq, t, req, resp, body);
            // Only the subscriber may see their own subscription. It carries their inbox --
            // the webhook delivery target -- and their topic URIs, which disclose that those
            // resources exist. A stranger is refused exactly as they are refused a resource
            // they hold nothing on: 404 (or 401), never a 403 that would confirm the
            // subscription is live.
            case SUBSCRIPTION -> {
                JsonObject sub = store.read(() -> {
                    if (!notify.ownedBy(rq.agent(), t.subId())) {
                        throw hidden(rq);
                    }
                    return notify.describe(t.subId());
                });
                agentSpecific(resp);
                sendJson(req, resp, sub, body);
            }
            case SUBSCRIPTIONS -> listSubscriptions(rq, t, req, resp, body);
            case ACCESS_REQUESTS -> listSharing(rq, t, req, resp, body, false);
            case ACCESS_GRANTS -> listSharing(rq, t, req, resp, body, true);
            case ACCESS_REQUEST -> getSharing(rq, t, req, resp, body, false);
            case ACCESS_GRANT -> getSharing(rq, t, req, resp, body, true);
            case STORAGE_ROOT, RESOURCE -> {
                // The storage URI is this storage's root container, and lws10-core requires a
                // request for the storage URI to answer with the storage description "unless
                // content negotiation requires a different format". So the description is the
                // default, and only an Accept naming a container format (ld+json, lws+json, json,
                // an RDF syntax) without a CID type reads the container. The description is served
                // unauthenticated exactly as it is at its own URI -- it is a discovery document,
                // identical for every caller, and a client that cannot read it cannot learn how
                // to authenticate.
                if (t.kind() == Target.Kind.STORAGE_ROOT
                        && MediaTypes.prefersStorageDescription(req.getHeader("Accept"))) {
                    sendDescription(req, resp, body);
                    return;
                }
                // A GET carrying ?query= against a queryable resource is a per-resource SPARQL
                // request (a capability claims it); everything else is a normal read. HEAD never
                // matches — the capability's marker is the GET method.
                if (!serveResourceCapability(rq, t, req, resp)) {
                    getResource(rq, t, req, resp, body);
                }
            }
            default -> throw Problem.notFound("no such resource");
        }
    }

    /** A container-listing snapshot: the page, its links, and the (possibly inexact) total. */
    private record View(LwsResource r, String etag, long total, List<LwsJson.Item> items, long afterSeq,
            Long prevAfter, Long nextAfter, Long lastAfter) {
    }

    private void getResource(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp,
            boolean body) throws IOException {
        // One read transaction to snapshot the response, then out — streaming a
        // multi-gigabyte blob must not hold a transaction open.
        View v = store.read(() -> {
            ResourceRegistry reg = registry();
            // known() before demandOn(): a resource the agent holds nothing on is not
            // distinguishable from one that is not there, and Read is demanded only once the
            // agent has been shown to be entitled to know it exists at all.
            LwsResource r = known(rq, t.uri());
            demandOn(rq, r, Operation.READ);
            if (!r.isContainer()) {
                return new View(r, r.etag(), 0, List.of(), -1, null, null, null);
            }

            // Decoded after the authorization check, so that an unrecognised cursor cannot be
            // used to probe a container the agent may not see.
            Cursor cursor = Cursor.decode(req.getParameter("cursor"), t.uri(), CONTAINER_CURSOR);

            // Enumerating the membership (the `items` triples) is cheap; an ACP check per member
            // is not. For a container of ordinary size, checking them all to build the exact
            // visible listing is affordable and keeps totalItems and the last-page link exact.
            List<ResourceRegistry.ChildRef> members = reg.childRefs(r.uri());
            return members.size() <= LIST_EXACT_CAP
                    ? exactListing(rq, reg, r, members, cursor)
                    : boundedListing(rq, reg, r, members, cursor);
        });

        LwsResource r = v.r();
        addCommonHeaders(resp, r);

        if (!r.isContainer()) {
            Preconditions.evaluateRead(req, r.etag(), r.modified());
            if (Preconditions.isNotModified(req, r.etag(), r.modified())) {
                resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                return;
            }
            sendContent(r, req, resp, body);
            return;
        }

        // Each page is a distinct representation and needs its own validator. Sharing one
        // entity tag across every page of a container is not a cosmetic flaw: a client holding
        // page 1's tag would be answered 304 when it asked for page 2, and would then serve
        // itself page 1 out of its own cache, forever.
        String base = pageEtag(v.etag(), v.afterSeq());
        addPageLinks(resp, r.uri(), CONTAINER_CURSOR, v.prevAfter(), v.nextAfter(), v.lastAfter());

        // A container's canonical representation is JSON-LD in the LWS profile, its Content-Type
        // always naming the profile; the same page is also offered as application/lws+json (the
        // earlier drafts' name) and application/json, and its RDF in Turtle, N-Triples, N-Quads and
        // TriG — in the LWS profile, named in Content-Type when asked for (Negotiation). Negotiated first, because each RDF syntax is a distinct representation of
        // the page and carries its own entity tag (the JSON tag with a marker), and Vary: Accept
        // tells a cache to key on the negotiated type.
        Negotiation.Variant variant = Negotiation.container(req.getHeader("Accept"));
        String etag = variant.tag(base);
        resp.setHeader("ETag", etag);

        // Validated on the entity tag alone. Last-Modified belongs to the container and is the
        // same on every page, so honouring If-Modified-Since here would answer 304 to a client
        // asking for a page it has never seen. A 304 MUST still echo Vary (RFC 7232); the 200
        // gets Vary from sendContainer, so each path emits it exactly once. If-Unmodified-Since, by
        // contrast, asks about the container's state, not a page, so it is evaluated on that.
        Preconditions.evaluateRead(req, etag, r.modified());
        if (Preconditions.isNotModified(req, etag, null)) {
            resp.addHeader("Vary", "Accept");
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }
        sendContainer(req, resp, LwsJson.container(r.uri(), v.total(), v.items()), variant, body);
    }

    /**
     * Serve a request to an {@link EndpointCapability}'s reserved sub-path (e.g. {@code .iiif}).
     *
     * <p>The module owns the HTTP-method envelope and the policy: it answers {@code OPTIONS} and
     * confines endpoint capabilities to {@code GET}; for a GET it asks the capability which
     * resource the request targets, <strong>confines that to this storage</strong> (an image
     * service is a storage capability, not an open proxy), demands {@code acl:Read} through ACP,
     * and resolves the content — the same authorization a normal GET runs — before handing off to
     * {@link EndpointCapability#serve}. The capability writes only the GET response.
     */
    private void serveEndpointCapability(Req rq, EndpointCapability cap, HttpServletRequest req,
            HttpServletResponse resp) throws IOException {
        String method = req.getMethod().toUpperCase(Locale.ROOT);
        if ("OPTIONS".equals(method)) {
            resp.setHeader("Allow", "OPTIONS, GET");
            resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        if (!"GET".equals(method)) {
            throw Problem.methodNotAllowed("this endpoint supports OPTIONS and GET",
                    "OPTIONS, GET");
        }
        String target = cap.targetResource(req, cfg);
        if (target == null) {
            throw Problem.badRequest("the request does not identify a resource of this storage");
        }
        if (!target.startsWith(cfg.baseUri() + "/")) {
            throw Problem.badRequest("the identified resource must be a data resource of this storage");
        }
        record Src(LwsResource r, Path content, String ext) {
        }
        Src src = store.read(() -> {
            LwsResource r = known(rq, target);
            demandOn(rq, r, Operation.READ);
            if (r.isContainer() || r.storageKey() == null) {
                throw Problem.badRequest("the identified resource has no content");
            }
            return new Src(r, content.pathFor(r.storageKey(), r.ext()), r.ext());
        });
        cap.serve(new CapabilityRequest(req, resp, cfg, rq.agent(),
                src.r(), src.content(), src.ext()));
    }

    /**
     * Offer the request to the installed {@link ResourceCapability}s — the per-resource
     * SPARQL endpoint (and future ones) answering a request on a resource's own URL.
     *
     * <p>Two-phase, so a plain request is never slowed and a pass-through never loses its
     * body: {@link CapabilitySet#candidate} matches the request marker (headers/params only)
     * and gates whether we resolve at all; {@link ResourceCapability#claims} then decides from
     * the resolved resource's metadata whether the capability takes it. Only once it does are
     * {@code known} + {@code acl:Read} demanded and the content resolved — the same envelope a
     * normal GET runs in — before {@link ResourceCapability#serve}.
     *
     * @return true if a capability served the request (response written); false to continue
     *     normal LWS handling with the request untouched
     */
    private boolean serveResourceCapability(Req rq, Target t, HttpServletRequest req,
            HttpServletResponse resp) throws IOException {
        if (!capabilities.hasResourceCapabilities()) {
            return false;
        }
        ResourceCapability cap = capabilities.candidate(req);
        if (cap == null) {
            return false;
        }
        // Resolve metadata to ask claims(). A find() without authorization is safe here: the
        // claim result is not observable to the agent — a claimed request is authorized below,
        // and a passed-through one is authorized by the normal handler it falls to — so this
        // cannot become an existence oracle.
        LwsResource meta = store.read(() -> registry().find(t.uri()).orElse(null));
        if (meta == null || !cap.claims(meta, req)) {
            return false;
        }
        // Claimed. Authorize exactly as a GET would (uniform existence-hiding via known()), then
        // resolve the content, in one read transaction. serve() runs outside it: the query
        // executes against the resource's own content, not TDB, and must not hold a txn while
        // streaming.
        record Src(LwsResource r, Path content, String ext) {
        }
        Src src = store.read(() -> {
            LwsResource r = known(rq, t.uri());
            demandOn(rq, r, Operation.READ);
            if (r.isContainer() || r.storageKey() == null) {
                // claims() already excluded containers; a data resource always has content.
                throw Problem.badRequest("this resource has no content to query");
            }
            return new Src(r, content.pathFor(r.storageKey(), r.ext()), r.ext());
        });
        cap.serve(new CapabilityRequest(req, resp, cfg, rq.agent(),
                src.r(), src.content(), src.ext()));
        return true;
    }

    /**
     * The exact listing for a container of ordinary size: the whole membership is filtered by
     * access, so {@code totalItems}, {@code prev}, {@code next} and {@code last} are all exact.
     *
     * <p>Keyset, not offset. The page begins at the first member beyond the cursor, so an insert —
     * which always takes a higher sequence — lands past every existing page and cannot push a member
     * from one page onto another, and a delete merely makes a page short. The cursor is compared
     * against the <em>visible</em> membership: members this agent may not read are filtered out
     * before the window is chosen, so no page is short because of them and no cursor stalls on a run
     * of them.
     */
    /**
     * The entity tag of a container's listing as this agent sees it.
     *
     * <p>A listing shows only the members the agent may read, so two agents can be handed
     * different bodies for the same container, and a policy change can change one agent's body
     * without touching the container. The tag is the container's version when the agent sees every
     * member -- an owner, say, whose view no grant can narrow -- and otherwise the version
     * qualified by a digest of the members it does see. So it changes exactly when this agent's
     * listing changes, and an access grant on some other resource leaves it alone; a module-wide
     * policy epoch here made every such grant a 412 for every client holding a container's tag.
     *
     * <p>A container too large to list exactly ({@link #LIST_EXACT_CAP}) is not walked for this:
     * its tag is qualified by the ACP epoch instead, as every container's used to be, which can
     * only over-invalidate. Assumes an ambient transaction.
     */
    private String agentEtag(Req rq, ResourceRegistry reg, LwsResource r) {
        List<ResourceRegistry.ChildRef> members = reg.childRefs(r.uri());
        if (members.size() > LIST_EXACT_CAP) {
            return epochEtag(r.etag());
        }
        List<ResourceRegistry.ChildRef> visible = new ArrayList<>();
        for (ResourceRegistry.ChildRef ref : members) {
            if (may(rq, ref.uri(), Operation.READ)) {
                visible.add(ref);
            }
        }
        return agentEtag(r.etag(), members, visible);
    }

    /** {@link #agentEtag(Req, ResourceRegistry, LwsResource)}, once the visible members are known. */
    private static String agentEtag(String etag, List<ResourceRegistry.ChildRef> members,
            List<ResourceRegistry.ChildRef> visible) {
        if (visible.size() == members.size()) {
            return etag;
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (ResourceRegistry.ChildRef ref : visible) {
                md.update(ref.uri().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return ResourceRegistry.qualify(etag,
                    "v" + java.util.HexFormat.of().formatHex(md.digest(), 0, 8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    /** {@code etag} qualified by the current ACP epoch; unchanged while no policy was ever written. */
    private String epochEtag(String etag) {
        long epoch = store.acpEpoch();
        return epoch == 0 ? etag : ResourceRegistry.qualify(etag, String.valueOf(epoch));
    }

    private View exactListing(Req rq, ResourceRegistry reg, LwsResource r,
            List<ResourceRegistry.ChildRef> members, Cursor cursor) {
        List<ResourceRegistry.ChildRef> visible = new ArrayList<>();
        for (ResourceRegistry.ChildRef ref : members) {
            if (may(rq, ref.uri(), Operation.READ)) {
                visible.add(ref);
            }
        }
        int start = 0;
        while (start < visible.size() && visible.get(start).seq() <= cursor.afterSeq()) {
            start++;
        }
        int end = Math.min(start + PAGE_SIZE, visible.size());

        List<LwsJson.Item> items = new ArrayList<>();
        for (int i = start; i < end; i++) {
            reg.find(visible.get(i).uri()).ifPresent(kid -> items.add(kid.asItem()));
        }

        Long next = end < visible.size() ? visible.get(end - 1).seq() : null;
        Long prev = null;
        if (start > 0) {
            int prevStart = Math.max(0, start - PAGE_SIZE);
            prev = prevStart == 0 ? -1L : visible.get(prevStart - 1).seq();
        }
        Long last = null;
        if (visible.size() > PAGE_SIZE) {
            int lastStart = ((visible.size() - 1) / PAGE_SIZE) * PAGE_SIZE;
            last = lastStart == 0 ? -1L : visible.get(lastStart - 1).seq();
        }
        return new View(r, agentEtag(r.etag(), members, visible), visible.size(), items,
                cursor.afterSeq(), prev, next, last);
    }

    /**
     * The bounded listing for a container too large to filter exhaustively. Only the page window is
     * ACP-checked — forward for the page and {@code next}, backward for {@code prev} — so the cost is
     * one authorization evaluation per member on the page, not per member in the container.
     *
     * <p>Two things are given up, both permitted. {@code totalItems} becomes the raw member count
     * rather than the count this agent may see (the spec relaxed it to SHOULD-accurate for exactly
     * this case; it over-counts when some members are hidden, which the client discovers as the true
     * end when {@code next} is absent). And {@code last} is omitted, because a jump-to-end link needs
     * the exact visible count the bounded scan deliberately never computes.
     */
    private View boundedListing(Req rq, ResourceRegistry reg, LwsResource r,
            List<ResourceRegistry.ChildRef> members, Cursor cursor) {
        long cur = cursor.afterSeq();
        int start = 0;
        while (start < members.size() && members.get(start).seq() <= cur) {
            start++;
        }

        // Forward: collect a page of visible members, then peek one more to know if `next` exists.
        List<LwsJson.Item> items = new ArrayList<>();
        long lastEmittedSeq = -1;
        Long next = null;
        for (int i = start; i < members.size(); i++) {
            if (!may(rq, members.get(i).uri(), Operation.READ)) {
                continue;
            }
            if (items.size() < PAGE_SIZE) {
                long seq = members.get(i).seq();
                reg.find(members.get(i).uri()).ifPresent(kid -> items.add(kid.asItem()));
                lastEmittedSeq = seq;
            } else {
                next = lastEmittedSeq;   // a further visible member follows the page
                break;
            }
        }

        // Backward: find the cursor that starts the previous page, if this is not the first page.
        Long prev = null;
        if (start > 0) {
            long prevCursor = -1L;   // default: the previous page is the first page
            int seen = 0;
            for (int j = start - 1; j >= 0; j--) {
                if (!may(rq, members.get(j).uri(), Operation.READ)) {
                    continue;
                }
                if (++seen == PAGE_SIZE + 1) {
                    prevCursor = members.get(j).seq();
                    break;
                }
            }
            if (seen > 0) {
                prev = prevCursor;
            }
        }

        return new View(r, epochEtag(r.etag()), members.size(), items, cur, prev, next, null);
    }

    /**
     * List the requesting agent's own webhook subscriptions.
     *
     * <p>lws10-notifications-webhook, Subscription Management: the {@code serviceEndpoint} "MUST be a URL
     * that supports GET operations to list a subscriber's active webhook subscriptions", its
     * serialization "MUST conform to the requirements for LWS Containers", and the response
     * "SHOULD support LWS Paging". This used to answer 405.
     *
     * <p>It is a container of <em>references</em>, which is what the spec describes: each item
     * carries the subscription's URL and type, and the client GETs that URL for the topics and
     * inbox. Inlining them here would put every one of an agent's delivery targets into a single
     * response, and there is no reason to.
     *
     * <p><strong>Authentication is required, and the scoping is the whole design.</strong> An
     * anonymous request is a 401, not an empty list — an empty list would say "you have none",
     * which is a claim about an agent that does not exist. And the list is the agent's <em>own</em>
     * subscriptions in <em>this</em> storage; see {@link Notifications#mine} for why both halves of
     * that matter.
     */
    private void listSubscriptions(Req rq, Target t, HttpServletRequest req,
            HttpServletResponse resp, boolean body) throws IOException {
        if (!rq.agent().isAuthenticated()) {
            throw auth.unauthenticated("authentication is required to list subscriptions");
        }

        record View(long total, List<LwsJson.Item> items, long afterSeq,
                Long prevAfter, Long nextAfter, Long lastAfter) {
        }
        View v = store.read(() -> {
            List<Notifications.SubRef> mine = notify.mine(rq.agent());
            Cursor cursor = Cursor.decode(req.getParameter("cursor"), t.uri(), SUBSCRIPTIONS_CURSOR);

            // Keyset, exactly as a container pages: seek past the cursor's sequence rather than
            // counting into the list, so a subscription created or cancelled mid-walk can neither
            // duplicate nor skip another.
            int start = 0;
            while (start < mine.size() && mine.get(start).seq() <= cursor.afterSeq()) {
                start++;
            }
            int end = Math.min(start + PAGE_SIZE, mine.size());

            List<LwsJson.Item> items = new ArrayList<>();
            for (int i = start; i < end; i++) {
                items.add(new LwsJson.Item(notify.uriOf(mine.get(i).id()),
                        List.of("WebhookSubscription"), MediaTypes.LWS_JSONLD, null, null));
            }

            Long next = end < mine.size() ? mine.get(end - 1).seq() : null;
            Long prev = null;
            if (start > 0) {
                int prevStart = Math.max(0, start - PAGE_SIZE);
                prev = prevStart == 0 ? -1L : mine.get(prevStart - 1).seq();
            }
            Long last = null;
            if (mine.size() > PAGE_SIZE) {
                int lastStart = ((mine.size() - 1) / PAGE_SIZE) * PAGE_SIZE;
                last = lastStart == 0 ? -1L : mine.get(lastStart - 1).seq();
            }
            return new View(mine.size(), items, cursor.afterSeq(), prev, next, last);
        });

        JsonObject doc = LwsJson.container(t.uri(), v.total(), v.items());

        // Digested from the body about to be sent, so it cannot fail to track it. There is no
        // version counter to lean on here, and the listing is per-agent anyway — two agents GET
        // the same URI and get different bytes, which is what Vary: Authorization is for. The
        // listing is a container, negotiated as one; each RDF syntax is a distinct representation,
        // so it validates against its own tag.
        Negotiation.Variant variant = Negotiation.container(req.getHeader("Accept"));
        String etag = variant.tag(bodyEtag(doc));

        agentSpecific(resp);
        addContainerTypeLink(resp);
        resp.setHeader("ETag", etag);
        resp.setHeader("Allow", "OPTIONS, HEAD, GET, POST");
        addPageLinks(resp, t.uri(), SUBSCRIPTIONS_CURSOR,
                v.prevAfter(), v.nextAfter(), v.lastAfter());

        if (Preconditions.isNotModified(req, etag, null)) {
            resp.addHeader("Vary", "Accept");
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }
        sendContainer(req, resp, doc, variant, body);
    }

    /** A strong entity tag over a document's exact bytes. */
    private static String bodyEtag(JsonObject doc) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(doc.toString().getBytes(StandardCharsets.UTF_8));
            return "\"s" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(d)
                    + "\"";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
    }

    // --- Container pagination -----------------------------------------------

    /** Container listings carry no filter, so the cursor's filter slot takes a fixed marker. */
    private static final String CONTAINER_CURSOR = "container";

    /**
     * The marker for the subscriptions collection. Distinct from {@link #CONTAINER_CURSOR} so that
     * a cursor issued for one kind of listing is not even syntactically a cursor for the other —
     * belt and braces, since the cursor is already sealed and bound to its collection's URI.
     */
    private static final String SUBSCRIPTIONS_CURSOR = "subscriptions";

    /**
     * The pagination links, conveyed only in {@code Link} headers and never in the body.
     *
     * <p>{@code first} is always present and is the collection's own URI: a client should never
     * need a cursor to reach the beginning. {@code next} appears only when there is a page after
     * this one — the spec requires it to be omitted on the last page, which is what tells a
     * client it has finished.
     */
    private void addPageLinks(HttpServletResponse resp, String container, String filter,
            Long prevAfter, Long nextAfter, Long lastAfter) {
        resp.addHeader("Link", LinkHeader.link(container, LinkHeader.REL_FIRST));
        if (prevAfter != null) {
            resp.addHeader("Link",
                    LinkHeader.link(pageUri(container, filter, prevAfter), LinkHeader.REL_PREV));
        }
        if (nextAfter != null) {
            resp.addHeader("Link",
                    LinkHeader.link(pageUri(container, filter, nextAfter), LinkHeader.REL_NEXT));
        }
        if (lastAfter != null) {
            resp.addHeader("Link",
                    LinkHeader.link(pageUri(container, filter, lastAfter), LinkHeader.REL_LAST));
        }
    }

    /**
     * A page URI. Opaque by construction: the cursor is HMAC-sealed and bound to this collection,
     * so it can be neither forged nor replayed against another collection, and a client is
     * expected to follow these rather than build them.
     */
    private String pageUri(String container, String filter, long afterSeq) {
        if (afterSeq < 0) {
            return container;
        }
        String c = Cursor.at(container, filter, afterSeq).encode();
        // The parameter is `cursor`, never `query`: on a resource URL `?query=` is the marker
        // for the per-resource SPARQL capability, so pagination keeps its parameter distinct.
        return container + "?cursor=" + URLEncoder.encode(c, StandardCharsets.UTF_8);
    }

    /**
     * A distinct entity tag per page.
     *
     * <p>The first page keeps the container's own tag unchanged, so that a client which GETs a
     * container and then conditionally writes or deletes it round-trips exactly the value it was
     * handed. Later pages get a derived tag, because they are different representations.
     */
    private static String pageEtag(String containerEtag, long afterSeq) {
        if (afterSeq < 0 || containerEtag == null) {
            return containerEtag;
        }
        String core = containerEtag.length() > 1
                && containerEtag.startsWith("\"") && containerEtag.endsWith("\"")
                ? containerEtag.substring(1, containerEtag.length() - 1)
                : containerEtag;
        return "\"" + core + "-p" + afterSeq + "\"";
    }

    /** How many byte ranges one request may ask for before the server declines and serves the whole. */
    private static final int MAX_RANGES = 50;
    private static final byte[] CRLF = {'\r', '\n'};

    private void sendContent(LwsResource r, HttpServletRequest req, HttpServletResponse resp,
            boolean body) throws IOException {
        long size = r.size();
        String mediaType = r.mediaType() == null ? MediaTypes.OCTET_STREAM : r.mediaType();
        resp.setHeader("Accept-Ranges", "bytes");

        // These are untrusted, agent-uploaded bytes served from the storage's own origin.
        // nosniff pins the declared type (a browser must never "discover" HTML inside a
        // text file), and the actively scriptable types are additionally served under
        // CSP sandbox: an HTML/SVG/XML document still renders when opened or embedded,
        // but as a unique opaque origin with no script — otherwise any agent with write
        // access could hand every later reader a stored XSS running as this site.
        resp.setHeader("X-Content-Type-Options", "nosniff");
        if (MediaTypes.scriptable(mediaType)) {
            resp.setHeader("Content-Security-Policy", "sandbox");
        }

        List<long[]> ranges = parseRanges(req.getHeader("Range"), size);

        // A well-formed Range nothing could satisfy -> 416 with the entity length (parseRanges
        // returns an empty list, distinct from null, only in that case).
        if (ranges != null && ranges.isEmpty()) {
            throw new Problem(416, "Range Not Satisfiable", null)
                    .header("Content-Range", "bytes */" + size);
        }

        addBinaryDigests(req, resp, r, ranges != null);

        // No range, or one this server declines (malformed, too many, amplifying): the whole entity.
        if (ranges == null) {
            resp.setContentType(mediaType);
            resp.setStatus(HttpServletResponse.SC_OK);
            resp.setContentLengthLong(size);
            if (body) {
                writeBody(r, resp, out -> copySlice(r, out, 0, size));
            }
            return;
        }

        // A single range: 206 with Content-Range, exactly as before.
        if (ranges.size() == 1) {
            long lo = ranges.get(0)[0];
            long hi = ranges.get(0)[1];
            resp.setContentType(mediaType);
            resp.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            resp.setHeader("Content-Range", "bytes " + lo + "-" + hi + "/" + size);
            resp.setContentLengthLong(hi - lo + 1);
            if (body) {
                writeBody(r, resp, out -> copySlice(r, out, lo, hi - lo + 1));
            }
            return;
        }

        // Several ranges: one multipart/byteranges entity, one body part per range (RFC 7233 §4.1).
        // The part headers and the exact Content-Length are computed up front, so the response is not
        // forced to chunked encoding. A random boundary cannot collide with binary content in practice.
        String boundary = "lws" + java.util.UUID.randomUUID().toString().replace("-", "");
        List<byte[]> partHeaders = new ArrayList<>(ranges.size());
        long total = 0;
        for (long[] rg : ranges) {
            byte[] h = ("--" + boundary + "\r\n"
                    + "Content-Type: " + mediaType + "\r\n"
                    + "Content-Range: bytes " + rg[0] + "-" + rg[1] + "/" + size + "\r\n"
                    + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            partHeaders.add(h);
            total += h.length + (rg[1] - rg[0] + 1) + CRLF.length;
        }
        byte[] closeDelim = ("--" + boundary + "--\r\n")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        total += closeDelim.length;

        resp.setContentType("multipart/byteranges; boundary=" + boundary);
        resp.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
        resp.setContentLengthLong(total);
        if (!body) {
            return;
        }
        writeBody(r, resp, out -> {
            // Probe the blob once before writing any part, so a wholly-missing blob is still a clean
            // 404/500 rather than a truncated multipart body.
            try (InputStream probe = content.read(r.storageKey(), r.ext())) {
                // Opening it is the probe: a missing blob throws here, before any part is written.
            }
            for (int i = 0; i < ranges.size(); i++) {
                long[] rg = ranges.get(i);
                out.write(partHeaders.get(i));
                copySlice(r, out, rg[0], rg[1] - rg[0] + 1);
                out.write(CRLF);
            }
            out.write(closeDelim);
        });
    }

    /**
     * Parse an RFC 7233 {@code Range} header into satisfiable inclusive {@code [from, to]} ranges.
     *
     * @return {@code null} to serve the whole entity — no range, or one this server declines
     *         (syntactically bad, more than {@link #MAX_RANGES}, or overlapping to the point of
     *         amplification): a server MAY ignore a {@code Range} it does not honour. An <em>empty</em>
     *         list when the range was well-formed but wholly unsatisfiable, which the caller answers
     *         with {@code 416}. Otherwise one entry per satisfiable range, in request order.
     */
    private static List<long[]> parseRanges(String header, long size) {
        if (header == null || !header.startsWith("bytes=") || size <= 0) {
            return null;
        }
        String[] specs = header.substring(6).split(",", -1);
        if (specs.length > MAX_RANGES) {
            return null;
        }
        List<long[]> out = new ArrayList<>();
        boolean anyWellFormed = false;
        long totalBytes = 0;
        for (String raw : specs) {
            String spec = raw.trim();
            if (spec.isEmpty()) {
                continue;
            }
            int dash = spec.indexOf('-');
            if (dash < 0) {
                return null;                    // a malformed token voids the whole header
            }
            String lo = spec.substring(0, dash).trim();
            String hi = spec.substring(dash + 1).trim();
            long from;
            long to;
            try {
                if (lo.isEmpty()) {
                    if (hi.isEmpty()) {
                        return null;            // "-" alone is malformed
                    }
                    long n = Long.parseLong(hi);
                    anyWellFormed = true;
                    if (n <= 0) {
                        continue;               // an empty suffix is unsatisfiable
                    }
                    from = Math.max(0, size - n);
                    to = size - 1;
                } else {
                    from = Long.parseLong(lo);
                    to = hi.isEmpty() ? size - 1 : Math.min(Long.parseLong(hi), size - 1);
                    anyWellFormed = true;
                    if (from > to || from < 0) {
                        continue;               // wholly past the end, or reversed: unsatisfiable
                    }
                }
            } catch (NumberFormatException e) {
                return null;                    // a malformed number voids the whole header
            }
            out.add(new long[]{from, to});
            totalBytes += to - from + 1;
        }
        if (out.isEmpty()) {
            // Well-formed but nothing satisfiable -> 416; nothing well-formed at all -> serve whole.
            return anyWellFormed ? out : null;
        }
        if (totalBytes > size) {
            return null;                        // overlap/amplification: decline, serve the whole
        }
        return out;
    }

    /** A writer of a response body that may fail because the underlying blob is gone. */
    @FunctionalInterface
    private interface BodyWriter {
        void write(OutputStream out) throws IOException;
    }

    /** Run a body writer against the response stream, mapping a vanished blob to 404 (mirror) / 500. */
    private void writeBody(LwsResource r, HttpServletResponse resp, BodyWriter w) throws IOException {
        try (OutputStream out = resp.getOutputStream()) {
            w.write(out);
        } catch (java.nio.file.NoSuchFileException e) {
            if (mirror != null) {
                // The mirror storage is disk-authoritative: a file gone from disk means the resource
                // is gone, not that the store is broken. The watcher/reconcile will de-register the
                // stale entry; the client gets a 404 now rather than the sharded store's 500.
                throw Problem.notFound("no such resource");
            }
            // For the sharded store TDB2 is the truth, so a missing blob is a broken store, not a
            // missing resource — a 404 would hide the corruption.
            LOG.error("blob missing for {} (key {})", r.uri(), r.storageKey());
            throw Problem.internal("content is unavailable");
        }
    }

    /** Copy {@code length} bytes of the resource's content, starting at {@code from}, to {@code out}. */
    private void copySlice(LwsResource r, OutputStream out, long from, long length)
            throws IOException {
        try (InputStream in = content.read(r.storageKey(), r.ext())) {
            in.skipNBytes(from);
            byte[] buf = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) {
                    break;
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
        }
    }

    // --- Access control resource -------------------------------------------

    /**
     * A resource's access control resource, {@code {resource}.acr}: its own policy, in the policy
     * language the storage is configured with — an ODRL policy ({@link #getOdrlPolicy}) or an ACP
     * access control resource. Control over the resource is what reads and replaces it, in either.
     */
    private void getAcr(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp,
            boolean body) throws IOException {
        if (language == AccessControl.ODRL) {
            getOdrlPolicy(rq, t, req, resp, body);
            return;
        }
        record View(Model acr, String etag) {
        }
        View v = store.read(() -> {
            // Control is demanded, but only of an agent already entitled to know the
            // resource exists. One that holds nothing on it is told nothing about it.
            demandOn(rq, known(rq, t.uri()), Operation.CONTROL);
            Model m = AcrStore.read(store, t.uri());
            return new View(m, AcrStore.etag(m));
        });

        // The ACR is served as Turtle. A request that will not take it is a 406.
        if (!MediaTypes.admits(req.getHeader("Accept"), MediaTypes.TURTLE)) {
            throw Problem.notAcceptable("the access control resource is available only as "
                    + MediaTypes.TURTLE);
        }

        agentSpecific(resp);
        resp.addHeader("Vary", "Accept");
        resp.setHeader("ETag", v.etag());
        resp.setHeader("Allow", "OPTIONS, HEAD, GET, PUT");
        resp.addHeader("Link", LinkHeader.link(t.uri(), "describes"));

        // After authorization, never before: an agent whose Control was revoked must be refused,
        // not handed a 304 telling it the copy it already has is still good.
        if (Preconditions.isNotModified(req, v.etag(), null)) {
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        RDFDataMgr.write(bos, v.acr(), RDFFormat.TURTLE_PRETTY);
        byte[] bytes = bos.toByteArray();

        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType(MediaTypes.TURTLE);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentLength(bytes.length);
        if (body) {
            resp.getOutputStream().write(bytes);
        }
    }

    /**
     * Replace a resource's access control resource.
     *
     * <p>Conditional, and mandatorily so: an unconditional write is 428 here, although the writes
     * lws10-core defines may be unconditional. The ACR is this storage's, not the protocol's, and
     * it is the resource where a lost update does the most harm. Two administrators editing a policy concurrently
     * would silently clobber one another, on the one resource in the system where a lost update
     * does the most damage: the loser's revocation simply evaporates, and nothing anywhere says
     * so. A grant that quietly comes back is worse than a failed request.
     */
    private void putAcr(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        if (language == AccessControl.ODRL) {
            putOdrlPolicy(rq, t, req, resp);
            return;
        }
        byte[] raw = readBounded(req.getInputStream(), MAX_ACR_BYTES);
        Model submitted = ModelFactory.createDefaultModel();
        try {
            RDFDataMgr.read(submitted, new java.io.ByteArrayInputStream(raw), Lang.TURTLE);
        } catch (RuntimeException e) {
            throw Problem.badRequest("could not parse the access control resource as Turtle");
        }

        String etag = store.write(() -> {
            demandOn(rq, known(rq, t.uri()), Operation.CONTROL);

            // Read and compared inside the write transaction, which TDB2 serializes to a single
            // writer — so this is a genuine compare-and-swap and not a check the other editor can
            // invalidate between our reading it and our acting on it.
            // Mandatory here, unlike the writes lws10-core defines: see requirePrecondition.
            Preconditions.requirePrecondition(req, AcrStore.etag(store, t.uri()));

            AcrStore.replace(store, t.uri(), submitted);

            // The tag a subsequent GET will produce, read back from the store rather than
            // computed from what was submitted: replace() adds the type triple, and the closure
            // may pull in policy nodes the submitted document only referenced.
            return AcrStore.etag(store, t.uri());
        });

        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
        resp.setHeader("ETag", etag);
    }

    /**
     * A resource's ODRL policy: the profile's JSON ({@code application/ld+json}), or Turtle when that
     * is what is asked for. A resource with no policy of its own is shown one with no rules — what its
     * containers' asset collections grant still applies to it, and is read at theirs.
     */
    private void getOdrlPolicy(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp,
            boolean body) throws IOException {
        record View(Odrl.Policy policy, String etag) {
        }
        View v = store.read(() -> {
            // Control is demanded, but only of an agent already entitled to know the resource exists.
            demandOn(rq, known(rq, t.uri()), Operation.CONTROL);
            Odrl.Policy p = OdrlPolicyStore.read(store, t.uri());
            return new View(p == null ? OdrlPolicyStore.empty(t.uri()) : p, OdrlPolicyStore.etag(store, t.uri()));
        });

        String accept = req.getHeader("Accept");
        boolean turtle = policyAsTurtle(accept);
        if (!turtle && !MediaTypes.admits(accept, MediaTypes.LD_JSON) && !MediaTypes.admits(accept, MediaTypes.JSON)) {
            throw Problem.notAcceptable("a resource's ODRL policy is available as " + MediaTypes.LD_JSON
                    + " or " + MediaTypes.TURTLE);
        }

        agentSpecific(resp);
        resp.addHeader("Vary", "Accept");
        resp.setHeader("ETag", v.etag());
        resp.setHeader("Allow", "OPTIONS, HEAD, GET, PUT");
        resp.addHeader("Link", LinkHeader.link(t.uri(), "describes"));

        // After authorization, never before: an agent whose control was revoked must be refused.
        if (Preconditions.isNotModified(req, v.etag(), null)) {
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }

        byte[] bytes;
        if (turtle) {
            Model m = ModelFactory.createDefaultModel();
            m.setNsPrefix("odrl", com.ebremer.lws.vocab.ODRL.NS);
            m.setNsPrefix("lws", LWS.NS);
            m.setNsPrefix("acp", com.ebremer.lws.vocab.ACP.NS);
            m.setNsPrefix("dct", "http://purl.org/dc/terms/");
            m.setNsPrefix("xsd", "http://www.w3.org/2001/XMLSchema#");
            OdrlRdf.write(m, v.policy());
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            RDFDataMgr.write(bos, m, RDFFormat.TURTLE_PRETTY);
            bytes = bos.toByteArray();
        } else {
            bytes = OdrlJson.write(v.policy()).toString().getBytes(StandardCharsets.UTF_8);
        }
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setContentType(turtle ? MediaTypes.TURTLE : MediaTypes.LD_JSON);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentLength(bytes.length);
        if (body) {
            resp.getOutputStream().write(bytes);
        }
    }

    /** Turtle only when it is asked for and the profile's JSON is not. */
    private static boolean policyAsTurtle(String accept) {
        if (accept == null || accept.isBlank()) {
            return false;
        }
        String a = accept.toLowerCase(Locale.ROOT);
        return a.contains(MediaTypes.TURTLE)
                && !a.contains(MediaTypes.LD_JSON) && !a.contains(MediaTypes.JSON);
    }

    /**
     * Replace a resource's ODRL policy, with the profile's JSON or with Turtle. Conditional, and
     * mandatorily so, for the reason {@link #putAcr} gives. The policy must be the resource's own —
     * identified as {@code {resource}.acr}, with every target the resource or the asset collection it
     * is the source of — and every term in it one this storage enforces; anything else is refused
     * (422), never partly applied. A policy with no rules removes the resource's own policy.
     */
    private void putOdrlPolicy(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        byte[] raw = readBounded(req.getInputStream(), MAX_ACR_BYTES);
        Odrl.Policy submitted = parseOdrlPolicy(req.getContentType(), raw, OdrlPolicyStore.policyUri(t.uri()));

        String etag = store.write(() -> {
            demandOn(rq, known(rq, t.uri()), Operation.CONTROL);
            // Compared inside the write transaction: a genuine compare-and-swap. Mandatory, as for ACP.
            Preconditions.requirePrecondition(req, OdrlPolicyStore.etag(store, t.uri()));
            OdrlPolicyStore.replace(store, t.uri(), submitted);
            return OdrlPolicyStore.etag(store, t.uri());
        });

        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
        resp.setHeader("ETag", etag);
    }

    /** A submitted ODRL policy, read by its media type. */
    private static Odrl.Policy parseOdrlPolicy(String contentType, byte[] raw, String uid) {
        String type = MediaTypes.bare(contentType);
        if (MediaTypes.TURTLE.equalsIgnoreCase(type)) {
            Model m = ModelFactory.createDefaultModel();
            try {
                org.apache.jena.riot.RDFParser.create()
                        .source(new java.io.ByteArrayInputStream(raw))
                        .base(uid)
                        .lang(Lang.TURTLE)
                        .parse(m);
            } catch (RuntimeException e) {
                throw Problem.badRequest("could not parse the policy as Turtle");
            }
            Set<org.apache.jena.rdf.model.Resource> policies = OdrlRdf.policyNodes(m);
            if (policies.isEmpty()) {
                if (m.isEmpty()) {
                    return OdrlPolicyStore.empty(uid.substring(0, uid.length() - LwsStorageConfig.ACR_SUFFIX.length()));
                }
                throw Problem.unprocessable("the document holds no ODRL policy");
            }
            if (policies.size() > 1) {
                throw Problem.unprocessable("a resource has one policy; the document holds " + policies.size());
            }
            return OdrlRdf.read(m, policies.iterator().next(), true);
        }
        if (MediaTypes.LD_JSON.equalsIgnoreCase(type) || MediaTypes.JSON.equalsIgnoreCase(type)) {
            JsonStructure doc;
            try (JsonReader r = Json.createReader(new java.io.ByteArrayInputStream(raw))) {
                doc = r.read();
            } catch (JsonException e) {
                throw Problem.badRequest("could not parse the policy as JSON");
            }
            if (!(doc instanceof JsonObject o)) {
                throw Problem.badRequest("a policy is a JSON object");
            }
            return OdrlJson.read(o, uid);
        }
        throw Problem.unsupportedMediaType("a resource's ODRL policy is written as " + MediaTypes.LD_JSON
                + " (the LWS ODRL access profile's JSON) or " + MediaTypes.TURTLE);
    }

    // --- Create -------------------------------------------------------------

    /**
     * Create a resource in a container.
     *
     * <p>The parent is the container posted to, and a container that does not exist is the
     * <em>Target Not Found</em> outcome, a 404 (lws10-core of 9 November 2026, #263). On the
     * flat storage PUT does not create: on a URI that does not exist it is a 404, exactly as
     * the spec describes, which keeps one path on which a parent is ever assigned — the flat
     * storage has no hierarchy in its URIs to infer one from. The disk mirror's PUT is a write
     * to a path and does create, missing containers included ({@link #putMirror}): an
     * extension beyond the spec's create operation (docs/lws/conformance.md, divergence 17).
     */
    private void post(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        if (t.kind() == Target.Kind.TYPE_SEARCH) {
            // The POST form of Type Search was removed from the spec by w3c/lws-protocol#179.
            throw Problem.methodNotAllowed("a search is an HTTP QUERY with an "
                    + MediaTypes.LWS_QUERY_JSON + " filter", ALLOW_SEARCH)
                    .header("Accept-Query", MediaTypes.LWS_QUERY_JSON);
        }
        if (t.kind() == Target.Kind.SUBSCRIPTIONS) {
            subscribe(rq, req, resp);
            return;
        }
        if (t.kind() == Target.Kind.ACCESS_REQUESTS || t.kind() == Target.Kind.ACCESS_GRANTS) {
            createSharing(rq, req, resp, t.kind() == Target.Kind.ACCESS_GRANTS);
            return;
        }
        if (t.kind() != Target.Kind.RESOURCE && t.kind() != Target.Kind.STORAGE_ROOT) {
            throw Problem.methodNotAllowed("POST is only defined on a container",
                    allowFor(t.kind(), null));
        }

        // A POST carrying application/sparql-query to a data resource is a query, not a create —
        // let a resource capability claim it before the container-create path reads the body. A
        // POST to a container (including the storage root) is not claimed and falls through.
        if (serveResourceCapability(rq, t, req, resp)) {
            return;
        }

        // A cheap first look, so that a client with no business here is turned away before it
        // uploads a gigabyte. It is NOT the authorization of record — see the re-check below.
        //
        // Authorized against the CONTAINER, not the resource being made: that does not exist yet
        // and has no policy of its own. Create, not modify — adding to a container must not imply
        // the right to modify or destroy what is already in it. And known() admits an agent
        // that may create but not read, which is the inbox pattern, and exactly what this endpoint
        // exists to serve. Whether THIS resource may be created there — a policy may refine a
        // create by its media type or its types — is settled with the re-check, once it is known.
        LwsResource parent = store.read(() -> {
            LwsResource c = known(rq, t.uri());
            demandOn(rq, c, Operation.CREATE);
            return c;
        });
        if (!parent.isContainer()) {
            throw Problem.methodNotAllowed("POST is only defined on a container",
                    allowFor(t.kind(), parent));
        }

        List<LinkHeader.Parsed> links = LinkHeader.parse(req);
        boolean makeContainer = LinkHeader.declaresType(links, LWS.Container.getURI());
        // The "identity hint" lws10-core's create operation describes: "an optional suggestion for
        // the new resource's identifier. The server may use this hint but is not required to." The
        // spec names no header for it — w3c/lws-protocol#224 removed the Slug mentions it used to
        // carry — so the header is this storage's choice, and Slug is the long-established one.
        // The server still decides the final URI (see NamingPolicy and Slugs.sanitize).
        String slug = req.getHeader("Slug");
        String cidUrl = rq.agent().cidUrl();

        LwsResource created;
        if (mirror != null) {
            created = createMirror(rq, parent, makeContainer, slug, cidUrl, req);
        } else if (makeContainer) {
            NewResource made = newResource(req, true, null);
            created = store.write(() -> commitCreation(rq, parent, slug, cidUrl, made, null));
        } else {
            // Extension from the slug, else from the media type. Without this fallback a
            // whole-slide image POSTed as image/tiff with no Slug had no extension for the reader
            // to dispatch on, and so vanished into the Type Index as opaque bytes. (M2.)
            String slugExt = Slugs.extensionOf(slug);
            // Record a REAL media type when the client's was absent/opaque but the slug names a
            // known format — browsers upload .svs as application/octet-stream, and recording that
            // starves every media-type-driven consumer (the UI's viewer bindings included).
            String mediaType = MediaTypeFormats.recordedMediaType(
                    MediaTypes.bare(req.getContentType()), slugExt);
            String ext = slugExt.isEmpty() ? MediaTypeFormats.extensionFor(mediaType) : slugExt;

            // The blob is written, fsynced and moved into place BEFORE anything is committed. A
            // crash here leaves an orphan blob the sweeper collects; the reverse order would
            // leave a resource clients can list but cannot read.
            //
            // This is also where the request spends nearly all of its time — seconds for a
            // document, minutes for a whole-slide image — which is what makes the re-check
            // inside the transaction below necessary rather than fussy.
            NewResource made = newResource(req, false, mediaType);
            ContentStore.Written w = content.write(req.getInputStream(), ext);
            final String mt = mediaType;
            verifyUpload(req, w, ext);
            try {
                created = store.write(() ->
                        commitCreation(rq, parent, slug, cidUrl, made, new Content(w, mt, ext)));
            } catch (RuntimeException e) {
                // Refused, or the store rejected it. The upload is discarded rather than left
                // behind as an unreferenced blob.
                content.delete(w.key(), ext);
                throw e;
            }
            // Off the request thread: reading the metadata of a whole-slide image takes seconds
            // to minutes, and a POST must not wait for it.
            LwsMetadataScanner.enrichAsync(store, cfg, content, created);
        }
        declareTypes(req, created, true);
        declareInitialLinks(req, created);

        notify.emit("Create", created.uri(), created.isContainer(), parent.uri(),
                rq.agent().cidUrl());

        resp.setStatus(HttpServletResponse.SC_CREATED);
        resp.setHeader("Location", created.uri());
        resp.setHeader("ETag", created.etag());
        addCommonHeaders(resp, created);
        resp.setContentLength(0);
    }

    /** The bytes of a data resource, already on disk. Null when creating a container. */
    private record Content(ContentStore.Written written, String mediaType, String ext) {
    }

    /**
     * Everything a creation decides, decided inside the transaction that commits it.
     *
     * <p>Three things live here, and each was previously settled in an earlier, separate
     * transaction:
     *
     * <ol>
     *   <li><strong>Authorization.</strong> The pre-check in {@code post()} happened <em>before</em>
     *       the upload, and an upload is not a moment — it is seconds for a document and minutes
     *       for a whole-slide image. An agent whose {@code Append} was revoked one second into a
     *       long upload would still have completed the write, because nothing asked again.</li>
     *   <li><strong>Naming.</strong> {@code mint()} probed for a free name in a read transaction
     *       and the create happened in a later write transaction. Two concurrent POSTs bearing the
     *       same {@code Slug} both saw the name free and both took it — leaving one URI with two
     *       sequence numbers, two storage keys, and one orphaned blob. Deciding the name under
     *       TDB2's single writer serializes them: the second sees the first and disambiguates.</li>
     *   <li><strong>The entity tag returned to the client</strong>, which must be the one a
     *       subsequent GET will produce. Hence the closing {@code find()} rather than handing back
     *       the record we just built: only the store knows the ACP epoch folded into a container's
     *       tag.</li>
     * </ol>
     *
     * <p>The re-check uses a <strong>fresh</strong> {@link AccessEngine}. This is the trap, and it is
     * silent: {@code rq.authz()} memoises its decisions for the life of the request, so calling
     * {@code demandOn(rq, …)} here would hit the memo and cheerfully hand back the answer it
     * computed before the upload even started. A re-check against a cache of the thing being
     * re-checked is not a re-check.
     */
    /**
     * Records the types the request declares with {@code Link rel="type"} (lws10-index section 5:
     * servers SHOULD derive resource types from the Link headers a client sends on creation or
     * modification). A create takes whatever it declares; a PUT replaces the declared types only
     * when it carries a {@code rel="type"} link, so an update that says nothing about types keeps
     * them. A separate write after the one that stored the resource: index membership may be
     * eventually consistent, and a hint the store cannot keep should not fail the write.
     */
    private void declareTypes(HttpServletRequest req, LwsResource r, boolean created) {
        List<LinkHeader.Parsed> links = LinkHeader.parse(req);
        boolean saysType = links.stream().anyMatch(l -> LinkHeader.REL_TYPE.equalsIgnoreCase(l.rel()));
        List<String> types = LinkHeader.declaredTypes(links);
        if (created ? types.isEmpty() : !saysType) {
            return;
        }
        store.write(() -> registry().replaceDeclaredTypes(r.uri(), types));
    }

    /**
     * Records the other relations a POST's {@code Link} headers carry as the new resource's linkset:
     * "Clients MAY provide initial user-managed metadata for the new resource by including one or
     * more Link headers in the POST request" (lws10-core 9.2). They used to be dropped, so a
     * {@code describedby} sent on create was never searchable while the same link PATCHed into the
     * linkset was, although lws10-index requires every relation source to be "treated identically"
     * (Touchstone type-search-relation-from-link-header).
     *
     * <p>Written through {@link LinksetStore#replace}, the store a linkset PATCH writes and the Type
     * Search reads, so the two sources cannot differ. Server-managed relations ({@code type},
     * {@code up}, {@code linkset}, {@code acl}, the paging links, the storage link) are skipped, not
     * refused: "Server-managed metadata ... MUST NOT be overridden by client-provided links", and a
     * create must not fail for a hint it ignores. {@code type} is {@link #declareTypes}'s. Only
     * absolute targets are kept, as there. A PUT or PATCH does not come here: it changes content
     * only, and metadata only with {@code Prefer: set-linkset} (lws10-core 9.3). A separate write,
     * like declareTypes', so a hint the store cannot keep does not fail the create.
     */
    private void declareInitialLinks(HttpServletRequest req, LwsResource r) {
        Map<String, List<String>> links = new LinkedHashMap<>();
        for (LinkHeader.Parsed p : LinkHeader.parse(req)) {
            String rel = p.rel();
            if (LinksetJson.SERVER_MANAGED.contains(rel.toLowerCase(java.util.Locale.ROOT))
                    || !isAbsoluteUri(p.target())) {
                continue;
            }
            links.computeIfAbsent(rel, k -> new ArrayList<>()).add(p.target());
        }
        if (!links.isEmpty()) {
            store.write(() -> LinksetStore.replace(store, r.uri(), links));
        }
    }

    private static boolean isAbsoluteUri(String s) {
        try {
            java.net.URI u = new java.net.URI(s);
            return u.isAbsolute() && u.getRawSchemeSpecificPart() != null;
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    private LwsResource commitCreation(Req rq, LwsResource parent, String slug, String cidUrl,
            NewResource made, Content content) {
        boolean makeContainer = content == null;
        ResourceRegistry reg = registry();
        Req now = new Req(rq.agent(), engine());
        demandCreate(now, known(now, parent.uri()), made);

        String uri = naming.mint(parent.uri(), slug, makeContainer, reg::exists);
        Instant when = Instant.now();

        LwsResource r = makeContainer
                ? new LwsResource(uri, ResourceType.CONTAINER, List.of(),
                        null, 0, when, ResourceRegistry.containerEtag(0),
                        null, null, parent.uri(), reg.nextSeq(), cidUrl, cidUrl, null)
                : new LwsResource(uri, ResourceType.DATA_RESOURCE, List.of(),
                        content.mediaType(), content.written().size(), when,
                        ResourceRegistry.dataEtag(content.written().sha256(),
                                content.mediaType(), content.written().size()),
                        content.written().key(), content.ext(), parent.uri(),
                        reg.nextSeq(), cidUrl, cidUrl, content.written().sha256());

        reg.create(r, slug);
        return reg.find(uri).orElseThrow(() -> Problem.internal("the resource vanished on create"));
    }

    // --- The mirror storage: URI == real path, disk-authoritative -----------

    /** A resource's path under this storage's mount — the key the mirror store files it under. */
    private String keyForUri(String uri) {
        String base = cfg.baseUri() + "/";
        String rel = uri.startsWith(base) ? uri.substring(base.length()) : uri;
        return rel.endsWith("/") ? rel.substring(0, rel.length() - 1) : rel;
    }

    /** The extension of {@code key}'s last segment, lower-cased, or "" — so a reader can dispatch. */
    private static String extOfPath(String key) {
        String name = key.substring(key.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return (dot <= 0 || name.length() - dot > 16)
                ? "" : name.substring(dot).toLowerCase(java.util.Locale.ROOT);
    }

    private static final Set<String> WIN_RESERVED = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");
    private static final String WIN_ILLEGAL = "<>:\"|?*";

    /**
     * Reject a mirror PUT target the filesystem cannot represent one-to-one. Unlike POST, whose name
     * is minted and sanitised, a PUT carries the exact path — so a name the store could only keep
     * lossily (or not at all) is a 4xx, never a silent mangling that would break {@code URI == path}.
     * Validates the Windows rules (the strictest, which keeps the store exportable): illegal
     * characters, reserved device names, trailing dot/space, per-name and total length, and the
     * {@code .meta}/{@code .acr} auxiliary suffixes.
     */
    private void validateMirrorPath(String uri) {
        String rel = uri.startsWith(cfg.storageRootUri())
                ? uri.substring(cfg.storageRootUri().length()) : uri;
        if (rel.isEmpty()) {
            return;
        }
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                throw Problem.badRequest("'" + seg + "' is not a usable path segment");
            }
            for (int i = 0; i < seg.length(); i++) {
                char c = seg.charAt(i);
                if (c < 32 || WIN_ILLEGAL.indexOf(c) >= 0) {
                    throw Problem.badRequest("the name '" + seg
                            + "' contains a character a filesystem cannot store");
                }
            }
            if (seg.endsWith(".") || seg.endsWith(" ")) {
                throw Problem.badRequest("a name may not end in a dot or a space: '" + seg + "'");
            }
            if (seg.length() > 255) {
                throw Problem.badRequest("the name '" + seg + "' is too long (255 characters max)");
            }
            String stem = seg;
            int dot = seg.indexOf('.');
            if (dot > 0) {
                stem = seg.substring(0, dot);
            }
            if (WIN_RESERVED.contains(stem.toLowerCase(java.util.Locale.ROOT))) {
                throw Problem.badRequest("'" + seg + "' is a reserved device name");
            }
            String lower = seg.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(LwsStorageConfig.LINKSET_SUFFIX)
                    || lower.endsWith(LwsStorageConfig.ACR_SUFFIX)) {
                throw Problem.badRequest("a name may not end in " + LwsStorageConfig.LINKSET_SUFFIX
                        + " or " + LwsStorageConfig.ACR_SUFFIX + " (those name a resource's auxiliaries)");
            }
        }
        // The whole on-disk path must fit the filesystem's limit, with headroom for temp-file names.
        if (mirror.pathFor(keyForUri(uri), null).toString().length() > 240) {
            throw Problem.badRequest("the resulting filesystem path would be too long");
        }
    }

    /**
     * Create a resource in the mirror storage. Here the storage key <em>is</em> the URI path, so the
     * URI (and thus the on-disk location) is settled before the write. The nested URI is minted under
     * the container posted to, authorised exactly as the flat storage's create is, and the bytes land
     * at the mirror of that URI ({@code writeAt} makes the parent directories on the way).
     */
    private LwsResource createMirror(Req rq, LwsResource parent, boolean makeContainer, String slug,
            String cidUrl, HttpServletRequest req) throws IOException {
        String uri = store.read(() -> naming.mint(parent.uri(), slug, makeContainer, registry()::exists));
        String key = keyForUri(uri);

        if (makeContainer) {
            mirror.mkdirs(key);
            return store.write(() ->
                    commitMirrorCreate(rq, parent.uri(), uri, key, cidUrl, newResource(req, true, null),
                            null, null, null));
        }

        String ext = extOfPath(key);
        // Same upgrade as the object-store POST: an opaque client type with a known
        // extension records the known format (browsers send octet-stream for .svs).
        String mediaType = MediaTypeFormats.recordedMediaType(
                MediaTypes.bare(req.getContentType()), ext);
        if (ext.isEmpty()) {
            ext = MediaTypeFormats.extensionFor(mediaType);
        }
        // Outside the transaction (an upload is seconds to minutes; the single TDB2 writer must not
        // wait on it), and STAGED beside the target rather than written at it: nothing appears at
        // the minted path until the create commits. stageAt makes the parent directories on the way.
        final String mt = mediaType;
        final String fext = ext;
        try (PathKeyedStore.Staged staged = mirror.stageAt(key, req.getInputStream())) {
            ContentStore.Written w = staged.written();
            verifyUpload(req, w, fext);
            LwsResource created = store.write(() ->
                    commitMirrorCreate(rq, parent.uri(), uri, key, cidUrl, newResource(req, false, mt),
                            w, mt, fext));
            staged.publish();
            LwsMetadataScanner.enrichAsync(store, cfg, content, created);
            return created;
        }
    }

    private LwsResource commitMirrorCreate(Req rq, String parentUri, String uri, String key,
            String cidUrl, NewResource made, ContentStore.Written w, String mediaType, String ext) {
        boolean makeContainer = w == null;
        ResourceRegistry reg = registry();
        Req now = new Req(rq.agent(), engine());
        demandCreate(now, known(now, parentUri), made);
        if (reg.exists(uri)) {
            // A concurrent create took the name between mint and here; the just-written blob is
            // discarded by the caller. Rare, and never a silent overwrite.
            throw Problem.conflict("a resource already exists at " + uri);
        }
        Instant when = Instant.now();
        LwsResource r = makeContainer
                ? new LwsResource(uri, ResourceType.CONTAINER, List.of(), null, 0, when,
                        ResourceRegistry.containerEtag(0), key, null, parentUri, reg.nextSeq(), cidUrl, cidUrl, null)
                : new LwsResource(uri, ResourceType.DATA_RESOURCE, List.of(), mediaType, w.size(), when,
                        ResourceRegistry.dataEtag(w.sha256(), mediaType, w.size()), key, ext, parentUri,
                        reg.nextSeq(), cidUrl, cidUrl, w.sha256());
        reg.create(r, null);
        return reg.find(uri).orElseThrow(() -> Problem.internal("the resource vanished on create"));
    }

    /** A mirror PUT's outcome: the resource, and whether it was newly created (201) or replaced (204). */
    private record PutOutcome(LwsResource r, boolean created) {
    }

    /**
     * PUT in the mirror storage. Unlike the flat storage, PUT here MAY create: the target URI is a
     * path, so {@code PUT /W3ClwsSlash/bremer/erich/picture.jpg} creates the file and, on the way, any
     * missing container above it — the one place a parent is inferred from the URI, which only the
     * path-mirrored storage does. An existing target is replaced (compare-and-swap on the entity tag).
     */
    private void putMirror(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        String uri = t.uri();
        String key = keyForUri(uri);
        validateMirrorPath(uri);

        LwsResource existing = store.read(() -> registry().find(uri).orElse(null));
        if (existing != null && existing.isContainer()) {
            throw Problem.methodNotAllowed("a container's membership is server-managed",
                    allowFor(t.kind(), existing));
        }
        if (existing == null && mirror.exists(key, null)) {
            // The path is already occupied on disk — case-insensitively on Windows, so by a name of a
            // different letter case — or by a file dropped in but not yet adopted. Refuse rather than
            // clobber it: two URIs must never resolve to one file.
            throw Problem.conflict("a file already exists at this path on disk (possibly under a "
                    + "different letter case); choose a distinct name");
        }
        // Cheap pre-auth so a stranger is turned away before uploading; the real check is in the txn.
        store.read(() -> {
            if (existing != null) {
                demandOn(rq, existing, Operation.MODIFY);
            } else {
                demandOn(rq, known(rq, nearestExistingAncestor(registry(), uri)), Operation.CREATE);
            }
            return null;
        });

        // Prefer: set-linkset — the Link headers replace the linkset, atomically with the content.
        // Validated before the upload so a rejected combined update wastes no bytes.
        Map<String, List<String>> setLinks = setLinksetLinks(req);

        String bare = MediaTypes.bare(req.getContentType());
        String ext = extOfPath(key);
        // No Content-Type on a replace keeps the existing recorded type; otherwise the
        // same opaque-type upgrade as create (octet-stream + known extension → known type).
        String mediaType = bare == null && existing != null
                ? existing.mediaType()
                : MediaTypeFormats.recordedMediaType(bare, ext);
        if (ext.isEmpty()) {
            ext = MediaTypeFormats.extensionFor(mediaType);
        }
        final String mt = mediaType;
        final String fext = ext;
        // Staged beside the file, not written over it. commitMirrorPut is where the client's
        // If-Match is compared, and it is compared inside the write transaction on purpose — so
        // the upload it guards has to still be undoable when it fails. Writing in place made the
        // refusal meaningless: the 412 came back with the resource already overwritten, and the
        // rollback then deleted the file outright, leaving registered metadata pointing at
        // nothing. Nothing at `key` changes until the transaction has committed.
        try (PathKeyedStore.Staged staged = mirror.stageAt(key, req.getInputStream())) {
            ContentStore.Written w = staged.written();
            verifyUpload(req, w, fext);
            PutOutcome out = store.write(() ->
                    commitMirrorPut(rq, uri, key, req, mt, fext, w, setLinks));
            staged.publish();

            declareTypes(req, out.r(), out.created());
            LwsMetadataScanner.enrichAsync(store, cfg, content, out.r());
            notify.emit(out.created() ? "Create" : "Update", out.r().uri(), false, out.r().parent(),
                    rq.agent().cidUrl());

            resp.setStatus(out.created()
                    ? HttpServletResponse.SC_CREATED : HttpServletResponse.SC_NO_CONTENT);
            if (out.created()) {
                resp.setHeader("Location", out.r().uri());
            }
            resp.setHeader("ETag", out.r().etag());
            if (setLinks != null) {
                resp.setHeader("Preference-Applied", "set-linkset");
            }
            addCommonHeaders(resp, out.r());
        }
    }

    private PutOutcome commitMirrorPut(Req rq, String uri, String key, HttpServletRequest req,
            String mt, String ext, ContentStore.Written w, Map<String, List<String>> setLinks) {
        ResourceRegistry reg = registry();
        Req now = new Req(rq.agent(), engine());
        LwsResource cur = reg.find(uri).orElse(null);
        Instant when = Instant.now();

        if (cur != null) {
            demandOn(now, cur, Operation.MODIFY);
            Preconditions.evaluate(req, cur.etag(), cur.modified());
            LwsResource r = new LwsResource(uri, ResourceType.DATA_RESOURCE, cur.extraTypes(), mt,
                    w.size(), when, ResourceRegistry.dataEtag(w.sha256(), mt, w.size()), key, ext,
                    cur.parent(), cur.seq(), cur.createdBy(), cur.ownedBy(), w.sha256());
            reg.replaceContent(r);
            if (setLinks != null) {
                applySetLinkset(uri, setLinks, false);
            }
            return new PutOutcome(reg.find(uri).orElseThrow(
                    () -> Problem.internal("the resource vanished on replace")), false);
        }

        String cidUrl = rq.agent().cidUrl();
        String parentUri = ensureContainerChain(now, reg, uri, cidUrl);
        demandCreate(now, known(now, parentUri), newResource(req, false, mt));
        // After authorization, as RFC 9110 §13.2.1 orders it (a throw rolls back the chain above).
        // Nothing is here yet, so an If-Match — which names a representation that would have to
        // exist — is false, and If-None-Match: * is exactly the create this is.
        Preconditions.evaluate(req, null);
        LwsResource r = new LwsResource(uri, ResourceType.DATA_RESOURCE, List.of(), mt, w.size(), when,
                ResourceRegistry.dataEtag(w.sha256(), mt, w.size()), key, ext, parentUri,
                reg.nextSeq(), cidUrl, cidUrl, w.sha256());
        reg.create(r, null);
        if (setLinks != null) {
            applySetLinkset(uri, setLinks, false);
        }
        return new PutOutcome(reg.find(uri).orElseThrow(
                () -> Problem.internal("the resource vanished on create")), true);
    }

    /** The deepest existing container at or above {@code uri}'s parent — the storage root at worst. */
    private String nearestExistingAncestor(ResourceRegistry reg, String uri) {
        String base = cfg.storageRootUri();
        String rel = uri.startsWith(base) ? uri.substring(base.length()) : "";
        int slash = rel.lastIndexOf('/');
        String cur = base;
        String deepest = base;
        if (slash > 0) {
            for (String seg : rel.substring(0, slash).split("/")) {
                if (seg.isEmpty()) {
                    continue;
                }
                cur = cur + seg + "/";
                if (reg.exists(cur)) {
                    deepest = cur;
                } else {
                    break;
                }
            }
        }
        return deepest;
    }

    /**
     * Ensure every container above {@code resourceUri} exists, creating the missing ones top-down
     * (each a create in its parent, each inheriting the parent's policy). Returns the resource's
     * immediate parent URI. Assumes an ambient write transaction.
     */
    private String ensureContainerChain(Req now, ResourceRegistry reg, String resourceUri, String cidUrl) {
        String base = cfg.storageRootUri();
        String rel = resourceUri.substring(base.length());
        int slash = rel.lastIndexOf('/');
        if (slash < 0) {
            return base;                       // directly under the root
        }
        String cur = base;
        for (String seg : rel.substring(0, slash).split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            String childUri = cur + seg + "/";
            if (!reg.exists(childUri)) {
                demandCreate(now, known(now, cur), ResourceAttributes.newContainer());
                String key = keyForUri(childUri);
                try {
                    mirror.mkdirs(key);
                } catch (IOException e) {
                    throw Problem.internal("could not create container directory " + key);
                }
                LwsResource c = new LwsResource(childUri, ResourceType.CONTAINER, List.of(), null, 0,
                        Instant.now(), ResourceRegistry.containerEtag(0), key, null, cur,
                        reg.nextSeq(), cidUrl, cidUrl, null);
                reg.create(c, null);
            }
            cur = childUri;
        }
        return cur;
    }

    // --- Update -------------------------------------------------------------

    /**
     * The links a {@code Prefer: set-linkset} request wants written to the resource's linkset as part
     * of a combined content-and-metadata update (lws10-core), or {@code null} when the request did not
     * ask for one — or when the feature is switched off ({@code :LWSSetLinkset}), in which case the
     * preference is silently ignored, which the spec explicitly permits for a server that does not
     * support it.
     *
     * <p>Parsed and validated <em>before</em> any content is written, so a rejected combined update
     * costs no upload and stays all-or-nothing: an attempt to set a server-managed relation is 403,
     * exactly as it is on the linkset resource's own PATCH.
     */
    private Map<String, List<String>> setLinksetLinks(HttpServletRequest req) {
        if (!prefersSetLinkset(req) || !LwsSettings.get().setLinkset()) {
            return null;
        }
        Map<String, List<String>> links = new LinkedHashMap<>();
        for (LinkHeader.Parsed p : LinkHeader.parse(req)) {
            if (LinksetJson.SERVER_MANAGED.contains(p.rel())) {
                throw Problem.forbidden(
                        "this relation is server-managed and cannot be set: " + p.rel());
            }
            links.computeIfAbsent(p.rel(), k -> new ArrayList<>()).add(p.target());
        }
        // No client links to interpret — treat the preference as not applied rather than wipe the
        // linkset. A header set but stripped by a proxy, or sent without links, must not destroy
        // metadata; a client that means to clear it PATCHes the linkset resource with nulls.
        return links.isEmpty() ? null : links;
    }

    /** Whether the request carries {@code Prefer: set-linkset} (RFC 7240). */
    private static boolean prefersSetLinkset(HttpServletRequest req) {
        Enumeration<String> prefers = req.getHeaders("Prefer");
        if (prefers == null) {
            return false;
        }
        while (prefers.hasMoreElements()) {
            for (String token : prefers.nextElement().split(",")) {
                String t = token.trim();
                int eq = t.indexOf('=');
                if (eq >= 0) {
                    t = t.substring(0, eq).trim();
                }
                if ("set-linkset".equalsIgnoreCase(t)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Write set-linkset's links to the resource's linkset, inside the caller's content-write
     * transaction so the two changes commit together (the spec requires the combined update be
     * atomic). PUT replaces the linkset wholesale; PATCH partially updates it — a {@code Link} header
     * can add or replace a relation, though not remove one (that needs a PATCH of the linkset itself).
     */
    private void applySetLinkset(String uri, Map<String, List<String>> links, boolean patch) {
        if (patch) {
            Map<String, List<String>> merged = LinksetStore.read(store, uri);
            merged.putAll(links);
            LinksetStore.replace(store, uri, merged);
        } else {
            LinksetStore.replace(store, uri, links);
        }
    }

    private void put(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        if (t.kind() == Target.Kind.ACR) {
            putAcr(rq, t, req, resp);
            return;
        }
        if (t.kind() != Target.Kind.RESOURCE) {
            throw Problem.methodNotAllowed("PUT is not defined on this resource",
                    allowFor(t.kind(), null));
        }
        if (mirror != null) {
            // The path-mirrored storage infers the parent from the URI, so a PUT MAY create (with any
            // missing containers above it) as well as replace. See putMirror.
            putMirror(rq, t, req, resp);
            return;
        }

        // A cheap first look, so a client with no business here is turned away before it uploads.
        // The authorization of record is the one inside the write transaction below.
        LwsResource existing = store.read(() -> {
            LwsResource r = known(rq, t.uri());
            demandOn(rq, r, Operation.MODIFY);
            return r;
        });
        if (existing.isContainer()) {
            throw Problem.methodNotAllowed("a container's membership is server-managed",
                    allowFor(t.kind(), existing));
        }

        // Prefer: set-linkset — the Link headers replace the linkset, atomically with the content
        // below. Validated here, before the upload, so a rejected combined update wastes no bytes.
        Map<String, List<String>> setLinks = setLinksetLinks(req);

        // A resource first created without a usable extension (no Slug) gets one now, from the
        // media type, so a PUT is a second chance at enrichment. If it already had one, keep it —
        // the identity was fixed at creation. (M2.) The media type gets the same second chance:
        // no Content-Type keeps the recorded one; an opaque one with a known extension upgrades.
        String bare = MediaTypes.bare(req.getContentType());
        String existingExt = existing.ext() == null ? "" : existing.ext();
        String mediaType = bare == null
                ? existing.mediaType()
                : MediaTypeFormats.recordedMediaType(bare, existingExt);
        String ext = existingExt.isEmpty() ? MediaTypeFormats.extensionFor(mediaType) : existingExt;

        // A fresh blob under a fresh key, never an in-place overwrite: mutating bytes
        // under a concurrent reader is neither atomic nor safe.
        ContentStore.Written w = content.write(req.getInputStream(), ext);
        final String mt = mediaType;
        verifyUpload(req, w, ext);

        record Result(LwsResource r, String oldKey) {
        }
        Result res;
        try {
            res = store.write(() -> {
                ResourceRegistry reg = registry();

                // Re-authorize, with a FRESH engine. The upload above may have taken minutes,
                // and rq.authz() memoised its answer before it began — asking it again would only
                // replay the stale decision. See commitCreation() for the full note.
                Req now = new Req(rq.agent(), engine());
                LwsResource cur = known(now, t.uri());
                demandOn(now, cur, Operation.MODIFY);

                // Inside the write transaction, so this is a genuine compare-and-swap
                // rather than a check something else can invalidate before we act.
                Preconditions.evaluate(req, cur.etag(), cur.modified());

                LwsResource r = new LwsResource(cur.uri(), ResourceType.DATA_RESOURCE,
                        cur.extraTypes(), mt, w.size(), Instant.now(),
                        ResourceRegistry.dataEtag(w.sha256(), mt, w.size()),
                        w.key(), ext, cur.parent(), cur.seq(), cur.createdBy(), cur.ownedBy(), w.sha256());
                reg.replaceContent(r);
                if (setLinks != null) {
                    applySetLinkset(cur.uri(), setLinks, false);
                }
                return new Result(r, cur.storageKey());
            });
        } catch (RuntimeException e) {
            content.delete(w.key(), ext);
            throw e;
        }

        // Only now that the swap has committed is the old blob unreferenced.
        if (res.oldKey() != null && !res.oldKey().equals(w.key())) {
            content.delete(res.oldKey(), ext);
        }
        declareTypes(req, res.r(), false);
        LwsMetadataScanner.enrichAsync(store, cfg, content, res.r());
        notify.emit("Update", res.r().uri(), false, res.r().parent(), rq.agent().cidUrl());

        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
        resp.setHeader("ETag", res.r().etag());
        if (setLinks != null) {
            resp.setHeader("Preference-Applied", "set-linkset");
        }
        addCommonHeaders(resp, res.r());
    }

    /**
     * Apply a JSON Patch (RFC 6902) or a JSON Merge Patch (RFC 7396) to a data resource's
     * <em>content</em>.
     *
     * <p>lws10-core requires the first: a server "MUST minimally support JSON Patch" for partial
     * updates (w3c/lws-protocol#255; before it, the same sentence named JSON Merge Patch, which is
     * still accepted). The point is to change one field of a document without re-uploading the
     * whole thing — and, for two clients editing different fields, to let both succeed.
     *
     * <p>It applies only to a JSON representation. Both formats work on the target's JSON tree,
     * and a TIFF has no tree to point or recurse into; a resource whose content is not JSON
     * therefore gets 415. That is the right code and not 405: the method is
     * understood and supported, it is the patch <em>format</em> that cannot apply to
     * <em>that</em> resource, which is precisely the case RFC 5789 §2.2 names 415 for.
     *
     * <p>The old bytes are never edited in place. The patched document is written as a fresh
     * blob under a fresh key and the pointer flips inside the transaction, so a reader
     * downloading the old content is never reading a file being rewritten underneath it. Same
     * discipline as PUT.
     */
    private void patchContent(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        String ct = MediaTypes.bare(req.getContentType());
        boolean jsonPatch = MediaTypes.JSON_PATCH.equals(ct);
        if (!jsonPatch && !MediaTypes.MERGE_PATCH_JSON.equals(ct)) {
            throw Problem.unsupportedMediaType("a resource's content is patched with "
                    + MediaTypes.ACCEPT_PATCH_JSON)
                    .header("Accept-Patch", MediaTypes.ACCEPT_PATCH_JSON);
        }

        // Parsed first: a bad patch is the client's mistake and should cost the store nothing.
        byte[] rawPatch = readBounded(req.getInputStream(), MAX_PATCH_BYTES);
        DigestFields.verify(req.getHeader("Content-Digest"), rawPatch);
        JsonValue patch = parsePatch(rawPatch);

        LwsResource base = store.read(() -> {
            LwsResource r = known(rq, t.uri());
            demandOn(rq, r, Operation.MODIFY);
            return r;
        });
        if (base.isContainer()) {
            throw Problem.methodNotAllowed("a container's membership is server-managed",
                    allowFor(t.kind(), base));
        }
        if (!MediaTypes.isJson(base.mediaType())) {
            throw Problem.unsupportedMediaType("a patch applies only to a JSON document; this "
                    + "resource is " + base.mediaType())
                    .header("Allow", "OPTIONS, HEAD, GET, PUT, DELETE");
        }
        if (base.size() > MAX_PATCHABLE_BYTES) {
            throw Problem.conflict("this resource is " + base.size() + " bytes and a patch "
                    + "has to parse the whole document; the limit is " + MAX_PATCHABLE_BYTES);
        }

        // Prefer: set-linkset — the Link headers partially update the linkset, atomically with the
        // content patch. Validated up front so a rejected combined update costs no work.
        Map<String, List<String>> setLinks = setLinksetLinks(req);

        // Read, patch and re-serialize OUTSIDE any transaction. TDB2 has a single writer that
        // every write in this module — both storages — serializes on, so blob I/O and JSON
        // parsing must not be done while holding it. Blobs are immutable once written, so
        // reading one by key needs no transaction to be consistent.
        String ext = base.ext() == null ? "" : base.ext();
        byte[] currentBytes;
        try (InputStream in = content.read(base.storageKey(), ext)) {
            currentBytes = in.readAllBytes();
        } catch (java.nio.file.NoSuchFileException e) {
            // A concurrent replace committed and reaped the blob between resolving the resource
            // and reading it. The resource has changed, which is exactly what a precondition
            // exists to report.
            throw Problem.preconditionFailed("the resource changed while the patch was being read");
        }
        JsonValue current = parseContent(currentBytes, base);

        byte[] patched = serialize(applyPatch(jsonPatch, patch, current));
        // The mirror store's key is the URI path, so the patched bytes are STAGED beside the file
        // and published only once the swap below commits — a refused patch (either precondition,
        // or a lost re-authorization) must leave the document it could not replace exactly as it
        // is. The sharded store mints a fresh opaque key instead, so its blob is written straight
        // out and simply deleted when the swap is refused; the resource's own bytes are untouched
        // either way.
        final PathKeyedStore.Staged staged = mirror != null
                ? mirror.stageAt(keyForUri(t.uri()), new java.io.ByteArrayInputStream(patched))
                : null;
        final ContentStore.Written w = staged != null
                ? staged.written()
                : content.write(new java.io.ByteArrayInputStream(patched), ext);

        record Result(LwsResource r, String oldKey) {
        }
        Result res;
        try {
            res = store.write(() -> {
                ResourceRegistry reg = registry();

                // Fresh engine: rq.authz() memoised its answer before the patch was prepared, so
                // asking it again would only replay it. See commitCreation() for the full note.
                Req now = new Req(rq.agent(), engine());
                LwsResource cur = known(now, t.uri());
                demandOn(now, cur, Operation.MODIFY);

                // The client's compare-and-swap, evaluated under the single writer.
                Preconditions.evaluate(req, cur.etag(), cur.modified());

                // And the server's. A patch is computed against one specific document, so
                // the document it was computed against must still be the one being replaced —
                // and the client's precondition does not always establish that. `If-Match: *` is
                // satisfied by the resource merely existing, and an unconditional patch (which
                // lws10-core allows) carries no precondition at all, so without this either one
                // racing an update would overwrite that update with a document derived from the
                // version it replaced: the exact lost update If-Match is there to prevent.
                //
                // A specific If-Match already implies this, because a data resource's entity tag
                // is a digest of its content: an equal tag means equal bytes. So this only ever
                // fires on the wildcard or on no precondition, and it is cheap.
                if (!cur.etag().equals(base.etag())) {
                    throw Problem.preconditionFailed(
                            "the resource changed while the patch was being applied");
                }

                LwsResource r = new LwsResource(cur.uri(), ResourceType.DATA_RESOURCE,
                        cur.extraTypes(), cur.mediaType(), w.size(), Instant.now(),
                        ResourceRegistry.dataEtag(w.sha256(), cur.mediaType(), w.size()),
                        w.key(), ext, cur.parent(), cur.seq(), cur.createdBy(), cur.ownedBy(), w.sha256());
                reg.replaceContent(r);
                if (setLinks != null) {
                    applySetLinkset(cur.uri(), setLinks, true);
                }
                return new Result(r, cur.storageKey());
            });
            if (staged != null) {
                staged.publish();
            }
        } catch (RuntimeException | IOException e) {
            // Refused. The patched bytes are discarded rather than left behind — staged beside the
            // resource in the mirror, unreferenced in the sharded store.
            if (staged != null) {
                staged.close();
            } else {
                content.delete(w.key(), ext);
            }
            throw e;
        }

        // Only now that the swap has committed is the old blob unreferenced. In the mirror the
        // patched bytes were just published over it, so there is nothing separate to reap.
        if (res.oldKey() != null && !res.oldKey().equals(w.key())) {
            content.delete(res.oldKey(), ext);
        }
        LwsMetadataScanner.enrichAsync(store, cfg, content, res.r());
        notify.emit("Update", res.r().uri(), false, res.r().parent(), rq.agent().cidUrl());

        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
        resp.setHeader("ETag", res.r().etag());
        if (setLinks != null) {
            resp.setHeader("Preference-Applied", "set-linkset");
        }
        addCommonHeaders(resp, res.r());
    }

    /**
     * Parsing a JSON document fails in two quite different ways, and they must not be conflated.
     *
     * <p>A <strong>syntax error</strong> means the bytes are not JSON. A <strong>refusal</strong>
     * means they may be perfectly good JSON that the parser will not process: Parsson stops at
     * 1000 levels of nesting — its reader recurses, so that guard is what stands between a
     * hostile document and a {@code StackOverflowError} — and gives up past 15,000,000 parsed
     * characters. A refusal is not the document's fault, and it is not the size either: a 2 KB
     * document nested 1200 deep trips it.
     *
     * <p>Parsson signals the two inconsistently — a {@code JsonParsingException} for a syntax
     * error, a {@code JsonException} for the character cap, and a bare {@link RuntimeException}
     * for the depth cap — so a single {@code catch (RuntimeException)} silently reports all
     * three as "this is not JSON". That is a lie for two of them, and an expensive one: it sends
     * the client hunting for a defect in a document that has none.
     *
     * <p>Note {@code readValue()} rather than {@code readObject()}: a JSON Patch is an array, and
     * RFC 7396 permits a merge patch that is not an object, which replaces the target wholesale.
     */
    private static JsonValue parsePatch(byte[] raw) {
        try (JsonReader r = Json.createReader(new java.io.ByteArrayInputStream(raw))) {
            return r.readValue();
        } catch (JsonParsingException e) {
            // First: it is a subclass of JsonException, so catching that one first would eat it.
            throw Problem.badRequest("the patch is not valid JSON: " + e.getMessage());
        } catch (RuntimeException e) {
            throw Problem.badRequest("the patch is valid JSON but cannot be processed: "
                    + e.getMessage());
        }
    }

    /** As {@link #parsePatch}, for the stored bytes rather than the request body. */
    private static JsonValue parseContent(byte[] raw, LwsResource r) {
        try (JsonReader rd = Json.createReader(new java.io.ByteArrayInputStream(raw))) {
            return rd.readValue();
        } catch (JsonParsingException e) {
            throw Problem.conflict("this resource is labelled " + r.mediaType() + " but its "
                    + "content is not valid JSON, so a patch cannot be applied to it: "
                    + e.getMessage());
        } catch (RuntimeException e) {
            throw Problem.conflict("this resource's content is JSON that the parser will not "
                    + "process, so a patch cannot be applied to it: " + e.getMessage());
        }
    }

    /**
     * Serialize a patched document.
     *
     * <p>The result comes back out of the parser, so a patch necessarily reformats the document
     * it touches — whitespace and indentation the client uploaded are not preserved. That is
     * inherent to patching rather than a shortcut here: RFC 6902 and RFC 7396 are defined over
     * parsed JSON values, and JSON has no canonical byte form to restore.
     */
    private static byte[] serialize(JsonValue doc) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (JsonWriter w = Json.createWriter(bos)) {
            w.write(doc);
        }
        return bos.toByteArray();
    }

    /**
     * Apply a JSON Patch (RFC 6902) or a JSON Merge Patch (RFC 7396) to a parsed JSON document.
     *
     * <p>The two formats fail differently. A merge patch is a recursive overlay that never fails on
     * content. A JSON Patch is an array of operations, and an operation can fail — a {@code test}
     * that does not hold, a {@code remove}/{@code replace}/{@code move} of a path that is not there —
     * in which case RFC 6902 requires the <em>whole</em> patch to be rejected with nothing applied:
     * a {@code 409}. A JSON Patch also has to address into an object or array, so a JSON scalar is a
     * {@code 409}, and a body that is not an array is a malformed patch ({@code 400}).
     */
    static JsonValue applyPatch(boolean jsonPatch, JsonValue patch, JsonValue current) {
        if (!jsonPatch) {
            return Json.createMergePatch(patch).apply(current);
        }
        JsonArray operations = jsonPatchOperations(patch);
        if (!(current instanceof JsonStructure target)) {
            throw Problem.conflict("a JSON Patch addresses into an object or array, but this "
                    + "resource's content is a JSON scalar");
        }
        try {
            return Json.createPatch(operations).apply(target);
        } catch (JsonException e) {
            throw Problem.conflict("the JSON Patch could not be applied: " + e.getMessage());
        }
    }

    /** The operations RFC 6902 section 4 defines, and the member each needs besides op and path. */
    private static final Map<String, String> JSON_PATCH_OPERATIONS = Map.of(
            "add", "value", "remove", "", "replace", "value", "move", "from", "copy", "from",
            "test", "value");

    /**
     * A JSON Patch document's operations, checked for shape before anything is applied.
     *
     * <p>A malformed patch document is a {@code 400} (RFC 5789 section 2.2), and an operation the
     * resource's current state cannot take is a {@code 409}. The JSON-P implementation reports
     * both as the same exception, and only when it reaches the operation, so the shape is checked
     * here, where it is still the client's mistake: an array of objects, each with a known
     * {@code op}, a string {@code path}, and the {@code value} or {@code from} the operation needs.
     */
    static JsonArray jsonPatchOperations(JsonValue patch) {
        if (patch.getValueType() != JsonValue.ValueType.ARRAY) {
            throw Problem.badRequest("a JSON Patch (RFC 6902) must be an array of operations");
        }
        for (JsonValue v : patch.asJsonArray()) {
            if (v.getValueType() != JsonValue.ValueType.OBJECT) {
                throw Problem.badRequest("each JSON Patch operation is an object");
            }
            JsonObject op = v.asJsonObject();
            String name = op.get("op") instanceof jakarta.json.JsonString s ? s.getString() : null;
            if (name == null || !JSON_PATCH_OPERATIONS.containsKey(name)) {
                throw Problem.badRequest("a JSON Patch operation's op is one of "
                        + String.join(", ", new java.util.TreeSet<>(JSON_PATCH_OPERATIONS.keySet())));
            }
            if (!(op.get("path") instanceof jakarta.json.JsonString)) {
                throw Problem.badRequest("a JSON Patch " + name + " operation needs a string path");
            }
            String needs = JSON_PATCH_OPERATIONS.get(name);
            if (needs.equals("value") && !op.containsKey("value")
                    || needs.equals("from") && !(op.get("from") instanceof jakarta.json.JsonString)) {
                throw Problem.badRequest("a JSON Patch " + name + " operation needs " + needs);
            }
        }
        return patch.asJsonArray();
    }

    // --- Delete -------------------------------------------------------------

    private void delete(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp) {
        if (t.kind() == Target.Kind.SUBSCRIPTION) {
            // Ownership and removal in one write transaction. Checking in a read transaction
            // and removing in a write one is the same race the If-Match comparison exists to
            // close, and it costs nothing to avoid here.
            //
            // A non-owner is refused the same way a non-existent subscription is: they are not
            // entitled to learn that this id names anything. Previously this answered 403 for
            // "not yours" and 404 for "no such", which told a stranger exactly which ids were
            // live.
            store.write(() -> {
                if (!notify.ownedBy(rq.agent(), t.subId())) {
                    throw hidden(rq);
                }
                notify.remove(t.subId());
            });
            resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        if (t.kind() == Target.Kind.ACCESS_REQUEST || t.kind() == Target.Kind.ACCESS_GRANT) {
            deleteSharing(rq, t, resp, t.kind() == Target.Kind.ACCESS_GRANT);
            return;
        }
        if (t.kind() == Target.Kind.STORAGE_ROOT) {
            throw Problem.methodNotAllowed("the storage root cannot be deleted",
                    allowFor(t.kind(), null));
        }
        if (t.kind() != Target.Kind.RESOURCE) {
            throw Problem.methodNotAllowed("DELETE is not defined on this resource",
                    allowFor(t.kind(), null));
        }

        boolean recursive = "infinity".equalsIgnoreCase(
                String.valueOf(req.getHeader("Depth")).trim());

        /** What the transaction decided to destroy, and the notifications planned before it did. */
        record Doomed(LwsResource root, List<String> blobs, List<String> dirs,
                List<Notifications.Planned> plan) {
        }

        // Authorization, the precondition, and the removal all happen inside ONE write
        // transaction. That is not tidiness: a recursive delete has to authorize every
        // resource it destroys, and a delete refused halfway through must leave nothing
        // behind. Deciding in one transaction and mutating in another would allow both to
        // go wrong — and would reintroduce the very race the in-transaction If-Match check
        // exists to close.
        Doomed d = store.write(() -> {
            ResourceRegistry reg = registry();
            LwsResource r = known(rq, t.uri());

            // The delete operation, as the configured policy language defines it. ODRL names it:
            // odrl:delete on the resource. ACP has no delete mode, and its engine reads it as Write
            // on the resource AND Append on its container: removal mutates the container's items
            // as well as the resource itself, so both must permit it, or an agent with Write on a
            // member but no rights over its container could silently rewrite that container's
            // listing. (The container is not hidden from the agent: it was handed to it in the
            // rel="up" link of the child it can already see.)
            demandOn(rq, r, Operation.DELETE);

            // The subtree walk comes BEFORE the precondition, and the order is the whole point.
            //
            // lws10-core: a non-empty container deleted without recursion "MUST be rejected with
            // 409 Conflict". Checking the entity tag first made that 409 unreachable for the
            // client most likely to need it — it would be told its validator was stale, fix the
            // validator, and only then learn the request was never going to be honoured. Two
            // round trips to be told the thing that was true the first time.
            //
            // RFC 9110 §13.2.2 states it as the rule for received preconditions: ignore them when
            // the request would have failed anyway with something other than 2xx or 412. This is
            // literally that case — the 409 is neither.
            //
            // Nothing is mutated by either check, so this is purely which refusal the client is
            // told about; both still happen under the single writer, in this one transaction.
            List<LwsResource> tree = new ArrayList<>();
            collect(reg, r, tree, recursive, 0);

            // An unconditional DELETE is allowed to succeed, as every write lws10-core defines is.
            // Of DELETE it says "on success, the server MUST respond with 204 No Content. Servers
            // SHOULD support conditional requests" — an obligation to honour a validator that
            // arrives, not to require one. A client that sends a stale tag is still refused 412,
            // inside this write transaction, under TDB2's single writer.
            Preconditions.evaluate(req, r.isContainer() ? agentEtag(rq, reg, r) : r.etag(), r.modified());

            // Authorize EVERY descendant before removing ANY of them.
            //
            // A container's policy does not speak for its members. A child may carry an ACR
            // that denies this very agent — inherited policies flow down, but a descendant's
            // own access control overrides them — and a recursive delete that only checked
            // the container would destroy that child regardless. This loop is the whole
            // point of collecting the subtree before touching it.
            for (LwsResource node : tree) {
                if (node.uri().equals(r.uri()) || may(rq, node.uri(), Operation.DELETE)) {
                    continue;
                }
                // Deliberately does not name the offending resource. An agent forbidden to
                // write it may well be forbidden to read it too, and naming it here would
                // disclose a URI they were never entitled to learn. That the delete is
                // refused is the minimum the refusal can say.
                refuseUnless(rq, false, Operation.DELETE,
                        "something this container holds, so the container cannot be deleted");
            }

            // Plan the deletion notifications NOW, before anything is removed: once a resource is
            // gone its ACR and parent link are gone with it, so its read authorization can no longer
            // be judged, and a Delete notified after the fact would be suppressed for every
            // subscriber. Planning on the live state is what lets a Delete be delivered at all. With
            // batching on, the whole removed subtree is announced (one envelope per subscriber,
            // filtered to what each may see); otherwise only the container the client asked to delete.
            List<Notifications.Change> changes = new ArrayList<>();
            for (LwsResource node : tree) {
                changes.add(new Notifications.Change(
                        "Delete", node.uri(), node.isContainer(), node.parent()));
            }
            String actor = rq.agent().cidUrl();
            List<Notifications.Planned> plan = LwsSettings.get().batchNotifications()
                    ? notify.plan(changes, actor)
                    : notify.plan(List.of(new Notifications.Change(
                            "Delete", r.uri(), r.isContainer(), r.parent())), actor);

            List<String> blobs = new ArrayList<>();
            List<String> dirs = new ArrayList<>();
            // `tree` is post-order, so a member is removed before the container that holds
            // it and no step ever leaves a container pointing at something already gone.
            for (LwsResource node : tree) {
                if (!node.isContainer() && node.storageKey() != null) {
                    blobs.add(node.storageKey() + " " + (node.ext() == null ? "" : node.ext()));
                } else if (node.isContainer() && mirror != null) {
                    // The mirror storage's container is a real directory. Record it so the emptied
                    // directory is removed after its files — otherwise the reconcile, seeing the
                    // directory still on disk, would faithfully re-adopt the container it just deleted.
                    dirs.add(keyForUri(node.uri()));
                }
                reg.remove(node.uri());
                // And forget every policy that governs the node, in the SAME transaction and in both
                // policy languages. Nothing else does: policies live in urn:lws:acp and urn:lws:odrl,
                // which reg.remove() never touches, so a deleted resource's policy would otherwise
                // linger and — in the slug storage, where a URI is reused — silently govern whatever
                // is next created at that URI. (H6.) A policy this node shares with a surviving
                // resource is left intact.
                AccessControl.purge(store, node.uri());
            }
            return new Doomed(r, blobs, dirs, plan);
        });

        // Post-commit: these blobs are unreferenced now, so a failure to unlink one is
        // not the client's problem — it is an orphan, and the sweeper collects it.
        for (String k : d.blobs()) {
            int sp = k.indexOf(' ');
            content.delete(k.substring(0, sp), k.substring(sp + 1));
        }
        // Then the mirror's now-empty container directories, deepest first (tree order).
        if (mirror != null) {
            for (String dir : d.dirs()) {
                mirror.removeDir(dir);
            }
        }
        // Posted after the commit: a notification must describe something that has actually happened,
        // not something that was about to. Authorization was already worked out inside the transaction
        // above, on the pre-removal state — see the plan() call — so all that is left here is delivery.
        notify.deliver(d.plan());
        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    // --- Access requests and grants (DataSharingService) --------------------

    /** POST an access request (any authenticated agent) or grant (a controller). */
    private void createSharing(Req rq, HttpServletRequest req, HttpServletResponse resp,
            boolean grant) throws IOException {
        JsonObject doc = readSharingDocument(req);
        String uri = grant
                ? sharing.createGrant(rq.agent(), rq.authz(), doc)
                : sharing.createRequest(rq.agent(), doc);
        resp.setStatus(HttpServletResponse.SC_CREATED);
        resp.setHeader("Location", uri);
        resp.setContentLength(0);
    }

    private JsonObject readSharingDocument(HttpServletRequest req) throws IOException {
        String ct = MediaTypes.bare(req.getContentType());
        if (!MediaTypes.LWS_JSON.equals(ct) && !MediaTypes.JSON.equals(ct)
                && !MediaTypes.LD_JSON.equals(ct)) {
            throw Problem.unsupportedMediaType("an access document is " + MediaTypes.LWS_JSONLD);
        }
        byte[] raw = readBounded(req.getInputStream(), MAX_ACR_BYTES);
        try (JsonReader r = Json.createReader(new java.io.ByteArrayInputStream(raw))) {
            return r.readObject();
        } catch (RuntimeException e) {
            throw Problem.badRequest("could not parse the access document as JSON");
        }
    }

    /**
     * List the requests or grants this agent may see. A controller sees all; a requester sees the
     * requests they made; an assignee sees the grants made out to them. Anonymous is 401 — an empty
     * list would be a claim about an agent who does not exist, exactly as for the subscriptions
     * listing.
     */
    private void listSharing(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp,
            boolean body, boolean grant) throws IOException {
        if (!rq.agent().isAuthenticated()) {
            throw auth.unauthenticated("authentication is required to list access "
                    + (grant ? "grants" : "requests"));
        }
        List<LwsJson.Item> items = store.read(() -> {
            boolean controller = sharing.isController(rq.agent(), rq.authz());
            List<LwsJson.Item> out = new ArrayList<>();
            for (var ref : sharing.visible(rq.agent(), grant, controller)) {
                out.add(new LwsJson.Item(t.uri() + "/" + ref.id(),
                        List.of(grant ? "AccessGrant" : "AccessRequest"),
                        MediaTypes.LWS_JSONLD, null, null));
            }
            return out;
        });
        JsonObject doc = LwsJson.container(t.uri(), items.size(), items);
        agentSpecific(resp);
        addContainerTypeLink(resp);
        resp.setHeader("Allow", "OPTIONS, HEAD, GET, POST");
        // "the access request and access grant endpoints are LWS containers": negotiated as one.
        sendContainer(req, resp, doc, Negotiation.container(req.getHeader("Accept")), body);
    }

    /** Retrieve one access request/grant, if this agent is a party to it or the controller. */
    private void getSharing(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp,
            boolean body, boolean grant) throws IOException {
        JsonObject doc = store.read(() -> {
            boolean controller = sharing.isController(rq.agent(), rq.authz());
            if (!sharing.maySee(rq.agent(), grant, t.subId(), controller)) {
                throw hidden(rq);
            }
            return sharing.describe(grant, t.subId());
        });
        agentSpecific(resp);
        sendJson(req, resp, doc, body);
    }

    /** Cancel a request or revoke a grant. The creator or a controller may; revoking removes the ACP. */
    private void deleteSharing(Req rq, Target t, HttpServletResponse resp, boolean grant) {
        store.write(() -> {
            boolean controller = sharing.isController(rq.agent(), rq.authz());
            // Gate on visibility first, so a stranger cannot tell a live id from a dead one.
            if (!sharing.maySee(rq.agent(), grant, t.subId(), controller)) {
                throw hidden(rq);
            }
            // But only the creator or a controller may actually remove it — an assignee who can see
            // a grant may not revoke it.
            if (!controller && !sharing.ownedBy(rq.agent(), grant, t.subId())) {
                throw Problem.forbidden("only the creator or a storage controller may "
                        + (grant ? "revoke this grant" : "cancel this request"));
            }
            sharing.remove(grant, t.subId());
        });
        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    /**
     * The resource and everything beneath it, <em>children before parents</em>.
     *
     * <p>Collects rather than deletes, so that the caller can authorize the whole subtree
     * before destroying any of it.
     *
     * @param recursive whether {@code Depth: infinity} was requested; without it, a
     *                  non-empty container is a 409 rather than a silent emptying
     */
    private void collect(ResourceRegistry reg, LwsResource r, List<LwsResource> into,
            boolean recursive, int depth) {
        if (depth > MAX_TREE_DEPTH) {
            // Deeper than the ancestor walk that ACP itself gives up on, so a resource down
            // here could not inherit a policy anyway.
            throw Problem.conflict("the container is nested too deeply to delete");
        }
        if (r.isContainer()) {
            List<LwsResource> kids = reg.children(r.uri(), -1, Integer.MAX_VALUE);
            if (!kids.isEmpty() && !recursive) {
                throw Problem.conflict("container is not empty; use Depth: infinity");
            }
            for (LwsResource kid : kids) {
                collect(reg, kid, into, recursive, depth + 1);
            }
        }
        into.add(r);
    }

    // --- OPTIONS ------------------------------------------------------------

    /**
     * The methods this target supports — the {@code Allow} header, for OPTIONS and for every
     * {@code 405}.
     *
     * <p>One source of truth on purpose. OPTIONS and the refusals have to agree: a client told
     * "not POST" and then handed a different list by OPTIONS learns nothing it can act on.
     *
     * @param r the resolved resource, for the kinds whose answer depends on what it is
     *          (a container takes POST, a data resource takes PUT). Null where the caller
     *          could not resolve it, which narrows the list to what holds for either.
     */
    /**
     * What the Type Search endpoint accepts. lws10-index's own OPTIONS example is exactly this:
     * the {@code Allow} header is what tells a client the QUERY method is supported.
     */
    private static final String ALLOW_SEARCH = "OPTIONS, QUERY";

    /** A page link additionally takes GET/HEAD — that is how a page is dereferenced. */
    private static final String ALLOW_SEARCH_PAGE = "OPTIONS, HEAD, GET, QUERY";

    /**
     * The page-link parameter carrying a sealed filter. Deliberately not named {@code query}:
     * Halcyon forwards any request bearing that parameter to the SPARQL surface.
     */
    private static final String SEARCH_FILTER_PARAM = "q";

    private static String allowFor(Target.Kind kind, LwsResource r) {
        return switch (kind) {
            // QUERY is the only way to run a search: w3c/lws-protocol#179 replaced the GET
            // and POST forms with it. GET is still how a *page* of a result set is fetched,
            // but a page is a different URI — it carries the sealed filter — so the bare
            // endpoint advertises only what it accepts. See allowForSearchPage.
            case TYPE_SEARCH -> ALLOW_SEARCH;
            case LINKSET -> "OPTIONS, HEAD, GET, PATCH";
            case ACR -> "OPTIONS, HEAD, GET, PUT";
            case SUBSCRIPTIONS -> "OPTIONS, HEAD, GET, POST";
            case SUBSCRIPTION -> "OPTIONS, HEAD, GET, DELETE";
            case ACCESS_REQUESTS, ACCESS_GRANTS -> "OPTIONS, HEAD, GET, POST";
            case ACCESS_REQUEST, ACCESS_GRANT -> "OPTIONS, HEAD, GET, DELETE";
            case DESCRIPTION, TYPE_INDEX -> "OPTIONS, HEAD, GET";
            // The root is a container, but it is the one container that cannot be deleted
            // (delete() refuses it), so DELETE is left off rather than promised and refused.
            case STORAGE_ROOT -> "OPTIONS, HEAD, GET, POST";
            case RESOURCE -> {
                if (r == null) {
                    yield "OPTIONS, HEAD, GET, DELETE";
                }
                if (r.isContainer()) {
                    yield "OPTIONS, HEAD, GET, POST, DELETE";
                }
                if (MediaTypes.isJson(r.mediaType())) {
                    yield "OPTIONS, HEAD, GET, PUT, PATCH, DELETE";
                }
                // PATCH is left off deliberately. The server supports the method, but the
                // patch formats it supports cannot apply to these bytes, so listing it
                // would be a promise it would then break with a 415.
                yield "OPTIONS, HEAD, GET, PUT, DELETE";
            }
        };
    }

    private void options(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp) {
        switch (t.kind()) {
            case TYPE_SEARCH -> {
                resp.setHeader("Allow", req.getParameter(SEARCH_FILTER_PARAM) == null
                        ? ALLOW_SEARCH : ALLOW_SEARCH_PAGE);
                // Query FORMATS only. It must never disclose which link relations this storage
                // indexes: those stay unobservable so the filter interface cannot be turned into
                // a discovery oracle for the server's configuration.
                resp.setHeader("Accept-Query", MediaTypes.LWS_QUERY_JSON);
            }
            case LINKSET -> {
                resp.setHeader("Allow", allowFor(t.kind(), null));
                resp.setHeader("Accept-Patch", MediaTypes.ACCEPT_PATCH_JSON);
            }

            // A resource -- including the storage root. This is gated like every other verb
            // that names a resource, and it was not: OPTIONS used to answer for anything,
            // unauthenticated, with "Allow: OPTIONS" when the resource did not exist and a
            // fuller list when it did. That difference was an existence oracle, and it even
            // disclosed whether the resource was a container.
            case STORAGE_ROOT, RESOURCE -> {
                LwsResource r = knownNow(rq, t.uri());
                resp.setHeader("Allow", allowFor(t.kind(), r));
                addPatchHeader(resp, r);
                resp.setHeader("Want-Content-Digest", DigestFields.WANT);
            }
            default -> resp.setHeader("Allow", allowFor(t.kind(), null));
        }
        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    // --- QUERY (RFC 10008) --------------------------------------------------

    /**
     * The Type Search Service, driven by HTTP {@code QUERY} (RFC 10008).
     *
     * <p>{@code QUERY} is safe and idempotent: a search never alters server state. The
     * filter travels in the body rather than the request URI, so it is not bounded by
     * request-URI length limits.
     */
    private void query(Req rq, Target t, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        if (t.kind() == Target.Kind.TYPE_SEARCH) {
            // RFC 10008 requires a server to reject a QUERY with no Content-Type: with the
            // filter in the body, there is otherwise no way to know how to read it.
            String ct = MediaTypes.bare(req.getContentType());
            if (ct == null || ct.isBlank()) {
                throw Problem.badRequest("QUERY requires a Content-Type identifying the query format");
            }
            if (!MediaTypes.LWS_QUERY_JSON.equals(ct)) {
                // Advertises query formats only. It must never disclose which relations are
                // indexed — those stay unobservable so the filter interface cannot become a
                // discovery oracle for the server's configuration.
                throw Problem.unsupportedMediaType("unsupported query format: " + ct)
                        .header("Accept-Query", MediaTypes.LWS_QUERY_JSON);
            }
            typeSearch(rq, parseFilter(req), req, resp, true);
            return;
        }
        // The RFC 10008 binding of the SPARQL query operation: QUERY {resource} with an
        // application/sparql-query body, claimed by a resource capability when the resource is
        // queryable. Everything else answers 405.
        if (serveResourceCapability(rq, t, req, resp)) {
            return;
        }
        // Resolved through the same gate OPTIONS uses, so the Allow list is the resource's real
        // one and no more disclosing than OPTIONS already is: an agent holding no mode on it is
        // told the resource is not there (401/404) rather than which methods it would take.
        LwsResource r = t.kind() == Target.Kind.RESOURCE || t.kind() == Target.Kind.STORAGE_ROOT
                ? knownNow(rq, t.uri())
                : null;
        throw Problem.methodNotAllowed(
                "QUERY is defined on the Type Search Service and on queryable resources",
                allowFor(t.kind(), r));
    }


    private LwsQuery parseFilter(HttpServletRequest req) throws IOException {
        byte[] raw = readBounded(req.getInputStream(), MAX_ACR_BYTES);
        if (raw.length == 0) {
            return new LwsQuery(java.util.Map.of());
        }
        try (var r = jakarta.json.Json.createReader(new java.io.ByteArrayInputStream(raw))) {
            return LwsQuery.fromJson(r.readObject());
        } catch (Problem p) {
            throw p;
        } catch (RuntimeException e) {
            throw Problem.badRequest("the filter is not well-formed JSON");
        }
    }

    // --- Notifications ------------------------------------------------------

    private void subscribe(Req rq, HttpServletRequest req, HttpServletResponse resp)
            throws IOException {
        // An anonymous subscription is the core's Unknown Requester: 401 with the challenge, which
        // names this endpoint's protected resource metadata and links the storage, so a client
        // learns where to get a token. A 403 (Not Permitted) is for an identity that is known.
        if (!rq.agent().isAuthenticated()) {
            throw auth.unauthenticated("authentication is required to subscribe");
        }
        String ct = MediaTypes.bare(req.getContentType());
        if (!MediaTypes.LWS_JSON.equals(ct) && !MediaTypes.JSON.equals(ct)
                && !MediaTypes.LD_JSON.equals(ct)) {
            throw Problem.unsupportedMediaType("a subscription is " + MediaTypes.LWS_JSONLD);
        }
        byte[] raw = readBounded(req.getInputStream(), MAX_ACR_BYTES);
        JsonObject body;
        try (var r = jakarta.json.Json.createReader(new java.io.ByteArrayInputStream(raw))) {
            body = r.readObject();
        } catch (RuntimeException e) {
            throw Problem.badRequest("could not parse the subscription");
        }

        String uri = notify.subscribe(rq.agent(), rq.authz(), body);
        String id = uri.substring(uri.lastIndexOf('/') + 1);
        JsonObject created = store.read(() -> notify.describe(id));
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setHeader("Location", uri);
        sendJson(req, resp, created, true);
    }

    // --- Search index -------------------------------------------------------

    /** Container listings carry no filter; the Type Index's cursor slot takes a fixed marker. */
    private static final String TYPE_INDEX_CURSOR = "typeindex";

    /**
     * The Type Index: the distinct types this agent may know exist, paginated.
     *
     * <p>lws10-index describes it as "a paginated {@code TypeIndex}" with page URIs in Link
     * headers; it used to return every type in one response with none. In practice a storage has a
     * handful of types, so a second page is rare — but the cursor machinery H1 built for containers
     * makes doing it properly nearly free, and the keying is the same idea one step more general:
     * the types come back sorted, and the cursor carries the last type URI emitted, so the next
     * page is "types after that". A type appearing or disappearing between pages cannot make the
     * walk skip or repeat another, exactly as for a container's members.
     */
    private void typeIndex(Req rq, HttpServletRequest req, HttpServletResponse resp, boolean body)
            throws IOException {
        // Sorted (TreeSet), and filtered to what this agent may see — computed inside the read
        // transaction that SearchService opens.
        List<String> all = new SearchService(store, cfg, rq.agent(), rq.authz()).types();

        String base = cfg.typeIndexUri();
        Cursor cursor = Cursor.decode(req.getParameter("cursor"), base, TYPE_INDEX_CURSOR);
        String after = cursor.after();

        List<String> pageTypes = new ArrayList<>();
        String lastEmitted = null;
        boolean more = false;
        for (String type : all) {
            if (!after.isEmpty() && type.compareTo(after) <= 0) {
                continue;
            }
            if (pageTypes.size() < PAGE_SIZE) {
                pageTypes.add(type);
                lastEmitted = type;
            } else {
                more = true;
                break;
            }
        }

        JsonObject doc = LwsJson.typeIndex(all.size(), pageTypes);
        // Each RDF syntax is a distinct representation of this page, so it validates against its
        // own tag. The index is not a container, so it is in no profile.
        Negotiation.Variant variant = Negotiation.document(req.getHeader("Accept"));
        String etag = variant.tag(bodyEtag(doc));

        agentSpecific(resp);
        resp.setHeader("ETag", etag);
        resp.addHeader("Link", LinkHeader.link(base, LinkHeader.REL_FIRST));
        if (more) {
            String next = new Cursor(base, TYPE_INDEX_CURSOR, lastEmitted).encode();
            resp.addHeader("Link", LinkHeader.link(
                    base + "?cursor=" + URLEncoder.encode(next, StandardCharsets.UTF_8),
                    LinkHeader.REL_NEXT));
        }

        if (Preconditions.isNotModified(req, etag, null)) {
            resp.addHeader("Vary", "Accept");
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }
        sendDocument(req, resp, doc, variant, body);
    }

    private void typeSearch(Req rq, LwsQuery q, HttpServletRequest req, HttpServletResponse resp,
            boolean body) throws IOException {
        // Negotiated before the search runs, so an unacceptable Accept costs nothing. A page of
        // results is not a container, so it is in no profile.
        Negotiation.Variant variant = Negotiation.document(req.getHeader("Accept"));
        String fp = q.fingerprint();
        Cursor cursor = Cursor.decode(req.getParameter("cursor"), cfg.typeSearchUri(), fp);

        SearchService svc = new SearchService(store, cfg, rq.agent(), rq.authz());
        SearchService.Page page = svc.search(q, cursor);

        // Page URIs are opaque and travel only in Link headers, never in the body. Each carries
        // the sealed filter (`q`) as well as the position (`cursor`), because the service keeps
        // no per-search state: a page link is self-contained, and a GET on one is the only GET
        // this endpoint honours. Neither parameter may be named `query` — on a resource URL that
        // is the marker for the per-resource SPARQL capability.
        String base = cfg.typeSearchUri();
        String filter = SEARCH_FILTER_PARAM + "="
                + java.net.URLEncoder.encode(q.encode(), StandardCharsets.UTF_8);
        resp.addHeader("Link", LinkHeader.link(base + "?" + filter, LinkHeader.REL_FIRST));
        if (page.more()) {
            String next = Cursor.at(base, fp, page.lastScannedSeq()).encode();
            resp.addHeader("Link", LinkHeader.link(
                    base + "?" + filter + "&cursor="
                            + java.net.URLEncoder.encode(next, StandardCharsets.UTF_8),
                    LinkHeader.REL_NEXT));
        }
        agentSpecific(resp);
        sendDocument(req, resp, LwsJson.containerPage(page.total(), page.items()), variant, body);
    }

    // --- Response helpers ---------------------------------------------------

    /**
     * Mark a response as belonging to the agent that asked for it, and to nobody else.
     *
     * <p>Every authorized response from this storage is agent-specific. That is most obvious
     * for a container, whose {@code items} and {@code totalItems} are filtered by ACP — two
     * users legitimately see different bodies at the same URI — but it is equally true of a
     * data resource, a linkset and an ACR, where the bytes may be identical yet the
     * <em>entitlement to receive them</em> is not.
     *
     * <p><strong>{@code private}</strong> keeps a shared cache from storing it at all, which
     * is what stops a proxy handing one agent's filtered view to another. HTTP already
     * refuses to reuse a response to a request bearing {@code Authorization} in a shared
     * cache, but relying on a default that a misconfigured CDN can undo is not a defence.
     *
     * <p><strong>{@code no-cache}</strong> is the part that is easy to leave out and should
     * not be. It does not forbid storage; it requires revalidation before reuse — and a
     * revalidation runs back through {@code known()} and the ACP check. Without it a response
     * carries no explicit freshness, so a cache falls back to <em>heuristic</em> freshness
     * derived from {@code Last-Modified}: for a resource last touched a year ago that is
     * typically weeks. An agent whose access was revoked this morning would go on reading it
     * out of its own cache. Revalidation costs one conditional request and returns 304
     * without the body.
     *
     * <p><strong>{@code Vary: Authorization}</strong> declares the dependency rather than
     * leaving a cache to infer it from the URI alone. lws10-index requires exactly this
     * of the search services — a server "MUST vary any cached entry on the credential that
     * scopes the result" — and the same reasoning applies to everything else here.
     */
    private static void agentSpecific(HttpServletResponse resp) {
        resp.setHeader("Cache-Control", "private, no-cache");
        resp.addHeader("Vary", "Authorization");
    }

    /**
     * Advertise the patch format, on any response naming a resource a patch can apply to.
     *
     * <p>RFC 5789 §3.1: the presence of {@code Accept-Patch} "in response to any method is an
     * implicit indication that PATCH is allowed on the resource identified by the Request-URI",
     * and the formats it lists are the ones allowed. So a client that has merely GET'd a JSON
     * document already knows it may patch it, and with what, without a second round trip. The
     * header is emitted only where a patch could actually succeed.
     */
    private static void addPatchHeader(HttpServletResponse resp, LwsResource r) {
        if (!r.isContainer() && MediaTypes.isJson(r.mediaType())) {
            resp.setHeader("Accept-Patch", MediaTypes.ACCEPT_PATCH_JSON);
        }
    }

    /**
     * The storage link: {@code Link: <{storage}>; rel="https://www.w3.org/ns/lws#storage"}.
     *
     * <p>The one discovery anchor lws10-core defines. Its target is the canonical URI of the
     * storage — which in this module is also the storage root container, and which answers a
     * request for {@code application/cid} with the storage description. A client therefore
     * needs no hardcoded path to reach the description: it follows this link and negotiates.
     * (The older {@code lws#storageDescription} relation, which pointed at the description's own
     * URI, is no longer a term of the vocabulary and is not emitted.)
     */
    private void addStorageLink(HttpServletResponse resp) {
        resp.addHeader("Link", LinkHeader.link(cfg.storageRootUri(), LWS.REL_STORAGE));
    }

    /**
     * The {@code rel="type"} link of a service endpoint whose listing is an LWS container: the
     * access request and access grant endpoints ("LWS containers", lws10-access §7) and the
     * subscription list. A client tells a container by this link, as on any stored container,
     * not by sniffing the body's {@code type}.
     */
    private static void addContainerTypeLink(HttpServletResponse resp) {
        resp.addHeader("Link", LinkHeader.link(LWS.Container.getURI(), LinkHeader.REL_TYPE));
    }

    private void addCommonHeaders(HttpServletResponse resp, LwsResource r) {
        agentSpecific(resp);
        addPatchHeader(resp, r);
        resp.setHeader("Want-Content-Digest", DigestFields.WANT);
        resp.addHeader("Link", LinkHeader.link(
                r.isContainer() ? LWS.Container.getURI() : LWS.DataResource.getURI(),
                LinkHeader.REL_TYPE));
        resp.addHeader("Link", LinkHeader.link(r.uri() + LwsStorageConfig.LINKSET_SUFFIX,
                LinkHeader.REL_LINKSET, MediaTypes.LINKSET_JSON));
        resp.addHeader("Link", LinkHeader.link(r.uri() + LwsStorageConfig.ACR_SUFFIX,
                LinkHeader.REL_ACL));

        // Every non-root resource advertises its parent. In the flat storage this is
        // the only way to find it.
        if (r.parent() != null) {
            resp.addHeader("Link", LinkHeader.link(r.parent(), LinkHeader.REL_UP));
        }
        if (r.etag() != null) {
            resp.setHeader("ETag", r.etag());
        }
        if (r.modified() != null) {
            resp.setHeader("Last-Modified", Preconditions.httpDate(r.modified()));
        }
    }

    /**
     * The storage description, as {@code application/cid}.
     *
     * <p>Served from two URIs — the storage URI itself, which is what lws10-core requires, and the
     * reserved {@code .description} path, which predates that requirement and is kept so an
     * existing client keeps working. One responder for both, so the two cannot answer differently.
     *
     * <p>It is the one response here that does not depend on the caller: the description is how a
     * client discovers where to authenticate, so requiring authentication to read it would be
     * circular, and sharing it is the point of a discovery document. Hence the only
     * {@code Cache-Control: public} in this servlet. The {@code max-age} stays short because the
     * webhook verification key is published in it, and a rotated key must not linger in caches.
     */
    private void sendDescription(HttpServletRequest req, HttpServletResponse resp, boolean body)
            throws IOException {
        String accept = req.getHeader("Accept");
        boolean turtle = prefersTurtle(req);
        if (!turtle && !MediaTypes.admitsStorageDescription(accept)) {
            throw Problem.notAcceptable("the storage description is available as "
                    + MediaTypes.CID + ", " + MediaTypes.LWS_CID + ", " + MediaTypes.LD_JSON + ", "
                    + MediaTypes.JSON + " or " + MediaTypes.TURTLE);
        }
        JsonObject doc = LwsJson.storageDescription(cfg, descriptors());
        byte[] bytes;
        if (turtle) {
            bytes = LwsRdf.toTurtle(doc);
            resp.setContentType(MediaTypes.TURTLE);
        } else {
            bytes = doc.toString().getBytes(StandardCharsets.UTF_8);
            resp.setContentType(MediaTypes.negotiateDescription(accept));
        }
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setHeader("Cache-Control", "public, max-age=60");
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentLength(bytes.length);
        resp.addHeader("Vary", "Accept");
        addBytesDigests(req, resp, bytes);
        if (body) {
            resp.getOutputStream().write(bytes);
        }
    }

    /** The installed capabilities' descriptors, and the storage's own {@code MoveResource} if it moves. */
    private List<com.ebremer.lws.capability.CapabilityDescriptor> descriptors() {
        List<com.ebremer.lws.capability.CapabilityDescriptor> out =
                new ArrayList<>(capabilities.descriptors(cfg));
        var move = moves.descriptor();
        if (move != null) {
            out.add(move);
        }
        return out;
    }

    /**
     * Serialize an LWS document that is not a container representation — a subscription, an access
     * request or grant — in the representation {@link Negotiation#document} selects: the JSON
     * document, labelled as asked, or its RDF in no profile; an {@code Accept} that admits none of
     * them is a 406.
     */
    private void sendJson(HttpServletRequest req, HttpServletResponse resp, JsonObject doc,
            boolean body) throws IOException {
        sendDocument(req, resp, doc, Negotiation.document(req.getHeader("Accept")), body);
    }

    /**
     * Serialize an LWS document that is not a container representation in {@code variant}: the
     * JSON, or its RDF through {@link LwsRdf#toRdf}'s mapping.
     *
     * <p>Each RDF syntax is a distinct representation, so any caller that sets an entity tag and
     * answers a conditional request before calling this MUST tag it with
     * {@link Negotiation.Variant#tag}; otherwise a client holding the JSON tag would be answered 304
     * to a Turtle request it has never seen. {@code Vary: Accept} is emitted here so a cache keys
     * them apart regardless.
     */
    private void sendDocument(HttpServletRequest req, HttpServletResponse resp, JsonObject doc,
            Negotiation.Variant variant, boolean body) throws IOException {
        sendBytes(req, resp, variant.isRdf()
                ? LwsRdf.toRdf(doc, variant.syntax().format())
                : doc.toString().getBytes(StandardCharsets.UTF_8), variant, body);
    }

    /**
     * Serialize a container representation in {@code variant}, which {@link Negotiation#container}
     * selected: the JSON-LD document, or its RDF in the LWS profile — the same document read as
     * JSON-LD ({@link LwsRdf#profileRdf}), so the RDF is isomorphic to the JSON of the same page by
     * construction, as lws10-core's LWS profile requires. Tagging, as for {@link #sendDocument}, is
     * the caller's.
     */
    private void sendContainer(HttpServletRequest req, HttpServletResponse resp, JsonObject doc,
            Negotiation.Variant variant, boolean body) throws IOException {
        sendBytes(req, resp, variant.isRdf()
                ? LwsRdf.write(LwsRdf.profileRdf(doc, doc.getString("id")), variant.syntax().format())
                : doc.toString().getBytes(StandardCharsets.UTF_8), variant, body);
    }

    private void sendBytes(HttpServletRequest req, HttpServletResponse resp, byte[] bytes,
            Negotiation.Variant variant, boolean body) throws IOException {
        resp.setContentType(variant.contentType());
        resp.setStatus(HttpServletResponse.SC_OK);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentLength(bytes.length);
        resp.addHeader("Vary", "Accept");
        addBytesDigests(req, resp, bytes);
        if (body) {
            resp.getOutputStream().write(bytes);
        }
    }

    // --- RFC 9530 Digest Fields ---------------------------------------------

    /** Emit Repr-Digest / Content-Digest over an in-memory representation when the client asked
     *  (via a Want-* field). For a whole in-memory body both are over the same bytes. */
    private static void addBytesDigests(HttpServletRequest req, HttpServletResponse resp,
            byte[] representation) {
        DigestFields.chooseAlgorithm(req.getHeader("Want-Repr-Digest"), DigestFields.SUPPORTED_SET)
                .ifPresent(alg -> resp.setHeader("Repr-Digest", DigestFields.format(alg, representation)));
        DigestFields.chooseAlgorithm(req.getHeader("Want-Content-Digest"), DigestFields.SUPPORTED_SET)
                .ifPresent(alg -> resp.setHeader("Content-Digest", DigestFields.format(alg, representation)));
    }

    /** Emit digests for a data resource from its stored sha-256 (no blob re-read). Repr-Digest is over
     *  the whole representation (emitted for a partial response too); Content-Digest is over the bytes
     *  sent, so it is omitted from a partial (206) response. */
    private static void addBinaryDigests(HttpServletRequest req, HttpServletResponse resp,
            LwsResource r, boolean partial) {
        if (r.sha256() == null) {
            return;
        }
        if (DigestFields.chooseAlgorithm(req.getHeader("Want-Repr-Digest"), DigestFields.STORED_SET)
                .isPresent()) {
            resp.setHeader("Repr-Digest", DigestFields.sha256FromHex(r.sha256()));
        }
        if (!partial && DigestFields.chooseAlgorithm(req.getHeader("Want-Content-Digest"),
                DigestFields.STORED_SET).isPresent()) {
            resp.setHeader("Content-Digest", DigestFields.sha256FromHex(r.sha256()));
        }
    }

    /** Enforce an inbound Content-Digest on a streamed upload: it must match the sha-256 computed while
     *  the blob was written (a sha-512 the client asserted is checked by re-reading the just-stored
     *  blob). On mismatch the orphaned blob is removed and the request is a 400, before any commit. */
    private void verifyUpload(HttpServletRequest req, ContentStore.Written w, String ext) {
        String header = req.getHeader("Content-Digest");
        if (header == null) {
            return;
        }
        try {
            DigestFields.verifyStreamed(header, w.sha256(), () -> content.read(w.key(), ext));
        } catch (Problem p) {
            content.delete(w.key(), ext);
            throw p;
        }
    }

    /**
     * True when the client accepts an RDF (Turtle) representation but not the JSON family: the
     * storage description's rule. The other LWS documents are negotiated by {@link Negotiation}.
     */
    private static boolean prefersTurtle(HttpServletRequest req) {
        String accept = req.getHeader("Accept");
        return !MediaTypes.admitsLwsJson(accept) && MediaTypes.admits(accept, MediaTypes.TURTLE);
    }

    private static byte[] readBounded(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
            if (bos.size() > max) {
                throw Problem.badRequest("document is too large");
            }
        }
        return bos.toByteArray();
    }
}
