package com.ebremer.lws.store;

import com.ebremer.lws.config.LwsSettings;
import com.ebremer.lws.config.LwsStorageConfig;
import com.ebremer.lws.scan.LwsMetadataScanner;
import com.ebremer.lws.vocab.LWSX;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reconciles the {@link MirrorContentStore}'s TDB2 index with the real filesystem, which for that
 * storage is the source of truth. A file dropped straight onto disk is <em>adopted</em> (registered
 * with its metadata, and any missing container above it created) exactly as if it had been PUT; a
 * file removed from disk is <em>de-registered</em>; a file whose size changed is re-adopted.
 *
 * <p>This is the periodic safety net; a real-time watcher gives immediacy. It replaces the orphan
 * sweep for the mirror storage — where a "stray" file is not garbage to reap but content to adopt.
 *
 * <p>Small write transactions throughout (one per resource): the single TDB2 writer serves both
 * storages, and hashing a file to compute its entity tag is done outside any transaction.
 *
 * <p>So a pass sees the disk and the index at different moments, and the server changes both in
 * between — above all when a client moves a resource, which renames its file or directory and
 * rewrites its URI in one write transaction ({@code MoveHandler.write}). A pass that walked the disk
 * before such a move and read the index after it would find the resource gone from where the index
 * now puts it, and an unknown file where it was; acting on that would de-register the moved resource
 * and adopt it afresh at its old place, losing its types, links, access control and owner. Hence
 * every change a pass makes checks again, inside its own write transaction, the disk and the index
 * fact it acts on: a resource is de-registered only if it is still registered and still absent from
 * disk, and adopted only if it is still unregistered and still on disk. The single TDB2 writer
 * orders that check before the move's transaction or after its commit, never between, and a move
 * renames on disk only inside its transaction; so whichever it sees, the disk and the index agree,
 * and the pass leaves the moved resource alone.
 */
public final class MirrorReconciler {

    private static final Logger LOG = LoggerFactory.getLogger(MirrorReconciler.class);
    private static final String TMP_PREFIX = ".tmp-";
    private static final org.apache.jena.rdf.model.Property SIZE =
            ResourceFactory.createProperty("https://schema.org/size");

    private final LwsStore store;
    private final LwsStorageConfig cfg;
    private final MirrorContentStore mirror;
    private final ContentStore content;
    private final String base;      // cfg.baseUri() + "/"
    private final String owner;     // adopted resources' owner, or null to inherit the parent's policy
    private final int threads;      // files hashed at once by one pass; 1 = one after another

    /** The periodic and startup pass: owner and hashing threads from {@code settings.ttl}. */
    public MirrorReconciler(LwsStore store, LwsStorageConfig cfg, MirrorContentStore mirror,
            ContentStore content) {
        this(store, cfg, mirror, content, LwsSettings.get().owner(), LwsSettings.get().reconcileThreads());
    }

    /** @param owner the CID URL adopted resources are created and owned by, or null */
    public MirrorReconciler(LwsStore store, LwsStorageConfig cfg, MirrorContentStore mirror,
            ContentStore content, String owner) {
        this(store, cfg, mirror, content, owner, 1);
    }

    /**
     * @param owner   the CID URL adopted resources are created and owned by, or null
     * @param threads how many files to hash at once (see {@code adoptAll}); below 1 means 1
     */
    public MirrorReconciler(LwsStore store, LwsStorageConfig cfg, MirrorContentStore mirror,
            ContentStore content, String owner, int threads) {
        this.store = store;
        this.cfg = cfg;
        this.mirror = mirror;
        this.content = content;
        this.base = cfg.baseUri() + "/";
        this.owner = owner;
        this.threads = Math.max(1, threads);
    }

    /** A registered mirror resource, keyed by its storage key (its path under the mount). */
    record Idx(String uri, String key, boolean container, long size, long mtime,
            String mediaType) {
    }

    record FileInfo(long size, Instant mtime) {
    }

    /** What one pass found: the index entries gone from disk, and the directories and files on it. */
    record Survey(List<Idx> gone, List<String> dirs, Map<String, FileInfo> files,
            Map<String, Idx> index) {
    }

    public void reconcile() {
        Survey s = survey();
        if (s != null) {
            apply(s);
        }
    }

