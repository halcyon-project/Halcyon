package com.ebremer.lws.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Content negotiation and media-type helpers — {@link MediaTypes} (L3, and the H2/M2 helpers). */
class MediaTypesTest {

    @Test
    void admitsIsLenientOnAbsentOrWildcardAccept() {
        assertTrue(MediaTypes.admits(null, MediaTypes.LINKSET_JSON));
        assertTrue(MediaTypes.admits("", MediaTypes.LINKSET_JSON));
        assertTrue(MediaTypes.admits("*/*", MediaTypes.LINKSET_JSON));
        assertTrue(MediaTypes.admits("text/html, */*;q=0.1", MediaTypes.LINKSET_JSON));
    }

    @Test
    void admitsOnTheTypeFamilyOrTheExactType() {
        assertTrue(MediaTypes.admits("application/*", MediaTypes.LINKSET_JSON));
        assertTrue(MediaTypes.admits("application/linkset+json", MediaTypes.LINKSET_JSON));
        assertTrue(MediaTypes.admits("application/linkset+json; q=1", MediaTypes.LINKSET_JSON));
        assertTrue(MediaTypes.admits("text/*", MediaTypes.TURTLE));
        assertTrue(MediaTypes.admits("text/turtle", MediaTypes.TURTLE));
    }

    @Test
    void admitsRejectsASpecificIncompatibleAccept() {
        assertFalse(MediaTypes.admits("text/html", MediaTypes.LINKSET_JSON));
        assertFalse(MediaTypes.admits("application/xml", MediaTypes.LINKSET_JSON));
        // application/json is NOT application/linkset+json — a client asking for one is not asking
        // for the other.
        assertFalse(MediaTypes.admits("application/json", MediaTypes.LINKSET_JSON));
        assertFalse(MediaTypes.admits("application/json", MediaTypes.TURTLE));
        assertFalse(MediaTypes.admits("text/html", MediaTypes.TURTLE));
    }

    @Test
    void isJsonRecognisesTheStructuredSuffix() {
        assertTrue(MediaTypes.isJson("application/json"));
        assertTrue(MediaTypes.isJson("application/ld+json"));
        assertTrue(MediaTypes.isJson("application/lws+json"));
        assertTrue(MediaTypes.isJson("application/merge-patch+json"));
        assertTrue(MediaTypes.isJson("application/geo+json"));
        assertTrue(MediaTypes.isJson("application/json; charset=utf-8"), "parameters are ignored");
    }

    @Test
    void isJsonRejectsNonJson() {
        assertFalse(MediaTypes.isJson("image/tiff"));
        assertFalse(MediaTypes.isJson("text/plain"));
        assertFalse(MediaTypes.isJson("application/octet-stream"));
        assertFalse(MediaTypes.isJson(null));
    }

    @Test
    void scriptableFlagsWhatABrowserWouldExecute() {
        // The types the serving path must answer with CSP sandbox: HTML and
        // the XML family, all of which can carry script into a same-origin render.
        assertTrue(MediaTypes.scriptable("text/html"));
        assertTrue(MediaTypes.scriptable("text/html; charset=utf-8"), "parameters are ignored");
        assertTrue(MediaTypes.scriptable("application/xhtml+xml"));
        assertTrue(MediaTypes.scriptable("image/svg+xml"));
        assertTrue(MediaTypes.scriptable("text/xml"));
        assertTrue(MediaTypes.scriptable("application/xml"));
        assertTrue(MediaTypes.scriptable("application/rdf+xml"));
    }

    @Test
    void scriptableLeavesPassiveAndTextualTypesAlone() {
        assertFalse(MediaTypes.scriptable("text/plain"));
        assertFalse(MediaTypes.scriptable("text/turtle"));
        assertFalse(MediaTypes.scriptable("application/json"));
        assertFalse(MediaTypes.scriptable("application/ld+json"), "+json is not +xml");
        assertFalse(MediaTypes.scriptable("image/png"));
        assertFalse(MediaTypes.scriptable("image/tiff"));
        assertFalse(MediaTypes.scriptable("application/pdf"));
        assertFalse(MediaTypes.scriptable("application/octet-stream"));
        assertFalse(MediaTypes.scriptable(null));
    }

    @Test
    void bareStripsParameters() {
        assertEquals("application/json", MediaTypes.bare("application/json; charset=utf-8"));
        assertEquals("application/json", MediaTypes.bare("application/json"));
        assertEquals("text/turtle", MediaTypes.bare("  text/turtle ; q=1  "));
        assertNull(MediaTypes.bare(null));
    }

