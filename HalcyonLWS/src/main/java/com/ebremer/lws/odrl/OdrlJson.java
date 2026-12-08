package com.ebremer.lws.odrl;

import com.ebremer.lws.http.Problem;
import com.ebremer.lws.vocab.LWS;
import com.ebremer.lws.vocab.ODRL;
import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An ODRL policy in the JSON of the LWS ODRL access profile (lws10-odrl-profile), read and written.
 *
 * <p>The profile's JSON-LD context ({@code https://www.w3.org/ns/lws/odrl/v1}) is not yet published,
 * and "production systems are advised not to fetch remote JSON-LD context documents at runtime" in
 * any case, so the terms it maps are mapped here, to the IRIs the profile's term table gives them:
 *
 * <pre>
 * {
 *   "@context": ["https://www.w3.org/ns/lws/v1", "https://www.w3.org/ns/lws/odrl/v1"],
 *   "type": ["Set"],
 *   "id": "https://storage.example/projects/.acr",
 *   "profile": "https://www.w3.org/TR/lws10-odrl-profile/",
 *   "permission": [{
 *     "action": ["read", "create"],
 *     "assignee": "https://id.example/agent",
 *     "target": { "type": "AssetCollection", "source": "https://storage.example/projects/",
 *                 "refinement": [{ "leftOperand": "format", "operator": "isAnyOf",
 *                                  "rightOperand": ["image/jpeg", "image/png"] }] },
 *     "constraint": [{ "leftOperand": "dateTime", "operator": "lteq",
 *                      "rightOperand": { "@value": "2027-06-01T00:00:00Z", "type": "xsd:dateTime" } }]
 *   }],
 *   "prohibition": [ ... ]
 * }
 * </pre>
 *
 * <p>Right operands as the profile encodes them: a JSON string is an {@code xsd:string}, a node object
 * {@code {"id": ...}} is a URI, and anything else is a value object with {@code @value} and
 * {@code type}. Every action, operand and operator may also be written as its full IRI.
 *
 * <p><strong>A key this reader does not know is refused, never skipped.</strong> A misspelt
 * {@code "prohibitions"} that was quietly ignored would leave a policy that reads as a restriction and
 * enforces none.
 */
public final class OdrlJson {

    private static final Set<String> POLICY_KEYS = Set.of("@context", "id", "@id", "uid", "type", "@type",
            "profile", "conflict", "permission", "prohibition", "action", "assignee", "assigner", "target");
    private static final Set<String> RULE_KEYS = Set.of("id", "@id", "uid", "type", "@type",
            "action", "assignee", "assigner", "target", "constraint");
    private static final Set<String> UNSUPPORTED = Set.of("obligation", "duty", "remedy", "consequence",
            "failure", "inheritFrom", "inheritAllowed", "andSequence", "rightOperandReference", "dataType",
            "unit", "status", "partOf");

    private OdrlJson() {
    }

    // --- Reading -----------------------------------------------------------

    /**
     * The policy a document describes, expanded to atomic rules and validated against the profile.
     *
     * @param defaultUid the policy's identifier when the document names none
     * @throws Problem 400 for a document that is not a policy, 422 for one this storage cannot enforce
     */
    public static Odrl.Policy read(JsonObject doc, String defaultUid) {
        checkKeys(doc, POLICY_KEYS, "a policy");
        String uid = firstString(doc, "id", "@id", "uid");
        if (uid == null) {
            uid = defaultUid;
        } else if (!OdrlProfile.isAbsoluteIri(uid)) {
            throw Problem.badRequest("a policy's id is a URI");
        }

        Set<String> types = new LinkedHashSet<>();
        for (String t : strings(firstPresent(doc, "type", "@type"), "type")) {
            String iri = OdrlProfile.expand(OdrlProfile.POLICY_TYPES, t);
            types.add(iri != null ? iri : LWS.NS + t);
        }
        if (types.isEmpty()) {
            types.add(ODRL.Set.getURI());   // "Set is now default for Policy" (ODRL 2.2)
        }

        String profile = optionalString(doc, "profile");
        String conflict = null;
        if (doc.containsKey("conflict")) {
            String c = string(doc.get("conflict"), "conflict");
            conflict = OdrlProfile.expand(OdrlProfile.CONFLICTS, c);
            if (conflict == null) {
                throw Problem.unprocessable("\"" + c + "\" is not a conflict strategy; use perm, prohibit or invalid");
            }
        }

        // Policy-level action, assignee, assigner and target apply to every rule that does not name
        // its own (ODRL Information Model 2.2, Policy Rule Composition).
        Defaults defaults = new Defaults(
                doc.containsKey("action") ? actions(doc.get("action")) : null,
                doc.containsKey("assignee") ? parties(doc.get("assignee"), "assignee") : null,
                doc.containsKey("assigner") ? party(doc.get("assigner"), "assigner") : null,
                doc.containsKey("target") ? targets(doc.get("target")) : null);

        List<Odrl.Rule> rules = new ArrayList<>();
        rules(doc.get("permission"), Odrl.Kind.PERMISSION, defaults, rules);
        rules(doc.get("prohibition"), Odrl.Kind.PROHIBITION, defaults, rules);

        Odrl.Policy policy = new Odrl.Policy(uid, types, profile, conflict, rules);
        OdrlProfile.validate(policy);
        return policy;
    }

