package com.ebremer.lws.odrl;

import com.ebremer.lws.http.Problem;
import com.ebremer.lws.vocab.ODRL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.RDF;

/**
 * An ODRL policy as RDF, in the ODRL vocabulary: how a policy is kept in the policy graph, and how a
 * client may write one in Turtle.
 *
 * <p><strong>Written canonically.</strong> Every node a policy needs — its rules, asset collections,
 * constraints, list cells — is minted under the policy's own identifier ({@code {uid}#rule-0},
 * {@code {uid}#rule-0-constraint-1}, ...), never a blank node and never a client's choice of name. So
 * a policy's triples are exactly those whose subject is its identifier or a fragment of it
 * ({@link #closure}), which is what lets a policy be replaced or removed without walking anything a
 * client could point elsewhere, and without disturbing any other policy in the same graph.
 *
 * <p><strong>Read strictly.</strong> {@link #read} accepts the shapes ODRL's RDF takes — policy-level
 * properties expanded onto each rule, several assignees as several rules, logical constraints over
 * {@code rdf:List}s — and refuses anything it would otherwise have to ignore: a duty, a refined party, a
 * predicate it does not know, or (with {@code strict}) a triple no part of the policy accounts for.
 */
public final class OdrlRdf {

    private static final Set<Property> POLICY_PREDICATES = Set.of(RDF.type, ODRL.uid, ODRL.profile,
            ODRL.conflict, ODRL.permission, ODRL.prohibition, ODRL.action, ODRL.assignee, ODRL.assigner,
            ODRL.target);
    private static final Set<Property> RULE_PREDICATES = Set.of(RDF.type, ODRL.uid, ODRL.action,
            ODRL.assignee, ODRL.assigner, ODRL.target, ODRL.constraint);
    private static final Set<Property> UNSUPPORTED = Set.of(ODRL.obligation, ODRL.duty, ODRL.remedy,
            ODRL.consequence, ODRL.inheritFrom, ODRL.andSequence, ODRL.rightOperandReference,
            ODRL.dataType, ODRL.unit, ODRL.status, ODRL.partOf, ODRL.refinement);

    private OdrlRdf() {
    }

    // --- Writing -----------------------------------------------------------

    /** A node minted under the policy's identifier. */
    static Resource node(String uid, String local) {
        return ResourceFactory.createResource(uid + (uid.indexOf('#') < 0 ? "#" : "-") + local);
    }

    /** Add {@code p}, in canonical form, to {@code m}. */
    public static void write(Model m, Odrl.Policy p) {
        Resource policy = m.createResource(p.uid());
        for (String t : p.types()) {
            policy.addProperty(RDF.type, m.createResource(t));
        }
        policy.addProperty(ODRL.profile, m.createResource(p.profile() == null ? ODRL.LWS_PROFILE : p.profile()));
        if (p.conflict() != null) {
            policy.addProperty(ODRL.conflict, m.createResource(p.conflict()));
        }
        int i = 0;
        for (Odrl.Rule r : p.rules()) {
            String base = "rule-" + i++;
            Resource rule = node(p.uid(), base).inModel(m);
            boolean perm = r.kind() == Odrl.Kind.PERMISSION;
            policy.addProperty(perm ? ODRL.permission : ODRL.prohibition, rule);
            rule.addProperty(RDF.type, perm ? ODRL.Permission : ODRL.Prohibition);
            for (String a : r.actions()) {
                rule.addProperty(ODRL.action, m.createResource(a));
            }
            rule.addProperty(ODRL.assignee, m.createResource(r.assignee()));
            if (r.assigner() != null) {
                rule.addProperty(ODRL.assigner, m.createResource(r.assigner()));
            }
            int t = 0;
            for (Odrl.Target target : r.targets()) {
                switch (target) {
                    case Odrl.Asset a -> rule.addProperty(ODRL.target, m.createResource(a.uri()));
                    case Odrl.Collection c -> {
                        Resource coll = node(p.uid(), base + "-target-" + t).inModel(m);
                        coll.addProperty(RDF.type, ODRL.AssetCollection);
                        coll.addProperty(ODRL.source, m.createResource(c.source()));
                        writeConstraints(m, p.uid(), base + "-target-" + t + "-refinement-", coll,
                                ODRL.refinement, c.refinements());
                        rule.addProperty(ODRL.target, coll);
                    }
                }
                t++;
            }
            writeConstraints(m, p.uid(), base + "-constraint-", rule, ODRL.constraint, r.constraints());
        }
    }

