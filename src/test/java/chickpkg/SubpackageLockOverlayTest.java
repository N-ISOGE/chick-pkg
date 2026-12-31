package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgIndex;
import chickpkg.pkg.ChickPkgToml;
import chickpkg.pkg.LocalPackageSigner;
import chickpkg.pkg.PackageService;
import chickpkg.pkg.WalUpdater;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Group 40: Optional subpackages[] lock overlay on chick-pkg-index.json (TOML XOR compatible). */
final class SubpackageLockOverlayTest {
    private static final String CID_FIXED = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
    private static final String CID_OVERLAY = "bafybeihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku";
    private static final String CID_OTHER = "bafybeibml5uieyxa5tufngvg7fgwbkwvlsuntwbxgtskoqynbt7wlchmfm";
    private static final String CID_PARENT_A = "bafybeic56z3yccnla3jetkutqifq7k7z5v3o4k5j3o4k5j3o4k5j3o4k5a";
    private static final String CID_PARENT_B = "bafybeic56z3yccnla3jetkutqifq7k7z5v3o4k5j3o4k5j3o4k5j3o4k5b";
    private static final String CID_PARENT_C = "bafybeic56z3yccnla3jetkutqifq7k7z5v3o4k5j3o4k5j3o4k5j3o4k5c";

    static void runAll() throws Exception {
        testIndexOverlayParsingAndPriority();
        testVerifySubpackageChainWithOverlayAndCycles();
        testEndToEndInspectSyncAndVerifyOffline();
    }

