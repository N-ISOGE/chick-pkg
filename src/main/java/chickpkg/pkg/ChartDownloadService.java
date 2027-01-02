package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.util.AtomicFiles;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * On-demand protocol v1 chart download & append-diff coordinator extracted from {@link PackageService}.
 * Download order: local chart index, stored subscription indexes (lazy song-unit install),
 * legacy IPFS hints, then not-found. Also serves the lock-free read-only chart lookup.
 */
public final class ChartDownloadService {
    private static final long MAX_CHART_BYTES = 16L * 1024 * 1024;
    public static final int MAX_RESOLVE_CANDIDATES = 32;
    private static final long TRANSIENT_RETRY_MS = 15L;

    private final PackageService service;
    private final Path dataDir;
    private final Path gameBaseDir;

    ChartDownloadService(PackageService service, Path dataDir, Path gameBaseDir) {
        this.service = service;
        this.dataDir = dataDir;
        this.gameBaseDir = gameBaseDir;
    }

    /** Lookup-only instance: never opens Kubo, takes the data lock, recovers the WAL or writes. */
    public static ChartDownloadService readOnly(Path dataDir, Path gameBaseDir) {
        return new ChartDownloadService(null, dataDir.toAbsolutePath().normalize(),
                gameBaseDir.toAbsolutePath().normalize());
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

    /**
     * Enabled subscriptions in config.toml order, with signed packs first. Unreadable or invalid generations are skipped,
     * except that {@code strict} rethrows filesystem errors so the read-only lookup can report staleness.
     */
    private List<PackageIndexStore.StoredIndex> orderedIndexes(ChickPkgConfig cfg, boolean strict) throws IOException {
        boolean hasConfig = Files.isRegularFile(dataDir.resolve("config.toml"), LinkOption.NOFOLLOW_LINKS)
                || Files.isRegularFile(dataDir.resolve("config.json"), LinkOption.NOFOLLOW_LINKS);
        if (!hasConfig || !Files.isDirectory(dataDir.resolve("indexes"), LinkOption.NOFOLLOW_LINKS)) return List.of();
        var out = new ArrayList<PackageIndexStore.StoredIndex>();
        for (var sub : cfg.subscriptions) {
            if (!sub.enabled()) continue;
            try {
                PackageIndexStore.loadIndex(dataDir, sub.id()).ifPresent(out::add);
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
            if (!validGeneration(stored, rec)) continue;
            for (var chart : stored.index().charts()) {
                if (sha != null ? sha.equals(chart.sha256()) : m.equals(chart.md5())) {
                    return new IndexMatch(stored, chart, rec);
                }
            }
        }
        return null;
    }

    static boolean validGeneration(PackageIndexStore.StoredIndex stored, ChickPkgConfig.State.PackageRecord rec) {
        try {
            String delegation = PackageService.storedDelegation(rec);
            if (!stored.signed()) return delegation.isEmpty() && rec.trustedIpnsId.isBlank()
                    && rec.authenticatedPackageId.isBlank();
            var index = stored.index();
            var env = index.signature();
            if (env == null || env.signedAtEpochMs() != stored.signedAtEpochMs()) return false;
            String digest = LocalPackageSigner.computeFilesDigest(index.toManifestFiles());
            return digest.equals(env.filesDigest()) && digest.equals(stored.signedFilesDigest())
                    && env.ipnsId().equals(stored.signerIpnsId())
                    && (rec.trustedIpnsId.isBlank() || rec.trustedIpnsId.equals(env.ipnsId()))
                    && (rec.authenticatedPackageId.isBlank() || rec.authenticatedPackageId.equals(env.id()))
                    && (rec.signedFilesDigest.isBlank() || rec.signedFilesDigest.equals(digest))
                    && rec.signedAtEpochMs <= env.signedAtEpochMs()
                    && index.verify(rec.trustedIpnsId, delegation).valid();
        } catch (IOException | IllegalArgumentException invalid) {
            return false;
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
                var cfg = ChickPkgConfig.load(dataDir);
                snap = new Snapshot(cfg, ChickPkgConfig.State.loadSnapshot(dataDir), orderedIndexes(cfg, true));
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
            var mf = rel == null ? null : rec.files.get(rel);
            String rootCid = mf != null && !mf.sourceCid().isBlank() ? mf.sourceCid() : rec.lastCid;
            found.add(new Candidate(rec.id, rel, "direct", rootCid, !rec.signedFilesDigest.isBlank(), rec.stale));
        }
        boolean local = !found.isEmpty();
        var parents = new ArrayList<Candidate>();
        for (var stored : snap.indexes()) {
            var rec = snap.state().packages.get(stored.id());
            if (rec != null && !rec.resolvedCid.isBlank() && !rec.resolvedCid.equals(stored.rootCid())) continue;
            if (rec != null ? !validGeneration(stored, rec) : stored.signed()) continue;
            for (var c : stored.index().charts()) {
                if (sha != null ? sha.equals(c.sha256()) : m.equals(c.md5())) {
                    found.add(new Candidate(stored.id(), c.path(), "direct", stored.rootCid(), stored.signed(), stored.stale()));
                } else if (includeParent && (sha != null && c.orgSha256().contains(sha)
                        || m != null && c.orgMd5().contains(m))) {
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
    private static Path localChart(Path ipfsRoot, ChickPkgConfig.State.PackageRecord rec, String sha256, String md5) {
        String sha = lower(sha256);
        String m = lower(md5);
        // A requested SHA-256 is never satisfied through an MD5 index entry.
        String rel = sha != null ? rec.chartHashIndex.get("sha256:" + sha)
                : m != null ? rec.chartHashIndex.get("md5:" + m) : null;
        if (rel == null || rec.name == null || rec.name.isBlank()) return null;
        try {
            Path dir = PathSafety.validateContainedChildDir(ipfsRoot, PathSafety.validatePackageName(rec.name));
            Path p = PathSafety.resolveContained(dir, rel);
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && matchesChartHash(p, sha, m))
                return p.toAbsolutePath().normalize();
        } catch (IOException ignored) {
            // Unreadable or unsafe paths are not hits.
        }
        return null;
    }

    private static String shortHash(String hash) {
        if (hash == null || hash.isBlank()) return "-";
        String s = hash.trim();
        return s.length() <= 12 ? s : s.substring(0, 12);
    }

    /**
     * Handles an on-demand protocol v1 download request safely:
     * - Transfers under the WAL lock only; waits up to 2 s for it or for the data lock, then fails with {@link DataLockBusyException}
     * - Order: local chart index (0 RPC), stored subscription indexes (lazy song-unit PARTIAL_APPLY install),
     *   legacy hints, then NotFoundException (0 Kubo RPCs) when no source exists
     * - Verifies embedded signatures and required publisher trust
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
        try (var wal = AtomicFiles.acquireWalLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                cancel == null ? null : cancel::isCancelled)) {
            ChickPkgConfig cfg;
            Path ipfsRoot;
            ChickPkgConfig.State state;
            try (var data = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                    cancel == null ? null : cancel::isCancelled)) {
                cfg = service.config();
                ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
                new WalUpdater(dataDir, ipfsRoot, null).recoverIfNeeded();
                state = ChickPkgConfig.State.loadSnapshot(dataDir);
            }
            PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
            Files.createDirectories(ipfsRoot);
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
                WalUpdater updater = new WalUpdater(dataDir, ipfsRoot, kubo);

                Path baseDir = null;
                List<Path> allCharts = new ArrayList<>();
                String resolvedIpfs = source.ipfsHint();
                String resolvedAppend = source.appendIpfsHint();
                boolean hasAppend = resolvedAppend != null && !resolvedAppend.isBlank();

                if (resolvedIpfs != null && !resolvedIpfs.isBlank()) {
                    KuboClient.ParsedAddress parsed = KuboClient.parseAddress(resolvedIpfs);
                    PackageService.delegation(parsed);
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
                    // A CID or conflicting IPNS hint for an already delegated generation must preserve both verification layers.
                    String existingDelegation = existingRec == null ? "" : PackageService.storedDelegation(existingRec);
                    if (!existingDelegation.isEmpty()) {
                        if ("ipns".equals(parsed.kind())) {
                            if (!existingDelegation.equals(PackageService.delegation(parsed))) {
                                throw new IOException("Conflicting IPNS delegation for existing on-demand package: " + pkgId);
                            }
                        } else {
                            resolvedIpfs = "ipns://" + existingDelegation;
                            parsed = KuboClient.parseAddress(resolvedIpfs);
                        }
                    }
                    var trust = PackageService.sourceTrust(parsed, state, rec);
                    rec.address = resolvedIpfs;
                    rec.resolvedCid = cid;
                    rec.resolvedAtEpochMs = System.currentTimeMillis();
                    var rootMeta = PackageService.probeRootMetadata(kubo, cid);
                    var generation = service.verifiedGeneration(kubo, cid, pkgId, cancel, rootMeta, state, rec, trust);
                    var manifest = generation.manifest();
                    if (generation.index() != null) PackageIndexStore.validateGenerationPaths(dataDir, pkgId);
                    baseDir = PathSafety.validateContainedChildDir(ipfsRoot, pkgId);
                    final Path targetBaseDir = baseDir;
                    ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(rec.files, manifest.files, baseDir, cfg.includeBga, cfg.preserveOrig);
                    WalUpdater.StagingVerifier verifier = hasAppend ? WalUpdater.StagingVerifier.NONE : payloadDir -> {
                        Set<String> replaced = new HashSet<>();
                        for (var a : plan.downloads()) replaced.add(a.path().toLowerCase(Locale.ROOT));
                        for (var a : plan.deletions()) replaced.add(a.path().toLowerCase(Locale.ROOT));
                        List<Path> candidates = new ArrayList<>();
                        collectChartsUnder(payloadDir, candidates);
                        if (Files.isDirectory(targetBaseDir, LinkOption.NOFOLLOW_LINKS)) {
                            List<Path> existingCharts = new ArrayList<>();
                            collectChartsUnder(targetBaseDir, existingCharts);
                            Path normBase = targetBaseDir.toAbsolutePath().normalize();
                            for (Path ep : existingCharts) {
                                String rel = normBase.relativize(ep.toAbsolutePath().normalize()).toString().replace('\\', '/');
                                if (!replaced.contains(rel.toLowerCase(Locale.ROOT))) candidates.add(ep);
                            }
                        }
                        for (Path p : candidates) {
                            if (matchesChartHash(p, sha256, md5)) return;
                        }
                        throw new PackageService.NotFoundException("Downloaded IPFS content did not contain requested chart hash");
                    };
                    var applied = updater.applyLocked(cfg, state, rec, cid, manifest, plan, cfg.seeding,
                            cfg.includeBga, cancel, progress, verifier, generation.toml(), false, result -> {
                                if (generation.index() != null) service.saveGeneration(rec, generation);
                            });
                    allCharts.addAll(applied.addedOrUpdatedCharts());
                    collectChartsUnder(baseDir, allCharts);
                }

                if (hasAppend) {
                    if (baseDir == null) {
                        baseDir = findBaseFolderByParentMd5(state, ipfsRoot, source.parentMd5());
                    }
                    if (baseDir == null) {
                        throw new PackageService.PolicyRefusedException("Diff package requires base song folder (org_md5 not found locally)");
                    }
                    List<Path> diffCharts = stageAndCommitAppendIpfs(
                            kubo, state, ipfsRoot, baseDir, resolvedAppend, sha256, md5, cfg, cancel, progress);
                    allCharts.addAll(diffCharts);
                }

                LinkedHashSet<Path> uniqueAll = new LinkedHashSet<>(allCharts);
                List<Path> matched = new ArrayList<>();
                for (Path p : uniqueAll) {
                    if (matchesChartHash(p, sha256, md5)) {
                        matched.add(p);
                    }
                }
                if (matched.isEmpty()) {
                    throw new PackageService.NotFoundException("Downloaded IPFS content did not contain requested chart hash");
                }
                return new PackageService.DownloadOutcome(List.copyOf(matched), new ArrayList<>(uniqueAll));
            }
        } catch (AtomicFiles.LockBusyException e) {
            throw new DataLockBusyException("Data lock busy: another chick-pkg write still holds it after "
                    + AtomicFiles.DEFAULT_LOCK_WAIT_MS + " ms", e);
        } catch (java.io.InterruptedIOException e) {
            if (cancel != null) cancel.throwIfCancelled();
            throw e;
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
                .map(c -> new ChickPkgManifest.ChartEntry(c.path(), c.md5(), c.sha256(), c.orgMd5(), c.orgSha256())).toList();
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
            var updater = new WalUpdater(dataDir, ipfsRoot, kubo);
            applied = updater.applyLocked(cfg, state, rec, stored.rootCid(), subset, plan, cfg.seeding,
                    cfg.includeBga, cancel, progress, verifier, null, true, null);
        }
        Path installed = PathSafety.resolveContained(packageDir, chartPath).toAbsolutePath().normalize();
        if (!matchesChartHash(installed, sha256, md5))
            throw new PackageService.NotFoundException("Installed song did not contain requested chart hash");
        var all = new LinkedHashSet<Path>();
        all.add(installed);
        all.addAll(applied.addedOrUpdatedCharts());
        return new PackageService.DownloadOutcome(List.of(installed), List.copyOf(all));
    }

    private static ChickPkgConfig.State.PackageRecord findOwnerRecord(ChickPkgConfig.State state, Path ipfsRoot,
            Path baseDir) {
        Path normBase = baseDir.toAbsolutePath().normalize();
        for (var rec : state.packages.values()) {
            if (rec.name == null || rec.name.isBlank()) continue;
            try {
                Path candidate = PathSafety.validateContainedChildDir(ipfsRoot, rec.name).toAbsolutePath().normalize();
                if (normBase.equals(candidate) || normBase.startsWith(candidate)) {
                    return rec;
                }
            } catch (IOException ignored) {}
        }
        return null;
    }

    private static boolean indexAppendedCharts(ChickPkgConfig.State.PackageRecord owner, Path ipfsRoot,
            List<Path> diffCharts) throws IOException {
        if (owner == null || diffCharts == null || diffCharts.isEmpty()) return false;
        Path ownerDir = PathSafety.validateContainedChildDir(ipfsRoot, owner.name).toAbsolutePath().normalize();
        boolean updated = false;
        for (Path chart : diffCharts) {
            Path normChart = chart.toAbsolutePath().normalize();
            if (!normChart.startsWith(ownerDir) || !Files.isRegularFile(normChart, LinkOption.NOFOLLOW_LINKS)) continue;
            String rel = ownerDir.relativize(normChart).toString().replace('\\', '/');
            owner.chartHashIndex.put("sha256:" + ThreeWayDiff.sha256OfFile(normChart), rel);
            owner.chartHashIndex.put("md5:" + PackageService.md5OfFile(normChart), rel);
            updated = true;
        }
        return updated;
    }

    /**
     * Stages an entire appendIpfs diff (single file or nested directory) in an isolated staging dir,
     * verifies the requested chart hash BEFORE touching baseDir, backs up colliding files to .orig if enabled,
     * and commits files and chartHashIndex through the 4-stage append WAL.
     */
    private List<Path> stageAndCommitAppendIpfs(
            KuboClient kubo,
            ChickPkgConfig.State state,
            Path ipfsRoot,
            Path baseDir,
            String appendIpfsHint,
            String sha256,
            String md5,
            ChickPkgConfig cfg,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        String baseRel = relativeToRoot(ipfsRoot.toAbsolutePath().normalize(), baseDir);
        PathSafety.resolveContained(ipfsRoot, baseRel);
        KuboClient.ParsedAddress diffAddr = KuboClient.parseAddress(appendIpfsHint);
        var candidate = new ChickPkgConfig.State.PackageRecord();
        var trust = PackageService.sourceTrust(diffAddr, state, candidate);
        String diffCid = "cid".equals(diffAddr.kind()) ? diffAddr.target() : kubo.resolveName(diffAddr.target());
        Path stagingDir = Files.createTempDirectory(ipfsRoot, ".staging-diff-");
        Path payloadRoot = stagingDir.resolve("payload");
        Path payloadBase = PathSafety.resolveContained(payloadRoot, baseRel);

        Map<String, Path> stagedRelToFile = new LinkedHashMap<>();
        try {
            var rootMeta = PackageService.probeRootMetadata(kubo, diffCid);
            List<KuboClient.LsLink> links = rootMeta.links();
            boolean indexed = rootMeta.hasIndex();
            if (!indexed && trust.requiresSignature()) throw new IOException("Missing signature for trusted package");
            if (links.isEmpty()) {
                Path tmp = stagingDir.resolve("single-payload");
                kubo.catToFile(diffCid, tmp, MAX_CHART_BYTES, null, null, cancel, progress);
                String ext = looksLikeJson(tmp) ? ".bmson" : ".bms";
                String rel = PathSafety.normalizeRelativePath(diffCid.substring(0, Math.min(20, diffCid.length())) + ext);
                Path finalStaged = PathSafety.resolveContained(payloadBase, rel);
                Files.createDirectories(finalStaged.getParent());
                ChickPkgConfig.moveWithBackoff(tmp, finalStaged);
                stagedRelToFile.put(rel, finalStaged);
            } else {
                Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
                if (indexed) {
                    var manifest = service.verifiedGeneration(kubo, diffCid, "append", cancel, rootMeta,
                            state, candidate, trust).manifest();
                    tree.putAll(manifest.files);
                    tree.remove(ChickPkgToml.FILE_NAME);
                } else {
                    service.walkLsTree(kubo, links, "", tree, new ArrayList<>(), cancel);
                }
                PathSafety.checkCaseCollisions(tree.keySet());
                long needed = 0;
                for (var f : tree.values()) needed = Math.addExact(needed, Math.max(0, f.fileSize()));
                WalUpdater.requireSpace(stagingDir, needed);
                for (var entry : tree.entrySet()) {
                    String rel = entry.getKey();
                    var descriptor = entry.getValue();
                    if (cancel != null) cancel.throwIfCancelled();
                    Path staged = PathSafety.resolveContained(payloadBase, rel);
                    long statSize = indexed ? descriptor.fileSize() : kubo.statFileSize(diffCid + "/" + rel);
                    kubo.catToFile(diffCid + "/" + rel, staged, Long.MAX_VALUE,
                            statSize >= 0 ? statSize : null, indexed ? descriptor.sha256() : null, cancel, progress);
                    WalUpdater.verifyChartMd5(descriptor, staged);
                    stagedRelToFile.put(rel, staged);
                }
            }

            // Verify requested chart hash inside staging BEFORE modifying baseDir!
            boolean hasMatch = false;
            for (var e : stagedRelToFile.entrySet()) {
                if (PathSafety.isChartPath(e.getKey()) && matchesChartHash(e.getValue(), sha256, md5)) {
                    hasMatch = true;
                    break;
                }
            }
            if (!hasMatch) {
                DebugLog.log("staging.verify", "kind=append cid=" + diffCid + " outcome=fail cleaned=true");
                throw new PackageService.NotFoundException("appendIpfs payload did not contain requested chart hash");
            }
            DebugLog.log("staging.verify", "kind=append cid=" + diffCid + " outcome=pass");

            try (var data = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                    cancel == null ? null : cancel::isCancelled)) {
                var current = WalUpdater.recheck(dataDir, cfg, state);
                Path checkedBase = PathSafety.resolveContained(ipfsRoot, baseRel);
                if (!Files.isDirectory(checkedBase, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Append base directory disappeared during staging");
                if (cancel != null) cancel.throwIfCancelled();
                return commitAppend(dataDir, ipfsRoot, checkedBase, stagingDir, diffCid, stagedRelToFile,
                        cfg.preserveOrig, current, managedPaths(current, ipfsRoot, checkedBase),
                        WalUpdater.FaultInjector.NONE, true);
            }
        } finally {
            if (!ChickPkgConfig.hasPendingJournal(dataDir)) {
                WalUpdater.deleteTree(stagingDir);
            }
        }
    }

    record AppendMove(Path staged, Path target, Path backup) {}

    @FunctionalInterface
    interface MoveOp {
        void move(Path src, Path dst) throws IOException;
    }

    @FunctionalInterface
    private interface UndoAppend {
        void run() throws IOException;
    }

    private static Set<String> managedPaths(ChickPkgConfig.State state, Path root, Path baseDir) {
        var paths = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        Path normBase = baseDir.toAbsolutePath().normalize();
        for (var rec : state.packages.values()) {
            if (rec.files.isEmpty() || rec.name == null || rec.name.isBlank()) continue;
            try {
                Path owner = PathSafety.validateContainedChildDir(root, rec.name).toAbsolutePath().normalize();
                if (!normBase.startsWith(owner)) continue;
                for (String path : rec.files.keySet()) paths.add(owner.resolve(path).normalize().toString());
            } catch (IOException ignored) {}
        }
        return paths;
    }

    private static void checkAppendTarget(Path target, Set<String> managed) throws IOException {
        String name = target.getFileName().toString();
        if (PathSafety.isReservedMetadataPath(name) || "chick-pkg.json".equalsIgnoreCase(name)
                || managed.contains(target.toString()))
            throw new PackageService.PolicyRefusedException("Refusing to overwrite managed file: " + name);
    }

    static List<Path> commitAppend(Path dataDir, Path ipfsRoot, Path baseDir, Path stagingDir,
            String targetCid, Map<String, Path> staged, boolean preserveOrig, ChickPkgConfig.State state,
            Set<String> managed, WalUpdater.FaultInjector faultInjector, boolean recoverOnFailure) throws IOException {
        WalUpdater.FaultInjector injector = faultInjector == null ? WalUpdater.FaultInjector.NONE : faultInjector;
        Path normRoot = ipfsRoot.toAbsolutePath().normalize();
        Path normBase = baseDir.toAbsolutePath().normalize();
        String baseRel = relativeToRoot(normRoot, normBase);
        String packageName = PathSafety.validatePackageName(baseRel.split("/", 2)[0]);
        String stagingDirName = stagingDir.getFileName().toString();
        ChickPkgConfig.State.PackageRecord owner = state == null ? null : findOwnerRecord(state, normRoot, normBase);
        String packageId = owner == null ? "" : owner.id;
        Map<String, Object> prevRecordSnapshot = owner == null ? null : owner.toMap();

        // Pre-validate targets and collect missing directories before writing any journal or reserving .orig names.
        Map<String, Path> targetByKey = new LinkedHashMap<>();
        Set<Path> directories = new LinkedHashSet<>();
        Set<String> reservedRelLower = new HashSet<>();
        for (var entry : staged.entrySet()) {
            Path target = PathSafety.resolveContained(normBase, entry.getKey());
            for (Path p = target; !p.equals(normBase); p = p.getParent()) checkAppendTarget(p, managed);
            collectMissingParents(target.getParent(), directories);
            targetByKey.put(entry.getKey(), target);
            reservedRelLower.add(relativeToRoot(normRoot, target).toLowerCase(Locale.ROOT));
        }
        List<String> createdDirRels = new ArrayList<>();
        for (Path dir : directories) {
            String dirRel = relativeToRoot(normRoot, dir);
            createdDirRels.add(dirRel);
            reservedRelLower.add(dirRel.toLowerCase(Locale.ROOT));
        }

        List<AppendMove> moves = new ArrayList<>();
        List<Path> charts = new ArrayList<>();
        Set<Path> backups = new HashSet<>();
        for (var entry : staged.entrySet()) {
            Path target = targetByKey.get(entry.getKey());
            Path backup = null;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!preserveOrig || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new PackageService.PolicyRefusedException(
                            "Refusing to overwrite existing file in base folder: " + entry.getKey());
                }
                backup = WalUpdater.nextOrigPath(normRoot, target, reservedRelLower);
                checkAppendTarget(backup, managed);
                backups.add(backup);
            }
            moves.add(new AppendMove(entry.getValue(), target, backup));
            if (PathSafety.isChartPath(entry.getKey())) charts.add(target.toAbsolutePath().normalize());
        }

        for (AppendMove move : moves) {
            if (backups.contains(move.target()) || (move.backup() != null && directories.contains(move.backup()))) {
                throw new IOException("Append conflicts with backup: " + move.target());
            }
        }

        List<String> createdTargetRels = new ArrayList<>();
        List<Map<String, Object>> origBackupEntries = new ArrayList<>();
        for (AppendMove move : moves) {
            String targetRel = relativeToRoot(normRoot, move.target());
            if (move.backup() == null) {
                createdTargetRels.add(targetRel);
            } else {
                Map<String, Object> pair = new LinkedHashMap<>();
                pair.put("target", targetRel);
                pair.put("backup", relativeToRoot(normRoot, move.backup()));
                origBackupEntries.add(pair);
            }
        }

        Path journalFile = dataDir.toAbsolutePath().normalize().resolve("tx.journal");
        try {
            // Stage 1: STAGING
            injector.beforeStageTransition(WalUpdater.Stage.STAGING);
            WalUpdater.writeAppendJournal(dataDir, normRoot, WalUpdater.Stage.STAGING, packageId, packageName,
                    targetCid, stagingDirName, List.of(), List.of(), List.of(), prevRecordSnapshot);

            // Stage 2: BACKUP_OLD (journal BEFORE copying any .orig backup; keep targets intact until MOVED_NEW)
            injector.beforeStageTransition(WalUpdater.Stage.BACKUP_OLD);
            WalUpdater.writeAppendJournal(dataDir, normRoot, WalUpdater.Stage.BACKUP_OLD, packageId, packageName,
                    targetCid, stagingDirName, createdTargetRels, createdDirRels, origBackupEntries, prevRecordSnapshot);
            for (AppendMove move : moves) {
                if (move.backup() != null) {
                    copyDurableExclusive(move.target(), move.backup());
                }
            }

            // Stage 3: MOVED_NEW (journal BEFORE first mutation; persist state.json BEFORE COMMITTED)
            injector.beforeStageTransition(WalUpdater.Stage.MOVED_NEW);
            WalUpdater.writeAppendJournal(dataDir, normRoot, WalUpdater.Stage.MOVED_NEW, packageId, packageName,
                    targetCid, stagingDirName, createdTargetRels, createdDirRels, origBackupEntries, prevRecordSnapshot);
            for (Path dir : directories) {
                Files.createDirectory(dir);
            }
            for (AppendMove move : moves) {
                Path target = move.target();
                if (move.backup() == null) {
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Target appeared during staging: " + relativeToRoot(normRoot, target));
                    }
                } else if (!WalUpdater.sameContent(target, move.backup())) {
                    throw new IOException("Local file changed during staging: " + relativeToRoot(normRoot, target));
                }
                ChickPkgConfig.moveWithBackoff(move.staged(), target);
            }
            if (state != null && indexAppendedCharts(owner, normRoot, charts)) {
                state.save(dataDir);
            }

            // Stage 4: COMMITTED
            injector.beforeStageTransition(WalUpdater.Stage.COMMITTED);
            WalUpdater.writeAppendJournal(dataDir, normRoot, WalUpdater.Stage.COMMITTED, packageId, packageName,
                    targetCid, stagingDirName, List.of(), List.of(), List.of(), null);
            WalUpdater.deleteTree(stagingDir);
            ChickPkgConfig.deleteWithBackoff(journalFile);
            return charts;
        } catch (IOException | RuntimeException failure) {
            if (recoverOnFailure && ChickPkgConfig.hasPendingJournal(dataDir)) {
                try {
                    new WalUpdater(dataDir, normRoot, null).recoverLocked();
                } catch (IOException | RuntimeException recovery) {
                    failure.addSuppressed(recovery);
                }
            }
            throw failure;
        }
    }

    private static void copyDurableExclusive(Path source, Path destination) throws IOException {
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Backup path already exists: " + destination);
        }
        try (var in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
             var out = java.nio.channels.FileChannel.open(destination,
                     StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) {
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, n);
                while (bb.hasRemaining()) out.write(bb);
            }
            out.force(true);
        }
    }

    private static String relativeToRoot(Path normRoot, Path path) throws IOException {
        Path norm = path.toAbsolutePath().normalize();
        if (!norm.startsWith(normRoot) || norm.equals(normRoot)) {
            throw new IOException("Append path escapes ipfsRoot: " + path);
        }
        return PathSafety.normalizeRelativePath(normRoot.relativize(norm).toString().replace('\\', '/'));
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

    static void applyAppend(List<AppendMove> moves, Set<Path> directories, MoveOp mover) throws IOException {
        MoveOp moveOp = mover == null ? ChickPkgConfig::moveWithBackoff : mover;
        Deque<UndoAppend> undo = new ArrayDeque<>();
        try {
            for (Path dir : directories) {
                Files.createDirectory(dir);
                undo.push(() -> ChickPkgConfig.deleteWithBackoff(dir));
            }
            for (AppendMove move : moves) {
                Path target = move.target();
                if (move.backup() != null) {
                    moveOp.move(target, move.backup());
                    undo.push(() -> ChickPkgConfig.moveWithBackoff(move.backup(), target));
                }
                moveOp.move(move.staged(), target);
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

    private static Path findExistingChart(ChickPkgConfig.State state, Path ipfsRoot, String sha256, String md5) {
        for (ChickPkgConfig.State.PackageRecord rec : state.packages.values()) {
            Path p = localChart(ipfsRoot, rec, sha256, md5);
            if (p != null) return p;
        }
        return null;
    }

    private static Path findBaseFolderByParentMd5(ChickPkgConfig.State state, Path ipfsRoot, List<String> parentMd5) {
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