    private static void writeConstraints(Model m, String uid, String prefix, Resource owner, Property p,
            List<Odrl.Constraint> cs) {
        int j = 0;
        for (Odrl.Constraint c : cs) {
            owner.addProperty(p, writeConstraint(m, uid, prefix + j++, c));
        }
    }

    private static Resource writeConstraint(Model m, String uid, String local, Odrl.Constraint c) {
        Resource n = node(uid, local).inModel(m);
        switch (c) {
            case Odrl.Atomic a -> {
                n.addProperty(RDF.type, ODRL.Constraint);
                n.addProperty(ODRL.leftOperand, m.createResource(a.leftOperand()));
                n.addProperty(ODRL.operator, m.createResource(a.operator()));
                for (Odrl.Value v : a.values()) {
                    n.addProperty(ODRL.rightOperand, v.isIri()
                            ? m.createResource(v.iri())
                            : OdrlProfile.XSD_STRING.equals(v.datatype()) || v.datatype() == null
                                    ? m.createLiteral(v.lexical())
                                    : m.createTypedLiteral(v.lexical(), v.datatype()));
                }
            }
            case Odrl.Logical l -> {
                n.addProperty(RDF.type, ODRL.LogicalConstraint);
                // The list's cells are minted too, so that the policy's closure reaches them.
                Resource head = RDF.nil;
                List<Resource> members = new ArrayList<>();
                int k = 0;
                for (Odrl.Constraint inner : l.constraints()) {
                    members.add(writeConstraint(m, uid, local + "-" + k++, inner));
                }
                for (int x = members.size() - 1; x >= 0; x--) {
                    Resource cell = node(uid, local + "-list-" + x).inModel(m);
                    cell.addProperty(RDF.first, members.get(x));
                    cell.addProperty(RDF.rest, head);
                    head = cell;
                }
                n.addProperty(m.createProperty(l.operand()), head);
            }
        }
        return n;
    }

    // --- The closure ---------------------------------------------------------

    /**
     * A policy's own triples: those whose subject is its identifier or a node minted under it. Follows
     * only nodes minted under the identifier, never an object a client could have named — the assignee,
     * the target — so it cannot wander into another policy or anything else in the graph.
     */
    public static Model closure(Model src, String uid) {
        Model out = ModelFactory.createDefaultModel();
        String own = uid + (uid.indexOf('#') < 0 ? "#" : "-");
        Set<Resource> seen = new HashSet<>();
        List<Resource> frontier = new ArrayList<>(List.of(ResourceFactory.createResource(uid)));
        while (!frontier.isEmpty()) {
            Resource r = frontier.remove(frontier.size() - 1);
            if (!seen.add(r)) {
                continue;
            }
            for (Statement st : src.listStatements(r, null, (RDFNode) null).toList()) {
                out.add(st);
                RDFNode o = st.getObject();
                if (o.isURIResource() && o.asResource().getURI().startsWith(own)) {
                    frontier.add(o.asResource());
                }
            }
        }
        return out;
    }

    // --- Reading -----------------------------------------------------------

    /**
     * The policy {@code policyNode} heads in {@code m}, expanded to atomic rules and validated.
     *
     * @param strict refuse a triple in {@code m} that no part of this policy accounts for — for a
     *               policy a client wrote, which must say nothing this reader would drop
     * @throws Problem 400 for RDF that is not a policy, 422 for one this storage cannot enforce
     */
    public static Odrl.Policy read(Model m, Resource policyNode, boolean strict) {
        Reader r = new Reader(m);
        Odrl.Policy p = r.policy(policyNode);
        if (strict) {
            Model stray = m.difference(r.consumed);
            if (!stray.isEmpty()) {
                Statement first = stray.listStatements().next();
                throw Problem.unprocessable("every triple must be part of the policy <" + policyNode.getURI()
                        + ">; refusing <" + first.getSubject() + "> <" + first.getPredicate() + "> "
                        + first.getObject());
            }
        }
        OdrlProfile.validate(p);
        return p;
    }