    private record Defaults(Set<String> actions, List<String> assignees, String assigner,
            List<Odrl.Target> targets) {
    }

    private static void rules(JsonValue v, Odrl.Kind kind, Defaults defaults, List<Odrl.Rule> out) {
        if (v == null || v.getValueType() == JsonValue.ValueType.NULL) {
            return;
        }
        String what = kind == Odrl.Kind.PERMISSION ? "permission" : "prohibition";
        for (JsonValue r : each(v)) {
            if (r.getValueType() != JsonValue.ValueType.OBJECT) {
                throw Problem.badRequest("each " + what + " is an object");
            }
            JsonObject o = r.asJsonObject();
            checkKeys(o, RULE_KEYS, "a " + what);
            String type = firstString(o, "type", "@type");
            if (type != null && !type.equals(kind == Odrl.Kind.PERMISSION ? "Permission" : "Prohibition")
                    && !type.equals(kind == Odrl.Kind.PERMISSION ? ODRL.Permission.getURI() : ODRL.Prohibition.getURI())) {
                throw Problem.badRequest("a " + what + " cannot be typed " + type);
            }
            Set<String> actions = o.containsKey("action") ? actions(o.get("action")) : defaults.actions();
            List<String> assignees = o.containsKey("assignee") ? parties(o.get("assignee"), "assignee")
                    : defaults.assignees();
            String assigner = o.containsKey("assigner") ? party(o.get("assigner"), "assigner") : defaults.assigner();
            List<Odrl.Target> targets = o.containsKey("target") ? targets(o.get("target")) : defaults.targets();
            List<Odrl.Constraint> constraints = o.containsKey("constraint")
                    ? constraints(o.get("constraint"), "constraint") : List.of();
            if (actions == null || actions.isEmpty()) {
                throw Problem.unprocessable("every " + what + " needs an action");
            }
            if (assignees == null || assignees.isEmpty()) {
                throw Problem.unprocessable("every " + what + " needs an assignee: an agent's URI, or "
                        + ODRL.FOAF_AGENT + " for everyone");
            }
            if (targets == null || targets.isEmpty()) {
                throw Problem.unprocessable("every " + what + " needs a target");
            }
            // One rule per assignee: "an atomic Rule has one assignee".
            for (String assignee : assignees) {
                out.add(new Odrl.Rule(kind, actions, assignee, assigner, targets, constraints));
            }
        }
    }