    /**
     * Walk the disk, then read the index, and say what differs. Changes nothing. {@code null} when
     * the main tree is not there, or could not be walked whole: a half-seen tree must not drive
     * de-registrations.
     */
    Survey survey() {
        if (!Files.isDirectory(mirror.root())) {
            return null;
        }
        MountTable table = mirror.mounts();

        Set<String> diskDirSet = new java.util.LinkedHashSet<>();
        Map<String, FileInfo> diskFiles = new HashMap<>();
        // Mount prefixes whose disk is UNAVAILABLE this pass. An offline disk is
        // not deleted content: everything under such a prefix is exempt from
        // de-registration and simply reappears when the disk does.
        List<String> offline = new ArrayList<>();

        for (MountTable.WalkRoot wr : table.walkRoots()) {
            Path root = wr.root();
            boolean isMain = wr.prefix().isEmpty();
            if (!Files.isDirectory(root)) {
                if (!isMain) {
                    offline.add(wr.prefix());
                    LOG.warn("reconcile: mount {} at {} is unavailable — leaving its subtree registered",
                            wr.prefix(), root);
                }
                continue;
            }
            if (!isMain) {
                // The mount's own directory IS the sub-container at its prefix
                // (no directory for it exists under the main root), and a deep
                // mount's ancestors may exist on no disk at all — synthesize
                // them so the adoption pass has a parent chain to hang off.
                String p = wr.prefix();
                for (int i = p.indexOf('/'); i >= 0; i = p.indexOf('/', i + 1)) {
                    diskDirSet.add(p.substring(0, i));
                }
                diskDirSet.add(p);
            }
            try (var walk = Files.walk(root)) {
                for (Path p : (Iterable<Path>) walk::iterator) {
                    if (p.equals(root)) {
                        continue;
                    }
                    String name = p.getFileName().toString();
                    if (name.startsWith(TMP_PREFIX)) {
                        continue;
                    }
                    String key = wr.keyOf(root.relativize(p).toString().replace('\\', '/'));
                    if (!table.ownerPrefix(key).equals(wr.prefix())) {
                        continue;   // shadowed: another (deeper) mount owns this key
                    }
                    if (Files.isDirectory(p)) {
                        diskDirSet.add(key);    // a container's URI ends in a slash: always its own
                    } else if (Files.isRegularFile(p) && LwsStorageConfig.namesOwnResource(key, false)) {
                        // Only a file whose URI answers with the file itself is adopted. One named like
                        // an auxiliary resource (a sidecar "scan.svs.meta") or a reserved endpoint stays
                        // on disk, unpublished: adopted, it would be listed but unreachable, and its
                        // description would land in the named graph that is its primary's linkset.
                        // An entry an earlier build adopted for such a file is left as it is — the file
                        // is still on disk, so apply() spares it, and removing it would drop that graph.
                        diskFiles.put(key, new FileInfo(Files.size(p), Files.getLastModifiedTime(p).toInstant()));
                    }
                }
            } catch (IOException e) {
                LOG.warn("reconcile: walking {} failed", root, e);
                if (isMain) {
                    return null;    // a half-seen main tree must not drive de-registrations
                }
                offline.add(wr.prefix());   // half-walked mount: treat as unavailable
            }
        }
        List<String> diskDirs = new ArrayList<>(diskDirSet);

        Set<String> diskPaths = new HashSet<>(diskDirs);
        diskPaths.addAll(diskFiles.keySet());

        Map<String, Idx> index = store.read(this::readIndex);

        // 1. De-register anything the index has but disk does not — deepest first, so a container is
        //    removed only after its (already-gone) members. Keys under an offline mount are spared.
        List<Idx> gone = new ArrayList<>();
        for (Idx e : index.values()) {
            if (!diskPaths.contains(e.key()) && !underAny(offline, e.key())) {
                gone.add(e);
            }
        }
        gone.sort(Comparator.comparingInt((Idx e) -> depth(e.key())).reversed());
        diskDirs.sort(Comparator.comparingInt(MirrorReconciler::depth));
        return new Survey(gone, diskDirs, diskFiles, index);
    }

