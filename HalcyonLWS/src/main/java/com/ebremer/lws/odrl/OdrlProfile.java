package com.ebremer.lws.odrl;

import com.ebremer.lws.authz.Operation;
import com.ebremer.lws.http.Problem;
import com.ebremer.lws.vocab.ACP;
import com.ebremer.lws.vocab.LWS;
import com.ebremer.lws.vocab.ODRL;
import com.ebremer.lws.vocab.Terms;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.jena.datatypes.xsd.XSDDatatype;

/**
 * The terms of the LWS ODRL access profile (lws10-odrl-profile, Profile Terms), the few this storage
 * adds, and what it takes for a policy to be one this storage can enforce.
 *
 * <p><strong>Actions.</strong> The profile's four — {@code read}, {@code modify}, {@code delete}
 * (ODRL Common Vocabulary) and {@code create} ({@code lws:create}) — plus ODRL's {@code grantUse},
 * "to grant the use of the Asset to third parties", which is the right to read and replace a
 * resource's own policy, and ODRL's top-level {@code use}. Every one of them is {@code includedIn use}
 * (ODRL Vocabulary; the profile says so of {@code create}), so a permission of {@code use} is a
 * permission of all of them, and a prohibition of {@code use} prohibits all of them.
 *
 * <p><strong>Left operands.</strong> In a constraint: {@code client}, {@code purpose} and
 * {@code dateTime}, which the profile requires, and {@code format} and {@code type}, which an access
 * grant in the earlier drafts' shape carries as constraints and which are then asked of the resource
 * the action is on. In a refinement: {@code format} and {@code type}, which the profile requires.
 *
 * <p><strong>Parties.</strong> An assignee is an agent's CID URL or one of four party collections:
 * {@code foaf:Agent}, every agent including the unauthenticated (the profile's public assignee); and,
 * as this storage's own, Solid ACP's {@code acp:AuthenticatedAgent}, {@code acp:CreatorAgent} (the
 * agent that created the resource the action is on) and {@code acp:OwnerAgent} (its owner), with the
 * meaning ACP gives them.
 *
 * <p>Anything else is refused when a policy is written ({@link #validate}): a term this storage
 * cannot evaluate would otherwise be silently under-enforced, and access control is the one place
 * that is never acceptable.
 */
public final class OdrlProfile {

    private OdrlProfile() {
    }

    // --- Actions -------------------------------------------------------------

    public static final String USE = ODRL.use.getURI();
    public static final String READ = ODRL.read.getURI();
    public static final String MODIFY = ODRL.modify.getURI();
    public static final String DELETE = ODRL.delete.getURI();
    public static final String GRANT_USE = ODRL.grantUse.getURI();
    public static final String CREATE = LWS.create.getURI();

    /** Action terms, as a policy document writes them. */
    static final Map<String, String> ACTIONS = ordered(
            "read", READ, "modify", MODIFY, "create", CREATE, "delete", DELETE,
            "grantUse", GRANT_USE, "use", USE);

    /** {@code odrl:includedIn}: each action and the action that encompasses it. */
    private static final Map<String, String> INCLUDED_IN = Map.of(
            READ, USE, MODIFY, USE, DELETE, USE, GRANT_USE, USE, CREATE, USE);

    /** The action an operation is, in ODRL. */
    public static String actionOf(Operation op) {
        return switch (op) {
            case READ -> READ;
            case MODIFY -> MODIFY;
            case CREATE -> CREATE;
            case DELETE -> DELETE;
            case CONTROL -> GRANT_USE;
        };
    }

    /**
     * Whether a rule naming {@code ruleAction} speaks to {@code requested}: the same action, or one
     * it encompasses. "A Permission or Prohibition of an encompassing Action is inherited by all
     * Actions with an includedIn relationship" (ODRL Information Model 2.2, 2.6.6).
     */
    public static boolean covers(String ruleAction, String requested) {
        for (String a = requested; a != null; a = INCLUDED_IN.get(a)) {
            if (a.equals(ruleAction)) {
                return true;
            }
        }
        return false;
    }

