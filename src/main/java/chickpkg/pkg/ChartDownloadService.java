package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.util.AtomicFiles;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * On-demand protocol v1 chart download & append-diff coordinator extracted from {@link PackageService}.
 * Download order: local chart index, stored subscription indexes (lazy song-unit install),
 * legacy IPFS hints, then not-found. Also serves the lock-free read-only chart lookup.
 */
public final class ChartDownloadService {
    private static final long MAX_CHART_BYTES = 16L * 1024 * 1024;
    public static final int MAX_RESOLVE_CANDIDATES = 32;
    private static final long TRANSIENT_RETRY_MS = 15L;
    private static final int MAX_CONFIG_CACHE_ENTRIES = 16;
    private static final int MAX_STATE_CACHE_ENTRIES = 16;
    private static final int MAX_INDEX_CACHE_ENTRIES = 256;
    private static final int MAX_CHART_HASH_CACHE_ENTRIES = 4096;

    public record CacheStats(long configHits, long configMisses, long stateHits, long stateMisses,
            long indexHits, long indexMisses, long chartHashHits, long chartHashMisses) {}

    private record FileStamp(FileTime modified, long size, Object key) {}
    private record StampedValue<T>(FileStamp stamp, T value) {}
    private record ChartHashes(String sha256, String md5) {}
    private record AppendCommitResult(List<Path> charts, List<Path> matchedCharts) {}

    private static final class BoundedCache<K, V> {
        private final LinkedHashMap<K, V> map;

