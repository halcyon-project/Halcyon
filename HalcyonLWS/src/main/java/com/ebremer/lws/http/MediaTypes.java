package com.ebremer.lws.http;

/**
 * The media types the LWS protocol names.
 */
public final class MediaTypes {

    /**
     * The LWS media type of the drafts before 23 November 2026, when container representations had
     * to support it; w3c/lws-protocol#307 replaced it with {@link #LWS_JSONLD}. The same document is
     * still served under this name to a client that ranks it above JSON-LD, and request bodies are
     * still accepted in it, so clients of the earlier drafts keep working.
     */
    public static final String LWS_JSON = "application/lws+json";

    /**
     * The storage-description media type: a document that is a specialization of a W3C
     * Controlled Identifier document extended with the LWS vocabulary.
     *
     * <p>This is the name the drafts gave it from w3c/lws-protocol#183, which made the description a
     * CID document, until #306 (the core Working Draft of 23 November 2026) replaced it with CID
     * 1.0's own {@link #CID}. It is still served to a client that asks for it by name.
     */
    public static final String LWS_CID = "application/lws+cid";

    /**
     * A controlled identifier document (CID 1.0): the storage description's media type since
     * w3c/lws-protocol#306. A request for the storage URI MUST be answered with it unless content
     * negotiation requires another (lws10-core, Discovery and Binding); the description is also
     * offered as {@link #LWS_CID}, {@code application/ld+json}, {@code application/json} and Turtle
     * through negotiation, the "other representations MAY be available" allowance.
     */
    public static final String CID = "application/cid";

    /**
     * Two more labels for the {@code application/lws+json} document, which is JSON-LD and JSON.
     *
     * <p>Until the drafts of 19 October 2026 lws10-core made the three media types equivalent for a
     * container and required all of them, the payload "identical regardless of the requested media
     * type". w3c/lws-protocol#253 removed that: only {@code application/lws+json} is required. They
     * are still offered, and still label the same bytes — as {@code application/ld+json} the
     * document is in the {@link #LWS_PROFILE LWS profile} trivially, since its RDF is its own (see
     * {@link Negotiation}).
     */
    public static final String LD_JSON = "application/ld+json";
    public static final String JSON = "application/json";

    /**
     * The LWS profile (lws10-core, LWS Profile; RFC 6906). "A representation of a container
     * conforms to the LWS profile if it is RDF isomorphic to the {@code application/lws+json}
     * representation of the same container state and page". A client asks for it with the
     * {@code profile} parameter of an RDF media type, and a response in it names it the same way.
     * It is also the URI of the LWS JSON-LD context, which is a separate matter.
     */
    public static final String LWS_PROFILE = "https://www.w3.org/ns/lws/v1";

    /**
     * JSON-LD in the LWS profile: the media type, with its parameter, of every LWS document since
     * w3c/lws-protocol#307 (the core Working Draft of 23 November 2026) — container representations,
     * which MUST support it, subscriptions, notifications, access requests and grants, the type index
     * and search results. Its {@code Content-Type} always names the profile.
     */
    public static final String LWS_JSONLD = LD_JSON + "; profile=\"" + LWS_PROFILE + "\"";

    /**
     * The RDF syntaxes an LWS document's RDF is offered in. lws10-core names all four, with
     * {@code application/ld+json}, as RDF media types that define the {@code profile} parameter.
     */
    public static final String TURTLE = "text/turtle";
    public static final String N_TRIPLES = "application/n-triples";
    public static final String N_QUADS = "application/n-quads";
    public static final String TRIG = "application/trig";

    /** A resource's linkset (RFC 9264). */
    public static final String LINKSET_JSON = "application/linkset+json";

    /**
     * JSON Patch (RFC 6902): the patch format a server MUST support and advertise, for resources
     * and linksets alike, since w3c/lws-protocol#255 (the 5 October 2026 draft).
     */
    public static final String JSON_PATCH = "application/json-patch+json";

    /**
     * JSON Merge Patch (RFC 7396, which obsoletes RFC 7386): the required format before #255, and
     * still accepted, as an alternative format a server MAY support once it advertises it.
     */
    public static final String MERGE_PATCH_JSON = "application/merge-patch+json";

    /**
     * {@code Accept-Patch} for a JSON data resource and for a linkset: both formats it accepts,
     * the required one first.
     */
    public static final String ACCEPT_PATCH_JSON = JSON_PATCH + ", " + MERGE_PATCH_JSON;

    /**
     * The baseline Type Search filter format, carried in the body of an HTTP
     * {@code QUERY} request.
     *
     * <p>Introduced by w3c/lws-protocol#179, which replaced the published GET/POST
     * forms of the Type Search Service with {@code QUERY} (RFC 10008). Note it is
     * plain JSON, not JSON-LD: it has no {@code @context}, and any member whose
     * name begins with {@code @} MUST be ignored.
     */
    public static final String LWS_QUERY_JSON = "application/lws-query+json";

    /** RFC 9457 structured error bodies. */
    public static final String PROBLEM_JSON = "application/problem+json";

    public static final String OCTET_STREAM = "application/octet-stream";

    private MediaTypes() {
    }

    /**
     * True if {@code accept} admits an {@code application/lws+json} response.
     *
     * <p>An absent {@code Accept}, or one that admits any type, counts as admitting
     * it: the search-index spec is explicit that "a request that omits
     * {@code Accept} or admits that media type never results in 406".
     *
     * <p>Used for the storage description, which keeps its own rule. The LWS documents — container
     * listings, the type index, search pages, subscriptions — are negotiated by {@link Negotiation}.
     */
    public static boolean admitsLwsJson(String accept) {
        if (accept == null || accept.isBlank()) {
            return true;
        }
        String a = accept.toLowerCase();
        return a.contains("*/*")
                || a.contains("application/*")
                || a.contains(LWS_JSON)
                || a.contains(LD_JSON)
                || a.contains(JSON);
    }

