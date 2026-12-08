package com.ebremer.lws.authz;

import java.util.Locale;

/**
 * What an agent asks to do to a Storage Resource: the operations an authorization decision is
 * about, whichever policy language the storage speaks.
 *
 * <p>The first four are the LWS operations the ODRL access profile names (lws10-odrl-profile,
 * Actions): {@code read} retrieves a resource or its metadata (GET, HEAD), {@code modify} changes
 * an existing one (PUT, PATCH), {@code create} makes a new resource within a container (POST), and
 * {@code delete} removes one (DELETE). {@link #CONTROL} is this storage's own: reading and replacing
 * the resource's access control resource, which no LWS operation covers.
 *
 * <p>Each {@link AccessEngine} decides them in its own terms. ACP has four modes and no separate
 * delete, so {@code AcpEngine} reads {@code acl:Write} as modify and as delete (with
 * {@code acl:Append} on the container a resource leaves), {@code acl:Append} as create and
 * {@code acl:Control} as control. ODRL names the four actions itself, and control is
 * {@code odrl:grantUse} — "to grant the use of the Asset to third parties", which is exactly what
 * writing a resource's policy does.
 */
public enum Operation {

    READ,
    MODIFY,
    CREATE,
    DELETE,
    CONTROL;

    /** The operation as a refusal names it: "the agent may not modify this resource". */
    public String verb() {
        return name().toLowerCase(Locale.ROOT);
    }
}
