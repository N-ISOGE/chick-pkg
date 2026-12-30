package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.pkg.ChickPkgConfig.State;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static chickpkg.ChickPkgTestSuite.*;

final class ChickPkgJournalCliTest {
    private static final String CID = "b" + "a".repeat(58);

    static void runAll() throws Exception {
        Path root = Files.createTempDirectory("package-regression");
        try (var node = new OpKubo()) {
            journals(root.resolve("wal"), node);
            generations(root.resolve("downloads"), node);
            pins(root.resolve("pins"), node);
            cli(root.resolve("cli"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static PackageService service(Path data, OpKubo node) throws Exception {
        var cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = node.endpoint();
        cfg.seeding = ChickPkgConfig.Seeding.none;
        cfg.save(data);
        return new PackageService(data, data);
    }

    private static void journals(Path data, OpKubo node) throws Exception {
        var svc = service(data, node);
        var updater = new WalUpdater(data, data.resolve("ipfs"), null);
        Path journal = updater.journalFile();
        var tx = new LinkedHashMap<String, Object>();
        tx.put("schemaVersion", 3);
        tx.put("stage", "STAGING");
        tx.put("packageId", "pending");
        for (Object name : Arrays.asList(null, "", "   ", "../escape", 42)) {
            if (name != null) tx.put("packageName", name);
            String raw = JsonCodec.stringify(tx);
            Files.writeString(journal, raw);
            expectIOException("Corrupt tx.journal", updater::recoverIfNeeded);
            expectIOException("Corrupt tx.journal", () -> State.load(data));
            expectIOException("Corrupt tx.journal", () -> svc.acknowledgePeer(node.peerId));
            expectIOException("Corrupt tx.journal", () -> svc.unpinSubscription("missing"));
            check(node.calls.isEmpty(), "blocked before Kubo");
            Path moved = PackageService.quarantineCorruptJournal(data);
            check(Files.notExists(journal) && Files.readString(moved).equals(raw), "preserve corrupt journal");
        }
        // A discarded State.load would fail on the snapshot before reaching the journal.
        Path snapshot = data.resolve("state.json");
        Files.writeString(snapshot, "{");
        Files.writeString(journal, JsonCodec.stringify(tx));
        expectIOException("Corrupt tx.journal", () -> svc.acknowledgePeer(node.peerId));
        check(Files.readString(snapshot).equals("{"), "blocked writer leaves raw state untouched");
        Files.delete(snapshot);
        tx.put("packageName", "Pack");
        tx.put("ipfsRoot", data.resolve("old-root").toString());
        String raw = JsonCodec.stringify(tx);
        Files.writeString(journal, raw);
        expectIOException("Restore previous ipfs_root", updater::recoverIfNeeded);
        expectIOException("Refusing to quarantine valid", () -> PackageService.quarantineCorruptJournal(data));
        check(State.load(data).packages.containsKey("pending"), "overlay visible to readers");
        svc.acknowledgePeer(node.peerId);
        var saved = JsonCodec.parseObject(Files.readString(snapshot));
        check(node.peerId.equals(saved.get("lastActivePeerId")) && !JsonCodec.asObject(saved, "packages").containsKey("pending")
                && raw.equals(Files.readString(journal)), "writer saves only the snapshot");
        Files.deleteIfExists(journal);

        // Existing package record must stay intact when corrupt backups, createdTargets, or prevRecord are rejected.
        var existingState = new State();
        var existingRec = new State.PackageRecord();
        existingRec.id = "pending";
        existingRec.name = "Pack";
        existingRec.lastCid = CID;
        existingState.packages.put("pending", existingRec);
        existingState.save(data);

        List<Map<String, Object>> corruptPayloadVariants = new ArrayList<>();
        for (Object badList : Arrays.asList("not-a-list", 42, Map.of("a", "b"), List.of(123),
                List.of("../escape.bms"), List.of("/abs/path.bms"), List.of("a/../../escape.bms"))) {
            var badBackups = new LinkedHashMap<String, Object>();
            badBackups.put("schemaVersion", 3);
            badBackups.put("stage", "MOVED_NEW");
            badBackups.put("packageId", "pending");
            badBackups.put("packageName", "Pack");
            badBackups.put("backups", badList);
            corruptPayloadVariants.add(badBackups);

            var badCreated = new LinkedHashMap<String, Object>();
            badCreated.put("schemaVersion", 3);
            badCreated.put("stage", "MOVED_NEW");
            badCreated.put("packageId", "pending");
            badCreated.put("packageName", "Pack");
            badCreated.put("createdTargets", badList);
            corruptPayloadVariants.add(badCreated);
        }
        for (Object badPrev : Arrays.asList("bad", 99, List.of(), true)) {
            var badPrevTx = new LinkedHashMap<String, Object>();
            badPrevTx.put("schemaVersion", 3);
            badPrevTx.put("stage", "MOVED_NEW");
            badPrevTx.put("packageId", "pending");
            badPrevTx.put("packageName", "Pack");
            badPrevTx.put("prevRecord", badPrev);
            corruptPayloadVariants.add(badPrevTx);
        }
        // Corrupt append journals must also fail closed and be quarantinable.
        var badKind = new LinkedHashMap<String, Object>();
        badKind.put("schemaVersion", 3);
        badKind.put("kind", "unknown");
        badKind.put("stage", "MOVED_NEW");
        corruptPayloadVariants.add(badKind);

        for (Object badStaging : Arrays.asList("", "Pack", "../escape", ".staging-diff-a/b", 7)) {
            var badAppend = new LinkedHashMap<String, Object>();
            badAppend.put("schemaVersion", 3);
            badAppend.put("kind", "append");
            badAppend.put("stage", "MOVED_NEW");
            badAppend.put("stagingDir", badStaging);
            corruptPayloadVariants.add(badAppend);
        }
        var badAppendOrig = new LinkedHashMap<String, Object>();
        badAppendOrig.put("schemaVersion", 3);
        badAppendOrig.put("kind", "append");
        badAppendOrig.put("stage", "MOVED_NEW");
        badAppendOrig.put("stagingDir", ".staging-diff-123");
        badAppendOrig.put("origBackups", List.of(Map.of("target", "../escape.bms", "backup", "base/a.orig")));
        corruptPayloadVariants.add(badAppendOrig);

        node.calls.clear();
        for (var badTx : corruptPayloadVariants) {
            String badRaw = JsonCodec.stringify(badTx);
            Files.writeString(journal, badRaw);
            expectIOException("Corrupt tx.journal", updater::recoverIfNeeded);
            expectIOException("Corrupt tx.journal", () -> State.load(data));
            expectIOException("Corrupt tx.journal", () -> svc.acknowledgePeer(node.peerId));
            expectIOException("Corrupt tx.journal", () -> svc.unpinSubscription("missing"));
            check(node.calls.isEmpty(), "corrupt payload blocked before Kubo");
            Path moved = PackageService.quarantineCorruptJournal(data);
            check(Files.notExists(journal) && Files.readString(moved).equals(badRaw), "quarantine corrupt payload");
            check(CID.equals(State.load(data).packages.get("pending").lastCid),
                    "existing package record preserved after corrupt journal");
        }

        // Valid journals with null backups/createdTargets/prevRecord and valid append journals refuse quarantine.
        var nullFieldsTx = new LinkedHashMap<String, Object>();
        nullFieldsTx.put("schemaVersion", 3);
        nullFieldsTx.put("stage", "ROLLED_BACK");
        nullFieldsTx.put("packageId", "pending");
        nullFieldsTx.put("packageName", "Pack");
        nullFieldsTx.put("backups", null);
        nullFieldsTx.put("createdTargets", null);
        nullFieldsTx.put("prevRecord", null);
        Files.writeString(journal, JsonCodec.stringify(nullFieldsTx));
        expectIOException("Refusing to quarantine valid", () -> PackageService.quarantineCorruptJournal(data));
        check(State.load(data).packages.get("pending").lifecycle == ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING,
                "null fields valid ROLLED_BACK journal accepted");
        Files.deleteIfExists(journal);

        var validAppend = new LinkedHashMap<String, Object>();
        validAppend.put("schemaVersion", 3);
        validAppend.put("kind", "append");
        validAppend.put("stage", "MOVED_NEW");
        validAppend.put("ipfsRoot", data.resolve("old-root").toString());
        validAppend.put("stagingDir", ".staging-diff-valid");
        validAppend.put("createdTargets", List.of("Pack/diff.bms"));
        validAppend.put("createdDirs", List.of("Pack/sub"));
        validAppend.put("origBackups", List.of(Map.of("target", "Pack/a.bms", "backup", "Pack/a.bms.orig")));
        Files.writeString(journal, JsonCodec.stringify(validAppend));
        expectIOException("Restore previous ipfs_root", updater::recoverIfNeeded);
        expectIOException("Refusing to quarantine valid", () -> PackageService.quarantineCorruptJournal(data));
        var loadedWithAppend = State.load(data);
        check(loadedWithAppend.packages.size() == 1 && loadedWithAppend.packages.containsKey("pending"),
                "valid append journal does not synthesize package record");
        Files.deleteIfExists(journal);
    }

    private static void generations(Path data, OpKubo node) throws Exception {
        var svc = service(data, node);
        Path keys = data.resolve("author");
        var signer = ChickPkgKeyStore.generateKey(keys, "signer", KeyScope.publisher);
        var pack = consumerPack(data.resolve("source"), "sample", CID, "", Map.of("song.bms", "#TITLE Song\n"),
                signer, keys, node.bodies, node.ls);
        String id = "cid-" + CID.substring(0, 16);
        expectIOException("did not contain requested chart hash", () ->
                svc.downloadByRequest("0".repeat(64), null, CID, null, null, null, null));
        check(PackageIndexStore.loadIndex(data, id).isEmpty() && PackageIndexStore.loadSignature(data, id).isEmpty(),
                "failed staging publishes no generation");
        var chart = pack.index().charts().get(0);
        var installed = svc.downloadByRequest(chart.sha256(), null, CID, null, null, null, null);
        node.calls.clear();
        var verification = svc.verifyOffline(id, PackageService.OfflineVerifyMode.FULL);
        check(verification.status() == PackageService.OfflineVerifyStatus.PASS && node.calls.isEmpty(),
                "direct signed install verifies offline: " + verification);
        var stored = PackageIndexStore.loadIndex(data, id).orElseThrow();
        check(stored.index().equals(pack.index()) && stored.signed() && CID.equals(stored.rootCid()), "stored index round trip");

        String diffCid = "b" + "b".repeat(58);
        var diff = consumerPack(data.resolve("extra"), "diff", diffCid, "", Map.of("diff.bms", "#TITLE Extra\n"),
                signer, keys, node.bodies, node.ls);
        svc.downloadByRequest(diff.index().charts().get(0).sha256(), null, null, diffCid,
                List.of(PackageService.md5OfFile(installed.matchedCharts().get(0))), null, null);
        for (String folder : List.of("indexes", "signatures")) {
            try (var entries = Files.list(data.resolve(folder))) {
                check(entries.toList().equals(List.of(data.resolve(folder).resolve(id + ".json"))), "no append " + folder);
            }
        }
        check(stored.equals(PackageIndexStore.loadIndex(data, id).orElseThrow()), "append preserves base index");
        Path path = data.resolve("indexes").resolve(id + ".json");
        var json = JsonCodec.parseObject(Files.readString(path));
        var index = JsonCodec.asObject(json, "index");
        for (Object invalid : List.of(1.0, "1", true)) {
            index.put("schemaVersion", invalid);
            Files.writeString(path, JsonCodec.stringify(json));
            expectIOException("index schema", () -> PackageIndexStore.loadIndex(data, id));
        }
        index.put("schemaVersion", 1);
        index.put("files", Map.of());
        Files.writeString(path, JsonCodec.stringify(json));
        expectIOException("Invalid index list", () -> PackageIndexStore.loadIndex(data, id));
    }

    private static void pins(Path data, OpKubo node) throws Exception {
        var svc = service(data, node);
        var state = new State();
        var peer = state.peerState(node.peerId);
        var target = new State.PeerPinRecord();
        peer.packages.put("target", target);
        var other = new State.PeerPinRecord();
        peer.published.put("target", other);
        String shared = "b" + "c".repeat(58);
        String legacy = "b" + "d".repeat(58);
        String unique = "b" + "e".repeat(58);
        other.pinnedCid = CID;
        other.resolvedPins.put("another/path", shared);
        state.legacyUnattributed.put("old", new State.LegacyPinRecord(legacy, List.of("old/path")));
        target.pinnedCid = CID;
        for (int i = 0; i < 256; i++) {
            String path = CID + "/file" + i;
            target.directPins.add(path);
            target.resolvedPins.put(path, i < 2 ? unique : i % 2 == 0 ? legacy : shared);
        }
        target.directPins.add("old/path");
        target.resolvedPins.put("old/path", "b" + "f".repeat(58));
        state.save(data);
        node.calls.clear();
        node.pins.put(unique, "recursive");
        var result = svc.unpinSubscription("target");
        check(result.ownershipReleased() && "SHARED".equals(result.seedingState()), "release only this owner");
        check(node.callsOf("pin/ls").equals(List.of("pin/ls " + unique)) && node.callsOf("pin/rm").size() == 1
                && !node.pins.containsKey(unique), "shared pins protected and equivalent probes coalesced: " + node.calls);
    }

    private static void cli(Path data) throws Exception {
        Path dir = Files.createDirectories(data.resolve("sample"));
        Path file = dir.resolve(ChickPkgToml.FILE_NAME);
        Files.writeString(file, "schema=1\nid='sample'\nname='Sample'\nversion='2026-1-1'\nabsorb_nested=true\n");
        var meta = new HashMap<>(Main.readMetadata(dir));
        meta.remove("absorb_nested");
        meta.put("name", "Updated");
        invoke(data, 0, JsonCodec.stringify(meta), "--cli", "meta-save", "--dir", dir.toString());
        var updated = Main.readMetadata(dir);
        check("Updated".equals(updated.get("name")) && Boolean.TRUE.equals(updated.get("absorb_nested")),
                "current hash permits save and preserves absorb_nested");
        String saved = Files.readString(file);
        meta.put("name", "Stale");
        var stale = invoke(data, 1, JsonCodec.stringify(meta), "--cli", "meta-save", "--dir", dir.toString());
        check("Metadata changed since it was loaded".equals(stale.get("error")) && saved.equals(Files.readString(file)),
                "stale source_sha256 rejected without absorb_nested");
        invoke(data, 1, "", "--cli", "status", "--verify-hashes");
        invoke(data, 1, "", "--cli", "status", "--id", "unused");
        invoke(data, 1, "", "--cli", "lookup", "--dir", dir.toString());
        check(invoke(data, 1, "", "--cli", "publish", "--dir", dir.toString(), "--key", "test", "--ipns-key", "ptr")
                .get("error").toString().contains("requires --ipns"), "publish rejects unused pointer");
        check(invoke(data, 1, "", "--cli", "inspect", "--address", " ", "--id", "missing")
                .get("error").toString().contains("Unknown subscription"), "blank address falls back to id");
        check(invoke(data, 1, "", "--cli", "inspect", "--id", "없는패키지")
                .get("error").toString().contains("없는패키지"), "UTF-8 error message");
        invoke(data, 2, "", "--cli", "inspect", "--address", "--id");
        invoke(data, 2, "", "--stdio", "--game-dir");
        invoke(data, 2, "", "--unknown", "--stdio");
        invoke(data, 1, "", "--stdio", "--verify-hashes");
    }

    private static Map<String, Object> invoke(Path data, int exit, String input, String... args) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(), "--data-dir", data.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.UTF_8));
        }
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean stdio = command.contains("--stdio");
        check(process.waitFor() == exit && (!stdio || stdout.isEmpty()), command + " stdout=" + stdout + " stderr=" + stderr);
        String line = stdio ? stderr : stdout;
        check(line.endsWith("\n") && !line.contains("\r") && line.indexOf('\n') == line.length() - 1, "single LF: " + line);
        var result = JsonCodec.parseObject(line);
        check(Boolean.valueOf(exit == 0).equals(result.get("ok")), "exit and ok agree");
        return result;
    }
}