    // --- Left operands, operators --------------------------------------------

    public static final String CLIENT = LWS.client.getURI();
    public static final String PURPOSE = ODRL.purpose.getURI();
    public static final String DATE_TIME = ODRL.dateTime.getURI();
    public static final String FORMAT = Terms.dctermsFormat.getURI();
    public static final String TYPE = Terms.dctermsType.getURI();

    static final Map<String, String> LEFT_OPERANDS = ordered(
            "client", CLIENT, "purpose", PURPOSE, "dateTime", DATE_TIME,
            "format", FORMAT, "type", TYPE);

    private static final Set<String> CONSTRAINT_OPERANDS = Set.of(CLIENT, PURPOSE, DATE_TIME, FORMAT, TYPE);
    private static final Set<String> REFINEMENT_OPERANDS = Set.of(FORMAT, TYPE);

    /** Left operands asked of the resource an action is on, rather than of the request. */
    static final Set<String> ASSET_OPERANDS = Set.of(FORMAT, TYPE);

    static final Map<String, String> OPERATORS = ordered(
            "eq", ODRL.eq.getURI(), "neq", ODRL.neq.getURI(),
            "lt", ODRL.lt.getURI(), "gt", ODRL.gt.getURI(),
            "lteq", ODRL.lteq.getURI(), "gteq", ODRL.gteq.getURI(),
            "isAnyOf", ODRL.isAnyOf.getURI(), "isAllOf", ODRL.isAllOf.getURI(),
            "isNoneOf", ODRL.isNoneOf.getURI());

    private static final Set<String> ORDERING = Set.of(
            ODRL.eq.getURI(), ODRL.neq.getURI(), ODRL.lt.getURI(), ODRL.gt.getURI(),
            ODRL.lteq.getURI(), ODRL.gteq.getURI());
    private static final Set<String> EQUALITY = Set.of(ODRL.eq.getURI(), ODRL.neq.getURI());
    private static final Set<String> SETWISE = Set.of(
            ODRL.isAnyOf.getURI(), ODRL.isAllOf.getURI(), ODRL.isNoneOf.getURI());

    static final Map<String, String> LOGICAL = ordered(
            "and", ODRL.and.getURI(), "or", ODRL.or.getURI(), "xone", ODRL.xone.getURI());

    // --- Policies and parties ------------------------------------------------

    static final Map<String, String> POLICY_TYPES = ordered(
            "Set", ODRL.Set.getURI(), "Policy", ODRL.Policy.getURI(),
            "Agreement", ODRL.Agreement.getURI(), "Offer", ODRL.Offer.getURI(),
            "Request", ODRL.Request.getURI(), "Privacy", ODRL.Privacy.getURI());

    /** The policy classes whose permissions this storage enforces. */
    private static final Set<String> ENFORCEABLE = Set.of(
            ODRL.Set.getURI(), ODRL.Policy.getURI(), ODRL.Agreement.getURI());

    static final Map<String, String> CONFLICTS = ordered(
            "perm", ODRL.perm.getURI(), "prohibit", ODRL.prohibit.getURI(),
            "invalid", ODRL.invalid.getURI());

    public static final String PUBLIC = ODRL.FOAF_AGENT;
    public static final String AUTHENTICATED = ACP.AuthenticatedAgent.getURI();
    public static final String CREATOR = ACP.CreatorAgent.getURI();
    public static final String OWNER = ACP.OwnerAgent.getURI();

    public static final String XSD = XSDDatatype.XSD + "#";
    public static final String XSD_STRING = XSDDatatype.XSDstring.getURI();
    public static final String XSD_DATE_TIME = XSDDatatype.XSDdateTime.getURI();
    public static final String XSD_DATE = XSDDatatype.XSDdate.getURI();

