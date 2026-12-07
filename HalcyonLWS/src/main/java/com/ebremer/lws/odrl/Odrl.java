package com.ebremer.lws.odrl;

import com.ebremer.lws.vocab.ODRL;
import java.util.List;
import java.util.Set;

/**
 * An ODRL policy, as this storage understands one: the subset of the ODRL Information Model 2.2 the
 * LWS ODRL access profile uses (lws10-odrl-profile), and the little more an access control needs —
 * prohibitions, the conflict strategy, logical constraints.
 *
 * <p>A policy is always held in its atomic form: every rule carries its own action, assignee and
 * target, as the ODRL Information Model's "Policy Rule Composition" expands a compact policy. The
 * readers ({@link OdrlJson}, {@link OdrlRdf}) do that expansion, so neither the engine nor the store
 * ever sees a policy-level target or assignee.
 */
public final class Odrl {

    private Odrl() {
    }

    /**
     * A policy.
     *
     * @param uid      the policy's identifier, which is also its node in the policy graph
     * @param types    its classes: {@code odrl:Set}, {@code odrl:Agreement}, ...
     * @param profile  the profile it conforms to; this storage speaks only {@link ODRL#LWS_PROFILE}
     * @param conflict its conflict strategy ({@code odrl:perm}, {@code odrl:prohibit} or
     *                 {@code odrl:invalid}), or {@code null} for ODRL's default, {@code invalid}
     * @param rules    its permissions and prohibitions, in document order
     */
    public record Policy(String uid, Set<String> types, String profile, String conflict, List<Rule> rules) {

        public Policy {
            types = Set.copyOf(types);
            rules = List.copyOf(rules);
        }

        /** The conflict strategy in force: ODRL's default is {@code invalid}. */
        public String conflictStrategy() {
            return conflict == null ? ODRL.invalid.getURI() : conflict;
        }
    }

    /** Whether a rule permits or prohibits. */
    public enum Kind {
        PERMISSION, PROHIBITION
    }

    /**
     * A rule, atomic in every respect but its actions and targets: "When more than one target is
     * present, the permission applies to each target", and likewise each action.
     *
     * @param actions     action IRIs; never empty
     * @param assignee    the party IRI: an agent's CID URL or a party collection; never null
     * @param assigner    the granting party IRI, or {@code null}
     * @param targets     what the rule governs; never empty
     * @param constraints all of which must be satisfied
     */
    public record Rule(Kind kind, Set<String> actions, String assignee, String assigner,
            List<Target> targets, List<Constraint> constraints) {

        public Rule {
            actions = Set.copyOf(actions);
            targets = List.copyOf(targets);
            constraints = List.copyOf(constraints);
        }
    }

    /** What a rule governs. */
    public sealed interface Target permits Asset, Collection {
    }

    /** A single Storage Resource: "The permission applies only to that resource." */
    public record Asset(String uri) implements Target {
    }

    /**
     * The asset collection of a container: "the container itself and all Storage Resources
     * contained, directly or indirectly, within that container", narrowed to the members that
     * satisfy every refinement.
     */
    public record Collection(String source, List<Constraint> refinements) implements Target {

        public Collection {
            refinements = List.copyOf(refinements);
        }
    }

    /** A constraint or refinement. */
    public sealed interface Constraint permits Atomic, Logical {
    }

    /**
     * {@code leftOperand operator rightOperand}.
     *
     * @param values the right operand: one value, or several for the set operators
     */
    public record Atomic(String leftOperand, String operator, List<Value> values) implements Constraint {

        public Atomic {
            values = List.copyOf(values);
        }
    }

    /**
     * A logical constraint: {@code odrl:and}, {@code odrl:or} or {@code odrl:xone} over its operands.
     */
    public record Logical(String operand, List<Constraint> constraints) implements Constraint {

        public Logical {
            constraints = List.copyOf(constraints);
        }
    }

    /**
     * A right-operand value: an IRI (a node object, {@code {"id": ...}}) or a literal (a JSON string
     * is an {@code xsd:string}; a value object carries its datatype).
     *
     * @param iri      the IRI, or {@code null} for a literal
     * @param lexical  the literal's lexical form, or {@code null} for an IRI
     * @param datatype the literal's datatype IRI, or {@code null} for an IRI
     */
    public record Value(String iri, String lexical, String datatype) {

        public static Value iri(String iri) {
            return new Value(iri, null, null);
        }

        public static Value literal(String lexical, String datatype) {
            return new Value(null, lexical, datatype);
        }

        public boolean isIri() {
            return iri != null;
        }

        /** The value as a string to compare: the IRI, or the literal's lexical form. */
        public String text() {
            return iri != null ? iri : lexical;
        }
    }
}
