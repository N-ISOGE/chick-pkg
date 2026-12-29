package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/**
 * 4-stage WAL updater (STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED) with:
 * - Relative targets in tx.journal reconstructed from validated ipfsRoot/packageName
 * - Symlink & NTFS junction rejection on roots and all paths
 * - Separate staging/payload and staging/rollback directories
 * - Pre-journaled createdTargets + previous PackageRecord snapshot before moves
 * - NTFS backoff retries on backup, move, delete; journal retained if recovery fails
 * - Actual legacy SHA-256 & byte-size persistence and BGA exclusion tracking
 */
public final class WalUpdater {
    public enum Stage { STAGING, BACKUP_OLD, MOVED_NEW, COMMITTED, ROLLED_BACK }

    @FunctionalInterface
    public interface FaultInjector {
        void beforeStageTransition(Stage nextStage) throws IOException;
        FaultInjector NONE = next -> {};
    }

    @FunctionalInterface
    public interface StagingVerifier {
        void verify(Path payloadDir) throws IOException;
        StagingVerifier NONE = dir -> {};
    }

    public record ApplyResult(
            List<Path> addedOrUpdatedCharts,
            int downloadedFiles,
            int deletedFiles,
            int origBackups,
            List<String> warnings
    ) {}

    private final Path dataDir;
    private final Path ipfsRoot;
    private final KuboClient kubo;
    private final ChickPkgManifest.Limits limits;
    private final FaultInjector faultInjector;

    public WalUpdater(Path dataDir, Path ipfsRoot, KuboClient kubo) {
        this(dataDir, ipfsRoot, kubo, ChickPkgManifest.Limits.DEFAULT, FaultInjector.NONE);
    }

