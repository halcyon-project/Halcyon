package com.ebremer.lws.odrl;

import com.ebremer.lws.auth.AgentContext;
import com.ebremer.lws.authz.NewResource;
import com.ebremer.lws.authz.Operation;
import com.ebremer.lws.store.LwsStore;
import com.ebremer.lws.vocab.LWS;
import com.ebremer.lws.vocab.LWSX;
import com.ebremer.lws.vocab.Terms;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import java.io.StringReader;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link OdrlEngine}, the evaluator of the LWS ODRL access profile, over a real (temp) TDB2
 * store, as {@code AcpEngineTest} pins the ACP engine. Policies are written as the profile's JSON and
 * stored through {@link OdrlPolicyStore}, the path a client's PUT takes.
 */
class OdrlEngineTest {

    private static final String ROOT = "https://host/W3Clws/";
    private static final String DIR = "https://host/W3Clws/projects/";
    private static final String SUB = "https://host/W3Clws/projects/2026/";
    private static final String DOC = "https://host/W3Clws/projects/notes.txt";
    private static final String PIC = "https://host/W3Clws/projects/2026/pic.png";
    private static final String JPG = "https://host/W3Clws/projects/2026/pic.jpg";

    private static final String OWNER = "https://owner.example/#me";
    private static final String ALICE = "https://alice.example/#me";
    private static final String BOB = "https://bob.example/#me";
    private static final String APP = "https://app.example/client-id";
    private static final String PLAYLIST = "https://type.example/Playlist";

    private static final AgentContext ANON = AgentContext.PUBLIC;
    private static final AgentContext OWNER_CTX = new AgentContext(OWNER, null, null, List.of());
    private static final AgentContext ALICE_CTX = new AgentContext(ALICE, null, null, List.of());
    private static final AgentContext ALICE_IN_APP = new AgentContext(ALICE, APP, null, List.of());
    private static final AgentContext ALICE_IN_OTHER = new AgentContext(ALICE, "https://other.example/", null, List.of());
    private static final AgentContext BOB_CTX = new AgentContext(BOB, null, null, List.of());

    private static final Set<Operation> ALL = EnumSet.allOf(Operation.class);
    private static final Set<Operation> ALL_BUT_CREATE = EnumSet.complementOf(EnumSet.of(Operation.CREATE));

    private Path dir;
    private LwsStore store;

    @BeforeEach
    void open() throws Exception {
        dir = Files.createTempDirectory("odrl-engine-test");
        Constructor<LwsStore> ctor = LwsStore.class.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);
        store = ctor.newInstance(dir.resolve("tdb2").toString());
        store.write(() -> {
            container(ROOT, null, OWNER);
            container(DIR, ROOT, OWNER);
            container(SUB, DIR, ALICE);
            data(DOC, DIR, "text/plain", OWNER);
            data(PIC, SUB, "image/png; charset=binary", ALICE);
            data(JPG, SUB, "image/jpeg", ALICE);
        });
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

    // ---------------------------------------------------------------- fixtures

    private void container(String uri, String parent, String creator) {
        Model g = store.raw().getNamedModel(uri);
        g.add(g.createResource(uri), RDF.type, LWS.Container);
        system(uri, parent, creator);
    }

    private void data(String uri, String parent, String mediaType, String creator) {
        Model g = store.raw().getNamedModel(uri);
        Resource r = g.createResource(uri);
        g.add(r, RDF.type, LWS.DataResource);
        g.add(r, Terms.format, mediaType);
        system(uri, parent, creator);
    }

    private void system(String uri, String parent, String creator) {
        Model sys = store.system();
        Resource r = sys.createResource(uri);
        if (parent != null) {
            sys.add(r, LWSX.parent, sys.createResource(parent));
        }
        sys.add(r, LWSX.createdBy, sys.createResource(creator));
        sys.add(r, LWSX.ownedBy, sys.createResource(creator));
    }

    private static JsonObject json(String s) {
        try (var r = Json.createReader(new StringReader(s.replace('\'', '"')))) {
            return r.readObject();
        }
    }

    /** Store {@code doc} as the policy of {@code resource}, as a client's PUT would. */
    private void policy(String resource, String doc) {
        store.write(() -> OdrlPolicyStore.replace(store, resource,
                OdrlJson.read(json(doc), OdrlPolicyStore.policyUri(resource))));
    }

    private void seed() {
        store.write(() -> OdrlPolicyStore.install(store, OdrlBootstrap.rootPolicy(ROOT, OWNER)));
    }

    private Set<Operation> ops(AgentContext ctx, String uri) {
        return store.read(() -> new OdrlEngine(store).operations(ctx, uri));
    }

