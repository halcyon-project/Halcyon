package com.ebremer.lws.authz;

import com.ebremer.lws.acp.AcpBootstrap;
import com.ebremer.lws.acp.AcpEngine;
import com.ebremer.lws.acp.AcrStore;
import com.ebremer.lws.config.LwsSettings;
import com.ebremer.lws.config.LwsStorageConfig;
import com.ebremer.lws.odrl.OdrlBootstrap;
import com.ebremer.lws.odrl.OdrlEngine;
import com.ebremer.lws.odrl.OdrlPolicyStore;
import com.ebremer.lws.store.LwsStore;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.jena.vocabulary.RDF;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The policy language a storage's access control speaks, chosen with {@code :LWSAccessControl} in
 * {@code settings.ttl}: {@code "odrl"} (the default) or {@code "acp"}.
 *
 * <p>lws10-core leaves the policy language to the server. Both are offered, and they are
 * interchangeable from the outside: each answers the same operations ({@link Operation}) through an
 * {@link AccessEngine}, each keeps a resource's own policy at {@code {resource}.acr} (advertised with
 * {@code Link: <...>; rel="acl"} and replaced, under {@code Control}, by a conditional PUT), each seeds
 * the storage root with the same two grants — everything to {@code :LWSOwner}, and everything over a
 * resource to its creator — and each is what the SPARQL views, search, notifications and access grants
 * consult.
 *
 * <ul>
 *   <li>{@link #ODRL} — ODRL 2.2 policies in the LWS ODRL access profile (lws10-odrl-profile), in
 *       {@code urn:lws:odrl}; a resource's policy is served as the profile's JSON
 *       ({@code application/ld+json}) or as Turtle. See {@link OdrlEngine}.</li>
 *   <li>{@link #ACP} — Solid Access Control Policies, in {@code urn:lws:acp}; a resource's access
 *       control resource is served as Turtle. See {@link AcpEngine}.</li>
 * </ul>
 *
 * <p>The setting is read at startup and applies to every storage of the server. The two keep their
 * policies apart, and the one not configured is not enforced — switching languages does not carry
 * policies across, which is why {@link #seed} says so loudly when it finds the other's.
 */
public enum AccessControl {

    /** ODRL policies in the LWS ODRL access profile. The default. */
    ODRL("odrl") {
        @Override
        public AccessEngine engine(LwsStore store) {
            return new OdrlEngine(store);
        }

        @Override
        public void seed(LwsStore store, LwsStorageConfig cfg) {
            OdrlBootstrap.seed(store, cfg);
            // (The vocabulary class, which the ACP constant shadows here.)
            warnOnce(store, () -> store.acp().listSubjectsWithProperty(RDF.type,
                    com.ebremer.lws.vocab.ACP.AccessControlResource).toList().size(),
                    "ACP access control resources (urn:lws:acp)");
        }
    },

    /** Solid Access Control Policies. */
    ACP("acp") {
        @Override
        public AccessEngine engine(LwsStore store) {
            return new AcpEngine(store);
        }

        @Override
        public void seed(LwsStore store, LwsStorageConfig cfg) {
            AcpBootstrap.seed(store, cfg);
            warnOnce(store, () -> com.ebremer.lws.odrl.OdrlRdf.policyNodes(store.odrl()).size(),
                    "ODRL policies (urn:lws:odrl)");
        }
    };

    private static final Logger LOG = LoggerFactory.getLogger(AccessControl.class);
    private static final AtomicBoolean WARNED = new AtomicBoolean();

    /** The value {@code :LWSAccessControl} takes for it. */
    private final String setting;

    AccessControl(String setting) {
        this.setting = setting;
    }

    public String setting() {
        return setting;
    }

    /** The access control this server is configured with. */
    public static AccessControl configured() {
        return LwsSettings.get().accessControl();
    }

    /**
     * The access control a {@code :LWSAccessControl} value names; {@link #ODRL} when it is unset.
     *
     * @throws IllegalStateException for a value that names neither, rather than guess at the language
     *     every authorization decision is made in
     */
    public static AccessControl parse(String value) {
        if (value == null || value.isBlank()) {
            return ODRL;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        for (AccessControl a : values()) {
            if (a.setting.equals(v)) {
                return a;
            }
        }
        throw new IllegalStateException(":LWSAccessControl \"" + value + "\" is neither \"odrl\" nor \"acp\"");
    }

    /** A fresh engine, for one request and one agent (see {@link AccessEngine}). */
    public abstract AccessEngine engine(LwsStore store);

    /** Seed a storage root's policy, idempotently, before it takes traffic. */
    public abstract void seed(LwsStore store, LwsStorageConfig cfg);

    /**
     * Forget every policy, in either language, that governs a resource being deleted: a deleted
     * resource's URI may be reused, and nothing may still govern it when it is — including a policy
     * left from when the storage spoke the other language, which would come back into force if it
     * were switched back. Assumes the delete's write transaction.
     */
    public static void purge(LwsStore store, String resourceUri) {
        AcrStore.purge(store, resourceUri);
        OdrlPolicyStore.purge(store, resourceUri);
    }

    /**
     * Carry the policies of renamed resources, in either language, along with them. Assumes the
     * move's write transaction.
     *
     * @param renamed every renamed resource, previous URI to new
     */
    public static void rename(LwsStore store, Map<String, String> renamed) {
        AcrStore.rename(store, renamed);
        OdrlPolicyStore.rename(store, renamed);
    }

    /** Package-private, not private: the constants' bodies are subclasses, which cannot see a private method. */
    void warnOnce(LwsStore store, java.util.function.IntSupplier others, String what) {
        int n = store.read(() -> others.getAsInt());
        if (n > 0 && WARNED.compareAndSet(false, true)) {
            LOG.warn("this server's access control is {} (:LWSAccessControl), and the store also holds {} {},"
                    + " which are NOT enforced; set :LWSAccessControl \"{}\" to enforce them instead",
                    setting, n, what, this == ODRL ? ACP.setting : ODRL.setting);
        }
    }
}