    @Test
    void admitsLwsJson() {
        assertTrue(MediaTypes.admitsLwsJson(null));
        assertTrue(MediaTypes.admitsLwsJson("*/*"));
        assertTrue(MediaTypes.admitsLwsJson("application/lws+json"));
        assertTrue(MediaTypes.admitsLwsJson("application/ld+json"));
        assertTrue(MediaTypes.admitsLwsJson("application/json"));
        assertFalse(MediaTypes.admitsLwsJson("text/html"));
    }

    /**
     * The storage URI is also the storage root container, so a GET on it has two honest answers.
     * lws10-core makes the description the default ("unless content negotiation requires a
     * different format"): only a client naming one of the container's formats gets the listing.
     */
    @Test
    void theStorageDescriptionUnlessAContainerFormatIsAskedForByName() {
        assertTrue(MediaTypes.prefersStorageDescription(null));
        assertTrue(MediaTypes.prefersStorageDescription(""));
        assertTrue(MediaTypes.prefersStorageDescription("*/*"));
        assertTrue(MediaTypes.prefersStorageDescription("text/html,application/xhtml+xml,*/*;q=0.8"));
        assertTrue(MediaTypes.prefersStorageDescription("application/cid"));
        assertTrue(MediaTypes.prefersStorageDescription(
                "application/cid, application/lws+cid;q=0.9, application/ld+json;q=0.8, application/json;q=0.7"));
        assertTrue(MediaTypes.prefersStorageDescription("application/lws+cid"));
        assertTrue(MediaTypes.prefersStorageDescription(
                "application/lws+cid, application/lws+json;q=0.5"));
        assertFalse(MediaTypes.prefersStorageDescription("application/lws+json"));
        assertFalse(MediaTypes.prefersStorageDescription("application/ld+json"));
        assertFalse(MediaTypes.prefersStorageDescription("application/json"));
        assertFalse(MediaTypes.prefersStorageDescription("text/turtle"));
        assertFalse(MediaTypes.prefersStorageDescription("application/n-triples"));
        assertFalse(MediaTypes.prefersStorageDescription(
                "text/turtle; profile=\"https://www.w3.org/ns/lws/v1\""));
        assertFalse(MediaTypes.prefersStorageDescription(
                "application/ld+json; profile=\"https://www.w3.org/ns/lws/v1\""));
    }

    /** w3c/lws-protocol#306: CID 1.0's media type; the earlier drafts' name to a client that asks. */
    @Test
    void theDescriptionIsLabelledCidUnlessAnotherFormIsAskedForByName() {
        assertEquals(MediaTypes.CID, MediaTypes.negotiateDescription(null));
        assertEquals(MediaTypes.CID, MediaTypes.negotiateDescription("*/*"));
        assertEquals(MediaTypes.CID, MediaTypes.negotiateDescription("application/cid"));
        assertEquals(MediaTypes.CID, MediaTypes.negotiateDescription(
                "application/cid, application/lws+cid;q=0.9, application/ld+json;q=0.8"));
        assertEquals(MediaTypes.LWS_CID, MediaTypes.negotiateDescription("application/lws+cid"));
        assertEquals(MediaTypes.LWS_CID, MediaTypes.negotiateDescription(
                "application/lws+cid, application/ld+json;q=0.9, application/json;q=0.8"));
        assertEquals(MediaTypes.LWS_JSON, MediaTypes.negotiateDescription("application/lws+json"));
        assertEquals(MediaTypes.LD_JSON, MediaTypes.negotiateDescription("application/ld+json"));
        assertEquals(MediaTypes.JSON, MediaTypes.negotiateDescription("application/json"));
    }

    @Test
    void theDescriptionIsOfferedInEveryFormItIsSerializableAs() {
        assertTrue(MediaTypes.admitsStorageDescription(null));
        assertTrue(MediaTypes.admitsStorageDescription("application/cid"));
        assertTrue(MediaTypes.admitsStorageDescription("application/lws+cid"));
        assertTrue(MediaTypes.admitsStorageDescription("application/lws+json"));
        assertTrue(MediaTypes.admitsStorageDescription("text/turtle"));
        assertFalse(MediaTypes.admitsStorageDescription("image/png"),
                "a client that will take none of them gets a 406, not a mislabelled body");
    }
}