    /**
     * Act on what {@link #survey} found, each change re-checked against the disk and the index in
     * its own write transaction (see the class note), so a survey that has gone stale changes nothing
     * it should not.
     */
    void apply(Survey s) {
        Map<String, Idx> index = s.index();
        // 1. De-register what is gone from disk, deepest first.
        for (Idx e : s.gone()) {
            boolean removed = store.write(() -> {
                ResourceRegistry reg = new ResourceRegistry(store, cfg);
                if (!reg.exists(e.uri()) || Files.exists(mirror.pathFor(e.key(), null))) {
                    return false;   // moved, re-created, or back on disk since the survey
                }
                reg.remove(e.uri());
                com.ebremer.lws.authz.AccessControl.purge(store, e.uri());
                return true;
            });
            if (removed) {
                LOG.info("reconcile: de-registered {} (gone from disk)", e.uri());
            }
        }

        // 2. Adopt directories as containers — shallowest first, so a parent exists before its child.
        for (String rel : s.dirs()) {
            if (!index.containsKey(rel)) {
                adoptContainer(rel);
            }
        }

        // 3. Adopt new files, and re-adopt any that changed on disk. Change is size OR mtime: a
        //    same-size overwrite (an in-place edit that keeps the byte count) bumps the mtime but not
        //    the size, so the size-only check alone would silently miss it on this periodic pass —
        //    only the real-time watcher's modify event would have caught it. mtime closes that gap.
        List<Runnable> adoptions = new ArrayList<>();
        for (var en : s.files().entrySet()) {
            String rel = en.getKey();
            FileInfo fi = en.getValue();
            long diskMtime = fi.mtime().toEpochMilli();
            Idx idx = index.get(rel);
            if (idx == null) {
                adoptions.add(() -> adoptFile(rel, fi, false));
            } else if (idx.mtime() == 0L && idx.size() == fi.size()) {
                // Grandfather an entry adopted before mtime was tracked: same size as the size-only
                // check already trusted, so stamp its mtime once instead of re-hashing the whole tree.
                stampMtimeOnly(rel, diskMtime);
            } else if (idx.size() != fi.size() || idx.mtime() != diskMtime) {
                adoptions.add(() -> adoptFile(rel, fi, true));
            } else if (typeUpgradeable(idx.mediaType(), rel)) {
                // Adopted before the name→type mapping existed, so the record says
                // application/octet-stream for a format the name identifies
                // (.svs → image/tiff). Re-adopt once to correct the record — the
                // disk is the source of truth in this storage, and the type is a
                // fact about the file. The fresh type/etag flow to listings and
                // every media-type-driven consumer downstream.
                adoptions.add(() -> adoptFile(rel, fi, true));
            }
        }
        adoptAll(adoptions);
    }

