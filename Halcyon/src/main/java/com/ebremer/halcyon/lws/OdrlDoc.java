package com.ebremer.halcyon.lws;

import com.ebremer.lws.odrl.Odrl;
import com.ebremer.lws.odrl.OdrlProfile;
import com.ebremer.lws.vocab.ODRL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Translates between a resource's ODRL policy (what the storage serves at {@code {resource}.acr}
 * when its access control speaks ODRL) and the flat rows the access editor shows — the same rows as
 * {@link AcrDoc}, read in ODRL's terms:
 *
 * <ul>
 *   <li>Read is {@code read}, Write is {@code modify} and {@code delete} together, Append is
 *       {@code create}, and Control is {@code grantUse};</li>
 *   <li>This is the resource as a single asset; Contents is the asset collection of a container — the
 *       container and everything within it, so a Contents rule covers the container too;</li>
 *   <li>Public is {@code foaf:Agent}, any signed-in user {@code acp:AuthenticatedAgent}.</li>
 * </ul>
 *
 * <p>As conservative as {@link AcrDoc}: {@link #parse} calls a policy representable only when every
 * rule is a plain permission the rows can rebuild exactly — no prohibition, constraint, refinement,
 * assigner, conflict strategy, {@code use}, or {@code modify} without {@code delete}. Anything else
 * sends the editor to the raw document, so a save can never quietly drop a rule.
 */
public final class OdrlDoc {

    private OdrlDoc() {
    }

    /** The rows a policy shows as, and whether they are the whole of it. */
    public static AcrDoc.Parsed parse(Odrl.Policy p, String resourceUri) {
        List<AcrDoc.Row> rows = new ArrayList<>();
        boolean ok = p.conflict() == null && p.types().equals(Set.of(ODRL.Set.getURI()));
        for (Odrl.Rule r : p.rules()) {
            AcrDoc.Row row = row(r, resourceUri);
            if (row == null) {
                ok = false;
            } else {
                rows.add(row);
            }
        }
        return new AcrDoc.Parsed(rows, ok);
    }

    private static AcrDoc.Row row(Odrl.Rule r, String resourceUri) {
        if (r.kind() != Odrl.Kind.PERMISSION || !r.constraints().isEmpty() || r.assigner() != null) {
            return null;
        }
        AcrDoc.Row row = new AcrDoc.Row();
        if (OdrlProfile.PUBLIC.equals(r.assignee())) {
            row.setAgentType(AcrDoc.AgentType.PUBLIC);
        } else if (OdrlProfile.AUTHENTICATED.equals(r.assignee())) {
            row.setAgentType(AcrDoc.AgentType.AUTHENTICATED);
        } else if (OdrlProfile.CREATOR.equals(r.assignee()) || OdrlProfile.OWNER.equals(r.assignee())) {
            return null;
        } else {
            row.setAgentType(AcrDoc.AgentType.CID_URL);
            row.setCidUrl(r.assignee());
        }
        Set<String> actions = r.actions();
        if (actions.contains(OdrlProfile.MODIFY) != actions.contains(OdrlProfile.DELETE)
                || actions.contains(OdrlProfile.USE)) {
            return null;
        }
        row.setRead(actions.contains(OdrlProfile.READ));
        row.setWrite(actions.contains(OdrlProfile.MODIFY));
        row.setAppend(actions.contains(OdrlProfile.CREATE));
        row.setControl(actions.contains(OdrlProfile.GRANT_USE));
        row.setSelf(false);
        for (Odrl.Target t : r.targets()) {
            switch (t) {
                case Odrl.Asset a -> {
                    if (!a.uri().equals(resourceUri)) {
                        return null;
                    }
                    row.setSelf(true);
                }
                case Odrl.Collection c -> {
                    if (!c.source().equals(resourceUri) || !c.refinements().isEmpty()) {
                        return null;
                    }
                    row.setSelf(true);
                    row.setMembers(true);
                }
            }
        }
        return row;
    }

    /** The policy the rows describe: one permission per row that grants something. */
    public static Odrl.Policy build(String policyUri, String resourceUri, List<AcrDoc.Row> rows) {
        List<Odrl.Rule> rules = new ArrayList<>();
        for (AcrDoc.Row row : rows) {
            if (row.empty()) {
                continue;
            }
            Set<String> actions = new LinkedHashSet<>();
            if (row.isRead()) {
                actions.add(OdrlProfile.READ);
            }
            if (row.isWrite()) {
                actions.add(OdrlProfile.MODIFY);
                actions.add(OdrlProfile.DELETE);
            }
            if (row.isAppend()) {
                actions.add(OdrlProfile.CREATE);
            }
            if (row.isControl()) {
                actions.add(OdrlProfile.GRANT_USE);
            }
            String assignee = switch (row.getAgentType()) {
                case PUBLIC -> OdrlProfile.PUBLIC;
                case AUTHENTICATED -> OdrlProfile.AUTHENTICATED;
                case CID_URL -> row.getCidUrl().trim();
            };
            // A collection is the container and everything in it, so it subsumes "this".
            Odrl.Target target = row.isMembers() ? new Odrl.Collection(resourceUri, List.of())
                    : new Odrl.Asset(resourceUri);
            rules.add(new Odrl.Rule(Odrl.Kind.PERMISSION, actions, assignee, null, List.of(target), List.of()));
        }
        return new Odrl.Policy(policyUri, Set.of(ODRL.Set.getURI()), ODRL.LWS_PROFILE, null, rules);
    }
}
