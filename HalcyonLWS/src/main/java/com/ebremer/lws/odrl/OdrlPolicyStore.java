package com.ebremer.lws.odrl;

import com.ebremer.lws.acp.AcrStore;
import com.ebremer.lws.http.Problem;
import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.store.ResourceRegistry;
import com.ebremer.lws.vocab.ODRL;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFFormat;

/**
 * The ODRL policies in {@code urn:lws:odrl}: a resource's own policy, served and replaced at
 * {@code {resource}.acr}, and the policies the storage installs itself (the root's seeded policy and
 * access grants').
 *
 * <p>A resource's own policy is one ODRL policy whose identifier is {@code {resource}.acr} and every
 * one of whose rules targets that resource — as a single asset, or as the asset collection with that
 * resource as its source. That is the whole of what it may govern: a client with control over one
 * resource can write policy for it, and for what it contains, and for nothing else. Everything else is
 * {@link OdrlRdf}'s canonical form, which is what makes replacing or removing one policy touch no
 * other.
 *
 * <p>Every method assumes an ambient transaction; the writes, a write transaction.
 */
public final class OdrlPolicyStore {

    private OdrlPolicyStore() {
    }

    /** The identifier of a resource's own policy, which is also where it is served. */
    public static String policyUri(String resourceUri) {
        return AcrStore.acrUri(resourceUri);
    }

    /** A resource's own policy, or {@code null} when it has none. */
    public static Odrl.Policy read(LwsStore store, String resourceUri) {
        Model g = store.odrl();
        Resource p = g.createResource(policyUri(resourceUri));
        if (!g.contains(p, null, (RDFNode) null)) {
            return null;
        }
        return OdrlRdf.read(g, p, false);
    }

    /**
     * The policy a resource with none is shown as: no rules, so nothing granted by it — whatever an
     * ancestor's collection grants still applies.
     */
    public static Odrl.Policy empty(String resourceUri) {
        return new Odrl.Policy(policyUri(resourceUri), Set.of(ODRL.Set.getURI()), ODRL.LWS_PROFILE, null, List.of());
    }

    /**
     * A strong entity tag over a resource's own policy: a digest of its canonical triples, sorted, as
     * {@code AcrStore.etag} digests an ACR — so it moves exactly when what a GET would serve does.
     */
    public static String etag(LwsStore store, String resourceUri) {
        Model closure = OdrlRdf.closure(store.odrl(), policyUri(resourceUri));
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        RDFDataMgr.write(bos, closure, RDFFormat.NTRIPLES);
        String[] lines = bos.toString(StandardCharsets.UTF_8).split("\n");
        Arrays.sort(lines);
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
        for (String line : lines) {
            md.update(line.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
        }
        return "\"o" + Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest()) + "\"";
    }

    /**
     * Replace a resource's own policy. A policy with no rules removes it.
     *
     * <p>The policy must be the resource's own: identified as {@code {resource}.acr}, and with every
     * target the resource itself or the asset collection it is the source of. Otherwise a client with
     * control over one resource could write a policy that governs another.
     *
     * @throws Problem 422 for a policy that is not the resource's own
     */
    public static void replace(LwsStore store, String resourceUri, Odrl.Policy policy) {
        String uid = policyUri(resourceUri);
        if (!uid.equals(policy.uid())) {
            throw Problem.unprocessable("the policy of " + resourceUri + " is identified as <" + uid
                    + ">, not <" + policy.uid() + ">");
        }
        for (Odrl.Rule r : policy.rules()) {
            for (Odrl.Target t : r.targets()) {
                String governs = switch (t) {
                    case Odrl.Asset a -> a.uri();
                    case Odrl.Collection c -> c.source();
                };
                if (!governs.equals(resourceUri)) {
                    throw Problem.unprocessable("a resource's policy governs that resource and what it"
                            + " contains; refusing a target of " + governs + " in the policy of " + resourceUri);
                }
            }
        }
        remove(store, uid);
        if (!policy.rules().isEmpty()) {
            OdrlRdf.write(store.odrl(), policy);
        }
        // A container's listing is filtered by policy, so every cached listing must revalidate (C6).
        store.bumpAcpEpoch();
    }

