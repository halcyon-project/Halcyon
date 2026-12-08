package com.ebremer.lws.vocab;

import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;

/**
 * The ODRL 2.2 terms the ODRL access control speaks (ODRL Information Model 2.2, ODRL Vocabulary &
 * Expression 2.2), and the LWS ODRL access profile's own identifiers (lws10-odrl-profile).
 */
public final class ODRL {

    public static final String NS = "http://www.w3.org/ns/odrl/2/";

    /**
     * The LWS ODRL access profile: "An ODRL policy that conforms to the profile defined in this
     * document MUST use https://www.w3.org/TR/lws10-odrl-profile/ as the value of the profile
     * property."
     */
    public static final String LWS_PROFILE = "https://www.w3.org/TR/lws10-odrl-profile/";

    /**
     * The profile's JSON-LD context. A policy document "MUST include an {@code @context} property
     * whose value includes both https://www.w3.org/ns/lws/v1 and https://www.w3.org/ns/lws/odrl/v1".
     * It is not fetched: the terms it maps are read by {@code OdrlJson} directly.
     */
    public static final String LWS_ODRL_CONTEXT = "https://www.w3.org/ns/lws/odrl/v1";

    /**
     * The party collection of every agent, authenticated or not: "When used as the value of
     * assignee, this URI denotes the ODRL PartyCollection of all agents, including agents that are
     * not authenticated."
     */
    public static final String FOAF_AGENT = "http://xmlns.com/foaf/0.1/Agent";

    private ODRL() {
    }

    private static Resource res(String local) {
        return ResourceFactory.createResource(NS + local);
    }

    private static Property prop(String local) {
        return ResourceFactory.createProperty(NS + local);
    }

    // --- Policies ------------------------------------------------------------

    public static final Resource Policy = res("Policy");
    public static final Resource Set = res("Set");
    public static final Resource Offer = res("Offer");
    public static final Resource Agreement = res("Agreement");
    public static final Resource Request = res("Request");
    public static final Resource Privacy = res("Privacy");

    public static final Property uid = prop("uid");
    public static final Property profile = prop("profile");
    public static final Property conflict = prop("conflict");
    public static final Property inheritFrom = prop("inheritFrom");

    /** Conflict strategies. Without one, ODRL's default is {@link #invalid}. */
    public static final Resource perm = res("perm");
    public static final Resource prohibit = res("prohibit");
    public static final Resource invalid = res("invalid");

    // --- Rules ---------------------------------------------------------------

    public static final Resource Permission = res("Permission");
    public static final Resource Prohibition = res("Prohibition");
    public static final Resource Duty = res("Duty");

    public static final Property permission = prop("permission");
    public static final Property prohibition = prop("prohibition");
    public static final Property obligation = prop("obligation");
    public static final Property duty = prop("duty");
    public static final Property remedy = prop("remedy");
    public static final Property consequence = prop("consequence");

    public static final Property action = prop("action");
    public static final Property assignee = prop("assignee");
    public static final Property assigner = prop("assigner");
    public static final Property target = prop("target");
    public static final Property constraint = prop("constraint");
    public static final Property refinement = prop("refinement");

    // --- Assets and parties --------------------------------------------------

    public static final Resource AssetCollection = res("AssetCollection");
    public static final Resource PartyCollection = res("PartyCollection");
    public static final Property source = prop("source");
    public static final Property partOf = prop("partOf");

    // --- Actions -------------------------------------------------------------

    public static final Resource use = res("use");
    public static final Resource transfer = res("transfer");
    public static final Resource read = res("read");
    public static final Resource modify = res("modify");
    public static final Resource delete = res("delete");
    /** "To grant the use of the Asset to third parties": writing a resource's policy. */
    public static final Resource grantUse = res("grantUse");

    public static final Property includedIn = prop("includedIn");

    // --- Constraints ---------------------------------------------------------

    public static final Resource Constraint = res("Constraint");
    public static final Resource LogicalConstraint = res("LogicalConstraint");

    public static final Property leftOperand = prop("leftOperand");
    public static final Property operator = prop("operator");
    public static final Property rightOperand = prop("rightOperand");
    public static final Property rightOperandReference = prop("rightOperandReference");
    public static final Property dataType = prop("dataType");
    public static final Property unit = prop("unit");
    public static final Property status = prop("status");

    public static final Property and = prop("and");
    public static final Property or = prop("or");
    public static final Property xone = prop("xone");
    public static final Property andSequence = prop("andSequence");

    public static final Resource purpose = res("purpose");
    public static final Resource dateTime = res("dateTime");

    public static final Resource eq = res("eq");
    public static final Resource neq = res("neq");
    public static final Resource lt = res("lt");
    public static final Resource gt = res("gt");
    public static final Resource lteq = res("lteq");
    public static final Resource gteq = res("gteq");
    public static final Resource isAnyOf = res("isAnyOf");
    public static final Resource isAllOf = res("isAllOf");
    public static final Resource isNoneOf = res("isNoneOf");
}