    /** IRIs in natural order (digit runs compared as numbers), then everything else. */
    static int compareNodes(RDFNode a, RDFNode b) {
        boolean ua = a.isURIResource();
        boolean ub = b.isURIResource();
        if (ua != ub) {
            return ua ? -1 : 1;
        }
        String x = ua ? a.asResource().getURI() : a.toString();
        String y = ub ? b.asResource().getURI() : b.toString();
        int i = 0;
        int j = 0;
        while (i < x.length() && j < y.length()) {
            char cx = x.charAt(i);
            char cy = y.charAt(j);
            if (Character.isDigit(cx) && Character.isDigit(cy)) {
                int si = i;
                int sj = j;
                while (i < x.length() && Character.isDigit(x.charAt(i))) {
                    i++;
                }
                while (j < y.length() && Character.isDigit(y.charAt(j))) {
                    j++;
                }
                String nx = x.substring(si, i).replaceFirst("^0+(?=.)", "");
                String ny = y.substring(sj, j).replaceFirst("^0+(?=.)", "");
                int c = nx.length() != ny.length() ? Integer.compare(nx.length(), ny.length()) : nx.compareTo(ny);
                if (c != 0) {
                    return c;
                }
            } else {
                if (cx != cy) {
                    return Character.compare(cx, cy);
                }
                i++;
                j++;
            }
        }
        return Integer.compare(x.length() - i, y.length() - j);
    }

    /** The subjects in {@code m} that are policies: typed with a policy class, or holding a rule. */
    public static Set<Resource> policyNodes(Model m) {
        Set<Resource> out = new LinkedHashSet<>();
        for (String t : OdrlProfile.POLICY_TYPES.values()) {
            out.addAll(m.listSubjectsWithProperty(RDF.type, m.createResource(t)).toList());
        }
        out.addAll(m.listSubjectsWithProperty(ODRL.permission).toList());
        out.addAll(m.listSubjectsWithProperty(ODRL.prohibition).toList());
        return out;
    }

    private static final class Reader {

        private final Model m;
        private final Model consumed = ModelFactory.createDefaultModel();

        Reader(Model m) {
            this.m = m;
        }

        private List<Statement> statements(Resource s, Set<Property> allowed, String what) {
            List<Statement> out = m.listStatements(s, null, (RDFNode) null).toList();
            for (Statement st : out) {
                Property p = st.getPredicate();
                if (UNSUPPORTED.contains(p) && !(p.equals(ODRL.refinement) && what.equals("an asset collection"))) {
                    throw Problem.unprocessable("<" + p.getURI() + "> on " + what + " is not something this"
                            + " storage can enforce, so it will not accept a policy that relies on it");
                }
                if (!allowed.contains(p)) {
                    throw Problem.unprocessable("<" + p.getURI() + "> is not a property of " + what
                            + " in the LWS ODRL access profile; refusing it rather than ignoring it");
                }
            }
            consumed.add(out);
            return out;
        }

        /**
         * The objects of {@code p}, in the order the canonical form numbered them ({@code rule-2} before
         * {@code rule-10}), so a stored policy reads back exactly as it was written. Blank nodes, which
         * only a client's Turtle has, come after, in no particular order: RDF gives them none.
         */
        private static List<RDFNode> objects(List<Statement> sts, Property p) {
            return sts.stream().filter(s -> s.getPredicate().equals(p)).map(Statement::getObject)
                    .sorted(OdrlRdf::compareNodes).toList();
        }