    /**
     * True if an {@code Accept} header admits {@code type} — a request that specifically asks for
     * something else gets a 406. An absent {@code Accept}, or one carrying {@code *}&#47;{@code *},
     * the type's family ({@code application/*}), or the type itself, admits it.
     *
     * <p>Simplified in the same way as {@link #admitsLwsJson} — no q-value ranking — because these
     * resources have a single representation and the only question is whether the client will take
     * it. It is enough to reject a genuinely incompatible {@code Accept} without standing up a full
     * negotiator for an endpoint a client rarely exercises.
     */
    public static boolean admits(String accept, String type) {
        if (accept == null || accept.isBlank()) {
            return true;
        }
        String a = accept.toLowerCase();
        if (a.contains("*/*")) {
            return true;
        }
        int slash = type.indexOf('/');
        String family = slash > 0 ? type.substring(0, slash) + "/*" : type;
        return a.contains(family) || a.contains(type.toLowerCase());
    }

    /**
     * True if the request asks for the storage description rather than a container listing.
     *
     * <p>The storage URI and the storage root container are the same resource here, so a GET on
     * it has two honest answers. lws10-core settles which one is the default: "Requests for the
     * storage URI MUST return a document that conforms to the storage description resource data
     * model with a media type of {@code application/cid}, unless content negotiation requires a
     * different format." So the description is the answer to no {@code Accept}, to a wildcard, to a
     * browser's default and to {@code application/cid} (or the earlier drafts'
     * {@code application/lws+cid}) itself; the container listing is the answer only when the client
     * names one of the container's own formats ({@code application/ld+json},
     * {@code application/lws+json}, {@code application/json} or one of the RDF syntaxes, with or
     * without the LWS profile) and not a CID type. Every container
     * client names its format, which is how Halcyon's own {@code LwsClient} has always read the
     * root.
     */
    public static boolean prefersStorageDescription(String accept) {
        if (accept == null || accept.isBlank()) {
            return true;
        }
        String a = accept.toLowerCase();
        if (a.contains(CID) || a.contains(LWS_CID)) {
            return true;
        }
        return !(a.contains(LWS_JSON) || a.contains(LD_JSON) || a.contains(JSON) || a.contains(TURTLE)
                || a.contains(N_TRIPLES) || a.contains(N_QUADS) || a.contains(TRIG));
    }

    /**
     * True if {@code accept} admits the storage description in one of the forms it is offered
     * in: {@code application/lws+cid}, the JSON family, or Turtle.
     */
    public static boolean admitsStorageDescription(String accept) {
        return admits(accept, CID) || admits(accept, LWS_CID) || admitsLwsJson(accept) || admits(accept, TURTLE);
    }

    /**
     * Pick the {@code Content-Type} for the storage description. {@code application/cid} is the
     * default — the type lws10-core requires of a response to the storage URI — and
     * {@code application/lws+cid} (the drafts before 23 November 2026) and the JSON forms are
     * offered to a client that asks for one by name.
     */
    public static String negotiateDescription(String accept) {
        if (accept == null || accept.isBlank()) {
            return CID;
        }
        String a = accept.toLowerCase();
        if (a.contains(CID)) {
            return CID;
        }
        if (a.contains(LWS_CID)) {
            return LWS_CID;
        }
        if (a.contains(LWS_JSON)) {
            return LWS_JSON;
        }
        if (a.contains(LD_JSON)) {
            return LD_JSON;
        }
        if (a.contains(JSON)) {
            return JSON;
        }
        return CID;
    }

    /**
     * True if a media type denotes a JSON document — {@code application/json} itself, or
     * anything carrying the {@code +json} structured syntax suffix of RFC 6839:
     * {@code application/ld+json}, {@code application/lws+json}, {@code application/geo+json}.
     *
     * <p>This is what decides whether a resource's content can be patched at all. Both patch
     * formats are defined over the target document's JSON tree, JSON Patch by pointing into it
     * and JSON Merge Patch by recursing into it, so there has to <em>be</em> a tree: there is
     * nothing in a TIFF for a patch to address.
     */
    public static boolean isJson(String mediaType) {
        String m = bare(mediaType);
        return m != null && (JSON.equals(m) || m.endsWith("+json"));
    }

    /**
     * True if a media type is <em>actively scriptable</em> when a browser navigates to it:
     * HTML, and the XML family (XHTML, SVG, and raw XML — all of which can carry script,
     * event handlers, or an {@code xml-stylesheet} that executes in the document's origin).
     *
     * <p>These are the types the storage must never serve executable from its own origin:
     * any agent granted write access could otherwise hand every later reader a stored XSS
     * running as the storage's own site. The serving path answers them with
     * {@code Content-Security-Policy: sandbox} — the document still renders when opened or
     * embedded, but as a unique opaque origin with no script.
     */
    public static boolean scriptable(String mediaType) {
        String m = bare(mediaType);
        if (m == null) {
            return false;
        }
        return m.equals("text/html")
                || m.equals("text/xml")
                || m.equals("application/xml")
                || m.endsWith("+xml");
    }

    /** Strip any parameters: {@code application/json; charset=utf-8} -> {@code application/json}. */
    public static String bare(String contentType) {
        if (contentType == null) {
            return null;
        }
        int semi = contentType.indexOf(';');
        return (semi < 0 ? contentType : contentType.substring(0, semi)).trim().toLowerCase();
    }
}