    private boolean mayCreate(AgentContext ctx, String container, String format, String... types) {
        Set<String> ts = new java.util.LinkedHashSet<>(List.of(types));
        ts.add(LWS.DataResource.getURI());
        return store.read(() -> new OdrlEngine(store).allowsCreate(ctx, container, new NewResource(format, ts)));
    }

    private static String rule(String actions, String assignee, String target) {
        return "{'action':[" + actions + "],'assignee':'" + assignee + "','target':" + target + "}";
    }

    private static String collection(String source) {
        return "{'type':'AssetCollection','source':'" + source + "'}";
    }

    // ------------------------------------------------------------ the root policy

    @Nested
    class SeededRootPolicy {

        @Test
        void nothingIsGrantedWithoutAPolicy() {
            assertEquals(Set.of(), ops(OWNER_CTX, ROOT));
            assertEquals(Set.of(), ops(ANON, DOC));
        }

        @Test
        void theOwnerHoldsEverythingEverywhere() {
            seed();
            assertEquals(ALL, ops(OWNER_CTX, ROOT));
            assertEquals(ALL, ops(OWNER_CTX, SUB));
            assertEquals(ALL_BUT_CREATE, ops(OWNER_CTX, PIC), "create is only ever into a container");
        }

        @Test
        void aCreatorHoldsEverythingOnWhatTheyCreated() {
            seed();
            assertEquals(ALL, ops(ALICE_CTX, SUB));
            assertEquals(ALL_BUT_CREATE, ops(ALICE_CTX, PIC));
            assertEquals(Set.of(), ops(ALICE_CTX, DOC), "but nothing on what someone else created");
        }

        @Test
        void strangersAndThePublicHoldNothing() {
            seed();
            assertEquals(Set.of(), ops(BOB_CTX, DOC));
            assertEquals(Set.of(), ops(ANON, ROOT));
        }
    }

    // ------------------------------------------------------------------ targets

    @Nested
    class Targets {

