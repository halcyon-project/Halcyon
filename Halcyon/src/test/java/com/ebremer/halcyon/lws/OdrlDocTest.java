package com.ebremer.halcyon.lws;

import com.ebremer.lws.odrl.Odrl;
import com.ebremer.lws.odrl.OdrlJson;
import com.ebremer.lws.odrl.OdrlProfile;
import jakarta.json.Json;
import java.io.StringReader;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link OdrlDoc}: the editor's ODRL round-trip must be faithful, and anything it cannot rebuild
 * exactly must be flagged non-representable, as {@code AcrDocTest} pins the ACP one.
 */
class OdrlDocTest {

    private static final String TARGET = "https://x/W3Clws/data/";
    private static final String POLICY = TARGET + ".acr";
    private static final String BOB = "https://bob.example/#me";

    private static AcrDoc.Row row(AcrDoc.AgentType type, String cidUrl, boolean read, boolean write,
            boolean append, boolean control, boolean members) {
        AcrDoc.Row r = new AcrDoc.Row();
        r.setAgentType(type);
        r.setCidUrl(cidUrl);
        r.setRead(read);
        r.setWrite(write);
        r.setAppend(append);
        r.setControl(control);
        r.setSelf(true);
        r.setMembers(members);
        return r;
    }

    private static Odrl.Policy policy(String json) {
        try (var r = Json.createReader(new StringReader(json.replace('\'', '"')))) {
            return OdrlJson.read(r.readObject(), POLICY);
        }
    }

    @Test
    void rowsBecomeAnEnforceablePolicyAndComeBackTheSame() {
        List<AcrDoc.Row> rows = List.of(
                row(AcrDoc.AgentType.PUBLIC, "", true, false, false, false, true),
                row(AcrDoc.AgentType.CID_URL, BOB, true, true, true, true, false));
        Odrl.Policy p = OdrlDoc.build(POLICY, TARGET, rows);
        OdrlProfile.validate(p);
        // Through the JSON the storage stores and serves, as the editor's save and load go.
        Odrl.Policy served = OdrlJson.read(OdrlJson.write(p), POLICY);
        AcrDoc.Parsed parsed = OdrlDoc.parse(served, TARGET);
        assertTrue(parsed.representable());
        assertEquals(2, parsed.rows().size());
        AcrDoc.Row pub = parsed.rows().get(0);
        assertEquals(AcrDoc.AgentType.PUBLIC, pub.getAgentType());
        assertTrue(pub.isRead() && pub.isMembers() && !pub.isWrite());
        AcrDoc.Row bob = parsed.rows().get(1);
        assertEquals(BOB, bob.getCidUrl());
        assertTrue(bob.isRead() && bob.isWrite() && bob.isAppend() && bob.isControl() && !bob.isMembers());
    }

    @Test
    void writeIsModifyAndDeleteTogether() {
        Odrl.Policy p = OdrlDoc.build(POLICY, TARGET, List.of(
                row(AcrDoc.AgentType.CID_URL, BOB, false, true, false, false, false)));
        assertEquals(Set.of(OdrlProfile.MODIFY, OdrlProfile.DELETE), p.rules().get(0).actions());
        assertFalse(OdrlDoc.parse(policy("{'permission':[{'action':['modify'],'assignee':'" + BOB
                + "','target':'" + TARGET + "'}]}"), TARGET).representable(), "modify alone has no row");
    }

    @Test
    void whatTheRowsCannotShowSendsTheEditorToTheDocument() {
        assertFalse(OdrlDoc.parse(policy("{'prohibition':[{'action':['read'],'assignee':'" + BOB
                + "','target':'" + TARGET + "'}]}"), TARGET).representable());
        assertFalse(OdrlDoc.parse(policy("{'permission':[{'action':['read'],'assignee':'" + BOB
                + "','target':'" + TARGET + "','constraint':[{'leftOperand':'client','operator':'eq',"
                + "'rightOperand':'https://app.example/'}]}]}"), TARGET).representable());
        assertFalse(OdrlDoc.parse(policy("{'permission':[{'action':['use'],'assignee':'" + BOB
                + "','target':'" + TARGET + "'}]}"), TARGET).representable());
        assertFalse(OdrlDoc.parse(policy("{'conflict':'perm','permission':[{'action':['read'],'assignee':'" + BOB
                + "','target':'" + TARGET + "'}]}"), TARGET).representable());
        assertFalse(OdrlDoc.parse(policy("{'permission':[{'action':['read'],'assignee':'" + BOB
                + "','target':{'type':'AssetCollection','source':'" + TARGET + "','refinement':[{'leftOperand':"
                + "'format','operator':'eq','rightOperand':'image/png'}]}}]}"), TARGET).representable());
    }

    @Test
    void anEmptyRowIsDropped() {
        Odrl.Policy p = OdrlDoc.build(POLICY, TARGET, List.of(
                row(AcrDoc.AgentType.CID_URL, "", true, false, false, false, false)));
        assertTrue(p.rules().isEmpty(), "no agent, no rule");
    }
}
