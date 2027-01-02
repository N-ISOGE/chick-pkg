package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.util.AtomicFiles;
import chickpkg.util.DebugLog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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

    @FunctionalInterface
    interface DeleteOp {
        boolean delete(Path target) throws IOException;
    }

    @FunctionalInterface
    interface CopyOp {
        void copy(Path src, Path dst) throws IOException;
    }

    @FunctionalInterface
    interface DeleteTreeOp {
        void deleteTree(Path dir) throws IOException;
    }

    record IoOps(DeleteOp delete, CopyOp copy, DeleteTreeOp deleteTree) {
        static final IoOps DEFAULT = new IoOps(
                ChickPkgConfig::deleteWithBackoff,
                ChickPkgConfig::copyWithBackoff,
                WalUpdater::deleteTree);
    }

    /**
     * {@code warningMessages} carry UI keys from the source; {@code warnings} keeps their English fallback text
     * for CLI/JSON and legacy callers.
     */
    public record ApplyResult(
            List<Path> addedOrUpdatedCharts,
            int downloadedFiles,
            int deletedFiles,
            int origBackups,
            List<String> warnings,
            List<LocalizedMessage> warningMessages
    ) {
        public ApplyResult {
            addedOrUpdatedCharts = List.copyOf(addedOrUpdatedCharts);
            warnings = List.copyOf(warnings);
            warningMessages = List.copyOf(warningMessages);
        }

        public ApplyResult(List<Path> addedOrUpdatedCharts, int downloadedFiles, int deletedFiles, int origBackups,
                List<LocalizedMessage> warningMessages) {
            this(addedOrUpdatedCharts, downloadedFiles, deletedFiles, origBackups,
                    warningMessages.stream().map(LocalizedMessage::fallback).toList(), warningMessages);
        }
    }

    private final Path dataDir;
    private final Path ipfsRoot;
    private final KuboClient kubo;
    private final FaultInjector faultInjector;
    private final IoOps ioOps;

    public WalUpdater(Path dataDir, Path ipfsRoot, KuboClient kubo) {
        this(dataDir, ipfsRoot, kubo, FaultInjector.NONE, IoOps.DEFAULT);
    }

    public WalUpdater(
            Path dataDir,
            Path ipfsRoot,
            KuboClient kubo,
            FaultInjector faultInjector
    ) {
        this(dataDir, ipfsRoot, kubo, faultInjector, IoOps.DEFAULT);
    }

    WalUpdater(
            Path dataDir,
            Path ipfsRoot,
            KuboClient kubo,
            FaultInjector faultInjector,
            IoOps ioOps
    ) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.ipfsRoot = ipfsRoot.toAbsolutePath().normalize();
        this.kubo = kubo;
        this.faultInjector = faultInjector == null ? FaultInjector.NONE : faultInjector;
        this.ioOps = ioOps == null ? IoOps.DEFAULT : ioOps;
    }

    static void requireSpace(Path root, long bytes) throws IOException {
        if (bytes < 0 || bytes > Files.getFileStore(root).getUsableSpace())
            throw new IOException("Insufficient disk space for staging");
    }

    static void verifyChartMd5(ChickPkgManifest.FileEntry file, Path staged) throws IOException {
        if (!file.md5().isEmpty() && !file.md5().equals(PackageService.md5OfFile(staged)))
            throw new IOException("Chart MD5 mismatch: " + file.path());
    }

    public Path journalFile() {
        return dataDir.resolve("tx.journal");
    }

    static void validatePendingJournal(Path dataDir) throws IOException {
        if (!ChickPkgConfig.hasPendingJournal(dataDir)) return;
        try {
            parseJournal(Files.readString(dataDir.resolve("tx.journal"), StandardCharsets.UTF_8));
        } catch (NoSuchFileException ignored) {
            // The journal was removed between the presence check and the read.
        }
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
        Map<String, Object> obj = parsed.object();
        String stage = JsonCodec.asString(obj, "stage");
        try {
            Stage.valueOf(Objects.toString(stage, ""));
        } catch (IllegalArgumentException e) {
            throw new IOException("Corrupt tx.journal stage: " + stage, e);
        }
        try {
            obj.put("packageName", PathSafety.validatePackageName(JsonCodec.asString(obj, "packageName")));
        } catch (IOException e) {
            throw new IOException("Corrupt tx.journal: invalid packageName: " + e.getMessage(), e);
        }
        Object rawKind = obj.get("kind");
        if (!obj.containsKey("kind") || "apply".equals(rawKind)) {
            validateRelativePathList(obj, "backups");
            validateRelativePathList(obj, "createdTargets");
            if (obj.get("prevRecord") != null
                    && !(obj.get("prevRecord") instanceof Map<?, ?>)) {
                throw new IOException("Corrupt tx.journal: prevRecord must be an object");
            }
            return obj;
        }
        if ("append".equals(rawKind)) {
            if (version != 3L) {
                throw new IOException("Corrupt tx.journal: append journal requires schemaVersion 3");
            }
            validateAppendJournal(obj);
            return obj;
        }
        throw new IOException("Corrupt tx.journal: unsupported kind: " + rawKind);
    }

    private static void validateAppendJournal(Map<String, Object> obj) throws IOException {
        Object rawStaging = obj.get("stagingDir");
        if (!(rawStaging instanceof String stagingName)
                || !stagingName.startsWith(".staging-diff-")
                || stagingName.contains("/") || stagingName.contains("\\")) {
            throw new IOException("Corrupt tx.journal: invalid stagingDir: " + rawStaging);
        }
        try {
            PathSafety.validateSegment(stagingName, stagingName);
        } catch (IOException e) {
            throw new IOException("Corrupt tx.journal: invalid stagingDir: " + e.getMessage(), e);
        }
        validateRelativePathList(obj, "createdTargets");
        validateRelativePathList(obj, "createdDirs");
        validateAppendOrigBackups(obj);
        if (obj.get("prevRecord") != null
                && !(obj.get("prevRecord") instanceof Map<?, ?>)) {
            throw new IOException("Corrupt tx.journal: prevRecord must be an object");
        }
    }

    private static void validateRelativePathList(Map<String, Object> obj, String field) throws IOException {
        if (!obj.containsKey(field) || obj.get(field) == null) return;
        Object raw = obj.get(field);
        if (!(raw instanceof List<?> list)) {
            throw new IOException("Corrupt tx.journal: " + field + " must be a list");
        }
        for (Object item : list) {
            if (!(item instanceof String rel)) {
                throw new IOException("Corrupt tx.journal: " + field + " entries must be strings");
            }
            try {
                validateJournalPath(obj, rel);
            } catch (IOException e) {
                throw new IOException("Corrupt tx.journal: invalid " + field + " path: " + e.getMessage(), e);
            }
        }
    }

    private static void validateJournalPath(Map<String, Object> obj, String rel) throws IOException {
        String normalized = PathSafety.normalizeRelativePath(rel);
        if ("append".equals(obj.get("kind")) && !normalized.startsWith(obj.get("packageName") + "/")) {
            throw new IOException("Append path outside package: " + rel);
        }
    }

    private static void validateAppendOrigBackups(Map<String, Object> obj) throws IOException {
        if (!obj.containsKey("origBackups") || obj.get("origBackups") == null) return;
        Object raw = obj.get("origBackups");
        if (!(raw instanceof List<?> list)) {
            throw new IOException("Corrupt tx.journal: origBackups must be a list");
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                throw new IOException("Corrupt tx.journal: origBackups entries must be objects");
            }
            Object targetObj = entry.get("target");
            Object backupObj = entry.get("backup");
            if (!(targetObj instanceof String targetRel) || !(backupObj instanceof String backupRel)) {
                throw new IOException("Corrupt tx.journal: origBackups entries require string target and backup");
            }
            try {
                validateJournalPath(obj, targetRel);
                validateJournalPath(obj, backupRel);
                String prefix = targetRel + ".orig";
                if (!backupRel.equals(prefix) && !(backupRel.startsWith(prefix + ".")
                        && backupRel.substring(prefix.length() + 1).matches("[1-9][0-9]*"))) {
                    throw new IOException("Invalid .orig backup for " + targetRel);
                }
            } catch (IOException e) {
                throw new IOException("Corrupt tx.journal: invalid origBackups path: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Recovers any incomplete transaction using strictly validated relative paths under ipfsRoot.
     * Refuses invalid journals without performing filesystem deletions.
     * Retains tx.journal if any restore/delete fails.
     */
    public boolean recoverIfNeeded() throws IOException {
        // No journal, nothing to recover: do not wait for a transfer that holds the WAL lock.
        if (!ChickPkgConfig.hasPendingJournal(dataDir)) return false;
        if (AtomicFiles.holdsDataLock(dataDir)) {
            if (!AtomicFiles.holdsWalLock(dataDir))
                throw new IllegalStateException("Recovery requires WAL before data lock");
            return recoverLocked();
        }
        try (var wal = AtomicFiles.holdsWalLock(dataDir) ? null : AtomicFiles.acquireWalLock(dataDir);
             var data = AtomicFiles.acquireDataLock(dataDir)) {
            return recoverLocked();
        }
    }

    boolean recoverLocked() throws IOException {
        Path jf = journalFile();
        if (!Files.isRegularFile(jf, LinkOption.NOFOLLOW_LINKS)) return false;

        var j = parseJournal(Files.readString(jf, StandardCharsets.UTF_8));
        if (j.containsKey("ipfsRoot") && !ipfsRoot.toString().equals(j.get("ipfsRoot")))
            throw new IOException("Restore previous ipfs_root before journal recovery");
        String stageStr = JsonCodec.asString(j, "stage");
        Stage stage = Stage.valueOf(stageStr);
        if ("append".equals(j.get("kind"))) {
            return recoverAppendJournal(jf, j, stage);
        }
        String safePkgName = JsonCodec.asString(j, "packageName");
        String pkgId = JsonCodec.asString(j, "packageId");
        if (pkgId != null) PackageIndexStore.invalidateStatCache(dataDir, pkgId);

        // Reconstruct and validate roots strictly from trusted ipfsRoot + validated packageName
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, safePkgName);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
        Path payloadDir = stagingDir.resolve("payload");
        Path rollbackDir = stagingDir.resolve("rollback");

        if (stage == Stage.COMMITTED) {
            ioOps.deleteTree().deleteTree(stagingDir);
            // Snapshot only: the journal overlay must not be persisted into state.json.
            var state = ChickPkgConfig.State.loadSnapshot(dataDir);
            var rec = state.packages.get(pkgId);
            if (rec != null) {
                rec.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
                state.save(dataDir);
            }
            ioOps.delete().delete(jf);
            DebugLog.log("wal.recover", "pkg=" + pkgId + " stage=COMMITTED action=cleanup_completed");
            return true;
        }
        if (stage == Stage.ROLLED_BACK) {
            ioOps.deleteTree().deleteTree(stagingDir);
            ioOps.delete().delete(jf);
            DebugLog.log("wal.recover", "pkg=" + pkgId + " stage=ROLLED_BACK action=rollback_cleanup_completed");
            return true;
        }

        // Validate ALL rollback sources and createdTargets BEFORE mutating any installed files.
        Map<Path, Path> restores = new LinkedHashMap<>();
        Map<String, Path> backupRollbacksByRel = new LinkedHashMap<>();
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
                backupRollbacksByRel.put(PathSafety.normalizeRelativePath(rel), backup);
            }
        }
        Map<String, Path> createdTargets = new LinkedHashMap<>();
        List<Object> createdRels = JsonCodec.asList(j, "createdTargets");
        if (createdRels != null) {
            for (Object item : createdRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid createdTargets entry in tx.journal");
                String normRel = PathSafety.normalizeRelativePath(rel);
                createdTargets.put(normRel, PathSafety.resolveContained(packageDir, normRel));
            }
        }
        int createdRemoved = 0;
        if (stage == Stage.MOVED_NEW) {
            for (var entry : createdTargets.entrySet()) {
                Path stagedPayload = PathSafety.resolveContained(payloadDir, entry.getKey());
                // A target whose staged payload still exists was never moved by this transaction.
                if (Files.exists(stagedPayload, LinkOption.NOFOLLOW_LINKS)) continue;
                if (ioOps.delete().delete(entry.getValue())) createdRemoved++;
            }
        } else if (stage == Stage.BACKUP_OLD) {
            // No payload files were moved yet; only clean up .orig copies created from rollback-backed targets.
            for (var entry : createdTargets.entrySet()) {
                Path stagedPayload = PathSafety.resolveContained(payloadDir, entry.getKey());
                if (Files.exists(stagedPayload, LinkOption.NOFOLLOW_LINKS)) continue;
                Path sourceBackup = matchingOrigSourceBackup(entry.getKey(), backupRollbacksByRel);
                if (sourceBackup != null && isMatchingOrPrefix(entry.getValue(), sourceBackup)) {
                    if (ioOps.delete().delete(entry.getValue())) createdRemoved++;
                }
            }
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
            ioOps.copy().copy(backup, target);
        }

        // Restore previous state.json entry if it had been mutated
        if (pkgId != null && !pkgId.isBlank() && j.containsKey("prevRecord")) {
            // Snapshot only: the journal overlay must not be persisted into state.json.
            Object rawPrev = j.get("prevRecord");
            ChickPkgConfig.State st = ChickPkgConfig.State.loadSnapshot(dataDir);
            if (rawPrev == null) {
                st.packages.remove(pkgId);
            } else {
                Map<String, Object> prevRecMap = JsonCodec.asObject(j, "prevRecord");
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
                Objects.toString(JsonCodec.asString(j, "targetCid"), ""), List.of(), List.of(), null);
        ioOps.deleteTree().deleteTree(stagingDir);
        ioOps.delete().delete(jf);
        DebugLog.log("wal.recover", "pkg=" + pkgId + " stage=" + stage
                + " backups=" + restores.size()
                + " skippedIdentical=" + skippedIdentical
                + " createdRemoved=" + createdRemoved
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
        try (var wal = AtomicFiles.acquireWalLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                cancel == null ? null : cancel::isCancelled)) {
            recoverIfNeeded();
            return applyLocked(null, state, record, targetCid, manifest, plan, seeding, includeBga, cancel,
                    progress, verifier, null, false, null);
        }
    }

    // Trust can depend on other packages with the same delegated address. Recheck the package set,
    // but merge onto fresh peer, publication and reconciliation data written during the transfer.
    static ChickPkgConfig.State recheck(Path dataDir, ChickPkgConfig cfg, ChickPkgConfig.State before)
            throws IOException {
        if (ChickPkgConfig.hasPendingJournal(dataDir)) throw new IOException("Pending transaction during transfer");
        if (cfg != null) {
            var latest = ChickPkgConfig.load(dataDir);
            if (!cfg.subscriptions.equals(latest.subscriptions) || !cfg.ipfsRoot.equals(latest.ipfsRoot)
                    || cfg.includeBga != latest.includeBga || cfg.preserveOrig != latest.preserveOrig
                    || cfg.seeding != latest.seeding || !cfg.kuboEndpoint.equals(latest.kuboEndpoint)
                    || !cfg.authTokenEnv.equals(latest.authTokenEnv)
                    || !Objects.equals(cfg.kuboBearerToken, latest.kuboBearerToken))
                throw new IOException("Configuration changed during transfer");
        }
        var current = ChickPkgConfig.State.loadSnapshot(dataDir);
        if (!before.packages.keySet().equals(current.packages.keySet()))
            throw new IOException("Package set changed during transfer");
        for (var e : before.packages.entrySet()) {
            if (!e.getValue().toMap().equals(current.packages.get(e.getKey()).toMap()))
                throw new IOException("Package changed during transfer");
        }
        return current;
    }

    @FunctionalInterface
    interface AfterInstall {
        void run(ApplyResult result) throws IOException;
    }

    ApplyResult applyLocked(ChickPkgConfig cfg, ChickPkgConfig.State snapshot,
            ChickPkgConfig.State.PackageRecord record, String targetCid, ChickPkgManifest manifest,
            ThreeWayDiff.DiffPlan plan, ChickPkgConfig.Seeding seeding, boolean includeBga,
            KuboClient.CancellationToken cancel, KuboClient.ProgressCallback progress,
            StagingVerifier verifier, String prefetchedToml, boolean partial, AfterInstall after) throws IOException {
        if (!AtomicFiles.holdsWalLock(dataDir) || AtomicFiles.holdsDataLock(dataDir))
            throw new IllegalStateException("Staging requires only the WAL lock");
        long t0 = DebugLog.isEnabled() ? System.nanoTime() : 0L;
        checkCancelled(cancel);
        var existingRec = snapshot.packages.get(record.id);
        if (partial && existingRec != null && !existingRec.installRoot.isBlank()
                && !ipfsRoot.equals(Path.of(existingRec.installRoot).toAbsolutePath().normalize()))
            throw new IOException("Refusing partial install across different installRoot: "
                    + existingRec.installRoot + " -> " + ipfsRoot);
        String safePkgName = PathSafety.validatePackageName(record.name);
        PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
        Files.createDirectories(ipfsRoot);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
requireSpace(ipfsRoot, plan.estimatedDownloadBytes());
        // No journal or live package changes until staging and verification succeed.
        deleteTree(stagingDir);
        try {
            var downloads = stage(stagingDir.resolve("payload"), record.id, targetCid, plan,
                    cancel, progress, verifier, prefetchedToml);
            try (var data = AtomicFiles.acquireDataLock(dataDir, AtomicFiles.DEFAULT_LOCK_WAIT_MS,
                    cancel == null ? null : cancel::isCancelled)) {
                var current = recheck(dataDir, cfg, snapshot);
                checkCancelled(cancel);
                ApplyResult result;
                try {
                    result = commit(current, record, targetCid, manifest, plan, seeding, includeBga,
                            cancel, partial, downloads, t0);
                } catch (IOException | RuntimeException failure) {
                    // Standalone callers may inspect/recover an interrupted transaction themselves.
                    if (cfg != null) {
                        try {
                            recoverLocked();
                        } catch (IOException | RuntimeException recovery) {
                            failure.addSuppressed(recovery);
                        }
                    }
                    throw failure;
                }
                snapshot.packages.put(record.id, record);
                if (after != null) after.run(result);
                return result;
            }
        } catch (IOException | RuntimeException failure) {
            if (!ChickPkgConfig.hasPendingJournal(dataDir)) {
                try {
                    deleteTree(stagingDir);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private Map<String, KuboClient.CatResult> stage(Path payloadDir, String id, String targetCid,
            ThreeWayDiff.DiffPlan plan, KuboClient.CancellationToken cancel, KuboClient.ProgressCallback progress,
            StagingVerifier verifier, String prefetchedToml) throws IOException {
        Map<String, KuboClient.CatResult> downloadedResults = new LinkedHashMap<>();
        int downloaded = 0;
        Files.createDirectories(payloadDir);
        long cumulative = 0;
        int totalDownloads = plan.downloads().size();
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
            String cidPath = targetCid + "/" + f.path();
            Long expectedSize = f.fileSize() >= 0 ? f.fileSize() : null;
            if (expectedSize == null && (f.sha256() == null || f.sha256().isBlank())) {
                long statSize = kubo.statFileSize(cidPath);
                if (statSize >= 0) expectedSize = statSize;
            }
            final long baseBytes = cumulative;
            KuboClient.ProgressCallback fileProgress = progress == null ? null : bytes -> progress.onBytes(baseBytes + bytes);
            KuboClient.CatResult res;
            if (prefetchedToml != null && ChickPkgToml.FILE_NAME.equals(f.path())) {
                long size = prefetchedToml.getBytes(StandardCharsets.UTF_8).length;
                String hash = ThreeWayDiff.sha256OfText(prefetchedToml);
                if (size > KuboClient.MAX_MANIFEST_BYTES || expectedSize == null || size != expectedSize || !hash.equals(f.sha256()))
                    throw new IOException("Prefetched TOML does not match index");
                ChickPkgConfig.writeAtomicDurable(stagedPath, prefetchedToml);
                res = new KuboClient.CatResult(size, hash);
            } else {
                res = kubo.catToFile(cidPath, stagedPath, Long.MAX_VALUE, expectedSize, f.sha256(), cancel, fileProgress, false);
                verifyChartMd5(f, stagedPath);
            }
            downloadedResults.put(f.path(), res);
            cumulative = Math.addExact(cumulative, res.bytes());
            downloaded++;
            if (progress != null) progress.onFile(downloaded, totalDownloads, cumulative);
        }

        if (verifier != null) {
            boolean customVerifier = verifier != StagingVerifier.NONE;
            try {
                verifier.verify(payloadDir);
                if (customVerifier) {
                    DebugLog.log("staging.verify", "pkg=" + id + " outcome=pass");
                }
            } catch (IOException | RuntimeException e) {
                // No journal exists yet, so the staging tree is not part of any transaction.
                deleteTree(payloadDir.getParent());
                if (customVerifier) {
                    DebugLog.log("staging.verify", "pkg=" + id + " outcome=fail cleaned=true err="
                            + e.getClass().getSimpleName());
                }
                throw e;
            }
        }

        // Single durability barrier on staged payload files before acquiring data.lock, moving into packageDir, and journaling MOVED_NEW.
        flushStagedFiles(payloadDir, plan.downloads(), prefetchedToml != null, cancel);

        return downloadedResults;
    }

    private ApplyResult commit(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest manifest, ThreeWayDiff.DiffPlan plan, ChickPkgConfig.Seeding seeding,
            boolean includeBga, KuboClient.CancellationToken cancel, boolean partial,
            Map<String, KuboClient.CatResult> downloadedResults, long t0) throws IOException {
        int downloaded = downloadedResults.size();
        long cumulative = downloadedResults.values().stream().mapToLong(KuboClient.CatResult::bytes).sum();
        String safePkgName = PathSafety.validatePackageName(record.name);
        PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, safePkgName);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
        Path payloadDir = stagingDir.resolve("payload");
        Path rollbackDir = stagingDir.resolve("rollback");
        for (var entry : downloadedResults.entrySet()) {
            Path staged = PathSafety.resolveContained(payloadDir, entry.getKey());
            if (!Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(staged) != entry.getValue().bytes())
                throw new IOException("Staged file changed before commit: " + entry.getKey());
        }
        PackageIndexStore.invalidateStatCache(dataDir, record.id);
        // Snapshot previous PackageRecord for exact state rollback on crash
        ChickPkgConfig.State.PackageRecord existingInState = state.packages.get(record.id);
        Map<String, Object> prevRecordSnapshot = existingInState == null ? null : existingInState.toMap();

        List<String> backupRels = new ArrayList<>();
        List<String> plannedCreatedRels = new ArrayList<>();
        List<Path> addedCharts = new ArrayList<>();
        // Three-way diff warnings carry no UI key yet; they are shown verbatim.
        List<LocalizedMessage> warnings = new ArrayList<>(plan.warnings().stream().map(LocalizedMessage::fallbackOnly).toList());
        int deleted = 0;
        int origBackups = 0;
        writeJournal(Stage.STAGING, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);
        Files.createDirectories(rollbackDir);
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

        // Stage 2: BACKUP_OLD (validate all TOCTOU checks before copying backups or .orig files)
        checkCancelled(cancel);
        faultInjector.beforeStageTransition(Stage.BACKUP_OLD);
        Map<String, ChickPkgConfig.State.ManagedFile> prevFilesLower = new HashMap<>(record.files.size() * 2);
        for (var e : record.files.entrySet()) {
            prevFilesLower.putIfAbsent(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        for (ThreeWayDiff.PlannedAction act : plan.actions()) {
            checkCancelled(cancel);
            if (act.kind() == ThreeWayDiff.ActionKind.DOWNLOAD_NEW) {
                Path target = PathSafety.resolveContained(packageDir, act.path());
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Local file appeared during staging: " + act.path());
                }
            }
        }
        Map<Path, Path> plannedOrigCopies = new LinkedHashMap<>();
        Path normPackageDir = packageDir.toAbsolutePath().normalize();
        for (ThreeWayDiff.PlannedAction act : plan.actions()) {
            checkCancelled(cancel);
            if (act.kind() == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE
                    || act.kind() == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE
                    || act.kind() == ThreeWayDiff.ActionKind.DELETE_MANAGED) {
                Path target = PathSafety.resolveContained(packageDir, act.path());
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    Path rb = PathSafety.resolveContained(rollbackDir, act.path());
                    Files.createDirectories(rb.getParent());
                    if (act.kind() == ThreeWayDiff.ActionKind.DELETE_MANAGED
                            || act.kind() == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE) {
                        var previous = record.files.get(act.path());
                        if (previous == null) {
                            previous = prevFilesLower.get(act.path().toLowerCase(Locale.ROOT));
                        }
                        if (previous == null) {
                            throw new IOException("Local file changed during staging: " + act.path());
                        }
                        String targetSha = copyAndSha256WithBackoff(target, rb);
                        if (!targetSha.equalsIgnoreCase(previous.sha256())) {
                            throw new IOException("Local file changed during staging: " + act.path());
                        }
                    } else {
                        ChickPkgConfig.copyWithBackoff(target, rb);
                    }
                    backupRels.add(act.path());

                    if (act.kind() == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE) {
                        Path orig = nextOrigPath(packageDir, target, reservedPaths);
                        String origRel = PathSafety.normalizeRelativePath(
                                normPackageDir.relativize(orig.toAbsolutePath().normalize()).toString().replace('\\', '/'));
                        plannedCreatedRels.add(origRel);
                        plannedOrigCopies.put(target, orig);
                    }
                }
            }
        }
        writeJournal(Stage.BACKUP_OLD, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);
        for (var origCopy : plannedOrigCopies.entrySet()) {
            checkCancelled(cancel);
            ChickPkgConfig.copyWithBackoff(origCopy.getKey(), origCopy.getValue());
            origBackups++;
        }

        // Stage 3: MOVED_NEW (journal written before any move/delete; move payloadDir -> packageDir)
        checkCancelled(cancel);
        faultInjector.beforeStageTransition(Stage.MOVED_NEW);
        writeJournal(Stage.MOVED_NEW, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);

        Set<String> plannedCreatedSet = new HashSet<>(plannedCreatedRels);
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
            Path targetPath = PathSafety.resolveContained(packageDir, f.path());
            if (plannedCreatedSet.contains(f.path())
                    && Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Target appeared during staging: " + f.path());
            }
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
        if (partial) {
            boolean diverged = existingInState != null && existingInState.lastCid != null && !existingInState.lastCid.isBlank()
                    && !existingInState.lastCid.equals(targetCid);
            // Preserve provenance for older records that predate per-file CIDs.
            if (diverged) {
                String priorCid = existingInState.lastCid;
                record.files.replaceAll((path, file) -> file.sourceCid().isBlank()
                        ? new ChickPkgConfig.State.ManagedFile(file.sha256(), file.fileSize(), file.category(),
                                file.preserve(), file.state(), priorCid)
                        : file);
            }
            record.lastCid = targetCid;
            if (diverged || (!"FULL".equals(record.installedScope) && !"NON_BGA".equals(record.installedScope)))
                record.installedScope = "PARTIAL";
        } else {
            record.lastCid = targetCid;
            record.includeBga = includeBga;
            record.tracksExclusions = true;
            record.files.clear();
        }
        record.lastSyncEpochMs = System.currentTimeMillis();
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
                    finalSha == null ? "" : finalSha, finalSize, f.category(), f.preserve(), status, targetCid));
        }

        Map<String, String> prevChartMd5ByPath = new HashMap<>();
        if (manifest.charts.isEmpty() && !partial) {
            for (var e : record.chartHashIndex.entrySet()) {
                if (e.getKey().startsWith("md5:")) {
                    prevChartMd5ByPath.put(e.getValue(), e.getKey().substring(4));
                }
            }
        }
        if (!partial) record.chartHashIndex.clear();
        for (ChickPkgManifest.ChartEntry c : manifest.charts) {
            if (c.sha256() != null) record.chartHashIndex.put("sha256:" + c.sha256(), c.path());
            if (c.md5() != null) record.chartHashIndex.put("md5:" + c.md5(), c.path());
        }
        // For legacy packages without manifest charts[], index downloaded chart hashes directly
        if (manifest.charts.isEmpty() && !partial) {
            for (var e : record.files.entrySet()) {
                String relPath = e.getKey();
                ChickPkgConfig.State.ManagedFile mf = e.getValue();
                if (PathSafety.isChartPath(relPath) && !mf.sha256().isBlank()) {
                    record.chartHashIndex.put("sha256:" + mf.sha256(), relPath);
                    Path chartPath = PathSafety.resolveContained(packageDir, relPath);
                    if (Files.isRegularFile(chartPath, LinkOption.NOFOLLOW_LINKS)) {
                        String cachedMd5 = null;
                        if (!downloadedResults.containsKey(relPath)) {
                            ChickPkgConfig.State.ManagedFile oldMf = prevFilesCopy.get(relPath);
                            if (oldMf != null && mf.state() == ChickPkgConfig.FileState.MANAGED
                                    && oldMf.state() == ChickPkgConfig.FileState.MANAGED
                                    && mf.sha256().equalsIgnoreCase(oldMf.sha256())) {
                                cachedMd5 = prevChartMd5ByPath.get(relPath);
                            }
                        }
                        String md5 = (cachedMd5 != null && !cachedMd5.isBlank())
                                ? cachedMd5 : PackageService.md5OfFile(chartPath);
                        if (md5 != null) record.chartHashIndex.put("md5:" + md5, relPath);
                    }
                }
            }
        }

        Set<String> desired = new LinkedHashSet<>();
        if (seeding == ChickPkgConfig.Seeding.installed_only) {
            if (!partial) desired.add(targetCid);
            for (String path : manifest.files.keySet()) {
                if (record.files.get(path).state() == ChickPkgConfig.FileState.MANAGED) {
                    int slash = path.indexOf('/');
                    while (slash > 0) {
                        desired.add(targetCid + "/" + path.substring(0, slash));
                        slash = path.indexOf('/', slash + 1);
                    }
                    desired.add(targetCid + "/" + path);
                }
            }
        }
        // Pins are reconciled while the journal is still MOVED_NEW and before state.json is written, so a
        // failure here leaves state.json untouched and the next recovery rolls the files back.
        try {
            if (partial) {
                if (seeding == ChickPkgConfig.Seeding.full_pack) {
                    var warning = LocalizedMessage.of("msg.sync.partialSkippedFullPack",
                            "Partial install skipped full_pack seeding and MFS");
                    warnings.add(warning);
                    DebugLog.log("sync.partial", warning.fallback());
                } else if (!desired.isEmpty()) {
                    PinOwnership.addPartialPins(kubo, state, record, desired, cancel, warnings);
                }
            } else {
                if (seeding == ChickPkgConfig.Seeding.full_pack && !includeBga)
                    warnings.add(LocalizedMessage.of("msg.sync.fullPackIncludesBga",
                            "full_pack pins all content including excluded BGA."));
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

        // Stage 4: COMMITTED (State.load overlays CLEANUP_PENDING from COMMITTED tx.journal)
        faultInjector.beforeStageTransition(Stage.COMMITTED);
        writeJournal(Stage.COMMITTED, record.id, safePkgName, targetCid, List.of(), List.of(), null);
        ioOps.deleteTree().deleteTree(stagingDir);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
        state.save(dataDir);
        ioOps.delete().delete(journalFile());
        int pinCount = !partial && seeding == ChickPkgConfig.Seeding.full_pack ? 1 : desired.size();
        DebugLog.logElapsed("sync.apply", t0, "pkg=" + record.id + " files=" + downloaded
                + " bytes=" + cumulative + " pins=" + pinCount + " deleted=" + deleted);

        return new ApplyResult(addedCharts, downloaded, deleted, origBackups, warnings);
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
        j.put("kind", "apply");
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
        ChickPkgConfig.writeAtomicDurable(journalFile(), JsonCodec.stringifyPretty(j));
    }

    private static final long[] STAGE2_BACKOFF_MS = { 50, 100, 200, 400, 800 };

    private static void flushStagedFiles(Path payloadDir, List<ThreeWayDiff.PlannedAction> downloads,
            boolean prefetchedTomlDurable, KuboClient.CancellationToken cancel) throws IOException {
        for (ThreeWayDiff.PlannedAction act : downloads) {
            checkCancelled(cancel);
            String rel = act.targetFile().path();
            if (prefetchedTomlDurable && ChickPkgToml.FILE_NAME.equals(rel)) continue;
            Path stagedPath = PathSafety.resolveContained(payloadDir, rel);
            try (FileChannel ch = FileChannel.open(stagedPath, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
        }
    }

    private static String copyAndSha256WithBackoff(Path src, Path dst) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt <= STAGE2_BACKOFF_MS.length; attempt++) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[64 * 1024];
                try (InputStream in = Files.newInputStream(src, LinkOption.NOFOLLOW_LINKS);
                     OutputStream out = Files.newOutputStream(dst,
                             StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        md.update(buf, 0, n);
                        out.write(buf, 0, n);
                    }
                }
                return HexFormat.of().formatHex(md.digest());
            } catch (NoSuchAlgorithmException e) {
                throw new AssertionError(e);
            } catch (FileSystemException e) {
                last = e;
                if (attempt == STAGE2_BACKOFF_MS.length) break;
                try {
                    Thread.sleep(STAGE2_BACKOFF_MS[attempt]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during backup copy retry", ie);
                }
            }
        }
        throw last;
    }

    static void writeAppendJournal(
            Path dataDir,
            Path ipfsRoot,
            Stage stage,
            String packageName,
            String stagingDirName,
            List<String> createdTargetRels,
            List<String> createdDirRels,
            List<Map<String, Object>> origBackups
    ) throws IOException {
        writeAppendJournal(dataDir, ipfsRoot, stage, "", packageName, "", stagingDirName,
                createdTargetRels, createdDirRels, origBackups, null);
    }

    static void writeAppendJournal(
            Path dataDir,
            Path ipfsRoot,
            Stage stage,
            String packageId,
            String packageName,
            String targetCid,
            String stagingDirName,
            List<String> createdTargetRels,
            List<String> createdDirRels,
            List<Map<String, Object>> origBackups,
            Map<String, Object> prevRecordSnapshot
    ) throws IOException {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("schemaVersion", 3);
        j.put("kind", "append");
        if (packageId != null && !packageId.isBlank()) j.put("packageId", packageId);
        j.put("packageName", PathSafety.validatePackageName(packageName));
        if (targetCid != null && !targetCid.isBlank()) j.put("targetCid", targetCid);
        j.put("stage", stage.name());
        j.put("pending", stage == Stage.COMMITTED ? "CLEANUP_PENDING" : "RECOVERY_PENDING");
        j.put("ipfsRoot", ipfsRoot.toAbsolutePath().normalize().toString());
        j.put("stagingDir", stagingDirName);
        j.put("createdTargets", createdTargetRels);
        j.put("createdDirs", createdDirRels);
        j.put("origBackups", origBackups);
        if (prevRecordSnapshot != null || (packageId != null && !packageId.isBlank())) {
            j.put("prevRecord", prevRecordSnapshot);
        }
        validateAppendJournal(j);
        ChickPkgConfig.writeAtomicDurable(dataDir.toAbsolutePath().normalize().resolve("tx.journal"),
                JsonCodec.stringifyPretty(j));
    }

    private record AppendOrigEntry(String targetRel, String backupRel, Path target, Path backup) {}

    private boolean recoverAppendJournal(Path jf, Map<String, Object> j, Stage stage) throws IOException {
        PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
        String safePkgName = JsonCodec.asString(j, "packageName");
        String pkgId = JsonCodec.asString(j, "packageId");
        String targetCid = Objects.toString(JsonCodec.asString(j, "targetCid"), "");
        String stagingName = JsonCodec.asString(j, "stagingDir");
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, stagingName);
        Path payloadDir = stagingDir.resolve("payload");
        if (pkgId != null && !pkgId.isBlank()) PackageIndexStore.invalidateStatCache(dataDir, pkgId);

        if (stage == Stage.COMMITTED || stage == Stage.STAGING) {
            ioOps.deleteTree().deleteTree(stagingDir);
            ioOps.delete().delete(jf);
            DebugLog.log("wal.recover", "kind=append stage=" + stage + " action=cleanup_completed");
            return true;
        }

        // Validate ALL paths under ipfsRoot BEFORE mutating any files.
        Map<String, Path> createdFiles = new LinkedHashMap<>();
        List<Object> createdRels = JsonCodec.asList(j, "createdTargets");
        if (createdRels != null) {
            for (Object item : createdRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid createdTargets entry in tx.journal");
                String normRel = PathSafety.normalizeRelativePath(rel);
                Path target = PathSafety.resolveContained(ipfsRoot, normRel);
                if (stage == Stage.MOVED_NEW && Files.notExists(PathSafety.resolveContained(payloadDir, normRel),
                        LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Refusing to delete directory as created target: " + target);
                }
                createdFiles.put(normRel, target);
            }
        }
        List<AppendOrigEntry> origRestores = new ArrayList<>();
        List<Map<String, Object>> origBackupMaps = new ArrayList<>();
        List<Object> origBackupEntries = JsonCodec.asList(j, "origBackups");
        if (origBackupEntries != null) {
            for (Object item : origBackupEntries) {
                if (!(item instanceof Map<?, ?> entry)) throw new IOException("Invalid origBackups entry in tx.journal");
                Object tObj = entry.get("target");
                Object bObj = entry.get("backup");
                if (!(tObj instanceof String targetRel) || !(bObj instanceof String backupRel)) {
                    throw new IOException("Invalid origBackups entry in tx.journal");
                }
                String normTargetRel = PathSafety.normalizeRelativePath(targetRel);
                String normBackupRel = PathSafety.normalizeRelativePath(backupRel);
                Path target = PathSafety.resolveContained(ipfsRoot, normTargetRel);
                Path backup = PathSafety.resolveContained(ipfsRoot, normBackupRel);
                if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Refusing to restore over directory: " + target);
                }
                if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Invalid .orig backup in tx.journal: " + backup);
                }
                origRestores.add(new AppendOrigEntry(normTargetRel, normBackupRel, target, backup));
                Map<String, Object> pair = new LinkedHashMap<>();
                pair.put("target", normTargetRel);
                pair.put("backup", normBackupRel);
                origBackupMaps.add(pair);
            }
        }
        List<Path> createdDirs = new ArrayList<>();
        List<Object> createdDirRels = JsonCodec.asList(j, "createdDirs");
        if (createdDirRels != null) {
            for (Object item : createdDirRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid createdDirs entry in tx.journal");
                createdDirs.add(PathSafety.resolveContained(ipfsRoot, rel));
            }
        }

        if (stage == Stage.ROLLED_BACK) {
            for (AppendOrigEntry entry : origRestores) {
                if (Files.isRegularFile(entry.backup(), LinkOption.NOFOLLOW_LINKS)
                        && sameContent(entry.target(), entry.backup())) {
                    ioOps.delete().delete(entry.backup());
                }
            }
            ioOps.deleteTree().deleteTree(stagingDir);
            ioOps.delete().delete(jf);
            DebugLog.log("wal.recover", "kind=append stage=ROLLED_BACK action=rollback_cleanup_completed");
            return true;
        }

        if (stage == Stage.BACKUP_OLD) {
            // Targets are still originals; delete only .orig copies that equal or prefix their target.
            int origCleaned = 0;
            for (AppendOrigEntry entry : origRestores) {
                if (Files.isRegularFile(entry.backup(), LinkOption.NOFOLLOW_LINKS)) {
                    if (isMatchingOrPrefix(entry.backup(), entry.target())) {
                        if (ioOps.delete().delete(entry.backup())) origCleaned++;
                    } else {
                        DebugLog.log("wal.recover", "kind=append stage=BACKUP_OLD warning=preserved_unrelated_orig backup="
                                + entry.backupRel());
                    }
                }
            }
            writeAppendJournal(dataDir, ipfsRoot, Stage.ROLLED_BACK, pkgId, safePkgName, targetCid,
                    stagingName, List.of(), List.of(), List.of(), null);
            ioOps.deleteTree().deleteTree(stagingDir);
            ioOps.delete().delete(jf);
            DebugLog.log("wal.recover", "kind=append stage=BACKUP_OLD origCleaned=" + origCleaned
                    + " action=rolled_back");
            return true;
        }

        // Stage.MOVED_NEW: only undo targets whose staged payload file is gone (actually moved by this tx).
        int filesDeleted = 0;
        for (var entry : createdFiles.entrySet()) {
            Path stagedPayload = PathSafety.resolveContained(payloadDir, entry.getKey());
            if (Files.exists(stagedPayload, LinkOption.NOFOLLOW_LINKS)) continue;
            if (ioOps.delete().delete(entry.getValue())) filesDeleted++;
        }
        int restoredCount = 0;
        for (AppendOrigEntry restore : origRestores) {
            Path stagedPayload = PathSafety.resolveContained(payloadDir, restore.targetRel());
            if (Files.exists(stagedPayload, LinkOption.NOFOLLOW_LINKS)) {
                // Target was never overwritten; remove matching/partial .orig backup if created.
                if (Files.isRegularFile(restore.backup(), LinkOption.NOFOLLOW_LINKS)
                        && isMatchingOrPrefix(restore.backup(), restore.target())) {
                    ioOps.delete().delete(restore.backup());
                }
                continue;
            }
            if (!Files.isRegularFile(restore.backup(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Missing .orig backup for replaced append target: " + restore.backup());
            }
            if (!sameContent(restore.target(), restore.backup())) {
                if (restore.target().getParent() != null) Files.createDirectories(restore.target().getParent());
                ioOps.copy().copy(restore.backup(), restore.target());
            }
            restoredCount++;
        }
        int dirsDeleted = 0;
        for (int i = createdDirs.size() - 1; i >= 0; i--) {
            Path dir = createdDirs.get(i);
            if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && isEmptyDirectory(dir)) {
                if (ioOps.delete().delete(dir)) dirsDeleted++;
            }
        }

        if (pkgId != null && !pkgId.isBlank() && j.containsKey("prevRecord")) {
            Object rawPrev = j.get("prevRecord");
            ChickPkgConfig.State st = ChickPkgConfig.State.loadSnapshot(dataDir);
            if (rawPrev == null) {
                st.packages.remove(pkgId);
            } else {
                Map<String, Object> prevRecMap = JsonCodec.asObject(j, "prevRecord");
                var restored = ChickPkgConfig.State.PackageRecord.fromMap(pkgId, prevRecMap);
                var current = st.packages.get(pkgId);
                restored.pinnedCid = current == null ? "" : current.pinnedCid;
                restored.directPins = current == null ? new ArrayList<>() : current.directPins;
                st.packages.put(pkgId, restored);
            }
            st.save(dataDir);
        }

        // Persist ROLLED_BACK with origBackups before removing .orig backups so cleanup is crash-idempotent.
        writeAppendJournal(dataDir, ipfsRoot, Stage.ROLLED_BACK, pkgId, safePkgName, targetCid,
                stagingName, List.of(), List.of(), origBackupMaps, null);
        for (AppendOrigEntry restore : origRestores) {
            if (Files.isRegularFile(restore.backup(), LinkOption.NOFOLLOW_LINKS)
                    && sameContent(restore.target(), restore.backup())) {
                ioOps.delete().delete(restore.backup());
            }
        }
        ioOps.deleteTree().deleteTree(stagingDir);
        ioOps.delete().delete(jf);
        DebugLog.log("wal.recover", "kind=append stage=" + stage
                + " restored=" + restoredCount
                + " createdRemoved=" + filesDeleted
                + " dirsRemoved=" + dirsDeleted
                + " action=rolled_back");
        return true;
    }

    private static Path matchingOrigSourceBackup(String createdRel, Map<String, Path> backupRollbacksByRel) {
        for (var entry : backupRollbacksByRel.entrySet()) {
            String prefix = entry.getKey() + ".orig";
            if (createdRel.equals(prefix) || (createdRel.startsWith(prefix + ".")
                    && createdRel.substring(prefix.length() + 1).matches("[1-9][0-9]*"))) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** True when {@code candidate} is a regular file whose bytes equal {@code source} or form a leading prefix of it. */
    static boolean isMatchingOrPrefix(Path candidate, Path source) {
        try {
            if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            long candSize = Files.size(candidate);
            long srcSize = Files.size(source);
            if (candSize > srcSize) return false;
            if (candSize == 0L) return true;
            try (var cIn = Files.newInputStream(candidate, LinkOption.NOFOLLOW_LINKS);
                 var sIn = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                byte[] cBuf = new byte[8192];
                byte[] sBuf = new byte[8192];
                long remaining = candSize;
                while (remaining > 0) {
                    int toRead = (int) Math.min(cBuf.length, remaining);
                    int n = cIn.readNBytes(cBuf, 0, toRead);
                    if (n <= 0) return false;
                    int m = sIn.readNBytes(sBuf, 0, n);
                    if (m != n || !Arrays.equals(cBuf, 0, n, sBuf, 0, m)) return false;
                    remaining -= n;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isEmptyDirectory(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            return entries.findFirst().isEmpty();
        }
    }

    static boolean sameContent(Path target, Path backup) {
        try {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) return false;
            return Files.mismatch(target, backup) == -1L;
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