    public WalUpdater(
            Path dataDir,
            Path ipfsRoot,
            KuboClient kubo,
            ChickPkgManifest.Limits limits,
            FaultInjector faultInjector
    ) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.ipfsRoot = ipfsRoot.toAbsolutePath().normalize();
        this.kubo = kubo;
        this.limits = limits;
        this.faultInjector = faultInjector == null ? FaultInjector.NONE : faultInjector;
    }

    public Path journalFile() {
        return dataDir.resolve("tx.journal");
    }

    static Map<String, Object> parseJournal(String raw) throws IOException {
        JsonCodec.VersionedObject parsed;
        try {
            parsed = JsonCodec.parseObjectWithExactIntField(raw, "schemaVersion");
        } catch (IOException e) {
            throw new IOException("Corrupt tx.journal: " + e.getMessage(), e);
        }
        Long version = parsed.exactIntValue();
        if (!parsed.fieldPresent() || (version != 2L && version != 3L))
            throw new IOException("Corrupt tx.journal: unsupported schemaVersion: " + version);
        String stage = JsonCodec.asString(parsed.object(), "stage");
        try {
            Stage.valueOf(Objects.toString(stage, ""));
        } catch (IllegalArgumentException e) {
            throw new IOException("Corrupt tx.journal stage: " + stage, e);
        }
        return parsed.object();
    }

    /**
     * Recovers any incomplete transaction using strictly validated relative paths under ipfsRoot.
     * Refuses invalid journals without performing filesystem deletions.
     * Retains tx.journal if any restore/delete fails.
     */
    public boolean recoverIfNeeded() throws IOException {
        Path jf = journalFile();
        if (!Files.isRegularFile(jf, LinkOption.NOFOLLOW_LINKS)) return false;

        var j = parseJournal(Files.readString(jf, StandardCharsets.UTF_8));
        if (j.containsKey("ipfsRoot") && !ipfsRoot.toString().equals(j.get("ipfsRoot")))
            throw new IOException("Restore previous ipfs_root before journal recovery");
        String stageStr = JsonCodec.asString(j, "stage");
        String rawPkgName = JsonCodec.asString(j, "packageName");
        String pkgId = JsonCodec.asString(j, "packageId");
        if (pkgId != null) PackageIndexStore.invalidateStatCache(dataDir, pkgId);
        if (rawPkgName == null) throw new IOException("Invalid tx.journal missing packageName");
        Stage stage = Stage.valueOf(stageStr);

        // Reconstruct and validate roots strictly from trusted ipfsRoot + validated packageName
        String safePkgName = PathSafety.validatePackageName(rawPkgName);
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, safePkgName);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
        Path rollbackDir = stagingDir.resolve("rollback");

        if (stage == Stage.COMMITTED) {
            deleteTree(stagingDir);
            // Snapshot only: the journal overlay must not be persisted into state.json.
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            cleanupObsoleteBlobs(state, readStringList(j, "obsoleteBlobs"));
            var rec = state.packages.get(pkgId);
            if (rec != null) {
                rec.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
                state.save(dataDir);
            }
            ChickPkgConfig.deleteWithBackoff(jf);
            DebugLog.log("wal.recover", "pkg=" + pkgId + " stage=COMMITTED action=cleanup_completed");
            return true;
        }
        if (stage == Stage.ROLLED_BACK) {
            deleteTree(stagingDir);
            ChickPkgConfig.deleteWithBackoff(jf);
            DebugLog.log("wal.recover", "pkg=" + pkgId + " stage=ROLLED_BACK action=rollback_cleanup_completed");
            return true;
        }

        // Validate ALL rollback sources and createdTargets BEFORE mutating any installed files.
        Map<Path, Path> restores = new LinkedHashMap<>();
        List<Object> backupRels = JsonCodec.asList(j, "backups");
        if (backupRels != null) {
            for (Object item : backupRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid backups entry in tx.journal");
                Path target = PathSafety.resolveContained(packageDir, rel);
                Path backup = PathSafety.resolveContained(rollbackDir, rel);
                if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Missing or invalid rollback backup: " + backup);
                }
                restores.put(target, backup);
            }
        }
        List<Path> createdTargets = new ArrayList<>();
        List<Object> createdRels = JsonCodec.asList(j, "createdTargets");
        if (createdRels != null) {
            for (Object item : createdRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid createdTargets entry in tx.journal");
                createdTargets.add(PathSafety.resolveContained(packageDir, rel));
            }
        }
        for (Path target : createdTargets) {
            ChickPkgConfig.deleteWithBackoff(target);
        }
        int skippedIdentical = 0;
        for (var restore : restores.entrySet()) {
            Path target = restore.getKey();
            Path backup = restore.getValue();
            // An untouched target may be held open by the game; rewriting identical bytes would abort recovery.
            if (sameContent(target, backup)) {
                skippedIdentical++;
                continue;
            }
            Files.createDirectories(target.getParent());
            // Retain the source in case a later restore fails and recovery is retried.
            ChickPkgConfig.copyWithBackoff(backup, target);
        }

        // Restore previous state.json entry (including subpackages) and sharedAssets if mutated
        ChickPkgConfig.State restoredState = null;
        if (pkgId != null && !pkgId.isBlank() && (j.containsKey("prevRecord") || j.containsKey("prevSharedAssets"))) {
            // Snapshot only: the journal overlay must not be persisted into state.json.
            ChickPkgConfig.State st = ChickPkgConfig.State.loadSnapshot(dataDir);
            if (j.containsKey("prevRecord")) {
                Map<String, Object> prevRecMap = JsonCodec.asObject(j, "prevRecord");
                if (prevRecMap == null) {
                    st.packages.remove(pkgId);
                } else {
                    var restored = ChickPkgConfig.State.PackageRecord.fromMap(pkgId, prevRecMap);
                    // Pin ownership can change independently of the local file transaction.
                    var current = st.packages.get(pkgId);
                    restored.pinnedCid = current == null ? "" : current.pinnedCid;
                    restored.directPins = current == null ? new ArrayList<>() : current.directPins;
                    st.packages.put(pkgId, restored);
                }
            }
            if (j.containsKey("prevSharedAssets")) {
                st.restoreSharedAssets(JsonCodec.asObject(j, "prevSharedAssets"));
            }
            st.save(dataDir);
            restoredState = st;
        }
        List<String> createdBlobs = readStringList(j, "createdBlobs");
        if (!createdBlobs.isEmpty()) {
            ChickPkgConfig.State st = restoredState != null ? restoredState : ChickPkgConfig.State.loadSnapshot(dataDir);
            cleanupObsoleteBlobs(st, createdBlobs);
        }

        // Persist ROLLED_BACK BEFORE removing rollback backups so a crash during cleanup remains idempotent.
        writeJournal(Stage.ROLLED_BACK, Objects.toString(pkgId, ""), safePkgName,
                Objects.toString(JsonCodec.asString(j, "targetCid"), ""), List.of(), List.of(), null,
                null, List.of(), List.of());
        deleteTree(stagingDir);
        ChickPkgConfig.deleteWithBackoff(jf);
        DebugLog.log("wal.recover", "pkg=" + pkgId + " stage=" + stage
                + " backups=" + restores.size()
                + " skippedIdentical=" + skippedIdentical
                + " createdRemoved=" + createdTargets.size()
                + " action=rolled_back");
        return true;
    }

    public ApplyResult apply(
            ChickPkgConfig.State state,
            ChickPkgConfig.State.PackageRecord record,
            String targetCid,
            ChickPkgManifest manifest,
            ThreeWayDiff.DiffPlan plan,
            boolean shouldPin,
            boolean includeBga,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        return apply(state, record, targetCid, manifest, plan,
                shouldPin ? ChickPkgConfig.Seeding.full_pack : ChickPkgConfig.Seeding.none, includeBga, cancel, progress);
    }

    public ApplyResult apply(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest manifest, ThreeWayDiff.DiffPlan plan,
            ChickPkgConfig.Seeding seeding, boolean includeBga, KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress) throws IOException {
        return apply(state, record, targetCid, manifest, plan, seeding, includeBga, cancel, progress, StagingVerifier.NONE);
    }

    public ApplyResult apply(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest manifest, ThreeWayDiff.DiffPlan plan,
            ChickPkgConfig.Seeding seeding, boolean includeBga, KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress, StagingVerifier verifier) throws IOException {
        return apply(state, record, targetCid, manifest, null, plan, seeding, includeBga, cancel, progress, verifier, null, false);
    }

    public ApplyResult apply(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, PackageService.ResolvedPackage resolved, ThreeWayDiff.DiffPlan plan,
            ChickPkgConfig.Seeding seeding, boolean includeBga, KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress, StagingVerifier verifier) throws IOException {
        return apply(state, record, targetCid, resolved.manifest(), resolved, plan, seeding, includeBga, cancel, progress,
                verifier, null, false);
    }

    ApplyResult apply(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, PackageService.ResolvedPackage resolved, ThreeWayDiff.DiffPlan plan,
            ChickPkgConfig.Seeding seeding, boolean includeBga, KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress, StagingVerifier verifier, String prefetchedToml) throws IOException {
        return apply(state, record, targetCid, resolved.manifest(), resolved, plan, seeding, includeBga, cancel, progress,
                verifier, prefetchedToml, false);
    }

    ApplyResult apply(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest manifest, ThreeWayDiff.DiffPlan plan,
            ChickPkgConfig.Seeding seeding, boolean includeBga, KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress, StagingVerifier verifier, String prefetchedToml) throws IOException {
        return apply(state, record, targetCid, manifest, null, plan, seeding, includeBga, cancel, progress, verifier,
                prefetchedToml, false);
    }

    /**
     * PARTIAL_APPLY: installs a subset of a generation. Out-of-scope files, chart index entries,
     * pins and the recorded policy stay as they are. Only managed files in this subset can gain pins.
     */
    ApplyResult applyPartial(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest subset, ThreeWayDiff.DiffPlan plan, boolean includeBga,
            KuboClient.CancellationToken cancel, KuboClient.ProgressCallback progress, StagingVerifier verifier)
            throws IOException {
        return applyPartial(state, record, targetCid, subset, plan, ChickPkgConfig.Seeding.none, includeBga,
                cancel, progress, verifier);
    }

    ApplyResult applyPartial(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest subset, ThreeWayDiff.DiffPlan plan, ChickPkgConfig.Seeding seeding,
            boolean includeBga, KuboClient.CancellationToken cancel, KuboClient.ProgressCallback progress,
            StagingVerifier verifier) throws IOException {
        var existingRec = state.packages.get(record.id);
        if (existingRec != null && !existingRec.installRoot.isBlank()
                && !ipfsRoot.equals(Path.of(existingRec.installRoot).toAbsolutePath().normalize()))
            throw new IOException("Refusing partial install across different installRoot: "
                    + existingRec.installRoot + " -> " + ipfsRoot);
        return apply(state, record, targetCid, subset, null, plan, seeding, includeBga, cancel,
                progress, verifier, null, true);
    }

    private ApplyResult apply(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest manifest, PackageService.ResolvedPackage resolved,
            ThreeWayDiff.DiffPlan plan, ChickPkgConfig.Seeding seeding, boolean includeBga,
            KuboClient.CancellationToken cancel, KuboClient.ProgressCallback progress,
            StagingVerifier verifier, String prefetchedToml, boolean partial) throws IOException {
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        recoverIfNeeded();
        checkCancelled(cancel);
        PackageIndexStore.invalidateStatCache(dataDir, record.id);

        String safePkgName = PathSafety.validatePackageName(record.name);
        PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
        Files.createDirectories(ipfsRoot);
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, safePkgName);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
        Path payloadDir = stagingDir.resolve("payload");
        Path rollbackDir = stagingDir.resolve("rollback");

        if (plan.estimatedDownloadBytes() > limits.maxPackageDownloadBytes()) {
            throw new IOException("Planned download exceeds limit (" + limits.maxPackageDownloadBytes()
                    + " bytes): " + plan.estimatedDownloadBytes());
        }


        // Snapshot previous PackageRecord and sharedAssets for exact state rollback on crash
        ChickPkgConfig.State.PackageRecord existingInState = state.packages.get(record.id);
        Map<String, Object> prevRecordSnapshot = existingInState == null ? null : existingInState.toMap();
        Map<String, Object> prevSharedAssetsSnapshot = state.snapshotSharedAssets();
        Map<String, ChickPkgConfig.State.ManagedFile> prevAllFiles = record.collectAllManagedFiles();
        Map<String, String> sourceCidPaths = resolved == null ? Map.of() : resolved.sourceCidPaths();

        List<String> backupRels = new ArrayList<>();
        List<String> plannedCreatedRels = new ArrayList<>();
        List<String> createdBlobs = new ArrayList<>();
        List<Path> addedCharts = new ArrayList<>();
        List<String> warnings = new ArrayList<>(plan.warnings());
        Map<String, KuboClient.CatResult> downloadedResults = new LinkedHashMap<>();
        int downloaded = 0;
        int deleted = 0;
        int origBackups = 0;

        // Stage 1: STAGING (fetch into isolated payloadDir; verify size/hash/limits + force)
        writeJournal(Stage.STAGING, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels,
                prevRecordSnapshot, prevSharedAssetsSnapshot, createdBlobs, List.of());
        deleteTree(stagingDir);
        Files.createDirectories(payloadDir);
        Files.createDirectories(rollbackDir);
        long cumulative = 0;
        int totalDownloads = plan.downloads().size();
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
            String cidPath = sourceCidPaths.getOrDefault(f.path(), targetCid + "/" + f.path());
            long remaining = limits.maxPackageDownloadBytes() - cumulative;
            long singleCap = Math.min(limits.maxSingleFileBytes(), remaining);
            KuboClient.CatResult res;
            if (prefetchedToml != null && ChickPkgToml.FILE_NAME.equals(f.path())) {
                Long expectedSize = f.fileSize() >= 0 ? f.fileSize() : null;
                long size = prefetchedToml.getBytes(StandardCharsets.UTF_8).length;
                String hash = ThreeWayDiff.sha256OfText(prefetchedToml);
                if (size > singleCap || expectedSize == null || size != expectedSize || !hash.equals(f.sha256()))
                    throw new IOException("Prefetched TOML does not match index");
                ChickPkgConfig.writeAtomicDurable(stagedPath, prefetchedToml);
                res = new KuboClient.CatResult(size, hash);
            } else if (SharedAssetStore.isValidSha256(f.sha256()) && SharedAssetStore.hasValidBlob(ipfsRoot, f.sha256())) {
                SharedAssetStore.linkOrCopyFromBlob(ipfsRoot, f.sha256(), stagedPath);
                long sz = Files.size(stagedPath);
                if (sz > singleCap) {
                    throw new IOException("Asset exceeds download/file size limit: " + f.path());
                }
                res = new KuboClient.CatResult(sz, f.sha256().toLowerCase(Locale.ROOT));
            } else {
                Long expectedSize = f.fileSize() >= 0 ? f.fileSize() : null;
                if (expectedSize == null && (f.sha256() == null || f.sha256().isBlank())) {
                    long statSize = kubo.statFileSize(cidPath);
                    if (statSize >= 0) expectedSize = statSize;
                }
                final long baseBytes = cumulative;
                KuboClient.ProgressCallback fileProgress = progress == null ? null : bytes -> progress.onBytes(baseBytes + bytes);
                res = kubo.catToFile(
                        cidPath,
                        stagedPath,
                        singleCap,
                        expectedSize,
                        f.sha256(),
                        cancel,
                        fileProgress
                );
            }
            downloadedResults.put(f.path(), res);
            cumulative += res.bytes();
            downloaded++;
            if (progress != null) progress.onFile(downloaded, totalDownloads, cumulative);
        }

        if (verifier != null) {
            boolean customVerifier = verifier != StagingVerifier.NONE;
            try {
                verifier.verify(payloadDir);
                if (customVerifier) {
                    DebugLog.log("staging.verify", "pkg=" + record.id + " outcome=pass");
                }
            } catch (IOException | RuntimeException e) {
                deleteTree(stagingDir);
                ChickPkgConfig.deleteWithBackoff(journalFile());
                if (customVerifier) {
                    DebugLog.log("staging.verify", "pkg=" + record.id + " outcome=fail cleaned=true err="
                            + e.getClass().getSimpleName());
                }
                throw e;
            }
        }

        // Materialize staged files into the content-addressed shared asset store (hard-linked to payloadDir)
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            KuboClient.CatResult res = downloadedResults.get(f.path());
            String sha = res != null && SharedAssetStore.isValidSha256(res.sha256())
                    ? res.sha256().toLowerCase(Locale.ROOT)
                    : (SharedAssetStore.isValidSha256(f.sha256()) ? f.sha256().toLowerCase(Locale.ROOT) : "");
            if (!sha.isEmpty()) {
                Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
                if (SharedAssetStore.materializeBlobAndLink(ipfsRoot, sha, stagedPath)) {
                    createdBlobs.add(sha);
                }
            }
        }

        Files.createDirectories(packageDir);

        // Pre-compute plannedCreatedRels and reserve all planned download paths against .orig collisions
        Set<String> reservedPaths = new HashSet<>();
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            reservedPaths.add(act.path().toLowerCase(Locale.ROOT));
            Path targetPath = PathSafety.resolveContained(packageDir, act.path());
            if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                plannedCreatedRels.add(act.path());
            }
        }

        // Stage 2: BACKUP_OLD (copy existing overwritten/deleted targets to rollbackDir + .orig copies)
        checkCancelled(cancel);
        faultInjector.beforeStageTransition(Stage.BACKUP_OLD);
        for (ThreeWayDiff.PlannedAction act : plan.actions()) {
            checkCancelled(cancel);
            if (act.kind() == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE
                    || act.kind() == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE
                    || act.kind() == ThreeWayDiff.ActionKind.DELETE_MANAGED) {
                Path target = PathSafety.resolveContained(packageDir, act.path());
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (act.kind() == ThreeWayDiff.ActionKind.DELETE_MANAGED
                            || act.kind() == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE) {
                        var previous = prevAllFiles.get(act.path());
                        if (previous == null) {
                            previous = prevAllFiles.entrySet().stream()
                                    .filter(e -> e.getKey().equalsIgnoreCase(act.path()))
                                    .map(Map.Entry::getValue).findFirst().orElse(null);
                        }
                        if (previous == null || !ThreeWayDiff.sha256OfFile(target).equalsIgnoreCase(previous.sha256()))
                            throw new IOException("Local file changed during staging: " + act.path());
                    }
                    Path rb = PathSafety.resolveContained(rollbackDir, act.path());
                    Files.createDirectories(rb.getParent());
                    ChickPkgConfig.copyWithBackoff(target, rb);
                    backupRels.add(act.path());

                    if (act.kind() == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE) {
                        Path orig = nextOrigPath(packageDir, target, reservedPaths);
                        ChickPkgConfig.copyWithBackoff(target, orig);
                        origBackups++;
                    }
                }
            }
        }
        writeJournal(Stage.BACKUP_OLD, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels,
                prevRecordSnapshot, prevSharedAssetsSnapshot, createdBlobs, List.of());

        // Stage 3: MOVED_NEW (move from payloadDir -> packageDir; delete obsolete managed files)
        checkCancelled(cancel);
        faultInjector.beforeStageTransition(Stage.MOVED_NEW);
        writeJournal(Stage.MOVED_NEW, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels,
                prevRecordSnapshot, prevSharedAssetsSnapshot, createdBlobs, List.of());

        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
            Path targetPath = PathSafety.resolveContained(packageDir, f.path());
            Files.createDirectories(targetPath.getParent());
            ChickPkgConfig.moveWithBackoff(stagedPath, targetPath);
            if (PathSafety.isChartPath(f.path())) {
                addedCharts.add(targetPath.toAbsolutePath().normalize());
            }
        }

        for (ThreeWayDiff.PlannedAction act : plan.deletions()) {
            checkCancelled(cancel);
            Path targetPath = PathSafety.resolveContained(packageDir, act.path());
            if (ChickPkgConfig.deleteWithBackoff(targetPath)) {
                deleted++;
            }
        }

        // Record why a file is absent independently of the current policy.
        checkCancelled(cancel);
        Set<String> userDeleted = new HashSet<>();
        Set<String> preserved = new HashSet<>();
        for (var action : plan.actions()) {
            if (action.kind() == ThreeWayDiff.ActionKind.SKIP_DELETED_BGA) userDeleted.add(action.path());
            if (action.kind() == ThreeWayDiff.ActionKind.SKIP_PRESERVED_CONFLICT
                    || action.kind() == ThreeWayDiff.ActionKind.KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT)
                preserved.add(action.path());
        }
        Set<String> excludedBga = plan.excludedBgaPaths();
        boolean sameCid = targetCid.equals(record.lastCid);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.RECOVERY_PENDING;
        if (partial) {
            if (record.lastCid == null || record.lastCid.isBlank()) record.lastCid = targetCid;
            boolean diverged = existingInState != null && existingInState.lastCid != null && !existingInState.lastCid.isBlank()
                    && !existingInState.lastCid.equals(targetCid);
            if (diverged || (!"FULL".equals(record.installedScope) && !"NON_BGA".equals(record.installedScope)))
                record.installedScope = "PARTIAL";
        } else {
            record.lastCid = targetCid;
            record.includeBga = includeBga;
            record.tracksExclusions = true;
            record.files.clear();
        }
        record.lastSyncEpochMs = System.currentTimeMillis();
        Set<String> obsoleteBlobs;
        if (!partial) {
            record.subpackages.clear();
            if (resolved != null && !resolved.subpackages().isEmpty()) {
                record.subpackages.putAll(resolved.subpackages());
            }
            obsoleteBlobs = state.removeAssetOwnersForPackage(record.id);
        } else {
            obsoleteBlobs = new LinkedHashSet<>();
        }

        Map<String, PackageService.SubpackageFileSlot> childSlots = resolved == null ? Map.of() : resolved.childFileSlots();
        Map<String, String> fileOwnerKeys = resolved == null ? Map.of() : resolved.fileOwnerKeys();
        Map<String, ChickPkgConfig.State.ManagedFile> allFinalFiles = new LinkedHashMap<>();
        for (ChickPkgManifest.FileEntry f : manifest.files.values()) {
            var status = excludedBga.contains(f.path()) ? ChickPkgConfig.FileState.EXCLUDED_BY_POLICY
                    : userDeleted.contains(f.path()) ? ChickPkgConfig.FileState.USER_DELETED
                    : preserved.contains(f.path()) ? ChickPkgConfig.FileState.MODIFIED_BY_USER
                    : ChickPkgConfig.FileState.MANAGED;
            String finalSha = f.sha256();
            long finalSize = f.fileSize();
            KuboClient.CatResult catRes = downloadedResults.get(f.path());
            if (catRes != null) {
                finalSha = catRes.sha256();
                finalSize = catRes.bytes();
            } else if (finalSha == null || finalSha.isBlank()) {
                ChickPkgConfig.State.ManagedFile oldMf = prevAllFiles.get(f.path());
                if (sameCid && oldMf != null && !oldMf.sha256().isBlank()) {
                    finalSha = oldMf.sha256();
                    finalSize = oldMf.fileSize();
                }
            }
            var managed = new ChickPkgConfig.State.ManagedFile(
                    finalSha == null ? "" : finalSha, finalSize, f.category(), f.preserve(), status);
            allFinalFiles.put(f.path(), managed);
            PackageService.SubpackageFileSlot slot = childSlots.get(f.path());
            if (slot != null) {
                slot.ownerRecord().files.put(slot.childRelPath(), managed);
            } else {
                record.files.put(f.path(), managed);
            }
            if (status == ChickPkgConfig.FileState.MANAGED && SharedAssetStore.isValidSha256(finalSha)) {
                String normSha = finalSha.toLowerCase(Locale.ROOT);
                String ownerKey = fileOwnerKeys.getOrDefault(f.path(),
                        SharedAssetStore.parentFileOwnerKey(record.id, f.path()));
                state.addAssetOwner(normSha, finalSize, ownerKey);
                obsoleteBlobs.remove(normSha);
            }
        }

        if (!partial) record.chartHashIndex.clear();
        for (ChickPkgManifest.ChartEntry c : manifest.charts) {
            if (c.sha256() != null) record.chartHashIndex.put("sha256:" + c.sha256(), c.path());
            if (c.md5() != null) record.chartHashIndex.put("md5:" + c.md5(), c.path());
        }
        // For legacy packages without manifest charts[], index downloaded chart hashes directly
        if (manifest.charts.isEmpty() && !partial) {
            for (var e : allFinalFiles.entrySet()) {
                if (PathSafety.isChartPath(e.getKey()) && !e.getValue().sha256().isBlank()) {
                    record.chartHashIndex.put("sha256:" + e.getValue().sha256(), e.getKey());
                    Path chartPath = PathSafety.resolveContained(packageDir, e.getKey());
                    if (Files.isRegularFile(chartPath, LinkOption.NOFOLLOW_LINKS)) {
                        String md5 = PackageService.md5OfFile(chartPath);
                        if (md5 != null) record.chartHashIndex.put("md5:" + md5, e.getKey());
                    }
                }
            }
        }

        Set<String> desired = new LinkedHashSet<>();
        if (seeding == ChickPkgConfig.Seeding.installed_only) {
            if (!partial) desired.add(targetCid);
            for (var entry : allFinalFiles.entrySet()) {
                if (entry.getValue().state() == ChickPkgConfig.FileState.MANAGED && !preserved.contains(entry.getKey()))
                    desired.add(sourceCidPaths.getOrDefault(entry.getKey(), targetCid + "/" + entry.getKey()));
            }
        }
        // Pins are reconciled while the journal is still MOVED_NEW and before state.json is written, so a
        // failure here leaves state.json untouched and the next recovery rolls the files back.
        try {
            if (partial) {
                if (seeding == ChickPkgConfig.Seeding.full_pack) {
                    String warning = "Partial install skipped full_pack seeding and MFS";
                    warnings.add(warning);
                    DebugLog.log("sync.partial", warning);
                } else if (!desired.isEmpty()) {
                    PinOwnership.addPartialPins(kubo, state, record, desired, cancel, warnings);
                }
            } else {
                if (seeding == ChickPkgConfig.Seeding.full_pack && !includeBga)
                    warnings.add("full_pack pins all content including excluded BGA.");
                PinOwnership.reconcilePins(kubo, state, record, seeding == ChickPkgConfig.Seeding.none ? "" : targetCid,
                        desired, cancel, warnings);
            }
        } catch (IOException | RuntimeException e) {
            DebugLog.log("sync.apply", "pkg=" + record.id + " stage=MOVED_NEW pins=failed journal=retained err="
                    + e.getClass().getSimpleName());
            throw e;
        }
        record.installRoot = ipfsRoot.toString();
        state.packages.put(record.id, record);
        state.save(dataDir);

        // Stage 4: COMMITTED
        List<String> obsoleteList = new ArrayList<>(obsoleteBlobs);
        faultInjector.beforeStageTransition(Stage.COMMITTED);
        writeJournal(Stage.COMMITTED, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels,
                prevRecordSnapshot, prevSharedAssetsSnapshot, createdBlobs, obsoleteList);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING;
        state.save(dataDir);
        deleteTree(stagingDir);
        cleanupObsoleteBlobs(state, obsoleteList);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
        state.save(dataDir);
        ChickPkgConfig.deleteWithBackoff(journalFile());
        int pinCount = !partial && seeding == ChickPkgConfig.Seeding.full_pack ? 1 : desired.size();
        DebugLog.logElapsed("sync.apply", t0, "pkg=" + record.id + " files=" + downloaded
                + " bytes=" + cumulative + " pins=" + pinCount + " deleted=" + deleted);

        return new ApplyResult(List.copyOf(addedCharts), downloaded, deleted, origBackups, List.copyOf(warnings));
    }

    private void cleanupObsoleteBlobs(ChickPkgConfig.State state, List<String> candidates) throws IOException {
        for (String sha : candidates) {
            SharedAssetStore.deleteBlobIfUnreferenced(ipfsRoot, state, sha);
        }
    }

    private static List<String> readStringList(Map<String, Object> map, String key) {
        List<String> out = new ArrayList<>();
        List<Object> raw = JsonCodec.asList(map, key);
        if (raw != null) {
            for (Object item : raw) {
                if (item instanceof String s && !s.isBlank()) out.add(s);
            }
        }
        return out;
    }

    private void writeJournal(
            Stage stage,
            String pkgId,
            String pkgName,
            String targetCid,
            List<String> backupRels,
            List<String> createdRels,
            Map<String, Object> prevRecordSnapshot,
            Map<String, Object> prevSharedAssetsSnapshot,
            List<String> createdBlobs,
            List<String> obsoleteBlobs
    ) throws IOException {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("schemaVersion", 3);
        j.put("stage", stage.name());
        // Persist the remaining obligation before any retry can fail, even on a locked journal.
        j.put("pending", stage == Stage.COMMITTED ? "CLEANUP_PENDING" : "RECOVERY_PENDING");
        j.put("ipfsRoot", ipfsRoot.toString());
        j.put("packageId", pkgId);
        j.put("packageName", pkgName);
        j.put("targetCid", targetCid);
        j.put("backups", backupRels);
        j.put("createdTargets", createdRels);
        j.put("prevRecord", prevRecordSnapshot);
        if (prevSharedAssetsSnapshot != null) j.put("prevSharedAssets", prevSharedAssetsSnapshot);
        if (createdBlobs != null && !createdBlobs.isEmpty()) j.put("createdBlobs", createdBlobs);
        if (obsoleteBlobs != null && !obsoleteBlobs.isEmpty()) j.put("obsoleteBlobs", obsoleteBlobs);
        ChickPkgConfig.writeAtomicDurable(journalFile(), JsonCodec.stringifyPretty(j));
    }

    private static boolean sameContent(Path target, Path backup) {
        try {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return false;
            if (Files.size(target) != Files.size(backup)) return false;
            return ThreeWayDiff.sha256OfFile(target).equalsIgnoreCase(ThreeWayDiff.sha256OfFile(backup));
        } catch (IOException e) {
            // Unreadable target: fall back to restoring from the backup.
            return false;
        }
    }

    private static void checkCancelled(KuboClient.CancellationToken cancel) throws KuboClient.CancelledException {
        if (cancel != null) cancel.throwIfCancelled();
    }

    public static Path nextOrigPath(Path target) throws IOException {
        return nextOrigPath(null, target, Set.of());
    }

    public static Path nextOrigPath(Path packageDir, Path target, Set<String> reservedRelLower) throws IOException {
        Path normPkg = packageDir == null ? null : packageDir.toAbsolutePath().normalize();
        Path direct = target.resolveSibling(target.getFileName() + ".orig");
        if (isFreeOrigSlot(normPkg, direct, reservedRelLower)) {
            reserveSlot(normPkg, direct, reservedRelLower);
            return direct;
        }
        for (int i = 1; i <= 999; i++) {
            Path candidate = target.resolveSibling(target.getFileName() + ".orig." + i);
            if (isFreeOrigSlot(normPkg, candidate, reservedRelLower)) {
                reserveSlot(normPkg, candidate, reservedRelLower);
                return candidate;
            }
        }
        throw new IOException("No available backup path for " + target);
    }

    private static boolean isFreeOrigSlot(Path normPkg, Path candidate, Set<String> reservedRelLower) {
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return false;
        if (normPkg != null && reservedRelLower != null && !reservedRelLower.isEmpty()) {
            Path normCand = candidate.toAbsolutePath().normalize();
            if (normCand.startsWith(normPkg)) {
                String rel = normPkg.relativize(normCand).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
                if (reservedRelLower.contains(rel)) return false;
            }
        }
        return true;
    }

    private static void reserveSlot(Path normPkg, Path chosen, Set<String> reservedRelLower) {
        if (normPkg == null || reservedRelLower == null) return;
        Path normChosen = chosen.toAbsolutePath().normalize();
        if (normChosen.startsWith(normPkg)) {
            String rel = normPkg.relativize(normChosen).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            try { reservedRelLower.add(rel); } catch (UnsupportedOperationException ignored) {}
        }
    }

    /** Recursively deletes a directory tree without following symlinks or nested Windows NTFS junctions. */
    public static void deleteTree(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        Files.walkFileTree(dir, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) throws IOException {
                PathSafety.rejectSymlinkOrReparsePoint(d);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                ChickPkgConfig.deleteWithBackoff(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                if (exc != null) throw exc;
                ChickPkgConfig.deleteWithBackoff(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