    /**
     * Run the file adoptions — each hashes one whole file, then registers it in its own write
     * transaction — {@code threads} at a time.
     *
     * <p>Hashing is a pass's whole cost, and the files are read independently, so on a volume that
     * serves several readers faster than one, N at once go up to N times as fast. Nothing else
     * changes: the registrations still queue for TDB2's single writer, and each still re-checks the
     * disk and the index inside its own transaction (the class note), so the outcome is the one a
     * one-by-one pass would reach. Directories were adopted before any file, so every parent is there.
     *
     * <p>The workers are never interrupted. An interrupt landing in TDB2's file I/O closes the
     * dataset's channel for every thread, so a failure, or the pass's own thread being interrupted
     * (shutdown), only stops new files from starting; the ones in hand finish. The first failure is
     * rethrown once the workers are done, as it would have ended a sequential pass.
     */
    private void adoptAll(List<Runnable> adoptions) {
        if (threads <= 1 || adoptions.size() <= 1) {
            adoptions.forEach(Runnable::run);
            return;
        }
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<RuntimeException> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                Math.min(threads, adoptions.size()), r -> {
                    Thread t = new Thread(r, "lws-reconcile-" + cfg.urlPath() + "-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        for (Runnable adoption : adoptions) {
            pool.execute(() -> {
                if (stop.get()) {
                    return;
                }
                try {
                    adoption.run();
                } catch (RuntimeException e) {
                    if (failure.compareAndSet(null, e)) {
                        stop.set(true);
                    }
                }
            });
        }
        pool.shutdown();    // no new work; the queue drains (or is skipped once stop is set)
        try {
            while (!pool.awaitTermination(1, java.util.concurrent.TimeUnit.MINUTES)) {
                // a pass over a large tree takes hours: keep waiting
            }
        } catch (InterruptedException e) {
            stop.set(true);     // start no more; the files in hand finish on their own
            Thread.currentThread().interrupt();
            return;
        }
        RuntimeException e = failure.get();
        if (e != null) {
            throw e;
        }
    }

    /** A recorded opaque type, for a file name the format map now identifies. */
    private static boolean typeUpgradeable(String recorded, String rel) {
        if (recorded != null && !recorded.isBlank()
                && !"application/octet-stream".equalsIgnoreCase(recorded)) {
            return false;
        }
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        return com.ebremer.lws.scan.MediaTypeFormats.mediaTypeForName(name) != null;
    }

    /** Record a grandfathered entry's disk mtime without a full re-adopt (its size already matched). */
    private void stampMtimeOnly(String rel, long mtimeMillis) {
        String uri = base + rel;
        store.write(() -> {
            ResourceRegistry reg = registry();
            if (reg.exists(uri)) {
                reg.stampSourceMtime(uri, mtimeMillis);
            }
        });
    }

    private Map<String, Idx> readIndex() {
        Map<String, Idx> out = new HashMap<>();
        Model sys = store.system();
        Resource rootRes = ResourceFactory.createResource(cfg.storageRootUri());
        for (var it = sys.listSubjectsWithProperty(LWSX.storage, rootRes); it.hasNext();) {
            Resource s = it.next();
            String uri = s.getURI();
            if (uri.equals(cfg.storageRootUri())) {
                continue;                                   // the root is managed by seedRoot, never adopted
            }
            // The canonical mirror key is the URI's path, not whatever storage key happens to be
            // recorded — a resource carried over from the old sharded layout has a UUID key that no
            // longer names anything on disk, and comparing its URI path is what lets it be dropped.
            String key = uriToKey(uri);
            Model g = store.raw().getNamedModel(uri);
            boolean container = g.contains(s,
                    org.apache.jena.vocabulary.RDF.type, com.ebremer.lws.vocab.LWS.Container);
            long size = 0;
            var sizeStmt = g.getProperty(s, SIZE);
            if (sizeStmt != null && sizeStmt.getObject().isLiteral()) {
                try {
                    size = sizeStmt.getLong();
                } catch (RuntimeException ignore) {
                    // leave 0
                }
            }
            // The disk mtime we last adopted at lives in the system graph (never served), not in the
            // client-visible metadata — see LWSX.sourceMtime. 0 means "never stamped" (a pre-mtime
            // entry), which the reconcile grandfathers rather than blindly re-adopting.
            long mtime = 0;
            var mtimeStmt = sys.getProperty(s, LWSX.sourceMtime);
            if (mtimeStmt != null && mtimeStmt.getObject().isLiteral()) {
                try {
                    mtime = mtimeStmt.getLong();
                } catch (RuntimeException ignore) {
                    // leave 0
                }
            }
            String mediaType = null;
            var mtypeStmt = g.getProperty(s, com.ebremer.lws.vocab.Terms.format);
            if (mtypeStmt == null) {
                // A resource last written before w3c/lws-protocol#219 renamed the term.
                mtypeStmt = g.getProperty(s, com.ebremer.lws.vocab.Terms.legacyMediaType);
            }
            if (mtypeStmt != null && mtypeStmt.getObject().isLiteral()) {
                mediaType = mtypeStmt.getString();
            }
            out.put(key, new Idx(uri, key, container, size, mtime, mediaType));
        }
        return out;
    }

    /** A resource's key: its URI path under the mount, trailing slash stripped. */
    private String uriToKey(String uri) {
        String rel = uri.startsWith(base) ? uri.substring(base.length()) : uri;
        return rel.endsWith("/") ? rel.substring(0, rel.length() - 1) : rel;
    }

    private void adoptContainer(String rel) {
        String uri = base + rel + "/";
        String parentUri = parentUriOf(rel);
        boolean adopted = store.write(() -> {
            ResourceRegistry reg = registry();
            if (reg.exists(uri) || !reg.exists(parentUri)) {
                return false;                               // already there, or parent not ready this pass
            }
            if (!Files.isDirectory(mirror.pathFor(rel, null))) {
                return false;                               // gone (or moved away) since the survey
            }
            LwsResource c = new LwsResource(uri, ResourceType.CONTAINER, List.of(), null, 0,
                    Instant.now(), ResourceRegistry.containerEtag(0), rel, null, parentUri,
                    reg.nextSeq(), owner, owner, null);
            reg.create(c, null);
            return true;
        });
        if (adopted) {
            LOG.info("reconcile: adopted container {}", uri);
        }
    }

    private void adoptFile(String rel, FileInfo fi, boolean replace) {
        String uri = base + rel;
        String parentUri = parentUriOf(rel);
        String ext = extOf(rel);
        String mediaType = mediaTypeOf(rel);

        // Hash the file outside any transaction (it is the request's — here the sweep's — real cost).
        String sha256;
        try (InputStream in = Files.newInputStream(mirror.pathFor(rel, null))) {
            sha256 = hash(in);
        } catch (IOException e) {
            LOG.debug("reconcile: could not read {} to adopt it: {}", rel, e.toString());
            return;
        }

        long mtimeMillis = fi.mtime().toEpochMilli();
        LwsResource created = store.write(() -> {
            ResourceRegistry reg = registry();
            if (!Files.isRegularFile(mirror.pathFor(rel, null))) {
                return null;                                // gone (or moved away) since it was hashed
            }
            String etag = ResourceRegistry.dataEtag(sha256, mediaType, fi.size());
            if (replace && reg.exists(uri)) {
                LwsResource cur = reg.find(uri).orElse(null);
                if (cur == null) {
                    return null;
                }
                LwsResource r = new LwsResource(uri, ResourceType.DATA_RESOURCE, cur.extraTypes(),
                        mediaType, fi.size(), fi.mtime(), etag, rel, ext, cur.parent(), cur.seq(),
                        cur.createdBy(), cur.ownedBy(), sha256);
                reg.replaceContent(r);
                reg.stampSourceMtime(uri, mtimeMillis);
                return reg.find(uri).orElse(null);
            }
            if (reg.exists(uri) || !reg.exists(parentUri)) {
                return null;                                // race, or parent not ready
            }
            LwsResource r = new LwsResource(uri, ResourceType.DATA_RESOURCE, List.of(), mediaType,
                    fi.size(), fi.mtime(), etag, rel, ext, parentUri, reg.nextSeq(), owner, owner, sha256);
            reg.create(r, null);
            reg.stampSourceMtime(uri, mtimeMillis);
            return reg.find(uri).orElse(null);
        });

        if (created != null) {
            LOG.info("reconcile: {} {}", replace ? "re-adopted" : "adopted", uri);
            LwsMetadataScanner.enrichAsync(store, cfg, content, created);
        }
    }

    // --- helpers ------------------------------------------------------------

    /** Whether {@code key} sits at or under any of the given mount prefixes. */
    private static boolean underAny(List<String> prefixes, String key) {
        for (String p : prefixes) {
            if (key.equals(p) || (key.length() > p.length()
                    && key.startsWith(p) && key.charAt(p.length()) == '/')) {
                return true;
            }
        }
        return false;
    }

    private ResourceRegistry registry() {
        return new ResourceRegistry(store, cfg);
    }

    /** The URI of the container holding {@code rel}: its parent path, or the storage root. */
    private String parentUriOf(String rel) {
        int slash = rel.lastIndexOf('/');
        return slash < 0 ? cfg.storageRootUri() : base + rel.substring(0, slash) + "/";
    }

    private static int depth(String rel) {
        int d = 1;
        for (int i = 0; i < rel.length(); i++) {
            if (rel.charAt(i) == '/') {
                d++;
            }
        }
        return d;
    }

    private static String extOf(String rel) {
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return (dot <= 0 || name.length() - dot > 16) ? "" : name.substring(dot).toLowerCase(Locale.ROOT);
    }

    /** A media type from the filename, cross-platform (no OS registry lookup); octet-stream otherwise. */
    private static String mediaTypeOf(String rel) {
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        // The specialist formats first: URLConnection has never heard of .svs or
        // .ndpi, and adopting a whole-slide image as application/octet-stream
        // starves every media-type-driven consumer downstream.
        String known = com.ebremer.lws.scan.MediaTypeFormats.mediaTypeForName(name);
        if (known != null) {
            return known;
        }
        String guess = URLConnection.guessContentTypeFromName(name);
        return guess != null ? guess : "application/octet-stream";
    }

    private static String hash(InputStream in) throws IOException {
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            sha.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(sha.digest());
    }
}
