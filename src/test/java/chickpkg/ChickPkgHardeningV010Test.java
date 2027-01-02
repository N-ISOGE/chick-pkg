package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.pkg.ChickPkgConfig.State;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static chickpkg.ChickPkgTestSuite.*;

/**
 * Regression tests for the 7 v0.1.0 pre-tag hardening fixes (Spec 04 conformance).
 */
final class ChickPkgHardeningV010Test {
    private static final String CID_A = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
    private static final String CID_B = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
    private static final String CID_C = "b" + "c".repeat(58);
    private static final String CID_D = "b" + "d".repeat(58);
    private static final String CID_E = "b" + "e".repeat(58);

    private ChickPkgHardeningV010Test() {}

    static void runAll() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-hardening-v010-");
        try {
            testAppendWalBackupOldAndStateCommit(root.resolve("append-wal"));
            testWalParserExplicitKindApply(root.resolve("wal-kind"));
            testWalRecoveryPreservesUnmovedCreatedTargets(root.resolve("wal-unmoved"));
            testLegacyPinQuarantinePreservesResolvedLeafCids(root.resolve("legacy-pins"));
            testStateLoadValidatesManagedFileSourceCid(root.resolve("source-cid"));
            testOfflineFallbackStaleScope(root.resolve("offline-stale"));
            testConfigUiWrongTypeFallback(root.resolve("ui-fallback"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    // 1. Append WAL passes through BACKUP_OLD, persists chartHashIndex in state.json before COMMITTED,
    //    restores prevRecord on MOVED_NEW crash, and avoids duplicate .orig files on retry.
    private static void testAppendWalBackupOldAndStateCommit(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path ipfs = Files.createDirectories(root.resolve("ipfs"));
        Path base = Files.createDirectories(ipfs.resolve("Pack"));
        Path origChart = Files.writeString(base.resolve("a.bms"), "#TITLE Original\n");
        String diffBody = "#TITLE DiffChart\n";
        String diffSha = sha256(diffBody);
        String diffMd5 = md5(diffBody);
        String extraBody = "#TITLE ExtraChart\n";
        String extraSha = sha256(extraBody);

        var state = new State();
        var rec = new State.PackageRecord();
        rec.id = "pack";
        rec.name = "Pack";
        rec.lastCid = CID_A;
        rec.chartHashIndex.put("sha256:" + sha256("#TITLE Original\n"), "a.bms");
        state.packages.put(rec.id, rec);
        state.save(data);

        // 1a. Crash right after BACKUP_OLD .orig copy (before MOVED_NEW): target stays intact, .orig cleaned on recovery.
        Path staging1 = Files.createDirectories(ipfs.resolve(".staging-diff-crash1"));
        Path p1A = Files.createDirectories(staging1.resolve("payload/Pack")).resolve("a.bms");
        Path p1New = staging1.resolve("payload/Pack/new.bms");
        Files.writeString(p1A, diffBody);
        Files.writeString(p1New, extraBody);
        var stages1 = new ArrayList<WalUpdater.Stage>();
        var st1 = State.load(data);
        expectThrows(IOException.class, "crash before MOVED_NEW", () ->
                WalFaultInjectionHelper.commitAppendWithFault(data, ipfs, base, staging1, CID_B,
                        new LinkedHashMap<>(Map.of("a.bms", p1A, "new.bms", p1New)), true, st1, next -> {
                            stages1.add(next);
                            if (next == WalUpdater.Stage.MOVED_NEW) throw new IOException("Crash after BACKUP_OLD");
                        }, false));
        check(stages1.equals(List.of(WalUpdater.Stage.STAGING, WalUpdater.Stage.BACKUP_OLD, WalUpdater.Stage.MOVED_NEW)),
                "append WAL visits STAGING -> BACKUP_OLD -> MOVED_NEW: " + stages1);
        var j1 = JsonCodec.parseObject(Files.readString(data.resolve("tx.journal")));
        check("append".equals(j1.get("kind")) && "BACKUP_OLD".equals(j1.get("stage")),
                "append journal persisted BACKUP_OLD: " + j1);
        check(Files.isRegularFile(base.resolve("a.bms.orig")) && "#TITLE Original\n".equals(Files.readString(origChart)),
                "BACKUP_OLD copied .orig while leaving original target intact");
        var updater = new WalUpdater(data, ipfs, null);
        check(updater.recoverIfNeeded(), "BACKUP_OLD append recovery ran");
        check(Files.notExists(base.resolve("a.bms.orig")) && "#TITLE Original\n".equals(Files.readString(origChart))
                && Files.notExists(base.resolve("new.bms")) && Files.notExists(staging1)
                && Files.notExists(data.resolve("tx.journal")),
                "BACKUP_OLD recovery cleaned .orig and staging without leaving duplicates");

        // 1b. Crash AFTER state.save in MOVED_NEW (right before COMMITTED): state.json already has chartHashIndex,
        //     and recovery restores both files and prevRecord so retry creates no duplicate .orig.
        Path staging2 = Files.createDirectories(ipfs.resolve(".staging-diff-crash2"));
        Path p2A = Files.createDirectories(staging2.resolve("payload/Pack")).resolve("a.bms");
        Path p2New = staging2.resolve("payload/Pack/new.bms");
        Files.writeString(p2A, diffBody);
        Files.writeString(p2New, extraBody);
        var st2 = State.load(data);
        expectThrows(IOException.class, "crash before COMMITTED", () ->
                WalFaultInjectionHelper.commitAppendWithFault(data, ipfs, base, staging2, CID_B,
                        new LinkedHashMap<>(Map.of("a.bms", p2A, "new.bms", p2New)), true, st2, next -> {
                            if (next == WalUpdater.Stage.COMMITTED) throw new IOException("Crash before COMMITTED");
                        }, false));
        // Before COMMITTED, state.json MUST already contain the updated chartHashIndex while tx.journal is MOVED_NEW.
        var j2 = JsonCodec.parseObject(Files.readString(data.resolve("tx.journal")));
        check("MOVED_NEW".equals(j2.get("stage")) && "pack".equals(j2.get("packageId")),
                "tx.journal still MOVED_NEW when state.json persisted");
        var preRecoveryState = JsonCodec.parseObject(Files.readString(data.resolve("state.json")));
        var preRecoveryIdx = JsonCodec.asObject(JsonCodec.asObject(JsonCodec.asObject(preRecoveryState, "packages"), "pack"),
                "chartHashIndex");
        check("a.bms".equals(preRecoveryIdx.get("sha256:" + diffSha))
                && "a.bms".equals(preRecoveryIdx.get("md5:" + diffMd5))
                && "new.bms".equals(preRecoveryIdx.get("sha256:" + extraSha)),
                "chartHashIndex persisted in state.json BEFORE COMMITTED / journal deletion: " + preRecoveryIdx);

        check(updater.recoverIfNeeded(), "MOVED_NEW append recovery ran");
        check("#TITLE Original\n".equals(Files.readString(origChart))
                && Files.notExists(base.resolve("a.bms.orig"))
                && Files.notExists(base.resolve("new.bms"))
                && !State.load(data).packages.get("pack").chartHashIndex.containsKey("sha256:" + diffSha),
                "MOVED_NEW recovery restored files, removed .orig, and restored prevRecord");

        // 1c. Retry commits cleanly with a single a.bms.orig (no duplicate .orig.1) and persisted chartHashIndex.
        Path staging3 = Files.createDirectories(ipfs.resolve(".staging-diff-clean3"));
        Path p3A = Files.createDirectories(staging3.resolve("payload/Pack")).resolve("a.bms");
        Path p3New = staging3.resolve("payload/Pack/new.bms");
        Files.writeString(p3A, diffBody);
        Files.writeString(p3New, extraBody);
        WalFaultInjectionHelper.commitAppendWithFault(data, ipfs, base, staging3, CID_B,
                new LinkedHashMap<>(Map.of("a.bms", p3A, "new.bms", p3New)), true, State.load(data),
                WalUpdater.FaultInjector.NONE, true);
        check(diffBody.equals(Files.readString(origChart))
                && "#TITLE Original\n".equals(Files.readString(base.resolve("a.bms.orig")))
                && Files.notExists(base.resolve("a.bms.orig.1"))
                && extraBody.equals(Files.readString(base.resolve("new.bms")))
                && "a.bms".equals(State.load(data).packages.get("pack").chartHashIndex.get("sha256:" + diffSha))
                && Files.notExists(data.resolve("tx.journal")),
                "clean retry commits with single .orig and persisted chartHashIndex");

        // 1d. Append STAGING crash recovery leaves folder untouched; BACKUP_OLD keeps unrelated .orig and removes partial prefix .orig.
        Path staging4 = Files.createDirectories(ipfs.resolve(".staging-diff-staging4"));
        Files.writeString(Files.createDirectories(staging4.resolve("payload/Pack")).resolve("x.bms"), "#TITLE X\n");
        Files.writeString(data.resolve("tx.journal"), JsonCodec.stringifyPretty(Map.of(
                "schemaVersion", 3, "kind", "append", "stage", "STAGING", "pending", "RECOVERY_PENDING",
                "ipfsRoot", ipfs.toString(), "packageName", "Pack", "stagingDir", ".staging-diff-staging4",
                "createdTargets", List.of("Pack/a.bms"), "createdDirs", List.of(), "origBackups", List.of())));
        check(updater.recoverIfNeeded() && diffBody.equals(Files.readString(origChart))
                && Files.notExists(staging4) && Files.notExists(data.resolve("tx.journal")),
                "append STAGING recovery preserves targets and removes staging/journal");

        Path staging5 = Files.createDirectories(ipfs.resolve(".staging-diff-backup5"));
        Files.createDirectories(staging5.resolve("payload/Pack"));
        Path partialOrig = Files.writeString(base.resolve("new.bms.orig"), "#TITLE");
        Path unrelatedOrig = Files.writeString(base.resolve("a.bms.orig.1"), "user-unrelated-orig");
        Files.writeString(data.resolve("tx.journal"), JsonCodec.stringifyPretty(Map.of(
                "schemaVersion", 3, "kind", "append", "stage", "BACKUP_OLD", "pending", "RECOVERY_PENDING",
                "ipfsRoot", ipfs.toString(), "packageName", "Pack", "stagingDir", ".staging-diff-backup5",
                "createdTargets", List.of(), "createdDirs", List.of(),
                "origBackups", List.of(
                        Map.of("target", "Pack/new.bms", "backup", "Pack/new.bms.orig"),
                        Map.of("target", "Pack/a.bms", "backup", "Pack/a.bms.orig.1")))));
        check(updater.recoverIfNeeded() && Files.notExists(partialOrig)
                && "user-unrelated-orig".equals(Files.readString(unrelatedOrig)),
                "append BACKUP_OLD recovery removes partial prefix .orig and preserves unrelated .orig");
        Files.delete(unrelatedOrig);

        // 1e. Append TOCTOU: file appearing at createdTarget before MOVED_NEW aborts without overwriting it.
        Path staging6 = Files.createDirectories(ipfs.resolve(".staging-diff-toctou6"));
        Path p6New = Files.createDirectories(staging6.resolve("payload/Pack")).resolve("appeared.bms");
        Files.writeString(p6New, "#TITLE Staged\n");
        Path appeared = base.resolve("appeared.bms");
        expectIOException("Target appeared during staging", () ->
                WalFaultInjectionHelper.commitAppendWithFault(data, ipfs, base, staging6, CID_B,
                        new LinkedHashMap<>(Map.of("appeared.bms", p6New)), true, State.load(data), next -> {
                            if (next == WalUpdater.Stage.MOVED_NEW) Files.writeString(appeared, "user-appeared");
                        }, true));
        check("user-appeared".equals(Files.readString(appeared)) && Files.notExists(data.resolve("tx.journal")),
                "append MOVED_NEW TOCTOU aborts and preserves appeared user file");
    }

    // 2. WAL parser accepts explicit kind="apply" (v2 & v3), omitted kind, and kind="append" (v3),
    //    and rejects null / non-string / unknown kind fail-closed; writeJournal emits kind="apply".
    private static void testWalParserExplicitKindApply(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path ipfs = Files.createDirectories(root.resolve("ipfs"));
        for (int ver : List.of(2, 3)) {
            var explicitApply = Map.of("schemaVersion", ver, "kind", "apply", "stage", "STAGING",
                    "packageId", "p1", "packageName", "Pack", "ipfsRoot", ipfs.toString());
            var parsed = WalFaultInjectionHelper.parseJournal(JsonCodec.stringify(explicitApply));
            check("apply".equals(parsed.get("kind")), "explicit kind=apply accepted for v" + ver);

            var omittedKind = Map.of("schemaVersion", ver, "stage", "STAGING",
                    "packageId", "p1", "packageName", "Pack", "ipfsRoot", ipfs.toString());
            check(!WalFaultInjectionHelper.parseJournal(JsonCodec.stringify(omittedKind)).containsKey("kind"),
                    "omitted kind accepted for v" + ver);
        }
        var validAppend = Map.of("schemaVersion", 3, "kind", "append", "stage", "BACKUP_OLD",
                "packageName", "Pack", "stagingDir", ".staging-diff-abc123",
                "createdTargets", List.of("Pack/a.bms"), "ipfsRoot", ipfs.toString());
        check("append".equals(WalFaultInjectionHelper.parseJournal(JsonCodec.stringify(validAppend)).get("kind")),
                "explicit kind=append accepted for v3");

        for (Object badKind : Arrays.asList(null, "", "APPLY", "unknown", 123, true, List.of("apply"))) {
            var bad = new LinkedHashMap<String, Object>();
            bad.put("schemaVersion", 3);
            bad.put("kind", badKind);
            bad.put("stage", "STAGING");
            bad.put("packageName", "Pack");
            expectIOException("Corrupt tx.journal: unsupported kind",
                    () -> WalFaultInjectionHelper.parseJournal(JsonCodec.stringify(bad)));
        }

        // Verify WalUpdater.writeJournal emits explicit "kind": "apply".
        Path pack = Files.createDirectories(ipfs.resolve("Pack"));
        Files.writeString(pack.resolve("existing.bms"), "old");
        var updater = new WalUpdater(data, ipfs, null, next -> {
            if (next == WalUpdater.Stage.BACKUP_OLD) throw new IOException("stop at STAGING");
        });
        var state = new State();
        var rec = new State.PackageRecord();
        rec.id = "p1";
        rec.name = "Pack";
        var manifest = new ChickPkgManifest(1, "p1", "Pack", "1", "", List.of(), Map.of(), List.of());
        var plan = ThreeWayDiff.compute(rec.files, manifest.files, pack, true, true);
        expectThrows(IOException.class, "stop at STAGING",
                () -> updater.apply(state, rec, CID_A, manifest, plan, ChickPkgConfig.Seeding.none, true, null, null));
        var written = JsonCodec.parseObject(Files.readString(updater.journalFile()));
        check("apply".equals(written.get("kind")), "writeJournal emits kind=apply: " + written);
        check(updater.recoverIfNeeded() && Files.notExists(updater.journalFile()), "explicit kind=apply recovers cleanly");
    }

    // 3. WAL recovery must NOT unconditionally delete unmoved createdTargets (apply STAGING/BACKUP_OLD/MOVED_NEW and append).
    private static void testWalRecoveryPreservesUnmovedCreatedTargets(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path ipfs = Files.createDirectories(root.resolve("ipfs"));
        Path pack = Files.createDirectories(ipfs.resolve("Pack"));
        Path userFile = Files.writeString(pack.resolve("user-keep.bms"), "precious-user-file");
        Path movedFile = Files.writeString(pack.resolve("moved-new.bms"), "moved-by-tx");
        Path staging = Files.createDirectories(ipfs.resolve(".staging-Pack"));
        Path payload = Files.createDirectories(staging.resolve("payload"));
        Files.createDirectories(staging.resolve("rollback"));
        // user-keep.bms still has its staged payload file (was NEVER moved), whereas moved-new.bms does NOT (was moved).
        Files.writeString(payload.resolve("user-keep.bms"), "staged-tx-file");

        var updater = new WalUpdater(data, ipfs, null);

        // 3a. apply at STAGING: neither createdTarget is deleted.
        Files.writeString(updater.journalFile(), JsonCodec.stringifyPretty(Map.of(
                "schemaVersion", 3, "kind", "apply", "stage", "STAGING", "pending", "RECOVERY_PENDING",
                "ipfsRoot", ipfs.toString(), "packageId", "p1", "packageName", "Pack", "targetCid", CID_A,
                "backups", List.of(), "createdTargets", List.of("user-keep.bms", "moved-new.bms"))));
        check(updater.recoverIfNeeded(), "STAGING recovery ran");
        check("precious-user-file".equals(Files.readString(userFile))
                && "moved-by-tx".equals(Files.readString(movedFile)),
                "STAGING recovery preserves all unmoved createdTargets");

        // 3b. apply at BACKUP_OLD: unmoved createdTarget is preserved (even without payload file), while .orig backup is removed.
        Files.createDirectories(staging.resolve("payload"));
        Files.createDirectories(staging.resolve("rollback"));
        Files.writeString(pack.resolve("edit.bms"), "user-edit");
        Files.writeString(pack.resolve("edit.bms.orig"), "user-edit");
        Files.writeString(staging.resolve("rollback/edit.bms"), "user-edit");
        Files.writeString(updater.journalFile(), JsonCodec.stringifyPretty(Map.of(
                "schemaVersion", 3, "kind", "apply", "stage", "BACKUP_OLD", "pending", "RECOVERY_PENDING",
                "ipfsRoot", ipfs.toString(), "packageId", "p1", "packageName", "Pack", "targetCid", CID_A,
                "backups", List.of("edit.bms"), "createdTargets", List.of("user-keep.bms", "edit.bms.orig"))));
        check(updater.recoverIfNeeded(), "BACKUP_OLD recovery ran");
        check("precious-user-file".equals(Files.readString(userFile))
                && Files.notExists(pack.resolve("edit.bms.orig"))
                && "user-edit".equals(Files.readString(pack.resolve("edit.bms"))),
                "BACKUP_OLD recovery preserves unmoved createdTarget and cleans up .orig backup");

        // 3c. apply at MOVED_NEW: unmoved target (payload still staged) is preserved; moved target (payload gone) is deleted.
        Files.createDirectories(staging.resolve("payload"));
        Files.createDirectories(staging.resolve("rollback"));
        Files.writeString(staging.resolve("payload/user-keep.bms"), "staged-tx-file");
        Files.writeString(updater.journalFile(), JsonCodec.stringifyPretty(Map.of(
                "schemaVersion", 3, "kind", "apply", "stage", "MOVED_NEW", "pending", "RECOVERY_PENDING",
                "ipfsRoot", ipfs.toString(), "packageId", "p1", "packageName", "Pack", "targetCid", CID_A,
                "backups", List.of(), "createdTargets", List.of("user-keep.bms", "moved-new.bms"))));
        check(updater.recoverIfNeeded(), "MOVED_NEW recovery ran");
        check("precious-user-file".equals(Files.readString(userFile))
                && Files.notExists(movedFile),
                "MOVED_NEW recovery preserves unmoved target and deletes moved target");

        // 3d. append at MOVED_NEW: unmoved createdTarget (payload/Pack/user-keep.bms still present) is preserved,
        //     while moved target (payload/Pack/moved-append.bms gone) is deleted.
        Path movedAppend = Files.writeString(pack.resolve("moved-append.bms"), "moved-append");
        Path appendStaging = Files.createDirectories(ipfs.resolve(".staging-diff-unmoved1"));
        Files.createDirectories(appendStaging.resolve("payload/Pack"));
        Files.writeString(appendStaging.resolve("payload/Pack/user-keep.bms"), "staged-append");
        Files.writeString(updater.journalFile(), JsonCodec.stringifyPretty(Map.of(
                "schemaVersion", 3, "kind", "append", "stage", "MOVED_NEW", "pending", "RECOVERY_PENDING",
                "ipfsRoot", ipfs.toString(), "packageName", "Pack", "stagingDir", ".staging-diff-unmoved1",
                "createdTargets", List.of("Pack/user-keep.bms", "Pack/moved-append.bms"),
                "createdDirs", List.of(), "origBackups", List.of())));
        check(updater.recoverIfNeeded(), "append MOVED_NEW recovery ran");
        check("precious-user-file".equals(Files.readString(userFile))
                && Files.notExists(movedAppend),
                "append MOVED_NEW recovery preserves unmoved target and deletes moved target");

        // 3e. P1-2: Absent tracked file (planned as DOWNLOAD_UPDATE in createdTargets) reappearing before MOVED_NEW
        //     must abort with "Target appeared during staging" and recovery must preserve the reappeared file.
        try (var node = new OpKubo()) {
            String v2Body = "#TITLE UpstreamV2\n";
            node.bodies.put(CID_B + "/deleted-tracked.bms", v2Body);
            Path toctouData = Files.createDirectories(root.resolve("toctou-data"));
            Path toctouIpfs = Files.createDirectories(root.resolve("toctou-ipfs"));
            Path toctouPack = Files.createDirectories(toctouIpfs.resolve("Pack"));
            var st = new State();
            var rec = new State.PackageRecord();
            rec.id = "p1";
            rec.name = "Pack";
            rec.lastCid = CID_A;
            rec.files.put("deleted-tracked.bms", new State.ManagedFile(
                    sha256("#TITLE V1\n"), 10, ChickPkgManifest.Category.CHART, false,
                    ChickPkgConfig.FileState.MANAGED, CID_A));
            st.packages.put(rec.id, rec);
            st.save(toctouData);
            var m2 = new ChickPkgManifest(1, "p1", "Pack", "2", "", List.of(),
                    Map.of("deleted-tracked.bms", new ChickPkgManifest.FileEntry("deleted-tracked.bms",
                            v2Body.length(), sha256(v2Body), ChickPkgManifest.Category.CHART, false)),
                    List.of());
            // File is absent locally -> ThreeWayDiff plans DOWNLOAD_UPDATE, and commit puts it in createdTargets.
            var plan = ThreeWayDiff.compute(rec.files, m2.files, toctouPack, true, true);
            check(plan.actions().get(0).kind() == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE,
                    "absent tracked file planned as DOWNLOAD_UPDATE");
            Path reappeared = toctouPack.resolve("deleted-tracked.bms");
            try (var kubo = new KuboClient(URI.create(node.endpoint()), "")) {
                var guardUpdater = new WalUpdater(toctouData, toctouIpfs, kubo, next -> {
                    if (next == WalUpdater.Stage.MOVED_NEW) Files.writeString(reappeared, "user-recreated");
                });
                expectIOException("Target appeared during staging", () ->
                        guardUpdater.apply(st, rec, CID_B, m2, plan, ChickPkgConfig.Seeding.none, true, null, null));
                check(guardUpdater.recoverIfNeeded() && "user-recreated".equals(Files.readString(reappeared)),
                        "DOWNLOAD_UPDATE in createdTargets aborts on reappearance and recovery preserves user file");
            }
        }
    }

    // 4. Legacy pin quarantine (when Kubo /id is unsupported) preserves resolved leaf CIDs in resolvedPins
    //    so subsequent unpin/GC of unrelated packages is not blocked even if the quarantined root is unreachable.
    private static void testLegacyPinQuarantinePreservesResolvedLeafCids(Path root) throws Exception {
        try (var node = new OpKubo()) {
            Path data = Files.createDirectories(root.resolve("data"));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.seeding = ChickPkgConfig.Seeding.installed_only;
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack", "Pack", CID_A, true));
            cfg.save(data);

            String chart = "#TITLE LegacyLeaf\n";
            String meta = "schema=1\nid='pack'\nname='Pack'\nversion='2026-1-1'\n";
            String indexJson = new ChickPkgIndex(1, "pack", "2026-1-1", "pack",
                    List.of(new ChickPkgIndex.ChartEntry("song/a.bms", md5(chart), sha256(chart), List.of(), List.of())),
                    List.of(new ChickPkgIndex.FileEntry("chick-pkg.toml", meta.length(), sha256(meta),
                                    ChickPkgManifest.Category.OTHER, false),
                            new ChickPkgIndex.FileEntry("song/a.bms", chart.length(), sha256(chart),
                                    ChickPkgManifest.Category.CHART, false)),
                    PackageSigner.SabunBinding.EMPTY, List.of(), null).toJson();
            node.ls.put(CID_A, List.of(
                    Map.of("Name", "chick-pkg.toml", "Hash", CID_C, "Type", 2, "Size", meta.length()),
                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", CID_C, "Type", 2, "Size", indexJson.length()),
                    Map.of("Name", "song", "Hash", CID_D, "Type", 1, "Size", 0)));
            node.bodies.put(CID_A + "/chick-pkg.toml", meta);
            node.bodies.put(CID_A + "/" + ChickPkgIndex.FILE_NAME, indexJson);
            node.bodies.put(CID_A + "/song/a.bms", chart);

            // Simulate Kubo without /id (404) and pin/add returning resolved leaf/dir CIDs for each path.
            var idSupported = new AtomicBoolean(false);
            node.hooks.put("id", (ex, q) -> {
                if (idSupported.get()) return false;
                byte[] b = "404 page not found".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(404, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return true;
            });
            node.hooks.put("pin/add", (ex, q) -> {
                String arg = q.get("arg").get(0);
                String resolved = arg.equals(CID_A) ? CID_A
                        : arg.endsWith("/chick-pkg.toml") ? CID_C
                        : arg.endsWith("/song") ? CID_D
                        : CID_E;
                node.pins.put(resolved, "false".equals(q.get("recursive").get(0)) ? "direct" : "recursive");
                sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(resolved))));
                return true;
            });

            var svc = new PackageService(data, root);
            svc.syncSubscriptions("pack", null, null);

            var reloaded = State.load(data);
            var legacy = reloaded.legacyUnattributed.get("pack");
            check(legacy != null
                    && CID_E.equals(legacy.resolvedPins.get(CID_A + "/song/a.bms"))
                    && CID_D.equals(legacy.resolvedPins.get(CID_A + "/song"))
                    && CID_C.equals(legacy.resolvedPins.get(CID_A + "/chick-pkg.toml")),
                    "legacy quarantine preserved resolved leaf/dir CIDs across state reload: "
                            + (legacy == null ? "null" : legacy.resolvedPins));

            // Now /id works again, the old root path cannot be resolved via Kubo, and another package unpins CID_B.
            idSupported.set(true);
            node.hooks.remove("pin/add");
            var otherPins = new State.PeerPinRecord();
            otherPins.pinnedCid = CID_B;
            otherPins.resolvedPins.put(CID_B, CID_B);
            reloaded.peerState(node.peerId).packages.put("other", otherPins);
            reloaded.save(data);
            node.pins.put(CID_B, "recursive");

            var unpin = svc.unpinSubscription("other");
            check(unpin.ownershipReleased() && !node.pins.containsKey(CID_B),
                    "resolved legacy leaf CIDs do not block unpin/GC of unrelated package: " + unpin);
            // Quarantined leaf CID remains protected from raw unpin.
            expectThrows(PackageService.PolicyRefusedException.class, "quarantined leaf CID stays protected",
                    () -> svc.unpinRawCid(CID_E));
        }
    }

    // 5. State.loadSnapshot validates ManagedFile.sourceCid fail-closed.
    private static void testStateLoadValidatesManagedFileSourceCid(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path stateFile = data.resolve("state.json");

        // Reject non-string and invalid CID strings fail-closed.
        for (Object badCid : List.of(123, true, List.of(CID_A), "not-a-cid", "   ", " " + CID_A + " ",
                "Qmshort", "b" + "a".repeat(20))) {
            var fileEntry = new LinkedHashMap<String, Object>();
            fileEntry.put("sha256", "a".repeat(64));
            fileEntry.put("fileSize", 10);
            fileEntry.put("category", "chart");
            fileEntry.put("preserve", false);
            fileEntry.put("state", "MANAGED");
            fileEntry.put("sourceCid", badCid);
            var doc = Map.of("schemaVersion", 2, "packages", Map.of("p1", Map.of(
                    "id", "p1", "name", "Pack", "lastCid", CID_A, "files", Map.of("s/a.bms", fileEntry))));
            Files.writeString(stateFile, JsonCodec.stringifyPretty(doc));
            expectIOException("ManagedFile.sourceCid", () -> State.load(data));
        }

        // Accept valid CIDv1, valid CIDv0, empty string, null, and omitted sourceCid.
        String cidV0 = "QmYwAPJzv5CZsnA625s3Xf2nemtYgPpHdWEz79ojWnPbdG";
        var files = new LinkedHashMap<String, Object>();
        files.put("s/v1.bms", Map.of("sha256", "a".repeat(64), "fileSize", 10, "category", "chart",
                "preserve", false, "state", "MANAGED", "sourceCid", CID_A));
        files.put("s/v0.bms", Map.of("sha256", "b".repeat(64), "fileSize", 10, "category", "chart",
                "preserve", false, "state", "MANAGED", "sourceCid", cidV0));
        files.put("s/empty.bms", Map.of("sha256", "c".repeat(64), "fileSize", 10, "category", "chart",
                "preserve", false, "state", "MANAGED", "sourceCid", ""));
        files.put("s/omitted.bms", Map.of("sha256", "d".repeat(64), "fileSize", 10, "category", "chart",
                "preserve", false, "state", "MANAGED"));
        var nullSource = new LinkedHashMap<String, Object>();
        nullSource.put("sha256", "e".repeat(64));
        nullSource.put("fileSize", 10);
        nullSource.put("category", "chart");
        nullSource.put("preserve", false);
        nullSource.put("state", "MANAGED");
        nullSource.put("sourceCid", null);
        files.put("s/null.bms", nullSource);
        Files.writeString(stateFile, JsonCodec.stringifyPretty(Map.of("schemaVersion", 2, "packages", Map.of("p1",
                Map.of("id", "p1", "name", "Pack", "lastCid", CID_A, "files", files)))));
        var loaded = State.load(data).packages.get("p1");
        check(CID_A.equals(loaded.files.get("s/v1.bms").sourceCid())
                && cidV0.equals(loaded.files.get("s/v0.bms").sourceCid())
                && loaded.files.get("s/empty.bms").sourceCid().isEmpty()
                && loaded.files.get("s/null.bms").sourceCid().isEmpty()
                && loaded.files.get("s/omitted.bms").sourceCid().isEmpty(),
                "valid/empty/null/omitted sourceCid load cleanly");
    }

    // 6. Offline fallback sets stale=true ONLY on IPNS/DNSLink name resolution failure;
    //    never for fixed-CID snapshot or post-resolve Kubo transport failures.
    private static void testOfflineFallbackStaleScope(Path root) throws Exception {
        try (var node = new OpKubo()) {
            Path data = Files.createDirectories(root.resolve("data"));
            Path keys = Files.createDirectories(root.resolve("keys"));
            var pubKey = ChickPkgKeyStore.generateKey(keys, "Author", KeyScope.publisher);
            var pkgKey = ChickPkgKeyStore.generateKey(keys, "Ptr", KeyScope.package_scope);

            // Build signed package for IPNS subscription and unsigned/signed package for snapshot.
            Path srcIpns = Files.createDirectories(root.resolve("src-ipns"));
            Files.writeString(srcIpns.resolve(ChickPkgToml.FILE_NAME),
                    "schema=1\nid='ipns-sub'\nname='IpnsSub'\nversion='2026-1-1'\n");
            Files.writeString(srcIpns.resolve("a.bms"), "#TITLE Ipns\n");
            Files.writeString(srcIpns.resolve(ChickPkgIndex.FILE_NAME),
                    ChickPkgIndex.fromScan(BgaClassifier.scanLocalPackage(srcIpns, keys), srcIpns).toJson());
            LocalPackageSigner.signLocalPackage(srcIpns, keys, pubKey, 1_700_000_000_000L, pkgKey.ipnsId());
            serveDir(node, CID_A, srcIpns);

            Path srcSnap = Files.createDirectories(root.resolve("src-snap"));
            consumerPack(srcSnap, "snap-sub", CID_B, "", Map.of("b.bms", "#TITLE Snap\n"),
                    pubKey, keys, node.bodies, node.ls);

            var resolveFails = new AtomicBoolean(false);
            var lsFails = new AtomicBoolean(false);
            node.hooks.put("name/resolve", (ex, q) -> {
                if (resolveFails.get()) {
                    ex.close();
                    return true;
                }
                sendText(ex, 200, JsonCodec.stringify(Map.of("Path", "/ipfs/" + CID_A)));
                return true;
            });
            node.hooks.put("ls", (ex, q) -> {
                if (!lsFails.get()) return false;
                throw new IOException("connection refused");
            });

            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("ipns-sub", "IpnsSub", "ipns://" + pkgKey.ipnsId(),
                    true, ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.index_only));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("snap-sub", "SnapSub", CID_B,
                    true, ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.index_only));
            cfg.save(data);

            var svc = new PackageService(data, root);
            svc.syncSubscriptions(null, null, null);
            var initial = State.load(data);
            long ipnsResolvedAt = initial.packages.get("ipns-sub").resolvedAtEpochMs;
            long snapResolvedAt = initial.packages.get("snap-sub").resolvedAtEpochMs;
            check(!initial.packages.get("ipns-sub").stale && !initial.packages.get("snap-sub").stale,
                    "initial sync clears stale");

            // 6a. Post-resolve Kubo transport failure (ls fails after name/resolve succeeded): stale MUST stay false!
            lsFails.set(true);
            var ipnsPostResolve = svc.syncSubscriptions("ipns-sub", null, null).get(0);
            check(ipnsPostResolve.upToDate() && CID_A.equals(ipnsPostResolve.resolvedCid()),
                    "post-resolve transport fallback keeps cached CID");
            check(!State.load(data).packages.get("ipns-sub").stale
                    && !PackageIndexStore.loadIndex(data, "ipns-sub").orElseThrow().stale()
                    && State.load(data).packages.get("ipns-sub").resolvedAtEpochMs == ipnsResolvedAt,
                    "post-resolve transport failure leaves stale=false and resolvedAtEpochMs unchanged");

            // 6b. Fixed-CID snapshot connectivity failure: stale MUST stay false!
            var snapOffline = svc.syncSubscriptions("snap-sub", null, null).get(0);
            check(snapOffline.upToDate() && CID_B.equals(snapOffline.resolvedCid()),
                    "snapshot offline fallback keeps cached CID");
            check(!State.load(data).packages.get("snap-sub").stale
                    && !PackageIndexStore.loadIndex(data, "snap-sub").orElseThrow().stale()
                    && State.load(data).packages.get("snap-sub").resolvedAtEpochMs == snapResolvedAt,
                    "snapshot failure never sets stale=true");

            // 6c. IPNS name/resolve failure: stale MUST become true in both state.json and indexes/<id>.json!
            lsFails.set(false);
            resolveFails.set(true);
            var ipnsResolveFail = svc.syncSubscriptions("ipns-sub", null, null).get(0);
            check(ipnsResolveFail.upToDate() && CID_A.equals(ipnsResolveFail.resolvedCid()),
                    "name/resolve fallback keeps cached CID");
            check(State.load(data).packages.get("ipns-sub").stale
                    && PackageIndexStore.loadIndex(data, "ipns-sub").orElseThrow().stale()
                    && State.load(data).packages.get("ipns-sub").resolvedAtEpochMs == ipnsResolvedAt,
                    "name/resolve failure marks stale=true in state.json and index without changing resolvedAtEpochMs");
            var lookup = ChartDownloadService.readOnly(data, root);
            check(lookup.resolveReadOnly(sha256("#TITLE Ipns\n"), null, false).candidates().stream()
                    .anyMatch(c -> "ipns-sub".equals(c.packageId()) && c.stale()),
                    "lookup reports stale=true for IPNS resolution failure");
            check(lookup.resolveReadOnly(sha256("#TITLE Snap\n"), null, false).candidates().stream()
                    .anyMatch(c -> "snap-sub".equals(c.packageId()) && !c.stale()),
                    "lookup reports stale=false for fixed-CID snapshot");

            // 6d. P1-1: Truncated JSON index (Gson EOFException wrapped in IllegalArgumentException) MUST propagate
            //     as a schema/parse error and NEVER fall back as a connectivity failure!
            resolveFails.set(false);
            lsFails.set(false);
            String origIndexBody = node.bodies.get(CID_A + "/" + ChickPkgIndex.FILE_NAME);
            node.bodies.put(CID_A + "/" + ChickPkgIndex.FILE_NAME, "{\"schemaVersion\":1,\"id\":");
            expectThrows(IOException.class, "truncated chick-pkg-index.json must propagate, not offline fallback",
                    () -> svc.syncSubscriptions("ipns-sub", null, null));
            node.bodies.put(CID_A + "/" + ChickPkgIndex.FILE_NAME, origIndexBody);
        }
    }

    private static void serveDir(OpKubo node, String cid, Path dir) throws IOException {
        var links = new ArrayList<Map<String, Object>>();
        try (var list = Files.list(dir)) {
            for (Path p : list.sorted().toList()) {
                links.add(Map.of("Name", p.getFileName().toString(), "Type", Files.isDirectory(p) ? 1 : 2, "Hash", cid));
            }
        }
        node.ls.put(cid, links);
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                node.bodies.put(cid + "/" + dir.relativize(p).toString().replace('\\', '/'), Files.readString(p));
            }
        }
    }

    // 7. ChickPkgConfig gracefully falls back on wrong-typed [ui] or [ui].locale instead of aborting load,
    //    and preserves the raw content when another section is rewritten.
    private static void testConfigUiWrongTypeFallback(Path root) throws Exception {
        Files.createDirectories(root);
        // Top-level scalar ui entries MUST appear before any [table] header in TOML.
        List<String> cases = List.of(
                "# keep-comment\nui = \"en\"\n[policy]\ninclude_bga = true\n",
                "# keep-comment\nui = 123\n[policy]\ninclude_bga = true\n",
                "# keep-comment\n[policy]\ninclude_bga = true\n[ui]\nlocale = 123\n",
                "# keep-comment\n[policy]\ninclude_bga = true\n[ui]\nlocale = true\n");
        List<String> markers = List.of("ui = \"en\"", "ui = 123", "locale = 123", "locale = true");
        for (int i = 0; i < cases.size(); i++) {
            String content = cases.get(i);
            String marker = markers.get(i);
            Path data = Files.createTempDirectory(root, "ui-case-");
            Path cfgFile = data.resolve("config.toml");
            Files.writeString(cfgFile, content);

            ChickPkgConfig loaded = ChickPkgConfig.load(data);
            check(ChickPkgConfig.UI_LOCALE_AUTO.equals(loaded.uiLocale) && loaded.includeBga,
                    "wrong-typed ui falls back to auto without aborting load: " + marker);

            // Updating another section ([policy]) succeeds and preserves the raw [ui] text verbatim.
            ChickPkgConfig.update(data, c -> c.includeBga = false);
            String afterPolicySave = Files.readString(cfgFile);
            check(!ChickPkgConfig.load(data).includeBga
                    && afterPolicySave.contains("# keep-comment")
                    && afterPolicySave.contains(marker),
                    "rewriting [policy] preserves raw wrong-typed [ui]: " + afterPolicySave);

            // Explicitly setting a valid locale replaces the wrong-typed [ui] cleanly.
            var replaceMap = new LinkedHashMap<>(ChickPkgConfig.load(data).toMap(null));
            replaceMap.put("ui", Map.of("locale", "ja"));
            ChickPkgConfig.replace(data, replaceMap);
            check("ja".equals(ChickPkgConfig.load(data).uiLocale),
                    "explicit locale update replaces wrong-typed [ui]");
        }
    }
}