        @Test
        void aSingleResourceTargetDoesNotReachWhatAContainerHolds() {
            policy(DIR, "{'permission':[" + rule("'read'", BOB, "'" + DIR + "'") + "]}");
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, DIR));
            assertEquals(Set.of(), ops(BOB_CTX, DOC));
        }

        @Test
        void anAssetCollectionReachesTheContainerAndEverythingWithin() {
            policy(DIR, "{'permission':[" + rule("'read'", BOB, collection(DIR)) + "]}");
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, DIR));
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, DOC));
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, PIC), "indirectly contained too");
            assertEquals(Set.of(), ops(BOB_CTX, ROOT), "but not upwards");
        }

        @Test
        void thePublicPartyCollectionIsEveryoneIncludingTheAnonymous() {
            policy(DIR, "{'permission':[" + rule("'read'", "http://xmlns.com/foaf/0.1/Agent", collection(DIR)) + "]}");
            assertEquals(Set.of(Operation.READ), ops(ANON, DOC));
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, DOC));
        }

        @Test
        void authenticatedAgentsExcludeTheAnonymous() {
            policy(DIR, "{'permission':[" + rule("'read'", "http://www.w3.org/ns/solid/acp#AuthenticatedAgent",
                    collection(DIR)) + "]}");
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, DOC));
            assertEquals(Set.of(), ops(ANON, DOC));
        }

        @Test
        void aFormatRefinementNarrowsTheCollection() {
            policy(SUB, "{'permission':[{'action':['read'],'assignee':'" + BOB + "','target':{'type':'AssetCollection',"
                    + "'source':'" + SUB + "','refinement':[{'leftOperand':'format','operator':'isAnyOf',"
                    + "'rightOperand':['image/png']}]}}]}");
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, PIC), "parameters are ignored, as RFC 9110 says");
            assertEquals(Set.of(), ops(BOB_CTX, JPG));
            assertEquals(Set.of(), ops(BOB_CTX, SUB), "the container itself is a member, and is not a PNG");
        }

        @Test
        void aTypeRefinementSeesDeclaredTypes() {
            store.write(() -> store.system().add(store.system().createResource(JPG), LWSX.declaredType,
                    store.system().createResource(PLAYLIST)));
            policy(SUB, "{'permission':[{'action':['read'],'assignee':'" + BOB + "','target':{'type':'AssetCollection',"
                    + "'source':'" + SUB + "','refinement':[{'leftOperand':'type','operator':'eq',"
                    + "'rightOperand':{'id':'" + PLAYLIST + "'}}]}}]}");
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, JPG));
            assertEquals(Set.of(), ops(BOB_CTX, PIC));
        }
    }

    // ------------------------------------------------------------------ actions

    @Nested
    class Actions {

        @Test
        void eachActionIsItsOwnOperation() {
            policy(DOC, "{'permission':[" + rule("'modify','delete'", BOB, "'" + DOC + "'") + "]}");
            assertEquals(EnumSet.of(Operation.MODIFY, Operation.DELETE), ops(BOB_CTX, DOC));
        }

        @Test
        void grantUseIsControl() {
            policy(DOC, "{'permission':[" + rule("'grantUse'", BOB, "'" + DOC + "'") + "]}");
            assertEquals(Set.of(Operation.CONTROL), ops(BOB_CTX, DOC));
        }

        @Test
        void useEncompassesEveryAction() {
            policy(DIR, "{'permission':[" + rule("'use'", BOB, "'" + DIR + "'") + "]}");
            assertEquals(ALL, ops(BOB_CTX, DIR));
        }
    }

    // ------------------------------------------------- prohibitions and conflicts

    @Nested
    class Conflicts {

        @Test
        void aProhibitionWithoutAPermissionGrantsNothing() {
            policy(DOC, "{'prohibition':[" + rule("'read'", BOB, "'" + DOC + "'") + "]}");
            assertEquals(Set.of(), ops(BOB_CTX, DOC));
        }

        @Test
        void byDefaultAConflictVoidsThePermission() {
            seed();
            // The root's policy permits the creator everything; this one prohibits delete.
            policy(PIC, "{'prohibition':[" + rule("'delete'", ALICE, "'" + PIC + "'") + "]}");
            assertEquals(EnumSet.of(Operation.READ, Operation.MODIFY, Operation.CONTROL), ops(ALICE_CTX, PIC));
        }

        @Test
        void aProhibitionOfUseProhibitsEveryAction() {
            seed();
            policy(PIC, "{'prohibition':[" + rule("'use'", ALICE, "'" + PIC + "'") + "]}");
            assertEquals(Set.of(), ops(ALICE_CTX, PIC));
        }

        @Test
        void permOverridesOnlyWhenEveryPolicyInvolvedSaysSo() {
            policy(DIR, "{'conflict':'perm','permission':[" + rule("'read'", BOB, collection(DIR)) + "]}");
            policy(DOC, "{'conflict':'perm','prohibition':[" + rule("'read'", BOB, "'" + DOC + "'") + "]}");
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, DOC), "both say perm: the permission wins");

            policy(DOC, "{'conflict':'prohibit','prohibition':[" + rule("'read'", BOB, "'" + DOC + "'") + "]}");
            assertEquals(Set.of(), ops(BOB_CTX, DOC), "one says prohibit: the merged policy is void");
        }

        @Test
        void withinOnePolicyPermLetsThePermissionWin() {
            policy(DOC, "{'conflict':'perm','permission':[" + rule("'use'", BOB, "'" + DOC + "'") + "],"
                    + "'prohibition':[" + rule("'delete'", BOB, "'" + DOC + "'") + "]}");
            assertTrue(ops(BOB_CTX, DOC).contains(Operation.DELETE));
        }
    }

    // -------------------------------------------------------------- constraints

    @Nested
    class Constraints {

        private String timed(String op, Instant at) {
            return "{'permission':[{'action':['read'],'assignee':'" + BOB + "','target':'" + DOC + "',"
                    + "'constraint':[{'leftOperand':'dateTime','operator':'" + op + "',"
                    + "'rightOperand':{'@value':'" + at + "','type':'xsd:dateTime'}}]}]}";
        }

        @Test
        void aTimeWindowIsEnforcedAtEvaluation() {
            Instant now = Instant.now();
            policy(DOC, timed("lteq", now.plus(1, ChronoUnit.HOURS)));
            assertEquals(Set.of(Operation.READ), ops(BOB_CTX, DOC));
            policy(DOC, timed("lteq", now.minus(1, ChronoUnit.HOURS)));
            assertEquals(Set.of(), ops(BOB_CTX, DOC), "expired");
            policy(DOC, timed("gteq", now.plus(1, ChronoUnit.HOURS)));
            assertEquals(Set.of(), ops(BOB_CTX, DOC), "not yet");
        }

        @Test
        void aClientConstraintHoldsOnlyForThatClient() {
            policy(DOC, "{'permission':[{'action':['read'],'assignee':'" + ALICE + "','target':'" + DOC + "',"
                    + "'constraint':[{'leftOperand':'client','operator':'eq','rightOperand':'" + APP + "'}]}]}");
            assertEquals(Set.of(Operation.READ), ops(ALICE_IN_APP, DOC));
            assertEquals(Set.of(), ops(ALICE_IN_OTHER, DOC));
            assertEquals(Set.of(), ops(ALICE_CTX, DOC), "a credential naming no client cannot meet it");
        }

        @Test
        void anUnknowableConditionFailsClosedBothWays() {
            seed();
            // purpose: no request states one. A permission that needs it never applies...
            policy(DOC, "{'permission':[{'action':['read'],'assignee':'" + BOB + "','target':'" + DOC + "',"
                    + "'constraint':[{'leftOperand':'purpose','operator':'eq',"
                    + "'rightOperand':{'id':'https://purpose.example/research'}}]}]}");
            assertEquals(Set.of(), ops(BOB_CTX, DOC));
            // ...and a prohibition that needs it always does.
            policy(PIC, "{'prohibition':[{'action':['read'],'assignee':'" + ALICE + "','target':'" + PIC + "',"
                    + "'constraint':[{'leftOperand':'purpose','operator':'eq',"
                    + "'rightOperand':{'id':'https://purpose.example/marketing'}}]}]}");
            assertFalse(ops(ALICE_CTX, PIC).contains(Operation.READ));
        }

        @Test
        void aLogicalOrNeedsOneOperand() {
            policy(DOC, "{'permission':[{'action':['read'],'assignee':'" + ALICE + "','target':'" + DOC + "',"
                    + "'constraint':[{'or':[{'leftOperand':'client','operator':'eq','rightOperand':'" + APP + "'},"
                    + "{'leftOperand':'dateTime','operator':'lt','rightOperand':{'@value':'2000-01-01','type':'xsd:date'}}]}]}]}");
            assertEquals(Set.of(Operation.READ), ops(ALICE_IN_APP, DOC));
            assertEquals(Set.of(), ops(ALICE_IN_OTHER, DOC));
        }
    }

    // ------------------------------------------------------------------ create

    @Nested
    class Create {

        @Test
        void aSingleContainerTargetAdmitsCreatesDirectlyWithinIt() {
            policy(DIR, "{'permission':[" + rule("'create'", BOB, "'" + DIR + "'") + "]}");
            assertEquals(Set.of(Operation.CREATE), ops(BOB_CTX, DIR));
            assertTrue(mayCreate(BOB_CTX, DIR, "text/plain"));
            assertFalse(mayCreate(BOB_CTX, SUB, "text/plain"), "not in a container within it");
        }

        @Test
        void aCollectionAdmitsCreatesThatWouldBeMembers() {
            policy(DIR, "{'permission':[{'action':['create'],'assignee':'" + BOB + "','target':{'type':'AssetCollection',"
                    + "'source':'" + DIR + "','refinement':[{'leftOperand':'format','operator':'eq','rightOperand':'image/png'}]}}]}");
            assertTrue(ops(BOB_CTX, SUB).contains(Operation.CREATE), "something could be created here");
            assertTrue(mayCreate(BOB_CTX, SUB, "image/png"));
            assertFalse(mayCreate(BOB_CTX, SUB, "text/plain"), "the new resource must satisfy the refinement");
            assertFalse(mayCreate(BOB_CTX, PIC, "image/png"), "create is only into a container");
        }

        @Test
        void aRefinedProhibitionBlocksOnlyWhatItDescribes() {
            policy(DIR, "{'permission':[" + rule("'create'", BOB, collection(DIR)) + "],"
                    + "'prohibition':[{'action':['create'],'assignee':'" + BOB + "','target':{'type':'AssetCollection',"
                    + "'source':'" + DIR + "','refinement':[{'leftOperand':'type','operator':'eq','rightOperand':{'id':'"
                    + PLAYLIST + "'}}]}}]}");
            assertTrue(ops(BOB_CTX, DIR).contains(Operation.CREATE));
            assertTrue(mayCreate(BOB_CTX, DIR, "text/plain"));
            assertFalse(mayCreate(BOB_CTX, DIR, "text/plain", PLAYLIST));
        }
    }

    @Test
    void anEngineMemoisesItsAnswersSoEveryRecheckTakesAFreshOne() {
        policy(DOC, "{'permission':[" + rule("'read'", BOB, "'" + DOC + "'") + "]}");
        OdrlEngine e = new OdrlEngine(store);
        assertEquals(Set.of(Operation.READ), store.read(() -> e.operations(BOB_CTX, DOC)));
        policy(DOC, "{'permission':[]}");
        assertEquals(Set.of(Operation.READ), store.read(() -> e.operations(BOB_CTX, DOC)), "held for the request");
        assertEquals(Set.of(), ops(BOB_CTX, DOC), "a fresh engine sees the revocation");
    }
}