    /** A term from {@code table}, or an absolute IRI as it stands; {@code null} for anything else. */
    static String expand(Map<String, String> table, String termOrIri) {
        String iri = table.get(termOrIri);
        if (iri != null) {
            return iri;
        }
        return isAbsoluteIri(termOrIri) ? termOrIri : null;
    }

    /** The term {@code table} writes for {@code iri}, or the IRI itself. */
    static String compact(Map<String, String> table, String iri) {
        for (Map.Entry<String, String> e : table.entrySet()) {
            if (e.getValue().equals(iri)) {
                return e.getKey();
            }
        }
        return iri;
    }

    static boolean isAbsoluteIri(String s) {
        if (s == null) {
            return false;
        }
        try {
            java.net.URI u = new java.net.URI(s);
            return u.isAbsolute() && u.getRawSchemeSpecificPart() != null
                    && !u.getRawSchemeSpecificPart().isEmpty();
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    // --- Validation ------------------------------------------------------------

    /**
     * Refuse a policy this storage could not enforce exactly as written: one of a class that grants
     * nothing, of another profile, or with an action, party, operand or operator outside the profile.
     *
     * @throws Problem 422 naming what cannot be enforced
     */
    public static void validate(Odrl.Policy p) {
        if (p.types().stream().noneMatch(ENFORCEABLE::contains)) {
            throw Problem.unprocessable("a policy this storage enforces is a Set, a Policy or an"
                    + " Agreement; " + (p.types().contains(ODRL.Request.getURI())
                            ? "a Request asks for access and grants none"
                            : p.types().contains(ODRL.Offer.getURI())
                                    ? "an Offer proposes access and grants none"
                                    : "this one is " + p.types()));
        }
        if (p.profile() != null && !ODRL.LWS_PROFILE.equals(p.profile())) {
            throw Problem.unprocessable("this storage enforces policies of the LWS ODRL access profile ("
                    + ODRL.LWS_PROFILE + "), not of " + p.profile());
        }
        if (p.conflict() != null && !CONFLICTS.containsValue(p.conflict())) {
            throw Problem.unprocessable("\"" + p.conflict() + "\" is not a conflict strategy;"
                    + " use perm, prohibit or invalid");
        }
        for (Odrl.Rule r : p.rules()) {
            validate(r);
        }
    }

    private static void validate(Odrl.Rule r) {
        if (r.actions().isEmpty()) {
            throw Problem.unprocessable("every rule needs an action");
        }
        for (String a : r.actions()) {
            if (!ACTIONS.containsValue(a)) {
                throw Problem.unprocessable("\"" + a + "\" is not an action this storage recognizes;"
                        + " it recognizes read, modify, create, delete, grantUse and use");
            }
        }
        if (r.assignee() == null || !isAbsoluteIri(r.assignee())) {
            throw Problem.unprocessable("every rule needs an assignee: an agent's URI, or "
                    + PUBLIC + " for everyone");
        }
        if (r.assigner() != null && !isAbsoluteIri(r.assigner())) {
            throw Problem.unprocessable("an assigner must be a URI");
        }
        if (r.targets().isEmpty()) {
            throw Problem.unprocessable("every rule needs a target");
        }
        for (Odrl.Target t : r.targets()) {
            switch (t) {
                case Odrl.Asset a -> {
                    if (!isAbsoluteIri(a.uri())) {
                        throw Problem.unprocessable("a target must be a URI");
                    }
                }
                case Odrl.Collection c -> {
                    if (!isAbsoluteIri(c.source())) {
                        throw Problem.unprocessable("an asset collection's source must be a URI");
                    }
                    for (Odrl.Constraint k : c.refinements()) {
                        validate(k, REFINEMENT_OPERANDS, "refinement");
                    }
                }
            }
        }
        for (Odrl.Constraint k : r.constraints()) {
            validate(k, CONSTRAINT_OPERANDS, "constraint");
        }
    }

    private static void validate(Odrl.Constraint k, Set<String> operands, String what) {
        switch (k) {
            case Odrl.Logical l -> {
                if (!LOGICAL.containsValue(l.operand())) {
                    throw Problem.unprocessable("a logical " + what + " is and, or or xone");
                }
                if (l.constraints().isEmpty()) {
                    throw Problem.unprocessable("a logical " + what + " needs at least one operand");
                }
                for (Odrl.Constraint c : l.constraints()) {
                    validate(c, operands, what);
                }
            }
            case Odrl.Atomic a -> validate(a, operands, what);
        }
    }

    private static void validate(Odrl.Atomic a, Set<String> operands, String what) {
        String left = compact(LEFT_OPERANDS, a.leftOperand());
        if (!operands.contains(a.leftOperand())) {
            throw Problem.unprocessable("\"" + left + "\" is not a leftOperand this storage evaluates in a "
                    + what + "; it evaluates " + String.join(", ",
                            operands.stream().map(o -> compact(LEFT_OPERANDS, o)).sorted().toList()));
        }
        String op = a.operator();
        boolean ordering = DATE_TIME.equals(a.leftOperand());
        if (ordering ? !ORDERING.contains(op) : !(EQUALITY.contains(op) || SETWISE.contains(op))) {
            throw Problem.unprocessable("a " + left + " " + what + " supports "
                    + (ordering ? "eq, neq, lt, gt, lteq and gteq" : "eq, neq, isAnyOf, isAllOf and isNoneOf")
                    + ", not \"" + compact(OPERATORS, op) + "\"");
        }
        int n = a.values().size();
        if (SETWISE.contains(op) ? n == 0 : n != 1) {
            throw Problem.unprocessable("a " + left + " " + compact(OPERATORS, op) + " " + what
                    + " takes " + (SETWISE.contains(op) ? "one or more values" : "exactly one value")
                    + ", not " + n);
        }
        for (Odrl.Value v : a.values()) {
            if (DATE_TIME.equals(a.leftOperand()) && instant(v) == null) {
                throw Problem.unprocessable("a dateTime " + what + "'s rightOperand is an xsd:dateTime"
                        + " or xsd:date value object; \"" + v.text() + "\" is not one");
            }
            if (TYPE.equals(a.leftOperand()) && !isAbsoluteIri(v.text())) {
                throw Problem.unprocessable("a type " + what + "'s values are type URLs");
            }
            if (PURPOSE.equals(a.leftOperand()) && !isAbsoluteIri(v.text())) {
                throw Problem.unprocessable("a purpose " + what + "'s values are URIs");
            }
            if (FORMAT.equals(a.leftOperand()) && v.isIri()) {
                throw Problem.unprocessable("a format " + what + "'s values are media type strings");
            }
        }
    }

    /**
     * The instant a {@code dateTime} right operand names: an {@code xsd:dateTime} (a time zone is
     * strongly recommended; without one, UTC), or an {@code xsd:date}, taken as its first instant in
     * UTC. {@code null} if it is neither.
     */
    static Instant instant(Odrl.Value v) {
        if (v.isIri() || v.lexical() == null) {
            return null;
        }
        String s = v.lexical().trim();
        boolean date = XSD_DATE.equals(v.datatype());
        if (!date) {
            try {
                return OffsetDateTime.parse(s).toInstant();
            } catch (RuntimeException offset) {
                try {
                    return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
                } catch (RuntimeException local) {
                    if (XSD_DATE_TIME.equals(v.datatype())) {
                        return null;
                    }
                }
            }
        }
        try {
            if (s.endsWith("Z")) {
                s = s.substring(0, s.length() - 1);
            }
            return LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, String> ordered(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(m);
    }

    /** Every value of a list of right-operand values, as text. */
    static List<String> texts(List<Odrl.Value> values) {
        return values.stream().map(Odrl.Value::text).toList();
    }
}
