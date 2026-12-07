package com.ebremer.lws.authz;

import com.ebremer.lws.auth.AgentContext;
import java.util.Set;

/**
 * Decides what an agent may do to the resources of this storage.
 *
 * <p>Two implementations, one per policy language the storage can be configured to speak
 * ({@link AccessControl}): {@code AcpEngine} evaluates Solid ACP access control resources, and
 * {@code OdrlEngine} evaluates ODRL policies in the LWS ODRL access profile. Everything that
 * authorizes — the HTTP layer, the SPARQL views, search, notifications, access grants — asks through
 * this interface, and so is indifferent to which one is in force.
 *
 * <p><strong>One instance per request, and per agent.</strong> Implementations memoise their
 * decisions by resource URI for the life of the instance, so an instance reused for a second agent
 * would answer with the first agent's access. Every method must be called inside a transaction;
 * inside a write transaction an engine sees the uncommitted state, which is what a re-check under
 * the writer wants.
 */
public interface AccessEngine {

    /**
     * The operations {@code ctx} may perform on {@code resourceUri}. An empty set means the agent
     * holds nothing there, and so is not entitled to learn the resource exists.
     *
     * <p>{@link Operation#CREATE} in this set means that the agent may create <em>something</em>
     * directly within the container: a create permission whose refinements a new resource could
     * satisfy. Whether a particular resource may be created is {@link #allowsCreate}.
     */
    Set<Operation> operations(AgentContext ctx, String resourceUri);

    default boolean allows(AgentContext ctx, String resourceUri, Operation op) {
        return operations(ctx, resourceUri).contains(op);
    }

    /**
     * Whether {@code ctx} may create the resource {@code created} directly within the container
     * {@code containerUri}. Where a policy language cannot refine a create by what is created, this
     * is {@code allows(ctx, containerUri, CREATE)}.
     */
    boolean allowsCreate(AgentContext ctx, String containerUri, NewResource created);
}
