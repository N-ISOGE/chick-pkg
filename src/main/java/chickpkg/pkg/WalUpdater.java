package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.MiniJson;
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

    /**
     * Recovers any incomplete transaction using strictly validated relative paths under ipfsRoot.
     * Refuses invalid journals without performing filesystem deletions.
     * Retains tx.journal if any restore/delete fails.
     */
    public boolean recoverIfNeeded() throws IOException {
        Path jf = journalFile();
        if (!Files.isRegularFile(jf, LinkOption.NOFOLLOW_LINKS)) return false;

        Map<String, Object> j;
        try {
            j = MiniJson.parseObject(Files.readString(jf, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IOException("Corrupt tx.journal refused: " + e.getMessage(), e);
        }

        Long version = MiniJson.asLong(j, "schemaVersion");
        if (version == null || (version != 2L && version != 3L)) {
            throw new IOException("Unsupported tx.journal schemaVersion: " + version);
        }
        if (j.containsKey("ipfsRoot") && !ipfsRoot.toString().equals(j.get("ipfsRoot")))
            throw new IOException("Restore previous ipfs_root before journal recovery");
        String stageStr = MiniJson.asString(j, "stage");
        String rawPkgName = MiniJson.asString(j, "packageName");
        String pkgId = MiniJson.asString(j, "packageId");
        if (stageStr == null || rawPkgName == null) {
            throw new IOException("Invalid tx.journal missing stage or packageName");
        }
        Stage stage;
        try {
            stage = Stage.valueOf(stageStr);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid tx.journal stage: " + stageStr);
        }

        // Reconstruct and validate roots strictly from trusted ipfsRoot + validated packageName
        String safePkgName = PathSafety.validatePackageName(rawPkgName);
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, safePkgName);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
        Path rollbackDir = stagingDir.resolve("rollback");

        if (stage == Stage.COMMITTED) {
            deleteTree(stagingDir);
            var state = ChickPkgConfig.State.load(dataDir);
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
        List<Object> backupRels = MiniJson.asList(j, "backups");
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
        List<Object> createdRels = MiniJson.asList(j, "createdTargets");
        if (createdRels != null) {
            for (Object item : createdRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid createdTargets entry in tx.journal");
                createdTargets.add(PathSafety.resolveContained(packageDir, rel));
            }
        }
        for (Path target : createdTargets) {
            ChickPkgConfig.deleteWithBackoff(target);
        }
        for (var restore : restores.entrySet()) {
            Path target = restore.getKey();
            Files.createDirectories(target.getParent());
            // Retain the source in case a later restore fails and recovery is retried.
            ChickPkgConfig.copyWithBackoff(restore.getValue(), target);
        }

        // Restore previous state.json entry if it had been mutated
        if (pkgId != null && !pkgId.isBlank() && j.containsKey("prevRecord")) {
            ChickPkgConfig.State st = ChickPkgConfig.State.load(dataDir);
            Map<String, Object> prevRecMap = MiniJson.asObject(j, "prevRecord");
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
            st.save(dataDir);
        }

        // Persist ROLLED_BACK BEFORE removing rollback backups so a crash during cleanup remains idempotent.
        writeJournal(Stage.ROLLED_BACK, Objects.toString(pkgId, ""), safePkgName,
                Objects.toString(MiniJson.asString(j, "targetCid"), ""), List.of(), List.of(), null);
        deleteTree(stagingDir);
        ChickPkgConfig.deleteWithBackoff(jf);
        DebugLog.log("wal.recover", "pkg=" + pkgId + " stage=" + stage
                + " backups=" + restores.size()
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
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        recoverIfNeeded();
        checkCancelled(cancel);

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


        // Snapshot previous PackageRecord for exact state rollback on crash
        ChickPkgConfig.State.PackageRecord existingInState = state.packages.get(record.id);
        Map<String, Object> prevRecordSnapshot = existingInState == null ? null : existingInState.toMap();

        List<String> backupRels = new ArrayList<>();
        List<String> plannedCreatedRels = new ArrayList<>();
        List<Path> addedCharts = new ArrayList<>();
        List<String> warnings = new ArrayList<>(plan.warnings());
        Map<String, KuboClient.CatResult> downloadedResults = new LinkedHashMap<>();
        int downloaded = 0;
        int deleted = 0;
        int origBackups = 0;

        // Stage 1: STAGING (fetch into isolated payloadDir; verify size/hash/limits + force)
        writeJournal(Stage.STAGING, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);
        deleteTree(stagingDir);
        Files.createDirectories(payloadDir);
        Files.createDirectories(rollbackDir);
        long cumulative = 0;
        int totalDownloads = plan.downloads().size();
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
            String cidPath = targetCid + "/" + f.path();
            long remaining = limits.maxPackageDownloadBytes() - cumulative;
            long singleCap = Math.min(limits.maxSingleFileBytes(), remaining);
            Long expectedSize = f.fileSize() >= 0 ? f.fileSize() : null;
            if (expectedSize == null && (f.sha256() == null || f.sha256().isBlank())) {
                long statSize = kubo.statFileSize(cidPath);
                if (statSize >= 0) expectedSize = statSize;
            }
            final long baseBytes = cumulative;
            KuboClient.ProgressCallback fileProgress = progress == null ? null : bytes -> progress.onBytes(baseBytes + bytes);
            KuboClient.CatResult res = kubo.catToFile(
                    cidPath,
                    stagedPath,
                    singleCap,
                    expectedSize,
                    f.sha256(),
                    cancel,
                    fileProgress
            );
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
                    if (act.kind() == ThreeWayDiff.ActionKind.DELETE_MANAGED) {
                        var previous = record.files.get(act.path());
                        if (previous == null) {
                            previous = record.files.entrySet().stream()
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
        writeJournal(Stage.BACKUP_OLD, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);

        // Stage 3: MOVED_NEW (move from payloadDir -> packageDir; delete obsolete managed files)
        checkCancelled(cancel);
        faultInjector.beforeStageTransition(Stage.MOVED_NEW);
        writeJournal(Stage.MOVED_NEW, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);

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
        Map<String, ChickPkgConfig.State.ManagedFile> prevFilesCopy = new LinkedHashMap<>(record.files);
        boolean sameCid = targetCid.equals(record.lastCid);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.RECOVERY_PENDING;
        record.lastCid = targetCid;
        record.includeBga = includeBga;
        record.tracksExclusions = true;
        record.lastSyncEpochMs = System.currentTimeMillis();
        record.files.clear();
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
                ChickPkgConfig.State.ManagedFile oldMf = prevFilesCopy.get(f.path());
                if (sameCid && oldMf != null && !oldMf.sha256().isBlank()) {
                    finalSha = oldMf.sha256();
                    finalSize = oldMf.fileSize();
                }
            }
            record.files.put(f.path(), new ChickPkgConfig.State.ManagedFile(
                    finalSha == null ? "" : finalSha, finalSize, f.category(), f.preserve(), status));
        }

        record.chartHashIndex.clear();
        for (ChickPkgManifest.ChartEntry c : manifest.charts) {
            if (c.sha256() != null) record.chartHashIndex.put("sha256:" + c.sha256(), c.path());
            if (c.md5() != null) record.chartHashIndex.put("md5:" + c.md5(), c.path());
        }
        // For legacy packages without manifest charts[], index downloaded chart hashes directly
        if (manifest.charts.isEmpty()) {
            for (var e : record.files.entrySet()) {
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
            desired.add(targetCid);
            for (var entry : record.files.entrySet()) {
                if (entry.getValue().state() == ChickPkgConfig.FileState.MANAGED && !preserved.contains(entry.getKey()))
                    desired.add(targetCid + "/" + entry.getKey());
            }
        }
        if (seeding == ChickPkgConfig.Seeding.full_pack && !includeBga)
            warnings.add("full_pack pins all content including excluded BGA.");
        reconcilePins(kubo, state, record, seeding == ChickPkgConfig.Seeding.none ? "" : targetCid, desired, cancel, warnings);
        record.installRoot = ipfsRoot.toString();
        state.packages.put(record.id, record);
        state.save(dataDir);

        // Stage 4: COMMITTED
        faultInjector.beforeStageTransition(Stage.COMMITTED);
        writeJournal(Stage.COMMITTED, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING;
        state.save(dataDir);
        deleteTree(stagingDir);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
        state.save(dataDir);
        ChickPkgConfig.deleteWithBackoff(journalFile());
        int pinCount = seeding == ChickPkgConfig.Seeding.none ? 0
                : (desired.isEmpty() ? 1 : desired.size());
        DebugLog.logElapsed("sync.apply", t0, "pkg=" + record.id + " files=" + downloaded
                + " bytes=" + cumulative + " pins=" + pinCount + " deleted=" + deleted);

        return new ApplyResult(List.copyOf(addedCharts), downloaded, deleted, origBackups, List.copyOf(warnings));
    }

    static boolean safeMfsLink(KuboClient kubo, String targetPath, String expectedPrevCid, String newCid)
            throws IOException {
        var current = kubo.filesStat(targetPath);
        String actual = current.orElse("");
        if (current.isPresent() && !actual.equals(newCid) && !actual.equals(expectedPrevCid)) {
            DebugLog.log("mfs.link", "path=" + targetPath + " expectedCid=" + expectedPrevCid
                    + " targetCid=" + newCid + " actualCid=" + actual + " outcome=drift_blocked");
            return false;
        }
        try {
            kubo.mfsLinkPathChecked(targetPath, newCid, current);
            DebugLog.log("mfs.link", "path=" + targetPath + " expectedCid=" + expectedPrevCid
                    + " targetCid=" + newCid + " actualCid=" + actual + " outcome=linked");
            return true;
        } catch (IOException e) {
            DebugLog.log("mfs.link", "path=" + targetPath + " expectedCid=" + expectedPrevCid
                    + " targetCid=" + newCid + " actualCid=" + actual + " outcome=err err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
            throw e;
        }
    }

    static boolean safeMfsRemove(KuboClient kubo, String mfsPath, String expectedCid) throws IOException {
        var current = kubo.filesStat(mfsPath);
        String actual = current.orElse("");
        if (current.isEmpty()) {
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid= outcome=removed");
            return true;
        }
        if (!actual.equals(expectedCid)) {
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid=" + actual + " outcome=drift_blocked");
            return false;
        }
        try {
            boolean removed = kubo.filesRmIfMatches(mfsPath, expectedCid);
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid=" + actual + " outcome=" + (removed ? "removed" : "drift_blocked"));
            return removed;
        } catch (IOException e) {
            DebugLog.log("mfs.rm", "path=" + mfsPath + " expectedCid=" + expectedCid
                    + " actualCid=" + actual + " outcome=err err="
                    + e.getClass().getSimpleName() + ":" + e.getMessage());
            throw e;
        }
    }

    static ChickPkgConfig.State.PeerPinRecord packagePins(ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.PackageRecord record) {
        var peer = state.peerState(peerId);
        if (peer != null)
            return peer.packages.computeIfAbsent(record.id, id -> new ChickPkgConfig.State.PeerPinRecord());
        var pins = new ChickPkgConfig.State.PeerPinRecord();
        if (state.kuboPeers.isEmpty() && !state.legacyUnattributed.containsKey(record.id)) {
            pins.pinnedCid = Objects.toString(record.pinnedCid, "");
            pins.directPins.addAll(record.directPins);
        }
        return pins;
    }

    static void replacePins(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins,
            String root, Set<String> direct, KuboClient.CancellationToken cancel) throws IOException {
        replacePins(kubo, state, peerId, owner, pins, root, direct, false, cancel);
    }

    static void replacePins(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins,
            String root, Set<String> direct, boolean rootAlreadyPinned,
            KuboClient.CancellationToken cancel) throws IOException {
        String old = pins.pinnedCid;
        Set<String> obsolete = new LinkedHashSet<>(pins.directPins);
        if (!old.isBlank()) obsolete.add(old);
        Map<String, String> prevResolved = new LinkedHashMap<>(pins.resolvedPins);
        Map<String, String> nextResolved = new LinkedHashMap<>();
        boolean downgrade = !direct.isEmpty() && root.equals(old) && pins.directPins.isEmpty();
        boolean sharedRoot = !root.isBlank() && state.isCidPinnedByOther(peerId, owner, root);
        if (downgrade && !sharedRoot) {
            KuboClient.PinKind actualOld = kubo.pinType(old);
            if (actualOld == KuboClient.PinKind.RECURSIVE || actualOld == KuboClient.PinKind.UNKNOWN) {
                kubo.pinRemove(old, true);
            }
        }
        if (!root.isBlank() && !rootAlreadyPinned) {
            List<String> added = kubo.pinAddResolved(root, direct.isEmpty(), cancel);
            if (!added.isEmpty()) nextResolved.put(root, added.get(0));
            else if (KuboClient.isValidCid(root)) nextResolved.put(root, root);
        } else if (!root.isBlank() && KuboClient.isValidCid(root)) {
            nextResolved.put(root, root);
        }
        for (String path : direct) {
            checkCancelled(cancel);
            if (!path.equals(root)) {
                List<String> added = kubo.pinAddResolved(path, true, cancel);
                if (!added.isEmpty()) nextResolved.put(path, added.get(0));
                else if (prevResolved.containsKey(path)) nextResolved.put(path, prevResolved.get(path));
            }
        }
        Set<String> activeResolvedCids = new HashSet<>(nextResolved.values());
        obsolete.remove(root);
        obsolete.removeAll(direct);
        for (String path : obsolete) {
            checkCancelled(cancel);
            String resolved = prevResolved.get(path);
            boolean protectedByNewOrOther = state.isCidPinnedByOther(peerId, owner, path)
                    || (resolved != null && (activeResolvedCids.contains(resolved)
                            || state.isCidPinnedByOther(peerId, owner, resolved)));
            if (!protectedByNewOrOther) {
                KuboClient.PinKind actual = kubo.pinType(path);
                if (actual == KuboClient.PinKind.RECURSIVE) kubo.pinRemove(path, true);
                else if (actual == KuboClient.PinKind.DIRECT) kubo.pinRemove(path, false);
                else if (actual == KuboClient.PinKind.UNKNOWN) {
                    kubo.pinRemove(path, !path.equals(old) || pins.directPins.isEmpty());
                }
            }
        }
        pins.pinnedCid = root;
        pins.directPins = new ArrayList<>(direct);
        pins.resolvedPins = nextResolved;
    }

    static boolean removeLink(KuboClient kubo, ChickPkgConfig.State state, String peerId,
            ChickPkgConfig.State.OwnerKey owner, ChickPkgConfig.State.PeerPinRecord pins) throws IOException {
        if (pins.mfsPath.isBlank()) return true;
        if (!state.isMfsPathUsedByOther(peerId, owner, pins.mfsPath)
                && !safeMfsRemove(kubo, pins.mfsPath, pins.mfsCid)) return false;
        pins.mfsPath = "";
        pins.mfsCid = "";
        return true;
    }

    private static void reconcilePins(KuboClient kubo, ChickPkgConfig.State state,
            ChickPkgConfig.State.PackageRecord record, String root, Set<String> direct,
            KuboClient.CancellationToken cancel, List<String> warnings) throws IOException {
        String peerId = kubo.tryPeerId().orElse("");
        var owner = new ChickPkgConfig.State.OwnerKey(
                "ON_DEMAND".equals(record.origin)
                        ? ChickPkgConfig.State.OwnerKind.ON_DEMAND
                        : ChickPkgConfig.State.OwnerKind.SUBSCRIPTION,
                record.id);
        var pins = packagePins(state, peerId, record);
        replacePins(kubo, state, peerId, owner, pins, root, direct, cancel);
        record.pinnedCid = root;
        record.directPins = new ArrayList<>(direct);
        if (!peerId.isBlank() && state.lastActivePeerId.isBlank()) state.lastActivePeerId = peerId;
        try {
            if (!root.isBlank() && direct.isEmpty()) {
                String path = ("ON_DEMAND".equals(record.origin) ? "/chick-pkg/ondemand/" : "/chick-pkg/sub/") + record.id;
                String previous = path.equals(pins.mfsPath) ? pins.mfsCid : "";
                if (!state.isMfsPathUsedByOther(peerId, owner, path)
                        && safeMfsLink(kubo, path, previous, root)) {
                    pins.mfsPath = path;
                    pins.mfsCid = root;
                } else {
                    pins.mfsPath = path;
                    pins.mfsCid = "";
                    warnings.add("DRIFT_MFS: refused to replace " + path);
                }
            } else if (!removeLink(kubo, state, peerId, owner, pins)) {
                warnings.add("DRIFT_MFS: refused to remove " + pins.mfsPath);
            }
        } catch (IOException e) {
            warnings.add("MFS skipped: " + e.getMessage());
        }
    }

    private void writeJournal(
            Stage stage,
            String pkgId,
            String pkgName,
            String targetCid,
            List<String> backupRels,
            List<String> createdRels,
            Map<String, Object> prevRecordSnapshot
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
        ChickPkgConfig.writeAtomicDurable(journalFile(), MiniJson.stringifyPretty(j));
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
