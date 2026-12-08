package com.ebremer.lws.authz;

import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.vocab.LWS;
import com.ebremer.lws.vocab.LWSX;
import com.ebremer.lws.vocab.Terms;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.RDF;

/**
 * What a policy may ask about a Storage Resource itself: its media type and its types — the
 * {@code format} and {@code type} of the ODRL access profile.
 *
 * <p>Read from the raw store, as every authorization read is: asking the authorization-filtered view
 * about the resource whose authorization is being decided does not terminate. Every method needs an
 * ambient transaction.
 */
public final class ResourceAttributes {

    /** A container's format: its representation is JSON-LD in the LWS profile (w3c/lws-protocol#307). */
    public static final String CONTAINER_FORMAT = "application/ld+json";

    /** A container's format as the drafts before 23 November 2026 named it. */
    public static final String EARLIER_CONTAINER_FORMAT = "application/lws+json";

    private ResourceAttributes() {
    }

    /** A media type's essence: type/subtype in lower case, parameters dropped (RFC 9110 8.3.1). */
    public static String mediaTypeEssence(String mediaType) {
        int semi = mediaType.indexOf(';');
        return (semi < 0 ? mediaType : mediaType.substring(0, semi)).trim().toLowerCase(Locale.ROOT);
    }

    public static boolean isContainer(LwsStore store, String uri) {
        Resource r = ResourceFactory.createResource(uri);
        return store.raw().getNamedModel(uri).contains(r, RDF.type, LWS.Container);
    }

    /**
     * A resource's media type by essence; a container's is {@link #CONTAINER_FORMAT}. {@code null}
     * for a resource that records none, or that does not exist.
     */
    public static String format(LwsStore store, String uri) {
        Resource r = ResourceFactory.createResource(uri);
        Model g = store.raw().getNamedModel(uri);
        if (g.contains(r, RDF.type, LWS.Container)) {
            return CONTAINER_FORMAT;
        }
        Statement f = g.getProperty(r, Terms.format);
        if (f == null) {
            f = g.getProperty(r, Terms.legacyMediaType);
        }
        return f == null || !f.getObject().isLiteral() ? null : mediaTypeEssence(f.getString());
    }

    /**
     * Whether {@code format} names a container's representation in either spelling the drafts have
     * given it, so that a policy written for {@code application/lws+json} still holds for a container
     * now served as {@code application/ld+json}.
     */
    public static boolean containerFormat(String format) {
        return CONTAINER_FORMAT.equals(format) || EARLIER_CONTAINER_FORMAT.equals(format);
    }

    /**
     * The type URLs of a resource: its LWS type, as its {@code rel="type"} link names it
     * ({@code lws:Container} or {@code lws:DataResource}), and every type a client declared for it
     * with {@code Link: <T>; rel="type"} on create or PUT. Empty for a resource that does not exist.
     */
    public static Set<String> types(LwsStore store, String uri) {
        Resource r = ResourceFactory.createResource(uri);
        Model g = store.raw().getNamedModel(uri);
        Set<String> out = new LinkedHashSet<>();
        if (g.contains(r, RDF.type, LWS.Container)) {
            out.add(LWS.Container.getURI());
        } else if (g.contains(r, RDF.type, LWS.DataResource)) {
            out.add(LWS.DataResource.getURI());
        } else {
            return Set.of();
        }
        for (RDFNode t : store.system().listObjectsOfProperty(r, LWSX.declaredType).toList()) {
            if (t.isURIResource()) {
                out.add(t.asResource().getURI());
            }
        }
        return out;
    }

    /** An existing resource as it would be created again — what a move asks of its destination. */
    public static NewResource asNew(LwsStore store, String uri) {
        return new NewResource(format(store, uri), types(store, uri));
    }

    /** A new container with no declared types, as the disk mirror makes on the way to a PUT. */
    public static NewResource newContainer() {
        return new NewResource(CONTAINER_FORMAT, Set.of(LWS.Container.getURI()));
    }
}