        Odrl.Policy policy(Resource s) {
            if (!s.isURIResource()) {
                throw Problem.badRequest("a policy is named by a URI");
            }
            List<Statement> sts = statements(s, POLICY_PREDICATES, "a policy");
            Set<String> types = new LinkedHashSet<>(iris(objects(sts, RDF.type), "type"));
            if (types.isEmpty()) {
                types.add(ODRL.Set.getURI());
            }
            String profile = single(iris(objects(sts, ODRL.profile), "profile"), "profile");
            String conflict = single(iris(objects(sts, ODRL.conflict), "conflict"), "conflict");

            Set<String> actions = new LinkedHashSet<>(iris(objects(sts, ODRL.action), "action"));
            List<String> assignees = iris(objects(sts, ODRL.assignee), "assignee");
            String assigner = single(iris(objects(sts, ODRL.assigner), "assigner"), "assigner");
            List<Odrl.Target> targets = targets(objects(sts, ODRL.target));

            List<Odrl.Rule> rules = new ArrayList<>();
            for (RDFNode n : objects(sts, ODRL.permission)) {
                rule(n, Odrl.Kind.PERMISSION, actions, assignees, assigner, targets, rules);
            }
            for (RDFNode n : objects(sts, ODRL.prohibition)) {
                rule(n, Odrl.Kind.PROHIBITION, actions, assignees, assigner, targets, rules);
            }
            return new Odrl.Policy(s.getURI(), types, profile, conflict, rules);
        }

        private void rule(RDFNode n, Odrl.Kind kind, Set<String> dActions, List<String> dAssignees,
                String dAssigner, List<Odrl.Target> dTargets, List<Odrl.Rule> out) {
            String what = kind == Odrl.Kind.PERMISSION ? "a permission" : "a prohibition";
            if (!n.isResource()) {
                throw Problem.badRequest(what + " is a node, not a literal");
            }
            List<Statement> sts = statements(n.asResource(), RULE_PREDICATES, what);
            Set<String> actions = new LinkedHashSet<>(iris(objects(sts, ODRL.action), "action"));
            if (actions.isEmpty()) {
                actions = dActions;
            }
            List<String> assignees = iris(objects(sts, ODRL.assignee), "assignee");
            if (assignees.isEmpty()) {
                assignees = dAssignees;
            }
            String assigner = single(iris(objects(sts, ODRL.assigner), "assigner"), "assigner");
            if (assigner == null) {
                assigner = dAssigner;
            }
            List<Odrl.Target> targets = targets(objects(sts, ODRL.target));
            if (targets.isEmpty()) {
                targets = dTargets;
            }
            List<Odrl.Constraint> constraints = new ArrayList<>();
            for (RDFNode c : objects(sts, ODRL.constraint)) {
                constraints.add(constraint(c, "a constraint"));
            }
            if (assignees.isEmpty()) {
                throw Problem.unprocessable("every rule needs an assignee: an agent's URI, or "
                        + ODRL.FOAF_AGENT + " for everyone");
            }
            for (String assignee : assignees) {
                out.add(new Odrl.Rule(kind, actions, assignee, assigner, targets, constraints));
            }
        }

        private List<Odrl.Target> targets(List<RDFNode> nodes) {
            List<Odrl.Target> out = new ArrayList<>();
            for (RDFNode n : nodes) {
                if (!n.isResource()) {
                    throw Problem.badRequest("a target is a resource, not a literal");
                }
                Resource t = n.asResource();
                if (t.isURIResource() && !m.contains(t, RDF.type, ODRL.AssetCollection)) {
                    out.add(new Odrl.Asset(t.getURI()));
                    continue;
                }
                if (!m.contains(t, RDF.type, ODRL.AssetCollection)) {
                    throw Problem.unprocessable("a target that is not a URI is an odrl:AssetCollection");
                }
                List<Statement> sts = statements(t, Set.of(RDF.type, ODRL.source, ODRL.refinement),
                        "an asset collection");
                String source = single(iris(objects(sts, ODRL.source), "source"), "source");
                if (source == null) {
                    throw Problem.unprocessable("an asset collection names its container with odrl:source");
                }
                List<Odrl.Constraint> refinements = new ArrayList<>();
                for (RDFNode r : objects(sts, ODRL.refinement)) {
                    refinements.add(constraint(r, "a refinement"));
                }
                out.add(new Odrl.Collection(source, refinements));
            }
            return out;
        }

