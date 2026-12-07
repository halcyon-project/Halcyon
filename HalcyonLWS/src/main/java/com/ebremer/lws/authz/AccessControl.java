package com.ebremer.lws.authz;

import com.ebremer.lws.acp.AcpEngine;
import com.ebremer.lws.store.LwsStore;

/**
 * The policy language a storage's access control speaks.
 */
public enum AccessControl {

    /** Solid Access Control Policies: an access control resource per resource, in Turtle. */
    ACP;

    /** The access control this server is configured with. */
    public static AccessControl configured() {
        return ACP;
    }

    /** A fresh engine, for one request and one agent (see {@link AccessEngine}). */
    public AccessEngine engine(LwsStore store) {
        return new AcpEngine(store);
    }
}
