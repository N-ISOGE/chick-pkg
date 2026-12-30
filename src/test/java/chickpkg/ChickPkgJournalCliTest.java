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
            legacyPathPinProtection(root.resolve("legacy-pins"), node);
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
        String legacyPathCid = "b" + "f".repeat(58);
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
        target.resolvedPins.put("old/path", legacyPathCid);
        state.save(data);
        node.calls.clear();
        node.pins.put(unique, "recursive");
        node.hooks.put("pin/ls", (ex, q) -> {
            List<String> args = q.getOrDefault("arg", List.of());
            if (args.equals(List.of("old/path"))) {
                replyJson(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(legacyPathCid, Map.of("Type", "recursive")))));
                return true;
            }
            return false;
        });
        try {
            var result = svc.unpinSubscription("target");
            check(result.ownershipReleased() && "SHARED".equals(result.seedingState()), "release only this owner");
            check(node.callsOf("pin/ls").equals(List.of("pin/ls old/path", "pin/ls " + unique))
                    && node.callsOf("pin/rm").size() == 1
                    && !node.pins.containsKey(unique), "shared pins protected and equivalent probes coalesced: " + node.calls);
            var after = State.load(data);
            check(legacyPathCid.equals(after.legacyUnattributed.get("old").resolvedPins.get("old/path"))
                    && !after.kuboPeers.get(node.peerId).packages.containsKey("old"),
                    "legacy resolved CID cached and quarantined");
        } finally {
            node.hooks.remove("pin/ls");
        }
    }

    private static void legacyPathPinProtection(Path data, OpKubo node) throws Exception {
        var svc = service(data, node);
        String oldRoot = "b" + "g".repeat(58);
        String newRoot = "b" + "h".repeat(58);
        String sharedLeaf = "b" + "i".repeat(58);
        String uniqueLeaf = "b" + "j".repeat(58);
        String legacyPath = oldRoot + "/song.bms";

        // 1. Resolved shared v1 leaf CID is protected during replacePins and unpinRawCid.
        var state = new State();
        state.legacyUnattributed.put("v1-pack", new State.LegacyPinRecord(oldRoot, List.of(legacyPath)));
        var v2 = new State.PeerPinRecord();
        v2.directPins.add(newRoot + "/song.bms");
        v2.resolvedPins.put(newRoot + "/song.bms", sharedLeaf);
        v2.directPins.add(newRoot + "/unique.bms");
        v2.resolvedPins.put(newRoot + "/unique.bms", uniqueLeaf);
        state.peerState(node.peerId).packages.put("v2-pack", v2);
        state.save(data);

        node.pins.clear();
        node.pins.put(sharedLeaf, "recursive");
        node.pins.put(uniqueLeaf, "recursive");
        node.calls.clear();
        node.hooks.put("pin/ls", (ex, q) -> {
            List<String> args = q.getOrDefault("arg", List.of());
            if (args.equals(List.of(legacyPath))) {
                replyJson(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(sharedLeaf, Map.of("Type", "recursive")))));
                return true;
            }
            return false;
        });
        try {
            var res = svc.unpinSubscription("v2-pack");
            check(res.ownershipReleased() && node.pins.containsKey(sharedLeaf) && !node.pins.containsKey(uniqueLeaf),
                    "shared legacy v1 leaf preserved while unique v2 leaf removed: " + node.pins);
            var reloaded = State.load(data);
            check(sharedLeaf.equals(reloaded.legacyUnattributed.get("v1-pack").resolvedPins.get(legacyPath))
                    && !reloaded.kuboPeers.get(node.peerId).packages.containsKey("v1-pack"),
                    "legacy resolvedPins persisted and permanently quarantined");
            expectPolicyRefused(() -> svc.unpinRawCid(sharedLeaf));
            check(node.pins.containsKey(sharedLeaf), "unpinRawCid preserves resolved legacy v1 leaf");
        } finally {
            node.hooks.remove("pin/ls");
        }

        // 2. Unresolved legacy v1 path fails closed: no pin/rm in replacePins and PolicyRefusedException in unpinRawCid.
        String otherLeaf = "b" + "k".repeat(58);
        var state2 = new State();
        state2.legacyUnattributed.put("v1-broken", new State.LegacyPinRecord("", List.of("missing-root/song.bms")));
        var v2Other = new State.PeerPinRecord();
        v2Other.directPins.add(newRoot + "/other.bms");
        v2Other.resolvedPins.put(newRoot + "/other.bms", otherLeaf);
        state2.peerState(node.peerId).packages.put("v2-other", v2Other);
        state2.save(data);

        node.pins.clear();
        node.pins.put(otherLeaf, "recursive");
        node.calls.clear();
        var res2 = svc.unpinSubscription("v2-other");
        check(res2.ownershipReleased() && res2.warning().contains("unresolved legacy v1 pin path")
                && node.pins.containsKey(otherLeaf) && node.callsOf("pin/rm").isEmpty(),
                "unresolved legacy v1 path withholds pin/rm while releasing v2 ownership: " + res2);
        expectPolicyRefused(() -> svc.unpinRawCid(otherLeaf));
        check(node.pins.containsKey(otherLeaf) && node.callsOf("pin/rm").isEmpty(),
                "unpinRawCid fails closed when legacy v1 path is unresolved");
    }

    private static void replyJson(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (var out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private interface Action { void run() throws Exception; }

    private static void expectPolicyRefused(Action action) throws Exception {
        try {
            action.run();
        } catch (PackageService.PolicyRefusedException expected) {
            return;
        }
        throw new AssertionError("Expected PolicyRefusedException");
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
