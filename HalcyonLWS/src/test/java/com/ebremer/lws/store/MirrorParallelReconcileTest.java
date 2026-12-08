package com.ebremer.lws.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ebremer.lws.config.LwsStorageConfig;
import com.ebremer.lws.config.NamingPolicyType;
import com.ebremer.lws.vocab.LWSX;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A reconcile pass that hashes several files at once ({@code :LWSReconcileThreads}) registers
 * exactly what a one-by-one pass does: every file, each with the entity tag of its own content, a
 * sequence number of its own, and the configured owner — and a second pass finds nothing to do.
 *
 * <p>Over a real temp-dir mirror and real (temp) TDB2 stores, as {@code MirrorAuxiliaryNamesTest}: one
 * store reconciled sequentially, one with four threads, over the same files.
 */
class MirrorParallelReconcileTest {

    private static final String SITE = "https://localhost:8888";
    private static final String ROOT = SITE + "/images/tcga/";
    private static final String OWNER = "https://alice.example/#me";
    private static final int FILES = 48;

    private Path dir;
    private Path disk;
    private LwsStorageConfig cfg;
    private MirrorContentStore mirror;
    private final Map<String, byte[]> contents = new HashMap<>();
    private final List<LwsStore> stores = new java.util.ArrayList<>();

    @BeforeEach
    void open() throws Exception {
        dir = Files.createTempDirectory("mirror-parallel");
        disk = dir.resolve("content");
        Files.createDirectories(disk);
        cfg = new LwsStorageConfig("/images/tcga", disk, NamingPolicyType.SLUG, SITE);
        mirror = new MirrorContentStore(disk);
        Random random = new Random(20261208L);
        for (int i = 0; i < FILES; i++) {
            // Six folders, one nested, and sizes from a few bytes to a few hundred KiB, so the
            // workers overlap and finish out of order.
            String folder = switch (i % 6) {
                case 0 -> "brca";
                case 1 -> "luad";
                case 2 -> "luad/frozen";
                case 3 -> "gbm";
                case 4 -> "ov";
                default -> "";
            };
            byte[] b = new byte[random.nextInt(400 * 1024) + 3];
            random.nextBytes(b);
            String rel = (folder.isEmpty() ? "" : folder + "/") + "slide-" + i + ".bin";
            Path p = disk.resolve(rel);
            Files.createDirectories(p.getParent());
            Files.write(p, b);
            contents.put(rel, b);
        }
    }

    @AfterEach
    void close() {
        for (LwsStore s : stores) {
            try {
                s.raw().close();
            } catch (RuntimeException ignore) {
                // best effort
            }
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (Exception ignore) {
            // a leftover temp dir is harmless
        }
    }

    @Test
    void fourAtOnceRegistersWhatOneAtATimeDoes() throws Exception {
        LwsStore one = newStore("one");
        LwsStore four = newStore("four");
        new MirrorReconciler(one, cfg, mirror, mirror, OWNER, 1).reconcile();
        new MirrorReconciler(four, cfg, mirror, mirror, OWNER, 4).reconcile();

        Map<String, String> sequential = etags(one);
        Map<String, String> parallel = etags(four);
        assertEquals(FILES + 5, parallel.size(), "every file, plus brca/, luad/, luad/frozen/, gbm/ and ov/");
        assertEquals(sequential, parallel, "the same resources with the same entity tags");
    }

    @Test
    void everyFileCarriesItsOwnHashSequenceNumberAndOwner() throws Exception {
        LwsStore four = newStore("four");
        new MirrorReconciler(four, cfg, mirror, mirror, OWNER, 4).reconcile();

        Set<Long> seqs = new HashSet<>();
        for (var en : contents.entrySet()) {
            LwsResource r = four.read(() -> new ResourceRegistry(four, cfg).find(ROOT + en.getKey()))
                    .orElse(null);
            assertNotNull(r, en.getKey() + " is adopted");
            assertEquals(ResourceRegistry.dataEtag(sha256(en.getValue()), r.mediaType(), en.getValue().length),
                    r.etag(), en.getKey() + "'s entity tag is its own content's");
            assertEquals(OWNER, r.ownedBy());
            assertEquals(OWNER, r.createdBy());
            assertTrue(seqs.add(r.seq()), "sequence number " + r.seq() + " is given out once");
        }
    }

    @Test
    void aSecondParallelPassFindsNothingToDo() throws Exception {
        LwsStore four = newStore("four");
        new MirrorReconciler(four, cfg, mirror, mirror, OWNER, 4).reconcile();
        Map<String, String> first = etags(four);
        new MirrorReconciler(four, cfg, mirror, mirror, OWNER, 4).reconcile();
        assertEquals(first, etags(four));
    }

    @Test
    void aChangedFileIsReadoptedByAParallelPass() throws Exception {
        LwsStore four = newStore("four");
        new MirrorReconciler(four, cfg, mirror, mirror, OWNER, 4).reconcile();
        String rel = "luad/frozen/slide-2.bin";
        byte[] edited = "a different slide".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(disk.resolve(rel), edited);
        new MirrorReconciler(four, cfg, mirror, mirror, OWNER, 4).reconcile();

        LwsResource r = four.read(() -> new ResourceRegistry(four, cfg).find(ROOT + rel)).orElseThrow();
        assertEquals(ResourceRegistry.dataEtag(sha256(edited), r.mediaType(), edited.length), r.etag());
    }

    // --- fixtures -------------------------------------------------------------------------

    private LwsStore newStore(String name) throws Exception {
        Constructor<LwsStore> ctor = LwsStore.class.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);
        LwsStore s = ctor.newInstance(dir.resolve("tdb2-" + name).toString());
        s.write(() -> new ResourceRegistry(s, cfg).seedRoot());
        stores.add(s);
        return s;
    }

    /** Every registered resource but the root, by URI, with its entity tag. */
    private Map<String, String> etags(LwsStore s) {
        return s.read(() -> {
            Map<String, String> out = new HashMap<>();
            ResourceRegistry reg = new ResourceRegistry(s, cfg);
            for (var it = s.system().listSubjectsWithProperty(LWSX.storage); it.hasNext();) {
                String uri = it.next().getURI();
                if (!uri.equals(cfg.storageRootUri())) {
                    out.put(uri, reg.find(uri).map(LwsResource::etag).orElse(null));
                }
            }
            return out;
        });
    }

    private static String sha256(byte[] b) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }
}
