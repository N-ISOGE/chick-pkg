package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.pkg.ChickPkgConfig.SourceKind;
import chickpkg.pkg.ChickPkgConfig.SubscriptionMode;
import chickpkg.pkg.ChickPkgConfig.State.PeerPinRecord;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.util.AtomicFiles;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
            List<String> warnings,
            /** Localizable form of {@code warnings} for UIs; not part of {@link #toMap()}. */
            List<LocalizedMessage> warningMessages
    ) {
        public SyncSummary {
            warningMessages = warningMessages == null ? List.of() : List.copyOf(warningMessages);
        }

        public SyncSummary(String id, String name, String resolvedCid, boolean upToDate, int downloadedFiles,
                int deletedFiles, int origBackups, List<Path> addedCharts, List<String> warnings) {
            this(id, name, resolvedCid, upToDate, downloadedFiles, deletedFiles, origBackups, addedCharts, warnings,
                    warnings == null ? List.of() : warnings.stream().map(LocalizedMessage::fallbackOnly).toList());
        }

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

    private final Path dataDir;
    private final Path gameBaseDir;
    private final ChickPkgManifest.Limits limits;

    public PackageService(Path dataDir, Path gameBaseDir) {
        this(dataDir, gameBaseDir, ChickPkgManifest.Limits.DEFAULT);
    }

    public PackageService(Path dataDir, Path gameBaseDir, ChickPkgManifest.Limits limits) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.gameBaseDir = gameBaseDir.toAbsolutePath().normalize();
        this.limits = limits;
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

    record SourceTrust(String sourceKind, String expectedDelegatedIpns, String trustedSigner) {
        boolean requiresSignature() {
            return !expectedDelegatedIpns.isEmpty() || !trustedSigner.isBlank();
        }
    }

    private static String delegation(KuboClient.ParsedAddress address) throws IOException {
        if (!"ipns".equals(address.kind()) || !address.target().regionMatches(true, 0, "k51", 0, 3)) return "";
        return PackageSigner.validateDelegatedIpns(address.target(), null);
    }

    /** Only the installed generation (including the address of a pre-migration record) defines this constraint. */
    static String storedDelegation(ChickPkgConfig.State.PackageRecord rec) throws IOException {
        if (!rec.delegatedIpns.isEmpty()) {
            if (!rec.sourceKind.isBlank() && !"IPNS".equals(rec.sourceKind))
                throw new IOException("Delegated IPNS conflicts with stored source kind");
            if (rec.trustedIpnsId.isBlank()) throw new IOException("Missing trusted publisher for IPNS generation");
            return PackageSigner.validateDelegatedIpns(rec.delegatedIpns, rec.trustedIpnsId);
        }
        if ("CID".equals(rec.sourceKind) || "DNSLINK".equals(rec.sourceKind)) return "";
        if (rec.sourceKind.isBlank())
            return rec.address == null || rec.address.isBlank() ? "" : delegation(KuboClient.parseAddress(rec.address));
        if ("IPNS".equals(rec.sourceKind)) {
            var address = KuboClient.parseAddress(rec.address);
            if ("ipns".equals(address.kind()) && delegation(address).isEmpty()) return "";
        }
        throw new IOException("Missing or inconsistent stored IPNS delegation");
    }

    /** A new CID gets its own folder, but a package pointer retains its publisher and rollback floor. */
    static SourceTrust sourceTrust(KuboClient.ParsedAddress parsed, ChickPkgConfig.State state,
            ChickPkgConfig.State.PackageRecord candidate) throws IOException {
        String pointer = delegation(parsed);
        if (!pointer.isEmpty()) {
            for (var prior : state.packages.values()) {
                if (prior.trustedIpnsId.isBlank()) continue;
                if (!pointer.equals(prior.delegatedIpns)) {
                    if (prior.address == null || !prior.address.contains(pointer)
                            || !parsed.equals(KuboClient.parseAddress(prior.address))) continue;
                    if (!pointer.equals(storedDelegation(prior)))
                        throw new IOException("Conflicting stored IPNS delegation");
                }
                if (!candidate.trustedIpnsId.isBlank() && !candidate.trustedIpnsId.equals(prior.trustedIpnsId))
                    throw new IOException("Conflicting trusted publishers for IPNS address");
                candidate.trustedIpnsId = prior.trustedIpnsId;
                if (!prior.authenticatedPackageId.isBlank()) {
                    if (!candidate.authenticatedPackageId.isBlank()
                            && !candidate.authenticatedPackageId.equals(prior.authenticatedPackageId))
                        throw new IOException("Conflicting authenticated package IDs for IPNS address");
                    candidate.authenticatedPackageId = prior.authenticatedPackageId;
                }
                if (prior.signedAtEpochMs > candidate.signedAtEpochMs) {
                    candidate.signedAtEpochMs = prior.signedAtEpochMs;
                    candidate.signedFilesDigest = prior.signedFilesDigest;
                }
            }
        }
        candidate.sourceKind = parsed.kind().toUpperCase(Locale.ROOT);
        candidate.delegatedIpns = pointer;
        return new SourceTrust(candidate.sourceKind, pointer, candidate.trustedIpnsId);
    }

    /** Inspect a remote generation entirely in memory. No installation, cache writes, pins or TOFU commit. */
    public Map<String, Object> inspectRemote(String address) throws IOException {
        var parsed = KuboClient.parseAddress(address);
        var candidate = new ChickPkgConfig.State.PackageRecord();
        var trust = sourceTrust(parsed, ChickPkgConfig.State.loadSnapshot(dataDir), candidate);
        try (var kubo = openKubo()) {
            String cid = "cid".equals(parsed.kind()) ? parsed.target() : kubo.resolveName(parsed.target(), true, null);
            var metadata = probeRootMetadata(kubo, cid).names();
            boolean signed = metadata.contains(PackageSigner.SIG_FILE_NAME);
            var warnings = new ArrayList<String>();
            var report = new LinkedHashMap<String, Object>();
            report.put("address", address);
            report.put("sourceKind", trust.sourceKind());
            report.put("resolvedCid", cid);
            report.put("signed", signed);
            String error = "";
            String publisher = "", delegated = "";
            ChickPkgManifest manifest = null;
            try {
                var remote = readGeneration(kubo, cid, "unidentified", "unidentified", null, metadata);
                manifest = remote.manifest();
                if (signed) {
                    var envelope = remote.envelope();
                    publisher = envelope.ipnsId();
                    delegated = envelope.delegatedIpns();
                    remote.verifySigned(envelope, candidate, trust);
                    if (trust.trustedSigner().isBlank())
                        warnings.add("Compare the publisher ID with an independent source before trusting it.");
                } else {
                    warnings.add("Unsigned package");
                    if (trust.requiresSignature() || remote.index() != null && !"CID".equals(trust.sourceKind()))
                        error = "Missing signature for trusted package";
                }
            } catch (IOException | IllegalArgumentException invalid) {
                error = Objects.toString(invalid.getMessage(), "");
                if (error.isEmpty()) error = "Invalid package metadata";
            }
            if (manifest != null) warnings.addAll(manifest.cp932Warnings.stream().limit(20)
                    .map(path -> "Non-CP932 path: " + path).toList());
            var charts = manifest == null ? List.<ChickPkgManifest.ChartEntry>of() : manifest.charts;
            if (charts.size() > 200) warnings.add("Showing the first 200 charts");
            report.put("ok", error.isEmpty());
            report.put("signatureValid", signed && error.isEmpty());
            report.put("signatureError", error);
            report.put("publisherIpnsId", publisher);
            report.put("delegatedIpns", delegated);
            report.put("packageId", manifest == null ? "" : manifest.id);
            report.put("packageName", manifest == null ? "" : manifest.name);
            report.put("version", manifest == null ? "" : manifest.version);
            report.put("fileCount", manifest == null ? 0 : manifest.files.size());
            report.put("chartCount", charts.size());
            report.put("charts", charts.stream().limit(200).map(c -> Map.of("path", c.path())).toList());
            report.put("warnings", warnings);
            return report;
        }
    }

    public List<SyncSummary> syncSubscriptions(
            String targetIdOrNull,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        List<String> targetIds = new ArrayList<>();
        // Phase 1 (short L0): recover pending journal, GC unleased orphans, and collect enabled targets.
        try (AutoCloseable ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                cancel == null ? null : cancel::isCancelled)) {
            ChickPkgConfig cfg = ChickPkgConfig.load(dataDir);
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            new WalUpdater(dataDir, ipfsRoot, null, limits, WalUpdater.FaultInjector.NONE).recoverIfNeeded();
            WalUpdater.gcOrphanStagingDirs(dataDir, ipfsRoot);
            ChickPkgConfig.State state = ChickPkgConfig.State.load(dataDir);
            cfg.updateSubscriptions(state, dataDir);
            for (ChickPkgConfig.Subscription sub : cfg.subscriptions) {
                if (!sub.enabled()) continue;
                if (targetIdOrNull != null && !targetIdOrNull.isBlank() && !sub.id().equals(targetIdOrNull)) {
                    continue;
                }
                targetIds.add(sub.id());
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }

        List<SyncSummary> results = new ArrayList<>();
        List<Path> allAddedCharts = new ArrayList<>();
        Throwable syncFailure = null;
        try {
            for (String subId : targetIds) {
                SyncSummary s = syncOne(subId, cancel, progress);
                if (s != null) {
                    results.add(s);
                    allAddedCharts.addAll(s.addedCharts());
                }
            }
        } catch (IOException | RuntimeException e) {
            syncFailure = e;
            throw e;
        } finally {
            // Earlier packs are already committed even if a later pack failed or was cancelled.
            if (!allAddedCharts.isEmpty()) {
                try {
                    ChickPkgConfig.appendPendingAddedCharts(dataDir, allAddedCharts);
                } catch (IOException flushFailure) {
                    if (syncFailure == null) throw flushFailure;
                    syncFailure.addSuppressed(flushFailure);
                }
            }
        }
        return results;
    }

    static boolean sameOptimisticRecord(ChickPkgConfig.State.PackageRecord snap,
            ChickPkgConfig.State.PackageRecord live) {
        if (snap == null) return live == null;
        if (live == null) return false;
        return Objects.equals(snap.name, live.name)
                && Objects.equals(snap.installRoot, live.installRoot)
                && Objects.equals(snap.lastCid, live.lastCid)
                && Objects.equals(snap.resolvedCid, live.resolvedCid)
                && snap.lastSyncEpochMs == live.lastSyncEpochMs
                && snap.resolvedAtEpochMs == live.resolvedAtEpochMs
                && Objects.equals(snap.trustedIpnsId, live.trustedIpnsId)
                && Objects.equals(snap.authenticatedPackageId, live.authenticatedPackageId)
                && snap.signedAtEpochMs == live.signedAtEpochMs
                && Objects.equals(snap.signedFilesDigest, live.signedFilesDigest)
                && Objects.equals(snap.delegatedIpns, live.delegatedIpns);
    }

    private SyncSummary syncOne(
            String subId,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        ChickPkgConfig.validateNewSubscriptionId(subId);

        // Phase 1 (short L0): snapshot subscription config, ipfsRoot, PackageRecord, and trust anchors.
        ChickPkgConfig snapCfg;
        Path snapIpfsRoot;
        ChickPkgConfig.Subscription snapSub;
        ChickPkgConfig.State.PackageRecord snapRec;
        ChickPkgConfig.State.PackageRecord candidate;
        KuboClient.ParsedAddress parsed;
        boolean snapshot;
        boolean kindChanged;
        SourceTrust snapTrust;
        try (AutoCloseable ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                cancel == null ? null : cancel::isCancelled)) {
            snapCfg = ChickPkgConfig.load(dataDir);
            snapIpfsRoot = snapCfg.resolveIpfsRoot(gameBaseDir);
            new WalUpdater(dataDir, snapIpfsRoot, null, limits, WalUpdater.FaultInjector.NONE).recoverIfNeeded();
            ChickPkgConfig.State snapState = ChickPkgConfig.State.load(dataDir);
            snapSub = snapCfg.subscriptions.stream().filter(s -> s.id().equals(subId)).findFirst().orElse(null);
            if (snapSub == null || !snapSub.enabled()) return null;
            ChickPkgConfig.State.PackageRecord existing = snapState.packages.get(snapSub.id());
            snapRec = existing == null ? null : ChickPkgConfig.State.PackageRecord.fromMap(snapSub.id(), existing.toMap());
            if (existing == null) {
                candidate = new ChickPkgConfig.State.PackageRecord();
                candidate.id = snapSub.id();
                candidate.name = PathSafety.validatePackageName(snapSub.name());
            } else {
                candidate = ChickPkgConfig.State.PackageRecord.fromMap(snapSub.id(), existing.toMap());
            }
            parsed = KuboClient.parseAddress(snapSub.source());
            snapshot = snapSub.sourceKind() == SourceKind.snapshot;
            if (snapshot != "cid".equals(parsed.kind())) throw new IOException("Source kind does not match address");
            kindChanged = candidate.address != null && !candidate.address.isBlank() && !candidate.resolvedCid.isBlank()
                    && ChickPkgConfig.Subscription.inferKind(candidate.address) != snapSub.sourceKind();
            if (snapshot && kindChanged) throw new IOException("Source kind changed; use explicit source conversion");
            if (snapshot && !parsed.target().equals(candidate.resolvedCid.isBlank() ? candidate.lastCid : candidate.resolvedCid))
                clearTrust(candidate);
            snapTrust = sourceTrust(parsed, snapState, candidate);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }

        // Phase 2 (lock-free, no tx.journal): resolve, verify, diff, and stage into leased .staging-<name>-<uuid>.
        if (cancel != null) cancel.throwIfCancelled();
        WalUpdater.StagedPayload staged = null;
        boolean commitStarted = false;
        try (KuboClient kubo = openKubo(snapCfg)) {
            String resolvedCid;
            try {
                resolvedCid = snapshot ? parsed.target() : kubo.resolveName(parsed.target(), cancel);
            } catch (IOException e) {
                if (kindChanged) throw e;
                return offlineFallbackLocked(snapSub.id(), snapIpfsRoot, snapRec, e, cancel);
            }

            Set<String> metadata;
            try {
                metadata = probeRootMetadata(kubo, resolvedCid, cancel).names();
            } catch (IOException e) {
                if (kindChanged || !isConnectivityFailure(e)) throw e;
                return offlineFallbackLocked(snapSub.id(), snapIpfsRoot, snapRec, e, cancel);
            }
            boolean indexed = metadata.contains(ChickPkgIndex.FILE_NAME);
            boolean signed = metadata.contains(PackageSigner.SIG_FILE_NAME);
            if (indexed) PackageIndexStore.validateGenerationPaths(dataDir, snapSub.id());
            boolean same = resolvedCid.equals(candidate.lastCid) && !candidate.files.isEmpty();
            candidate.address = snapSub.source();
            if (!signed && (snapTrust.requiresSignature() || (indexed && !snapshot)))
                throw new IOException("Missing signature for trusted package");
            if (!indexed && snapSub.mode() == SubscriptionMode.index_only)
                throw new IOException("Index-only sync requires " + ChickPkgIndex.FILE_NAME);

            var extraWarnings = new ArrayList<LocalizedMessage>();
            ChickPkgManifest manifest;
            RemoteGeneration generation = null;
            if (!indexed && !signed && same && (candidate.includeBga || candidate.tracksExclusions)) {
                Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
                candidate.files.forEach((path, f) -> files.put(path, new ChickPkgManifest.FileEntry(
                        path, f.fileSize(), f.sha256(), f.category(), f.preserve())));
                manifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, candidate.id, candidate.name, "",
                        "", List.of(), files, List.of());
            } else {
                try {
                    var remote = readGeneration(kubo, resolvedCid, candidate.id, candidate.name, cancel, metadata);
                    remote.verify(candidate, snapTrust);
                    manifest = remote.manifest();
                    if (indexed) generation = remote;
                } catch (IOException e) {
                    if (kindChanged || !indexed || !isConnectivityFailure(e)) throw e;
                    return offlineFallbackLocked(snapSub.id(), snapIpfsRoot, snapRec, e, cancel);
                }
            }
            if (kindChanged) throw new IOException("Source kind changed; use explicit source conversion");
            for (String p : manifest.cp932Warnings)
                extraWarnings.add(LocalizedMessage.of("msg.sync.nonCp932",
                        "Non-CP932 path (LR2 compatibility warning): " + p, p));
            if (cancel != null) cancel.throwIfCancelled();

            boolean sameIndex = resolvedCid.equals(candidate.resolvedCid);
            String previousCid = candidate.resolvedCid;
            candidate.resolvedCid = resolvedCid;
            candidate.resolvedAtEpochMs = System.currentTimeMillis();
            candidate.stale = false;

            Path packageDir = null;
            if (snapSub.mode() != SubscriptionMode.index_only) {
                packageDir = PathSafety.validateContainedChildDir(snapIpfsRoot,
                        PathSafety.validatePackageName(candidate.name));
                var hints = indexed && same && snapIpfsRoot.toString().equals(candidate.installRoot)
                        ? PackageIndexStore.loadStatCache(dataDir, candidate.id, resolvedCid,
                                candidate.signedFilesDigest, snapIpfsRoot.toString())
                        : Map.<String, PackageIndexStore.CachedStat>of();
                var plan = ThreeWayDiff.compute(candidate.files, manifest.files, packageDir,
                        snapCfg.includeBga, snapCfg.preserveOrig, hints);
                WalUpdater stager = new WalUpdater(dataDir, snapIpfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
                staged = stager.stageOnly(candidate.id, candidate.name, resolvedCid, manifest, plan, cancel,
                        progress, WalUpdater.StagingVerifier.NONE, generation == null ? null : generation.toml(), false);
            }

            // Phase 3 (short L0): recover if needed, optimistically re-validate config/state/trust, and commit.
            try (AutoCloseable ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                    cancel == null ? null : cancel::isCancelled)) {
                ChickPkgConfig liveCfg = ChickPkgConfig.load(dataDir);
                Path liveIpfsRoot = liveCfg.resolveIpfsRoot(gameBaseDir);
                WalUpdater updater = new WalUpdater(dataDir, liveIpfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
                updater.recoverIfNeeded();
                if (!liveIpfsRoot.equals(snapIpfsRoot)) {
                    throw new IOException("Sync aborted: ipfs_root changed during staging");
                }
                ChickPkgConfig.Subscription liveSub = liveCfg.subscriptions.stream()
                        .filter(s -> s.id().equals(snapSub.id())).findFirst().orElse(null);
                if (liveSub == null || !liveSub.enabled() || !liveSub.equals(snapSub)
                        || (snapSub.mode() != SubscriptionMode.index_only
                                && (liveCfg.includeBga != snapCfg.includeBga
                                        || liveCfg.preserveOrig != snapCfg.preserveOrig))) {
                    throw new IOException("Sync aborted: subscription configuration changed during staging");
                }
                ChickPkgConfig.State liveState = ChickPkgConfig.State.load(dataDir);
                ChickPkgConfig.State.PackageRecord liveRec = liveState.packages.get(snapSub.id());
                if (!sameOptimisticRecord(snapRec, liveRec)) {
                    throw new IOException("Sync aborted: package state changed during staging");
                }
                ChickPkgConfig.State.PackageRecord trustCheck = liveRec == null
                        ? new ChickPkgConfig.State.PackageRecord()
                        : ChickPkgConfig.State.PackageRecord.fromMap(snapSub.id(), liveRec.toMap());
                if (snapshot && !parsed.target().equals(trustCheck.resolvedCid.isBlank()
                        ? trustCheck.lastCid : trustCheck.resolvedCid)) {
                    clearTrust(trustCheck);
                }
                SourceTrust liveTrust = sourceTrust(parsed, liveState, trustCheck);
                if (!liveTrust.equals(snapTrust)) {
                    throw new IOException("Sync aborted: trust anchor changed during staging");
                }
                if (liveRec != null) {
                    candidate.pinnedCid = liveRec.pinnedCid;
                    candidate.directPins = new ArrayList<>(liveRec.directPins);
                }

                if (snapSub.mode() == SubscriptionMode.index_only) {
                    // Metadata-only updates retain installed files and existing pin/MFS ownership.
                    if (liveCfg.seeding == ChickPkgConfig.Seeding.full_pack)
                        extraWarnings.add(LocalizedMessage.of("msg.sync.indexOnlySkippedFullPack",
                                "Index-only sync skipped full_pack seeding and MFS"));
                    candidate.pendingIndexCid = resolvedCid;
                    candidate.lifecycle = candidate.lastCid == null || candidate.lastCid.isBlank()
                            ? ChickPkgConfig.PackageLifecycle.UNINSTALLED
                            : same || "PARTIAL".equals(candidate.installedScope)
                                    ? ChickPkgConfig.PackageLifecycle.INSTALLED
                                    : ChickPkgConfig.PackageLifecycle.UPDATE_AVAILABLE;
                    saveGeneration(candidate, generation);
                    liveState.packages.put(candidate.id, candidate);
                    liveState.save(dataDir);
                    WalUpdater.gcOrphanStagingDirs(dataDir, liveIpfsRoot);
                    return new SyncSummary(candidate.id, candidate.name, resolvedCid, sameIndex, 0, 0, 0, List.of(),
                            fallbacks(extraWarnings), extraWarnings);
                }

                candidate.installedScope = liveCfg.includeBga ? "FULL" : "NON_BGA";
                candidate.pendingIndexCid = "";
                candidate.lifecycle = ChickPkgConfig.PackageLifecycle.APPLYING;
                WalUpdater.ApplyResult applied;
                commitStarted = true;
                try {
                    applied = updater.commitStaged(liveState, candidate, staged, liveCfg.seeding,
                            liveCfg.includeBga, cancel);
                } catch (IOException | RuntimeException failure) {
                    // Roll back incomplete moves before the failed job becomes visible to the caller.
                    try {
                        updater.recoverIfNeeded();
                    } catch (IOException | RuntimeException recovery) {
                        failure.addSuppressed(recovery);
                    }
                    throw failure;
                }
                if (generation != null) {
                    saveGeneration(candidate, generation);
                    saveStats(candidate, packageDir);
                } else if (!previousCid.isEmpty() && !sameIndex) {
                    PackageIndexStore.deletePackageArtifacts(dataDir, candidate.id);
                }
                WalUpdater.gcOrphanStagingDirs(dataDir, liveIpfsRoot);
                List<LocalizedMessage> allWarnings = new ArrayList<>(extraWarnings);
                allWarnings.addAll(applied.warningMessages());
                return new SyncSummary(
                        snapSub.id(),
                        candidate.name,
                        resolvedCid,
                        same && applied.downloadedFiles() == 0 && applied.deletedFiles() == 0,
                        applied.downloadedFiles(),
                        applied.deletedFiles(),
                        applied.origBackups(),
                        applied.addedOrUpdatedCharts(),
                        fallbacks(allWarnings),
                        allWarnings
                );
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e.getMessage(), e);
            }
        } finally {
            if (staged != null && !commitStarted) {
                staged.lease().cleanup();
            }
        }
    }

    private SyncSummary offlineFallbackLocked(String subId, Path snapIpfsRoot,
            ChickPkgConfig.State.PackageRecord snapRec, IOException failure,
            KuboClient.CancellationToken cancel) throws IOException {
        if (failure instanceof KuboClient.CancelledException) throw failure;
        if (snapRec == null) throw failure;
        try (AutoCloseable ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                cancel == null ? null : cancel::isCancelled)) {
            ChickPkgConfig liveCfg = ChickPkgConfig.load(dataDir);
            Path liveIpfsRoot = liveCfg.resolveIpfsRoot(gameBaseDir);
            new WalUpdater(dataDir, liveIpfsRoot, null, limits, WalUpdater.FaultInjector.NONE).recoverIfNeeded();
            if (!liveIpfsRoot.equals(snapIpfsRoot)) throw failure;
            ChickPkgConfig.State liveState = ChickPkgConfig.State.load(dataDir);
            var prior = liveState.packages.get(subId);
            if (prior == null) throw failure;
            return offlineFallback(liveState, prior, failure);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private static List<String> fallbacks(List<LocalizedMessage> messages) {
        return messages.stream().map(LocalizedMessage::fallback).toList();
    }

    private SyncSummary offlineFallback(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord rec,
            IOException failure) throws IOException {
        if (failure instanceof KuboClient.CancelledException) throw failure;
        var prior = state.packages.get(rec.id);
        if (prior == null) throw failure;
        String cid = prior.resolvedCid;
        if (cid.isBlank() && prior.installedScope.isBlank()) cid = prior.lastCid;
        if (cid == null || cid.isBlank()) throw failure;
        PackageIndexStore.markStale(dataDir, prior.id);
        prior.stale = true;
        state.save(dataDir);
        String reason = String.valueOf(failure.getMessage());
        var warning = LocalizedMessage.of("msg.sync.offlineFallback",
                "Resolution failed; keeping cached CID " + cid + ": " + reason, cid, reason);
        return new SyncSummary(prior.id, prior.name, cid, true, 0, 0, 0, List.of(),
                List.of(warning.fallback()), List.of(warning));
    }

    private static void clearTrust(ChickPkgConfig.State.PackageRecord rec) {
        rec.trustedIpnsId = "";
        rec.authenticatedPackageId = "";
        rec.signedAtEpochMs = 0;
        rec.signedFilesDigest = "";
        rec.keyScope = "";
    }

    record RootMetadata(List<KuboClient.LsLink> links, Set<String> names) {
        boolean hasSignature() {
            return names.contains(PackageSigner.SIG_FILE_NAME);
        }
    }

    static RootMetadata probeRootMetadata(KuboClient kubo, String cid) throws IOException {
        return probeRootMetadata(kubo, cid, null);
    }

    static RootMetadata probeRootMetadata(KuboClient kubo, String cid, KuboClient.CancellationToken cancel)
            throws IOException {
        var links = kubo.listDir(cid, false, cancel);
        Set<String> names = new HashSet<>();
        KuboClient.LsLink manifest = null;
        for (var link : links) {
            String name = link.name();
            String normalized = name.indexOf('\\') >= 0 || name.indexOf('/') >= 0
                    ? PathSafety.normalizeRelativePath(name) : name;
            if ("chick-pkg.json".equals(name)) {
                if (manifest != null) throw new IOException("Duplicate manifest");
                manifest = link;
                continue;
            }
            if (!PathSafety.isReservedMetadataPath(normalized)) continue;
            if (!(ChickPkgToml.FILE_NAME.equals(name) || ChickPkgIndex.FILE_NAME.equals(name)
                    || PackageSigner.SIG_FILE_NAME.equals(name)) || !names.add(name) || kubo.isDirectory(link))
                throw new IOException("Reserved metadata path: " + name);
        }
        if (manifest != null && !names.contains(ChickPkgIndex.FILE_NAME)
                && !names.contains(ChickPkgToml.FILE_NAME) && !kubo.isDirectory(manifest))
            names.add(manifest.name());
        return new RootMetadata(links, names);
    }

    record RemoteGeneration(ChickPkgIndex index, ChickPkgManifest manifest, String signature,
            String toml, ChickPkgToml meta) {
        PackageSigner.SignedEnvelope envelope() throws IOException {
            try {
                return PackageSigner.parseEnvelope(signature);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Malformed signature", invalid);
            }
        }

        void verify(ChickPkgConfig.State.PackageRecord candidate, SourceTrust trust) throws IOException {
            if (signature != null) verifySigned(envelope(), candidate, trust);
            else if (trust.requiresSignature()) throw new IOException("Missing signature for trusted package");
        }

        void verifySigned(PackageSigner.SignedEnvelope envelope, ChickPkgConfig.State.PackageRecord candidate,
                SourceTrust trust) throws IOException {
            if (!trust.trustedSigner().isBlank() && !trust.trustedSigner().equals(envelope.ipnsId()))
                throw new IOException("Signer key changed from previously trusted IPNS ID");
            var result = PackageSigner.verifyEnvelope(envelope, manifest.id, manifest.version,
                    meta == null ? null : meta.keyScope, LocalPackageSigner.computeFilesDigest(manifest.files),
                    meta == null ? (index == null ? List.of() : null) : meta.subpackages,
                    trust.trustedSigner(), trust.expectedDelegatedIpns());
            if (!result.valid()) throw new IOException("Signature verification failed: " + result.reason());
            if (!candidate.authenticatedPackageId.isBlank() && !candidate.authenticatedPackageId.equals(envelope.id()))
                throw new IOException("Signed package ID differs from previously authenticated package ID");
            if (candidate.signedAtEpochMs > 0 && envelope.signedAtEpochMs() < candidate.signedAtEpochMs)
                throw new IOException("Signed package rollback rejected: signed_at older than installed version");
            if (candidate.signedAtEpochMs == envelope.signedAtEpochMs()
                    && !envelope.filesDigest().equals(candidate.signedFilesDigest))
                throw new IOException("Signed package equivocation rejected: different digest at the same signed_at");
            candidate.signedFilesDigest = envelope.filesDigest();
            candidate.trustedIpnsId = result.ipnsId();
            candidate.keyScope = result.keyScope().wireValue();
            candidate.signedAtEpochMs = envelope.signedAtEpochMs();
            candidate.authenticatedPackageId = envelope.id();
        }
    }

    private RemoteGeneration readIndexed(KuboClient kubo, String cid, Set<String> metadata,
            String signature, KuboClient.CancellationToken cancel) throws IOException {
        var index = ChickPkgIndex.parse(kubo.catString(cid + "/" + ChickPkgIndex.FILE_NAME,
                KuboClient.MAX_MANIFEST_BYTES, cancel));
        if (index.files().size() > limits.maxEntries()) throw new IOException("Index exceeds entry limit");
        long remaining = limits.maxTotalExtractBytes();
        var warnings = new ArrayList<String>();
        for (var file : index.files()) {
            if (file.fileSize() > limits.maxSingleFileBytes() || file.fileSize() > remaining)
                throw new IOException("Indexed file exceeds extraction limits: " + file.path());
            remaining -= file.fileSize();
            if (!PathSafety.isCp932Encodable(file.path())) warnings.add(file.path());
        }
        var files = index.toManifestFiles();
        var descriptor = files.get(ChickPkgToml.FILE_NAME);
        String toml = null;
        ChickPkgToml meta = null;
        if (metadata.contains(ChickPkgToml.FILE_NAME)) {
            toml = kubo.catString(cid + "/" + ChickPkgToml.FILE_NAME, KuboClient.MAX_MANIFEST_BYTES, cancel);
            meta = ChickPkgToml.parse(toml);
            if (!index.id().equals(meta.id) || !index.version().equals(meta.version))
                throw new IOException("Index and TOML id or version mismatch");
            if (descriptor != null && (descriptor.fileSize() != toml.getBytes(StandardCharsets.UTF_8).length
                    || !descriptor.sha256().equals(ThreeWayDiff.sha256OfText(toml))))
                throw new IOException("Indexed TOML digest mismatch");
        } else if (descriptor != null) {
            throw new IOException("Missing indexed TOML");
        }
        var charts = index.charts().stream().map(c -> new ChickPkgManifest.ChartEntry(
                c.path(), c.md5(), c.sha256(), c.orgMd5(), null)).toList();
        var manifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, index.id(),
                meta == null ? index.id() : meta.name, index.version(), "", charts, files, warnings);
        return new RemoteGeneration(index, manifest, signature, toml, meta);
    }

    void saveGeneration(ChickPkgConfig.State.PackageRecord rec, RemoteGeneration generation) throws IOException {
        var stored = new PackageIndexStore.StoredIndex(rec.id, rec.resolvedCid, rec.resolvedAtEpochMs,
                generation.signature() != null, false, rec.trustedIpnsId, rec.signedAtEpochMs,
                rec.signedFilesDigest, generation.index());
        PackageIndexStore.saveVerifiedGeneration(dataDir, stored, generation.signature());
    }

    private void saveStats(ChickPkgConfig.State.PackageRecord rec, Path packageDir) {
        var entries = new LinkedHashMap<String, PackageIndexStore.CachedStat>();
        for (var entry : rec.files.entrySet()) {
            var f = entry.getValue();
            if (f.state() != ChickPkgConfig.FileState.MANAGED) continue;
            try {
                Path path = PathSafety.resolveContained(packageDir, entry.getKey());
                var attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attrs.isRegularFile() && attrs.size() == f.fileSize())
                    entries.put(entry.getKey(), new PackageIndexStore.CachedStat(
                            attrs.size(), attrs.lastModifiedTime().toMillis(), f.sha256()));
            } catch (IOException | RuntimeException ignored) {
                // Rehash on the next sync.
            }
        }
        PackageIndexStore.saveStatCache(dataDir, rec.id, new PackageIndexStore.StatCache(
                rec.resolvedCid, rec.signedFilesDigest, rec.installRoot, entries));
    }

    /** Change the configured source explicitly, retaining installed files across mode and source changes. */
    public void convertSubscriptionSource(String id, String newSource, SourceKind newKind,
            SubscriptionMode newMode, boolean confirmSignerChange) throws IOException {
        var parsed = KuboClient.parseAddress(newSource);
        if (newKind == null || newMode == null || (newKind == SourceKind.snapshot) != "cid".equals(parsed.kind()))
            throw new IOException("Invalid source kind or mode");
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            if (Files.exists(dataDir.resolve("tx.journal"), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Recover the pending transaction before converting a subscription");
            var cfg = ChickPkgConfig.load(dataDir);
            var old = cfg.subscriptions.stream().filter(s -> s.id().equals(id)).findFirst()
                    .orElseThrow(() -> new IOException("Unknown subscription: " + id));
            var state = ChickPkgConfig.State.load(dataDir);
            var rec = state.packages.get(id);
            var oldAddress = KuboClient.parseAddress(old.source());
            delegation(parsed); // Reject malformed package pointers before changing state.
            boolean changed = old.sourceKind() != newKind || !oldAddress.equals(parsed);
            boolean resetTrust = old.sourceKind() == SourceKind.snapshot || newKind == SourceKind.snapshot;
            if (changed && !confirmSignerChange)
                throw new IOException(resetTrust ? "Snapshot source change requires confirmation"
                        : "Package pointer change requires confirmation; the trusted publisher will be retained");

            var replacement = new ChickPkgConfig.Subscription(id, old.name(), newSource.trim(),
                    old.enabled(), newKind, newMode);
            cfg.subscriptions.set(cfg.subscriptions.indexOf(old), replacement);
            if (changed) {
                PackageIndexStore.deletePackageArtifacts(dataDir, id);
                if (rec != null) {
                    if (resetTrust) clearTrust(rec);
                    rec.delegatedIpns = "";
                    rec.sourceKind = "";
                    rec.address = newSource.trim();
                    rec.resolvedCid = "";
                    rec.resolvedAtEpochMs = 0;
                    rec.pendingIndexCid = "";
                    rec.stale = false;
                    rec.lifecycle = ChickPkgConfig.lifecycleOf(replacement, rec);
                    state.save(dataDir);
                }
            }
            // A mutable pointer change never authorizes a new publisher.
            cfg.saveLocked(dataDir);
        }
    }

    public enum OfflineVerifyMode { FULL, NON_BGA, INSTALLED_ONLY }
    public enum OfflineVerifyStatus { PASS, DRIFT, INCOMPLETE, FAIL }

    public record OfflineVerifyResult(String id, OfflineVerifyMode mode, OfflineVerifyStatus status,
            String detail, List<String> driftFiles, List<String> missingFiles, List<String> tamperedFiles) {
        public OfflineVerifyResult {
            driftFiles = List.copyOf(driftFiles);
            missingFiles = List.copyOf(missingFiles);
            tamperedFiles = List.copyOf(tamperedFiles);
        }

        private OfflineVerifyResult(String id, OfflineVerifyMode mode, OfflineVerifyStatus status, String detail) {
            this(id, mode, status, detail, List.of(), List.of(), List.of());
        }
    }

    /** Verify the local generation first, then read installed bytes without consulting the stat cache or Kubo. */
    public OfflineVerifyResult verifyOffline(String id, OfflineVerifyMode mode) throws IOException {
        Objects.requireNonNull(mode, "mode");
        if (Files.notExists(dataDir.resolve("state.json"), LinkOption.NOFOLLOW_LINKS))
            return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.INCOMPLETE, "Missing matching package state");
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            var cfg = config();
            var rec = ChickPkgConfig.State.load(dataDir).packages.get(id);
            ChickPkgIndex index;
            try {
                var stored = PackageIndexStore.loadIndex(dataDir, id).orElse(null);
                var raw = PackageIndexStore.loadSignature(dataDir, id);
                if (stored == null || !stored.signed() || raw.isEmpty())
                    return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.INCOMPLETE, "Missing signed generation");
                var signature = PackageSigner.parseEnvelope(raw.get());
                if (!stored.signedFilesDigest().equals(signature.filesDigest()))
                    return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.INCOMPLETE, "Index/signature generation mismatch");
                index = stored.index();
                if (rec == null || !rec.resolvedCid.isBlank() && !stored.rootCid().equals(rec.resolvedCid))
                    return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.INCOMPLETE, "Missing matching package state");
                String expectedDelegatedIpns = storedDelegation(rec);
                var result = PackageSigner.verifyEnvelope(signature, index.id(), index.version(), null,
                        LocalPackageSigner.computeFilesDigest(index.toManifestFiles()), null,
                        rec.trustedIpnsId, expectedDelegatedIpns);
                if (!result.valid()) return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.FAIL, result.reason());
                if (stored.signedAtEpochMs() != signature.signedAtEpochMs()
                        || !stored.signerIpnsId().equals(signature.ipnsId()))
                    return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.INCOMPLETE, "Signer metadata mismatch");
                if (!rec.trustedIpnsId.isBlank() && !rec.trustedIpnsId.equals(signature.ipnsId())
                        || !rec.authenticatedPackageId.isBlank() && !rec.authenticatedPackageId.equals(index.id())
                        || rec.signedAtEpochMs > signature.signedAtEpochMs()
                        || !rec.signedFilesDigest.isBlank() && !rec.signedFilesDigest.equals(signature.filesDigest()))
                    return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.FAIL, "Generation disagrees with trusted state");
            } catch (IOException | IllegalArgumentException e) {
                return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.FAIL, "Invalid signed metadata: " + e.getMessage());
            }
            Path root = cfg.resolveIpfsRoot(gameBaseDir);
            if (!rec.installRoot.isBlank() && !root.equals(Path.of(rec.installRoot).toAbsolutePath().normalize()))
                return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.INCOMPLETE, "Installation root changed");
            if (rec.lifecycle == ChickPkgConfig.PackageLifecycle.RECOVERY_PENDING
                    || rec.lifecycle == ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING)
                return new OfflineVerifyResult(id, mode, OfflineVerifyStatus.INCOMPLETE, "Pending transaction");
            Path dir = PathSafety.validateContainedChildDir(root, PathSafety.validatePackageName(rec.name));
            return verifyInstalled(id, mode, index, rec, dir);
        }
    }

    private static OfflineVerifyResult verifyInstalled(String id, OfflineVerifyMode mode, ChickPkgIndex index,
            ChickPkgConfig.State.PackageRecord rec, Path dir) {
        var drift = new ArrayList<String>();
        var missing = new ArrayList<String>();
        var tampered = new ArrayList<String>();
        boolean installedOnly = mode == OfflineVerifyMode.INSTALLED_ONLY;
        int checked = 0;
        var files = index.toManifestFiles();
        for (var file : files.values()) {
            if (mode == OfflineVerifyMode.NON_BGA && file.category() == ChickPkgManifest.Category.BGA) continue;
            String path = file.path();
            var local = rec.files.get(path);
            if (local == null || local.state() != ChickPkgConfig.FileState.MANAGED) {
                if (installedOnly) continue;
                if (local != null && (local.state() == ChickPkgConfig.FileState.MODIFIED_BY_USER
                        || local.state() == ChickPkgConfig.FileState.USER_DELETED)) drift.add(path);
                else missing.add(path);
                continue;
            }
            if (local.sha256().isBlank() || local.fileSize() < 0
                    || !rec.pendingIndexCid.isEmpty() && !local.sha256().equalsIgnoreCase(file.sha256())) {
                missing.add(path);
                continue;
            }
            try {
                Path actual = PathSafety.resolveContained(dir, path);
                if (Files.notExists(actual, LinkOption.NOFOLLOW_LINKS)) {
                    missing.add(path);
                } else if (!Files.isRegularFile(actual, LinkOption.NOFOLLOW_LINKS)
                        || !ThreeWayDiff.sha256OfFile(actual).equalsIgnoreCase(file.sha256())
                        || Files.size(actual) != file.fileSize()) {
                    tampered.add(path);
                } else {
                    checked++;
                }
            } catch (IOException e) {
                tampered.add(path);
            }
        }
        if (installedOnly) {
            rec.files.forEach((path, local) -> {
                if (local.state() == ChickPkgConfig.FileState.MANAGED && !files.containsKey(path)) missing.add(path);
            });
        }
        OfflineVerifyStatus status = !tampered.isEmpty() ? OfflineVerifyStatus.FAIL
                : !missing.isEmpty() ? OfflineVerifyStatus.INCOMPLETE
                : !drift.isEmpty() ? OfflineVerifyStatus.DRIFT
                : checked == 0 ? OfflineVerifyStatus.INCOMPLETE : OfflineVerifyStatus.PASS;
        return new OfflineVerifyResult(id, mode, status, "Verified " + checked + " files", drift, missing, tampered);
    }

    public enum UnpinScope { BOTH, SUBSCRIPTION_ONLY, PUBLISHED_ONLY }

    public record UnpinResult(String id, boolean pinsRemoved, boolean mfsRemoved,
            boolean mfsDriftBlocked, String warning, boolean verified, boolean ownershipReleased,
            boolean peerKnown, String seedingState) {
        public UnpinResult(String id, boolean pinsRemoved, boolean mfsRemoved, boolean mfsDriftBlocked, String warning) {
            this(id, pinsRemoved, mfsRemoved, mfsDriftBlocked, warning, false, false, false, "UNKNOWN");
        }
    }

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
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            WalUpdater.validatePendingJournal(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var rec = includeSub ? state.packages.get(id) : null;
            boolean hasPub = includePub && state.published.containsKey(id);
            if (rec == null && !hasPub && (!includeSub
                    || state.kuboPeers.values().stream().noneMatch(p -> p.packages.containsKey(id))))
                return new UnpinResult(id, false, false, false, "Unknown target");
            try (var kubo = openKubo(config())) {
                String peerId;
                try {
                    peerId = kubo.tryPeerId().orElse("");
                } catch (IOException unavailable) {
                    return new UnpinResult(id, false, false, false, "Peer unavailable: " + unavailable.getMessage());
                }
                if (peerId.isBlank()) {
                    // Forget only the unscoped display mirror. Quarantined ownership stays protected.
                    if (rec != null && state.kuboPeers.isEmpty() && state.lastActivePeerId.isBlank()
                            && state.legacyUnattributed.containsKey(id)) {
                        rec.pinnedCid = "";
                        rec.directPins.clear();
                        state.save(dataDir);
                    }
                    return new UnpinResult(id, false, false, false, "Peer unavailable, scoped records retained");
                }
                if (rec != null && !PinOwnership.safeOwnerId(rec))
                    return new UnpinResult(id, false, false, false, "Unsafe legacy ID; ownership retained");
                var peer = state.peerState(peerId);
                var orphan = includeSub && rec == null ? peer.packages.get(id) : null;
                if (orphan != null && !PathSafety.validatePackageName(id).equals(id))
                    throw new IOException("Unsafe orphan ID; ownership retained");
                if (rec == null && !hasPub && orphan == null)
                    return new UnpinResult(id, false, false, false, "Unknown target", false, false, true, "UNKNOWN");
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
                } else if (orphan != null) {
                    targets.add(new UnpinTargetEntry(
                            new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.SUBSCRIPTION, id), orphan));
                }
                if (hasPub && peer.published.containsKey(id)) {
                    targets.add(new UnpinTargetEntry(
                            new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.PUBLISHED, id),
                            peer.published.get(id)));
                }
                boolean removed = false, unlinked = false, blocked = false;
                var previousPins = new LinkedHashSet<String>();
                var warnings = new ArrayList<String>();
                for (var entry : targets) {
                    var pins = entry.pins();
                    if (!pins.pinnedCid.isBlank()) previousPins.add(pins.pinnedCid);
                    previousPins.addAll(pins.directPins);
                    previousPins.addAll(pins.resolvedPins.values());
                    removed |= !pins.pinnedCid.isBlank() || !pins.directPins.isEmpty();
                    PinOwnership.replacePins(kubo, state, peerId, entry.owner(), pins, "", Set.of(), null,
                            LocalizedMessage.fallbackSink(warnings));
                    if (!pins.mfsPath.isBlank()) {
                        try {
                            if (PinOwnership.removeLink(kubo, state, peerId, entry.owner(), pins)) unlinked = true;
                            else blocked = true;
                        } catch (IOException e) {
                            warnings.add("MFS removal failed: " + e.getMessage());
                        }
                    }
                }
                if (orphan != null && orphan.isEmpty()) peer.packages.remove(id);
                if (state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
                state.save(dataDir);
                boolean released = !targets.isEmpty() && targets.stream().allMatch(entry -> entry.pins().isEmpty());
                if (blocked) warnings.add("DRIFT_MFS: overlapping or foreign entry retained");
                String warning = String.join("; ", warnings);
                boolean shared = !previousPins.isEmpty()
                        && !Collections.disjoint(previousPins, PinOwnership.protectedPins(state, peerId, null));
                String seeding = blocked ? "DRIFT_MFS" : !released ? "UNKNOWN"
                        : shared ? "SHARED" : "UNPINNED";
                boolean pinsReleased = removed && targets.stream().allMatch(e -> e.pins().directPins.isEmpty());
                return new UnpinResult(id, pinsReleased, unlinked, blocked, warning,
                        released && warning.isBlank(), released, true, seeding);
            }
        }
    }

    public RemoveResult removeSubscription(String id, boolean allowOffline) throws IOException {
        return removeSubscription(id, allowOffline, null);
    }

    public RemoveResult removeSubscription(String id, boolean allowOffline, Path expectedDir) throws IOException {
        return removeSubscription(id, allowOffline, expectedDir, true);
    }

    public RemoveResult removeSubscription(String id, boolean allowOffline, Path expectedDir, boolean releasePins)
            throws IOException {
        if (id == null || id.isBlank()) throw new IOException("Subscription ID is required");
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            if (Files.exists(dataDir.resolve("tx.journal"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Pending transaction journal exists; run sync or recovery before removing subscriptions");
            }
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
            boolean safeId = rec != null ? PinOwnership.safeOwnerId(rec) : ChickPkgConfig.isSafeSubscriptionId(id);
            if (!safeId) warnings.add("Unsafe legacy ID: skipped artifact paths and remote changes");
            if (installed && safeId && rec.name != null && !rec.name.isBlank()) {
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

            if (safeId && releasePins && hasKuboState) {
                try (var kubo = openKubo(cfg)) {
                    String peerId = kubo.tryPeerId().orElseThrow(
                            () -> new IOException("Kubo peer unreachable: ID unverified, ownership retained"));
                    var owner = new ChickPkgConfig.State.OwnerKey(
                            "ON_DEMAND".equals(rec.origin)
                                    ? ChickPkgConfig.State.OwnerKind.ON_DEMAND
                                    : ChickPkgConfig.State.OwnerKind.SUBSCRIPTION,
                            id);
                    var pins = PinOwnership.packagePins(state, peerId, rec);
                    pinsRemoved = !pins.pinnedCid.isBlank() || !pins.directPins.isEmpty();
                    PinOwnership.replacePins(kubo, state, peerId, owner, pins, "", Set.of(), null,
                            LocalizedMessage.fallbackSink(warnings));
                    if (!pins.directPins.isEmpty()) pinsRemoved = false;
                    if (!pins.mfsPath.isBlank()) {
                        if (PinOwnership.removeLink(kubo, state, peerId, owner, pins)) mfsRemoved = true;
                        else {
                            mfsBlocked = true;
                            warnings.add("DRIFT_MFS: overlapping or foreign entry retained");
                        }
                    }
                    if (pins.isEmpty()) state.peerState(peerId).packages.remove(id);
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

            if (safeId) PackageIndexStore.invalidateStatCache(dataDir, id);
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
                    WalUpdater.gcOrphanStagingDirs(dataDir, ipfsRoot);
                }
            }

            if (safeId) PackageIndexStore.deletePackageArtifacts(dataDir, id);
            state.packages.remove(id);
            cfg.subscriptions.removeIf(s -> id.equals(s.id()));
            state.save(dataDir);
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
                    || KuboClient.isHttpTimeout(t) || t instanceof javax.net.ssl.SSLException) {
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
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            WalUpdater.validatePendingJournal(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var cfg = config();
            try (var kubo = openKubo(cfg)) {
                String peerId = kubo.tryPeerId().orElse("");
                if (peerId.isBlank()) {
                    if (kubo.pinType(cid) == KuboClient.PinKind.ABSENT) return;
                    throw new PolicyRefusedException("Peer unverified; pin retained");
                }
                if (state.isCidPinnedByAny(peerId, cid)) {
                    throw new PolicyRefusedException("CID is owned by a managed package or publication; unpin by ID instead");
                }
                KuboClient.PinKind kind = kubo.pinType(cid);
                if (kind == KuboClient.PinKind.ABSENT || kind == KuboClient.PinKind.INDIRECT) return;
                if (kind == KuboClient.PinKind.RECURSIVE) kubo.pinRemove(cid, true);
                else if (kind == KuboClient.PinKind.DIRECT || kind == KuboClient.PinKind.UNKNOWN) kubo.pinRemove(cid, false);
            }
        }
    }

    /** Forget this peer's tracking only. The remote entry is not inspected or changed. */
    public void detachMfsDrift(String id, boolean published) throws IOException {
        try (var lock = AtomicFiles.acquireDataLock(dataDir); var kubo = openKubo()) {
            WalUpdater.validatePendingJournal(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            String peerId = kubo.tryPeerId().orElseThrow(() -> new IOException("Peer unavailable"));
            var peer = state.kuboPeers.get(peerId);
            var pins = peer == null ? null : (published ? peer.published : peer.packages).get(id);
            if (pins == null) throw new IOException("Unknown target on current peer: " + id);
            pins.mfsPath = "";
            pins.mfsCid = "";
            state.save(dataDir);
        }
    }

    public static Path quarantineCorruptJournal(Path dataDir) throws IOException {
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            Path journal = dataDir.resolve("tx.journal");
            if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Missing or unsafe tx.journal");
            // An I/O failure is not evidence of corruption.
            byte[] bytes = Files.readAllBytes(journal);
            try {
                String raw = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                WalUpdater.parseJournal(raw);
            } catch (IOException corrupt) {
                long epoch = System.currentTimeMillis();
                Path destination;
                do {
                    destination = dataDir.resolve("tx.journal.corrupt-" + epoch++);
                } while (Files.exists(destination, LinkOption.NOFOLLOW_LINKS));
                return Files.move(journal, destination, StandardCopyOption.ATOMIC_MOVE);
            }
            throw new IOException("Refusing to quarantine valid tx.journal");
        }
    }

    public String acknowledgePeer(String expectedPeerId) throws IOException {
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            WalUpdater.validatePendingJournal(dataDir);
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

    public boolean importKeyToKubo(String keyName, KeyExportApproval approval) throws IOException {
        return importKeyToKubo(ChickPkgKeyStore.loadKey(dataDir, keyName), approval);
    }

    public boolean importKeyToKubo(ChickPkgKeyStore.KeyRecord key, KeyExportApproval approval) throws IOException {
        if (key == null) throw new IOException("Key is required");
        if (key.keyScope() != KeyScope.package_scope) {
            throw new IOException(ChickPkgKeyStore.ERR_PUBLISHER_OFFLINE_ONLY);
        }
        boolean alreadyPresent;
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            WalUpdater.validatePendingJournal(dataDir);
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var cfg = config();
            try (var kubo = openKubo(cfg)) {
                String kuboKeyName = key.kuboKeyName();
                String existing = kubo.keyList().get(kuboKeyName);
                if (key.ipnsId().equals(existing)) {
                    alreadyPresent = true;
                } else {
                    if (existing != null) {
                        throw new IOException("Kubo already has a different key named '" + kuboKeyName + "'");
                    }
                    String confirmedPeer = verifyKeyExportTarget(kubo, cfg, state, approval);
                    ChickPkgKeyStore.verifyKeyPair(key);
                    String id = kubo.keyImportPkcs8Pem(kuboKeyName, ChickPkgKeyStore.toPkcs8Pem(key));
                    if (!key.ipnsId().equals(id)) throw new IOException("Imported Kubo key ID mismatch");
                    if (!confirmedPeer.isBlank()) {
                        state.lastActivePeerId = confirmedPeer;
                        if (confirmedPeer.equals(state.keyExportPendingPeerId)) state.keyExportPendingPeerId = "";
                        state.save(dataDir);
                    }
                    alreadyPresent = false;
                }
            }
        }
        try {
            ChickPkgKeyStore.touchProfileUsage(dataDir, key.keyId(), PublisherProfileMeta.SyncState.SYNCED_KUBO);
        } catch (IOException ignored) {
            // Usage and sync state metadata update is non-critical.
        }
        return alreadyPresent;
    }

    public enum NodeReconcileState { UNCHECKED, CHECKING, ONLINE, DEGRADED, KUBO_OFFLINE }
    public enum DriftKind { DRIFT_PIN, DRIFT_MFS, DRIFT_KEY, KEY_MISMATCH, PEER_CHANGED, RECHECK, IPNS_PENDING }

    public record PackageReconcileEntry(
            String id, String name, String origin, String lifecycle,
            String localStatus, boolean localDrift, String seedingState, String lastCid,
            String pinnedCid, String mfsPath, String mfsCid, String actualMfsCid,
            EnumSet<DriftKind> drifts, List<String> details, String installedScope,
            List<LocalizedMessage> detailMessages) {
        /** {@code detailMessages} parallels {@code details} (same order) and is immutable; not part of toMap(). */
        public PackageReconcileEntry {
            detailMessages = List.copyOf(detailMessages == null ? fallbackDetails(details) : detailMessages);
        }

        /** Same entry plus one drift and its detail (the RECHECK pass after the audit). */
        PackageReconcileEntry withDetail(DriftKind drift, LocalizedMessage message) {
            drifts.add(drift);
            details.add(message.fallback());
            return new PackageReconcileEntry(id, name, origin, lifecycle, localStatus, localDrift, seedingState,
                    lastCid, pinnedCid, mfsPath, mfsCid, actualMfsCid, drifts, details, installedScope,
                    appended(detailMessages, message));
        }

        public PackageReconcileEntry(String id, String name, String origin, String lifecycle,
                String localStatus, boolean localDrift, String seedingState, String lastCid,
                String pinnedCid, String mfsPath, String mfsCid, String actualMfsCid,
                EnumSet<DriftKind> drifts, List<String> details, String installedScope) {
            this(id, name, origin, lifecycle, localStatus, localDrift, seedingState, lastCid,
                    pinnedCid, mfsPath, mfsCid, actualMfsCid, drifts, details, installedScope, null);
        }

        public PackageReconcileEntry(String id, String name, String origin, String lifecycle,
                String localStatus, boolean localDrift, String seedingState, String lastCid,
                String pinnedCid, String mfsPath, String mfsCid, String actualMfsCid,
                EnumSet<DriftKind> drifts, List<String> details) {
            this(id, name, origin, lifecycle, localStatus, localDrift, seedingState, lastCid,
                    pinnedCid, mfsPath, mfsCid, actualMfsCid, drifts, details, "", null);
        }

        public Map<String, Object> toMap() {
            var result = new LinkedHashMap<String, Object>();
            result.put("id", id);
            result.put("name", name);
            result.put("origin", origin);
            result.put("lifecycle", lifecycle);
            result.put("installedScope", wireInstalledScope());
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

        /** Wire form NONE/PARTIAL/FULL; pre-epic installs stored "" but do have a lastCid. */
        String wireInstalledScope() {
            String raw = Objects.toString(installedScope, "");
            if ("PARTIAL".equals(raw)) return "PARTIAL";
            if ("FULL".equals(raw) || "NON_BGA".equals(raw)) return "FULL";
            return Objects.toString(lastCid, "").isBlank() ? "NONE" : "FULL";
        }
    }

    public record PublishedReconcileEntry(
            String id, String name, String version, String localDir,
            String localStatus, boolean localDrift, String cid, String pinnedCid,
            String mfsPath, String actualMfsCid, String keyName, String ipnsId,
            EnumSet<DriftKind> drifts, List<String> details, List<LocalizedMessage> detailMessages) {
        /** {@code detailMessages} parallels {@code details} (same order) and is immutable; not part of toMap(). */
        public PublishedReconcileEntry {
            detailMessages = List.copyOf(detailMessages == null ? fallbackDetails(details) : detailMessages);
        }

        /** Same entry plus one drift and its detail (the RECHECK pass after the audit). */
        PublishedReconcileEntry withDetail(DriftKind drift, LocalizedMessage message) {
            drifts.add(drift);
            details.add(message.fallback());
            return new PublishedReconcileEntry(id, name, version, localDir, localStatus, localDrift, cid, pinnedCid,
                    mfsPath, actualMfsCid, keyName, ipnsId, drifts, details, appended(detailMessages, message));
        }

        public PublishedReconcileEntry(
                String id, String name, String version, String localDir,
                String localStatus, boolean localDrift, String cid, String pinnedCid,
                String mfsPath, String actualMfsCid, String keyName, String ipnsId,
                EnumSet<DriftKind> drifts, List<String> details) {
            this(id, name, version, localDir, localStatus, localDrift, cid, pinnedCid,
                    mfsPath, actualMfsCid, keyName, ipnsId, drifts, details, null);
        }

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

    private static List<LocalizedMessage> appended(List<LocalizedMessage> messages, LocalizedMessage message) {
        var out = new ArrayList<>(messages);
        out.add(message);
        return out;
    }

    private static List<LocalizedMessage> fallbackDetails(List<String> details) {
        var out = new ArrayList<LocalizedMessage>();
        if (details != null) details.forEach(d -> out.add(LocalizedMessage.fallbackOnly(d)));
        return out;
    }

    private static final class Audit {
        final EnumSet<DriftKind> drifts = EnumSet.noneOf(DriftKind.class);
        final List<String> details = new ArrayList<>();
        final List<LocalizedMessage> detailMessages = new ArrayList<>();
        String actual = "";
        boolean incomplete;
        int pinsChecked;

        /** Records one detail in both the CLI/JSON text list and the parallel localizable list. */
        void addDetail(String key, String fallback, Object... args) {
            details.add(fallback);
            detailMessages.add(LocalizedMessage.of(key, fallback, args));
        }

        void checkKey(Map<String, String> keys, String name, String expected) {
            if (keys == null || name.isBlank()) return;
            if (!keys.containsKey(name)) {
                drifts.add(DriftKind.DRIFT_KEY);
                addDetail("msg.reconcile.missingKuboKey", "Missing Kubo key: " + name, name);
            } else if (!expected.equals(keys.get(name))) {
                drifts.add(DriftKind.KEY_MISMATCH);
                addDetail("msg.reconcile.differentKuboKeyId", "Different Kubo key ID: " + name, name);
            }
        }

        void checkNode(KuboClient kubo, PeerPinRecord pins, boolean changed,
                KuboClient.CancellationToken token) throws IOException {
            if (changed) drifts.add(DriftKind.PEER_CHANGED);
            var targets = new LinkedHashSet<>(pins.directPins);
            if (!pins.pinnedCid.isBlank()) targets.add(pins.pinnedCid);
            List<String> recursiveTargets = new ArrayList<>();
            var directories = PinOwnership.directoryPins(pins.directPins);
            if (!pins.directPins.contains(pins.pinnedCid)) directories.remove(pins.pinnedCid);
            List<String> directTargets = new ArrayList<>();
            for (String path : targets) {
                String cid = KuboClient.isValidCid(path) ? path : pins.resolvedPins.get(path);
                String target = KuboClient.isValidCid(cid) ? cid : path;
                if (directories.contains(path)) directTargets.add(target);
                else recursiveTargets.add(target);
            }
            pinsChecked += targets.size();
            try {
                for (String missing : kubo.findMissingPins(recursiveTargets, true, token)) {
                    drifts.add(DriftKind.DRIFT_PIN);
                    addDetail("msg.reconcile.missingPin", "Missing pin: " + missing, missing);
                }
                for (String target : directTargets) {
                    token.throwIfCancelled();
                    var kind = kubo.pinType(target);
                    if (kind != KuboClient.PinKind.DIRECT && kind != KuboClient.PinKind.RECURSIVE) {
                        drifts.add(DriftKind.DRIFT_PIN);
                        addDetail("msg.reconcile.expectedDirectOrRecursivePin",
                                "Expected direct or recursive pin: " + target + " (" + kind + ")",
                                target, kind.name());
                    }
                }
            } catch (IOException e) {
                incomplete = true;
                addDetail("msg.reconcile.pinCheckFailed", "Pin check failed: " + e.getMessage(), e.getMessage());
            }
            if (!pins.mfsPath.isBlank()) {
                try {
                    actual = kubo.filesStat(pins.mfsPath).orElse("");
                    if (actual.isEmpty() || !actual.equals(pins.mfsCid)) {
                        drifts.add(DriftKind.DRIFT_MFS);
                        addDetail("msg.reconcile.missingOrDifferentMfs",
                                "Missing or different MFS entry: " + pins.mfsPath, pins.mfsPath);
                    }
                } catch (IOException e) {
                    incomplete = true;
                    addDetail("msg.reconcile.mfsCheckFailed", "MFS check failed: " + e.getMessage(), e.getMessage());
                }
            }
        }
    }

    private static String localStatus(ChickPkgConfig.State.PackageRecord rec, Path root,
            boolean verify, KuboClient.CancellationToken token, Audit audit) throws IOException {
        switch (rec.lifecycle) {
            case RECOVERY_PENDING, CLEANUP_PENDING -> { return rec.lifecycle.name(); }
            default -> {}
        }
        boolean drift = false;
        for (var entry : rec.files.entrySet()) {
            token.throwIfCancelled();
            var file = entry.getValue();
            if (file.state() != ChickPkgConfig.FileState.MANAGED) continue;
            try {
                Path dir = PathSafety.resolveContained(root, rec.name);
                Path path = PathSafety.resolveContained(dir, entry.getKey());
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Files.size(path) == file.fileSize()
                        && (!verify || ThreeWayDiff.sha256OfFile(path).equalsIgnoreCase(file.sha256()))) continue;
                audit.addDetail("msg.reconcile.missingOrChangedFile",
                        "Missing or changed file: " + entry.getKey(), entry.getKey());
            } catch (IOException e) {
                audit.addDetail("msg.reconcile.cannotInspectFile",
                        "Cannot inspect " + entry.getKey() + ": " + e.getMessage(), entry.getKey(), e.getMessage());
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
        ChickPkgConfig cfg;
        ChickPkgConfig.State state;
        Path journal = dataDir.resolve("tx.journal");
        boolean journalPresent;
        try (var lock = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, token::isCancelled)) {
            cfg = overrideCfg == null ? config() : overrideCfg;
            state = ChickPkgConfig.State.load(dataDir);
            journalPresent = Files.exists(journal, LinkOption.NOFOLLOW_LINKS);
        }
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
                    keys.addDetail("msg.reconcile.peerCheckFailed", "Peer check failed: " + e.getMessage(),
                            e.getMessage());
                }
                if (peerId.isBlank()) {
                    node = NodeReconcileState.DEGRADED;
                    keys.details.add("Peer ID unverified; remote ownership checks skipped");
                }
                token.throwIfCancelled();
            }
            boolean verifiedPeer = !peerId.isBlank();
            if (verifiedPeer) {
                try {
                    remote = kubo.keyList();
                } catch (IOException e) {
                    node = NodeReconcileState.DEGRADED;
                    keys.addDetail("msg.reconcile.keyCheckFailed", "Key check failed: " + e.getMessage(),
                            e.getMessage());
                }
                if (remote != null) {
                    for (var profile : ChickPkgKeyStore.listProfiles(dataDir)) {
                        if (profile.isPackageKey() && (remote.containsKey(profile.kuboKeyName())
                                || profile.syncState() == PublisherProfileMeta.SyncState.SYNCED_KUBO
                                || profile.syncState() == PublisherProfileMeta.SyncState.DRIFT
                                || state.published.values().stream().anyMatch(p ->
                                        profile.ipnsId().equals(p.lastPublishedIpnsId)
                                        || p.ipnsPublished && profile.ipnsId().equals(p.ipnsId)))) {
                            keys.checkKey(remote, profile.kuboKeyName(), profile.ipnsId());
                        }
                    }
                }
            }
            boolean changed = !peerId.isBlank() && !previous.isBlank() && !previous.equals(peerId);
            var peer = state.kuboPeers.getOrDefault(reachable ? peerId : previous,
                    new ChickPkgConfig.State.PeerKuboState());
            for (var rec : state.packages.values()) {
                token.throwIfCancelled();
                if (targetIdOrNull != null && !targetIdOrNull.equals(rec.id)) continue;
                var audit = new Audit();
                String status = localStatus(rec, root, verifyHashes, token, audit);
                var pins = peer.packages.getOrDefault(rec.id, new PeerPinRecord());
                if (!reachable && state.kuboPeers.isEmpty())
                    pins = PinOwnership.packagePins(state, "", rec);
                if (verifiedPeer) audit.checkNode(kubo, pins, changed, token);
                totalPinsChecked += audit.pinsChecked;
                if (audit.incomplete) node = NodeReconcileState.DEGRADED;
                String seeding = reachable && !verifiedPeer ? "UNKNOWN" : pins.seedingState().name();
                packages.add(new PackageReconcileEntry(rec.id, rec.name, rec.origin, rec.lifecycle.name(),
                        status, !"OK".equals(status), seeding, rec.lastCid, pins.pinnedCid, pins.mfsPath,
                        pins.mfsCid, audit.actual, audit.drifts, audit.details, rec.installedScope,
                        audit.detailMessages));
            }
            for (var pub : state.published.values()) {
                token.throwIfCancelled();
                if (targetIdOrNull != null && !targetIdOrNull.equals(pub.id)) continue;
                var audit = new Audit();
                var pins = peer.published.getOrDefault(pub.id, new PeerPinRecord());
                boolean present = !pub.localDir.isBlank()
                        && Files.isDirectory(Path.of(pub.localDir), LinkOption.NOFOLLOW_LINKS);
                if (!present) audit.addDetail("msg.reconcile.missingPubDir", "Missing publication directory");
                if (!pub.ipnsPublished && !pub.ipnsId.isBlank()) {
                    audit.addDetail("msg.reconcile.ipnsPending",
                            "IPNS_PENDING: current CID has not been published to IPNS");
                    if (reachable) audit.drifts.add(DriftKind.IPNS_PENDING);
                }
                if (verifiedPeer) {
                    audit.checkNode(kubo, pins, changed, token);
                    String keyName = pub.ipnsKeyName.isBlank() ? pub.keyName : pub.ipnsKeyName;
                    if (!pub.ipnsId.isBlank() && (pub.ipnsPublished || pub.ipnsId.equals(pub.lastPublishedIpnsId)
                            || remote != null && remote.containsKey(keyName))) {
                        audit.checkKey(remote, keyName, pub.ipnsId);
                    }
                }
                totalPinsChecked += audit.pinsChecked;
                if (audit.incomplete) node = NodeReconcileState.DEGRADED;
                published.add(new PublishedReconcileEntry(pub.id, pub.name, pub.version, pub.localDir,
                        present ? "OK" : "MISSING", !present, pub.cid, pins.pinnedCid, pins.mfsPath,
                        audit.actual, pub.keyName, pub.ipnsId, audit.drifts, audit.details,
                        audit.detailMessages));
            }
            token.throwIfCancelled();
            long checkedAt = System.currentTimeMillis();
            try (var lock = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, token::isCancelled)) {
                // Reload without the transient journal lifecycle overlay. Merge only audit metadata.
                var snapshot = ChickPkgConfig.State.loadSnapshot(dataDir);
                boolean journalChanged = journalPresent != Files.exists(journal, LinkOption.NOFOLLOW_LINKS);
                for (int i = 0; i < packages.size(); i++) {
                    var entry = packages.get(i);
                    var latest = snapshot.packages.get(entry.id());
                    if (journalChanged || latest == null || !Objects.equals(entry.lastCid(), latest.lastCid)
                            || !Objects.equals(entry.installedScope(), latest.installedScope)
                            || !Objects.equals(state.packages.get(entry.id()).resolvedCid, latest.resolvedCid)) {
                        packages.set(i, entry.withDetail(DriftKind.RECHECK, LocalizedMessage.of(
                                "msg.reconcile.recheckPackage", "RECHECK: package or transaction changed during audit")));
                    }
                }
                for (int i = 0; i < published.size(); i++) {
                    var entry = published.get(i);
                    var latest = snapshot.published.get(entry.id());
                    if (latest == null || !entry.cid().equals(latest.cid)
                            || latest.ipnsPublished != state.published.get(entry.id()).ipnsPublished) {
                        published.set(i, entry.withDetail(DriftKind.RECHECK, LocalizedMessage.of(
                                "msg.reconcile.recheckPublication", "RECHECK: publication changed during audit")));
                    }
                }
                if (overrideCfg == null) {
                    if (!peerId.isBlank() && snapshot.lastActivePeerId.isBlank()) snapshot.lastActivePeerId = peerId;
                    snapshot.lastReconciledEpochMs = Math.max(snapshot.lastReconciledEpochMs, checkedAt);
                    snapshot.save(dataDir);
                }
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

    RemoteGeneration verifiedGeneration(KuboClient kubo, String cid, String fallbackId,
            KuboClient.CancellationToken cancel, Set<String> metadata,
            ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord candidate, SourceTrust trust)
            throws IOException {
        var remote = readGeneration(kubo, cid, fallbackId, fallbackId, cancel, metadata);
        if (!trust.expectedDelegatedIpns().isEmpty()) {
            // An existing subscription can also pin this package by its authenticated ID (e.g. DNSLink).
            for (var prior : state.packages.values()) {
                if (prior.trustedIpnsId.isBlank() || !remote.manifest().id.equals(prior.authenticatedPackageId))
                    continue;
                if (!trust.trustedSigner().isBlank() && !trust.trustedSigner().equals(prior.trustedIpnsId))
                    throw new IOException("Conflicting trusted publishers for package ID");
                trust = new SourceTrust(trust.sourceKind(), trust.expectedDelegatedIpns(), prior.trustedIpnsId);
            }
        }
        remote.verify(candidate, trust);
        return remote;
    }

    private RemoteGeneration readGeneration(KuboClient kubo, String rootCid, String fallbackId,
            String fallbackName, KuboClient.CancellationToken cancel, Set<String> metadata) throws IOException {
        String signature = metadata.contains(PackageSigner.SIG_FILE_NAME)
                ? kubo.catString(rootCid + "/" + PackageSigner.SIG_FILE_NAME, KuboClient.MAX_MANIFEST_BYTES, cancel)
                : null;
        if (metadata.contains(ChickPkgIndex.FILE_NAME))
            return readIndexed(kubo, rootCid, metadata, signature, cancel);
        if (metadata.contains(ChickPkgToml.FILE_NAME)) {
            var meta = ChickPkgToml.parse(kubo.catString(rootCid + "/" + ChickPkgToml.FILE_NAME,
                    KuboClient.MAX_MANIFEST_BYTES, cancel));
            Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
            walkLsTree(kubo, rootCid, "", tree, new ArrayList<>(), meta, cancel);
            PathSafety.checkCaseCollisions(tree.keySet());
            long[] remaining = { limits.maxPackageDownloadBytes() };
            var result = BgaClassifier.classify(meta, List.copyOf(tree.keySet()), List.of(), null, rel -> {
                byte[] bytes = kubo.catBytes(rootCid + "/" + rel,
                        Math.min(remaining[0], Math.min(MAX_CHART_BYTES, limits.maxSingleFileBytes())), cancel);
                remaining[0] -= bytes.length;
                return bytes;
            });
            var files = new LinkedHashMap<>(result.files());
            if (signature != null) {
                // Remote classification has no local file sizes or hashes. Stream even policy-excluded files.
                long budget = Math.min(limits.maxTotalExtractBytes(), limits.maxPackageDownloadBytes());
                for (var entry : files.entrySet()) {
                    var f = entry.getValue();
                    var hash = kubo.hashFile(rootCid + "/" + f.path(), Math.min(budget, limits.maxSingleFileBytes()), cancel);
                    budget -= hash.bytes();
                    entry.setValue(new ChickPkgManifest.FileEntry(f.path(), hash.bytes(), hash.sha256(), f.category(), f.preserve()));
                }
            }
            var manifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, meta.id, meta.name, meta.version,
                    "", List.of(), files, result.cp932Warnings());
            return new RemoteGeneration(null, manifest, signature, null, meta);
        }
        if (metadata.contains("chick-pkg.json")) {
            String raw = kubo.catString(rootCid + "/chick-pkg.json", KuboClient.MAX_MANIFEST_BYTES, cancel);
            var manifest = ChickPkgManifest.parse(raw, limits);
            return new RemoteGeneration(null, manifest, signature, null, null);
        }

        if (signature != null) throw new IOException("Signed package requires a manifest");
        // Legacy CID without chick-pkg.json: traverse with resolve-type=true
        Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
        List<String> cp932Warnings = new ArrayList<>();
        walkLsTree(kubo, rootCid, "", files, cp932Warnings, null, cancel);
        if (files.isEmpty()) {
            throw new IOException("No files found in IPFS CID: " + rootCid);
        }
        PathSafety.checkCaseCollisions(files.keySet());
        var manifest = new ChickPkgManifest(
                ChickPkgManifest.SCHEMA_VERSION,
                PathSafety.validatePackageName(fallbackId),
                PathSafety.validatePackageName(fallbackName),
                "legacy",
                "",
                List.of(),
                files,
                cp932Warnings
        );
        return new RemoteGeneration(null, manifest, null, null, null);
    }

    void walkLsTree(
            KuboClient kubo,
            String cid,
            String prefix,
            Map<String, ChickPkgManifest.FileEntry> out,
            List<String> cp932Warnings
    ) throws IOException {
        walkLsTree(kubo, cid, prefix, out, cp932Warnings, null, Set.of(), null);
    }

    private void walkLsTree(KuboClient kubo, String cid, String prefix,
            Map<String, ChickPkgManifest.FileEntry> out, List<String> cp932Warnings, ChickPkgToml meta,
            KuboClient.CancellationToken cancel) throws IOException {
        walkLsTree(kubo, cid, prefix, out, cp932Warnings, meta,
                BgaClassifier.declaredSubpackagePathsLower(meta), cancel);
    }

    private void walkLsTree(KuboClient kubo, String cid, String prefix,
            Map<String, ChickPkgManifest.FileEntry> out, List<String> cp932Warnings,
            ChickPkgToml meta, Set<String> declared, KuboClient.CancellationToken cancel) throws IOException {
        var links = kubo.listDir(cid, true, cancel);
        boolean root = prefix.isEmpty();
        if (!root && meta != null && !meta.absorbNested) {
            for (var link : links) {
                if (ChickPkgToml.FILE_NAME.equalsIgnoreCase(link.name()) && !kubo.isDirectory(link)) return;
            }
        }
        Set<String> seen = new HashSet<>();
        for (var link : links) {
            String name = link.name();
            String raw = root ? name : prefix + "/" + name;
            boolean directory = kubo.isDirectory(link);
            if (meta != null && directory && BgaClassifier.classifyDirectoryExclusion(
                    name, raw, meta.absorbNested, declared, null) != BgaClassifier.DirExclusion.NONE) continue;
            String rel = PathSafety.normalizeRelativePath(raw);
            if (PathSafety.isReservedMetadataPath(rel) && (meta == null || !root || directory
                    || !(ChickPkgToml.FILE_NAME.equals(name) || PackageSigner.SIG_FILE_NAME.equals(name)
                        || ChickPkgIndex.FILE_NAME.equals(name))))
                throw new IOException("Reserved metadata path in payload: " + rel);
            if (!seen.add(rel) || out.containsKey(rel)) throw new IOException("Duplicate payload path: " + rel);
            if (name.contains("/") || name.contains("\\")) throw new IOException("Invalid link name: " + name);
            if (directory) {
                walkLsTree(kubo, link.hash(), rel, out, cp932Warnings, meta, declared, cancel);
                continue;
            }
            if (meta != null && BgaClassifier.isExcludedTraversalFile(name, rel, root, meta.absorbNested)) continue;
            if (out.size() >= limits.maxEntries())
                throw new IOException("Entry count exceeds limit (" + limits.maxEntries() + ")");
            var category = PathSafety.isChartPath(rel)
                    ? ChickPkgManifest.Category.CHART : ChickPkgManifest.Category.OTHER;
            out.put(rel, new ChickPkgManifest.FileEntry(rel, -1L, "", category, false));
            if (!PathSafety.isCp932Encodable(rel)) cp932Warnings.add(rel);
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