        private int depth;

        private Odrl.Constraint constraint(RDFNode n, String what) {
            if (++depth > 32) {
                throw Problem.unprocessable("constraints nested more than 32 deep");
            }
            try {
                return constraintAt(n, what);
            } finally {
                depth--;
            }
        }

        private Odrl.Constraint constraintAt(RDFNode n, String what) {
            if (!n.isResource()) {
                throw Problem.badRequest(what + " is a node, not a literal");
            }
            Resource c = n.asResource();
            for (String op : OdrlProfile.LOGICAL.values()) {
                Property p = m.createProperty(op);
                if (m.contains(c, p)) {
                    List<Statement> sts = statements(c, Set.of(RDF.type, p), "a logical " + what);
                    List<RDFNode> lists = objects(sts, p);
                    if (lists.size() != 1 || !lists.get(0).isResource()) {
                        throw Problem.badRequest("a logical " + what + " has one list of operands");
                    }
                    List<Odrl.Constraint> operands = new ArrayList<>();
                    for (RDFNode x : list(lists.get(0).asResource())) {
                        operands.add(constraint(x, what));
                    }
                    return new Odrl.Logical(op, operands);
                }
            }
            List<Statement> sts = statements(c, Set.of(RDF.type, ODRL.leftOperand, ODRL.operator,
                    ODRL.rightOperand), what);
            String left = single(iris(objects(sts, ODRL.leftOperand), "leftOperand"), "leftOperand");
            String operator = single(iris(objects(sts, ODRL.operator), "operator"), "operator");
            if (left == null || operator == null) {
                throw Problem.badRequest(what + " needs a leftOperand and an operator");
            }
            List<Odrl.Value> values = new ArrayList<>();
            for (RDFNode v : objects(sts, ODRL.rightOperand)) {
                if (v.isURIResource()) {
                    values.add(Odrl.Value.iri(v.asResource().getURI()));
                } else if (v.isLiteral()) {
                    Literal l = v.asLiteral();
                    values.add(Odrl.Value.literal(l.getLexicalForm(),
                            l.getDatatypeURI() == null ? OdrlProfile.XSD_STRING : l.getDatatypeURI()));
                } else {
                    throw Problem.badRequest("a rightOperand is a URI or a literal");
                }
            }
            return new Odrl.Atomic(left, operator, values);
        }

        /** The members of an {@code rdf:List}, consuming its cells. */
        private List<RDFNode> list(Resource head) {
            List<RDFNode> out = new ArrayList<>();
            Set<Resource> seen = new HashSet<>();
            for (Resource cell = head; !cell.equals(RDF.nil); ) {
                if (!seen.add(cell) || out.size() > 1000) {
                    throw Problem.badRequest("a list of constraints does not end");
                }
                List<Statement> sts = statements(cell, Set.of(RDF.first, RDF.rest, RDF.type), "a list");
                List<RDFNode> first = objects(sts, RDF.first);
                List<RDFNode> rest = objects(sts, RDF.rest);
                if (first.size() != 1 || rest.size() != 1 || !rest.get(0).isResource()) {
                    throw Problem.badRequest("a malformed list of constraints");
                }
                out.add(first.get(0));
                cell = rest.get(0).asResource();
            }
            return out;
        }

        private static List<String> iris(List<RDFNode> nodes, String what) {
            List<String> out = new ArrayList<>();
            for (RDFNode n : nodes) {
                if (!n.isURIResource()) {
                    throw Problem.unprocessable("the " + what + " must be a URI");
                }
                out.add(n.asResource().getURI());
            }
            return out;
        }

        private static String single(List<String> values, String what) {
            if (values.size() > 1) {
                throw Problem.unprocessable("a " + what + " has one value, not " + values.size());
            }
            return values.isEmpty() ? null : values.get(0);
        }
    }
}
