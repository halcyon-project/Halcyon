package com.ebremer.lws.authz;

import java.util.Set;

/**
 * A resource that does not exist yet, as a create request describes it.
 *
 * <p>An ODRL asset collection may carry refinements, and lws10-odrl-profile says that "for the
 * {@code create} action, refinements are evaluated against the resource being created, using the
 * content and metadata supplied in the request that creates it". So the decision whether a resource
 * may be created in a container needs the resource: its media type ({@code format}) and the type
 * URLs its {@code rel="type"} links will carry ({@code type}).
 *
 * @param format the media type by essence (type/subtype, lower case), or {@code null} when the
 *     request names none
 * @param types every type URL the resource will carry: its LWS type ({@code lws:Container} or
 *     {@code lws:DataResource}) and any declared with {@code Link: <T>; rel="type"}
 */
public record NewResource(String format, Set<String> types) {

    public NewResource {
        types = types == null ? Set.of() : Set.copyOf(types);
    }
}