    /** Install a policy the storage writes itself: the root's seeded policy, or an access grant's. */
    public static void install(LwsStore store, Odrl.Policy policy) {
        OdrlProfile.validate(policy);
        remove(store, policy.uid());
        OdrlRdf.write(store.odrl(), policy);
    }

    /** Remove one policy: its identifier and the nodes minted under it, and nothing else. */
    public static void remove(LwsStore store, String policyUri) {
        Model g = store.odrl();
        g.remove(OdrlRdf.closure(g, policyUri));
    }

    /**
     * Forget every policy that governs a resource being deleted: its own, and any other with a rule
     * that targets it or the collection it is the source of — an access grant's, typically. A deleted
     * resource's URI may be reused (the slug storage reuses them), and nothing may still govern it when
     * it is (H6, F059). An ancestor's collection is not touched: it governs the ancestor too.
     */
    public static void purge(LwsStore store, String resourceUri) {
        Model g = store.odrl();
        Resource r = g.createResource(resourceUri);
        Set<String> doomed = new LinkedHashSet<>();
        if (g.contains(g.createResource(policyUri(resourceUri)), null, (RDFNode) null)) {
            doomed.add(policyUri(resourceUri));
        }
        List<Resource> rules = new ArrayList<>(g.listSubjectsWithProperty(ODRL.target, r).toList());
        for (Resource coll : g.listSubjectsWithProperty(ODRL.source, r).toList()) {
            rules.addAll(g.listSubjectsWithProperty(ODRL.target, coll).toList());
        }
        for (Resource rule : rules) {
            for (Resource p : g.listSubjectsWithProperty(ODRL.permission, rule).toList()) {
                doomed.add(p.getURI());
            }
            for (Resource p : g.listSubjectsWithProperty(ODRL.prohibition, rule).toList()) {
                doomed.add(p.getURI());
            }
        }
        for (String uid : doomed) {
            if (uid != null) {
                remove(store, uid);
            }
        }
    }

    /**
     * Carry policies along with resources that were renamed (a move on a storage whose URIs are paths):
     * a resource's own policy is renamed with it, nodes and all, and every target and collection source
     * that names a renamed resource follows it. Assignees and assigners are agents, whose identity does
     * not change with a profile document's address, and are left alone — as {@code AcrStore.rename}
     * leaves an {@code acp:agent}.
     *
     * @param renamed every renamed resource, previous URI to new
     */
    public static void rename(LwsStore store, Map<String, String> renamed) {
        Map<String, String> own = new HashMap<>();
        renamed.forEach((from, to) -> own.put(policyUri(from), policyUri(to)));
        Model g = store.odrl();
        List<Statement> before = new ArrayList<>();
        List<Statement> after = new ArrayList<>();
        for (Statement st : g.listStatements().toList()) {
            Resource s = renamedNode(st.getSubject(), own).asResource();
            RDFNode o = st.getPredicate().equals(ODRL.target) || st.getPredicate().equals(ODRL.source)
                    ? renamedNode(renamedNode(st.getObject(), renamed), own)
                    : st.getPredicate().equals(ODRL.assignee) || st.getPredicate().equals(ODRL.assigner)
                            ? st.getObject()
                            : renamedNode(st.getObject(), own);
            if (!s.equals(st.getSubject()) || !o.equals(st.getObject())) {
                before.add(st);
                after.add(g.createStatement(s, st.getPredicate(), o));
            }
        }
        g.remove(before);
        g.add(after);
    }

    /** A node under its new name, if it is (a fragment of) one of {@code names}' keys. */
    private static RDFNode renamedNode(RDFNode n, Map<String, String> names) {
        if (!n.isURIResource()) {
            return n;
        }
        String uri = n.asResource().getURI();
        String to = ResourceRegistry.renameIri(uri, names);
        return to.equals(uri) ? n : ResourceFactory.createResource(to);
    }
}
