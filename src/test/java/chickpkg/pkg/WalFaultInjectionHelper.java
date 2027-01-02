package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Portable fault injection for rollback, cleanup and append moves.
 */
public final class WalFaultInjectionHelper {
    private WalFaultInjectionHelper() {}

    public static void assertInvalidAppendNames(Path dataDir, Path ipfsRoot) throws IOException {
        for (String name : new String[]{null, "", "../other", ".hidden", "bad/name"}) {
            try {
                WalUpdater.writeAppendJournal(dataDir, ipfsRoot, WalUpdater.Stage.MOVED_NEW, name,
                        ".staging-diff-test", List.of(), List.of(), List.of());
                throw new AssertionError("Accepted invalid append name: " + name);
            } catch (IOException expected) {
                if (Files.exists(dataDir.resolve("tx.journal"))) throw new AssertionError("Invalid journal persisted");
            }
        }
    }

    public static void assertLockedRollback(Path dataDir, Path ipfsRoot, KuboClient kubo, Path blockedTarget)
            throws IOException {
        Path normBlocked = blockedTarget.toAbsolutePath().normalize();
        WalUpdater.IoOps failingDelete = new WalUpdater.IoOps(
                p -> {
                    if (p.toAbsolutePath().normalize().equals(normBlocked)) {
                        throw new IOException("Simulated locked target delete: " + p);
                    }
                    return ChickPkgConfig.deleteWithBackoff(p);
                },
                ChickPkgConfig::copyWithBackoff,
                WalUpdater::deleteTree
        );
        WalUpdater failingUpdater = new WalUpdater(
                dataDir, ipfsRoot, kubo, WalUpdater.FaultInjector.NONE, failingDelete);
        boolean threw = false;
        try {
            failingUpdater.recoverIfNeeded();
        } catch (IOException expected) {
            threw = true;
        }
        if (!threw) throw new AssertionError("locked rollback: expected IOException");
        String journal = Files.readString(failingUpdater.journalFile());
        if (!journal.contains("RECOVERY_PENDING")) {
            throw new AssertionError("recovery marker missing after failed rollback");
        }
    }

    public static void assertLockedCleanupAndResume(
            Path dataDir,
            Path ipfsRoot,
            KuboClient kubo,
            ChickPkgConfig.State recoveredState,
            ChickPkgConfig.State.PackageRecord rec,
            String cidV2,
            ChickPkgManifest m2,
            ThreeWayDiff.DiffPlan p2,
            WalUpdater normalUpdater,
            Path updatedFile,
            String expectedContentV2
    ) throws IOException {
        WalUpdater.IoOps failingCleanup = new WalUpdater.IoOps(
                ChickPkgConfig::deleteWithBackoff,
                ChickPkgConfig::copyWithBackoff,
                dir -> {
                    throw new IOException("Simulated locked staging cleanup: " + dir);
                }
        );
        WalUpdater lockedCleanup = new WalUpdater(
                dataDir, ipfsRoot, kubo, WalUpdater.FaultInjector.NONE, failingCleanup);
        boolean threw = false;
        try {
            lockedCleanup.apply(recoveredState, rec, cidV2, m2, p2, ChickPkgConfig.Seeding.none, true, null, null);
        } catch (IOException expected) {
            threw = true;
        }
        if (!threw) throw new AssertionError("locked cleanup: expected IOException");
        if (ChickPkgConfig.State.load(dataDir).packages.get(rec.id).lifecycle
                != ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING) {
            throw new AssertionError("pending cleanup lifecycle expected");
        }
        if (!Files.readString(lockedCleanup.journalFile()).contains("CLEANUP_PENDING")) {
            throw new AssertionError("cleanup marker missing in journal");
        }
        if (!normalUpdater.recoverIfNeeded() || !Files.notExists(lockedCleanup.journalFile())) {
            throw new AssertionError("cleanup resume failed");
        }
        if (!expectedContentV2.equals(Files.readString(updatedFile))) {
            throw new AssertionError("commit did not survive cleanup");
        }
    }

    public static java.util.Map<String, Object> parseJournal(String raw) throws IOException {
        return WalUpdater.parseJournal(raw);
    }

    public static List<Path> commitAppendWithFault(
            Path dataDir,
            Path ipfsRoot,
            Path baseDir,
            Path stagingDir,
            String targetCid,
            java.util.Map<String, Path> staged,
            boolean preserveOrig,
            ChickPkgConfig.State state,
            WalUpdater.FaultInjector faultInjector,
            boolean recoverOnFailure
    ) throws IOException {
        try (var wal = chickpkg.util.AtomicFiles.acquireWalLock(dataDir);
             var data = chickpkg.util.AtomicFiles.acquireDataLock(dataDir)) {
            return ChartDownloadService.commitAppend(dataDir, ipfsRoot, baseDir, stagingDir, targetCid, staged,
                    preserveOrig, state, Set.of(), faultInjector, recoverOnFailure);
        }
    }

    public static void assertAppendSecondMoveRollback(
            Path baseDir,
            Path firstTarget,
            String expectedFirstContent,
            Path secondTarget,
            String expectedSecondContent
    ) throws IOException {
        Path staging = Files.createTempDirectory(baseDir.getParent(), "append-fault-");
        try {
            Path staged1 = Files.writeString(staging.resolve("first.bms"), "replacement-1");
            Path staged2 = Files.writeString(staging.resolve("second.txt"), "replacement-2");
            Path backup1 = baseDir.resolve(firstTarget.getFileName() + ".orig");
            Path backup2 = baseDir.resolve(secondTarget.getFileName() + ".orig");
            List<ChartDownloadService.AppendMove> moves = List.of(
                    new ChartDownloadService.AppendMove(staged1, firstTarget, backup1),
                    new ChartDownloadService.AppendMove(staged2, secondTarget, backup2)
            );
            Path normSecond = secondTarget.toAbsolutePath().normalize();
            boolean threw = false;
            try {
                ChartDownloadService.applyAppend(moves, Set.of(), (src, dst) -> {
                    if (src.toAbsolutePath().normalize().equals(normSecond)) {
                        throw new IOException("Simulated locked second move: " + src);
                    }
                    Files.move(src, dst);
                });
            } catch (IOException expected) {
                threw = true;
            }
            if (!threw) throw new AssertionError("second move blocked: expected IOException");
            if (!expectedFirstContent.equals(Files.readString(firstTarget))) {
                throw new AssertionError("rollback did not restore first target");
            }
            if (Files.exists(backup1)) {
                throw new AssertionError("rollback did not remove temporary first backup");
            }
            if (!expectedSecondContent.equals(Files.readString(secondTarget))) {
                throw new AssertionError("second target should remain intact");
            }
        } finally {
            WalUpdater.deleteTree(staging);
        }
    }
}
