package com.ebremer.lws.odrl;

import com.ebremer.lws.acp.AcpBootstrap;
import com.ebremer.lws.config.LwsStorageConfig;
import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.vocab.ODRL;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Seeds the storage root's ODRL policy, as {@code AcpBootstrap} seeds its ACR: every operation is
 * authorized against a policy, and writing the first policy is itself an operation, so the first one
 * comes from configuration, before the storage accepts traffic.
 *
 * <p>The root's own policy, {@code {root}.acr}, with two permissions over the asset collection of the
 * root — the root and everything the storage will ever hold:
 * <ul>
 *   <li><strong>owner</strong> — every action, to the CID URL in {@code :LWSOwner};</li>
 *   <li><strong>creator</strong> — every action, to {@code acp:CreatorAgent}: whoever creates a
 *       resource may read, modify, delete and control <em>that</em> resource, and create within it
 *       if it is a container. Evaluated per resource, so it names no one up front.</li>
 * </ul>
 * "Every action" is spelled out — read, modify, create, delete, grantUse — rather than written as
 * {@code use}, so that the policy reads as what it grants.
 *
 * <p>Nothing is granted to the public. Public access is a permission an owner adds, never a default
 * they have to remember to remove. Idempotent: a root that already has a policy keeps it, so an owner's
 * edits survive a restart.
 */
public final class OdrlBootstrap {

    private static final Logger LOG = LoggerFactory.getLogger(OdrlBootstrap.class);

    static final Set<String> EVERY_ACTION = Set.of(OdrlProfile.READ, OdrlProfile.MODIFY,
            OdrlProfile.CREATE, OdrlProfile.DELETE, OdrlProfile.GRANT_USE);

    private OdrlBootstrap() {
    }

    public static void seed(LwsStore store, LwsStorageConfig cfg) {
        store.write(() -> {
            String root = cfg.storageRootUri();
            if (OdrlPolicyStore.read(store, root) != null) {
                return;
            }
            String owner = AcpBootstrap.requireOwner(root);
            OdrlPolicyStore.install(store, rootPolicy(root, owner));
            LOG.info("LWS storage {} owner: {}", root, owner);
            LOG.info("seeded ODRL root policy for {}", root);
        });
    }

    /** The root's seeded policy. */
    static Odrl.Policy rootPolicy(String root, String owner) {
        List<Odrl.Target> everything = List.of(new Odrl.Collection(root, List.of()));
        return new Odrl.Policy(OdrlPolicyStore.policyUri(root), Set.of(ODRL.Set.getURI()), ODRL.LWS_PROFILE,
                null, List.of(
                        new Odrl.Rule(Odrl.Kind.PERMISSION, EVERY_ACTION, owner, null, everything, List.of()),
                        new Odrl.Rule(Odrl.Kind.PERMISSION, EVERY_ACTION, OdrlProfile.CREATOR, null,
                                everything, List.of())));
    }
}
