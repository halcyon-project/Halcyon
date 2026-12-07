package com.ebremer.lws.sharing;

import com.ebremer.lws.acp.AccessMode;
import com.ebremer.lws.authz.AccessControl;
import com.ebremer.lws.authz.AccessEngine;
import com.ebremer.lws.authz.Operation;
import com.ebremer.lws.authz.ResourceAttributes;
import com.ebremer.lws.auth.AgentContext;
import com.ebremer.lws.config.LwsStorageConfig;
import com.ebremer.lws.http.Problem;
import com.ebremer.lws.notify.Notifications;
import com.ebremer.lws.odrl.Odrl;
import com.ebremer.lws.odrl.OdrlPolicyStore;
import com.ebremer.lws.odrl.OdrlProfile;
import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.store.ResourceRegistry;
import com.ebremer.lws.vocab.ACP;
import com.ebremer.lws.vocab.LWS;
import com.ebremer.lws.vocab.LWSX;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.RDF;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The DataSharingService (lws10-access, the LWS Access Requests and Grants, with the ODRL access
 * profile of lws10-odrl-profile; both were core's Access Requests and Grants section until
 * w3c/lws-protocol#310 moved them, unchanged, into documents of their own on 3 December 2026):
 * ODRL-style access requests and grants.
 *
 * <p>An <strong>access request</strong> is a record: an agent asking a storage controller for
 * access. It grants nothing on its own. An <strong>access grant</strong> is the controller's answer,
 * and it is load-bearing — lws10-access: "When an access grant is created or revoked … it is
 * the responsibility of the server to adjust any underlying access policy to account for the
 * change." So creating a grant installs a policy — in the storage's policy language, ODRL or ACP — and
 * revoking one removes exactly that policy.
 *
 * <p><strong>Every access-profile constraint is enforced, and anything else fails closed.</strong>
 * The ODRL access profile (lws10-odrl-profile §8) defines five {@code leftOperand} values — {@code client},
 * {@code format}, {@code type}, {@code purpose} and {@code dateTime} — and "a server advertising
 * support for this profile MUST support" all five. Under ODRL every one becomes an ODRL constraint of
 * the grant's {@code Agreement}, which {@code OdrlEngine} evaluates on every request. Under ACP a
 * single {@code client eq} becomes an {@code acp:client} matcher, {@code dateTime} the validity window
 * the ACP engine honours, and the rest {@link LWSX#constraint} nodes on the grant's ACR node, which
 * {@code AcpEngine} evaluates on every request. Either way each is judged against the resource as it is
 * then: {@code format} against its media type, {@code type} against its type, {@code client} against
 * the requesting client. A grant is a promise that "all constraints MUST be satisfied", so each must
 * hold for the policy to apply. {@code purpose} is accepted and never
 * satisfied: the draft does not say how a request states its purpose, so no request can show it
 * meets one, and granting anyway would over-grant. An operand or operator outside the profile is
 * still refused (422), never quietly under-enforced.
 *
 * <p><strong>The target matcher is checked, not assumed.</strong> A target object carries a
 * {@code type} naming which Storage Resources its {@code value}s select — {@code lws:DataResource},
 * {@code lws:Container} or {@code lws:StorageResource} — and this storage installs a policy only
 * when the named resources actually are of that kind. A matcher it does not recognise is refused
 * for the same reason an unenforceable constraint is: honouring the {@code value}s while ignoring
 * the {@code type} would grant access to resources the grant did not describe.
 *
 * <p><strong>The grant's policy is its own, not the target's.</strong> In the language the storage
 * is configured with ({@code AccessControl}):
 * <ul>
 *   <li><strong>ODRL</strong> — each target of each access item becomes an ODRL {@code Agreement} of
 *       its own, {@code urn:lws:grantpolicy:{id}-{n}}: one permission, the item's actions, its assignee
 *       (or {@code foaf:Agent}), the granting agent as assigner, the target as a single asset, and every
 *       constraint as an ODRL constraint the engine evaluates per request.</li>
 *   <li><strong>ACP</strong> — the engine finds a resource's policies by {@code acp:resource}, so a
 *       separate node ({@code urn:lws:grantacr:{id}-{n}}) with {@code acp:resource <target>} grants
 *       access just as the client-writable {@code {target}.acr} does.</li>
 * </ul>
 * Either way it is untouched by a replacement of {@code {target}.acr}, so a grant survives the owner
 * editing the resource's own policy, and revoking the grant removes exactly what it installed.
 */
public final class AccessSharing {

    private static final Logger LOG = LoggerFactory.getLogger(AccessSharing.class);

    private static final String REQUEST_NS = "urn:lws:accessrequest:";
    private static final String GRANT_NS = "urn:lws:accessgrant:";
    private static final String GRANT_ACR_NS = "urn:lws:grantacr:";
    private static final String GRANT_POLICY_NS = "urn:lws:grantpolicy:";

    private static final Set<String> ACTIONS = Set.of("read", "modify", "create", "delete");
    private static final String PUBLIC_AGENT = "http://xmlns.com/foaf/0.1/Agent";

    /** Which Storage Resources a grant's target matcher selects. */
    private enum TargetMatcher {
        DATA_RESOURCE(com.ebremer.lws.store.ResourceType.DATA_RESOURCE),
        CONTAINER(com.ebremer.lws.store.ResourceType.CONTAINER),
        /** {@code lws:StorageResource}, the common supertype: either kind will do. */
        ANY(null);

        private final com.ebremer.lws.store.ResourceType kind;

        TargetMatcher(com.ebremer.lws.store.ResourceType kind) {
            this.kind = kind;
        }

        boolean accepts(com.ebremer.lws.store.ResourceType actual) {
            return kind == null || kind == actual;
        }

        String label() {
            return this == CONTAINER ? "Container" : "DataResource";
        }
    }

    /**
     * The target matchers the ODRL access profile defines (lws10-odrl-profile §7), each accepted as the term the LWS
     * context maps and as the full IRI the spec writes it with. A matcher outside this set is
     * refused: a grant that named one and had its {@code value}s honoured anyway would govern
     * resources it did not describe.
     */
    private static final Map<String, TargetMatcher> TARGET_MATCHERS = Map.of(
            "DataResource", TargetMatcher.DATA_RESOURCE,
            LWS.DataResource.getURI(), TargetMatcher.DATA_RESOURCE,
            "Container", TargetMatcher.CONTAINER,
            LWS.Container.getURI(), TargetMatcher.CONTAINER,
            "StorageResource", TargetMatcher.ANY,
            LWS.StorageResource.getURI(), TargetMatcher.ANY);

    /** The validity window a time-boxed grant records on its ACR node; the ACP engine enforces it. */
    private static final org.apache.jena.rdf.model.Property VALID_FROM =
            ResourceFactory.createProperty("https://schema.org/validFrom");
    private static final org.apache.jena.rdf.model.Property EXPIRES =
            ResourceFactory.createProperty("https://schema.org/expires");
    private static final String AS_CONTEXT = "https://www.w3.org/ns/activitystreams";

    private final LwsStore store;
    private final LwsStorageConfig cfg;
    private final Notifications notify;
    /** The policy language a grant is installed in: the storage's own. */
    private final AccessControl language;

    public AccessSharing(LwsStore store, LwsStorageConfig cfg, Notifications notify) {
        this(store, cfg, notify, AccessControl.configured());
    }

    public AccessSharing(LwsStore store, LwsStorageConfig cfg, Notifications notify, AccessControl language) {
        this.store = store;
        this.cfg = cfg;
        this.notify = notify;
        this.language = language;
    }

    private Model graph() {
        return store.raw().getNamedModel(LWSX.SHARING_GRAPH);
    }

    private static Resource node(boolean grant, String id) {
        return ResourceFactory.createResource((grant ? GRANT_NS : REQUEST_NS) + id);
    }

    private static Resource res(String uri) {
        return ResourceFactory.createResource(uri);
    }

    private static org.apache.jena.rdf.model.Literal typedLong(long v) {
        return ResourceFactory.createTypedLiteral(String.valueOf(v), XSDDatatype.XSDlong);
    }

    /** True iff the agent controls the whole storage — the "storage controller" the spec names. */
    public boolean isController(AgentContext agent, AccessEngine authz) {
        return agent.isAuthenticated()
                && authz.allows(agent, cfg.storageRootUri(), Operation.CONTROL);
    }

    // --- Access requests ----------------------------------------------------

    /** Record an access request. Grants nothing; anyone authenticated may ask. Returns its URI. */
    public String createRequest(AgentContext agent, JsonObject doc) {
        if (!agent.isAuthenticated()) {
            throw Problem.forbidden("an access request must be made by an authenticated agent");
        }
        requireType(doc, "AccessRequest");
        requireContext(doc);
        requireDataModel(doc, "an access request");
        String id = UUID.randomUUID().toString();
        store.write(() -> {
            Model g = graph();
            Resource s = node(false, id);
            g.add(s, RDF.type, cls("AccessRequest"));
            g.add(s, LWSX.document, g.createLiteral(doc.toString()));
            g.add(s, LWSX.ownedBy, res(agent.cidUrl()));
            g.add(s, LWSX.storage, res(cfg.storageRootUri()));
            g.add(s, LWSX.seq, typedLong(new ResourceRegistry(store, cfg).nextSeq()));
        });
        LOG.info("access request {} from {}", id, agent.cidUrl());
        return cfg.accessRequestsUri() + "/" + id;
    }

    // --- Access grants ------------------------------------------------------

    /**
     * Create a grant, installing the ACP policy it records. Only a controller of every target may
     * do so — which is no new capability, since a controller can already write those ACRs; the
     * grant is a convenience and a record. Returns the grant's URI.
     */
    public String createGrant(AgentContext agent, AccessEngine authz, JsonObject doc) {
        if (!agent.isAuthenticated()) {
            throw Problem.forbidden("an access grant must be made by an authenticated agent");
        }
        requireType(doc, "AccessGrant");
        requireContext(doc);
        requireDataModel(doc, "an access grant");
        List<Policy> policies = parsePolicies(doc);   // validates + fails closed on constraints

        // Authorize: Control over every target. Read transaction — the decision is re-made under
        // the write below, but a cheap early refusal is friendlier than doing the parse work twice.
        store.read(() -> {
            ResourceRegistry reg = new ResourceRegistry(store, cfg);
            for (Policy p : policies) {
                for (String target : p.targets()) {
                    if (!authz.allows(agent, target, Operation.CONTROL)) {
                        throw Problem.forbidden("only an agent with Control over " + target
                                + " may grant access to it");
                    }
                    requireMatches(reg, p, target);
                }
            }
        });

        String id = UUID.randomUUID().toString();
        store.write(() -> {
            Model acpModel = store.acp();
            Model g = graph();
            // Re-authorize inside the write, against a fresh engine (the pre-check memoised).
            AccessEngine now = language.engine(store);
            List<String> installed = new ArrayList<>();
            int n = 0;
            for (Policy p : policies) {
                for (String target : p.targets()) {
                    if (!now.allows(agent, target, Operation.CONTROL)) {
                        throw Problem.forbidden("only an agent with Control over " + target
                                + " may grant access to it");
                    }
                    installed.add(language == AccessControl.ODRL
                            ? installOdrlPolicy(id, n++, target, p, agent.cidUrl())
                            : installPolicy(acpModel, id, n++, target, p));
                }
            }
            Resource s = node(true, id);
            g.add(s, RDF.type, cls("AccessGrant"));
            g.add(s, LWSX.isGrant, ResourceFactory.createTypedLiteral(true));
            g.add(s, LWSX.document, g.createLiteral(doc.toString()));
            g.add(s, LWSX.ownedBy, res(agent.cidUrl()));
            g.add(s, LWSX.storage, res(cfg.storageRootUri()));
            g.add(s, LWSX.seq, typedLong(new ResourceRegistry(store, cfg).nextSeq()));
            installed.forEach(uri -> g.add(s, LWSX.grantedPolicy, res(uri)));
            store.bumpAcpEpoch();   // a policy changed; cached listings must revalidate (C6)
        });
        String grantUri = cfg.accessGrantsUri() + "/" + id;
        LOG.info("access grant {} by {} installed {} policy node(s)", id, agent.cidUrl(),
                policies.size());

        // SHOULD (lws10-access §8.1): tell each assignee they were granted access. Best-effort and
        // off-thread — the grant is already committed above, so a missing or unreachable inbox never
        // fails the grant. A public grant (foaf:Agent) has no assignee to notify.
        for (Policy p : policies) {
            if (p.inbox() != null && !p.publicAgent()) {
                notify.notifyInbox(p.inbox(), grantNotification(grantUri, p.assignee(), p.targets()));
            }
        }
        return grantUri;
    }

    /** The notification posted to an assignee's inbox on grant creation (an ActivityStreams Announce). */
    private JsonObject grantNotification(String grantUri, String assignee, List<String> targets) {
        JsonArrayBuilder tgt = Json.createArrayBuilder();
        targets.forEach(tgt::add);
        return Json.createObjectBuilder()
                .add("@context", Json.createArrayBuilder().add(LWS.CONTEXT).add(AS_CONTEXT))
                .add("type", "Notification")
                .add("storage", cfg.storageRootUri())
                .add("activity", Json.createObjectBuilder()
                        .add("id", UUID.randomUUID().toString())
                        .add("type", Json.createArrayBuilder().add("Announce"))
                        .add("summary", "Access has been granted.")
                        .add("object", grantUri)   // the grant record, which the assignee may GET
                        .add("target", tgt)         // the resources the grant covers
                        .add("to", assignee)
                        .add("published", java.time.Instant.now().toString()))
                .build();
    }

    /**
     * Install one grant policy as a standalone ACR node governing {@code target}. Returns the node
     * URI, recorded on the grant so revocation removes exactly this and nothing else.
     */
    private String installPolicy(Model acp, String grantId, int n, String target, Policy p) {
        String acrUri = GRANT_ACR_NS + grantId + "-" + n;
        Resource acr = res(acrUri);
        Resource ac = res(acrUri + "#ac");
        Resource policy = res(acrUri + "#policy");
        Resource matcher = res(acrUri + "#matcher");

        acp.add(matcher, RDF.type, ACP.Matcher);
        if (p.publicAgent()) {
            acp.add(matcher, ACP.agent, ACP.PublicAgent);
        } else {
            acp.add(matcher, ACP.agent, res(p.assignee()));
        }
        if (p.client() != null) {
            acp.add(matcher, ACP.client, res(p.client()));
        }

        acp.add(policy, RDF.type, ACP.Policy);
        acp.add(policy, ACP.allOf, matcher);
        for (AccessMode m : p.modes()) {
            acp.add(policy, ACP.allow, m.iri());
        }

        acp.add(ac, RDF.type, ACP.AccessControl);
        acp.add(ac, ACP.apply, policy);

        // acp:accessControl governs the target itself. A separate ACR node, typed so the M8/H6
        // reference-counting protects it, but at a urn: URI that is never served and never touched
        // by an AcrStore.replace of the target's own {target}.acr.
        acp.add(acr, RDF.type, ACP.AccessControlResource);
        acp.add(acr, ACP.resource, res(target));
        acp.add(acr, ACP.accessControl, ac);

        // A time-boxed grant records its window on the ACR node; AcpEngine skips the node — and so
        // this policy — outside it, which is how the dateTime constraint is actually enforced.
        if (p.notBefore() != null) {
            acp.add(acr, VALID_FROM,
                    ResourceFactory.createTypedLiteral(p.notBefore(), XSDDatatype.XSDdateTime));
        }
        if (p.notAfter() != null) {
            acp.add(acr, EXPIRES,
                    ResourceFactory.createTypedLiteral(p.notAfter(), XSDDatatype.XSDdateTime));
        }
        // Every other constraint is a node AcpEngine checks against the resource and the request;
        // the node URIs are minted here, under the ACR node, so revocation can find exactly them.
        int k = 0;
        for (Constraint c : p.constraints()) {
            Resource cn = res(acrUri + "#c" + k++);
            acp.add(acr, LWSX.constraint, cn);
            acp.add(cn, LWSX.leftOperand, c.leftOperand());
            for (String v : c.values()) {
                acp.add(cn, LWSX.allowedValue, v);
            }
        }
        return acrUri;
    }

    /**
     * Install one grant policy as an ODRL {@code Agreement} of its own governing {@code target} alone.
     * Returns its identifier, recorded on the grant so revocation removes exactly this and nothing
     * else.
     *
     * <p>The constraints carry over as the engine evaluates them: a client as {@code client eq}, the
     * other access-profile constraints as {@code isAnyOf} over their values, and the validity window as
     * {@code dateTime gteq} its start and {@code dateTime lt} its end — the end exclusive, as the ACP
     * engine has always enforced it.
     */
    private String installOdrlPolicy(String grantId, int n, String target, Policy p, String assigner) {
        String uid = GRANT_POLICY_NS + grantId + "-" + n;
        Set<String> actions = new java.util.LinkedHashSet<>();
        for (String a : p.actions()) {
            actions.add(switch (a) {
                case "read" -> OdrlProfile.READ;
                case "modify" -> OdrlProfile.MODIFY;
                case "create" -> OdrlProfile.CREATE;
                default -> OdrlProfile.DELETE;
            });
        }
        List<Odrl.Constraint> constraints = new ArrayList<>();
        if (p.client() != null) {
            constraints.add(new Odrl.Atomic(OdrlProfile.CLIENT, com.ebremer.lws.vocab.ODRL.eq.getURI(),
                    List.of(Odrl.Value.literal(p.client(), OdrlProfile.XSD_STRING))));
        }
        for (Constraint c : p.constraints()) {
            String left = switch (c.leftOperand()) {
                case "client" -> OdrlProfile.CLIENT;
                case "format" -> OdrlProfile.FORMAT;
                case "type" -> OdrlProfile.TYPE;
                default -> OdrlProfile.PURPOSE;
            };
            List<Odrl.Value> values = new ArrayList<>();
            for (String v : c.values()) {
                values.add(left.equals(OdrlProfile.TYPE) || left.equals(OdrlProfile.PURPOSE)
                        ? Odrl.Value.iri(v) : Odrl.Value.literal(v, OdrlProfile.XSD_STRING));
            }
            constraints.add(new Odrl.Atomic(left, com.ebremer.lws.vocab.ODRL.isAnyOf.getURI(), values));
        }
        if (p.notBefore() != null) {
            constraints.add(new Odrl.Atomic(OdrlProfile.DATE_TIME, com.ebremer.lws.vocab.ODRL.gteq.getURI(),
                    List.of(Odrl.Value.literal(p.notBefore(), OdrlProfile.XSD_DATE_TIME))));
        }
        if (p.notAfter() != null) {
            constraints.add(new Odrl.Atomic(OdrlProfile.DATE_TIME, com.ebremer.lws.vocab.ODRL.lt.getURI(),
                    List.of(Odrl.Value.literal(p.notAfter(), OdrlProfile.XSD_DATE_TIME))));
        }
        Odrl.Rule rule = new Odrl.Rule(Odrl.Kind.PERMISSION, actions,
                p.publicAgent() ? OdrlProfile.PUBLIC : p.assignee(), assigner,
                List.of(new Odrl.Asset(target)), constraints);
        OdrlPolicyStore.install(store, new Odrl.Policy(uid,
                Set.of(com.ebremer.lws.vocab.ODRL.Agreement.getURI()),
                com.ebremer.lws.vocab.ODRL.LWS_PROFILE, null, List.of(rule)));
        return uid;
    }

    // --- Listing / retrieval / removal --------------------------------------

    /** A stored request or grant, reduced to what listing needs. */
    public record Ref(String id, long seq) {
    }

    /**
     * The requests or grants this agent may see, oldest first. A controller sees all; otherwise a
     * requester sees the requests they made, and an assignee sees the grants made out to them.
     * Assumes a read transaction.
     */
    public List<Ref> visible(AgentContext agent, boolean grants, boolean controller) {
        Model g = graph();
        Resource me = agent.isAuthenticated() ? res(agent.cidUrl()) : null;
        List<Ref> out = new ArrayList<>();
        for (var it = g.listSubjectsWithProperty(RDF.type, cls(grants ? "AccessGrant" : "AccessRequest"));
                it.hasNext();) {
            Resource s = it.next();
            if (!g.contains(s, LWSX.storage, res(cfg.storageRootUri()))) {
                continue;
            }
            if (controller || (me != null && maySee(g, s, me, grants))) {
                out.add(new Ref(idOf(s, grants), seqOf(g, s)));
            }
        }
        out.sort(Comparator.comparingLong(Ref::seq).thenComparing(Ref::id));
        return out;
    }

    private boolean maySee(Model g, Resource s, Resource me, boolean grant) {
        if (g.contains(s, LWSX.ownedBy, me)) {
            return true;   // your own request, or a grant you issued
        }
        // A grant made out to you: parse the document's assignees.
        return grant && assignees(g, s).contains(me.getURI());
    }

    private Set<String> assignees(Model g, Resource s) {
        Statement doc = g.getProperty(s, LWSX.document);
        if (doc == null) {
            return Set.of();
        }
        Set<String> out = new HashSet<>();
        try (var r = Json.createReader(new java.io.StringReader(doc.getString()))) {
            JsonArray access = r.readObject().getJsonArray("access");
            if (access != null) {
                for (JsonValue v : access) {
                    String a = v.asJsonObject().getString("assignee", null);
                    if (a != null) {
                        out.add(a);
                    }
                }
            }
        } catch (RuntimeException e) {
            // A stored document that will not parse is nobody's to see by assignee.
        }
        return out;
    }

    /**
     * Whether this agent may see a specific request/grant. Same rule as {@link #visible}, for a
     * single id. Assumes a read transaction.
     */
    public boolean maySee(AgentContext agent, boolean grant, String id, boolean controller) {
        Model g = graph();
        Resource s = node(grant, id);
        if (!g.contains(s, RDF.type, cls(grant ? "AccessGrant" : "AccessRequest"))) {
            return false;
        }
        if (controller) {
            return true;
        }
        Resource me = agent.isAuthenticated() ? res(agent.cidUrl()) : null;
        return me != null && maySee(g, s, me, grant);
    }

    /** The stored document. Assumes the caller established the agent may see it, and a read txn. */
    public JsonObject describe(boolean grant, String id) {
        Statement doc = graph().getProperty(node(grant, id), LWSX.document);
        if (doc == null) {
            throw Problem.notFound("no such access " + (grant ? "grant" : "request"));
        }
        try (var r = Json.createReader(new java.io.StringReader(doc.getString()))) {
            return r.readObject();
        }
    }

    /** Whether the agent owns (created) this request/grant — for cancel/revoke. Read txn. */
    public boolean ownedBy(AgentContext agent, boolean grant, String id) {
        return agent.isAuthenticated()
                && graph().contains(node(grant, id), LWSX.ownedBy, res(agent.cidUrl()));
    }

    public boolean exists(boolean grant, String id) {
        return graph().contains(node(grant, id), RDF.type, cls(grant ? "AccessGrant" : "AccessRequest"));
    }

    /**
     * Remove a request, or revoke a grant. For a grant this also removes the ACP policy it
     * installed — the other half of the spec's MUST. Assumes an ambient write transaction and that
     * the caller has authorized removal.
     */
    public void remove(boolean grant, String id) {
        Model g = graph();
        Resource s = node(grant, id);
        if (grant) {
            Model acp = store.acp();
            for (RDFNode pn : g.listObjectsOfProperty(s, LWSX.grantedPolicy).toList()) {
                if (!pn.isURIResource()) {
                    continue;
                }
                // Whichever language the grant was installed in, whatever the storage speaks now.
                if (pn.asResource().getURI().startsWith(GRANT_POLICY_NS)) {
                    OdrlPolicyStore.remove(store, pn.asResource().getURI());
                } else {
                    removeGrantPolicy(acp, pn.asResource());
                }
            }
            store.bumpAcpEpoch();
        }
        g.removeAll(s, null, null);
    }

    /**
     * Remove exactly the nodes {@link #installPolicy} minted for one grant policy, and nothing else.
     *
     * <p>This used to delete the graph reachable from the grant's ACR node, which walked straight
     * through the matcher's {@code acp:agent} object — a URI the requester supplies. Naming the
     * storage root's ACR as the assignee therefore made revoking one's own grant delete the root's
     * entire policy tree, well inside the hop budget: an authenticated agent with Control over a
     * single resource of their own could destroy authorization for the whole storage. (F061.)
     *
     * <p>Reachability was never the right rule here. {@code installPolicy} mints a closed, known
     * node set — {@code {acr}}, {@code #ac}, {@code #policy}, {@code #matcher} — and its javadoc
     * already promises revocation "removes exactly this and nothing else". Enumerating those four
     * keeps that promise by construction: nothing a client can write into the policy can widen what
     * a revocation deletes, so no reference counting is needed to make it safe.
     */
    private static void removeGrantPolicy(Model m, Resource acr) {
        String base = acr.getURI();
        if (base == null) {
            return;
        }
        // The constraint nodes are base#c0, base#c1, ...: only those under this ACR node's own
        // URI, never an object a client could have pointed elsewhere.
        for (RDFNode cn : m.listObjectsOfProperty(m.getResource(base), LWSX.constraint).toList()) {
            if (cn.isURIResource() && cn.asResource().getURI().startsWith(base + "#c")) {
                m.removeAll(cn.asResource(), null, null);
            }
        }
        for (String uri : List.of(base, base + "#ac", base + "#policy", base + "#matcher")) {
            m.removeAll(m.getResource(uri), null, null);
        }
    }

    // --- Parsing and validation ---------------------------------------------

    /** A grant policy, reduced to what the ACP translation needs. */
    /** @param matcher which Storage Resources this policy's targets are declared to be */
    private record Policy(Set<AccessMode> modes, Set<String> actions, boolean publicAgent, String assignee, String client,
            List<String> targets, TargetMatcher matcher,
            String notBefore, String notAfter, String inbox, List<Constraint> constraints) {
    }

    /** A constraint the ACP engine checks per request: its leftOperand and the values it accepts. */
    private record Constraint(String leftOperand, List<String> values) {
    }

    private List<Policy> parsePolicies(JsonObject doc) {
        JsonArray access = doc.getJsonArray("access");
        if (access == null || access.isEmpty()) {
            throw Problem.badRequest("an access grant requires a non-empty \"access\" array");
        }
        List<Policy> out = new ArrayList<>();
        for (JsonValue v : access) {
            if (v.getValueType() != JsonValue.ValueType.OBJECT) {
                throw Problem.badRequest("each \"access\" entry must be an object");
            }
            out.add(parsePolicy(v.asJsonObject(), inboxOf(doc)));
        }
        return out;
    }

    private Policy parsePolicy(JsonObject ap, String documentInbox) {
        // action -> modes
        JsonArray actions = ap.getJsonArray("action");
        if (actions == null || actions.isEmpty()) {
            throw Problem.badRequest("an access policy requires a non-empty \"action\" array");
        }
        EnumSet<AccessMode> modes = EnumSet.noneOf(AccessMode.class);
        Set<String> actionTerms = new java.util.LinkedHashSet<>();
        for (JsonValue a : actions) {
            String action = asString(a);
            if (!ACTIONS.contains(action)) {
                throw Problem.badRequest("unsupported action \"" + action
                        + "\"; supported: read, modify, create, delete");
            }
            actionTerms.add(action);
            modes.add(switch (action) {
                case "read" -> AccessMode.READ;
                case "create" -> AccessMode.APPEND;
                default -> AccessMode.WRITE;   // modify, delete
            });
        }

        // assignee
        String assignee = ap.getString("assignee", null);
        if (assignee == null || assignee.isBlank()) {
            throw Problem.badRequest("an access policy requires an \"assignee\"");
        }
        boolean publicAgent = PUBLIC_AGENT.equals(assignee);

        // target (required for a grant: we will not install a policy without knowing what it governs).
        // requireDataModel has already refused a target that is not an object.
        JsonObject target = ap.containsKey("target") ? ap.getJsonObject("target") : null;
        List<String> targets = new ArrayList<>();
        TargetMatcher matcherKind = TargetMatcher.ANY;
        if (target != null) {
            JsonArray value = target.getJsonArray("value");
            if (value != null) {
                for (JsonValue tv : value) {
                    targets.add(asString(tv));
                }
            }
            // The matcher: "a term or absolute URL string identifying the type of target matcher",
            // REQUIRED on a target object. One this storage does not know is refused rather than
            // dropped -- honouring the values while ignoring the type would govern resources the
            // grant never described.
            String matcher = target.getString("type", null);
            if (matcher == null || matcher.isBlank()) {
                throw Problem.badRequest("a \"target\" needs a \"type\" naming the target matcher");
            }
            if (!TARGET_MATCHERS.containsKey(matcher)) {
                throw Problem.unprocessable("this storage does not support the target matcher \""
                        + matcher + "\"; it supports DataResource, Container and StorageResource");
            }
            matcherKind = TARGET_MATCHERS.get(matcher);
        }
        if (targets.isEmpty()) {
            throw Problem.unprocessable("an access grant must name a concrete \"target.value\"; "
                    + "this storage will not install a policy without knowing the resource it governs");
        }
        for (String t : targets) {
            if (!t.startsWith(cfg.baseUri() + "/")) {
                throw Problem.unprocessable("target " + t + " is not a resource of this storage");
            }
        }

        // An optional inbox to notify the assignee at when the grant is created (a spec SHOULD).
        // lws10-access puts inbox on the grant itself (§5.3); a per-policy inbox, which this
        // storage once read instead, is still honoured when the grant has none.
        String inbox = documentInbox;
        if (inbox == null && ap.get("inbox") != null) {
            inbox = ap.getString("inbox", null);
            if (inbox != null && !isAbsoluteUri(inbox)) {
                throw Problem.badRequest("an \"inbox\" must be a URI");
            }
        }

        // constraints -- each one must hold. A lone client-eq becomes an acp:client matcher and
        // dateTime the validity window; format, type, purpose and any further client constraint
        // become constraint nodes the ACP engine checks per request. Anything outside the access
        // profile is refused rather than silently ignored, which would over-grant.
        String client = null;
        String notBefore = null;
        String notAfter = null;
        List<Constraint> checked = new ArrayList<>();
        JsonArray constraints = ap.getJsonArray("constraint");
        if (constraints != null) {
            for (JsonValue cv : constraints) {
                if (cv.getValueType() != JsonValue.ValueType.OBJECT) {
                    throw Problem.badRequest("each \"constraint\" entry must be an object");
                }
                JsonObject c = cv.asJsonObject();
                String left = c.getString("leftOperand", "");
                String op = c.getString("operator", "");
                JsonValue rv = c.get("rightOperand");
                if (rv == null) {
                    throw Problem.badRequest("a " + left + " constraint needs a rightOperand");
                }
                switch (left) {
                    case "client", "format", "type", "purpose" -> {
                        List<String> values = operandValues(left, op, rv);
                        if (left.equals("client") && op.equals("eq") && client == null) {
                            client = values.get(0);
                        } else {
                            checked.add(new Constraint(left, values));
                        }
                    }
                    case "dateTime" -> {
                        if (rv.getValueType() != JsonValue.ValueType.STRING) {
                            throw Problem.badRequest("a dateTime constraint's rightOperand is a dateTime string");
                        }
                        // canonical UTC; 400 if unparseable. Several bounds all hold, so the
                        // tightest one wins: the latest start and the earliest end.
                        java.time.Instant at = parseDateTime(((jakarta.json.JsonString) rv).getString());
                        switch (op) {
                            case "lteq", "lt" -> {   // valid until -- the grant expires
                                if (notAfter == null || at.isBefore(java.time.Instant.parse(notAfter))) {
                                    notAfter = at.toString();
                                }
                            }
                            case "gteq", "gt" -> {   // valid from -- the grant starts
                                if (notBefore == null || at.isAfter(java.time.Instant.parse(notBefore))) {
                                    notBefore = at.toString();
                                }
                            }
                            default -> throw Problem.unprocessable("a dateTime constraint supports "
                                    + "lteq/lt (valid until) or gteq/gt (valid from), not \"" + op + "\"");
                        }
                    }
                    default -> throw Problem.unprocessable("\"" + left + "\" is not a leftOperand of "
                            + "the access profile (client, format, type, purpose, dateTime); this storage "
                            + "will not create a grant it could not honour");
                }
            }
        }
        return new Policy(modes, actionTerms, publicAgent, assignee, client, targets, matcherKind,
                notBefore, notAfter, inbox, List.copyOf(checked));
    }

    /**
     * A client, format, type or purpose constraint's values: {@code eq} takes one string,
     * {@code isAnyOf} an array of them (lws10-odrl-profile §8). Client, type and purpose values are
     * URIs; a format value is a media type, compared by its essence (type/subtype, lower case).
     */
    private static List<String> operandValues(String left, String op, JsonValue rv) {
        List<JsonValue> raw = switch (op) {
            case "eq" -> {
                if (rv.getValueType() != JsonValue.ValueType.STRING) {
                    throw Problem.badRequest("an eq " + left + " constraint's rightOperand is a string");
                }
                yield List.of(rv);
            }
            case "isAnyOf" -> {
                if (rv.getValueType() != JsonValue.ValueType.ARRAY || rv.asJsonArray().isEmpty()) {
                    throw Problem.badRequest("an isAnyOf " + left + " constraint's rightOperand is a "
                            + "non-empty array");
                }
                yield rv.asJsonArray();
            }
            default -> throw Problem.unprocessable("a " + left + " constraint supports eq or isAnyOf, not \""
                    + op + "\"");
        };
        List<String> out = new ArrayList<>();
        for (JsonValue v : raw) {
            if (v.getValueType() != JsonValue.ValueType.STRING) {
                throw Problem.badRequest("a " + left + " constraint's values are strings");
            }
            String s = ((jakarta.json.JsonString) v).getString().trim();
            if (left.equals("format")) {
                out.add(ResourceAttributes.mediaTypeEssence(s));
            } else if (!isAbsoluteUri(s)) {
                throw Problem.badRequest("a " + left + " constraint's values are URIs");
            } else {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * A target must be the kind of Storage Resource its matcher names.
     *
     * <p>Checked against the store, not the grant: the matcher is the requester's description of
     * what it is asking about, and a {@code DataResource} matcher pointed at a container would
     * otherwise install a policy on a container — and a container's policy is inherited by
     * everything beneath it, so the grant would reach far past what it described. Refused for the
     * same reason an unenforceable constraint is.
     *
     * <p>Ordered after the Control check on purpose: an agent with no Control over the target learns
     * only that, never whether the target exists or what kind it is.
     */
    private void requireMatches(ResourceRegistry reg, Policy p, String target) {
        if (p.matcher() == TargetMatcher.ANY) {
            return;   // lws:StorageResource — either kind will do
        }
        var found = reg.find(target);
        if (found.isEmpty()) {
            // Consistent with how this storage answers a resource an agent holds nothing on.
            throw Problem.notFound("no such resource: " + target);
        }
        if (!p.matcher().accepts(found.get().type())) {
            throw Problem.unprocessable("target " + target + " is not a " + p.matcher().label()
                    + ", which is what this grant's target matcher names");
        }
    }

    private static java.time.Instant parseDateTime(String lexical) {
        try {
            return java.time.OffsetDateTime.parse(lexical).toInstant();
        } catch (RuntimeException offset) {
            try {
                return java.time.LocalDateTime.parse(lexical).toInstant(java.time.ZoneOffset.UTC);
            } catch (RuntimeException local) {
                throw Problem.badRequest("could not parse the dateTime \"" + lexical + "\"");
            }
        }
    }

    /**
     * The access data model, checked before anything is stored (lws10-access §5 and
     * lws10-odrl-profile): the
     * storage property is REQUIRED and names this storage; an inbox, if present, MUST be a URI;
     * access is REQUIRED, a collection of one or more objects; and each access policy has a type
     * including AccessPolicy, an action and an assignee, which are REQUIRED, and a target that,
     * if present, MUST be an object. A document that breaks one is refused: storing it would
     * serve an access request or grant that does not conform. (A non-object target used to reach
     * getJsonObject and fail with a ClassCastException -- a 500.)
     */
    private void requireDataModel(JsonObject doc, String what) {
        JsonValue storage = doc.get("storage");
        if (storage == null || storage.getValueType() != JsonValue.ValueType.STRING) {
            throw Problem.badRequest(what + " requires a \"storage\" naming the storage");
        }
        String named = ((jakarta.json.JsonString) storage).getString();
        if (!named.equals(cfg.storageRootUri()) && !named.equals(cfg.baseUri())) {
            throw Problem.unprocessable(what + " names storage " + named + ", not this storage ("
                    + cfg.storageRootUri() + ")");
        }
        inboxOf(doc);   // validates
        JsonValue access = doc.get("access");
        if (access == null || access.getValueType() != JsonValue.ValueType.ARRAY
                || access.asJsonArray().isEmpty()) {
            throw Problem.badRequest(what + " requires a non-empty \"access\" array");
        }
        for (JsonValue v : access.asJsonArray()) {
            if (v.getValueType() != JsonValue.ValueType.OBJECT) {
                throw Problem.badRequest("each \"access\" entry must be an object");
            }
            JsonObject ap = v.asJsonObject();
            if (!hasType(ap.get("type"), "AccessPolicy")) {
                throw Problem.badRequest("an access policy's \"type\" must include \"AccessPolicy\"");
            }
            if (ap.get("action") == null) {
                throw Problem.badRequest("an access policy requires an \"action\"");
            }
            if (ap.get("assignee") == null) {
                throw Problem.badRequest("an access policy requires an \"assignee\"");
            }
            if (ap.get("target") != null && ap.get("target").getValueType() != JsonValue.ValueType.OBJECT) {
                throw Problem.badRequest("an access policy's \"target\" must be an object");
            }
        }
    }

    /** The document's inbox, or null when it has none; one that is not a URI is refused. */
    private static String inboxOf(JsonObject doc) {
        JsonValue inbox = doc.get("inbox");
        if (inbox == null || inbox.getValueType() == JsonValue.ValueType.NULL) {
            return null;
        }
        String uri = inbox.getValueType() == JsonValue.ValueType.STRING
                ? ((jakarta.json.JsonString) inbox).getString() : null;
        if (uri == null || !isAbsoluteUri(uri)) {
            throw Problem.badRequest("an \"inbox\" must be a URI");
        }
        return uri;
    }

    private static boolean isAbsoluteUri(String s) {
        try {
            java.net.URI u = new java.net.URI(s);
            return u.isAbsolute() && u.getRawSchemeSpecificPart() != null
                    && !u.getRawSchemeSpecificPart().isEmpty();
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    /** True if a type value -- a string or an array of them -- includes {@code wanted}, as a term or LWS IRI. */
    private static boolean hasType(JsonValue type, String wanted) {
        if (type == null) {
            return false;
        }
        List<JsonValue> values = type.getValueType() == JsonValue.ValueType.ARRAY
                ? type.asJsonArray() : List.of(type);
        for (JsonValue t : values) {
            String v = asStringOrNull(t);
            if (wanted.equals(v) || (LWS.NS + wanted).equals(v)) {
                return true;
            }
        }
        return false;
    }

    private static void requireType(JsonObject doc, String type) {
        JsonArray types = doc.getJsonArray("type");
        boolean ok = false;
        if (types != null) {
            for (JsonValue t : types) {
                if (type.equals(asStringOrNull(t))) {
                    ok = true;
                    break;
                }
            }
        } else {
            ok = type.equals(doc.getString("type", null));
        }
        if (!ok) {
            throw Problem.badRequest("the document's \"type\" must include \"" + type + "\"");
        }
    }

    private static void requireContext(JsonObject doc) {
        JsonValue ctx = doc.get("@context");
        if (ctx == null) {
            throw Problem.badRequest("the document must carry an @context including " + LWS.CONTEXT);
        }
    }

    private static String asString(JsonValue v) {
        String s = asStringOrNull(v);
        if (s == null) {
            throw Problem.badRequest("expected a string value");
        }
        return s;
    }

    private static String asStringOrNull(JsonValue v) {
        return v instanceof JsonString js ? js.getString() : null;
    }

    private static Resource cls(String local) {
        return ResourceFactory.createResource(LWS.NS + local);
    }

    private static String idOf(Resource s, boolean grant) {
        String uri = s.getURI();
        return uri.substring((grant ? GRANT_NS : REQUEST_NS).length());
    }

    private static long seqOf(Model g, Resource s) {
        Statement st = g.getProperty(s, LWSX.seq);
        if (st == null || !st.getObject().isLiteral()) {
            return 0;
        }
        try {
            return st.getLong();
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
