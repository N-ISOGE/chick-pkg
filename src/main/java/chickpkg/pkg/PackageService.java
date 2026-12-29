package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.pkg.ChickPkgConfig.State.PeerPinRecord;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * High-level orchestration for subscriptions (sync / unpin / status) and on-demand song downloads.
 */
public final class PackageService {
    public static final long MAX_CHART_BYTES = 64L << 20; // Matches host DownloadedChartValidator.MAX_CHART_BYTES

    public record SyncSummary(
            String id,
            String name,
            String resolvedCid,
            boolean upToDate,
            int downloadedFiles,
            int deletedFiles,
            int origBackups,
            List<Path> addedCharts,
            List<String> warnings
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("resolvedCid", resolvedCid);
            m.put("upToDate", upToDate);
            m.put("downloadedFiles", downloadedFiles);
            m.put("deletedFiles", deletedFiles);
            m.put("origBackups", origBackups);
            m.put("addedCharts", addedCharts.stream().map(Path::toString).toList());
            m.put("warnings", warnings);
            return m;
        }
    }

    public record DownloadOutcome(List<Path> matchedCharts, List<Path> allCharts) {}

    public record SubpackageFileSlot(
            ChickPkgConfig.State.SubpackageRecord ownerRecord,
            String childRelPath
    ) {}

    public record ResolvedPackage(
            ChickPkgManifest manifest,
            Map<String, String> sourceCidPaths,
            Map<String, String> fileOwnerKeys,
            Map<String, ChickPkgConfig.State.SubpackageRecord> subpackages,
            Map<String, SubpackageFileSlot> childFileSlots
    ) {}

    private static final class ResourceBudget {
        private final ChickPkgManifest.Limits limits;
        private long remainingDownloadBytes;
        private long remainingExtractBytes;
        private int entryCount;

        ResourceBudget(ChickPkgManifest.Limits limits) {
            this.limits = limits;
            this.remainingDownloadBytes = limits.maxPackageDownloadBytes();
            this.remainingExtractBytes = limits.maxTotalExtractBytes();
        }

        void consumeEntry() throws IOException {
            if (entryCount >= limits.maxEntries()) {
                throw new IOException("Entry count exceeds limit (" + limits.maxEntries() + ")");
            }
            entryCount++;
        }

        long maxReadBytes(long cap) throws IOException {
            long allowed = Math.min(cap, Math.min(limits.maxSingleFileBytes(), remainingDownloadBytes));
            if (allowed < 0) {
                throw new IOException("Total package download exceeds limit (" + limits.maxPackageDownloadBytes() + ")");
            }
            return allowed;
        }

        void consumeDownloadBytes(long bytes) throws IOException {
            if (bytes > limits.maxSingleFileBytes()) {
                throw new IOException("Single file exceeds limit (" + limits.maxSingleFileBytes() + "): " + bytes);
            }
            if (bytes > remainingDownloadBytes) {
                throw new IOException("Total package download exceeds limit (" + limits.maxPackageDownloadBytes() + ")");
            }
            remainingDownloadBytes -= bytes;
        }

        void consumeExtractBytes(long bytes) throws IOException {
            if (bytes > limits.maxSingleFileBytes()) {
                throw new IOException("Single file exceeds limit (" + limits.maxSingleFileBytes() + "): " + bytes);
            }
            if (bytes > remainingExtractBytes) {
                throw new IOException("Total package size exceeds extraction limit (" + limits.maxTotalExtractBytes() + ")");
            }
            remainingExtractBytes -= bytes;
        }

        long maxHashBytes() throws IOException {
            long allowed = Math.min(limits.maxSingleFileBytes(), Math.min(remainingDownloadBytes, remainingExtractBytes));
            if (allowed < 0) {
                throw new IOException("Total package size exceeds limit");
            }
            return allowed;
        }
    }

    private final Path dataDir;
    private final Path gameBaseDir;
    private final ChickPkgManifest.Limits limits;
    private final int maxSubpackageDepth;

    public PackageService(Path dataDir, Path gameBaseDir) {
        this(dataDir, gameBaseDir, ChickPkgManifest.Limits.DEFAULT, PackageSigner.DEFAULT_MAX_SUBPACKAGE_DEPTH);
    }

    public PackageService(Path dataDir, Path gameBaseDir, ChickPkgManifest.Limits limits) {
        this(dataDir, gameBaseDir, limits, PackageSigner.DEFAULT_MAX_SUBPACKAGE_DEPTH);
    }

    public PackageService(Path dataDir, Path gameBaseDir, ChickPkgManifest.Limits limits, int maxSubpackageDepth) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.gameBaseDir = gameBaseDir.toAbsolutePath().normalize();
        this.limits = limits;
        this.maxSubpackageDepth = maxSubpackageDepth;
    }

    private record ConfigStamp(Path file, java.nio.file.attribute.FileTime modified, long size, Object key) {}
    private ConfigStamp stamp;
    private ChickPkgConfig cached;

    synchronized ChickPkgConfig config() throws IOException {
        Path file = dataDir.resolve("config.toml");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) file = dataDir.resolve("config.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            stamp = null;
            return ChickPkgConfig.load(dataDir);
        }
        var attr = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
        var current = new ConfigStamp(file, attr.lastModifiedTime(), attr.size(), attr.fileKey());
        if (!current.equals(stamp)) {
            cached = ChickPkgConfig.load(dataDir);
            stamp = current;
        }
        return cached;
    }

    public KuboClient openKubo() throws IOException {
        return openKubo(config());
    }

    public KuboClient openKubo(ChickPkgConfig cfg) throws IOException {
        String token = cfg.kuboBearerToken;
        if (!cfg.authTokenEnv.isEmpty() && (token == null || token.isBlank())) {
            String envVal = System.getenv(cfg.authTokenEnv);
            if (envVal == null || envVal.isBlank()) {
                throw new IOException("Environment variable " + cfg.authTokenEnv + " is not set");
            }
            token = envVal.trim();
        }
        return new KuboClient(
                URI.create(cfg.kuboEndpoint),
                token,
                cfg.localNodeOnly,
                KuboClient.DEFAULT_CONTROL_TIMEOUT,
                KuboClient.DEFAULT_STREAM_IDLE_TIMEOUT
        );
    }

    public KuboClient.VersionInfo checkVersion() throws IOException {
        ChickPkgConfig cfg = config();
        try (KuboClient kubo = openKubo(cfg)) {
            return kubo.version();
        }
    }

    public List<SyncSummary> syncSubscriptions(
            String targetIdOrNull,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        try (AutoCloseable ignored = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig cfg = config();
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            List<SyncSummary> results = new ArrayList<>();
            List<Path> allAddedCharts = new ArrayList<>();
            try (KuboClient kubo = openKubo(cfg)) {
                WalUpdater updater = new WalUpdater(dataDir, ipfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
                updater.recoverIfNeeded();
                ChickPkgConfig.State state = ChickPkgConfig.State.load(dataDir);
                cfg.updateSubscriptions(state, dataDir);
                for (ChickPkgConfig.Subscription sub : cfg.subscriptions) {
                    if (!sub.enabled()) continue;
                    if (targetIdOrNull != null && !targetIdOrNull.isBlank() && !sub.id().equals(targetIdOrNull)) {
                        continue;
                    }
                    SyncSummary s = syncOne(sub, cfg, state, ipfsRoot, kubo, updater, cancel, progress);
                    results.add(s);
                    allAddedCharts.addAll(s.addedCharts());
                }
            }
            if (!allAddedCharts.isEmpty()) {
                ChickPkgConfig.appendPendingAddedChartsLocked(dataDir, allAddedCharts);
            }
            return results;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private SyncSummary syncOne(
            ChickPkgConfig.Subscription sub,
            ChickPkgConfig cfg,
            ChickPkgConfig.State state,
            Path ipfsRoot,
            KuboClient kubo,
            WalUpdater updater,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        ChickPkgConfig.State.PackageRecord rec = state.packages.get(sub.id());
        if (rec == null) {
            rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = sub.id();
            rec.name = PathSafety.validatePackageName(sub.name());
        } else {
            // Keep the WAL rollback snapshot independent of the candidate signer and CID.
            rec = ChickPkgConfig.State.PackageRecord.fromMap(sub.id(), rec.toMap());
        }
        rec.address = sub.source();
        KuboClient.ParsedAddress parsed = KuboClient.parseAddress(sub.source());
        String resolvedCid;
        List<String> extraWarnings = new ArrayList<>();
        if ("cid".equals(parsed.kind())) {
            resolvedCid = parsed.target();
        } else {
            try {
                resolvedCid = kubo.resolveName(parsed.target());
            } catch (IOException e) {
                if (rec.lastCid != null && !rec.lastCid.isBlank()) {
                    extraWarnings.add("Name resolution failed; keeping cached CID " + rec.lastCid + ": " + e.getMessage());
                    return new SyncSummary(sub.id(), rec.name, rec.lastCid, true, 0, 0, 0, List.of(), extraWarnings);
                }
                throw e;
            }
        }

        rec.lifecycle = ChickPkgConfig.PackageLifecycle.SYNCING;
        // Older state omitted excluded files, so refresh the manifest when that information is absent.
        boolean same = resolvedCid.equals(rec.lastCid) && !rec.files.isEmpty();
        ResolvedPackage resolved;
        if (!same && rec.lastCid != null && !rec.lastCid.isBlank())
            rec.lifecycle = ChickPkgConfig.PackageLifecycle.UPDATE_AVAILABLE;
        String trusted = "ipns".equals(parsed.kind()) && parsed.target().startsWith("k51")
                ? parsed.target() : rec.trustedIpnsId;
        var links = kubo.listDir(resolvedCid, false);
        boolean signed = links.stream().anyMatch(l -> PackageSigner.SIG_FILE_NAME.equals(l.name()));
        if (!signed && !trusted.isBlank()) throw new IOException("Missing signature for trusted package");
        if (!signed && same && rec.subpackages.isEmpty() && (rec.includeBga || rec.tracksExclusions)) {
            Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
            rec.files.forEach((path, f) -> files.put(path, new ChickPkgManifest.FileEntry(
                    path, f.fileSize(), f.sha256(), f.category(), f.preserve())));
            ChickPkgManifest cachedManifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, rec.id, rec.name, "",
                    "", List.of(), files, List.of());
            resolved = singlePackageResolved(cachedManifest, rec.id, resolvedCid);
        } else {
            resolved = resolvePackageTree(kubo, resolvedCid, rec.id, rec.name, cancel, links, signed ? rec : null,
                    rec.subpackages, trusted, parsed);
        }
        ChickPkgManifest manifest = resolved.manifest();
        extraWarnings.addAll(manifest.cp932Warnings.stream().map(p -> "Non-CP932 path (LR2 compatibility warning): " + p).toList());

        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, PathSafety.validatePackageName(rec.name));
        Map<String, ChickPkgConfig.State.ManagedFile> prevAllFiles = rec.collectAllManagedFiles();
        ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(prevAllFiles, manifest.files, packageDir, cfg.includeBga, cfg.preserveOrig);
        rec.lifecycle = ChickPkgConfig.PackageLifecycle.APPLYING;
        WalUpdater.ApplyResult applied;
        try {
            applied = updater.apply(state, rec, resolvedCid, resolved, plan, cfg.seeding, cfg.includeBga, cancel, progress,
                    WalUpdater.StagingVerifier.NONE);
        } catch (IOException | RuntimeException failure) {
            // Roll back incomplete moves before the failed job becomes visible to the caller.
            try {
                updater.recoverIfNeeded();
            } catch (IOException | RuntimeException recovery) {
                failure.addSuppressed(recovery);
            }
            throw failure;
        }
        List<String> allWarnings = new ArrayList<>(extraWarnings);
        allWarnings.addAll(applied.warnings());
        return new SyncSummary(
                sub.id(),
                rec.name,
                resolvedCid,
                same && applied.downloadedFiles() == 0 && applied.deletedFiles() == 0,
                applied.downloadedFiles(),
                applied.deletedFiles(),
                applied.origBackups(),
                applied.addedOrUpdatedCharts(),
                allWarnings
        );
    }

    public enum UnpinScope { BOTH, SUBSCRIPTION_ONLY, PUBLISHED_ONLY }

    public record UnpinResult(String id, boolean pinsRemoved, boolean mfsRemoved,
            boolean mfsDriftBlocked, String warning) {}

    public record RemoveResult(String id, Path deletedDir, boolean filesDeleted, boolean pinsRemoved,
            boolean mfsRemoved, boolean mfsDriftBlocked, boolean kuboOfflineSkipped, String warning) {}

    public static final class KuboOfflineOnRemoveException extends IOException {
        public KuboOfflineOnRemoveException(String message, Throwable cause) { super(message, cause); }
    }

    public record KeyExportApproval(String endpoint, String peerId, boolean allowUnknownPeer) {}

    public UnpinResult unpinSubscription(String id) throws IOException {
        return unpinTarget(id, UnpinScope.BOTH);
    }

    public UnpinResult unpinTarget(String id, UnpinScope scope) throws IOException {
        Objects.requireNonNull(scope, "scope");
        boolean includeSub = scope != UnpinScope.PUBLISHED_ONLY;
        boolean includePub = scope != UnpinScope.SUBSCRIPTION_ONLY;
        try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig.State.load(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var rec = includeSub ? state.packages.get(id) : null;
            boolean hasPub = includePub && state.published.containsKey(id);
            if (rec == null && !hasPub)
                return new UnpinResult(id, false, false, false, "Unknown target");
            try (var kubo = openKubo(config())) {
                String peerId = kubo.tryPeerId().orElse("");
                var peer = state.peerState(peerId);
                record UnpinTargetEntry(ChickPkgConfig.State.OwnerKey owner, PeerPinRecord pins) {}
                var targets = new ArrayList<UnpinTargetEntry>();
                if (rec != null) {
                    var owner = new ChickPkgConfig.State.OwnerKey(
                            "ON_DEMAND".equals(rec.origin)
                                    ? ChickPkgConfig.State.OwnerKind.ON_DEMAND
                                    : ChickPkgConfig.State.OwnerKind.SUBSCRIPTION,
                            id);
                    var pins = PinOwnership.packagePins(state, peerId, rec);
                    targets.add(new UnpinTargetEntry(owner, pins));
                    if (!pins.pinnedCid.isBlank() || !pins.directPins.isEmpty()) {
                        rec.pinnedCid = "";
                        rec.directPins.clear();
                    }
                }
                if (peer != null && hasPub && peer.published.containsKey(id)) {
                    targets.add(new UnpinTargetEntry(
                            new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.PUBLISHED, id),
                            peer.published.get(id)));
                }
                boolean removed = false, unlinked = false, blocked = false;
                String warning = "";
                for (var entry : targets) {
                    var pins = entry.pins();
                    removed |= !pins.pinnedCid.isBlank() || !pins.directPins.isEmpty();
                    PinOwnership.replacePins(kubo, state, peerId, entry.owner(), pins, "", Set.of(), null);
                    if (!pins.mfsPath.isBlank()) {
                        try {
                            if (PinOwnership.removeLink(kubo, state, peerId, entry.owner(), pins)) unlinked = true;
                            else blocked = true;
                        } catch (IOException e) {
                            warning = "MFS removal failed: " + e.getMessage();
                        }
                    }
                }
                if (!peerId.isBlank() && state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
                else if (peerId.isBlank() && !state.kuboPeers.isEmpty()) warning = "Peer unavailable, scoped records retained";
                state.save(dataDir);
                if (blocked) warning = "DRIFT_MFS: foreign entry retained. " + warning;
                return new UnpinResult(id, removed, unlinked, blocked, warning.trim());
            }
        }
    }

    public RemoveResult removeSubscription(String id, boolean allowOffline) throws IOException {
        return removeSubscription(id, allowOffline, null);
    }

    public RemoveResult removeSubscription(String id, boolean allowOffline, Path expectedDir) throws IOException {
        if (id == null || id.isBlank()) throw new IOException("Subscription ID is required");
        try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
            if (Files.exists(dataDir.resolve("tx.journal"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Pending transaction journal exists; run sync or recovery before removing subscriptions");
            }
            ChickPkgConfig.State.load(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var cfg = ChickPkgConfig.load(dataDir);
            var sub = cfg.subscriptions.stream().filter(s -> id.equals(s.id())).findFirst().orElse(null);
            var rec = state.packages.get(id);
            if (sub == null && rec == null) {
                return new RemoveResult(id, null, false, false, false, false, false, "Unknown subscription");
            }

            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
            boolean installed = rec != null && (!rec.lastCid.isBlank() || !rec.files.isEmpty());
            Path pkgDir = null;
            String safeName = null;
            List<String> warnings = new ArrayList<>();
            if (installed && rec.name != null && !rec.name.isBlank()) {
                Path normCurrentRoot = ipfsRoot.toAbsolutePath().normalize();
                if (rec.installRoot != null && !rec.installRoot.isBlank()
                        && !Path.of(rec.installRoot).toAbsolutePath().normalize().equals(normCurrentRoot)) {
                    warnings.add("Skipped deleting folder: installed under different root (" + rec.installRoot + ")");
                } else {
                    safeName = PathSafety.validatePackageName(rec.name);
                    Path candidate = PathSafety.validateContainedChildDir(ipfsRoot, safeName);
                    if (expectedDir != null
                            && !expectedDir.toAbsolutePath().normalize().equals(candidate.toAbsolutePath().normalize())) {
                        warnings.add("Skipped deleting folder: save folder changed before removal");
                    } else {
                        pkgDir = candidate;
                    }
                }
            }

            boolean pinsRemoved = false, mfsRemoved = false, mfsBlocked = false, offlineSkipped = false;

            // Check whether this subscription actually has any pin/MFS state to release on Kubo.
            boolean hasKuboState = rec != null && (!rec.pinnedCid.isBlank() || !rec.directPins.isEmpty()
                    || state.kuboPeers.values().stream().anyMatch(p -> {
                        var pr = p.packages.get(id);
                        return pr != null && !pr.isEmpty();
                    }));

            if (hasKuboState) {
                try (var kubo = openKubo(cfg)) {
                    String peerId = kubo.tryPeerId().orElse("");
                    var owner = new ChickPkgConfig.State.OwnerKey(
                            "ON_DEMAND".equals(rec.origin)
                                    ? ChickPkgConfig.State.OwnerKind.ON_DEMAND
                                    : ChickPkgConfig.State.OwnerKind.SUBSCRIPTION,
                            id);
                    var pins = PinOwnership.packagePins(state, peerId, rec);
                    pinsRemoved = !pins.pinnedCid.isBlank() || !pins.directPins.isEmpty();
                    PinOwnership.replacePins(kubo, state, peerId, owner, pins, "", Set.of(), null);
                    if (!pins.mfsPath.isBlank()) {
                        if (PinOwnership.removeLink(kubo, state, peerId, owner, pins)) mfsRemoved = true;
                        else {
                            mfsBlocked = true;
                            warnings.add("DRIFT_MFS: foreign entry retained");
                        }
                    }
                    var peer = peerId.isBlank() ? null : state.kuboPeers.get(peerId);
                    if (peer != null && pins.isEmpty()) peer.packages.remove(id);
                } catch (IOException e) {
                    if (!isConnectivityFailure(e)) {
                        throw e;
                    }
                    if (!allowOffline) {
                        throw new KuboOfflineOnRemoveException(
                                "Kubo unreachable; pins/MFS could not be released: " + e.getMessage(), e);
                    }
                    offlineSkipped = true;
                    warnings.add("Kubo offline: pins/MFS on node were not released");
                }
            }

            boolean filesDeleted = false;
            if (pkgDir != null) {
                Path normPkgDir = resolveComparablePath(pkgDir);
                boolean overlapsPublishedSource = state.published.values().stream()
                        .filter(p -> p.localDir != null && !p.localDir.isBlank())
                        .anyMatch(p -> {
                            Path pubDir = resolveComparablePath(Path.of(p.localDir));
                            return pubDir.equals(normPkgDir)
                                    || pubDir.startsWith(normPkgDir)
                                    || normPkgDir.startsWith(pubDir);
                        });
                if (overlapsPublishedSource) {
                    warnings.add("Skipped deleting folder overlapping published source directory");
                } else if (Files.exists(pkgDir, LinkOption.NOFOLLOW_LINKS)) {
                    PathSafety.rejectSymlinkOrReparsePoint(pkgDir);
                    WalUpdater.deleteTree(pkgDir);
                    filesDeleted = true;
                }
                if (safeName != null && !overlapsPublishedSource) {
                    Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safeName);
                    if (Files.exists(stagingDir, LinkOption.NOFOLLOW_LINKS)) {
                        WalUpdater.deleteTree(stagingDir);
                    }
                }
            }

            state.packages.remove(id);
            Set<String> unreferencedBlobs = state.removeAssetOwnersForPackage(id);
            if (!mfsBlocked) {
                for (var peer : state.kuboPeers.values()) {
                    var pr = peer.packages.get(id);
                    if (pr != null && pr.isEmpty()) peer.packages.remove(id);
                }
            }
            cfg.subscriptions.removeIf(s -> id.equals(s.id()));
            state.save(dataDir);
            for (String sha : unreferencedBlobs) {
                SharedAssetStore.deleteBlobIfUnreferenced(ipfsRoot, state, sha);
            }
            cfg.saveLocked(dataDir);
            return new RemoveResult(id, pkgDir, filesDeleted, pinsRemoved, mfsRemoved, mfsBlocked,
                    offlineSkipped, String.join("; ", warnings));
        }
    }

    private static Path resolveComparablePath(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException ignored) {
            return p.toAbsolutePath().normalize();
        }
    }

    private static boolean isConnectivityFailure(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.SocketException || t instanceof java.net.UnknownHostException
                    || t instanceof java.net.http.HttpTimeoutException || t instanceof javax.net.ssl.SSLException) {
                return true;
            }
            String msg = t.getMessage() == null ? "" : t.getMessage().toLowerCase(Locale.ROOT);
            if (msg.contains("connect") || msg.contains("connection refused") || msg.contains("timed out")
                    || msg.contains("unreachable") || msg.contains("stalled")) {
                return true;
            }
        }
        return false;
    }

    public void unpinRawCid(String cid) throws IOException {
        if (!KuboClient.isValidCid(cid)) throw new IOException("Invalid CID: " + cid);
        try (var lock = acquireDataLockWaiting(dataDir, 2000L)) {
            ChickPkgConfig.State.load(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var cfg = config();
            try (var kubo = openKubo(cfg)) {
                String peerId = kubo.tryPeerId().orElse("");
                if (state.isCidPinnedByAny(peerId, cid)) {
                    throw new PolicyRefusedException("CID is owned by a managed package or publication; unpin by ID instead");
                }
                KuboClient.PinKind kind = kubo.pinType(cid);
                if (kind == KuboClient.PinKind.RECURSIVE) kubo.pinRemove(cid, true);
                else if (kind == KuboClient.PinKind.DIRECT || kind == KuboClient.PinKind.UNKNOWN) kubo.pinRemove(cid, false);
            }
        }
    }

    private static java.io.Closeable acquireDataLockWaiting(Path dataDir, long maxWaitMs) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
        while (true) {
            try {
                return ChickPkgConfig.acquireDataLock(dataDir);
            } catch (IOException e) {
                if (System.nanoTime() >= deadline || e.getMessage() == null
                        || !e.getMessage().contains("already in progress")) {
                    throw e;
                }
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for data lock", ie);
                }
            }
        }
    }

    public String acknowledgePeer(String expectedPeerId) throws IOException {
        try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig.State.load(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            try (var kubo = openKubo(config())) {
                String peerId = kubo.tryPeerId().orElse("");
                if (peerId.isBlank()) throw new IOException("Kubo PeerID unavailable");
                if (expectedPeerId != null && !expectedPeerId.isBlank() && !expectedPeerId.equals(peerId)) {
                    throw new IOException("Kubo PeerID mismatch: expected " + expectedPeerId + ", got " + peerId);
                }
                if (!state.lastActivePeerId.isBlank() && !state.lastActivePeerId.equals(peerId)) {
                    state.keyExportPendingPeerId = peerId;
                }
                state.lastActivePeerId = peerId;
                state.save(dataDir);
                return peerId;
            }
        }
    }

    public static String verifyKeyExportTarget(KuboClient kubo, ChickPkgConfig cfg, ChickPkgConfig.State state,
            KeyExportApproval approval) throws IOException {
        String currentPeer = kubo.tryPeerId().orElse("");
        if (approval != null) {
            if (approval.endpoint() != null && !approval.endpoint().isBlank()
                    && !approval.endpoint().equals(cfg.kuboEndpoint)) {
                throw new IOException("Kubo RPC endpoint changed after confirmation");
            }
            if (!approval.peerId().isBlank()) {
                if (!approval.peerId().equals(currentPeer)) {
                    throw new IOException("Kubo PeerID changed after confirmation: expected "
                            + approval.peerId() + ", got " + (currentPeer.isBlank() ? "<unknown>" : currentPeer));
                }
                return currentPeer;
            }
            if (!approval.allowUnknownPeer() || !currentPeer.isBlank()) {
                throw new IOException("Kubo PeerID state changed after confirmation; please re-confirm");
            }
            return "";
        }
        boolean remote = !KuboClient.isLoopbackUri(kubo.endpoint());
        boolean peerUnknown = currentPeer.isBlank();
        boolean peerChanged = (!state.lastActivePeerId.isBlank() && !peerUnknown
                && !state.lastActivePeerId.equals(currentPeer))
                || (!peerUnknown && currentPeer.equals(state.keyExportPendingPeerId));
        if (remote || peerChanged || peerUnknown) {
            throw new IOException("Key export requires explicit peer confirmation (--confirm-peer "
                    + (peerUnknown ? "<unknown>" : currentPeer) + ")");
        }
        return currentPeer;
    }

    public boolean importKeyToKubo(ChickPkgKeyStore.KeyRecord key, KeyExportApproval approval) throws IOException {
        try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig.State.load(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var cfg = config();
            try (var kubo = openKubo(cfg)) {
                String existing = kubo.keyList().get(key.name());
                if (key.ipnsId().equals(existing)) return true;
                if (existing != null) {
                    throw new IOException("Kubo already has a different key named '" + key.name() + "'");
                }
                String confirmedPeer = verifyKeyExportTarget(kubo, cfg, state, approval);
                String id = kubo.keyImportPkcs8Pem(key.name(), ChickPkgKeyStore.toPkcs8Pem(key));
                if (!key.ipnsId().equals(id)) throw new IOException("Imported Kubo key ID mismatch");
                if (!confirmedPeer.isBlank()) {
                    state.lastActivePeerId = confirmedPeer;
                    if (confirmedPeer.equals(state.keyExportPendingPeerId)) state.keyExportPendingPeerId = "";
                    state.save(dataDir);
                }
                return false;
            }
        }
    }

    public enum NodeReconcileState { UNCHECKED, CHECKING, ONLINE, DEGRADED, KUBO_OFFLINE }
    public enum DriftKind { DRIFT_PIN, DRIFT_MFS, DRIFT_KEY, KEY_MISMATCH, PEER_CHANGED }

    public record PackageReconcileEntry(
            String id, String name, String origin, String lifecycle,
            String localStatus, boolean localDrift, String seedingState, String lastCid,
            String pinnedCid, String mfsPath, String mfsCid, String actualMfsCid,
            EnumSet<DriftKind> drifts, List<String> details) {
        public Map<String, Object> toMap() {
            var result = new LinkedHashMap<String, Object>();
            result.put("id", id);
            result.put("name", name);
            result.put("origin", origin);
            result.put("lifecycle", lifecycle);
            result.put("localStatus", localStatus);
            result.put("localDrift", localDrift);
            result.put("seedingState", seedingState);
            result.put("lastCid", lastCid);
            result.put("pinnedCid", pinnedCid);
            result.put("mfsPath", mfsPath);
            result.put("mfsCid", mfsCid);
            result.put("actualMfsCid", actualMfsCid);
            result.put("drifts", drifts.stream().map(Enum::name).toList());
            result.put("details", details);
            return result;
        }
    }

    public record PublishedReconcileEntry(
            String id, String name, String version, String localDir,
            String localStatus, boolean localDrift, String cid, String pinnedCid,
            String mfsPath, String actualMfsCid, String keyName, String ipnsId,
            EnumSet<DriftKind> drifts, List<String> details) {
        public Map<String, Object> toMap() {
            var result = new LinkedHashMap<String, Object>();
            result.put("id", id);
            result.put("name", name);
            result.put("version", version);
            result.put("localDir", localDir);
            result.put("localStatus", localStatus);
            result.put("localDrift", localDrift);
            result.put("cid", cid);
            result.put("pinnedCid", pinnedCid);
            result.put("mfsPath", mfsPath);
            result.put("actualMfsCid", actualMfsCid);
            result.put("keyName", keyName);
            result.put("ipnsId", ipnsId);
            result.put("drifts", drifts.stream().map(Enum::name).toList());
            result.put("details", details);
            return result;
        }
    }

    public record ReconcileReport(
            NodeReconcileState nodeState, String kuboVersion, String endpoint, String peerId,
            String previousPeerId, boolean peerChanged, long checkedAtEpochMs, boolean hasLegacyUnattributed,
            List<PackageReconcileEntry> packages, List<PublishedReconcileEntry> published,
            EnumSet<DriftKind> keyDrifts, List<String> keyDetails) {
        public Map<String, Object> toMap() {
            var result = new LinkedHashMap<String, Object>();
            result.put("nodeState", nodeState.name());
            result.put("kuboVersion", kuboVersion);
            result.put("endpoint", endpoint);
            result.put("peerId", peerId);
            result.put("previousPeerId", previousPeerId);
            result.put("peerChanged", peerChanged);
            result.put("checkedAtEpochMs", checkedAtEpochMs);
            result.put("hasLegacyUnattributed", hasLegacyUnattributed);
            result.put("packages", packages.stream().map(PackageReconcileEntry::toMap).toList());
            result.put("published", published.stream().map(PublishedReconcileEntry::toMap).toList());
            result.put("keyDrifts", keyDrifts.stream().map(Enum::name).toList());
            result.put("keyDetails", keyDetails);
            return result;
        }
    }

    private static final class Audit {
        final EnumSet<DriftKind> drifts = EnumSet.noneOf(DriftKind.class);
        final List<String> details = new ArrayList<>();
        String actual = "";
        boolean incomplete;
        int pinsChecked;

        void checkKey(Map<String, String> keys, String name, String expected) {
            if (keys == null || name.isBlank()) return;
            if (!keys.containsKey(name)) {
                drifts.add(DriftKind.DRIFT_KEY);
                details.add("Missing Kubo key: " + name);
            } else if (!expected.equals(keys.get(name))) {
                drifts.add(DriftKind.KEY_MISMATCH);
                details.add("Different Kubo key ID: " + name);
            }
        }

        void checkNode(KuboClient kubo, PeerPinRecord pins, boolean changed,
                KuboClient.CancellationToken token) throws IOException {
            if (changed) drifts.add(DriftKind.PEER_CHANGED);
            var targets = new LinkedHashSet<>(pins.directPins);
            if (!pins.pinnedCid.isBlank()) targets.add(pins.pinnedCid);
            List<String> recursiveTargets = new ArrayList<>();
            List<String> anyTargets = new ArrayList<>();
            for (String path : targets) {
                boolean recursive = pins.directPins.isEmpty() || !path.equals(pins.pinnedCid);
                if (recursive) recursiveTargets.add(path);
                else anyTargets.add(path);
            }
            pinsChecked += targets.size();
            try {
                for (String missing : kubo.findMissingPins(recursiveTargets, true, token)) {
                    drifts.add(DriftKind.DRIFT_PIN);
                    details.add("Missing pin: " + missing);
                }
                for (String missing : kubo.findMissingPins(anyTargets, false, token)) {
                    drifts.add(DriftKind.DRIFT_PIN);
                    details.add("Missing pin: " + missing);
                }
            } catch (IOException e) {
                incomplete = true;
                details.add("Pin check failed: " + e.getMessage());
            }
            if (!pins.mfsPath.isBlank()) {
                try {
                    actual = kubo.filesStat(pins.mfsPath).orElse("");
                    if (actual.isEmpty() || !actual.equals(pins.mfsCid)) {
                        drifts.add(DriftKind.DRIFT_MFS);
                        details.add("Missing or different MFS entry: " + pins.mfsPath);
                    }
                } catch (IOException e) {
                    incomplete = true;
                    details.add("MFS check failed: " + e.getMessage());
                }
            }
        }
    }

    private static String localStatus(ChickPkgConfig.State.PackageRecord rec, Path root,
            boolean verify, KuboClient.CancellationToken token, List<String> details) throws IOException {
        switch (rec.lifecycle) {
            case RECOVERY_PENDING, CLEANUP_PENDING -> { return rec.lifecycle.name(); }
            default -> {}
        }
        boolean drift = false;
        for (var entry : rec.collectAllManagedFiles().entrySet()) {
            token.throwIfCancelled();
            var file = entry.getValue();
            if (file.state() != ChickPkgConfig.FileState.MANAGED) continue;
            try {
                Path dir = PathSafety.resolveContained(root, rec.name);
                Path path = PathSafety.resolveContained(dir, entry.getKey());
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Files.size(path) == file.fileSize()
                        && (!verify || ThreeWayDiff.sha256OfFile(path).equalsIgnoreCase(file.sha256()))) continue;
                details.add("Missing or changed file: " + entry.getKey());
            } catch (IOException e) {
                details.add("Cannot inspect " + entry.getKey() + ": " + e.getMessage());
            }
            drift = true;
        }
        return drift ? "DRIFT" : "OK";
    }

    public ReconcileReport reconcile(String targetIdOrNull, boolean verifyHashes,
            KuboClient.CancellationToken cancel) throws IOException {
        return reconcile(null, targetIdOrNull, verifyHashes, cancel);
    }

    public ReconcileReport reconcile(ChickPkgConfig overrideCfg, String targetIdOrNull, boolean verifyHashes,
            KuboClient.CancellationToken cancel) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        var token = cancel == null ? new KuboClient.CancellationToken() : cancel;
        token.throwIfCancelled();
        try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
            var cfg = overrideCfg == null ? config() : overrideCfg;
            var state = ChickPkgConfig.State.load(dataDir);
            Path root = cfg.resolveIpfsRoot(gameBaseDir);
            String previous = state.lastActivePeerId;
            var packages = new ArrayList<PackageReconcileEntry>();
            var published = new ArrayList<PublishedReconcileEntry>();
            var keys = new Audit();
            int totalPinsChecked = 0;
            try (var kubo = openKubo(cfg)) {
                var health = kubo.healthCheck();
                var node = switch (health.get("nodeState").toString()) {
                    case "ONLINE" -> NodeReconcileState.ONLINE;
                    case "OFFLINE" -> NodeReconcileState.KUBO_OFFLINE;
                    default -> NodeReconcileState.DEGRADED;
                };
                boolean reachable = node != NodeReconcileState.KUBO_OFFLINE;
                String peerId = "";
                Map<String, String> remote = null;
                if (reachable) {
                    try {
                        peerId = kubo.tryPeerId().orElse("");
                    } catch (IOException e) {
                        node = NodeReconcileState.DEGRADED;
                        keys.details.add("Peer check failed: " + e.getMessage());
                    }
                    token.throwIfCancelled();
                    try {
                        remote = kubo.keyList();
                    } catch (IOException e) {
                        node = NodeReconcileState.DEGRADED;
                        keys.details.add("Key check failed: " + e.getMessage());
                    }
                    if (remote != null) {
                        for (var key : ChickPkgKeyStore.listKeys(dataDir))
                            keys.checkKey(remote, key.name(), key.ipnsId());
                    }
                }
                boolean changed = !peerId.isBlank() && !previous.isBlank() && !previous.equals(peerId);
                var peer = state.kuboPeers.getOrDefault(reachable ? peerId : previous,
                        new ChickPkgConfig.State.PeerKuboState());
                for (var rec : state.packages.values()) {
                    token.throwIfCancelled();
                    if (targetIdOrNull != null && !targetIdOrNull.equals(rec.id)) continue;
                    var audit = new Audit();
                    String status = localStatus(rec, root, verifyHashes, token, audit.details);
                    var pins = peer.packages.getOrDefault(rec.id, new PeerPinRecord());
                    if (peerId.isBlank() && state.kuboPeers.isEmpty())
                        pins = PinOwnership.packagePins(state, "", rec);
                    if (reachable) audit.checkNode(kubo, pins, changed, token);
                    totalPinsChecked += audit.pinsChecked;
                    if (audit.incomplete) node = NodeReconcileState.DEGRADED;
                    String seeding = !pins.directPins.isEmpty() ? "PINNED_INSTALLED"
                            : pins.pinnedCid.isBlank() ? "UNPINNED" : "PINNED_FULL";
                    packages.add(new PackageReconcileEntry(rec.id, rec.name, rec.origin, rec.lifecycle.name(),
                            status, !"OK".equals(status), seeding, rec.lastCid, pins.pinnedCid, pins.mfsPath,
                            pins.mfsCid, audit.actual, audit.drifts, audit.details));
                }
                for (var pub : state.published.values()) {
                    token.throwIfCancelled();
                    if (targetIdOrNull != null && !targetIdOrNull.equals(pub.id)) continue;
                    var audit = new Audit();
                    var pins = peer.published.getOrDefault(pub.id, new PeerPinRecord());
                    boolean present = !pub.localDir.isBlank()
                            && Files.isDirectory(Path.of(pub.localDir), LinkOption.NOFOLLOW_LINKS);
                    if (!present) audit.details.add("Missing publication directory");
                    if (reachable) {
                        audit.checkNode(kubo, pins, changed, token);
                        audit.checkKey(remote, pub.keyName, pub.ipnsId);
                    }
                    totalPinsChecked += audit.pinsChecked;
                    if (audit.incomplete) node = NodeReconcileState.DEGRADED;
                    published.add(new PublishedReconcileEntry(pub.id, pub.name, pub.version, pub.localDir,
                            present ? "OK" : "MISSING", !present, pub.cid, pins.pinnedCid, pins.mfsPath,
                            audit.actual, pub.keyName, pub.ipnsId, audit.drifts, audit.details));
                }
                token.throwIfCancelled();
                long checkedAt = System.currentTimeMillis();
                if (overrideCfg == null) {
                    // Keep lifecycle overrides from the journal out of the persisted snapshot.
                    var snapshot = Files.exists(dataDir.resolve("tx.journal"), LinkOption.NOFOLLOW_LINKS)
                            ? ChickPkgConfig.State.loadSnapshot(dataDir) : state;
                    if (!peerId.isBlank() && snapshot.lastActivePeerId.isBlank()) snapshot.lastActivePeerId = peerId;
                    snapshot.lastReconciledEpochMs = checkedAt;
                    snapshot.save(dataDir);
                }
                if (DebugLog.isEnabled()) {
                    var allDrifts = EnumSet.noneOf(DriftKind.class);
                    allDrifts.addAll(keys.drifts);
                    packages.forEach(p -> allDrifts.addAll(p.drifts()));
                    published.forEach(p -> allDrifts.addAll(p.drifts()));
                    String driftText = allDrifts.isEmpty() ? "none"
                            : String.join(",", allDrifts.stream().map(Enum::name).toList());
                    DebugLog.logElapsed("reconcile", t0, "endpoint=" + kubo.endpoint() + " node=" + node
                            + " peerId=" + peerId + " previousPeerId=" + previous + " peerChanged=" + changed
                            + " pkgs=" + packages.size() + " pubs=" + published.size()
                            + " pins=" + totalPinsChecked + " drifts=" + driftText);
                }
                return new ReconcileReport(node, health.get("version").toString(), kubo.endpoint().toString(),
                        peerId, previous, changed, checkedAt, !state.legacyUnattributed.isEmpty(),
                        packages, published, keys.drifts, keys.details);
            }
        }
    }

    /** Delegates on-demand protocol v1 chart downloads & append diffs to {@link ChartDownloadService}. */
    public DownloadOutcome downloadByRequest(
            String sha256,
            String md5,
            String ipfsHint,
            String appendIpfsHint,
            List<String> parentMd5,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        return new ChartDownloadService(this, dataDir, gameBaseDir, limits)
                .downloadByRequest(sha256, md5, ipfsHint, appendIpfsHint, parentMd5, cancel, progress);
    }

    private static ResolvedPackage singlePackageResolved(ChickPkgManifest manifest, String packageId, String rootCid) {
        Map<String, String> sourceCidPaths = new LinkedHashMap<>();
        Map<String, String> ownerKeys = new LinkedHashMap<>();
        for (String rel : manifest.files.keySet()) {
            sourceCidPaths.put(rel, rootCid + "/" + rel);
            ownerKeys.put(rel, SharedAssetStore.parentFileOwnerKey(packageId, rel));
        }
        return new ResolvedPackage(manifest, sourceCidPaths, ownerKeys, new LinkedHashMap<>(), new LinkedHashMap<>());
    }

    ChickPkgManifest readManifest(KuboClient kubo, String rootCid, String fallbackId, String fallbackName,
            KuboClient.CancellationToken cancel, List<KuboClient.LsLink> topLinks,
            ChickPkgConfig.State.PackageRecord signedRecord, String trusted) throws IOException {
        return resolvePackageTree(kubo, rootCid, fallbackId, fallbackName, cancel, topLinks, signedRecord,
                signedRecord == null ? Map.of() : signedRecord.subpackages, trusted, null).manifest();
    }

    public ResolvedPackage resolvePackageTree(
            KuboClient kubo,
            String rootCid,
            String fallbackId,
            String fallbackName,
            KuboClient.CancellationToken cancel,
            List<KuboClient.LsLink> topLinks,
            ChickPkgConfig.State.PackageRecord signedRecord,
            Map<String, ChickPkgConfig.State.SubpackageRecord> prevSubpackages,
            String trusted,
            KuboClient.ParsedAddress parsedAddress
    ) throws IOException {
        ResourceBudget budget = new ResourceBudget(limits);
        if (topLinks.stream().anyMatch(l -> ChickPkgToml.FILE_NAME.equals(l.name()) && !l.isDirectory())) {
            var meta = ChickPkgToml.parse(kubo.catString(rootCid + "/" + ChickPkgToml.FILE_NAME,
                    KuboClient.MAX_MANIFEST_BYTES, cancel));
            Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
            walkLsTree(kubo, rootCid, "", tree, new ArrayList<>(), meta, budget);
            PathSafety.checkCaseCollisions(tree.keySet());
            var result = BgaClassifier.classify(meta, List.copyOf(tree.keySet()), List.of(), null, rel -> {
                byte[] bytes = kubo.catBytes(rootCid + "/" + rel,
                        budget.maxReadBytes(MAX_CHART_BYTES), cancel);
                budget.consumeDownloadBytes(bytes.length);
                return bytes;
            });
            var ownFiles = new LinkedHashMap<>(result.files());
            if (signedRecord != null) {
                // Remote classification has no local file sizes or hashes. Stream even policy-excluded files.
                for (var entry : ownFiles.entrySet()) {
                    var f = entry.getValue();
                    var hash = kubo.hashFile(rootCid + "/" + f.path(), budget.maxHashBytes(), cancel);
                    budget.consumeDownloadBytes(hash.bytes());
                    budget.consumeExtractBytes(hash.bytes());
                    entry.setValue(new ChickPkgManifest.FileEntry(f.path(), hash.bytes(), hash.sha256(), f.category(), f.preserve()));
                }
            }
            var parentManifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, meta.id, meta.name, meta.version,
                    "", List.of(), ownFiles, result.cp932Warnings());
            PackageSigner.SignedEnvelope parentEnvelope = null;
            if (signedRecord != null) {
                parentEnvelope = verifyRemote(kubo, rootCid, parentManifest, meta.subpackages, signedRecord, trusted, cancel);
            }
            if (meta.subpackages.isEmpty()) {
                return singlePackageResolved(parentManifest, fallbackId, rootCid);
            }

            validateSubpackageMounts(meta.subpackages, ownFiles.keySet());

            Map<String, ChickPkgManifest.FileEntry> allFiles = new LinkedHashMap<>(ownFiles);
            List<ChickPkgManifest.ChartEntry> allCharts = new ArrayList<>();
            List<String> allCp932Warnings = new ArrayList<>(result.cp932Warnings());
            Map<String, String> sourceCidPaths = new LinkedHashMap<>();
            Map<String, String> fileOwnerKeys = new LinkedHashMap<>();
            for (String rel : ownFiles.keySet()) {
                sourceCidPaths.put(rel, rootCid + "/" + rel);
                fileOwnerKeys.put(rel, SharedAssetStore.parentFileOwnerKey(fallbackId, rel));
            }
            Map<String, ChickPkgConfig.State.SubpackageRecord> resolvedSubs = new LinkedHashMap<>();
            Map<String, SubpackageFileSlot> childFileSlots = new LinkedHashMap<>();

            Set<String> visited = new HashSet<>();
            visited.add("id:" + meta.id);
            visited.add("cid:" + rootCid);
            if (parsedAddress != null && "ipns".equals(parsedAddress.kind()) && !parsedAddress.target().isBlank()) {
                visited.add("ipns:" + parsedAddress.target());
            }

            Map<String, ChickPkgConfig.State.SubpackageRecord> prevMap = prevSubpackages == null ? Map.of() : prevSubpackages;
            for (ChickPkgToml.SubpackageRef ref : meta.subpackages) {
                ChickPkgConfig.State.SubpackageRecord childRec = resolveSubpackage(
                        kubo, ref, parentEnvelope, fallbackId, "", "", prevMap.get(ref.id()),
                        visited, 1, budget, cancel,
                        allFiles, allCharts, allCp932Warnings, sourceCidPaths, fileOwnerKeys, childFileSlots
                );
                resolvedSubs.put(childRec.id, childRec);
            }
            PathSafety.checkCaseCollisions(allFiles.keySet());
            ChickPkgManifest combined = new ChickPkgManifest(
                    ChickPkgManifest.SCHEMA_VERSION, meta.id, meta.name, meta.version,
                    "", allCharts, allFiles, allCp932Warnings);
            return new ResolvedPackage(combined, sourceCidPaths, fileOwnerKeys, resolvedSubs, childFileSlots);
        }
        boolean hasManifest = topLinks.stream().anyMatch(l -> "chick-pkg.json".equals(l.name()) && !l.isDirectory());
        if (hasManifest) {
            String raw = kubo.catString(rootCid + "/chick-pkg.json", KuboClient.MAX_MANIFEST_BYTES, cancel);
            var manifest = ChickPkgManifest.parse(raw, limits);
            for (var f : manifest.files.values()) {
                budget.consumeEntry();
                budget.consumeExtractBytes(f.fileSize());
            }
            if (signedRecord != null) {
                if (manifest.files.containsKey(PackageSigner.SIG_FILE_NAME))
                    throw new IOException("Manifest must not install its own signature as payload");
                verifyRemote(kubo, rootCid, manifest, List.of(), signedRecord, trusted, cancel);
            }
            return singlePackageResolved(manifest, fallbackId, rootCid);
        }

        if (signedRecord != null) throw new IOException("Signed package requires a manifest");
        // Legacy CID without chick-pkg.json: traverse with resolve-type=true
        Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
        List<String> cp932Warnings = new ArrayList<>();
        walkLsTree(kubo, rootCid, "", files, cp932Warnings, null, budget);
        if (files.isEmpty()) {
            throw new IOException("No files found in IPFS CID: " + rootCid);
        }
        PathSafety.checkCaseCollisions(files.keySet());
        var legacy = new ChickPkgManifest(
                ChickPkgManifest.SCHEMA_VERSION,
                PathSafety.validatePackageName(fallbackId),
                PathSafety.validatePackageName(fallbackName),
                "legacy",
                "",
                List.of(),
                files,
                cp932Warnings
        );
        return singlePackageResolved(legacy, fallbackId, rootCid);
    }

    private ChickPkgConfig.State.SubpackageRecord resolveSubpackage(
            KuboClient kubo,
            ChickPkgToml.SubpackageRef ref,
            PackageSigner.SignedEnvelope parentEnvelope,
            String rootPackageId,
            String parentMountPrefix,
            String parentSubIdChain,
            ChickPkgConfig.State.SubpackageRecord prevChild,
            Set<String> visitedAncestors,
            int depth,
            ResourceBudget budget,
            KuboClient.CancellationToken cancel,
            Map<String, ChickPkgManifest.FileEntry> allFiles,
            List<ChickPkgManifest.ChartEntry> allCharts,
            List<String> allCp932Warnings,
            Map<String, String> sourceCidPaths,
            Map<String, String> fileOwnerKeys,
            Map<String, SubpackageFileSlot> childFileSlots
    ) throws IOException {
        if (cancel != null) cancel.throwIfCancelled();
        if (depth > maxSubpackageDepth) {
            throw new IOException("Subpackage recursion depth exceeds limit (" + maxSubpackageDepth + "): " + ref.id());
        }
        String normSubPath = PathSafety.normalizeRelativePath(ref.path());
        if (visitedAncestors.contains("id:" + ref.id()) || visitedAncestors.contains(ref.id())) {
            throw new IOException("Subpackage cycle detected: " + ref.id());
        }
        if (ref.isPinned() && (visitedAncestors.contains("cid:" + ref.cid()) || visitedAncestors.contains(ref.cid()))) {
            throw new IOException("Subpackage cycle detected: " + ref.id() + " (" + ref.cid() + ")");
        }
        String resolveIpns = "";
        String childCid;
        if (ref.isPinned()) {
            childCid = ref.cid();
        } else if (ref.isDynamic()) {
            if (!ref.ipns().isEmpty()) {
                resolveIpns = ref.ipns();
            } else if (!ref.publicKey().isEmpty()) {
                byte[] rawPub = Base64.getDecoder().decode(ref.publicKey());
                resolveIpns = ChickPkgKeyStore.ipnsIdFromRawPublicKey(rawPub);
            } else {
                throw new IOException("Dynamic subpackage '" + ref.id() + "' has neither ipns nor public_key");
            }
            if (visitedAncestors.contains("ipns:" + resolveIpns) || visitedAncestors.contains(resolveIpns)) {
                throw new IOException("Subpackage cycle detected on IPNS target: " + ref.id() + " (" + resolveIpns + ")");
            }
            childCid = kubo.resolveName(resolveIpns);
        } else {
            throw new IOException("Subpackage '" + ref.id() + "' has neither pinned cid nor dynamic ipns/public_key");
        }
        if (visitedAncestors.contains("cid:" + childCid) || visitedAncestors.contains(childCid)) {
            throw new IOException("Subpackage cycle detected on CID: " + ref.id() + " (" + childCid + ")");
        }

        List<KuboClient.LsLink> childLinks = kubo.listDir(childCid, false);
        boolean childSigned = childLinks.stream().anyMatch(l -> PackageSigner.SIG_FILE_NAME.equals(l.name()) && !l.isDirectory());
        boolean hasToml = childLinks.stream().anyMatch(l -> ChickPkgToml.FILE_NAME.equals(l.name()) && !l.isDirectory());
        boolean hasJson = childLinks.stream().anyMatch(l -> "chick-pkg.json".equals(l.name()) && !l.isDirectory());

        ChickPkgToml childMeta = null;
        Map<String, ChickPkgManifest.FileEntry> childOwnFiles = new LinkedHashMap<>();
        List<ChickPkgManifest.ChartEntry> childCharts = new ArrayList<>();
        List<String> childCp932 = new ArrayList<>();
        String childVersion = "";
        List<ChickPkgToml.SubpackageRef> childDeclaredSubs = List.of();

        if (hasToml) {
            childMeta = ChickPkgToml.parse(kubo.catString(childCid + "/" + ChickPkgToml.FILE_NAME,
                    KuboClient.MAX_MANIFEST_BYTES, cancel));
            childVersion = childMeta.version;
            childDeclaredSubs = childMeta.subpackages;
            Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
            walkLsTree(kubo, childCid, "", tree, new ArrayList<>(), childMeta, budget);
            PathSafety.checkCaseCollisions(tree.keySet());
            var classified = BgaClassifier.classify(childMeta, List.copyOf(tree.keySet()), List.of(), null, rel -> {
                byte[] bytes = kubo.catBytes(childCid + "/" + rel, budget.maxReadBytes(MAX_CHART_BYTES), cancel);
                budget.consumeDownloadBytes(bytes.length);
                return bytes;
            });
            childOwnFiles.putAll(classified.files());
            childCp932.addAll(classified.cp932Warnings());
            if (childSigned || ref.isDynamic()) {
                for (var entry : childOwnFiles.entrySet()) {
                    var f = entry.getValue();
                    var hash = kubo.hashFile(childCid + "/" + f.path(), budget.maxHashBytes(), cancel);
                    budget.consumeDownloadBytes(hash.bytes());
                    budget.consumeExtractBytes(hash.bytes());
                    entry.setValue(new ChickPkgManifest.FileEntry(f.path(), hash.bytes(), hash.sha256(), f.category(), f.preserve()));
                }
            }
        } else if (hasJson) {
            String raw = kubo.catString(childCid + "/chick-pkg.json", KuboClient.MAX_MANIFEST_BYTES, cancel);
            var childManifest = ChickPkgManifest.parse(raw, limits);
            if ((childSigned || ref.isDynamic()) && childManifest.files.containsKey(PackageSigner.SIG_FILE_NAME)) {
                throw new IOException("Subpackage manifest must not install its own signature as payload: " + ref.id());
            }
            for (var f : childManifest.files.values()) {
                budget.consumeEntry();
                budget.consumeExtractBytes(f.fileSize());
            }
            childVersion = childManifest.version;
            childOwnFiles.putAll(childManifest.files);
            childCharts.addAll(childManifest.charts);
            childCp932.addAll(childManifest.cp932Warnings);
        } else {
            if (childSigned || ref.isDynamic()) {
                throw new IOException("Signed or dynamic subpackage requires a manifest: " + ref.id());
            }
            walkLsTree(kubo, childCid, "", childOwnFiles, childCp932, null, budget);
            PathSafety.checkCaseCollisions(childOwnFiles.keySet());
        }

        PackageSigner.SignedEnvelope childEnv = null;
        String childFilesDigest = null;
        if (childSigned) {
            String sigJson = kubo.catString(childCid + "/" + PackageSigner.SIG_FILE_NAME, KuboClient.MAX_MANIFEST_BYTES, cancel);
            try {
                childEnv = PackageSigner.parseEnvelope(sigJson);
            } catch (IllegalArgumentException e) {
                throw new IOException("Malformed subpackage signature for '" + ref.id() + "'", e);
            }
            childFilesDigest = PackageSigner.computeFilesDigest(childOwnFiles);
        }

        if (parentEnvelope != null) {
            PackageSigner.VerificationResult chainRes = PackageSigner.verifySubpackageChain(
                    parentEnvelope, ref.id(), childCid, childEnv, childFilesDigest, childDeclaredSubs,
                    visitedAncestors, depth, maxSubpackageDepth);
            if (!chainRes.valid()) {
                throw new IOException("Subpackage verification failed for '" + ref.id() + "': " + chainRes.reason());
            }
        } else if (ref.isDynamic()) {
            if (childEnv == null) {
                throw new IOException("Dynamic subpackage '" + ref.id() + "' requires signed child manifest");
            }
            String trustedKey = !ref.publicKey().isEmpty() ? ref.publicKey() : ref.ipns();
            PackageSigner.VerificationResult envRes = PackageSigner.verifyEnvelope(
                    childEnv, ref.id(), childFilesDigest, childDeclaredSubs, trustedKey);
            if (!envRes.valid()) {
                throw new IOException("Dynamic subpackage verification failed for '" + ref.id() + "': " + envRes.reason());
            }
        } else if (childEnv != null) {
            PackageSigner.VerificationResult envRes = PackageSigner.verifyEnvelope(
                    childEnv, ref.id(), childFilesDigest, childDeclaredSubs, null);
            if (!envRes.valid()) {
                throw new IOException("Signed pinned subpackage verification failed for '" + ref.id() + "': " + envRes.reason());
            }
        }

        // Enforce per-child TOFU continuity and rollback protection independently of the parent.
        if (childEnv != null) {
            if (hasToml || hasJson) {
                if (!childEnv.version().equals(childVersion)) {
                    throw new IOException("Signed subpackage version mismatch for '" + ref.id() + "'");
                }
            }
            if (prevChild != null) {
                if (!prevChild.trustedIpnsId.isBlank() && !prevChild.trustedIpnsId.equals(childEnv.ipnsId())) {
                    throw new IOException("Subpackage signer key changed for '" + ref.id() + "'");
                }
                if (!prevChild.authenticatedPackageId.isBlank() && !prevChild.authenticatedPackageId.equals(childEnv.id())) {
                    throw new IOException("Subpackage authenticated package ID changed for '" + ref.id() + "'");
                }
                if (prevChild.signedAtEpochMs > 0 && childEnv.signedAtEpochMs() < prevChild.signedAtEpochMs) {
                    throw new IOException("Subpackage rollback rejected for '" + ref.id()
                            + "': signed_at older than installed version");
                }
            }
        } else if (prevChild != null && !prevChild.trustedIpnsId.isBlank()) {
            throw new IOException("Missing signature for previously trusted subpackage '" + ref.id() + "'");
        }

        String mountPrefix = parentMountPrefix.isEmpty() ? normSubPath : parentMountPrefix + "/" + normSubPath;
        String subIdChain = parentSubIdChain.isEmpty() ? ref.id() : parentSubIdChain + "/" + ref.id();

        var childRec = new ChickPkgConfig.State.SubpackageRecord();
        childRec.id = ref.id();
        childRec.path = normSubPath;
        childRec.lastCid = childCid;
        if (childEnv != null) {
            childRec.trustedIpnsId = childEnv.ipnsId();
            childRec.signedAtEpochMs = childEnv.signedAtEpochMs();
            childRec.authenticatedPackageId = childEnv.id();
            childRec.keyScope = childEnv.keyScope().wireValue();
        }

        for (var e : childOwnFiles.entrySet()) {
            String childRel = e.getKey();
            ChickPkgManifest.FileEntry orig = e.getValue();
            String mountedRel = PathSafety.normalizeRelativePath(mountPrefix + "/" + childRel);
            if (allFiles.containsKey(mountedRel)) {
                throw new IOException("Subpackage file path collision: " + mountedRel);
            }
            allFiles.put(mountedRel, new ChickPkgManifest.FileEntry(
                    mountedRel, orig.fileSize(), orig.sha256(), orig.category(), orig.preserve()));
            sourceCidPaths.put(mountedRel, childCid + "/" + childRel);
            fileOwnerKeys.put(mountedRel, SharedAssetStore.childFileOwnerKey(rootPackageId, subIdChain, childRel));
            childFileSlots.put(mountedRel, new SubpackageFileSlot(childRec, childRel));
        }
        for (var c : childCharts) {
            String mountedChart = PathSafety.normalizeRelativePath(mountPrefix + "/" + c.path());
            allCharts.add(new ChickPkgManifest.ChartEntry(mountedChart, c.md5(), c.sha256(), c.orgMd5(), c.orgSha256()));
        }
        for (String w : childCp932) {
            allCp932Warnings.add(mountPrefix + "/" + w);
        }

        if (!childDeclaredSubs.isEmpty()) {
            validateSubpackageMounts(childDeclaredSubs, childOwnFiles.keySet());
            Set<String> nextVisited = new HashSet<>(visitedAncestors);
            nextVisited.add("id:" + ref.id());
            nextVisited.add("cid:" + childCid);
            if (!resolveIpns.isBlank()) nextVisited.add("ipns:" + resolveIpns);
            Map<String, ChickPkgConfig.State.SubpackageRecord> prevGrandchildren = prevChild == null
                    ? Map.of() : prevChild.subpackages;
            for (ChickPkgToml.SubpackageRef grandRef : childDeclaredSubs) {
                ChickPkgConfig.State.SubpackageRecord grandRec = resolveSubpackage(
                        kubo, grandRef, childEnv, rootPackageId, mountPrefix, subIdChain,
                        prevGrandchildren.get(grandRef.id()),
                        nextVisited, depth + 1, budget, cancel,
                        allFiles, allCharts, allCp932Warnings, sourceCidPaths, fileOwnerKeys, childFileSlots
                );
                childRec.subpackages.put(grandRec.id, grandRec);
            }
        }
        return childRec;
    }

    private static void validateSubpackageMounts(
            List<ChickPkgToml.SubpackageRef> subpackages,
            Set<String> ownFiles
    ) throws IOException {
        List<String> normalizedLower = new ArrayList<>(subpackages.size());
        for (ChickPkgToml.SubpackageRef ref : subpackages) {
            String norm = PathSafety.normalizeRelativePath(ref.path());
            String lower = norm.toLowerCase(Locale.ROOT);
            for (String existing : normalizedLower) {
                if (existing.equals(lower) || existing.startsWith(lower + "/") || lower.startsWith(existing + "/")) {
                    throw new IOException("Overlapping subpackage mount paths: '" + existing + "' and '" + norm + "'");
                }
            }
            normalizedLower.add(lower);
            for (String ownFile : ownFiles) {
                String fileLower = ownFile.toLowerCase(Locale.ROOT);
                if (fileLower.equals(lower) || fileLower.startsWith(lower + "/") || lower.startsWith(fileLower + "/")) {
                    throw new IOException("Subpackage mount path '" + norm + "' overlaps parent file '" + ownFile + "'");
                }
            }
        }
    }

    private static PackageSigner.SignedEnvelope verifyRemote(KuboClient kubo, String cid, ChickPkgManifest manifest,
            List<ChickPkgToml.SubpackageRef> children, ChickPkgConfig.State.PackageRecord candidate,
            String trusted, KuboClient.CancellationToken cancel) throws IOException {
        if (!candidate.trustedIpnsId.isBlank() && trusted.startsWith("k51") && !candidate.trustedIpnsId.equals(trusted))
            throw new IOException("Signer key changed from previously trusted IPNS ID");
        var json = kubo.catString(cid + "/" + PackageSigner.SIG_FILE_NAME, KuboClient.MAX_MANIFEST_BYTES, cancel);
        try {
            var envelope = PackageSigner.parseEnvelope(json);
            var result = PackageSigner.verifyEnvelope(envelope, manifest.id,
                    PackageSigner.computeFilesDigest(manifest.files), children, trusted);
            if (!result.valid()) throw new IOException("Signature verification failed: " + result.reason());
            if (!envelope.version().equals(manifest.version)) throw new IOException("Signed version mismatch");
            if (!candidate.authenticatedPackageId.isBlank() && !candidate.authenticatedPackageId.equals(envelope.id()))
                throw new IOException("Signed package ID differs from previously authenticated package ID");
            if (candidate.signedAtEpochMs > 0 && envelope.signedAtEpochMs() < candidate.signedAtEpochMs)
                throw new IOException("Signed package rollback rejected: signed_at older than installed version");
            candidate.trustedIpnsId = result.ipnsId();
            candidate.keyScope = result.keyScope().wireValue();
            candidate.signedAtEpochMs = envelope.signedAtEpochMs();
            candidate.authenticatedPackageId = envelope.id();
            return envelope;
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed signature", e);
        }
    }

    void walkLsTree(
            KuboClient kubo,
            String cid,
            String prefix,
            Map<String, ChickPkgManifest.FileEntry> out,
            List<String> cp932Warnings
    ) throws IOException {
        walkLsTree(kubo, cid, prefix, out, cp932Warnings, null, new ResourceBudget(limits));
    }

    private void walkLsTree(KuboClient kubo, String cid, String prefix,
            Map<String, ChickPkgManifest.FileEntry> out, List<String> cp932Warnings, ChickPkgToml meta,
            ResourceBudget budget) throws IOException {
        List<KuboClient.LsLink> links = kubo.listDir(cid, true);
        if (meta != null && !meta.absorbNested && !prefix.isEmpty() && links.stream().anyMatch(l ->
                ChickPkgToml.FILE_NAME.equalsIgnoreCase(l.name()) && !l.isDirectory())) return;
        for (KuboClient.LsLink link : links) {
            String rawRel = prefix.isEmpty() ? link.name() : prefix + "/" + link.name();
            String rel = PathSafety.normalizeRelativePath(rawRel);
            boolean isDir = link.isDirectory();
            if (link.isUnknownType()) {
                // Defensive fallback if an endpoint ignores resolve-type=true
                isDir = !kubo.listDir(link.hash(), true).isEmpty();
            }
            if (isDir) {
                if (meta != null && meta.subpackages.stream().anyMatch(s -> s.path().equalsIgnoreCase(rel))) continue;
                walkLsTree(kubo, link.hash(), rel, out, cp932Warnings, meta, budget);
            } else {
                if (meta != null && (PackageSigner.SIG_FILE_NAME.equals(link.name())
                        || (!prefix.isEmpty() && ChickPkgToml.FILE_NAME.equals(link.name())))) continue;
                budget.consumeEntry();
                ChickPkgManifest.Category cat = PathSafety.isChartPath(rel)
                        ? ChickPkgManifest.Category.CHART
                        : ChickPkgManifest.Category.OTHER;
                out.put(rel, new ChickPkgManifest.FileEntry(rel, -1L, "", cat, false));
                if (!PathSafety.isCp932Encodable(rel)) cp932Warnings.add(rel);
            }
        }
    }

    /** MD5 is strictly a legacy non-cryptographic BMS chart-table lookup key, never used for package integrity or signing. */
    @SuppressWarnings("java:S4790")
    public static String md5OfFile(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            return null;
        }
    }

    public static final class NotFoundException extends IOException {
        public NotFoundException(String msg) { super(msg); }
    }

    public static final class PolicyRefusedException extends IOException {
        public PolicyRefusedException(String msg) { super(msg); }
    }
}