        BoundedCache(int maxEntries) {
            this.map = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                    return size() > maxEntries;
                }
            };
        }

        synchronized V get(K key) {
            return map.get(key);
        }

        synchronized void put(K key, V value) {
            map.put(key, value);
        }

        synchronized void remove(K key) {
            map.remove(key);
        }
    }

    private final PackageService service;
    private final Path dataDir;
    private final Path gameBaseDir;
    private final ChickPkgManifest.Limits limits;
    private final BoundedCache<Path, StampedValue<ChickPkgConfig>> configCache =
            new BoundedCache<>(MAX_CONFIG_CACHE_ENTRIES);
    private final BoundedCache<Path, StampedValue<ChickPkgConfig.State>> stateCache =
            new BoundedCache<>(MAX_STATE_CACHE_ENTRIES);
    private final BoundedCache<Path, StampedValue<PackageIndexStore.StoredIndex>> indexCache =
            new BoundedCache<>(MAX_INDEX_CACHE_ENTRIES);
    private final BoundedCache<Path, StampedValue<ChartHashes>> chartHashCache =
            new BoundedCache<>(MAX_CHART_HASH_CACHE_ENTRIES);
    private final AtomicLong configHits = new AtomicLong();
    private final AtomicLong configMisses = new AtomicLong();
    private final AtomicLong stateHits = new AtomicLong();
    private final AtomicLong stateMisses = new AtomicLong();
    private final AtomicLong indexHits = new AtomicLong();
    private final AtomicLong indexMisses = new AtomicLong();
    private final AtomicLong chartHashHits = new AtomicLong();
    private final AtomicLong chartHashMisses = new AtomicLong();

    ChartDownloadService(PackageService service, Path dataDir, Path gameBaseDir, ChickPkgManifest.Limits limits) {
        this.service = service;
        this.dataDir = dataDir;
        this.gameBaseDir = gameBaseDir;
        this.limits = limits;
    }

    /** Lookup-only instance: never opens Kubo, takes the data lock, recovers the WAL or writes. */
    public static ChartDownloadService readOnly(Path dataDir, Path gameBaseDir) {
        return new ChartDownloadService(null, dataDir.toAbsolutePath().normalize(),
                gameBaseDir.toAbsolutePath().normalize(), ChickPkgManifest.Limits.DEFAULT);
    }

    public CacheStats cacheStats() {
        return new CacheStats(
                configHits.get(), configMisses.get(),
                stateHits.get(), stateMisses.get(),
                indexHits.get(), indexMisses.get(),
                chartHashHits.get(), chartHashMisses.get());
    }

    /** The write lock stayed held by another operation for the whole download backoff window. */
    public static final class DataLockBusyException extends IOException {
        DataLockBusyException(String message, Throwable cause) { super(message, cause); }
    }

    public record Candidate(String packageId, String relativePath, String kind, String rootCid,
            boolean signed, boolean stale) {
        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("packageId", packageId);
            m.put("relativePath", relativePath);
            m.put("kind", kind);
            if (rootCid != null && !rootCid.isBlank()) m.put("rootCid", rootCid);
            m.put("signed", signed);
            m.put("stale", stale);
            return m;
        }
    }

    public record Resolution(String status, List<Candidate> candidates, boolean truncated) {
        static final Resolution STALE_LOCAL = new Resolution("stale_local", List.of(), false);

        public Resolution {
            candidates = List.copyOf(candidates);
        }

        /** Keeps the first {@code max} candidates, marking the result truncated when any are dropped. */
        public Resolution limit(int max) {
            if (candidates.size() <= max) return this;
            return new Resolution(status, candidates.subList(0, Math.max(0, max)), true);
        }

        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("candidates", candidates.stream().map(Candidate::toMap).toList());
            if (truncated) m.put("truncated", true);
            return m;
        }
    }

    private record ChartSource(String ipfsHint, String appendIpfsHint, List<String> parentMd5) {
        boolean isEmpty() {
            return (ipfsHint == null || ipfsHint.isBlank()) && (appendIpfsHint == null || appendIpfsHint.isBlank());
        }
    }

    private record IndexMatch(PackageIndexStore.StoredIndex stored, ChickPkgIndex.ChartEntry chart,
            ChickPkgConfig.State.PackageRecord record) {}

    /** Validates a hex hash parameter; blank means absent. */
    public static String normalizeHash(String value, int hexLength, String field) {
        if (value == null || value.isBlank()) return null;
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.length() != hexLength || !v.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')))
            throw new IllegalArgumentException(field + " must be " + hexLength + " hex characters");
        return v;
    }

    private static String lower(String hash) {
        return hash == null || hash.isBlank() ? null : hash.trim().toLowerCase(Locale.ROOT);
    }

    private static FileStamp statRegularFile(Path file) throws IOException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (!attrs.isRegularFile() || attrs.lastModifiedTime() == null) return null;
        return new FileStamp(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey());
    }

    private ChickPkgConfig loadConfigCached() throws IOException {
        Path toml = dataDir.resolve("config.toml").toAbsolutePath().normalize();
        FileStamp tomlStamp = statRegularFile(toml);
        if (tomlStamp != null) {
            var cached = configCache.get(toml);
            if (cached != null && cached.stamp().equals(tomlStamp)) {
                configHits.incrementAndGet();
                return cached.value();
            }
            configMisses.incrementAndGet();
            ChickPkgConfig loaded = ChickPkgConfig.load(dataDir);
            if (tomlStamp.equals(statRegularFile(toml))) {
                configCache.put(toml, new StampedValue<>(tomlStamp, loaded));
            }
            return loaded;
        }
        configCache.remove(toml);

        Path json = dataDir.resolve("config.json").toAbsolutePath().normalize();
        FileStamp jsonStamp = statRegularFile(json);
        if (jsonStamp != null) {
            var cached = configCache.get(json);
            if (cached != null && cached.stamp().equals(jsonStamp)) {
                configHits.incrementAndGet();
                return cached.value();
            }
            configMisses.incrementAndGet();
            ChickPkgConfig loaded = ChickPkgConfig.load(dataDir);
            if (jsonStamp.equals(statRegularFile(json))) {
                configCache.put(json, new StampedValue<>(jsonStamp, loaded));
            }
            return loaded;
        }
        configCache.remove(json);
        return new ChickPkgConfig();
    }

    private ChickPkgConfig.State loadStateSnapshotCached() throws IOException {
        Path file = dataDir.resolve("state.json").toAbsolutePath().normalize();
        FileStamp stamp = statRegularFile(file);
        if (stamp == null) {
            stateCache.remove(file);
            return new ChickPkgConfig.State();
        }
        var cached = stateCache.get(file);
        if (cached != null && cached.stamp().equals(stamp)) {
            stateHits.incrementAndGet();
            return cached.value();
        }
        stateMisses.incrementAndGet();
        ChickPkgConfig.State loaded = ChickPkgConfig.State.loadSnapshot(dataDir);
        if (stamp.equals(statRegularFile(file))) {
            stateCache.put(file, new StampedValue<>(stamp, loaded));
        }
        return loaded;
    }

    private Optional<PackageIndexStore.StoredIndex> loadIndexCached(String id) throws IOException {
        Path file = PackageIndexStore.indexPath(dataDir, id).toAbsolutePath().normalize();
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            indexCache.remove(file);
            return Optional.empty();
        }
        if (!attrs.isRegularFile()) {
            indexCache.remove(file);
            throw new IOException("Invalid artifact: " + file);
        }
        FileStamp stamp = attrs.lastModifiedTime() == null
                ? null : new FileStamp(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey());
        if (stamp != null) {
            var cached = indexCache.get(file);
            if (cached != null && cached.stamp().equals(stamp)) {
                indexHits.incrementAndGet();
                return Optional.of(cached.value());
            }
        }
        indexMisses.incrementAndGet();
        Optional<PackageIndexStore.StoredIndex> loaded = PackageIndexStore.loadIndex(dataDir, id);
        if (loaded.isPresent() && stamp != null && stamp.equals(statRegularFile(file))) {
            indexCache.put(file, new StampedValue<>(stamp, loaded.get()));
        }
        return loaded;
    }

    /**
     * Enabled subscriptions in config.toml order, with signed packs first. Unreadable or invalid generations are skipped,
     * except that {@code strict} rethrows filesystem errors so the read-only lookup can report staleness.
     */
    private List<PackageIndexStore.StoredIndex> orderedIndexes(ChickPkgConfig cfg, boolean strict) throws IOException {
        if (!Files.isRegularFile(dataDir.resolve("config.toml"), LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(dataDir.resolve("indexes"), LinkOption.NOFOLLOW_LINKS)) return List.of();
        var out = new ArrayList<PackageIndexStore.StoredIndex>();
        for (var sub : cfg.subscriptions) {
            if (!sub.enabled()) continue;
            try {
                loadIndexCached(sub.id()).ifPresent(out::add);
            } catch (IOException | RuntimeException e) {
                if (strict && isTransient(e)) throw e instanceof IOException io ? io : new IOException(e);
                // An invalid generation never resolves a chart.
            }
        }
        out.sort(Comparator.comparing(PackageIndexStore.StoredIndex::signed).reversed());
        return out;
    }

    private static boolean isTransient(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof FileSystemException) return true;
        }
        return false;
    }

    /** Step 2: first direct chart match across stored subscription indexes, in deterministic priority order. */
    private IndexMatch resolveChartSource(ChickPkgConfig cfg, ChickPkgConfig.State state, String sha256, String md5)
            throws IOException {
        String sha = lower(sha256);
        String m = lower(md5);
        if (sha == null && m == null) return null;
        for (var stored : orderedIndexes(cfg, false)) {
            var rec = state.packages.get(stored.id());
            if (rec == null || rec.name == null || rec.name.isBlank() || !KuboClient.isValidCid(stored.rootCid())
                    || !rec.resolvedCid.isBlank() && !rec.resolvedCid.equals(stored.rootCid())) continue;
            List<ChickPkgIndex.ChartEntry> matches = sha != null
                    ? stored.index().chartsBySha256(sha)
                    : stored.index().chartsByMd5(m);
            if (!matches.isEmpty()) {
                if (!validGeneration(stored, rec)) continue;
                return new IndexMatch(stored, matches.get(0), rec);
            }
        }
        return null;
    }

    private boolean validGeneration(PackageIndexStore.StoredIndex stored, ChickPkgConfig.State.PackageRecord rec) {
        try {
            String delegation = PackageService.storedDelegation(rec);
            if (!stored.signed()) return delegation.isEmpty() && rec.trustedIpnsId.isBlank()
                    && rec.authenticatedPackageId.isBlank();
            var signature = PackageIndexStore.loadSignature(dataDir, stored.id());
            if (signature.isEmpty()) return false;
            var env = PackageSigner.parseEnvelope(signature.get());
            var index = stored.index();
            String digest = PackageSigner.computeFilesDigest(index.toManifestFiles());
            return digest.equals(env.filesDigest()) && digest.equals(stored.signedFilesDigest())
                    && env.ipnsId().equals(stored.signerIpnsId())
                    && (rec.trustedIpnsId.isBlank() || rec.trustedIpnsId.equals(env.ipnsId()))
                    && (rec.authenticatedPackageId.isBlank() || rec.authenticatedPackageId.equals(env.id()))
                    && (rec.signedFilesDigest.isBlank() || rec.signedFilesDigest.equals(digest))
                    && rec.signedAtEpochMs <= env.signedAtEpochMs()
                    && PackageSigner.verifyEnvelope(env, index.id(), index.version(), null, digest, null,
                            rec.trustedIpnsId, delegation).valid();
        } catch (IOException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private static java.io.Closeable acquireDownloadLock(Path dataDir, KuboClient.CancellationToken cancel)
            throws IOException {
        try {
            return AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                    cancel == null ? null : cancel::isCancelled);
        } catch (AtomicFiles.LockBusyException e) {
            throw new DataLockBusyException("Data lock busy: another chick-pkg write still holds it after "
                    + AtomicFiles.DEFAULT_LOCK_WAIT_MS + " ms", e);
        } catch (java.io.InterruptedIOException e) {
            if (cancel != null) cancel.throwIfCancelled();
            throw e;
        }
    }

    private static void sleep(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for data lock", ie);
        }
    }

    private record Snapshot(ChickPkgConfig cfg, ChickPkgConfig.State state,
            List<PackageIndexStore.StoredIndex> indexes) {}

    /**
     * Read-only chart lookup: takes no data lock, never recovers the WAL, never contacts Kubo and never writes.
     * A pending transaction or a transient read failure reports {@code stale_local}.
     *
     * @throws IllegalArgumentException when neither hash is given or a hash is malformed
     */
    public Resolution resolveReadOnly(String sha256, String md5, boolean includeParent) throws IOException {
        String sha = normalizeHash(sha256, 64, "sha256");
        String m = normalizeHash(md5, 32, "md5");
        if (sha == null && m == null) throw new IllegalArgumentException("sha256 or md5 is required");
        Path journal = dataDir.resolve("tx.journal");
        if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return Resolution.STALE_LOCAL;
        Snapshot snap = null;
        for (int attempt = 0; snap == null; attempt++) {
            try {
                var cfg = loadConfigCached();
                snap = new Snapshot(cfg, loadStateSnapshotCached(), orderedIndexes(cfg, true));
            } catch (IOException e) {
                // Windows atomic replacement can briefly deny access to a file being renamed.
                if (!isTransient(e)) throw e;
                if (attempt >= 2) return Resolution.STALE_LOCAL;
                sleep(TRANSIENT_RETRY_MS);
            }
        }
        var found = new ArrayList<Candidate>();
        Path ipfsRoot = snap.cfg().resolveIpfsRoot(gameBaseDir);
        for (var rec : snap.state().packages.values()) {
            Path chart = localChart(ipfsRoot, rec, sha, m);
            if (chart == null) continue;
            String rel = rec.chartHashIndex.get(sha != null ? "sha256:" + sha : "md5:" + m);
            found.add(new Candidate(rec.id, rel, "direct", rec.lastCid, !rec.signedFilesDigest.isBlank(), rec.stale));
        }
        boolean local = !found.isEmpty();
        var parents = new ArrayList<Candidate>();
        for (var stored : snap.indexes()) {
            var rec = snap.state().packages.get(stored.id());
            if (rec != null && !rec.resolvedCid.isBlank() && !rec.resolvedCid.equals(stored.rootCid())) continue;
            List<ChickPkgIndex.ChartEntry> directMatches = sha != null
                    ? stored.index().chartsBySha256(sha)
                    : stored.index().chartsByMd5(m);
            for (var c : directMatches) {
                found.add(new Candidate(stored.id(), c.path(), "direct", stored.rootCid(), stored.signed(), stored.stale()));
            }
            if (sha == null && m != null && includeParent) {
                for (var c : stored.index().chartsByOrgMd5(m)) {
                    if (m.equals(c.md5())) continue;
                    parents.add(new Candidate(stored.id(), c.path(), "parent", stored.rootCid(), stored.signed(), stored.stale()));
                }
            }
        }
        found.addAll(parents);
        if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) return Resolution.STALE_LOCAL;
        String status = local ? "local_hit" : found.isEmpty() ? "not_found" : "index_hit";
        return new Resolution(status, dedupe(found), false).limit(MAX_RESOLVE_CANDIDATES);
    }

    /** Drops repeated (packageId, relativePath, kind) rows, keeping the first (highest-priority) one. */
    private static List<Candidate> dedupe(List<Candidate> candidates) {
        var seen = new HashSet<String>();
        var out = new ArrayList<Candidate>(candidates.size());
        for (var c : candidates) {
            if (seen.add(c.packageId() + "\0" + c.relativePath().toLowerCase(Locale.ROOT) + "\0" + c.kind())) out.add(c);
        }
        return out;
    }

    /** Installed chart located through the chart index and confirmed against the bytes on disk. */
    private Path localChart(Path ipfsRoot, ChickPkgConfig.State.PackageRecord rec, String sha256, String md5) {
        String sha = lower(sha256);
        String m = lower(md5);
        // A requested SHA-256 is never satisfied through an MD5 index entry.
        String rel = sha != null ? rec.chartHashIndex.get("sha256:" + sha)
                : m != null ? rec.chartHashIndex.get("md5:" + m) : null;
        if (rel == null || rec.name == null || rec.name.isBlank()) return null;
        try {
            Path dir = PathSafety.validateContainedChildDir(ipfsRoot, PathSafety.validatePackageName(rec.name));
            Path p = PathSafety.resolveContained(dir, rel);
            if (matchesLocalChartCached(p, sha, m))
                return p.toAbsolutePath().normalize();
        } catch (IOException ignored) {
            // Unreadable or unsafe paths are not hits.
        }
        return null;
    }

    private boolean matchesLocalChartCached(Path file, String sha, String m) {
        Path norm = file.toAbsolutePath().normalize();
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            chartHashCache.remove(norm);
            return false;
        }
        if (!attrs.isRegularFile() || attrs.size() > MAX_CHART_BYTES) {
            chartHashCache.remove(norm);
            return false;
        }
        FileStamp stamp = attrs.lastModifiedTime() == null
                ? null : new FileStamp(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey());
        if (stamp != null) {
            var cached = chartHashCache.get(norm);
            if (cached != null && cached.stamp().equals(stamp)) {
                chartHashHits.incrementAndGet();
                return sha != null ? sha.equals(cached.value().sha256())
                        : m != null && m.equals(cached.value().md5());
            }
        }
        chartHashMisses.incrementAndGet();
        ChartHashes hashes = computeChartHashes(file, MAX_CHART_BYTES);
        if (hashes == null) {
            chartHashCache.remove(norm);
            return false;
        }
        if (stamp != null) {
            try {
                if (stamp.equals(statRegularFile(file))) {
                    chartHashCache.put(norm, new StampedValue<>(stamp, hashes));
                }
            } catch (IOException ignored) {
                // Fail-closed: do not cache if re-stat fails.
            }
        }
        return sha != null ? sha.equals(hashes.sha256())
                : m != null && m.equals(hashes.md5());
    }

    private static String shortHash(String hash) {
        if (hash == null || hash.isBlank()) return "-";
        String s = hash.trim();
        return s.length() <= 12 ? s : s.substring(0, 12);
    }

    /**
     * Handles an on-demand protocol v1 download request safely:
     * - Waits up to 2 s for the data lock, then fails with {@link DataLockBusyException}
     * - Order: local chart index (0 RPC), stored subscription indexes (lazy song-unit PARTIAL_APPLY install),
     *   legacy hints, then NotFoundException (0 Kubo RPCs) when no source exists
     * - Verifies signed packages when chick-pkg-sig.json is present
     * - Verifies requested chart hash in staging BEFORE committing folder, state, pin, or MFS (zero trace on mismatch)
     * - On-demand CID downloads own their own cid-<prefix> folder (prevents remote manifest hijacking existing folders)
     * - appendIpfs stages all files, verifies requested chart hash first, indexes committed charts, and backs up collisions
     */
    PackageService.DownloadOutcome downloadByRequest(
            String sha256,
            String md5,
            String ipfsHint,
            String appendIpfsHint,
            List<String> parentMd5,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        try (AutoCloseable ignored = acquireDownloadLock(dataDir, cancel)) {
            ChickPkgConfig cfg = service.config();
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
            Files.createDirectories(ipfsRoot);

            new WalUpdater(dataDir, ipfsRoot, null).recoverIfNeeded();
            ChickPkgConfig.State state = ChickPkgConfig.State.load(dataDir);
            Path existing = findExistingChart(state, ipfsRoot, sha256, md5);
            if (existing != null) {
                DebugLog.logElapsed("download.route", t0, "branch=local_hit sha256=" + shortHash(sha256)
                        + " md5=" + shortHash(md5));
                return new PackageService.DownloadOutcome(List.of(existing), List.of(existing));
            }

            IndexMatch indexed = resolveChartSource(cfg, state, sha256, md5);
            if (indexed != null) {
                DebugLog.log("download.route", "branch=index pkg=" + indexed.stored().id() + " sha256="
                        + shortHash(sha256) + " md5=" + shortHash(md5));
                return installSong(cfg, state, ipfsRoot, indexed, sha256, md5, cancel, progress);
            }

            ChartSource source = new ChartSource(ipfsHint, appendIpfsHint, parentMd5 == null ? List.of() : parentMd5);
            if (source.isEmpty()) {
                DebugLog.logElapsed("download.route", t0, "branch=fast_not_found sha256=" + shortHash(sha256)
                        + " md5=" + shortHash(md5));
                throw new PackageService.NotFoundException("No IPFS hint or subscribed package match for requested chart");
            }
            boolean hasIpfsSrc = source.ipfsHint() != null && !source.ipfsHint().isBlank();
            boolean hasAppendSrc = source.appendIpfsHint() != null && !source.appendIpfsHint().isBlank();
            String branch = (hasIpfsSrc && hasAppendSrc) ? "hints_ipfs+append"
                    : hasIpfsSrc ? "hints_ipfs" : "hints_append";
            DebugLog.log("download.route", "branch=" + branch + " sha256=" + shortHash(sha256)
                    + " md5=" + shortHash(md5));

            try (KuboClient kubo = service.openKubo(cfg)) {
                WalUpdater updater = new WalUpdater(dataDir, ipfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
                updater.recoverIfNeeded();

                Path baseDir = null;
                List<Path> allCharts = new ArrayList<>();
                List<Path> verifiedMatched = new ArrayList<>();
                String resolvedIpfs = source.ipfsHint();
                String resolvedAppend = source.appendIpfsHint();
                boolean hasAppend = resolvedAppend != null && !resolvedAppend.isBlank();

                if (resolvedIpfs != null && !resolvedIpfs.isBlank()) {
                    KuboClient.ParsedAddress parsed = KuboClient.parseAddress(resolvedIpfs);
                    String cid = "cid".equals(parsed.kind()) ? parsed.target() : kubo.resolveName(parsed.target());
                    // Derive folder strictly from cid-<prefix>, NOT remote manifest.name
                    String pkgId = "cid-" + cid.substring(0, Math.min(16, cid.length()));
                    ChickPkgConfig.State.PackageRecord existingRec = state.packages.get(pkgId);
                    if (existingRec != null && (!"ON_DEMAND".equals(existingRec.origin)
                            || (!existingRec.lastCid.isBlank() && !cid.equals(existingRec.lastCid))))
                        throw new IOException("On-demand package ID collision: " + pkgId);
                    if (cfg.subscriptions.stream().anyMatch(sub -> pkgId.equalsIgnoreCase(sub.id())))
                        throw new IOException("On-demand package ID conflicts with subscription: " + pkgId);
                    ChickPkgConfig.State.PackageRecord rec = existingRec == null
                            ? new ChickPkgConfig.State.PackageRecord()
                            : ChickPkgConfig.State.PackageRecord.fromMap(pkgId, existingRec.toMap());
                    rec.origin = "ON_DEMAND";
                    rec.id = pkgId;
                    rec.name = pkgId;
                    // A CID alias of an already delegated generation must retain both verification layers.
                    if (existingRec != null && !"ipns".equals(parsed.kind())
                            && !PackageService.storedDelegation(existingRec).isEmpty()) {
                        resolvedIpfs = "ipns://" + PackageService.storedDelegation(existingRec);
                        parsed = KuboClient.parseAddress(resolvedIpfs);
                    }
                    var trust = PackageService.sourceTrust(parsed, state, rec);
                    rec.address = resolvedIpfs;
                    rec.resolvedCid = cid;
                    rec.resolvedAtEpochMs = System.currentTimeMillis();
                    var rootMeta = PackageService.probeRootMetadata(kubo, cid, cancel);
                    var generation = service.verifiedGeneration(kubo, cid, pkgId, cancel, rootMeta.names(), state, rec, trust);
                    var manifest = generation.manifest();
                    if (generation.index() != null) PackageIndexStore.validateGenerationPaths(dataDir, pkgId);
                    baseDir = PathSafety.validateContainedChildDir(ipfsRoot, pkgId);
                    final Path targetBaseDir = baseDir;
                    final Path normTargetBase = targetBaseDir.toAbsolutePath().normalize();
                    List<Path> unreplacedExisting = new ArrayList<>();
                    AtomicBoolean walkedExisting = new AtomicBoolean(false);
                    ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(rec.files, manifest.files, baseDir, cfg.includeBga, cfg.preserveOrig);
                    WalUpdater.StagingVerifier verifier = hasAppend ? WalUpdater.StagingVerifier.NONE : payloadDir -> {
                        Path normPayload = payloadDir.toAbsolutePath().normalize();
                        List<Path> stagedCharts = new ArrayList<>();
                        collectChartsUnder(payloadDir, stagedCharts);
                        for (Path p : stagedCharts) {
                            if (matchesChartHash(p, sha256, md5)) {
                                String rel = normPayload.relativize(p).toString().replace('\\', '/');
                                verifiedMatched.add(PathSafety.resolveContained(normTargetBase, rel).toAbsolutePath().normalize());
                                return;
                            }
                        }
                        if (Files.isDirectory(targetBaseDir, LinkOption.NOFOLLOW_LINKS)) {
                            Set<String> replaced = new HashSet<>();
                            for (var a : plan.downloads()) replaced.add(a.path().toLowerCase(Locale.ROOT));
                            for (var a : plan.deletions()) replaced.add(a.path().toLowerCase(Locale.ROOT));
                            List<Path> existingCharts = new ArrayList<>();
                            collectChartsUnder(targetBaseDir, existingCharts);
                            walkedExisting.set(true);
                            for (Path ep : existingCharts) {
                                String rel = normTargetBase.relativize(ep).toString().replace('\\', '/');
                                if (!replaced.contains(rel.toLowerCase(Locale.ROOT))) {
                                    unreplacedExisting.add(ep);
                                }
                            }
                            for (Path ep : unreplacedExisting) {
                                if (matchesChartHash(ep, sha256, md5)) {
                                    verifiedMatched.add(ep);
                                    return;
                                }
                            }
                        }
                        throw new PackageService.NotFoundException("Downloaded IPFS content did not contain requested chart hash");
                    };
                    WalUpdater.ApplyResult applied;
                    try {
                        applied = updater.apply(state, rec, cid, manifest, plan, cfg.seeding,
                                cfg.includeBga, cancel, progress, verifier, generation.toml());
                    } catch (IOException | RuntimeException failure) {
                        try {
                            updater.recoverIfNeeded();
                        } catch (IOException | RuntimeException recovery) {
                            failure.addSuppressed(recovery);
                        }
                        throw failure;
                    }
                    if (generation.index() != null) service.saveGeneration(rec, generation);
                    allCharts.addAll(applied.addedOrUpdatedCharts());
                    if (walkedExisting.get()) {
                        allCharts.addAll(unreplacedExisting);
                    } else {
                        collectChartsUnder(baseDir, allCharts);
                    }
                }

                if (hasAppend) {
                    if (baseDir == null) {
                        baseDir = findBaseFolderByParentMd5(state, ipfsRoot, source.parentMd5());
                    }
                    if (baseDir == null) {
                        throw new PackageService.PolicyRefusedException("Diff package requires base song folder (org_md5 not found locally)");
                    }
                    AppendCommitResult diffResult = stageAndCommitAppendIpfs(
                            kubo, state, ipfsRoot, baseDir, resolvedAppend, sha256, md5, cfg.preserveOrig, cancel, progress);
                    indexAppendedCharts(state, ipfsRoot, baseDir, diffResult.charts());
                    allCharts.addAll(diffResult.charts());
                    verifiedMatched.addAll(diffResult.matchedCharts());
                }

                LinkedHashSet<Path> uniqueAll = new LinkedHashSet<>(allCharts);
                LinkedHashSet<Path> matched = new LinkedHashSet<>();
                for (Path p : verifiedMatched) {
                    if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        Path norm = p.toAbsolutePath().normalize();
                        matched.add(norm);
                        uniqueAll.add(norm);
                    }
                }
                if (matched.isEmpty()) {
                    for (Path p : uniqueAll) {
                        if (matchesChartHash(p, sha256, md5)) {
                            matched.add(p);
                        }
                    }
                }
                if (matched.isEmpty()) {
                    throw new PackageService.NotFoundException("Downloaded IPFS content did not contain requested chart hash");
                }
                return new PackageService.DownloadOutcome(List.copyOf(matched), new ArrayList<>(uniqueAll));
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Lazy song-unit install: fetches only the files in the requested chart's song directory from the stored,
     * verified generation root and applies them with PARTIAL_APPLY. Never queues library/added.
     */
    private PackageService.DownloadOutcome installSong(ChickPkgConfig cfg, ChickPkgConfig.State state, Path ipfsRoot,
            IndexMatch match, String sha256, String md5, KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress) throws IOException {
        var stored = match.stored();
        var index = stored.index();
        // Keep the WAL rollback snapshot independent of the in-progress record.
        var rec = ChickPkgConfig.State.PackageRecord.fromMap(stored.id(), match.record().toMap());
        String chartPath = match.chart().path();
        String songDir = BgaClassifier.parentRel(chartPath);
        var songDirs = new HashSet<String>();
        for (var file : index.files()) {
            if (file.category() == ChickPkgManifest.Category.CHART)
                songDirs.add(BgaClassifier.parentRel(file.path()));
        }
        var songFiles = new LinkedHashMap<String, ChickPkgManifest.FileEntry>();
        index.toManifestFiles().forEach((path, f) -> {
            String owner = BgaClassifier.findClosestSongDir(BgaClassifier.parentRel(path), songDirs);
            if (songDir.equals(owner) && !PathSafety.isReservedMetadataPath(path)) songFiles.put(path, f);
        });
        var charts = index.charts().stream().filter(c -> songFiles.containsKey(c.path()))
                .map(c -> new ChickPkgManifest.ChartEntry(c.path(), c.md5(), c.sha256(), c.orgMd5(), null)).toList();
        var previous = new LinkedHashMap<String, ChickPkgConfig.State.ManagedFile>();
        rec.files.forEach((path, f) -> {
            if (songFiles.containsKey(path)) previous.put(path, f);
        });
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, PathSafety.validatePackageName(rec.name));
        var plan = ThreeWayDiff.compute(previous, songFiles, packageDir, cfg.includeBga, cfg.preserveOrig);
        var subset = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, index.id(), rec.name, index.version(),
                "", charts, songFiles, List.of());
        WalUpdater.StagingVerifier verifier = payloadDir -> {
            Path staged = PathSafety.resolveContained(payloadDir, chartPath);
            Path chart = Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)
                    ? staged : PathSafety.resolveContained(packageDir, chartPath);
            if (!matchesChartHash(chart, sha256, md5))
                throw new PackageService.NotFoundException("Indexed song did not contain requested chart hash");
        };
        WalUpdater.ApplyResult applied;
        try (KuboClient kubo = service.openKubo(cfg)) {
            var updater = new WalUpdater(dataDir, ipfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
            try {
                applied = updater.applyPartial(state, rec, stored.rootCid(), subset, plan, cfg.seeding, cfg.includeBga,
                        cancel, progress, verifier);
            } catch (IOException | RuntimeException failure) {
                try {
                    updater.recoverIfNeeded();
                } catch (IOException | RuntimeException recovery) {
                    failure.addSuppressed(recovery);
                }
                throw failure;
            }
        }
        Path installed = PathSafety.resolveContained(packageDir, chartPath).toAbsolutePath().normalize();
        if (!matchesChartHash(installed, sha256, md5))
            throw new PackageService.NotFoundException("Installed song did not contain requested chart hash");
        var all = new LinkedHashSet<Path>();
        all.add(installed);
        all.addAll(applied.addedOrUpdatedCharts());
        return new PackageService.DownloadOutcome(List.of(installed), List.copyOf(all));
    }

    private void indexAppendedCharts(ChickPkgConfig.State state, Path ipfsRoot, Path baseDir, List<Path> diffCharts)
            throws IOException {
        if (diffCharts == null || diffCharts.isEmpty()) return;
        Path normBase = baseDir.toAbsolutePath().normalize();
        ChickPkgConfig.State.PackageRecord owner = null;
        Path ownerDir = null;
        for (var rec : state.packages.values()) {
            if (rec.name == null || rec.name.isBlank()) continue;
            try {
                Path candidate = PathSafety.validateContainedChildDir(ipfsRoot, rec.name).toAbsolutePath().normalize();
                if (normBase.equals(candidate) || normBase.startsWith(candidate)) {
                    owner = rec;
                    ownerDir = candidate;
                    break;
                }
            } catch (IOException ignored) {}
        }
        if (owner == null || ownerDir == null) return;
        boolean updated = false;
        for (Path chart : diffCharts) {
            Path normChart = chart.toAbsolutePath().normalize();
            if (!normChart.startsWith(ownerDir) || !Files.isRegularFile(normChart, LinkOption.NOFOLLOW_LINKS)) continue;
            String rel = ownerDir.relativize(normChart).toString().replace('\\', '/');
            ChartHashes hashes = computeChartHashes(normChart, Long.MAX_VALUE);
            if (hashes == null) continue;
            owner.chartHashIndex.put("sha256:" + hashes.sha256(), rel);
            owner.chartHashIndex.put("md5:" + hashes.md5(), rel);
            updated = true;
        }
        if (updated) state.save(dataDir);
    }

    /**
     * Stages an entire appendIpfs diff (single file or nested directory) in an isolated staging dir,
     * verifies the requested chart hash BEFORE touching baseDir, backs up colliding files to .orig if enabled,
     * and rolls back earlier moves if the commit fails.
     */
    private AppendCommitResult stageAndCommitAppendIpfs(
            KuboClient kubo,
            ChickPkgConfig.State state,
            Path ipfsRoot,
            Path baseDir,
            String appendIpfsHint,
            String sha256,
            String md5,
            boolean preserveOrig,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        PathSafety.rejectSymlinkOrReparsePoint(baseDir);
        KuboClient.ParsedAddress diffAddr = KuboClient.parseAddress(appendIpfsHint);
        var candidate = new ChickPkgConfig.State.PackageRecord();
        var trust = PackageService.sourceTrust(diffAddr, state, candidate);
        String diffCid = "cid".equals(diffAddr.kind()) ? diffAddr.target() : kubo.resolveName(diffAddr.target());
        Path stagingDir = Files.createTempDirectory(ipfsRoot, ".staging-diff-");

        Map<String, Path> stagedRelToFile = new LinkedHashMap<>();
        try {
            var rootMeta = PackageService.probeRootMetadata(kubo, diffCid, cancel);
            List<KuboClient.LsLink> links = rootMeta.links();
            boolean signed = rootMeta.hasSignature();
            if (!signed && trust.requiresSignature()) throw new IOException("Missing signature for trusted package");
            long cumulative = 0;
            if (links.isEmpty()) {
                Path tmp = stagingDir.resolve("single-payload");
                KuboClient.CatResult res = kubo.catToFile(diffCid, tmp, MAX_CHART_BYTES, null, null, cancel, progress);
                cumulative += res.bytes();
                String ext = looksLikeJson(tmp) ? ".bmson" : ".bms";
                String rel = PathSafety.normalizeRelativePath(diffCid.substring(0, Math.min(20, diffCid.length())) + ext);
                Path finalStaged = PathSafety.resolveContained(stagingDir, rel);
                ChickPkgConfig.moveWithBackoff(tmp, finalStaged);
                stagedRelToFile.put(rel, finalStaged);
            } else {
                Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
                if (signed) {
                    // Only authenticated descriptors may supply payload. Never append the source's own metadata.
                    var manifest = service.verifiedGeneration(kubo, diffCid, "append", cancel, rootMeta.names(),
                            state, candidate, trust).manifest();
                    tree.putAll(manifest.files);
                    tree.remove(ChickPkgToml.FILE_NAME);
                } else {
                    service.walkLsTree(kubo, diffCid, links, tree, new ArrayList<>(), cancel);
                }
                PathSafety.checkCaseCollisions(tree.keySet());
                for (var entry : tree.entrySet()) {
                    String rel = entry.getKey();
                    var descriptor = entry.getValue();
                    if (signed && (descriptor.fileSize() < 0 || descriptor.sha256().isBlank()))
                        throw new IOException("Incomplete signed file descriptor: " + rel);
                    if (cancel != null) cancel.throwIfCancelled();
                    long remaining = limits.maxPackageDownloadBytes() - cumulative;
                    Path staged = PathSafety.resolveContained(stagingDir, rel);
                    long statSize = signed ? descriptor.fileSize()
                            : (descriptor.fileSize() > 0 ? descriptor.fileSize() : kubo.statFileSize(diffCid + "/" + rel));
                    KuboClient.CatResult res = kubo.catToFile(
                            diffCid + "/" + rel, staged, Math.min(limits.maxSingleFileBytes(), remaining),
                            statSize >= 0 ? statSize : null, signed ? descriptor.sha256() : null, cancel, progress);
                    cumulative += res.bytes();
                    stagedRelToFile.put(rel, staged);
                }
            }

            // Verify requested chart hash inside staging BEFORE modifying baseDir!
            Set<String> matchedRels = new LinkedHashSet<>();
            for (var e : stagedRelToFile.entrySet()) {
                if (PathSafety.isChartPath(e.getKey()) && matchesChartHash(e.getValue(), sha256, md5)) {
                    matchedRels.add(e.getKey());
                }
            }
            if (matchedRels.isEmpty()) {
                DebugLog.log("staging.verify", "kind=append cid=" + diffCid + " outcome=fail cleaned=true");
                throw new PackageService.NotFoundException("appendIpfs payload did not contain requested chart hash");
            }
            DebugLog.log("staging.verify", "kind=append cid=" + diffCid + " outcome=pass");

            return commitAppend(baseDir, stagedRelToFile, matchedRels, preserveOrig, managedPaths(state, ipfsRoot, baseDir));
        } finally {
            WalUpdater.deleteTree(stagingDir);
        }
    }

    private record AppendMove(Path staged, Path target, Path backup) {}

    @FunctionalInterface
    private interface UndoAppend {
        void run() throws IOException;
    }

    private static Set<String> managedPaths(ChickPkgConfig.State state, Path root, Path baseDir) throws IOException {
        var paths = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (var rec : state.packages.values()) {
            if (rec.files.isEmpty()) continue;
            Path owner = PathSafety.validateContainedChildDir(root, rec.name);
            if (!baseDir.startsWith(owner)) continue;
            for (String path : rec.files.keySet()) paths.add(owner.resolve(path).normalize().toString());
        }
        return paths;
    }

    private static void checkAppendTarget(Path target, Set<String> managed) throws IOException {
        String name = target.getFileName().toString();
        if (PathSafety.isReservedMetadataPath(name) || "chick-pkg.json".equalsIgnoreCase(name)
                || managed.contains(target.toString()))
            throw new PackageService.PolicyRefusedException("Refusing to overwrite managed file: " + name);
    }

    private static AppendCommitResult commitAppend(Path baseDir, Map<String, Path> staged, Set<String> matchedRels,
            boolean preserveOrig, Set<String> managed) throws IOException {
        List<AppendMove> moves = new ArrayList<>();
        List<Path> charts = new ArrayList<>();
        List<Path> matchedCharts = new ArrayList<>();
        Set<Path> backups = new HashSet<>();
        Set<Path> directories = new LinkedHashSet<>();
        for (var entry : staged.entrySet()) {
            Path target = PathSafety.resolveContained(baseDir, entry.getKey());
            for (Path p = target; !p.equals(baseDir); p = p.getParent()) checkAppendTarget(p, managed);
            collectMissingParents(target.getParent(), directories);
            Path backup = null;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!preserveOrig || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new PackageService.PolicyRefusedException("Refusing to overwrite existing file in base folder: " + entry.getKey());
                }
                backup = WalUpdater.nextOrigPath(target);
                checkAppendTarget(backup, managed);
                backups.add(backup);
            }
            moves.add(new AppendMove(entry.getValue(), target, backup));
            if (PathSafety.isChartPath(entry.getKey())) {
                Path normTarget = target.toAbsolutePath().normalize();
                charts.add(normTarget);
                if (matchedRels.contains(entry.getKey())) matchedCharts.add(normTarget);
            }
        }

        for (AppendMove move : moves) {
            if (backups.contains(move.target()) || (move.backup() != null && directories.contains(move.backup()))) {
                throw new IOException("Append conflicts with backup: " + move.target());
            }
        }
        applyAppend(moves, directories);
        return new AppendCommitResult(charts, matchedCharts);
    }

    private static void collectMissingParents(Path parent, Set<Path> directories) throws IOException {
        Deque<Path> missing = new ArrayDeque<>();
        while (!directories.contains(parent) && Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
            missing.push(parent);
            parent = parent.getParent();
        }
        if (!directories.contains(parent) && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new NotDirectoryException(parent.toString());
        }
        directories.addAll(missing);
    }

    private static void applyAppend(List<AppendMove> moves, Set<Path> directories) throws IOException {
        Deque<UndoAppend> undo = new ArrayDeque<>();
        try {
            for (Path dir : directories) {
                Files.createDirectory(dir);
                undo.push(() -> ChickPkgConfig.deleteWithBackoff(dir));
            }
            for (AppendMove move : moves) {
                Path target = move.target();
                if (move.backup() != null) {
                    Files.move(target, move.backup());
                    undo.push(() -> ChickPkgConfig.moveWithBackoff(move.backup(), target));
                }
                Files.move(move.staged(), target);
                if (move.backup() == null) undo.push(() -> ChickPkgConfig.deleteWithBackoff(target));
            }
        } catch (IOException | RuntimeException failure) {
            for (UndoAppend action : undo) {
                try {
                    action.run();
                } catch (IOException | RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
    }

    private Path findExistingChart(ChickPkgConfig.State state, Path ipfsRoot, String sha256, String md5) {
        for (ChickPkgConfig.State.PackageRecord rec : state.packages.values()) {
            Path p = localChart(ipfsRoot, rec, sha256, md5);
            if (p != null) return p;
        }
        return null;
    }

    private Path findBaseFolderByParentMd5(ChickPkgConfig.State state, Path ipfsRoot, List<String> parentMd5) {
        if (parentMd5 == null || parentMd5.isEmpty()) return null;
        for (String h : parentMd5) {
            Path p = findExistingChart(state, ipfsRoot, null, h);
            if (p != null) return p.getParent();
        }
        return null;
    }

    private static void collectChartsUnder(Path dir, List<Path> out) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(dir)) {
            walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> PathSafety.isChartPath(p.getFileName().toString()))
                    .map(p -> p.toAbsolutePath().normalize())
                    .forEach(out::add);
        }
    }

    /** Skips optional UTF-8 BOM (EF BB BF) and leading whitespace before checking for JSON '{'. */
    private static boolean looksLikeJson(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] head = in.readNBytes(64);
            int idx = 0;
            if (head.length >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB && (head[2] & 0xFF) == 0xBF) {
                idx = 3;
            }
            while (idx < head.length) {
                int b = head[idx++] & 0xFF;
                if (b == ' ' || b == '\t' || b == '\r' || b == '\n') continue;
                return b == '{';
            }
        }
        return false;
    }

    /**
     * Computes SHA-256 and legacy BMS MD5 lookup key in a single stream pass.
     * MD5 is strictly a legacy non-cryptographic BMS chart-table lookup key.
     */
    @SuppressWarnings("java:S4790")
    private static ChartHashes computeChartHashes(Path file, long maxBytes) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() > maxBytes) return null;
            MessageDigest s256 = MessageDigest.getInstance("SHA-256");
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[64 * 1024];
            long total = 0L;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > maxBytes) return null;
                    s256.update(buf, 0, n);
                    md5.update(buf, 0, n);
                }
            }
            HexFormat hex = HexFormat.of();
            return new ChartHashes(hex.formatHex(s256.digest()), hex.formatHex(md5.digest()));
        } catch (IOException | NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static boolean matchesChartHash(Path file, String sha256, String md5) {
        try {
            if (Files.size(file) > MAX_CHART_BYTES) return false;
            if (sha256 == null || sha256.isBlank()) {
                return md5 != null && md5.equalsIgnoreCase(PackageService.md5OfFile(file));
            }
            MessageDigest s256 = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) s256.update(buf, 0, n);
            }
            return sha256.equalsIgnoreCase(HexFormat.of().formatHex(s256.digest()));
        } catch (IOException | NoSuchAlgorithmException e) {
            return false;
        }
    }
}
