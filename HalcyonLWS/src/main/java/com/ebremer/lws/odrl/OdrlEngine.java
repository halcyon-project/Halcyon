package com.ebremer.lws.odrl;

import com.ebremer.lws.auth.AgentContext;
import com.ebremer.lws.authz.AccessEngine;
import com.ebremer.lws.authz.NewResource;
import com.ebremer.lws.authz.Operation;
import com.ebremer.lws.authz.ResourceAttributes;
import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.vocab.LWSX;
import com.ebremer.lws.vocab.ODRL;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decides what an agent may do to a resource, from the ODRL policies in {@code urn:lws:odrl}: the
 * evaluator of the LWS ODRL access profile (lws10-odrl-profile), as {@code AcpEngine} is of ACP.
 *
 * <h2>Which policies</h2>
 *
 * A resource's <em>effective rules</em> are the rules of every policy with a target that covers it:
 * the resource itself, named as a single asset ("the permission applies only to that resource"), or
 * the asset collection of the resource or any container above it ("the container itself and all
 * Storage Resources contained, directly or indirectly, within that container"), provided the resource
 * satisfies the collection's refinements. Containment is followed by {@link LWSX#parent}, never by
 * the URI — the flat storage has no hierarchy in its URIs. A collection is how a policy reaches what a
 * container holds; naming a container as a single asset reaches the container alone.
 *
 * <h2>Whether a rule applies</h2>
 *
 * A rule applies to a request when its action is the operation's or encompasses it ({@code use}
 * encompasses every action, {@link OdrlProfile#covers}), its assignee is the agent
 * ({@link #assigneeMatches}), its target covers the resource, and every constraint is satisfied.
 * Operations are the profile's actions: read, modify, create ({@code lws:create}), delete, and
 * control, which is ODRL's {@code grantUse}.
 *
 * <p>Conditions are three-valued. A constraint this storage cannot judge for a request — a
 * {@code purpose}, which no request states; a {@code client} when the agent's credential names none —
 * is <em>unknown</em>, and an unknown is never enough: a permission applies only when its conditions
 * are certainly met, and a prohibition applies unless its conditions are certainly not. Either way an
 * unknown fails closed.
 *
 * <h2>Permissions, prohibitions and conflicts</h2>
 *
 * An operation is permitted when some applicable permission permits it and no applicable prohibition
 * prohibits it. When both apply, ODRL's conflict strategy decides (ODRL Information Model 2.2,
 * 2.10): {@code perm} lets the permission override, {@code prohibit} the prohibition, and
 * {@code invalid} — ODRL's default — voids the policy. The rules of every effective policy merge into
 * one decision, and "if a Policy has multiple conflict property values (for example, after a Policy
 * merge or inheritance) and there are conflicting Rules then the entire Policy MUST be void". So a
 * conflict permits only when every policy with an applicable rule says {@code perm}; any other
 * combination refuses.
 *
 * <h2>Creating</h2>
 *
 * Create is asked of the container, with the resource to be created ({@link #allowsCreate}). A
 * single-asset target "MUST identify a container, and a resource may be created directly within that
 * container"; an asset collection admits a create "within any container that is a member of the
 * collection, provided that the created resource would itself be a member of the collection,
 * including satisfying all of the collection's refinements" — so refinements are evaluated against
 * the new resource, as the request describes it. {@link #operations} reports create on a container
 * when some resource could be created there.
 *
 * <p>Reads go against the raw dataset, as {@code AcpEngine}'s do. One instance per request and agent;
 * every method needs an ambient transaction.
 */
public final class OdrlEngine implements AccessEngine {

    private static final Logger LOG = LoggerFactory.getLogger(OdrlEngine.class);

    /** Refuse to follow a parent chain longer than this. */
    private static final int MAX_DEPTH = 256;

    private final LwsStore store;
    private final Instant now = Instant.now();

    private final Map<String, Set<Operation>> memo = new HashMap<>();
    private final Map<String, Odrl.Policy> policies = new HashMap<>();
    private final Map<String, List<String>> chains = new HashMap<>();

    public OdrlEngine(LwsStore store) {
        this.store = store;
    }

    @Override
    public Set<Operation> operations(AgentContext ctx, String resourceUri) {
        Set<Operation> known = memo.get(resourceUri);
        if (known == null) {
            known = compute(ctx, resourceUri);
            memo.put(resourceUri, known);
        }
        return known;
    }

    @Override
    public boolean allowsCreate(AgentContext ctx, String containerUri, NewResource created) {
        if (!ResourceAttributes.isContainer(store, containerUri)) {
            return false;   // "it MUST identify a container"
        }
        List<String> chain = chain(containerUri);
        List<Odrl.Policy> effective = effective(chain);
        return decide(ctx, containerUri, chain, effective, OdrlProfile.CREATE, Asset.of(created), true);
    }

    private Set<Operation> compute(AgentContext ctx, String uri) {
        List<String> chain = chain(uri);
        List<Odrl.Policy> effective = effective(chain);
        if (effective.isEmpty()) {
            return Set.of();
        }
        Asset existing = Asset.existing(store, uri);
        EnumSet<Operation> ops = EnumSet.noneOf(Operation.class);
        for (Operation op : List.of(Operation.READ, Operation.MODIFY, Operation.DELETE, Operation.CONTROL)) {
            if (decide(ctx, uri, chain, effective, OdrlProfile.actionOf(op), existing, false)) {
                ops.add(op);
            }
        }
        // Create is only ever into a container, and is reported when SOME resource could be made there.
        if (ResourceAttributes.isContainer(store, uri)
                && decide(ctx, uri, chain, effective, OdrlProfile.CREATE, Asset.ANY, true)) {
            ops.add(Operation.CREATE);
        }
        return ops;
    }

    /**
     * Whether the effective rules permit {@code action} on {@code uri}.
     *
     * @param asset  what the action is on, as refinements and asset operands see it: the resource
     *               itself, or for a create the resource to be created
     * @param create the action is a create into {@code uri}, so a collection's refinements are asked of
     *               {@code asset} (the new resource), not of the container
     */
    private boolean decide(AgentContext ctx, String uri, List<String> chain, List<Odrl.Policy> effective,
            String action, Asset asset, boolean create) {
        Set<Odrl.Policy> permitting = new HashSet<>();
        Set<Odrl.Policy> prohibiting = new HashSet<>();
        for (Odrl.Policy p : effective) {
            for (Odrl.Rule r : p.rules()) {
                if (r.actions().stream().noneMatch(a -> OdrlProfile.covers(a, action))) {
                    continue;
                }
                if (!assigneeMatches(r.assignee(), ctx, uri)) {
                    continue;
                }
                Eval e = new Eval(ctx, asset, r.kind() == Odrl.Kind.PERMISSION);
                Tri applies = targets(r.targets(), uri, chain, e).and(e.all(r.constraints()));
                if (r.kind() == Odrl.Kind.PERMISSION ? applies == Tri.TRUE : applies != Tri.FALSE) {
                    (r.kind() == Odrl.Kind.PERMISSION ? permitting : prohibiting).add(p);
                }
            }
        }
        if (permitting.isEmpty()) {
            return false;
        }
        if (prohibiting.isEmpty()) {
            return true;
        }
        // A conflict. Permitted only if every policy that spoke to this action says perm.
        Set<Odrl.Policy> involved = new HashSet<>(permitting);
        involved.addAll(prohibiting);
        return involved.stream().allMatch(p -> ODRL.perm.getURI().equals(p.conflictStrategy()));
    }

    /** Whether any of a rule's targets covers {@code uri}. */
    private static Tri targets(List<Odrl.Target> targets, String uri, List<String> chain, Eval e) {
        Tri any = Tri.FALSE;
        for (Odrl.Target t : targets) {
            Tri covers = switch (t) {
                case Odrl.Asset a -> a.uri().equals(uri) ? Tri.TRUE : Tri.FALSE;
                case Odrl.Collection c -> chain.contains(c.source()) ? e.all(c.refinements()) : Tri.FALSE;
            };
            any = any.or(covers);
        }
        return any;
    }

    /**
     * Whether {@code assignee} names the agent: everyone ({@code foaf:Agent}), any authenticated agent,
     * the agent that created or owns {@code uri}, or the agent's own CID URL.
     */
    private boolean assigneeMatches(String assignee, AgentContext ctx, String uri) {
        if (OdrlProfile.PUBLIC.equals(assignee)) {
            return true;
        }
        if (!ctx.isAuthenticated()) {
            return false;
        }
        if (OdrlProfile.AUTHENTICATED.equals(assignee)) {
            return true;
        }
        if (OdrlProfile.CREATOR.equals(assignee)) {
            return isSelf(uri, LWSX.createdBy, ctx.cidUrl());
        }
        if (OdrlProfile.OWNER.equals(assignee)) {
            return isSelf(uri, LWSX.ownedBy, ctx.cidUrl());
        }
        return assignee.equals(ctx.cidUrl());
    }

    private boolean isSelf(String uri, org.apache.jena.rdf.model.Property p, String cidUrl) {
        Statement st = store.system().getProperty(ResourceFactory.createResource(uri), p);
        return st != null && st.getObject().isURIResource()
                && st.getObject().asResource().getURI().equals(cidUrl);
    }

    // --- Finding the effective policies --------------------------------------

    /** The resource, then each container above it, nearest first. */
    private List<String> chain(String uri) {
        List<String> known = chains.get(uri);
        if (known != null) {
            return known;
        }
        Model sys = store.system();
        List<String> out = new ArrayList<>();
        out.add(uri);
        Resource cur = ResourceFactory.createResource(uri);
        for (int depth = 0; depth < MAX_DEPTH; depth++) {
            Statement st = sys.getProperty(cur, LWSX.parent);
            if (st == null || !st.getObject().isURIResource()) {
                break;
            }
            cur = st.getObject().asResource();
            out.add(cur.getURI());
        }
        chains.put(uri, out);
        return out;
    }

    /**
     * Every policy with a rule whose target names a resource in {@code chain} directly, or an asset
     * collection with its source there. A direct target on an ancestor does not reach the resource, but
     * finding its policy is harmless: {@link #targets} decides coverage rule by rule.
     */
    private List<Odrl.Policy> effective(List<String> chain) {
        Model g = store.odrl();
        Map<String, Odrl.Policy> out = new LinkedHashMap<>();
        Set<Resource> rules = new HashSet<>();
        String self = chain.get(0);
        rules.addAll(g.listSubjectsWithProperty(ODRL.target, g.createResource(self)).toList());
        for (String c : chain) {
            for (Resource coll : g.listSubjectsWithProperty(ODRL.source, g.createResource(c)).toList()) {
                rules.addAll(g.listSubjectsWithProperty(ODRL.target, coll).toList());
            }
        }
        for (Resource rule : rules) {
            for (Resource policy : policiesOf(g, rule)) {
                Odrl.Policy p = load(g, policy);
                if (p != null) {
                    out.putIfAbsent(p.uid(), p);
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    private static List<Resource> policiesOf(Model g, Resource rule) {
        List<Resource> out = new ArrayList<>(g.listSubjectsWithProperty(ODRL.permission, rule).toList());
        out.addAll(g.listSubjectsWithProperty(ODRL.prohibition, rule).toList());
        // A policy-level target: the "rule" found is the policy itself.
        if (g.contains(rule, ODRL.permission) || g.contains(rule, ODRL.prohibition)) {
            out.add(rule);
        }
        return out;
    }

    /**
     * A stored policy, read once per engine. One that no longer reads as an enforceable policy is
     * skipped — it grants nothing, and a prohibition it held is lost, so it is logged loudly; nothing
     * this storage writes can be in that state.
     */
    private Odrl.Policy load(Model g, Resource policy) {
        if (!policy.isURIResource()) {
            return null;
        }
        String uid = policy.getURI();
        if (policies.containsKey(uid)) {
            return policies.get(uid);
        }
        Odrl.Policy p;
        try {
            p = OdrlRdf.read(g, policy, false);
        } catch (RuntimeException e) {
            LOG.error("the stored ODRL policy <{}> cannot be enforced and is ignored: {}", uid, e.getMessage());
            p = null;
        }
        policies.put(uid, p);
        return p;
    }

    // --- Three-valued evaluation -----------------------------------------------

    /** Kleene's three truth values. */
    enum Tri {
        TRUE, FALSE, UNKNOWN;

        Tri and(Tri o) {
            if (this == FALSE || o == FALSE) {
                return FALSE;
            }
            return this == TRUE && o == TRUE ? TRUE : UNKNOWN;
        }

        Tri or(Tri o) {
            if (this == TRUE || o == TRUE) {
                return TRUE;
            }
            return this == FALSE && o == FALSE ? FALSE : UNKNOWN;
        }

        static Tri of(boolean b) {
            return b ? TRUE : FALSE;
        }
    }

    /**
     * What an action is on, as {@code format} and {@code type} see it. {@link #ANY} is a resource
     * yet to be described — the "could anything be created here" of {@link #operations} — about which
     * every asset condition is decided in the agent's favour.
     */
    record Asset(Supplier<String> format, Supplier<Set<String>> types, boolean any) {

        static final Asset ANY = new Asset(() -> null, Set::of, true);

        static Asset of(NewResource r) {
            return new Asset(r::format, r::types, false);
        }

        static Asset existing(LwsStore store, String uri) {
            return new Asset(memo(() -> ResourceAttributes.format(store, uri)),
                    memo(() -> ResourceAttributes.types(store, uri)), false);
        }

        private static <T> Supplier<T> memo(Supplier<T> s) {
            Object[] box = new Object[1];
            boolean[] done = new boolean[1];
            return () -> {
                if (!done[0]) {
                    box[0] = s.get();
                    done[0] = true;
                }
                @SuppressWarnings("unchecked")
                T t = (T) box[0];
                return t;
            };
        }
    }

    /** One rule's evaluation: the agent, the asset, and which way an undescribed asset leans. */
    private final class Eval {

        private final AgentContext ctx;
        private final Asset asset;
        private final boolean permission;

        Eval(AgentContext ctx, Asset asset, boolean permission) {
            this.ctx = ctx;
            this.asset = asset;
            this.permission = permission;
        }

        Tri all(List<Odrl.Constraint> cs) {
            Tri out = Tri.TRUE;
            for (Odrl.Constraint c : cs) {
                out = out.and(eval(c));
                if (out == Tri.FALSE) {
                    return out;
                }
            }
            return out;
        }

        Tri eval(Odrl.Constraint c) {
            return switch (c) {
                case Odrl.Logical l -> logical(l);
                case Odrl.Atomic a -> atomic(a);
            };
        }

        private Tri logical(Odrl.Logical l) {
            List<Tri> vs = l.constraints().stream().map(this::eval).toList();
            String op = l.operand();
            if (op.equals(ODRL.and.getURI())) {
                return vs.stream().reduce(Tri.TRUE, Tri::and);
            }
            if (op.equals(ODRL.or.getURI())) {
                return vs.stream().reduce(Tri.FALSE, Tri::or);
            }
            if (op.equals(ODRL.xone.getURI())) {
                if (vs.contains(Tri.UNKNOWN)) {
                    return Tri.UNKNOWN;
                }
                return Tri.of(vs.stream().filter(v -> v == Tri.TRUE).count() == 1);
            }
            return Tri.UNKNOWN;
        }

        private Tri atomic(Odrl.Atomic a) {
            String left = a.leftOperand();
            if (OdrlProfile.ASSET_OPERANDS.contains(left) && asset.any()) {
                // Nothing is known of the resource yet: lean whichever way could let the agent act.
                return Tri.of(permission);
            }
            if (left.equals(OdrlProfile.DATE_TIME)) {
                return dateTime(a);
            }
            if (left.equals(OdrlProfile.CLIENT)) {
                return ctx.clientId() == null ? Tri.UNKNOWN : compare(Set.of(ctx.clientId()), a, false);
            }
            if (left.equals(OdrlProfile.FORMAT)) {
                String f = asset.format().get();
                return f == null ? Tri.UNKNOWN : compare(Set.of(f), a, true);
            }
            if (left.equals(OdrlProfile.TYPE)) {
                Set<String> ts = asset.types().get();
                return ts.isEmpty() ? Tri.UNKNOWN : compare(ts, a, false);
            }
            // purpose: no request states one, so no request can be shown to meet one -- and anything
            // a stored policy holds that this storage does not evaluate is likewise unknown.
            return Tri.UNKNOWN;
        }

        private Tri dateTime(Odrl.Atomic a) {
            Instant at = OdrlProfile.instant(a.values().get(0));
            if (at == null) {
                return Tri.UNKNOWN;
            }
            int cmp = now.compareTo(at);
            String op = a.operator();
            if (op.equals(ODRL.eq.getURI())) {
                return Tri.of(cmp == 0);
            }
            if (op.equals(ODRL.neq.getURI())) {
                return Tri.of(cmp != 0);
            }
            if (op.equals(ODRL.lt.getURI())) {
                return Tri.of(cmp < 0);
            }
            if (op.equals(ODRL.lteq.getURI())) {
                return Tri.of(cmp <= 0);
            }
            if (op.equals(ODRL.gt.getURI())) {
                return Tri.of(cmp > 0);
            }
            if (op.equals(ODRL.gteq.getURI())) {
                return Tri.of(cmp >= 0);
            }
            return Tri.UNKNOWN;
        }

        /**
         * The equality and set operators, with the actual value(s) on the left: {@code eq} — some
         * actual value is the value (for a resource's several types, "the resource has this type");
         * {@code neq} — none is; {@code isAnyOf} — some actual value is among the values;
         * {@code isNoneOf} — none is; {@code isAllOf} — every value is among the actual values.
         */
        private Tri compare(Set<String> actual, Odrl.Atomic a, boolean mediaType) {
            Set<String> have = new HashSet<>();
            for (String s : actual) {
                have.add(mediaType ? ResourceAttributes.mediaTypeEssence(s) : s);
            }
            // A container's representation keeps the name the drafts before 23 November 2026 gave it.
            if (mediaType && have.stream().anyMatch(ResourceAttributes::containerFormat)) {
                have.add(ResourceAttributes.CONTAINER_FORMAT);
                have.add(ResourceAttributes.EARLIER_CONTAINER_FORMAT);
            }
            List<String> values = new ArrayList<>();
            for (String v : OdrlProfile.texts(a.values())) {
                values.add(mediaType ? ResourceAttributes.mediaTypeEssence(v) : v);
            }
            boolean anyIn = values.stream().anyMatch(have::contains);
            String op = a.operator();
            if (op.equals(ODRL.eq.getURI()) || op.equals(ODRL.isAnyOf.getURI())) {
                return Tri.of(anyIn);
            }
            if (op.equals(ODRL.neq.getURI()) || op.equals(ODRL.isNoneOf.getURI())) {
                return Tri.of(!anyIn);
            }
            if (op.equals(ODRL.isAllOf.getURI())) {
                return Tri.of(have.containsAll(values));
            }
            return Tri.UNKNOWN;
        }
    }

    /** For tests: the policies effective for a resource, by identifier. */
    List<String> effectivePolicyIds(String uri) {
        return effective(chain(uri)).stream().map(Odrl.Policy::uid).toList();
    }
}
