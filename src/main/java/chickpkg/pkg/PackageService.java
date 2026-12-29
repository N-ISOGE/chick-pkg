package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.crypto.ChickPkgKeyStore;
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
            String cid = "cid".equals(parsed.kind()) ? parsed.target() : kubo.resolveName(parsed.target());
            var metadata = metadataNames(kubo.listDir(cid, false));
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
        // Same 2 s L0 backoff as download; in the daemon both run serialized on the download worker.
        try (AutoCloseable ignored = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                cancel == null ? null : cancel::isCancelled)) {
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
        var parsed = KuboClient.parseAddress(sub.source());
        boolean snapshot = sub.sourceKind() == SourceKind.snapshot;
        if (snapshot != "cid".equals(parsed.kind())) throw new IOException("Source kind does not match address");
        boolean kindChanged = rec.address != null && !rec.address.isBlank() && !rec.resolvedCid.isBlank()
                && ChickPkgConfig.Subscription.inferKind(rec.address) != sub.sourceKind();
        if (snapshot && kindChanged) throw new IOException("Source kind changed; use explicit source conversion");
        if (snapshot && !parsed.target().equals(rec.resolvedCid.isBlank() ? rec.lastCid : rec.resolvedCid))
            clearTrust(rec);
        var trust = sourceTrust(parsed, state, rec);
        if (cancel != null) cancel.throwIfCancelled();
        String resolvedCid;
        try {
            resolvedCid = snapshot ? parsed.target() : kubo.resolveName(parsed.target());
        } catch (IOException e) {
            if (kindChanged) throw e;
            return offlineFallback(state, rec, e);
        }

        List<KuboClient.LsLink> links;
        try {
            links = kubo.listDir(resolvedCid, false);
        } catch (IOException e) {
            if (kindChanged || !isConnectivityFailure(e)) throw e;
            return offlineFallback(state, rec, e);
        }
        var metadata = metadataNames(links);
        boolean indexed = metadata.contains(ChickPkgIndex.FILE_NAME);
        boolean signed = metadata.contains(PackageSigner.SIG_FILE_NAME);
        if (indexed) PackageIndexStore.validateGenerationPaths(dataDir, sub.id());
        boolean same = resolvedCid.equals(rec.lastCid) && !rec.files.isEmpty();
        rec.address = sub.source();
        if (!signed && (trust.requiresSignature() || (indexed && !snapshot)))
            throw new IOException("Missing signature for trusted package");
        if (!indexed && sub.mode() == SubscriptionMode.index_only)
            throw new IOException("Index-only sync requires " + ChickPkgIndex.FILE_NAME);

        var extraWarnings = new ArrayList<String>();
        ChickPkgManifest manifest;
        ResolvedPackage resolved;
        RemoteGeneration generation = null;
        if (!indexed && !signed && same && rec.subpackages.isEmpty() && (rec.includeBga || rec.tracksExclusions)) {
            Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
            rec.files.forEach((path, f) -> files.put(path, new ChickPkgManifest.FileEntry(
                    path, f.fileSize(), f.sha256(), f.category(), f.preserve())));
            manifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, rec.id, rec.name, "",
                    "", List.of(), files, List.of());
            resolved = singlePackageResolved(manifest, rec.id, resolvedCid);
        } else {
            try {
                var budget = new ResourceBudget(limits);
                var remote = readGeneration(kubo, resolvedCid, rec.id, rec.name, cancel, metadata, budget);
                var parentEnv = remote.verify(rec, trust);
                if (indexed) generation = remote;
                if (sub.mode() == SubscriptionMode.index_only) {
                    manifest = remote.manifest();
                    resolved = singlePackageResolved(manifest, rec.id, resolvedCid);
                } else {
                    resolved = resolveSubpackageTree(kubo, resolvedCid, rec.id, remote, parentEnv,
                            rec.subpackages, parsed, budget, cancel);
                    manifest = resolved.manifest();
                }
            } catch (IOException e) {
                if (kindChanged || !indexed || !isConnectivityFailure(e)) throw e;
                return offlineFallback(state, rec, e);
            }
        }
        if (kindChanged) throw new IOException("Source kind changed; use explicit source conversion");
        extraWarnings.addAll(manifest.cp932Warnings.stream()
                .map(p -> "Non-CP932 path (LR2 compatibility warning): " + p).toList());
        if (cancel != null) cancel.throwIfCancelled();
        boolean sameIndex = resolvedCid.equals(rec.resolvedCid);
        String previousCid = rec.resolvedCid;
        rec.resolvedCid = resolvedCid;
        rec.resolvedAtEpochMs = System.currentTimeMillis();
        rec.stale = false;
        if (sub.mode() == SubscriptionMode.index_only) {
            // Metadata-only updates retain installed files and existing pin/MFS ownership.
            if (cfg.seeding == ChickPkgConfig.Seeding.full_pack)
                extraWarnings.add("Index-only sync skipped full_pack seeding and MFS");
            rec.pendingIndexCid = resolvedCid;
            rec.lifecycle = rec.lastCid == null || rec.lastCid.isBlank() ? ChickPkgConfig.PackageLifecycle.UNINSTALLED
                    : same || "PARTIAL".equals(rec.installedScope) ? ChickPkgConfig.PackageLifecycle.INSTALLED
                    : ChickPkgConfig.PackageLifecycle.UPDATE_AVAILABLE;
            saveGeneration(rec, generation);
            state.packages.put(rec.id, rec);
            state.save(dataDir);
            return new SyncSummary(rec.id, rec.name, resolvedCid, sameIndex, 0, 0, 0, List.of(), extraWarnings);
        }

        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, PathSafety.validatePackageName(rec.name));
        var hints = indexed && same && ipfsRoot.toString().equals(rec.installRoot)
                ? PackageIndexStore.loadStatCache(dataDir, rec.id, resolvedCid, rec.signedFilesDigest, ipfsRoot.toString())
                : Map.<String, PackageIndexStore.CachedStat>of();
        var plan = ThreeWayDiff.compute(rec.collectAllManagedFiles(), manifest.files, packageDir, cfg.includeBga,
                cfg.preserveOrig, hints);
        rec.installedScope = cfg.includeBga ? "FULL" : "NON_BGA";
        rec.pendingIndexCid = "";
        rec.lifecycle = ChickPkgConfig.PackageLifecycle.APPLYING;
        WalUpdater.ApplyResult applied;
        try {
            applied = updater.apply(state, rec, resolvedCid, resolved, plan, cfg.seeding, cfg.includeBga, cancel,
                    progress, WalUpdater.StagingVerifier.NONE, generation == null ? null : generation.toml());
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
            saveGeneration(rec, generation);
            saveStats(rec, packageDir);
        } else if (!previousCid.isEmpty() && !sameIndex) {
            PackageIndexStore.deletePackageArtifacts(dataDir, rec.id);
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
        return new SyncSummary(prior.id, prior.name, cid, true, 0, 0, 0, List.of(),
                List.of("Resolution failed; keeping cached CID " + cid + ": " + failure.getMessage()));
    }

    private static void clearTrust(ChickPkgConfig.State.PackageRecord rec) {
        rec.trustedIpnsId = "";
        rec.authenticatedPackageId = "";
        rec.signedAtEpochMs = 0;
        rec.signedFilesDigest = "";
        rec.keyScope = "";
    }

    private static Set<String> metadataNames(List<KuboClient.LsLink> links) throws IOException {
        Set<String> names = new HashSet<>();
        for (var link : links) {
            String name = link.name();
            if ("chick-pkg.json".equals(name) && !link.isDirectory()) names.add(name);
            if (!PathSafety.isReservedMetadataPath(name)) continue;
            if (link.isDirectory() || !names.add(name) || !(ChickPkgToml.FILE_NAME.equals(name)
                    || ChickPkgIndex.FILE_NAME.equals(name) || PackageSigner.SIG_FILE_NAME.equals(name)))
                throw new IOException("Reserved metadata path: " + name);
        }
        return names;
    }

    private record RemoteGeneration(ChickPkgIndex index, ChickPkgManifest manifest, String signature,
            String toml, ChickPkgToml meta) {
        PackageSigner.SignedEnvelope envelope() throws IOException {
            try {
                return PackageSigner.parseEnvelope(signature);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Malformed signature", invalid);
            }
        }

        PackageSigner.SignedEnvelope verify(ChickPkgConfig.State.PackageRecord candidate, SourceTrust trust) throws IOException {
            if (signature != null) {
                var env = envelope();
                verifySigned(env, candidate, trust);
                return env;
            }
            if (trust.requiresSignature()) throw new IOException("Missing signature for trusted package");
            return null;
        }

        void verifySigned(PackageSigner.SignedEnvelope envelope, ChickPkgConfig.State.PackageRecord candidate,
                SourceTrust trust) throws IOException {
            if (!trust.trustedSigner().isBlank() && !trust.trustedSigner().equals(envelope.ipnsId()))
                throw new IOException("Signer key changed from previously trusted IPNS ID");
            var result = PackageSigner.verifyEnvelope(envelope, manifest.id, manifest.version,
                    meta == null ? null : meta.keyScope, PackageSigner.computeFilesDigest(manifest.files),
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

    private void saveGeneration(ChickPkgConfig.State.PackageRecord rec, RemoteGeneration generation) throws IOException {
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
                        PackageSigner.computeFilesDigest(index.toManifestFiles()), null,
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
            ChickPkgConfig.State.load(dataDir);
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
                boolean known = !peerId.isBlank();
                if (!known && (!state.kuboPeers.isEmpty() || rec == null))
                    return new UnpinResult(id, false, false, false, "Peer unavailable, scoped records retained");
                var peer = state.peerState(peerId);
                var orphan = includeSub && rec == null && known ? peer.packages.get(id) : null;
                if (rec == null && !hasPub && orphan == null)
                    return new UnpinResult(id, false, false, false, "Unknown target", false, false, known, "UNKNOWN");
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
                if (peer != null && hasPub && peer.published.containsKey(id)) {
                    targets.add(new UnpinTargetEntry(
                            new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.PUBLISHED, id),
                            peer.published.get(id)));
                }
                boolean removed = false, unlinked = false, blocked = false;
                var previousPins = new LinkedHashSet<String>();
                String warning = "";
                for (var entry : targets) {
                    var pins = entry.pins();
                    if (!pins.pinnedCid.isBlank()) previousPins.add(pins.pinnedCid);
                    previousPins.addAll(pins.directPins);
                    previousPins.addAll(pins.resolvedPins.values());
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
                if (orphan != null && orphan.isEmpty()) peer.packages.remove(id);
                if (known && state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
                state.save(dataDir);
                boolean released = !targets.isEmpty() && targets.stream().allMatch(entry -> entry.pins().isEmpty());
                if (blocked) warning = "DRIFT_MFS: foreign entry retained. " + warning;
                if (!known) warning = "Peer unavailable. " + warning;
                boolean shared = previousPins.stream().anyMatch(cid -> state.isCidPinnedByOther(peerId, null, cid));
                String seeding = blocked ? "DRIFT_MFS" : !known || !released ? "UNKNOWN"
                        : shared ? "SHARED" : "UNPINNED";
                return new UnpinResult(id, removed, unlinked, blocked, warning.trim(),
                        known && released && warning.isBlank(), known && released, known, seeding);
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

            if (releasePins && hasKuboState) {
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

            PackageIndexStore.invalidateStatCache(dataDir, id);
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

            PackageIndexStore.deletePackageArtifacts(dataDir, id);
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
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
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

    /** Forget this peer's tracking only. The remote entry is not inspected or changed. */
    public void detachMfsDrift(String id, boolean published) throws IOException {
        try (var lock = AtomicFiles.acquireDataLock(dataDir); var kubo = openKubo()) {
            ChickPkgConfig.State.load(dataDir);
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

    public boolean importKeyToKubo(String keyName, KeyExportApproval approval) throws IOException {
        return importKeyToKubo(ChickPkgKeyStore.loadKey(dataDir, keyName), approval);
    }

    public boolean importKeyToKubo(ChickPkgKeyStore.KeyRecord key, KeyExportApproval approval) throws IOException {
        if (key == null) throw new IOException("Key is required");
        if (key.keyScope() != ChickPkgToml.KeyScope.package_scope) {
            throw new IOException(ChickPkgKeyStore.ERR_PUBLISHER_OFFLINE_ONLY);
        }
        boolean alreadyPresent;
        try (var lock = AtomicFiles.acquireDataLock(dataDir)) {
            ChickPkgConfig.State.load(dataDir);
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
            EnumSet<DriftKind> drifts, List<String> details, String installedScope) {
        public PackageReconcileEntry(String id, String name, String origin, String lifecycle,
                String localStatus, boolean localDrift, String seedingState, String lastCid,
                String pinnedCid, String mfsPath, String mfsCid, String actualMfsCid,
                EnumSet<DriftKind> drifts, List<String> details) {
            this(id, name, origin, lifecycle, localStatus, localDrift, seedingState, lastCid,
                    pinnedCid, mfsPath, mfsCid, actualMfsCid, drifts, details, "");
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
                boolean recursive = !path.equals(pins.pinnedCid) || !pins.directPins.contains(path);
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
                String status = localStatus(rec, root, verifyHashes, token, audit.details);
                var pins = peer.packages.getOrDefault(rec.id, new PeerPinRecord());
                if (peerId.isBlank() && state.kuboPeers.isEmpty())
                    pins = PinOwnership.packagePins(state, "", rec);
                if (reachable) audit.checkNode(kubo, pins, changed, token);
                totalPinsChecked += audit.pinsChecked;
                if (audit.incomplete) node = NodeReconcileState.DEGRADED;
                String seeding = !pins.pinnedCid.isBlank() && !pins.directPins.contains(pins.pinnedCid)
                        ? "PINNED_FULL" : pins.directPins.isEmpty() ? "UNPINNED" : "PINNED_INSTALLED";
                packages.add(new PackageReconcileEntry(rec.id, rec.name, rec.origin, rec.lifecycle.name(),
                        status, !"OK".equals(status), seeding, rec.lastCid, pins.pinnedCid, pins.mfsPath,
                        pins.mfsCid, audit.actual, audit.drifts, audit.details, rec.installedScope));
            }
            for (var pub : state.published.values()) {
                token.throwIfCancelled();
                if (targetIdOrNull != null && !targetIdOrNull.equals(pub.id)) continue;
                var audit = new Audit();
                var pins = peer.published.getOrDefault(pub.id, new PeerPinRecord());
                boolean present = !pub.localDir.isBlank()
                        && Files.isDirectory(Path.of(pub.localDir), LinkOption.NOFOLLOW_LINKS);
                if (!present) audit.details.add("Missing publication directory");
                if (!pub.ipnsPublished && !pub.ipnsId.isBlank()) {
                    audit.details.add("IPNS_PENDING: current CID has not been published to IPNS");
                    if (reachable) audit.drifts.add(DriftKind.IPNS_PENDING);
                }
                if (reachable) {
                    audit.checkNode(kubo, pins, changed, token);
                    if (!pub.ipnsId.isBlank() && (pub.ipnsPublished || pub.ipnsId.equals(pub.lastPublishedIpnsId)
                            || remote != null && remote.containsKey(pub.ipnsKeyName))) {
                        audit.checkKey(remote, pub.ipnsKeyName.isBlank() ? pub.keyName : pub.ipnsKeyName, pub.ipnsId);
                    }
                }
                totalPinsChecked += audit.pinsChecked;
                if (audit.incomplete) node = NodeReconcileState.DEGRADED;
                published.add(new PublishedReconcileEntry(pub.id, pub.name, pub.version, pub.localDir,
                        present ? "OK" : "MISSING", !present, pub.cid, pins.pinnedCid, pins.mfsPath,
                        audit.actual, pub.keyName, pub.ipnsId, audit.drifts, audit.details));
            }
            token.throwIfCancelled();
            long checkedAt = System.currentTimeMillis();
            try (var lock = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS, token::isCancelled)) {
                // Reload without the transient journal lifecycle overlay. Merge only audit metadata.
                var snapshot = ChickPkgConfig.State.loadSnapshot(dataDir);
                boolean journalChanged = journalPresent != Files.exists(journal, LinkOption.NOFOLLOW_LINKS);
                for (var entry : packages) {
                    var latest = snapshot.packages.get(entry.id());
                    if (journalChanged || latest == null || !Objects.equals(entry.lastCid(), latest.lastCid)
                            || !Objects.equals(entry.installedScope(), latest.installedScope)
                            || !Objects.equals(state.packages.get(entry.id()).resolvedCid, latest.resolvedCid)) {
                        entry.drifts().add(DriftKind.RECHECK);
                        entry.details().add("RECHECK: package or transaction changed during audit");
                    }
                }
                for (var entry : published) {
                    var latest = snapshot.published.get(entry.id());
                    if (latest == null || !entry.cid().equals(latest.cid)
                            || latest.ipnsPublished != state.published.get(entry.id()).ipnsPublished) {
                        entry.drifts().add(DriftKind.RECHECK);
                        entry.details().add("RECHECK: publication changed during audit");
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

    private static ResolvedPackage singlePackageResolved(ChickPkgManifest manifest, String packageId, String rootCid) {
        Map<String, String> sourceCidPaths = new LinkedHashMap<>();
        Map<String, String> ownerKeys = new LinkedHashMap<>();
        for (String rel : manifest.files.keySet()) {
            sourceCidPaths.put(rel, rootCid + "/" + rel);
            ownerKeys.put(rel, SharedAssetStore.parentFileOwnerKey(packageId, rel));
        }
        return new ResolvedPackage(manifest, sourceCidPaths, ownerKeys, new LinkedHashMap<>(), new LinkedHashMap<>());
    }

    ChickPkgManifest verifiedManifest(KuboClient kubo, String cid, String fallbackId,
            KuboClient.CancellationToken cancel, List<KuboClient.LsLink> links,
            ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord candidate, SourceTrust trust)
            throws IOException {
        return resolveVerifiedPackageTree(kubo, cid, fallbackId, cancel, links, state, candidate, trust, null).manifest();
    }

    public ResolvedPackage resolvePackageTree(KuboClient kubo, String cid, String fallbackId,
            KuboClient.CancellationToken cancel, List<KuboClient.LsLink> links,
            ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord candidate,
            KuboClient.ParsedAddress parsedAddress) throws IOException {
        return resolveVerifiedPackageTree(kubo, cid, fallbackId, cancel, links, state, candidate,
                sourceTrust(parsedAddress, state, candidate), parsedAddress);
    }

    ResolvedPackage resolveVerifiedPackageTree(KuboClient kubo, String cid, String fallbackId,
            KuboClient.CancellationToken cancel, List<KuboClient.LsLink> links,
            ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord candidate, SourceTrust trust,
            KuboClient.ParsedAddress parsedAddress) throws IOException {
        var budget = new ResourceBudget(limits);
        var remote = readGeneration(kubo, cid, fallbackId, fallbackId, cancel, metadataNames(links), budget);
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
        var parentEnv = remote.verify(candidate, trust);
        return resolveSubpackageTree(kubo, cid, fallbackId, remote, parentEnv,
                candidate == null ? Map.of() : candidate.subpackages, parsedAddress, budget, cancel);
    }

    private ResolvedPackage resolveSubpackageTree(
            KuboClient kubo,
            String rootCid,
            String fallbackId,
            RemoteGeneration remote,
            PackageSigner.SignedEnvelope parentEnvelope,
            Map<String, ChickPkgConfig.State.SubpackageRecord> prevSubpackages,
            KuboClient.ParsedAddress parsedAddress,
            ResourceBudget budget,
            KuboClient.CancellationToken cancel
    ) throws IOException {
        ChickPkgManifest parentManifest = remote.manifest();
        ChickPkgToml meta = remote.meta();
        if (meta == null || meta.subpackages.isEmpty()) {
            return singlePackageResolved(parentManifest, fallbackId, rootCid);
        }

        Map<String, ChickPkgManifest.FileEntry> ownFiles = parentManifest.files;
        validateSubpackageMounts(meta.subpackages, ownFiles.keySet());

        Map<String, ChickPkgManifest.FileEntry> allFiles = new LinkedHashMap<>(ownFiles);
        List<ChickPkgManifest.ChartEntry> allCharts = new ArrayList<>(parentManifest.charts);
        List<String> allCp932Warnings = new ArrayList<>(parentManifest.cp932Warnings);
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

    private RemoteGeneration readGeneration(KuboClient kubo, String rootCid, String fallbackId,
            String fallbackName, KuboClient.CancellationToken cancel, Set<String> metadata) throws IOException {
        return readGeneration(kubo, rootCid, fallbackId, fallbackName, cancel, metadata, new ResourceBudget(limits));
    }

    private RemoteGeneration readGeneration(KuboClient kubo, String rootCid, String fallbackId,
            String fallbackName, KuboClient.CancellationToken cancel, Set<String> metadata,
            ResourceBudget budget) throws IOException {
        String signature = metadata.contains(PackageSigner.SIG_FILE_NAME)
                ? kubo.catString(rootCid + "/" + PackageSigner.SIG_FILE_NAME, KuboClient.MAX_MANIFEST_BYTES, cancel)
                : null;
        if (metadata.contains(ChickPkgIndex.FILE_NAME)) {
            var indexedGen = readIndexed(kubo, rootCid, metadata, signature, cancel);
            for (var f : indexedGen.manifest().files.values()) {
                budget.consumeEntry();
                budget.consumeExtractBytes(f.fileSize());
            }
            return indexedGen;
        }
        if (metadata.contains(ChickPkgToml.FILE_NAME)) {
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
            var files = new LinkedHashMap<>(result.files());
            if (signature != null) {
                // Remote classification has no local file sizes or hashes. Stream even policy-excluded files.
                for (var entry : files.entrySet()) {
                    var f = entry.getValue();
                    var hash = kubo.hashFile(rootCid + "/" + f.path(), budget.maxHashBytes(), cancel);
                    budget.consumeDownloadBytes(hash.bytes());
                    budget.consumeExtractBytes(hash.bytes());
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
            for (var f : manifest.files.values()) {
                budget.consumeEntry();
                budget.consumeExtractBytes(f.fileSize());
            }
            return new RemoteGeneration(null, manifest, signature, null, null);
        }

        if (signature != null) throw new IOException("Signed package requires a manifest");
        // Legacy CID without chick-pkg.json: traverse with resolve-type=true
        Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
        List<String> cp932Warnings = new ArrayList<>();
        walkLsTree(kubo, rootCid, "", files, cp932Warnings, null, budget);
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
            if (PathSafety.isReservedMetadataPath(rel)
                    && (meta == null || link.isDirectory()
                        || !(ChickPkgToml.FILE_NAME.equals(rel) || PackageSigner.SIG_FILE_NAME.equals(rel))))
                throw new IOException("Reserved metadata path in payload: " + rel);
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