    private static Set<String> actions(JsonValue v) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonValue a : each(v)) {
            if (a.getValueType() == JsonValue.ValueType.OBJECT) {
                throw Problem.unprocessable("an action with a refinement is not one this storage enforces;"
                        + " name the action");
            }
            String term = string(a, "action");
            String iri = OdrlProfile.expand(OdrlProfile.ACTIONS, term);
            if (iri == null) {
                throw Problem.unprocessable("\"" + term + "\" is not an action this storage recognizes;"
                        + " it recognizes read, modify, create, delete, grantUse and use");
            }
            out.add(iri);
        }
        return out;
    }

    private static List<String> parties(JsonValue v, String what) {
        List<String> out = new ArrayList<>();
        for (JsonValue p : each(v)) {
            out.add(party(p, what));
        }
        return out;
    }

    /** A party: a URI string, or a node object naming one. A refined party collection is refused. */
    private static String party(JsonValue v, String what) {
        String uri;
        if (v.getValueType() == JsonValue.ValueType.OBJECT) {
            JsonObject o = v.asJsonObject();
            for (String k : o.keySet()) {
                if (!k.equals("id") && !k.equals("@id") && !k.equals("uid")) {
                    throw Problem.unprocessable("an " + what + " is named by its URI; a party with \""
                            + k + "\" is not one this storage can match");
                }
            }
            uri = firstString(o, "id", "@id", "uid");
        } else {
            uri = string(v, what);
        }
        if (!OdrlProfile.isAbsoluteIri(uri)) {
            throw Problem.unprocessable("an " + what + " must be a URI");
        }
        return uri;
    }

    private static List<Odrl.Target> targets(JsonValue v) {
        List<Odrl.Target> out = new ArrayList<>();
        for (JsonValue t : each(v)) {
            out.add(target(t));
        }
        return out;
    }

    private static Odrl.Target target(JsonValue v) {
        if (v.getValueType() == JsonValue.ValueType.STRING) {
            String uri = ((JsonString) v).getString();
            if (!OdrlProfile.isAbsoluteIri(uri)) {
                throw Problem.unprocessable("a target must be a URI");
            }
            return new Odrl.Asset(uri);
        }
        if (v.getValueType() != JsonValue.ValueType.OBJECT) {
            throw Problem.badRequest("a target is a URI or an asset collection object");
        }
        JsonObject o = v.asJsonObject();
        String type = firstString(o, "type", "@type");
        if (type == null) {
            checkKeys(o, Set.of("id", "@id", "uid"), "a target");
            String uri = firstString(o, "id", "@id", "uid");
            if (!OdrlProfile.isAbsoluteIri(uri)) {
                throw Problem.unprocessable("a target must be a URI");
            }
            return new Odrl.Asset(uri);
        }
        if (!type.equals("AssetCollection") && !type.equals(ODRL.AssetCollection.getURI())) {
            throw Problem.unprocessable("a target object is an AssetCollection, not " + type);
        }
        checkKeys(o, Set.of("type", "@type", "source", "refinement", "id", "@id", "uid"), "an asset collection");
        String source = o.containsKey("source") ? party(o.get("source"), "asset collection's source") : null;
        if (source == null) {
            throw Problem.unprocessable("an asset collection names its container with \"source\"");
        }
        List<Odrl.Constraint> refinements = o.containsKey("refinement")
                ? constraints(o.get("refinement"), "refinement") : List.of();
        return new Odrl.Collection(source, refinements);
    }

    private static List<Odrl.Constraint> constraints(JsonValue v, String what) {
        List<Odrl.Constraint> out = new ArrayList<>();
        for (JsonValue c : each(v)) {
            out.add(constraint(c, what));
        }
        return out;
    }

    private static Odrl.Constraint constraint(JsonValue v, String what) {
        if (v.getValueType() != JsonValue.ValueType.OBJECT) {
            throw Problem.badRequest("each " + what + " is an object");
        }
        JsonObject o = v.asJsonObject();
        for (Map.Entry<String, String> l : OdrlProfile.LOGICAL.entrySet()) {
            if (o.containsKey(l.getKey())) {
                checkKeys(o, Set.of(l.getKey(), "id", "@id", "uid", "type", "@type"), "a logical " + what);
                JsonValue operands = o.get(l.getKey());
                if (operands.getValueType() == JsonValue.ValueType.OBJECT
                        && operands.asJsonObject().containsKey("@list")) {
                    operands = operands.asJsonObject().get("@list");
                }
                return new Odrl.Logical(l.getValue(), constraints(operands, what));
            }
        }
        checkKeys(o, Set.of("leftOperand", "operator", "rightOperand", "id", "@id", "uid", "type", "@type"),
                "a " + what);
        String left = string(o.get("leftOperand"), "leftOperand");
        String leftIri = OdrlProfile.expand(OdrlProfile.LEFT_OPERANDS, left);
        if (leftIri == null) {
            throw Problem.unprocessable("\"" + left + "\" is not a leftOperand this storage evaluates");
        }
        String op = string(o.get("operator"), "operator");
        String opIri = OdrlProfile.expand(OdrlProfile.OPERATORS, op);
        if (opIri == null) {
            throw Problem.unprocessable("\"" + op + "\" is not an operator");
        }
        JsonValue right = o.get("rightOperand");
        if (right == null) {
            throw Problem.badRequest("a " + left + " " + what + " needs a rightOperand");
        }
        List<Odrl.Value> values = new ArrayList<>();
        for (JsonValue r : each(right)) {
            values.add(value(r));
        }
        return new Odrl.Atomic(leftIri, opIri, values);
    }

    /** A right-operand value, encoded as the profile encodes one. */
    private static Odrl.Value value(JsonValue v) {
        switch (v.getValueType()) {
            case STRING -> {
                return Odrl.Value.literal(((JsonString) v).getString(), OdrlProfile.XSD_STRING);
            }
            case NUMBER -> {
                JsonNumber n = (JsonNumber) v;
                return Odrl.Value.literal(n.toString(), n.isIntegral()
                        ? OdrlProfile.XSD + "integer" : OdrlProfile.XSD + "decimal");
            }
            case TRUE, FALSE -> {
                return Odrl.Value.literal(v.toString(), OdrlProfile.XSD + "boolean");
            }
            case OBJECT -> {
                JsonObject o = v.asJsonObject();
                String id = firstString(o, "id", "@id");
                if (id != null) {
                    checkKeys(o, Set.of("id", "@id"), "a node object");
                    if (!OdrlProfile.isAbsoluteIri(id)) {
                        throw Problem.badRequest("a node object's id is a URI");
                    }
                    return Odrl.Value.iri(id);
                }
                if (o.containsKey("@value")) {
                    checkKeys(o, Set.of("@value", "type", "@type"), "a value object");
                    JsonValue lex = o.get("@value");
                    String lexical = lex.getValueType() == JsonValue.ValueType.STRING
                            ? ((JsonString) lex).getString() : lex.toString();
                    String type = firstString(o, "type", "@type");
                    return Odrl.Value.literal(lexical, type == null ? OdrlProfile.XSD_STRING : datatype(type));
                }
                throw Problem.badRequest("a rightOperand object is a node object (id) or a value object (@value)");
            }
            default -> throw Problem.badRequest("a rightOperand value is a string, a node object or a value object");
        }
    }

    /** A datatype, written {@code xsd:dateTime} or in full. */
    private static String datatype(String t) {
        if (t.startsWith("xsd:")) {
            return OdrlProfile.XSD + t.substring(4);
        }
        if (!OdrlProfile.isAbsoluteIri(t)) {
            throw Problem.badRequest("\"" + t + "\" is not a datatype");
        }
        return t;
    }

    // --- Writing -----------------------------------------------------------

    /** The policy as the profile's JSON, terms compacted, with the two contexts it requires. */
    public static JsonObject write(Odrl.Policy p) {
        JsonObjectBuilder b = Json.createObjectBuilder()
                .add("@context", Json.createArrayBuilder().add(LWS.CONTEXT).add(ODRL.LWS_ODRL_CONTEXT))
                .add("id", p.uid());
        JsonArrayBuilder types = Json.createArrayBuilder();
        p.types().stream().map(t -> OdrlProfile.compact(OdrlProfile.POLICY_TYPES, t)).sorted().forEach(types::add);
        b.add("type", types);
        b.add("profile", p.profile() == null ? ODRL.LWS_PROFILE : p.profile());
        if (p.conflict() != null) {
            b.add("conflict", OdrlProfile.compact(OdrlProfile.CONFLICTS, p.conflict()));
        }
        JsonArrayBuilder perms = Json.createArrayBuilder();
        JsonArrayBuilder prohibs = Json.createArrayBuilder();
        boolean anyProhibition = false;
        for (Odrl.Rule r : p.rules()) {
            if (r.kind() == Odrl.Kind.PERMISSION) {
                perms.add(rule(r));
            } else {
                prohibs.add(rule(r));
                anyProhibition = true;
            }
        }
        b.add("permission", perms);
        if (anyProhibition) {
            b.add("prohibition", prohibs);
        }
        return b.build();
    }

    private static JsonObject rule(Odrl.Rule r) {
        JsonArrayBuilder actions = Json.createArrayBuilder();
        for (String a : OdrlProfile.ACTIONS.values()) {   // in the table's order
            if (r.actions().contains(a)) {
                actions.add(OdrlProfile.compact(OdrlProfile.ACTIONS, a));
            }
        }
        JsonObjectBuilder b = Json.createObjectBuilder()
                .add("action", actions)
                .add("assignee", r.assignee());
        if (r.assigner() != null) {
            b.add("assigner", r.assigner());
        }
        if (r.targets().size() == 1) {
            b.add("target", target(r.targets().get(0)));
        } else {
            JsonArrayBuilder ts = Json.createArrayBuilder();
            r.targets().forEach(t -> ts.add(target(t)));
            b.add("target", ts);
        }
        if (!r.constraints().isEmpty()) {
            b.add("constraint", constraints(r.constraints()));
        }
        return b.build();
    }

    private static JsonValue target(Odrl.Target t) {
        return switch (t) {
            case Odrl.Asset a -> Json.createValue(a.uri());
            case Odrl.Collection c -> {
                JsonObjectBuilder b = Json.createObjectBuilder()
                        .add("type", "AssetCollection")
                        .add("source", c.source());
                if (!c.refinements().isEmpty()) {
                    b.add("refinement", constraints(c.refinements()));
                }
                yield b.build();
            }
        };
    }

    private static JsonArrayBuilder constraints(List<Odrl.Constraint> cs) {
        JsonArrayBuilder out = Json.createArrayBuilder();
        for (Odrl.Constraint c : cs) {
            out.add(constraint(c));
        }
        return out;
    }

    private static JsonObject constraint(Odrl.Constraint c) {
        return switch (c) {
            case Odrl.Logical l -> Json.createObjectBuilder()
                    .add(OdrlProfile.compact(OdrlProfile.LOGICAL, l.operand()), constraints(l.constraints()))
                    .build();
            case Odrl.Atomic a -> {
                JsonObjectBuilder b = Json.createObjectBuilder()
                        .add("leftOperand", OdrlProfile.compact(OdrlProfile.LEFT_OPERANDS, a.leftOperand()))
                        .add("operator", OdrlProfile.compact(OdrlProfile.OPERATORS, a.operator()));
                boolean set = a.operator().equals(ODRL.isAnyOf.getURI()) || a.operator().equals(ODRL.isAllOf.getURI())
                        || a.operator().equals(ODRL.isNoneOf.getURI());
                if (set) {
                    JsonArrayBuilder vs = Json.createArrayBuilder();
                    a.values().forEach(v -> vs.add(value(v)));
                    b.add("rightOperand", vs);
                } else {
                    b.add("rightOperand", value(a.values().get(0)));
                }
                yield b.build();
            }
        };
    }

    private static JsonValue value(Odrl.Value v) {
        if (v.isIri()) {
            return Json.createObjectBuilder().add("id", v.iri()).build();
        }
        if (v.datatype() == null || OdrlProfile.XSD_STRING.equals(v.datatype())) {
            return Json.createValue(v.lexical());
        }
        String type = v.datatype().startsWith(OdrlProfile.XSD)
                ? "xsd:" + v.datatype().substring(OdrlProfile.XSD.length()) : v.datatype();
        return Json.createObjectBuilder().add("@value", v.lexical()).add("type", type).build();
    }

    // --- JSON helpers --------------------------------------------------------

    private static void checkKeys(JsonObject o, Set<String> allowed, String what) {
        for (String k : o.keySet()) {
            if (allowed.contains(k)) {
                continue;
            }
            if (UNSUPPORTED.contains(k)) {
                throw Problem.unprocessable("\"" + k + "\" in " + what + " is not something this storage can"
                        + " enforce, so it will not accept a policy that relies on it");
            }
            throw Problem.unprocessable("\"" + k + "\" is not a term of " + what + " in the LWS ODRL access"
                    + " profile; refusing it rather than ignoring it");
        }
    }

    private static List<JsonValue> each(JsonValue v) {
        return v.getValueType() == JsonValue.ValueType.ARRAY ? v.asJsonArray() : List.of(v);
    }

    private static JsonValue firstPresent(JsonObject o, String... keys) {
        for (String k : keys) {
            if (o.containsKey(k)) {
                return o.get(k);
            }
        }
        return null;
    }

    private static String firstString(JsonObject o, String... keys) {
        JsonValue v = firstPresent(o, keys);
        return v == null ? null : string(v, keys[0]);
    }

    private static String optionalString(JsonObject o, String key) {
        return o.containsKey(key) ? string(o.get(key), key) : null;
    }

    private static String string(JsonValue v, String what) {
        if (v instanceof JsonString s) {
            return s.getString();
        }
        throw Problem.badRequest("\"" + what + "\" is a string");
    }

    private static List<String> strings(JsonValue v, String what) {
        if (v == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonValue x : each(v)) {
            out.add(string(x, what));
        }
        return out;
    }
}