    private static void testIndexOverlayParsingAndPriority() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-overlay-unit-");
        try {
            Path data = Files.createDirectories(root.resolve("data"));
            var childPub = ChickPkgKeyStore.generateKey(data, "child-pub", KeyScope.publisher);
            String digest = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

            // TOML XOR rule remains strictly enforced.
            expectIO("not both", () -> ChickPkgToml.parse("""
                    schema = 1
                    id = "parent"
                    [[subpackages]]
                    id = "bad"
                    cid = "%s"
                    ipns = "%s"
                    """.formatted(CID_FIXED, childPub.ipnsId())));

            Path pack = Files.createDirectories(root.resolve("pack"));
            Files.writeString(pack.resolve("song.bms"), "#TITLE parent\n");
            Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME), """
                    schema = 1
                    id = "parent"
                    version = "2026-12-31-r1"
                    [[subpackages]]
                    id = "fixed-sub"
                    cid = "%s"
                    [[subpackages]]
                    id = "dyn-sub"
                    ipns = "%s"
                    public_key = "%s"
                    """.formatted(CID_FIXED, childPub.ipnsId(), childPub.publicKeyB64()));

            var scan = BgaClassifier.scanLocalPackage(pack, data);
            // 1. Default index omits "subpackages" completely.
            var plainIndex = ChickPkgIndex.fromScan(scan, pack);
            check(plainIndex.subpackages().isEmpty(), "plain index has no overlays");
            check(!plainIndex.toJson().contains("\"subpackages\""), "empty subpackages omitted from JSON");
            check(ChickPkgIndex.parse(plainIndex.toJson()).subpackages().isEmpty(), "plain round-trip");

            // 2. Index with valid subpackages[] overlay round-trips and sorts by id.
            var overlayIndex = ChickPkgIndex.fromScan(scan, pack, List.of(
                    new ChickPkgIndex.SubpackageOverlay("dyn-sub", CID_OVERLAY, digest.toUpperCase(Locale.ROOT)),
                    new ChickPkgIndex.SubpackageOverlay("fixed-sub", CID_FIXED, digest)
            ));
            var parsedOverlay = ChickPkgIndex.parse(overlayIndex.toJson());
            check(parsedOverlay.subpackages().size() == 2, "parsed 2 overlays");
            check("dyn-sub".equals(parsedOverlay.subpackages().get(0).id())
                    && CID_OVERLAY.equals(parsedOverlay.subpackages().get(0).pinCid())
                    && digest.equals(parsedOverlay.subpackages().get(0).filesDigest()), "dyn-sub overlay round-trip");

            // 3. Priority table: pinned_toml & dynamic_pinned_overlay -> reproducible, zero warnings.
            var resolvedPinned = ChickPkgIndex.resolveSubpackages(
                    scan.metadata().id, scan.metadata().subpackages, parsedOverlay.subpackages());
            check(resolvedPinned.size() == 2, "resolved count");
            var dynResolved = resolvedPinned.get(0);
            var fixedResolved = resolvedPinned.get(1);
            check(dynResolved.mode() == ChickPkgIndex.SubpackageResolutionMode.DYNAMIC_PINNED_OVERLAY
                    && CID_OVERLAY.equals(dynResolved.targetCid())
                    && digest.equals(dynResolved.expectedFilesDigest())
                    && dynResolved.reproducible()
                    && dynResolved.warning().isEmpty(), "dynamic_pinned_overlay priority");
            check(fixedResolved.mode() == ChickPkgIndex.SubpackageResolutionMode.PINNED_TOML
                    && CID_FIXED.equals(fixedResolved.targetCid())
                    && fixedResolved.reproducible()
                    && fixedResolved.warning().isEmpty(), "pinned_toml priority");

            // 4. Priority table: dynamic without pin_cid overlay -> dynamic_live_ipns with warning.
            var resolvedFallback = ChickPkgIndex.resolveSubpackages(
                    scan.metadata().id, scan.metadata().subpackages, List.of());
            var dynFallback = resolvedFallback.get(0);
            check(dynFallback.mode() == ChickPkgIndex.SubpackageResolutionMode.DYNAMIC_LIVE_IPNS
                    && dynFallback.targetCid().isEmpty()
                    && childPub.ipnsId().equals(dynFallback.targetIpns())
                    && !dynFallback.reproducible()
                    && dynFallback.warning().contains("pin_cid"), "dynamic_live_ipns fallback warning");

            // 5. Fail-closed errors: fixed cid vs pin_cid conflict, undeclared, duplicate, bad cid/digest, self-cycle.
            expectIO("conflicts with fixed cid", () -> ChickPkgIndex.resolveSubpackages(
                    "parent", scan.metadata().subpackages,
                    List.of(new ChickPkgIndex.SubpackageOverlay("fixed-sub", CID_OTHER, ""))));
            expectIO("Undeclared subpackage overlay", () -> ChickPkgIndex.resolveSubpackages(
                    "parent", scan.metadata().subpackages,
                    List.of(new ChickPkgIndex.SubpackageOverlay("ghost", CID_OVERLAY, ""))));
            expectIO("Circular subpackage reference", () -> ChickPkgIndex.resolveSubpackages(
                    "parent", List.of(new PackageSigner.SubpackageEntry("parent", "parent", CID_FIXED, "", "")),
                    List.of()));
            expectIO("Cannot overlay unresolved subpackage", () -> ChickPkgIndex.resolveSubpackages(
                    "parent", List.of(new PackageSigner.SubpackageEntry("unres", "unres", "", "", "")),
                    List.of(new ChickPkgIndex.SubpackageOverlay("unres", CID_OVERLAY, ""))));

            String baseJson = plainIndex.toJson();
            String withBadCid = baseJson.substring(0, baseJson.lastIndexOf('}'))
                    + ",\"subpackages\":[{\"id\":\"dyn-sub\",\"pin_cid\":\"not-a-cid\"}]}";
            expectIO("Invalid index subpackage pin_cid", () -> ChickPkgIndex.parse(withBadCid));
            String withBadDigest = baseJson.substring(0, baseJson.lastIndexOf('}'))
                    + ",\"subpackages\":[{\"id\":\"dyn-sub\",\"files_digest\":\"xyz\"}]}";
            expectIO("Invalid index hash", () -> ChickPkgIndex.parse(withBadDigest));
            String withDupId = baseJson.substring(0, baseJson.lastIndexOf('}'))
                    + ",\"subpackages\":[{\"id\":\"dyn-sub\"},{\"id\":\"dyn-sub\"}]}";
            expectIO("Duplicate index subpackage id", () -> ChickPkgIndex.parse(withDupId));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testVerifySubpackageChainWithOverlayAndCycles() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-overlay-chain-");
        try {
            Path data = Files.createDirectories(root.resolve("data"));
            var parentPub = ChickPkgKeyStore.generateKey(data, "parent-pub", KeyScope.publisher);
            var childPub = ChickPkgKeyStore.generateKey(data, "child-pub", KeyScope.publisher);
            var roguePub = ChickPkgKeyStore.generateKey(data, "rogue-pub", KeyScope.publisher);

            Path childDir = Files.createDirectories(root.resolve("child"));
            Files.writeString(childDir.resolve("c.bms"), "#TITLE child\n");
            Files.writeString(childDir.resolve(ChickPkgToml.FILE_NAME), """
                    schema = 1
                    id = "dyn-sub"
                    version = "2026-12-31-r1"
                    """);
            var childEnv = LocalPackageSigner.signLocalPackage(childDir, childPub);
            var rogueEnv = LocalPackageSigner.signLocalPackage(childDir, roguePub);

            Path parentDir = Files.createDirectories(root.resolve("parent"));
            Files.writeString(parentDir.resolve("p.bms"), "#TITLE parent\n");
            Files.writeString(parentDir.resolve(ChickPkgToml.FILE_NAME), """
                    schema = 1
                    id = "parent"
                    version = "2026-12-31-r1"
                    [[subpackages]]
                    id = "fixed-sub"
                    cid = "%s"
                    [[subpackages]]
                    id = "dyn-sub"
                    ipns = "%s"
                    public_key = "%s"
                    """.formatted(CID_FIXED, childPub.ipnsId(), childPub.publicKeyB64()));
            var parentEnv = LocalPackageSigner.signLocalPackage(parentDir, parentPub);

            // Dynamic with matching pin_cid + files_digest + valid child signer succeeds.
            var okDyn = PackageSigner.verifySubpackageChain(parentEnv, "dyn-sub", CID_OVERLAY,
                    childEnv, childEnv.filesDigest(), CID_OVERLAY, childEnv.filesDigest(), Set.of("root-pack"));
            check(okDyn.valid(), "dynamic overlay chain valid: " + okDyn.reason());

            // Mismatched overlay pin_cid fails.
            var badPin = PackageSigner.verifySubpackageChain(parentEnv, "dyn-sub", CID_OTHER,
                    childEnv, childEnv.filesDigest(), CID_OVERLAY, childEnv.filesDigest(), Set.of());
            check(!badPin.valid() && badPin.reason().contains("Overlay pin_cid mismatch"), "overlay pin mismatch");

            // Mismatched overlay files_digest fails.
            var badDigest = PackageSigner.verifySubpackageChain(parentEnv, "dyn-sub", CID_OVERLAY,
                    childEnv, childEnv.filesDigest(), CID_OVERLAY,
                    "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff", Set.of());
            check(!badDigest.valid() && badDigest.reason().contains("files_digest mismatch"), "overlay digest mismatch");

            // Wrong child signer fails even with valid overlay pin_cid.
            var badSigner = PackageSigner.verifySubpackageChain(parentEnv, "dyn-sub", CID_OVERLAY,
                    rogueEnv, rogueEnv.filesDigest(), CID_OVERLAY, rogueEnv.filesDigest(), Set.of());
            check(!badSigner.valid(), "wrong child signer rejected");

            // Fixed cid vs conflicting overlay pin_cid fails.
            var conflict = PackageSigner.verifySubpackageChain(parentEnv, "fixed-sub", CID_FIXED,
                    null, null, CID_OTHER, null, Set.of());
            check(!conflict.valid() && conflict.reason().contains("conflicts with fixed cid"), "fixed cid conflict");

            // Circular reference (direct & transitive) fails.
            var selfCycle = PackageSigner.verifySubpackageChain(parentEnv, "parent", CID_FIXED,
                    null, null, null, null, Set.of());
            check(!selfCycle.valid() && selfCycle.reason().contains("Circular subpackage reference"), "self cycle");
            var transCycle = PackageSigner.verifySubpackageChain(parentEnv, "dyn-sub", CID_OVERLAY,
                    childEnv, childEnv.filesDigest(), CID_OVERLAY, childEnv.filesDigest(), Set.of("dyn-sub"));
            check(!transCycle.valid() && transCycle.reason().contains("Circular subpackage reference"), "transitive cycle");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testEndToEndInspectSyncAndVerifyOffline() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-overlay-e2e-");
        try {
            Path keyHome = Files.createDirectories(root.resolve("keys-home"));
            Path dataDir = Files.createDirectories(root.resolve("data"));
            Path gameDir = Files.createDirectories(root.resolve("game"));
            var parentPub = ChickPkgKeyStore.generateKey(keyHome, "parent-pub", KeyScope.publisher);
            var childPub = ChickPkgKeyStore.generateKey(keyHome, "child-pub", KeyScope.publisher);

            Path packDir = Files.createDirectories(root.resolve("pack"));
            Files.writeString(packDir.resolve("song.bms"), "#TITLE parent-e2e\n");
            Files.writeString(packDir.resolve(ChickPkgToml.FILE_NAME), """
                    schema = 1
                    id = "parent-e2e"
                    version = "2026-12-31-r1"
                    [[subpackages]]
                    id = "fixed-sub"
                    cid = "%s"
                    [[subpackages]]
                    id = "dyn-sub"
                    ipns = "%s"
                    public_key = "%s"
                    """.formatted(CID_FIXED, childPub.ipnsId(), childPub.publicKeyB64()));

            var scan = BgaClassifier.scanLocalPackage(packDir, keyHome);
            var sigEnv = LocalPackageSigner.signLocalPackage(packDir, parentPub);
            String sigJson = JsonCodec.stringifyPretty(sigEnv.toMap());
            String tomlText = Files.readString(packDir.resolve(ChickPkgToml.FILE_NAME));
            String bmsText = Files.readString(packDir.resolve("song.bms"));

            String childDigest = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            String indexWithOverlay = ChickPkgIndex.fromScan(scan, packDir, List.of(
                    new ChickPkgIndex.SubpackageOverlay("dyn-sub", CID_OVERLAY, childDigest)
            )).toJson();
            String indexWithoutOverlay = ChickPkgIndex.fromScan(scan, packDir).toJson();
            String indexWithConflict = indexWithoutOverlay.substring(0, indexWithoutOverlay.lastIndexOf('}'))
                    + ",\"subpackages\":[{\"id\":\"fixed-sub\",\"pin_cid\":\"" + CID_OTHER + "\"}]}";

            Map<String, Map<String, byte[]>> roots = new LinkedHashMap<>();
            roots.put(CID_PARENT_A, Map.of(
                    ChickPkgToml.FILE_NAME, tomlText.getBytes(StandardCharsets.UTF_8),
                    ChickPkgIndex.FILE_NAME, indexWithOverlay.getBytes(StandardCharsets.UTF_8),
                    PackageSigner.SIG_FILE_NAME, sigJson.getBytes(StandardCharsets.UTF_8),
                    "song.bms", bmsText.getBytes(StandardCharsets.UTF_8)
            ));
            roots.put(CID_PARENT_B, Map.of(
                    ChickPkgToml.FILE_NAME, tomlText.getBytes(StandardCharsets.UTF_8),
                    ChickPkgIndex.FILE_NAME, indexWithoutOverlay.getBytes(StandardCharsets.UTF_8),
                    PackageSigner.SIG_FILE_NAME, sigJson.getBytes(StandardCharsets.UTF_8),
                    "song.bms", bmsText.getBytes(StandardCharsets.UTF_8)
            ));
            roots.put(CID_PARENT_C, Map.of(
                    ChickPkgToml.FILE_NAME, tomlText.getBytes(StandardCharsets.UTF_8),
                    ChickPkgIndex.FILE_NAME, indexWithConflict.getBytes(StandardCharsets.UTF_8),
                    PackageSigner.SIG_FILE_NAME, sigJson.getBytes(StandardCharsets.UTF_8),
                    "song.bms", bmsText.getBytes(StandardCharsets.UTF_8)
            ));

            var server = startMockKubo(roots);
            try {
                var cfg = ChickPkgConfig.load(dataDir);
                cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.none;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(
                        "pack-locked", "pack-locked", CID_PARENT_A, true,
                        ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.full_install));
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(
                        "pack-live", "pack-live", CID_PARENT_B, true,
                        ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.full_install));
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(
                        "pack-conflict", "pack-conflict", CID_PARENT_C, true,
                        ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.full_install));
                cfg.save(dataDir);

                var svc = new PackageService(dataDir, gameDir);

                // Case A: dynamic subpackage WITH pin_cid overlay -> no unpinned warning.
                var inspectA = svc.inspectRemote(CID_PARENT_A);
                check(Boolean.TRUE.equals(inspectA.get("ok")), "inspect A ok");
                @SuppressWarnings("unchecked")
                var warningsA = (List<String>) inspectA.get("warnings");
                check(warningsA.stream().noneMatch(w -> w.contains("pin_cid")), "inspect A has no pin_cid warning");
                @SuppressWarnings("unchecked")
                var subsA = (List<Map<String, Object>>) inspectA.get("subpackages");
                check(subsA.size() == 2 && "dynamic_pinned_overlay".equals(subsA.get(0).get("mode"))
                        && Boolean.TRUE.equals(subsA.get(0).get("reproducible")), "inspect A subpackages");

                var syncA = svc.syncSubscriptions("pack-locked", null, null).get(0);
                check(syncA.warnings().stream().noneMatch(w -> w.contains("pin_cid")), "sync A has no pin_cid warning");
                var verifyA = svc.verifyOffline("pack-locked", PackageService.OfflineVerifyMode.FULL);
                check(verifyA.status() == PackageService.OfflineVerifyStatus.PASS && verifyA.warnings().isEmpty(),
                        "verifyOffline A PASS with zero warnings");

                // Case B: dynamic subpackage WITHOUT pin_cid overlay -> explicit non-reproducibility warning.
                var inspectB = svc.inspectRemote(CID_PARENT_B);
                check(Boolean.TRUE.equals(inspectB.get("ok")), "inspect B ok");
                @SuppressWarnings("unchecked")
                var warningsB = (List<String>) inspectB.get("warnings");
                check(warningsB.stream().anyMatch(w -> w.contains("pin_cid")), "inspect B warns missing pin_cid");

                var syncB = svc.syncSubscriptions("pack-live", null, null).get(0);
                check(syncB.warnings().stream().anyMatch(w -> w.contains("pin_cid")), "sync B warns missing pin_cid");
                var verifyB = svc.verifyOffline("pack-live", PackageService.OfflineVerifyMode.FULL);
                check(verifyB.status() == PackageService.OfflineVerifyStatus.PASS
                        && verifyB.warnings().size() == 1
                        && verifyB.warnings().get(0).contains("pin_cid"),
                        "verifyOffline B PASS with explicit non-reproducibility warning");

                // CLI verify-offline exposes warnings array.
                var cliOut = runCli(dataDir, gameDir, "verify-offline", "--id", "pack-live", "--mode", "full");
                var cliJson = JsonCodec.parseObject(cliOut);
                check(Boolean.TRUE.equals(cliJson.get("ok")) && "PASS".equals(cliJson.get("status")), "CLI verify-offline PASS");
                var cliWarnings = JsonCodec.asList(cliJson, "warnings");
                check(cliWarnings != null && cliWarnings.size() == 1
                        && String.valueOf(cliWarnings.get(0)).contains("pin_cid"), "CLI verify-offline exposes warnings");

                // Case C: fixed cid vs overlay pin_cid conflict fails closed.
                var inspectC = svc.inspectRemote(CID_PARENT_C);
                check(Boolean.FALSE.equals(inspectC.get("ok"))
                        && String.valueOf(inspectC.get("signatureError")).contains("conflicts with fixed cid"),
                        "inspect C rejects fixed cid conflict");
                expectIO("conflicts with fixed cid", () -> svc.syncSubscriptions("pack-conflict", null, null));
            } finally {
                server.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static HttpServer startMockKubo(Map<String, Map<String, byte[]>> roots) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/ls", ex -> {
            String arg = queryParam(ex.getRequestURI().getRawQuery(), "arg");
            var files = roots.get(arg);
            if (files == null) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return;
            }
            var links = new ArrayList<Map<String, Object>>();
            for (var e : files.entrySet()) {
                links.add(Map.of("Name", e.getKey(), "Hash", arg + "/" + e.getKey(),
                        "Size", e.getValue().length, "Type", 2));
            }
            byte[] body = JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Hash", arg, "Links", links))))
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/api/v0/cat", ex -> {
            String arg = queryParam(ex.getRequestURI().getRawQuery(), "arg");
            int slash = arg.indexOf('/');
            byte[] bytes = slash > 0 && roots.containsKey(arg.substring(0, slash))
                    ? roots.get(arg.substring(0, slash)).get(arg.substring(slash + 1)) : null;
            if (bytes == null) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.createContext("/api/v0/id", ex -> {
            byte[] body = "{\"ID\":\"12D3KooWOverlayTestPeer\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        return server;
    }

    private static String queryParam(String rawQuery, String name) {
        if (rawQuery == null) return "";
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static String runCli(Path dataDir, Path gameDir, String... args) throws Exception {
        var cmd = new ArrayList<String>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                Main.class.getName(),
                "--data-dir", dataDir.toString(),
                "--game-dir", gameDir.toString(),
                "--cli"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        check(code == 0, "CLI exit=" + code + " out=" + out);
        return out;
    }

    @FunctionalInterface
    private interface ThrowingRunnable { void run() throws Exception; }

    private static void expectIO(String snippet, ThrowingRunnable action) throws Exception {
        try {
            action.run();
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains(snippet)) return;
            throw new AssertionError("Expected IOException containing '" + snippet + "', got: " + e.getMessage(), e);
        }
        throw new AssertionError("Expected IOException containing '" + snippet + "' but succeeded");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
