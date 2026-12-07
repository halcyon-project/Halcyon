package com.ebremer.lws.odrl;

import com.ebremer.lws.http.Problem;
import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.vocab.ODRL;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins how an ODRL policy is read, written and stored: the profile's JSON and Turtle both mean the
 * same policy, anything this storage could not enforce is refused rather than dropped, and a
 * resource's policy governs that resource alone.
 */
class OdrlPolicyTest {

    private static final String DIR = "https://host/W3Clws/projects/";
    private static final String DOC = "https://host/W3Clws/projects/notes.txt";
    private static final String BOB = "https://bob.example/#me";

    private Path dir;
    private LwsStore store;

    @BeforeEach
    void open() throws Exception {
        dir = Files.createTempDirectory("odrl-policy-test");
        Constructor<LwsStore> ctor = LwsStore.class.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);
        store = ctor.newInstance(dir.resolve("tdb2").toString());
    }

    @AfterEach
    void close() {
        try {
            store.raw().close();
        } catch (RuntimeException ignore) {
            // best effort
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (Exception ignore) {
            // TDB2 may still hold locks
        }
    }

    private static JsonObject json(String s) {
        try (var r = Json.createReader(new StringReader(s.replace('\'', '"')))) {
            return r.readObject();
        }
    }

    private static final String FULL = "{'@context':['https://www.w3.org/ns/lws/v1','https://www.w3.org/ns/lws/odrl/v1'],"
            + "'type':['Set'],'id':'" + DIR + ".acr','profile':'https://www.w3.org/TR/lws10-odrl-profile/',"
            + "'conflict':'prohibit',"
            + "'permission':[{'action':['read','create'],'assignee':'" + BOB + "',"
            + "'target':{'type':'AssetCollection','source':'" + DIR + "','refinement':[{'leftOperand':'format',"
            + "'operator':'isAnyOf','rightOperand':['image/jpeg','image/png']}]},"
            + "'constraint':[{'leftOperand':'dateTime','operator':'lteq','rightOperand':{'@value':'2027-06-01T00:00:00Z',"
            + "'type':'xsd:dateTime'}},{'leftOperand':'purpose','operator':'isAnyOf','rightOperand':["
            + "{'id':'https://purpose.example/research'}]},{'leftOperand':'client','operator':'eq',"
            + "'rightOperand':'https://app.example/client-id'}]}],"
            + "'prohibition':[{'action':['delete'],'assignee':'" + BOB + "','target':'" + DIR + "'}]}";

    @Test
    void theProfilesJsonRoundTrips() {
        Odrl.Policy p = OdrlJson.read(json(FULL), "urn:unused");
        assertEquals(DIR + ".acr", p.uid());
        assertEquals(2, p.rules().size());
        Odrl.Policy again = OdrlJson.read(OdrlJson.write(p), "urn:unused");
        assertEquals(p, again);
    }

    @Test
    void itsRdfMeansTheSamePolicy() {
        Odrl.Policy p = OdrlJson.read(json(FULL), "urn:unused");
        Model m = ModelFactory.createDefaultModel();
        OdrlRdf.write(m, p);
        assertEquals(p, OdrlRdf.read(m, m.createResource(p.uid()), true));
    }

    @Test
    void turtleWithBlankNodesAndPolicyLevelTermsIsExpanded() {
        String ttl = """
                @prefix odrl: <http://www.w3.org/ns/odrl/2/> .
                <> a odrl:Set ;
                   odrl:assignee <%s> ;
                   odrl:target <%s> ;
                   odrl:permission [ odrl:action odrl:read, odrl:modify ] ;
                   odrl:prohibition [ odrl:action odrl:delete ] .
                """.formatted(BOB, DOC);
        Model m = ModelFactory.createDefaultModel();
        RDFParser.create().fromString(ttl).base(DOC + ".acr").lang(Lang.TURTLE).parse(m);
        Odrl.Policy p = OdrlRdf.read(m, m.createResource(DOC + ".acr"), true);
        assertEquals(2, p.rules().size());
        for (Odrl.Rule r : p.rules()) {
            assertEquals(BOB, r.assignee());
            assertEquals(List.of(new Odrl.Asset(DOC)), r.targets());
        }
    }

    @Test
    void whatCannotBeEnforcedIsRefusedNotDropped() {
        assertRefused("{'permission':[{'action':['read'],'assignee':'" + BOB + "','target':'" + DOC + "',"
                + "'duty':[{'action':'compensate'}]}]}");
        assertRefused("{'permisssion':[{'action':['read'],'assignee':'" + BOB + "','target':'" + DOC + "'}]}");
        assertRefused("{'permission':[{'action':['play'],'assignee':'" + BOB + "','target':'" + DOC + "'}]}");
        assertRefused("{'permission':[{'action':['read'],'assignee':'" + BOB + "','target':'" + DOC + "',"
                + "'constraint':[{'leftOperand':'spatial','operator':'eq','rightOperand':'x'}]}]}");
        assertRefused("{'permission':[{'action':['read'],'assignee':'" + BOB + "','target':'" + DOC + "',"
                + "'constraint':[{'leftOperand':'dateTime','operator':'isAnyOf','rightOperand':['2027-01-01']}]}]}");
        assertRefused("{'type':'Request','permission':[{'action':['read'],'assignee':'" + BOB + "','target':'" + DOC + "'}]}");
        assertRefused("{'profile':'https://example.org/another-profile','permission':[{'action':['read'],"
                + "'assignee':'" + BOB + "','target':'" + DOC + "'}]}");
        assertRefused("{'permission':[{'action':['read'],'target':'" + DOC + "'}]}");
        assertRefused("{'permission':[{'action':['read'],'assignee':{'type':'PartyCollection','source':'x'},"
                + "'target':'" + DOC + "'}]}");
    }

    private static void assertRefused(String doc) {
        Problem p = assertThrows(Problem.class, () -> OdrlJson.read(json(doc), DOC + ".acr"));
        assertTrue(p.status() == 400 || p.status() == 422, "refused as the client's mistake: " + p.status());
    }

    @Test
    void strayTriplesInTurtleAreRefused() {
        String ttl = """
                @prefix odrl: <http://www.w3.org/ns/odrl/2/> .
                <> a odrl:Set ; odrl:permission [ odrl:action odrl:read ; odrl:assignee <%s> ; odrl:target <%s> ] .
                <https://host/W3Clws/other.acr> odrl:permission [ odrl:action odrl:read ] .
                """.formatted(BOB, DOC);
        Model m = ModelFactory.createDefaultModel();
        RDFParser.create().fromString(ttl).base(DOC + ".acr").lang(Lang.TURTLE).parse(m);
        assertThrows(Problem.class, () -> OdrlRdf.read(m, m.createResource(DOC + ".acr"), true));
    }

    @Test
    void aResourcesPolicyGovernsThatResourceAlone() {
        Odrl.Policy elsewhere = OdrlJson.read(json("{'permission':[{'action':['read'],'assignee':'" + BOB
                + "','target':'https://host/W3Clws/secret'}]}"), DOC + ".acr");
        assertThrows(Problem.class, () -> store.write(() -> OdrlPolicyStore.replace(store, DOC, elsewhere)));
        Odrl.Policy misnamed = OdrlJson.read(json("{'id':'https://host/W3Clws/x.acr','permission':[{'action':['read'],"
                + "'assignee':'" + BOB + "','target':'" + DOC + "'}]}"), DOC + ".acr");
        assertThrows(Problem.class, () -> store.write(() -> OdrlPolicyStore.replace(store, DOC, misnamed)));
    }

    @Test
    void replacingMovesTheEntityTagAndAnEmptyPolicyRemovesIt() {
        String before = store.read(() -> OdrlPolicyStore.etag(store, DOC));
        Odrl.Policy p = OdrlJson.read(json("{'permission':[{'action':['read'],'assignee':'" + BOB
                + "','target':'" + DOC + "'}]}"), DOC + ".acr");
        store.write(() -> OdrlPolicyStore.replace(store, DOC, p));
        String after = store.read(() -> OdrlPolicyStore.etag(store, DOC));
        assertNotEquals(before, after);
        assertNotNull(store.read(() -> OdrlPolicyStore.read(store, DOC)));

        store.write(() -> OdrlPolicyStore.replace(store, DOC, OdrlPolicyStore.empty(DOC)));
        assertNull(store.read(() -> OdrlPolicyStore.read(store, DOC)));
        assertEquals(before, store.read(() -> OdrlPolicyStore.etag(store, DOC)));
        assertTrue(store.read(() -> store.odrl().isEmpty()), "nothing of it is left behind");
    }

    @Test
    void purgingAResourceForgetsEveryPolicyThatGovernsIt() {
        store.write(() -> {
            OdrlPolicyStore.replace(store, DIR, OdrlJson.read(json("{'permission':[{'action':['read'],'assignee':'"
                    + BOB + "','target':{'type':'AssetCollection','source':'" + DIR + "'}}]}"), DIR + ".acr"));
            OdrlPolicyStore.replace(store, DOC, OdrlJson.read(json("{'permission':[{'action':['read'],'assignee':'"
                    + BOB + "','target':'" + DOC + "'}]}"), DOC + ".acr"));
            OdrlPolicyStore.install(store, OdrlJson.read(json("{'type':'Agreement','permission':[{'action':['read'],"
                    + "'assignee':'" + BOB + "','target':'" + DOC + "'}]}"), "urn:lws:grantpolicy:g-0"));
        });
        store.write(() -> OdrlPolicyStore.purge(store, DOC));
        store.read(() -> {
            assertNull(OdrlPolicyStore.read(store, DOC));
            assertTrue(store.odrl().listStatements(store.odrl().createResource("urn:lws:grantpolicy:g-0"), null,
                    (org.apache.jena.rdf.model.RDFNode) null).toList().isEmpty(), "the grant's policy went too");
            assertNotNull(OdrlPolicyStore.read(store, DIR), "the container's did not");
            return null;
        });
    }

    @Test
    void renamingCarriesAPolicyAndItsTargets() {
        String moved = "https://host/W3Clws/archive/notes.txt";
        store.write(() -> OdrlPolicyStore.replace(store, DOC, OdrlJson.read(json("{'permission':[{'action':['read'],"
                + "'assignee':'" + BOB + "','target':['" + DOC + "',{'type':'AssetCollection','source':'" + DOC + "'}]}]}"),
                DOC + ".acr")));
        store.write(() -> OdrlPolicyStore.rename(store, Map.of(DOC, moved)));
        Odrl.Policy p = store.read(() -> OdrlPolicyStore.read(store, moved));
        assertNotNull(p);
        assertEquals(moved + ".acr", p.uid());
        assertEquals(List.of(new Odrl.Asset(moved), new Odrl.Collection(moved, List.of())), p.rules().get(0).targets());
        assertEquals(BOB, p.rules().get(0).assignee(), "an agent is not renamed");
        assertNull(store.read(() -> OdrlPolicyStore.read(store, DOC)));
    }

    @Test
    void theSeededRootPolicyIsAnEnforceablePolicyOfTheProfile() {
        Odrl.Policy p = OdrlBootstrap.rootPolicy("https://host/W3Clws/", "https://owner.example/#me");
        OdrlProfile.validate(p);
        assertEquals(ODRL.LWS_PROFILE, p.profile());
        assertEquals(OdrlJson.read(OdrlJson.write(p), "urn:unused"), p);
    }
}
