package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.toml.TomlCodec;
import chickpkg.pkg.*;
import chickpkg.rpc.StdioDaemon;
import chickpkg.ui.PanelText;
import chickpkg.util.AtomicFiles;
import chickpkg.util.DebugLog;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Self-contained unit, fake-Kubo v0.43, 3-way diff, 4-stage WAL crash-recovery,
 * and protocol v1 stdio test suite (zero external test framework dependencies).
 */
public final class ChickPkgTestSuite {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            childHelper(args);
            return;
        }
        run("TOML syntax, metadata and config migration", ChickPkgTestSuite::testToml);
        run("Kubo RPC endpoint policy", ChickPkgTestSuite::testRpcEndpoints);
        run("Song-scoped BGA and nested packages", ChickPkgTestSuite::testClassifier);
        run("Leaf songs and video-only BGA", ChickPkgTestSuite::testLeafSongs);
        run("Nested packages and ignore rules", ChickPkgTestSuite::testBoundaries);
        run("Signing, crypto agility and subpackage chains", ChickPkgTestSuite::testSignatures);
        run("CLI public output and verification exit status", ChickPkgTestSuite::testAuthorCli);
        run("Publisher metadata, multipart upload, IPNS and subscriptions", ChickPkgTestSuite::testPublisher);
        run("Kubo key recovery and node states", ChickPkgTestSuite::testKeyRecovery);
        run("Signed sync, failed jobs and trust continuity", ChickPkgTestSuite::testSignedSync);
        run("Remote TOML, reload, seeding, BGA states and controls", ChickPkgTestSuite::testPolicies);
        run("Control timeout and independent async acceptance", ChickPkgTestSuite::testControlDeadline);
        run("JsonCodec strict parse & serialize", ChickPkgTestSuite::testJsonCodec);
        run("PathSafety traversal, reserved names, collisions, CP932", ChickPkgTestSuite::testPathSafety);
        run("KuboClient POST-only, Bearer, ls flags, watchdog, pin fallback", ChickPkgTestSuite::testKuboClient);
        run("Package index v1, chart hashes and large payloads", ChickPkgTestSuite::testManifest);
        run("ThreeWayDiff OSTree rules (normal, H1==H2 user edit, .orig, preserve, deleted BGA, case rename)", ChickPkgTestSuite::testThreeWayDiff);
        run("WalUpdater 4-stage WAL commit, file+state rollback (<COMMITTED), malicious journal refusal", ChickPkgTestSuite::testWalUpdater);
        run("Append collision, rollback and numbered backups", ChickPkgTestSuite::testAppendCommit);
        run("StdioDaemon protocol v1 initialize, download, BOM bmson diff, append mismatch rollback, library/added 1MiB chunking", ChickPkgTestSuite::testStdioDaemon);
        run("JSON subscription sync, offline cache and unpin", ChickPkgTestSuite::testPackageServiceSync);
        run("Kubo primitives, peer state migration and rollback", ChickPkgTestSuite::testStateAndKubo);
        run("Peer pins, MFS ownership and reconciliation", ChickPkgTestSuite::testReconcile);
        run("Standalone GUI contract, labels and zero-host-class packaging", ChickPkgTestSuite::testStandaloneGuiContract);
        run("P0/P1 regressions (trailer MFS, OwnerKey unpin, strict schema, peer ack, RPC guard)", ChickPkgTestSuite::testP0P1Regressions);
        run("E1 & DIP minimal boundary (zero-trace verify, fallback codes, bmsRoots parent, unknown keys)", ChickPkgTestSuite::testE1AndDipContract);
        run("Round 4 batch pin/ls, sync progress, and DebugLog diagnostics", ChickPkgTestSuite::testRound4BatchAndDebugLog);
        run("Round 5 publish stages, partial IPNS preservation, and publishIpnsOnly", ChickPkgTestSuite::testRound5PublishRecovery);
        run("Design review P0/P1 regressions (shared leaf CID, WAL rollback, Remove guards, .orig collision, peer gate, on-demand sig)", ChickPkgTestSuite::testDesignReviewP0Regressions);
        run("Gson Strictness.STRICT & TomlJ lossless layout preservation (Group 30)", ChickPkgTestSuite::testGsonTomlJCodecs);
        run("Author and publisher lifecycle (Group 31)", ChickPkgTestSuite::testAuthorPublisherEpic);
        run("Consumer index, lazy install, offline verification and lock-free lookup (Group 32)",
                ChickPkgTestSuite::testConsumerEpic);
        run("Operator and seeder lock hierarchy, pin ownership, recovery and diagnostics (Group 33)",
                ChickPkgTestSuite::testOperatorSeederEpic);
        run("2-tier TUF-lite key delegation, isolation, profile lifecycle and hijack defense (Group 34)",
                ChickPkgTestSuite::testTwoTierTufLiteDelegation);
        run("Hardening regression suite: keystore, WAL, daemon, on-demand delegation, inspect (Group 35)",
                ChickPkgTest::runAll);
        run("Core safety, cross-platform ordering and package regressions (Group 36)",
                ChickPkgCorePackTest::runAll);
        run("GUI UX & localization pack: share address, gating, sync cancel, peer accept, messages (Group 37)",
                ChickPkgGuiPackTest::runAll);
        run("Journal, indexed downloads, CLI and pin ownership (Group 38)", ChickPkgJournalCliTest::runAll);
        run("Headless UI models: publish/sync flows, locale chain, badge, structured warnings, DAG signing (Group 39)",
                chickpkg.ui.ChickPkgUiModelTest::runAll);
        run("TOML 1.0.0 boundary and TomlCodec error hint (Group 40)", ChickPkgTestSuite::testToml10Boundary);
        run("Core validation, WAL recovery, peer ownership, upgrades and UnixFS (Group 41)", ChickPkgWave1bTest::runAll);
        run("GUI save and display, CLI compatibility and host byte progress (Group 42)", ChickPkgGuiCliPolishTest::runAll);
        run("WAL/data lock separation and read-only diagnostic export", ChickPkgOpV010Test::runAll);
        run("Two-file package and signature v4 interoperability", ChickPkgWireV010Test::runAll);
        run("Pre-tag v0.1.0 hardening regressions (WAL, pins, state, stale, config)", ChickPkgHardeningV010Test::runAll);
        run("Kubo I/O bounds, WAL fsync/hash perf, and POSIX case-only renames",
                ChickPkgTestSuite::testKuboIoWalPerfAndPosixCaseRename);
        System.out.println("ALL TESTS PASSED (" + passed + " groups)");
    }

    private static void testAuthorPublisherEpic() throws Exception {
        String base = "schema=1\nid='epic'\nversion='2026-1-1'\n";
        for (String bad : List.of("name=1", "version=true", "event=2", "key_scope=1", "key_scope=''",
                "absorb_nested='true'", "preserve_stagefile=1", "authors=['valid',2]", "version='20000101-r1'",
                "version='2026-99-99'", "version='2026-1-0'", "bga=1", "preserve=[]", "sabun=false", "ignore=1",
                "[ignore]\npatterns='private/**'", "[ignore]\npatterns=['private/**',1]", "[ignore]\npaths=['*']",
                "[bga]\ninclude=1", "[bga]\nexclude=[false]", "[preserve]\npaths='x'", "[sabun]\norg_md5=[2]",
                "[[subpackages]]\nid='child'\ncid=5"))
            expectThrows(IOException.class, bad, () -> ChickPkgToml.parse(
                    (bad.startsWith("version=") ? base.substring(0, base.indexOf("version=")) : base) + bad));
        for (String bad : List.of("schema=1.0\nid='epic'", "schema=1\nid=1"))
            expectThrows(IOException.class, bad, () -> ChickPkgToml.parse(bad));
        for (String name : List.of("CHICK-PKG-SIG.JSON", "Chick-pkg.Toml", "chick-pkg-sig.json", "chick-pkg.toml")) {
            check(PathSafety.isReservedMetadataPath(name) && !PathSafety.isReservedMetadataPath("nested/" + name),
                    "root metadata only");
        }

        Path root = Files.createTempDirectory("author-publisher");
        try {
            Path data = Files.createDirectory(root.resolve("data"));
            Path pack = Files.createDirectory(root.resolve("source"));
            Path toml = pack.resolve(ChickPkgToml.FILE_NAME);
            Path sig = pack.resolve(ChickPkgIndex.FILE_NAME);
            check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.DRAFT, "draft");
            String rules = base + """
                    [ignore]
                    patterns=['**/X','Extras/','**/\\[sp\\]/*.TMP']
                    [bga]
                    include=['**/\\[SP\\]/[a-z]?.png']
                    exclude=['**/B[12].PNG']
                    [preserve]
                    paths=['**/[!b]1.pNg']
                    """;
            Files.writeString(toml, rules);
            for (String rel : List.of("x", "a/b/x", "EXTRAS/sub/notes", "a/[SP]/z.tmp",
                    "a/[SP]/A1.PNG", "a/[SP]/b2.png", "README")) {
                Files.createDirectories(pack.resolve(rel).getParent());
                Files.writeString(pack.resolve(rel), rel);
            }
            var scan = BgaClassifier.scanLocalPackage(pack, data);
            check(scan.songDirs().isEmpty() && scan.files().keySet().equals(Set.of(
                    ChickPkgToml.FILE_NAME, "a/[SP]/A1.PNG", "a/[SP]/b2.png", "README")), "portable ignore and extras");
            var a = scan.files().get("a/[SP]/A1.PNG");
            var b = scan.files().get("a/[SP]/b2.png");
            check(a.category() == ChickPkgManifest.Category.BGA && a.preserve()
                    && b.category() == ChickPkgManifest.Category.OTHER && !b.preserve(), "portable include/exclude/preserve");
            String digest = LocalPackageSigner.computeFilesDigest(scan.files());
            Files.writeString(pack.resolve("x"), "ignored edit");
            check(digest.equals(LocalPackageSigner.computeFilesDigest(BgaClassifier.scanLocalPackage(pack).files())),
                    "ignored edit leaves digest unchanged");
            for (String bad : List.of("[", "[z-a]", "x\\")) {
                Files.writeString(toml, base + "[ignore]\npatterns=['" + bad + "']");
                expectIOException("[ignore].patterns", () -> BgaClassifier.scanLocalPackage(pack));
            }
            Files.writeString(toml, rules);
            Path variant = Files.writeString(pack.resolve("CHICK-PKG-SIG.JSON"), "{}");
            expectIOException("Retired package metadata", () -> BgaClassifier.scanLocalPackage(pack));
            Files.delete(variant);
            expectIOException("overlap", () -> BgaClassifier.scanLocalPackage(pack, root));
            expectIOException("overlap", () -> BgaClassifier.scanLocalPackage(pack, pack.resolve("missing/data")));
            expectIOException("overlap", () -> BgaClassifier.scanLocalPackage(pack, pack));
            check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.INDEXED, "indexed");

            expectIOException("reserved", () -> ChickPkgKeyStore.generateKey(data, "SeLf", null));
            var author = ChickPkgKeyStore.generateKey(data, "author", KeyScope.publisher);
            var author2 = ChickPkgKeyStore.generateKey(data, "author2", KeyScope.publisher);
            var key = ChickPkgKeyStore.generateKey(data, "release", KeyScope.package_scope);
            var broken = ChickPkgKeyStore.generateKey(data, "broken", KeyScope.package_scope);
            Path stored = data.resolve("keys/broken.json");
            Files.writeString(stored, Files.readString(stored).replace(broken.privateKeyPkcs8B64(), key.privateKeyPkcs8B64()));
            expectIOException("key pair mismatch", () -> ChickPkgKeyStore.loadKey(data, "broken"));
            expectIOException("requires a package key", () -> PackagePublisher.publish(data, root, pack, "author", true,
                    null, null, null));
            Files.writeString(toml, rules + "[[subpackages]]\nid='child'\n");
            expectIOException("unresolved", () -> PackagePublisher.publish(data, root, pack, "author", false,
                    null, null, null));
            Files.writeString(toml, rules);
            long future = System.currentTimeMillis() + 86400000L;
            var first = LocalPackageSigner.signLocalPackage(pack, data, author, future, key.ipnsId());
            var second = LocalPackageSigner.signLocalPackage(pack, data, author, 0L, key.ipnsId());
            check(first.signedAtEpochMs() == future + 1 && second.signedAtEpochMs() == future + 2, "clock rollback");
            var bound = ChickPkgKeyStore.bindPackageId(data, "release", "epic");
            check("epic".equals(bound.boundPackageId()) && "epic".equals(bound.toPublicMap().get("bound_package_id")),
                    "binding persisted");
            check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.SIGNED, "signed");
            check(LocalPackageSigner.verifyLocalPackage(pack, author2.ipnsId()).authoringState()
                    == PackageSigner.AuthoringState.INVALID, "wrong trusted key");
            for (String changed : List.of(rules.replace("'epic'", "'other'"), rules.replace("2026-1-1", "2026-1-2"))) {
                Files.writeString(toml, changed);
                check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.INVALID, "identity changed");
            }
            Files.writeString(toml, rules.replace("'epic'", "'other'"));
            expectIOException("already bound", () -> ChickPkgKeyStore.bindPackageId(data, "release", "other"));
            expectIOException("already bound", () -> PackagePublisher.publish(data, root, pack, "author", "release",
                    true, true, null, null, null, null, null, false));
            Files.writeString(toml, rules + "[[subpackages]]\nid='child'\n");
            check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.DIRTY, "changed subpackages");
            Files.writeString(toml, rules);
            String validIdxJson = Files.readString(sig);
            for (String invalid : List.of("{", validIdxJson.replace("ed25519", "unknown"),
                    validIdxJson.replace(second.signatureB64(), "%%%%"))) {
                Files.writeString(sig, invalid);
                check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.INVALID, "corrupt signature");
            }
            check(cli(data, 1, "verify-sig", "--dir", pack.toString()).contains("INVALID"), "CLI invalid");
            PackagePublisher.writeMetadataToml(pack, "epic", "Epic", "2026-1-1", List.of("A,B"), "Event", true, true);
            var read = PackagePublisher.readMetadata(pack);
            check(Boolean.TRUE.equals(read.get("absorb_nested")) && sha256(Files.readString(toml)).equals(read.get("source_sha256")),
                    "source revision");
            PackagePublisher.writeMetadataToml(pack, "epic", "Epic", "2026-1-1", List.of("A,B"), " ", true);
            check(!TomlCodec.parse(Files.readString(toml)).containsKey("event") && ChickPkgToml.parse(Files.readString(toml)).absorbNested,
                    "blank event removed and absorb_nested preserved");
            expectIOException("changed", () -> PackagePublisher.writeMetadataToml(pack, "epic", "Epic", "2026-1-1",
                    List.of(), "", true, false, (String) read.get("source_sha256")));
            testEpicPublication(root, data, pack, author, author2, bound);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testEpicPublication(Path root, Path data, Path pack,
            ChickPkgKeyStore.KeyRecord pubKey, ChickPkgKeyStore.KeyRecord altPubKey,
            ChickPkgKeyStore.KeyRecord ipnsKey) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var uploads = new AtomicInteger();
        var pins = new AtomicInteger();
        var pinnedUpload = new AtomicBoolean();
        var failure = new java.util.concurrent.atomic.AtomicReference<>("upload");
        var bodies = new ConcurrentHashMap<String, String>();
        server.createContext("/api/v0/", ex -> {
            var query = parseQuery(ex.getRequestURI().getRawQuery());
            switch (ex.getRequestURI().getPath()) {
                case "/api/v0/add" -> {
                    uploads.incrementAndGet();
                    if (!"false".equals(first(query, "pin"))) pinnedUpload.set(true);
                    if ("upload".equals(failure.get())) {
                        ex.getRequestBody().readNBytes(32);
                        sendText(ex, 500, "upload interrupted");
                        return;
                    }
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    String boundary = body.substring(0, body.indexOf("\r\n"));
                    String content = body.replace(boundary, "--boundary");
                    String cid = bodies.computeIfAbsent(content, ignored -> "b" + String.valueOf((char) ('a' + bodies.size())).repeat(58));
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Name", "", "Hash", cid)));
                }
                case "/api/v0/id" -> sendText(ex, 200, "{\"ID\":\"test-peer\"}");
                case "/api/v0/pin/ls" -> sendText(ex, 200, "{\"Keys\":{}}");
                case "/api/v0/pin/add" -> { pins.incrementAndGet(); sendText(ex, 200, "{}"); }
                case "/api/v0/pin/rm" -> { pins.decrementAndGet(); sendText(ex, 200, "{}"); }
                case "/api/v0/files/stat" -> sendText(ex, 500, "file does not exist");
                case "/api/v0/files/mkdir" -> sendText(ex, 200, "{}");
                case "/api/v0/files/cp" -> sendText(ex, "link".equals(failure.get()) ? 500 : 200, "{}");
                case "/api/v0/key/list" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Keys",
                        List.of(Map.of("Name", ipnsKey.kuboKeyName(), "Id", ipnsKey.ipnsId())))));
                case "/api/v0/name/publish" -> {
                    if ("disconnect".equals(failure.get())) {
                        ex.close();
                        return;
                    }
                    sendText(ex, 200, JsonCodec.stringify(Map.of(
                            "Name", "name".equals(failure.get()) ? "other" : ipnsKey.ipnsId(),
                            "Value", "value".equals(failure.get()) ? "/ipfs/" + ROOT_CID : first(query, "arg"))));
                }
                default -> sendText(ex, 404, "");
            }
        });
        server.start();
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.save(data);
            TestBody seeded = () -> PackagePublisher.publish(data, root, pack, pubKey.keyId(), false, null, null, null);
            expectThrows(IOException.class, "mid-upload failure", seeded);
            check(uploads.get() == 1 && !pinnedUpload.get() && pins.get() == 0, "no pin during failed upload");
            failure.set("link");
            expectThrows(IOException.class, "MFS link failure", seeded);
            check(pins.get() == 0 && ChickPkgConfig.State.load(data).published.isEmpty(), "undo new pin on commit failure");
            failure.set("");
            Path idxFile = pack.resolve(ChickPkgIndex.FILE_NAME);
            Path payload = pack.resolve("README");
            for (Path target : List.of(payload, idxFile)) {
                String original = Files.readString(target);
                var changed = new AtomicBoolean();
                PackagePublisher.PublishProgress mutate = (stage, done, total, bytes, length, detail) -> {
                    if (stage != PackagePublisher.PublishStage.UPLOADING) return;
                    try {
                        if (done == 0 && changed.compareAndSet(false, true)) Files.writeString(target, original + " ");
                        if (done == total && bytes > 0) Files.writeString(target, original);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                };
                expectIOException("changed while uploading", () -> PackagePublisher.publish(data, root, pack, pubKey.keyId(),
                        true, false, null, null, null, null, mutate));
                check(changed.get() && Files.readString(target).equals(original) && pins.get() == 0,
                        "detect temporary streamed changes even after restoration");
            }
            var result = PackagePublisher.publish(data, root, pack, pubKey.keyId(), false, false, null, null, null);
            String original = Files.readString(idxFile);
            var env = ChickPkgIndex.parse(original).signature();
            Files.writeString(pack.resolve("x"), "ignored");
            var marker = java.nio.file.attribute.FileTime.fromMillis(1700000000000L);
            Files.setLastModifiedTime(idxFile, marker);
            var again = PackagePublisher.publish(data, root, pack.resolve("."), pubKey.keyId(), false, false, null, null, null);
            var record = ChickPkgConfig.State.load(data).published.get("epic");
            check(result.cid().equals(again.cid()) && original.equals(Files.readString(idxFile))
                    && Files.getLastModifiedTime(idxFile).equals(marker)
                    && record.signedAtEpochMs == env.signedAtEpochMs() && record.publishedFilesDigest.equals(env.filesDigest())
                    && record.cidProfile.equals("unixfs-v1-2025"), "unchanged publication and stored signature");
            expectIOException("--allow-republish-change", () -> PackagePublisher.publish(data, root, pack, altPubKey.keyId(),
                    false, false, null, null, null));
            Path copy = Files.createDirectory(root.resolve("copy"));
            Files.copy(pack.resolve(ChickPkgToml.FILE_NAME), copy.resolve(ChickPkgToml.FILE_NAME));
            expectIOException("--allow-republish-change", () -> PackagePublisher.publish(data, root, copy, pubKey.keyId(),
                    false, false, null, null, null));

            var token = new KuboClient.CancellationToken();
            var cancelled = expectThrows(PackagePublisher.PartialPublishException.class, "cancel IPNS",
                    () -> PackagePublisher.publish(data, root, pack, pubKey.keyId(), ipnsKey.keyId(),
                            false, true, null, null, token, null,
                            (stage, d, t, b, n, detail) -> {
                                if (stage == PackagePublisher.PublishStage.IPNS_PUBLISHING) token.cancel();
                            }, false));
            check(cancelled.reason() == PackagePublisher.PublishOutcomeReason.CANCELLED, "cancel reason");
            String ipnsCid = cancelled.partialResult().cid();
            failure.set("disconnect");
            var lost = expectThrows(PackagePublisher.PartialPublishException.class, "IPNS response lost",
                    () -> PackagePublisher.publish(data, root, pack, pubKey.keyId(), ipnsKey.keyId(),
                            false, true, null, null, null, null, null, false));
            check(lost.reason() == PackagePublisher.PublishOutcomeReason.REMOTE_OUTCOME_UNKNOWN, "unknown remote outcome");
            failure.set("name");
            var partial = JsonCodec.parseObject(cli(data, 1, "publish", "--dir", pack.toString(),
                    "--key", pubKey.keyId(), "--ipns-key", ipnsKey.keyId(), "--no-mfs", "--ipns"));
            check(Boolean.FALSE.equals(partial.get("ok")) && Boolean.TRUE.equals(partial.get("partial"))
                    && "FAILED".equals(partial.get("reason")) && partial.get("error").toString().contains("IPNS name")
                    && ipnsCid.equals(JsonCodec.asObject(partial, "partialResult").get("cid")), "CLI partial response");
            failure.set("value");
            int before = uploads.get();
            expectIOException("IPNS value", () -> PackagePublisher.publishIpnsOnly(data, root, "epic", ipnsCid,
                    ipnsKey.keyId(), null, null, null, null));
            check(!ChickPkgConfig.State.load(data).published.get("epic").ipnsPublished, "mismatched value rejected");
            failure.set("");
            var retry = JsonCodec.parseObject(cli(data, 0, "publish-ipns-only", "--id", "epic", "--cid", ipnsCid,
                    "--ipns-key", ipnsKey.keyId(), "--lifetime", "24h", "--confirm-peer", "test-peer"));
            check(uploads.get() == before && ipnsKey.ipnsId().equals(retry.get("ipnsId")), "IPNS-only retry");
            Files.writeString(payload, "changed");
            check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.DIRTY
                    && ChickPkgConfig.State.load(data).published.get("epic").ipnsPublished, "independent local and IPNS state");
            Files.writeString(idxFile, "{");
            check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.INVALID
                    && ChickPkgConfig.State.load(data).published.get("epic").ipnsPublished, "invalid local and published IPNS");
            cli(data, 0, "publish", "--dir", copy.toString(), "--key", altPubKey.keyId(), "--allow-republish-change", "--no-mfs");
            var replaced = ChickPkgConfig.State.load(data).published.get("epic");
            check(replaced.keyName.equals("author2") && Path.of(replaced.localDir).equals(copy)
                    && replaced.signedAtEpochMs > record.signedAtEpochMs && !pinnedUpload.get(), "confirmed replacement");
        } finally {
            server.stop(0);
        }
    }

    record ConsumerPack(ChickPkgIndex index, PackageSigner.SignedEnvelope envelope) {}

    /** Writes a package source tree with its derived index (and optional signature) and serves it under cid. */
    static ConsumerPack consumerPack(Path dir, String id, String cid, String extraToml, Map<String, String> files,
            ChickPkgKeyStore.KeyRecord key, Path keyHome, Map<String, String> bodies,
            Map<String, List<Map<String, Object>>> ls) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(ChickPkgToml.FILE_NAME),
                "schema=1\nid='" + id + "'\nname='" + id + "'\nversion='2026-1-1'\n" + extraToml);
        for (var e : files.entrySet()) {
            Path p = dir.resolve(e.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, e.getValue());
        }
        var index = ChickPkgIndex.fromScan(BgaClassifier.scanLocalPackage(dir, keyHome), dir);
        Files.writeString(dir.resolve(ChickPkgIndex.FILE_NAME), index.toJson());
        var envelope = key == null ? null : LocalPackageSigner.signLocalPackage(dir, keyHome, key, 0L);
        var links = new ArrayList<Map<String, Object>>();
        try (var list = Files.list(dir)) {
            for (Path p : list.sorted().toList())
                links.add(Map.of("Name", p.getFileName().toString(), "Type", Files.isDirectory(p) ? 1 : 2, "Hash", cid));
        }
        ls.put(cid, links);
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList())
                bodies.put(cid + "/" + dir.relativize(p).toString().replace('\\', '/'), Files.readString(p));
        }
        return new ConsumerPack(envelope == null ? index : index.withSignature(envelope), envelope);
    }

    private static HttpServer startCountingKubo(Map<String, String> bodies, Map<String, List<Map<String, Object>>> ls,
            Map<String, AtomicInteger> cats) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "consumer-kubo");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/api/v0/", ex -> {
            String arg = first(parseQuery(ex.getRequestURI().getRawQuery()), "arg");
            switch (ex.getRequestURI().getPath()) {
                case "/api/v0/cat" -> {
                    cats.computeIfAbsent(arg, k -> new AtomicInteger()).incrementAndGet();
                    String body = bodies.get(arg);
                    if (body == null) sendText(ex, 404, "not found: " + arg);
                    else sendText(ex, 200, body);
                }
                case "/api/v0/ls" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Objects",
                        List.of(Map.of("Links", ls.getOrDefault(arg, List.of()))))));
                case "/api/v0/pin/ls" -> sendText(ex, 500, "not pinned");
                case "/api/v0/pin/add", "/api/v0/pin/update", "/api/v0/pin/rm" -> sendText(ex, 200, "{\"Pins\":[]}");
                default -> sendText(ex, 404, "unknown");
            }
        });
        server.start();
        return server;
    }

    private static int catsOf(Map<String, AtomicInteger> cats, String cidPath) {
        var count = cats.get(cidPath);
        return count == null ? 0 : count.get();
    }

    /** Payload transfers for a root CID, excluding the root metadata files. */
    private static int payloadCats(Map<String, AtomicInteger> cats, String cid) {
        int total = 0;
        for (var e : cats.entrySet()) {
            if (e.getKey().startsWith(cid + "/") && !PathSafety.isReservedMetadataPath(e.getKey().substring(cid.length() + 1)))
                total += e.getValue().get();
        }
        return total;
    }

    private static String downloadRequest(long id, String sha256, String url) {
        return JsonCodec.stringify(Map.of("jsonrpc", "2.0", "id", id, "method", "download",
                "params", Map.of("sha256", sha256, "hints", Map.of("url", url))));
    }

    private static String chartResolve(long id, String paramsJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"chart.resolve\",\"params\":" + paramsJson + "}";
    }

    /** Interactive stdio daemon: requests can be interleaved with lock changes made by the test thread. */
    private static final class DaemonSession implements AutoCloseable {
        private final PipedOutputStream stdin = new PipedOutputStream();
        private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final Map<Object, Map<String, Object>> responses = new HashMap<>();
        private final List<Map<String, Object>> jobStatuses = new ArrayList<>();
        private final Thread thread;

        DaemonSession(Path data, Path game) throws IOException {
            var in = new PipedInputStream(stdin, 1 << 16);
            var out = new OutputStream() {
                private final ByteArrayOutputStream line = new ByteArrayOutputStream();

                @Override
                public synchronized void write(int b) {
                    if (b != '\n') {
                        line.write(b);
                        return;
                    }
                    lines.add(line.toString(StandardCharsets.UTF_8));
                    line.reset();
                }
            };
            thread = new Thread(() -> {
                try {
                    new StdioDaemon(data, game, in, out, System.err).run();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, "consumer-daemon");
            thread.setDaemon(true);
            thread.start();
        }

        void send(String json) throws IOException {
            stdin.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        }

        Map<String, Object> await(long id, long timeoutMs) throws Exception {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!responses.containsKey(id)) {
                if (!pump(deadline - System.currentTimeMillis()))
                    throw new AssertionError("No response for request " + id);
            }
            return responses.get(id);
        }

        /** Waits for a chickpkg/jobStatus notification with the given terminal or running jobState. */
        Map<String, Object> awaitJob(String jobId, String jobState, long timeoutMs) throws Exception {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (jobStatus(jobId, jobState) == null) {
                if (!pump(deadline - System.currentTimeMillis()))
                    throw new AssertionError("No " + jobState + " status for job " + jobId);
            }
            return jobStatus(jobId, jobState);
        }

        /** Non-blocking: the latest matching status already received, or null. */
        Map<String, Object> jobStatus(String jobId, String jobState) throws Exception {
            while (pump(0)) {
                // drain lines that already arrived
            }
            for (var status : jobStatuses) {
                if (jobId.equals(status.get("jobId")) && jobState.equals(status.get("jobState"))) return status;
            }
            return null;
        }

        private boolean pump(long timeoutMs) throws InterruptedException {
            String line = timeoutMs <= 0 ? lines.poll() : lines.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (line == null) return false;
            var msg = JsonCodec.parseObject(line);
            if (msg.get("id") != null && (msg.containsKey("result") || msg.containsKey("error")))
                responses.put(msg.get("id"), msg);
            if ("chickpkg/jobStatus".equals(msg.get("method"))) jobStatuses.add(JsonCodec.asObject(msg, "params"));
            return true;
        }

        @Override
        public void close() throws Exception {
            send("{\"jsonrpc\":\"2.0\",\"id\":999,\"method\":\"shutdown\"}");
            await(999, 15000);
            stdin.close();
            thread.join(15000);
        }
    }

    private static void testConsumerEpic() throws Exception {
        check(PackageSigner.PAYLOAD_HEADER.equals("chick-pkg-sig-v4"), "wire header");
        for (String name : List.of(ChickPkgToml.FILE_NAME, "chick-pkg-sig.json", ChickPkgIndex.FILE_NAME)) {
            for (String variant : List.of(name, name.toUpperCase(Locale.ROOT),
                    Character.toUpperCase(name.charAt(0)) + name.substring(1, 6) + name.substring(6).toUpperCase(Locale.ROOT)))
                check(PathSafety.isReservedMetadataPath(variant) && PathSafety.isReservedMetadataPath(variant + "/song.bms")
                        && !PathSafety.isReservedMetadataPath("song/" + variant),
                        "reserved root metadata: " + variant);
        }
        check(PathSafety.isRetiredMetadata("Chick-Pkg.Sig.Json")
                && !PathSafety.isReservedMetadataPath("nested/chick-pkg.sig.json"), "retired root name");
        Path obsoleteRoot = Files.createTempDirectory("obsolete-sig");
        try {
            Files.writeString(obsoleteRoot.resolve(ChickPkgToml.FILE_NAME), "schema=1\nid='obsolete'\nversion='2026-1-1'\n");
            Files.writeString(obsoleteRoot.resolve("a.txt"), "a");
            check(BgaClassifier.scanLocalPackage(obsoleteRoot).files().containsKey("a.txt"), "clean pack scans");
            Files.writeString(obsoleteRoot.resolve("chick-pkg.sig.json"), "{}");
            expectIOException("Retired package metadata: chick-pkg.sig.json",
                    () -> BgaClassifier.scanLocalPackage(obsoleteRoot));
        } finally {
            WalUpdater.deleteTree(obsoleteRoot);
        }
        var tool = JsonCodec.parseObject(Files.readString(Path.of("tool.json"), StandardCharsets.UTF_8));
        var caps = JsonCodec.asObject(tool, "capabilities");
        check(List.of(1L).equals(caps.get("chart.resolve")) && List.of(1L).equals(caps.get("song.download"))
                && List.of(1L).equals(caps.get("library.notify")) && tool.containsKey("gui") && tool.containsKey("rpc")
                && !tool.containsKey("panel"), "tool.json declares chart.resolve");

        Path root = Files.createTempDirectory("consumer-epic");
        var bodies = new ConcurrentHashMap<String, String>();
        var ls = new ConcurrentHashMap<String, List<Map<String, Object>>>();
        var cats = new ConcurrentHashMap<String, AtomicInteger>();
        HttpServer server = startCountingKubo(bodies, ls, cats);
        try {
            Path data = Files.createDirectory(root.resolve("data"));
            Path keyHome = Files.createDirectory(root.resolve("keys-home"));
            Path ipfs = root.resolve("ipfs");
            var signer = ChickPkgKeyStore.generateKey(keyHome, "consumer", KeyScope.publisher);
            String cidA = "b" + "k".repeat(58);
            String cidB = "b" + "m".repeat(58);
            String cidG = "b" + "n".repeat(58);
            String chartA = "#TITLE A\n#ARTIST consumer\n";
            String chartB = "#TITLE B\n";
            String chartD = "#TITLE D\n";
            String shaA = sha256(chartA);
            String shaB = sha256(chartB);
            String shaD = sha256(chartD);
            String md5A = md5(chartA);
            String md5B = md5(chartB);
            var alphaFiles = new LinkedHashMap<String, String>();
            alphaFiles.put("songA/a.bms", chartA);
            alphaFiles.put("songA/a.ogg", "ogg-a");
            alphaFiles.put("songA/movie.mp4", "video-a");
            alphaFiles.put("songA/nested/other.bms", "#TITLE Nested\n");
            alphaFiles.put("songA/nested/sounds/other.wav", "other");
            alphaFiles.put("root.bms", "#TITLE Root\n");
            alphaFiles.put("sounds/root.wav", "root");
            alphaFiles.put("songB/b.bms", chartB);
            alphaFiles.put("songB/b.wav", "wav-b");
            alphaFiles.put("songD/d.bms", chartD);
            var alpha = consumerPack(root.resolve("src-alpha"), "alpha", cidA, "", alphaFiles, signer, keyHome, bodies, ls);
            var betaFiles = new LinkedHashMap<String, String>();
            betaFiles.put("songB/b.bms", chartB);
            for (int i = 0; i < 33; i++) betaFiles.put(String.format("songC/c%02d.bms", i), "#TITLE C" + i + "\n");
            consumerPack(root.resolve("src-beta"), "beta", cidB, "[sabun]\norg_md5=['" + md5A + "']\n", betaFiles,
                    null, keyHome, bodies, ls);
            consumerPack(root.resolve("src-gamma"), "gamma", cidG, "",
                    Map.of("songB/b.bms", chartB, "songB/b.wav", "wav-b"), signer, keyHome, bodies, ls);

            String indexJson = alpha.index().toJson();
            check(ChickPkgIndex.parse(indexJson).charts().size() == 5, "index round trip");
            expectIOException("Chart disagrees", () -> ChickPkgIndex.parse(indexJson.replaceFirst(shaA, sha256("other"))));
            expectIOException("Invalid or duplicate chart path",
                    () -> ChickPkgIndex.parse(indexJson.replace("songA/a.bms", "songA/a.txt")));
            var badChart = new ChickPkgManifest.FileEntry("a.txt", 0, sha256(""), ChickPkgManifest.Category.CHART, false);
            var badScan = new BgaClassifier.ClassifiedPackage(ChickPkgToml.parse(META), Map.of("a.txt", badChart),
                    List.of(), List.of());
            expectIOException("Invalid chart path", () -> ChickPkgIndex.fromScan(badScan, root));

            // index_only stores the verified generation (index + signature) without downloading songs.
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            var cids = Map.of("alpha", cidA, "beta", cidB, "gamma", cidG);
            for (String id : List.of("beta", "gamma", "alpha"))
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(id, id, cids.get(id), true,
                        ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.index_only));
            cfg.save(data);
            var svc = new PackageService(data, root);
            svc.syncSubscriptions(null, null, null);
            for (var e : cids.entrySet()) {
                check(Files.isRegularFile(data.resolve("indexes/" + e.getKey() + ".json"))
                        && Files.notExists(ipfs.resolve(e.getKey())) && payloadCats(cats, e.getValue()) == 0
                        && catsOf(cats, e.getValue() + "/" + ChickPkgIndex.FILE_NAME) == 1,
                        "index_only resolves metadata only: " + e.getKey());
            }
            check(PackageIndexStore.loadIndex(data, "alpha").orElseThrow().signed()
                    && PackageIndexStore.loadIndex(data, "gamma").orElseThrow().signed()
                    && !PackageIndexStore.loadIndex(data, "beta").orElseThrow().signed(),
                    "embedded signatures stored in package indexes");
            check(ChickPkgConfig.State.load(data).packages.get("alpha").files.isEmpty(), "no installed files");

            // A syntactically valid cache and leftover state do not constitute a subscription.
            String ghostSha = sha256("ghost");
            Files.writeString(data.resolve("indexes/ghost.json"), Files.readString(data.resolve("indexes/beta.json"))
                    .replace("beta", "ghost").replace(shaB, ghostSha));
            check(PackageIndexStore.loadIndex(data, "ghost").orElseThrow().index().charts().stream()
                    .anyMatch(c -> ghostSha.equals(c.sha256())), "valid orphan index fixture");
            var initial = ChickPkgConfig.State.load(data);
            var ghost = new ChickPkgConfig.State.PackageRecord();
            ghost.id = ghost.name = "ghost";
            ghost.address = ghost.resolvedCid = cidB;
            initial.packages.put("ghost", ghost);
            initial.packages.get("alpha").resolvedCid = cidB;
            initial.save(data);
            expectThrows(PackageService.NotFoundException.class, "orphan download",
                    () -> svc.downloadByRequest(ghostSha, null, null, null, List.of(), null, null));
            check(payloadCats(cats, cidB) == 0, "orphan does not fetch payload");

            // Read-only lookup ignores the data lock.
            var lookup = ChartDownloadService.readOnly(data, root);
            check("not_found".equals(lookup.resolveReadOnly(shaA, null, false).status()), "mismatched resolved CID");
            initial.packages.get("alpha").resolvedCid = cidA;
            initial.save(data);
            try (var held = ChickPkgConfig.acquireDataLock(data)) {
                var hit = lookup.resolveReadOnly(shaB.toUpperCase(Locale.ROOT), null, false);
                check("index_hit".equals(hit.status()) && !hit.truncated()
                        && hit.candidates().stream().map(ChartDownloadService.Candidate::packageId).toList()
                                .equals(List.of("gamma", "alpha", "beta"))
                        && hit.candidates().stream().allMatch(c -> "direct".equals(c.kind())
                                && "songB/b.bms".equals(c.relativePath()) && !c.stale())
                        && hit.candidates().get(0).signed() && !hit.candidates().get(2).signed()
                        && cidG.equals(hit.candidates().get(0).rootCid()), "signed packs first, then config order");
                var parents = lookup.resolveReadOnly(null, md5A, true);
                check("index_hit".equals(parents.status()) && parents.truncated() && parents.candidates().size() == 32
                        && parents.candidates().get(0).equals(
                                new ChartDownloadService.Candidate("alpha", "songA/a.bms", "direct", cidA, true, false))
                        && parents.candidates().stream().skip(1)
                                .allMatch(c -> "parent".equals(c.kind()) && "beta".equals(c.packageId())),
                        "org_md5 parents follow direct matches, capped at 32");
                check(lookup.resolveReadOnly(null, md5A, false).candidates().size() == 1, "parents only on request");
                check("not_found".equals(lookup.resolveReadOnly(sha256("missing"), md5B, false).status()),
                        "sha256 never falls back to md5");
                check("not_found".equals(lookup.resolveReadOnly(sha256("missing"), null, true).status()),
                        "sha256 alone never falls back to org_md5");
                check(lookup.resolveReadOnly(sha256("missing"), md5A, true).candidates().stream()
                        .anyMatch(c -> "parent".equals(c.kind())), "explicit MD5 can select a parent");
                for (String[] bad : new String[][] { {null, null}, {"abc", null}, {null, shaB}, {shaB + "0", null},
                        {"g".repeat(64), null} })
                    expectThrows(IllegalArgumentException.class, "invalid lookup",
                            () -> lookup.resolveReadOnly(bad[0], bad[1], false));
                Files.writeString(data.resolve("tx.journal"), "{}");
                check("stale_local".equals(lookup.resolveReadOnly(shaB, null, false).status()), "journal reports stale_local");
                Files.delete(data.resolve("tx.journal"));
            }

            String url = "https://example.com/chart";
            Path gammaB = ipfs.resolve("gamma/songB/b.bms").toAbsolutePath().normalize();
            try (var session = new DaemonSession(data, root)) {
                session.send(JsonCodec.stringify(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize",
                        "params", Map.of("protocolVersion", 1, "bmsRoots", List.of(ipfs.toString()), "capabilities", Map.of()))));
                var init = session.await(1, 10000);
                check(init.containsKey("result") && !JsonCodec.stringify(init).contains("chart.resolve"),
                        "initialize does not duplicate tool.json capabilities");
                session.send(chartResolve(4, "{\"sha256\":\"" + ghostSha + "\"}"));
                check("not_found".equals(JsonCodec.asObject(session.await(4, 5000), "result").get("status")),
                        "chart.resolve ignores orphaned indexes");
                session.send(downloadRequest(2, shaB, url));
                var lazy = JsonCodec.asObject(session.await(2, 30000), "result");
                check(lazy != null && List.of(gammaB.toString()).equals(lazy.get("files")), "lazy install returns installed chart");
                check(catsOf(cats, cidG + "/songB/b.bms") == 1 && catsOf(cats, cidG + "/songB/b.wav") == 1
                        && payloadCats(cats, cidG) == 2 && Files.notExists(data.resolve("pending-added.jsonl")),
                        "song-unit download without library/added queue");
                var gamma = ChickPkgConfig.State.load(data).packages.get("gamma");
                check("PARTIAL".equals(gamma.installedScope) && cidG.equals(gamma.lastCid)
                        && gamma.files.keySet().equals(Set.of("songB/b.bms", "songB/b.wav"))
                        && "songB/b.bms".equals(gamma.chartHashIndex.get("sha256:" + shaB)), "PARTIAL_APPLY record");

                try (var held = ChickPkgConfig.acquireDataLock(data)) {
                    session.send(chartResolve(3, "{\"sha256\":\"" + shaB + "\"}"));
                    var local = JsonCodec.asObject(session.await(3, 5000), "result");
                    var top = (Map<?, ?>) JsonCodec.asList(local, "candidates").get(0);
                    check("local_hit".equals(local.get("status")) && "gamma".equals(top.get("packageId"))
                            && "direct".equals(top.get("kind")) && cidG.equals(top.get("rootCid")),
                            "chart.resolve local hit while the lock is held");
                    String[] invalid = { "{}", "{\"sha256\":\"abc\"}", "{\"sha256\":123}",
                            "{\"md5\":\"" + md5B + "\",\"includeParent\":\"yes\"}", "{\"md5\":\"" + shaB + "\"}" };
                    for (int i = 0; i < invalid.length; i++) {
                        session.send(chartResolve(10 + i, invalid[i]));
                        var error = JsonCodec.asObject(session.await(10 + i, 5000), "error");
                        check(error != null && Long.valueOf(StdioDaemon.ERR_INVALID_PARAMS).equals(error.get("code")),
                                "invalid chart.resolve params " + invalid[i]);
                    }
                    session.send(chartResolve(20, "{\"sha256\":\"" + sha256("missing") + "\",\"md5\":\"" + md5B + "\"}"));
                    check("not_found".equals(JsonCodec.asObject(session.await(20, 5000), "result").get("status")),
                            "no md5 substitution over RPC");
                    session.send(chartResolve(21, "{\"md5\":\"" + md5A + "\",\"includeParent\":true}"));
                    var withParents = JsonCodec.asObject(session.await(21, 5000), "result");
                    check(Boolean.TRUE.equals(withParents.get("truncated"))
                            && JsonCodec.asList(withParents, "candidates").stream()
                                    .anyMatch(c -> "parent".equals(((Map<?, ?>) c).get("kind"))), "RPC parent candidates");
                    session.send(downloadRequest(22, shaB, url));
                    Thread.sleep(150);
                }
                check(List.of(gammaB.toString()).equals(JsonCodec.asObject(session.await(22, 5000), "result").get("files")),
                        "download waits for a briefly held lock");

                var held = ChickPkgConfig.acquireDataLock(data);
                try {
                    session.send(downloadRequest(30, shaB, url));
                    session.send(chartResolve(31, "{\"sha256\":\"" + shaB + "\"}"));
                    check("local_hit".equals(JsonCodec.asObject(session.await(31, 1500), "result").get("status")),
                            "control lane answers while a download waits");
                    // Let the daemon release WAL first so the sync times out specifically on L0.
                    var error = JsonCodec.asObject(session.await(30, 10000), "error");
                    var sync = new FutureTask<>(() -> {
                        long start = System.nanoTime();
                        expectThrows(AtomicFiles.LockBusyException.class, "sync L0 contention",
                                () -> svc.syncSubscriptions(null, null, null));
                        return System.nanoTime() - start;
                    });
                    new Thread(sync, "sync-l0-contention").start();
                    long syncWaitNs = sync.get(6, TimeUnit.SECONDS);
                    check(syncWaitNs >= 1_500_000_000L && syncWaitNs < 5_000_000_000L,
                            "sync waits up to bounded 2s L0 backoff: " + (syncWaitNs / 1_000_000L) + "ms");
                    long tImmediate = System.nanoTime();
                    expectIOException("already in progress",
                            () -> ChickPkgConfig.appendPendingAddedCharts(data, List.of(gammaB)));
                    check(System.nanoTime() - tImmediate < 1_000_000_000L, "outbox writes fail without waiting");
                    var cliSync = JsonCodec.parseObject(cli(data, 1, "sync"));
                    check(cliSync.get("error").toString().contains("already in progress"), "CLI sync times out on L0");
                    var cliLookup = JsonCodec.parseObject(cli(data, 0, "lookup", "--game-dir", root.toString(),
                            "--sha256", shaB));
                    check(Boolean.TRUE.equals(cliLookup.get("ok")) && "local_hit".equals(cliLookup.get("status")),
                            "CLI lookup is lock-free");
                    check(error != null && Long.valueOf(StdioDaemon.ERR_PLACEMENT).equals(error.get("code"))
                            && error.get("message").toString().contains("2000 ms")
                            && url.equals(JsonCodec.asObject(error, "data").get("fallbackUrl")),
                            "lock timeout maps to -32004 with fallbackUrl");
                } finally {
                    held.close();
                }
                Files.writeString(data.resolve("tx.journal"), "{}");
                session.send(chartResolve(40, "{\"sha256\":\"" + shaB + "\"}"));
                check("stale_local".equals(JsonCodec.asObject(session.await(40, 5000), "result").get("status")),
                        "chart.resolve reports stale_local during a transaction");
                Files.delete(data.resolve("tx.journal"));
            }

            Files.writeString(gammaB, "#TITLE X\n");
            var tampered = lookup.resolveReadOnly(shaB, null, false);
            check("index_hit".equals(tampered.status()) && "gamma".equals(tampered.candidates().get(0).packageId()),
                    "local_hit requires matching bytes on disk");
            Files.writeString(gammaB, chartB);
            check("local_hit".equals(lookup.resolveReadOnly(shaB, null, false).status()), "restored local hit");
            var deduped = lookup.resolveReadOnly(shaB, null, false).candidates();
            check(deduped.stream().filter(c -> "gamma".equals(c.packageId())).count() == 1
                    && deduped.stream().map(c -> c.packageId() + "\0" + c.relativePath().toLowerCase(Locale.ROOT) + "\0" + c.kind())
                            .distinct().count() == deduped.size(), "local and index hits are deduplicated");

            // Lazy song-unit installs (include_bga=false) preserve everything outside the song.
            ChickPkgConfig.update(data, c -> c.includeBga = false);
            Path alphaDir = ipfs.resolve("alpha");
            Path indexFile = data.resolve("indexes/alpha.json");
            String indexText = Files.readString(indexFile);
            // Tamper outside the requested song to prove the entire generation is checked before fetching.
            Files.writeString(indexFile, indexText.replace(sha256("wav-b"), sha256("other")));
            expectThrows(PackageService.NotFoundException.class, "tampered index",
                    () -> svc.downloadByRequest(shaA, null, null, null, List.of(), null, null));
            Files.writeString(indexFile, indexText);
            var invalidStored = JsonCodec.parseObject(indexText);
            var invalidIdxObj = JsonCodec.asObject(invalidStored, "index");
            var invalidSigObj = JsonCodec.asObject(invalidIdxObj, "signature");
            invalidSigObj.put("signature", Base64.getEncoder().encodeToString(new byte[64]));
            Files.writeString(indexFile, JsonCodec.stringifyPretty(invalidStored));
            expectThrows(PackageService.NotFoundException.class, "tampered signature",
                    () -> svc.downloadByRequest(shaA, null, null, null, List.of(), null, null));
            Files.writeString(indexFile, indexText);
            var state = ChickPkgConfig.State.load(data);
            state.packages.get("alpha").installRoot = root.resolve("different-root").toString();
            state.save(data);
            expectIOException("Refusing partial install across different installRoot",
                    () -> svc.downloadByRequest(shaA, null, null, null, List.of(), null, null));
            check(payloadCats(cats, cidA) == 0 && Files.notExists(alphaDir) && Files.notExists(data.resolve("tx.journal")),
                    "rejected installs never fetch or stage payload");
            state.packages.get("alpha").installRoot = ipfs.resolve(".").toString();
            state.save(data);
            var songA = svc.downloadByRequest(shaA, null, null, null, List.of(), null, null);
            check(songA.matchedCharts().equals(List.of(alphaDir.resolve("songA/a.bms").toAbsolutePath().normalize()))
                    && Files.isRegularFile(alphaDir.resolve("songA/a.ogg"))
                    && Files.notExists(alphaDir.resolve("songA/movie.mp4")) && Files.notExists(alphaDir.resolve("songB"))
                    && payloadCats(cats, cidA) == 2, "lazy install fetches only the song and honors include_bga");
            check(Files.notExists(alphaDir.resolve("songA/nested")), "nested independent song stays uninstalled");
            state = ChickPkgConfig.State.load(data);
            state.packages.get("alpha").lastCid = cidB;
            state.packages.get("alpha").installedScope = "FULL";
            state.packages.get("alpha").pinnedCid = cidA;
            state.save(data);
            Files.writeString(alphaDir.resolve("notes.txt"), "user notes");
            svc.downloadByRequest(null, md5(chartD), null, null, List.of(), null, null);
            var alphaRec = ChickPkgConfig.State.load(data).packages.get("alpha");
            check(Files.isRegularFile(alphaDir.resolve("songD/d.bms")) && Files.isRegularFile(alphaDir.resolve("songA/a.bms"))
                    && Files.readString(alphaDir.resolve("notes.txt")).equals("user notes")
                    && alphaRec.files.containsKey("songA/a.ogg") && alphaRec.files.containsKey("songD/d.bms")
                    && alphaRec.files.get("songA/movie.mp4").state() == ChickPkgConfig.FileState.EXCLUDED_BY_POLICY
                    && alphaRec.chartHashIndex.containsKey("sha256:" + shaA)
                    && alphaRec.chartHashIndex.containsKey("sha256:" + shaD)
                    && cidA.equals(alphaRec.pinnedCid) && "PARTIAL".equals(alphaRec.installedScope)
                    && Files.notExists(data.resolve("pending-added.jsonl")),
                    "PARTIAL_APPLY preserves out-of-scope files, index entries and pins");
            state = ChickPkgConfig.State.load(data);
            state.packages.get("alpha").pinnedCid = "";
            state.packages.get("alpha").lastCid = cidA;
            state.save(data);
            svc.downloadByRequest(sha256(alphaFiles.get("root.bms")), null, null, null, List.of(), null, null);
            check(Files.isRegularFile(alphaDir.resolve("sounds/root.wav")) && Files.notExists(alphaDir.resolve("songB"))
                    && Files.notExists(alphaDir.resolve("songA/nested")), "root chart owns only its companion subtree");
            var full = PackageService.OfflineVerifyMode.FULL;
            check(svc.verifyOffline("alpha", PackageService.OfflineVerifyMode.INSTALLED_ONLY).status()
                    == PackageService.OfflineVerifyStatus.PASS, "INSTALLED_ONLY passes a lazy partial install");
            check(svc.verifyOffline("alpha", full).status() == PackageService.OfflineVerifyStatus.INCOMPLETE,
                    "FULL reports a partial install incomplete");

            // Promotion installs the remaining files exactly once; the signature stays in the data directory.
            svc.convertSubscriptionSource("alpha", cidA, ChickPkgConfig.SourceKind.snapshot,
                    ChickPkgConfig.SubscriptionMode.full_install, false);
            svc.syncSubscriptions("alpha", null, null);
            alphaRec = ChickPkgConfig.State.load(data).packages.get("alpha");
            check("NON_BGA".equals(alphaRec.installedScope) && Files.isRegularFile(alphaDir.resolve("songB/b.wav"))
                    && catsOf(cats, cidA + "/songB/b.wav") == 1 && catsOf(cats, cidA + "/songA/a.bms") == 1
                    && catsOf(cats, cidA + "/songA/movie.mp4") == 0
                    && Files.isRegularFile(data.resolve("indexes/alpha.json"))
                    && Files.notExists(alphaDir.resolve("chick-pkg-sig.json"))
                    && Files.notExists(alphaDir.resolve(ChickPkgIndex.FILE_NAME)), "full_install promotion");
            check(svc.verifyOffline("alpha", full).status() == PackageService.OfflineVerifyStatus.INCOMPLETE
                    && svc.verifyOffline("alpha", PackageService.OfflineVerifyMode.NON_BGA).status()
                            == PackageService.OfflineVerifyStatus.PASS, "NON_BGA passes with excluded BGA");
            ChickPkgConfig.update(data, c -> c.includeBga = true);
            svc.syncSubscriptions("alpha", null, null);
            alphaRec = ChickPkgConfig.State.load(data).packages.get("alpha");
            check("FULL".equals(alphaRec.installedScope) && catsOf(cats, cidA + "/songA/movie.mp4") == 1
                    && svc.verifyOffline("alpha", full).status() == PackageService.OfflineVerifyStatus.PASS,
                    "FULL passes on a complete install");

            // Self-verification rehashes even when the stat cache still matches size and mtime.
            Path wav = alphaDir.resolve("songB/b.wav");
            var mtime = Files.getLastModifiedTime(wav);
            Files.writeString(wav, "wav-X");
            Files.setLastModifiedTime(wav, mtime);
            var cached = PackageIndexStore.loadStatCache(data, "alpha", cidA, alphaRec.signedFilesDigest,
                    alphaRec.installRoot).get("songB/b.wav");
            check(cached != null && cached.size() == Files.size(wav)
                    && cached.mtimeMs() == Files.getLastModifiedTime(wav).toMillis(), "stat cache matches tampered file");
            var tamper = svc.verifyOffline("alpha", full);
            check(tamper.status() == PackageService.OfflineVerifyStatus.FAIL
                    && tamper.tamperedFiles().equals(List.of("songB/b.wav")), "verifyOffline bypasses the stat cache");
            Files.writeString(wav, "wav-b");
            Files.setLastModifiedTime(wav, mtime);

            indexText = Files.readString(indexFile);
            var env = alpha.envelope();
            Files.writeString(indexFile, indexText.replace(env.signatureB64(),
                    Base64.getEncoder().encodeToString(new byte[64])));
            check(svc.verifyOffline("alpha", full).status() == PackageService.OfflineVerifyStatus.FAIL, "signature tamper");
            Files.writeString(indexFile, indexText);
            String wavSha = sha256("wav-b");
            check(indexText.contains(wavSha) && indexText.contains(env.filesDigest()), "stored generation fields");
            Files.writeString(indexFile, indexText.replace(wavSha, sha256("other")));
            check(svc.verifyOffline("alpha", full).status() == PackageService.OfflineVerifyStatus.FAIL, "digest tamper");
            Files.writeString(indexFile, indexText.replace(env.filesDigest(), sha256("other")));
            check(svc.verifyOffline("alpha", full).status() == PackageService.OfflineVerifyStatus.FAIL,
                    "embedded filesDigest tamper");
            Files.writeString(indexFile, indexText);
            check(svc.verifyOffline("alpha", full).status() == PackageService.OfflineVerifyStatus.PASS, "restored");

            Path ogg = alphaDir.resolve("songA/a.ogg");
            Files.writeString(ogg, "ogg-a edited by user");
            Files.delete(alphaDir.resolve("songA/movie.mp4"));
            svc.syncSubscriptions("alpha", null, null);
            var drift = svc.verifyOffline("alpha", full);
            check(drift.status() == PackageService.OfflineVerifyStatus.DRIFT
                    && drift.driftFiles().containsAll(List.of("songA/a.ogg", "songA/movie.mp4"))
                    && Files.readString(ogg).equals("ogg-a edited by user"), "user edit and delete are DRIFT");
            var cliDrift = JsonCodec.parseObject(cli(data, 1, "verify-offline", "--id", "alpha",
                    "--game-dir", root.toString(), "--mode", "full"));
            check("DRIFT".equals(cliDrift.get("status")) && Boolean.FALSE.equals(cliDrift.get("ok"))
                    && "full".equals(cliDrift.get("mode")) && "alpha".equals(cliDrift.get("id")), "CLI verify-offline DRIFT");
            var cliPass = JsonCodec.parseObject(cli(data, 0, "verify-offline", "--id", "gamma",
                    "--game-dir", root.toString(), "--mode", "installed_only"));
            check("PASS".equals(cliPass.get("status")) && Boolean.TRUE.equals(cliPass.get("ok"))
                    && cliPass.keySet().containsAll(List.of("detail", "driftFiles", "missingFiles", "tamperedFiles")),
                    "CLI verify-offline PASS");

            for (String rel : alphaFiles.keySet())
                check(catsOf(cats, cidA + "/" + rel) == 1, "alpha payload transferred exactly once: " + rel);
            check(payloadCats(cats, cidG) == 2 && payloadCats(cats, cidB) == 0, "no repeated or unneeded transfers");

            // Downgrade keeps installed files; offline resolution marks the generation stale.
            svc.convertSubscriptionSource("alpha", cidA, ChickPkgConfig.SourceKind.snapshot,
                    ChickPkgConfig.SubscriptionMode.index_only, false);
            svc.syncSubscriptions("alpha", null, null);
            alphaRec = ChickPkgConfig.State.load(data).packages.get("alpha");
            check(Files.isRegularFile(alphaDir.resolve("songB/b.bms")) && Files.readString(ogg).equals("ogg-a edited by user")
                    && alphaRec.lifecycle == ChickPkgConfig.PackageLifecycle.INSTALLED
                    && cidA.equals(alphaRec.pendingIndexCid), "index_only downgrade keeps installed files");
            long resolvedAt = alphaRec.resolvedAtEpochMs;
            server.stop(0);
            var offline = svc.syncSubscriptions("alpha", null, null);
            alphaRec = ChickPkgConfig.State.load(data).packages.get("alpha");
            check(!alphaRec.stale && cidA.equals(alphaRec.resolvedCid) && alphaRec.resolvedAtEpochMs == resolvedAt
                    && offline.get(0).warnings().get(0).contains("Resolution failed")
                    && !PackageIndexStore.loadIndex(data, "alpha").orElseThrow().stale(),
                    "offline snapshot fallback keeps cached CID without marking stale");
            check(lookup.resolveReadOnly(shaD, null, false).candidates().stream()
                    .anyMatch(c -> "alpha".equals(c.packageId()) && !c.stale()),
                    "lookup keeps snapshot candidates non-stale");

            // Snapshot and subscription sources never inherit trust without confirmation.
            expectIOException("requires confirmation", () -> svc.convertSubscriptionSource("alpha", signer.ipnsId(),
                    ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install, false));
            expectIOException("requires confirmation", () -> svc.convertSubscriptionSource("alpha", cidB,
                    ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.index_only, false));
            check(Files.isRegularFile(indexFile) && signer.ipnsId().equals(
                    ChickPkgConfig.State.load(data).packages.get("alpha").trustedIpnsId), "refused conversion keeps trust");
            svc.convertSubscriptionSource("alpha", signer.ipnsId(), ChickPkgConfig.SourceKind.subscription,
                    ChickPkgConfig.SubscriptionMode.full_install, true);
            alphaRec = ChickPkgConfig.State.load(data).packages.get("alpha");
            var converted = ChickPkgConfig.load(data).subscriptions.stream().filter(s -> s.id().equals("alpha"))
                    .findFirst().orElseThrow();
            check(alphaRec.trustedIpnsId.isEmpty() && alphaRec.resolvedCid.isEmpty() && Files.notExists(indexFile)
                    && Files.isRegularFile(alphaDir.resolve("songA/a.bms"))
                    && converted.sourceKind() == ChickPkgConfig.SourceKind.subscription
                    && signer.ipnsId().equals(converted.source()), "confirmed conversion resets trust, keeps files");

            ChickPkgConfig.update(data, c -> c.debugLog = true);
            check(ChickPkgConfig.load(data).debugLog && Files.notExists(data.resolve("debug.log")), "debug enabled");
            cli(data, 0, "lookup", "--sha256", shaB, "--game-dir", root.toString());
            var badLookup = JsonCodec.parseObject(cli(data, 1, "lookup", "--sha256", "abc"));
            check(Boolean.FALSE.equals(badLookup.get("ok")), "CLI lookup rejects malformed hashes");
            check(Files.notExists(data.resolve("debug.log")), "CLI lookup never creates debug.log");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    // ---- Group 33: operator / seeder ----

    private static void testOperatorSeederEpic() throws Exception {
        Path root = Files.createTempDirectory("operator-epic");
        try {
            operatorStateAndRecovery(root.resolve("state"));
            operatorLockHierarchy(root.resolve("locks"));
            operatorPublisher(root.resolve("publish"));
            operatorSeeding(root.resolve("seeding"));
            operatorDaemon(root.resolve("daemon"));
            operatorDebugLogRotation(root.resolve("debuglog"));
        } finally {
            DebugLog.clearContext();
            DebugLog.configure(null, "cli", false);
            WalUpdater.deleteTree(root);
        }
    }

    /** #2 legacy protection, #7 nested extraFields and corrupt journal quarantine. */
    private static void operatorStateAndRecovery(Path data) throws Exception {
        Files.createDirectories(data);
        String legacy = "b" + "l".repeat(58);
        String legacyLeaf = "b" + "o".repeat(58);
        var state = ChickPkgConfig.State.load(data);
        state.legacyUnattributed.put("v1", new ChickPkgConfig.State.LegacyPinRecord(legacy, List.of(legacyLeaf)));
        var owner = new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.SUBSCRIPTION, "v1");
        check(state.isCidPinnedByOther("peer-op", owner, legacy) && state.isCidPinnedByOther("peer-op", owner, legacyLeaf)
                && state.isCidPinnedByOther("", owner, legacy) && state.isCidPinnedByOther(owner, legacyLeaf)
                && !state.isCidPinnedByOther("peer-op", owner, "b" + "z".repeat(58))
                && !state.isCidPinnedByOther(owner, "b" + "z".repeat(58)),
                "#2 legacyUnattributed protected for known and unknown peers");

        var rec = new ChickPkgConfig.State.PackageRecord();
        rec.id = rec.name = "fx";
        state.packages.put("fx", rec);
        var pub = new ChickPkgConfig.State.PublishedRecord();
        pub.id = "fxp";
        pub.cid = legacy;
        state.published.put("fxp", pub);
        state.peerState("peer-x").packages.put("fx", new ChickPkgConfig.State.PeerPinRecord());
        state.peerState("peer-x").published.put("fxp", new ChickPkgConfig.State.PeerPinRecord());
        state.save(data);
        Path stateFile = data.resolve("state.json");
        var json = JsonCodec.parseObject(Files.readString(stateFile));
        var future = Map.of("nodes", List.of("a", "b"));
        for (var target : extraFieldTargets(json)) {
            target.put("futureField", 1);
            target.put("futureObject", future);
        }
        Files.writeString(stateFile, JsonCodec.stringify(json));
        var reloaded = ChickPkgConfig.State.load(data);
        reloaded.lastReconciledEpochMs = 77;
        reloaded.packages.get("fx").name = "fx-renamed";
        reloaded.save(data);
        var saved = JsonCodec.parseObject(Files.readString(stateFile));
        for (var target : extraFieldTargets(saved))
            check(Long.valueOf(1).equals(JsonCodec.asLong(target, "futureField")) && future.equals(target.get("futureObject")),
                    "#7 nested unknown fields survive load/save: " + target);
        check("fx-renamed".equals(JsonCodec.asObject(JsonCodec.asObject(saved, "packages"), "fx").get("name")),
                "known fields still update");

        Path journal = data.resolve("tx.journal");
        String truncated = "{\"stage\":\"STAGING\"";
        Files.writeString(journal, truncated);
        expectIOException("Corrupt tx.journal", () -> ChickPkgConfig.State.load(data));
        var quarantined = JsonCodec.parseObject(cli(data, 0, "journal-quarantine"));
        Path moved = Path.of(quarantined.get("quarantinedPath").toString());
        check(Boolean.TRUE.equals(quarantined.get("ok")) && Files.notExists(journal)
                && moved.getFileName().toString().startsWith("tx.journal.corrupt-")
                && truncated.equals(Files.readString(moved)), "#7 CLI quarantines a corrupt journal");
        check(ChickPkgConfig.State.load(data).packages.containsKey("fx"), "#7 state loads after quarantine");
        Files.writeString(journal, "{\"stage\":\"STAGING\",\"packageId\":\"fx\",\"packageName\":\"fx\"}");
        expectIOException("Corrupt tx.journal", () -> ChickPkgConfig.State.load(data));
        Path second = PackageService.quarantineCorruptJournal(data);
        check(!second.equals(moved) && Files.notExists(journal) && Files.isRegularFile(moved),
                "#7 missing schemaVersion is quarantined without deleting earlier evidence");
        String valid = JsonCodec.stringify(Map.of("schemaVersion", 3, "stage", "STAGING",
                "packageId", "fx", "packageName", "fx"));
        Files.writeString(journal, valid);
        expectIOException("Refusing to quarantine valid tx.journal", () -> PackageService.quarantineCorruptJournal(data));
        var refused = JsonCodec.parseObject(cli(data, 1, "journal-quarantine"));
        check(Boolean.FALSE.equals(refused.get("ok")) && valid.equals(Files.readString(journal)),
                "#7 valid journal is never moved");
        Files.delete(journal);
    }

    private static List<Map<String, Object>> extraFieldTargets(Map<String, Object> json) {
        var peer = JsonCodec.asObject(JsonCodec.asObject(json, "kuboPeers"), "peer-x");
        return List.of(JsonCodec.asObject(JsonCodec.asObject(json, "packages"), "fx"),
                JsonCodec.asObject(JsonCodec.asObject(json, "published"), "fxp"),
                JsonCodec.asObject(JsonCodec.asObject(peer, "packages"), "fx"),
                JsonCodec.asObject(JsonCodec.asObject(peer, "published"), "fxp"));
    }

    /** #3 L1 -> L0 order, per-IPNS file locks across two JVMs, and L0 independence. */
    private static void operatorLockHierarchy(Path data) throws Exception {
        Files.createDirectories(data);
        String same = "k51opsame";
        String other = "k51opother";
        try (var l0 = AtomicFiles.acquireDataLock(data)) {
            expectThrows(IllegalStateException.class, "L0 -> L1 is refused",
                    () -> AtomicFiles.acquireIpnsLock(data, same, null).close());
        }
        try (var l1 = AtomicFiles.acquireIpnsLock(data, same, null);
             var l0 = AtomicFiles.acquireDataLock(data, 0L, null)) {
            check(Files.isRegularFile(data.resolve("locks/ipns-" + same + ".lock")), "L1 -> L0 order is allowed");
        }
        check(Files.isRegularFile(data.resolve("locks/ipns-" + same + ".lock")), "IPNS lock files are kept");

        Path holderMarker = data.resolve("holder.marker");
        Path sameMarker = data.resolve("same.marker");
        Path otherMarker = data.resolve("other.marker");
        long holdMs = 8000;
        var holder = childJvm("--hold-ipns-lock", data.toString(), same, String.valueOf(holdMs), holderMarker.toString());
        Process serialized = null;
        Process parallel = null;
        try {
            awaitFile(holderMarker, 60_000);
            serialized = childJvm("--hold-ipns-lock", data.toString(), same, "100", sameMarker.toString());
            parallel = childJvm("--hold-ipns-lock", data.toString(), other, "100", otherMarker.toString());
            long t = System.nanoTime();
            try (var l0 = AtomicFiles.acquireDataLock(data, 0L, null)) {
                check(System.nanoTime() - t < TimeUnit.MILLISECONDS.toNanos(500), "L0 is free while another JVM holds L1");
            }
            awaitExit(parallel);
            awaitExit(serialized);
            awaitExit(holder);
        } finally {
            holder.destroyForcibly();
            if (serialized != null) serialized.destroyForcibly();
            if (parallel != null) parallel.destroyForcibly();
        }
        long holderAcquired = markerValue(holderMarker, "acquired");
        check(markerValue(otherMarker, "acquired") < markerValue(holderMarker, "released"),
                "#3 different IPNS IDs run in parallel across JVMs");
        check(markerValue(sameMarker, "acquired") >= holderAcquired + holdMs - 100,
                "#3 the same IPNS ID serializes across JVMs");
    }

    /** #3 L0 backoff and stale name/publish guard, #5 commitPins MFS rollback. */
    private static void operatorPublisher(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path pack = Files.createDirectories(root.resolve("pack"));
        Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME), "schema=1\nid='op-pub'\nname='Op'\nversion='2026-1-1'\n");
        Files.createDirectories(pack.resolve("song"));
        Files.writeString(pack.resolve("song/a.bms"), "#TITLE Op\n");
        var pubKey = ChickPkgKeyStore.generateKey(data, "op-pub", KeyScope.publisher);
        var key = ChickPkgKeyStore.generateKey(data, "op-key", KeyScope.package_scope);
        String cidA = "b" + "c".repeat(58);
        String cidB = "b" + "d".repeat(58);
        String cidNewer = "b" + "e".repeat(58);
        String third = "b" + "f".repeat(58);
        String mfsPath = "/chick-pkg/pub/op-pub";
        try (var kubo = new OpKubo()) {
            kubo.keys.put("op-key", key.ipnsId());
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = kubo.endpoint();
            cfg.save(data);
            kubo.nextAddCid.set(cidA);
            var first = PackagePublisher.publish(data, data, pack, pubKey.keyId(), key.keyId(),
                    true, true, null, null, null, null, null, false);
            check(first.ipnsPublished() && cidA.equals(kubo.mfs.get(mfsPath)) && "recursive".equals(kubo.pins.get(cidA)),
                    "baseline publish");

            var uploaded = new CountDownLatch(1);
            var held = new CountDownLatch(1);
            kubo.hooks.put("add", (ex, q) -> {
                uploaded.countDown();
                return false;
            });
            var holder = new Thread(() -> {
                try (var l0 = AtomicFiles.acquireDataLock(data)) {
                    held.countDown();
                    uploaded.await(20, TimeUnit.SECONDS);
                    Thread.sleep(500);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, "op-l0-holder");
            holder.start();
            check(held.await(10, TimeUnit.SECONDS), "holder owns L0");
            kubo.nextAddCid.set(cidB);
            long t0 = System.nanoTime();
            var contended = PackagePublisher.publish(data, data, pack, pubKey.keyId(), true, false, null, null, null);
            long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            holder.join(10_000);
            kubo.hooks.remove("add");
            check(cidB.equals(contended.cid()) && cidB.equals(ChickPkgConfig.State.load(data).published.get("op-pub").cid)
                    && waitedMs >= 400, "#3 publish commits after 500 ms of L0 contention (" + waitedMs + " ms)");

            var entered = new CountDownLatch(1);
            var gate = new CountDownLatch(1);
            kubo.hooks.put("name/publish", (ex, q) -> {
                entered.countDown();
                try {
                    gate.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            });
            kubo.nextAddCid.set(cidA);
            var pool = Executors.newSingleThreadExecutor();
            try {
                var pending = pool.submit(() -> PackagePublisher.publish(data, data, pack, pubKey.keyId(), key.keyId(),
                        true, true, null, null, null, null, null, false));
                check(entered.await(30, TimeUnit.SECONDS), "name/publish in flight");
                try (var l0 = AtomicFiles.acquireDataLock(data, 0L, null)) {
                    var st = ChickPkgConfig.State.load(data);
                    check(cidA.equals(st.published.get("op-pub").cid) && !st.published.get("op-pub").ipnsPublished,
                            "CID committed before name/publish");
                    st.published.get("op-pub").cid = cidNewer;
                    st.save(data);
                }
                gate.countDown();
                var stale = pending.get(60, TimeUnit.SECONDS);
                var after = ChickPkgConfig.State.load(data).published.get("op-pub");
                check(!stale.ipnsPublished() && stale.warnings().stream().anyMatch(w -> w.startsWith("IPNS_STALE"))
                        && cidNewer.equals(after.cid) && !after.ipnsPublished,
                        "#3 a stale name/publish never marks a newer CID published");
            } finally {
                gate.countDown();
                pool.shutdownNow();
                kubo.hooks.remove("name/publish");
            }

            // files/rm succeeded, files/cp failed: restore the previous link only into an empty path.
            var foreign = new AtomicReference<String>();
            kubo.hooks.put("files/cp", (ex, q) -> {
                var args = q.getOrDefault("arg", List.of());
                if (!("/ipfs/" + cidB).equals(args.get(0))) return false;
                if (foreign.get() != null) kubo.mfs.put(args.get(1), foreign.get());
                sendText(ex, 500, "cp failed");
                return true;
            });
            kubo.nextAddCid.set(cidB);
            check(cidA.equals(kubo.mfs.get(mfsPath)), "MFS points at the previous CID");
            expectThrows(IOException.class, "cp failure",
                    () -> PackagePublisher.publish(data, data, pack, pubKey.keyId(), true, false, null, null, null));
            check(cidA.equals(kubo.mfs.get(mfsPath)) && "recursive".equals(kubo.pins.get(cidA)) && !kubo.pins.containsKey(cidB),
                    "#5 rollback restores the old MFS link and pins after files/rm");
            foreign.set(third);
            var failure = expectThrows(IOException.class, "cp failure with a third writer",
                    () -> PackagePublisher.publish(data, data, pack, pubKey.keyId(), true, false, null, null, null));
            check(third.equals(kubo.mfs.get(mfsPath)) && Arrays.stream(failure.getSuppressed())
                    .anyMatch(s -> String.valueOf(s.getMessage()).contains("DRIFT_MFS: preserved foreign entry")),
                    "#5 rollback preserves a third CID");
            kubo.hooks.remove("files/cp");
        }
    }

    /** #4 pin order and release choice, #5 IDs and orphans, #6 seeding matrix, #7 MFS detach. */
    private static void operatorSeeding(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path keyHome = Files.createDirectories(root.resolve("keys"));
        var signer = ChickPkgKeyStore.generateKey(keyHome, "seed", KeyScope.publisher);
        var snapshot = ChickPkgConfig.SourceKind.snapshot;
        var indexOnly = ChickPkgConfig.SubscriptionMode.index_only;
        var fullInstall = ChickPkgConfig.SubscriptionMode.full_install;
        try (var kubo = new OpKubo()) {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = kubo.endpoint();
            cfg.save(data);
            var svc = new PackageService(data, root);

            for (String bad : List.of("cid-foo", "CID-Foo", "a/b", "a\\b", "..", " padded"))
                expectIOException("Invalid or reserved subscription ID", () -> ChickPkgConfig.validateNewSubscriptionId(bad));
            ChickPkgConfig.validateNewSubscriptionId("ok-id");
            expectThrows(IOException.class, "config refuses cid- IDs", () -> ChickPkgConfig.update(data,
                    c -> c.subscriptions.add(new ChickPkgConfig.Subscription("cid-new", "x", "b" + "a".repeat(58), true))));
            expectIOException("Invalid or reserved subscription ID",
                    () -> PackagePublisher.addCidSubscription(data, "a/b", "x", "b" + "a".repeat(58)));
            check(ChickPkgConfig.load(data).subscriptions.isEmpty(), "#5 rejected IDs are not saved");

            var seedings = List.of(ChickPkgConfig.Seeding.none, ChickPkgConfig.Seeding.installed_only,
                    ChickPkgConfig.Seeding.full_pack);
            for (int i = 0; i < seedings.size(); i++) {
                String id = "idx" + i;
                String cid = "b" + String.valueOf("npq".charAt(i)).repeat(58);
                var seeding = seedings.get(i);
                consumerPack(root.resolve(id), id, cid, "", Map.of("s/i.bms", "#TITLE I" + i + "\n"), signer, keyHome,
                        kubo.bodies, kubo.ls);
                ChickPkgConfig.update(data, c -> {
                    c.seeding = seeding;
                    c.subscriptions.add(new ChickPkgConfig.Subscription(id, id, cid, true, snapshot, indexOnly));
                });
                var result = svc.syncSubscriptions(id, null, null).get(0);
                check(kubo.callsOf("pin/add").isEmpty() && kubo.pins.isEmpty() && kubo.mfs.isEmpty()
                        && kubo.callsOf("files/cp").isEmpty() && (seeding != ChickPkgConfig.Seeding.full_pack
                        || result.warnings().stream().anyMatch(w -> w.contains("Index-only sync skipped"))),
                        "#6 new index_only sync creates no pins or MFS: " + seeding);
            }

            // installed_only lazy installs accumulate song pins across generations, never MFS.
            String cid1 = "b" + "g".repeat(58);
            String cid2 = "b" + "h".repeat(58);
            String chartA = "#TITLE SeedA\n";
            String chartB2 = "#TITLE SeedB2\n";
            var gen1 = new LinkedHashMap<String, String>();
            gen1.put("songA/a.bms", chartA);
            gen1.put("songA/a.wav", "wav-a");
            gen1.put("songB/b.bms", "#TITLE SeedB1\n");
            var gen2 = new LinkedHashMap<>(gen1);
            gen2.put("songB/b.bms", chartB2);
            consumerPack(root.resolve("gen1"), "gen", cid1, "", gen1, signer, keyHome, kubo.bodies, kubo.ls);
            consumerPack(root.resolve("gen2"), "gen", cid2, "", gen2, signer, keyHome, kubo.bodies, kubo.ls);
            ChickPkgConfig.update(data, c -> {
                c.seeding = ChickPkgConfig.Seeding.installed_only;
                c.subscriptions.add(new ChickPkgConfig.Subscription("gen", "gen", cid1, true, snapshot, indexOnly));
            });
            svc.syncSubscriptions("gen", null, null);
            svc.downloadByRequest(sha256(chartA), null, null, null, List.of(), null, null);
            svc.convertSubscriptionSource("gen", cid2, snapshot, indexOnly, true);
            svc.syncSubscriptions("gen", null, null);
            svc.downloadByRequest(sha256(chartB2), null, null, null, List.of(), null, null);
            var genState = ChickPkgConfig.State.load(data);
            var genRec = genState.packages.get("gen");
            var genPins = genState.kuboPeers.get(kubo.peerId).packages.get("gen");
            check(genPins.directPins.containsAll(List.of(cid1 + "/songA/a.bms", cid1 + "/songA/a.wav", cid2 + "/songB/b.bms"))
                    && genPins.pinnedCid.isBlank() && genPins.mfsPath.isBlank()
                    && "recursive".equals(kubo.pins.get(cid1 + "/songA/a.bms"))
                    && "recursive".equals(kubo.pins.get(cid2 + "/songB/b.bms"))
                    && !kubo.pins.containsKey(cid1) && !kubo.pins.containsKey(cid2) && kubo.mfs.isEmpty(),
                    "#6 PARTIAL installed_only pins accumulate across generations without MFS: " + genPins.directPins);
            var genEntry = svc.reconcile("gen", false, null).packages().get(0);
            var genSub = ChickPkgConfig.load(data).subscriptions.stream().filter(s -> s.id().equals("gen"))
                    .findFirst().orElseThrow();
            check("PARTIAL".equals(genRec.installedScope) && "PARTIAL".equals(genEntry.installedScope())
                    && "PARTIAL".equals(genEntry.toMap().get("installedScope"))
                    && ChickPkgConfig.lifecycleOf(genSub, genRec) != ChickPkgConfig.PackageLifecycle.UPDATE_AVAILABLE,
                    "#6 reconcile reports PARTIAL without a stuck UPDATE_AVAILABLE");

            // full_install + full_pack, then index_only keeps pins and MFS.
            String cidF = "b" + "i".repeat(58);
            String fullMfs = "/chick-pkg/sub/full";
            consumerPack(root.resolve("full"), "full", cidF, "", Map.of("song/f.bms", "#TITLE F\n", "song/f.wav", "wav-f"),
                    signer, keyHome, kubo.bodies, kubo.ls);
            ChickPkgConfig.update(data, c -> {
                c.seeding = ChickPkgConfig.Seeding.full_pack;
                c.subscriptions.add(new ChickPkgConfig.Subscription("full", "full", cidF, true, snapshot, fullInstall));
            });
            svc.syncSubscriptions("full", null, null);
            check("recursive".equals(kubo.pins.get(cidF)) && cidF.equals(kubo.mfs.get(fullMfs)), "full_pack pins root and links MFS");
            svc.convertSubscriptionSource("full", cidF, snapshot, indexOnly, false);
            int removals = kubo.callsOf("pin/rm").size() + kubo.callsOf("files/rm").size();
            svc.syncSubscriptions("full", null, null);
            var fullPins = ChickPkgConfig.State.load(data).kuboPeers.get(kubo.peerId).packages.get("full");
            check("recursive".equals(kubo.pins.get(cidF)) && cidF.equals(kubo.mfs.get(fullMfs))
                    && cidF.equals(fullPins.pinnedCid) && fullMfs.equals(fullPins.mfsPath)
                    && removals == kubo.callsOf("pin/rm").size() + kubo.callsOf("files/rm").size(),
                    "#6 full_install -> index_only keeps pins and MFS");

            // Legacy "" installedScope with non-blank lastCid normalizes to FULL; empty lastCid normalizes to NONE.
            var legacyInstalled = new PackageService.PackageReconcileEntry("leg", "leg", "SUBSCRIPTION", "INSTALLED",
                    "OK", false, "UNPINNED", cidF, "", "", "", "", EnumSet.noneOf(PackageService.DriftKind.class), List.of(), "");
            var emptyIndexOnly = new PackageService.PackageReconcileEntry("idx", "idx", "SUBSCRIPTION", "UNINSTALLED",
                    "MISSING", false, "UNPINNED", "", "", "", "", "", EnumSet.noneOf(PackageService.DriftKind.class), List.of(), "");
            check("FULL".equals(legacyInstalled.toMap().get("installedScope"))
                    && "NONE".equals(emptyIndexOnly.toMap().get("installedScope")),
                    "wire installedScope normalizes legacy empty scope using lastCid");

            // P1: addPartialPins with unavailable Kubo peer must NOT roll back a verified lazy install or leave unattributed pins.
            String cidNoPeer = "b" + "q".repeat(58);
            String chartNoPeer = "#TITLE NoPeer\n";
            consumerPack(root.resolve("nopeer"), "nopeer", cidNoPeer, "", Map.of("song/np.bms", chartNoPeer),
                    signer, keyHome, kubo.bodies, kubo.ls);
            ChickPkgConfig.update(data, c -> {
                c.seeding = ChickPkgConfig.Seeding.installed_only;
                c.subscriptions.add(new ChickPkgConfig.Subscription("nopeer", "nopeer", cidNoPeer, true, snapshot, indexOnly));
            });
            svc.syncSubscriptions("nopeer", null, null);
            int pinsBeforeNoPeer = kubo.callsOf("pin/add").size();
            kubo.hooks.put("id", (ex, q) -> {
                sendText(ex, 500, "{\"Message\":\"offline peer\"}");
                return true;
            });
            try {
                var outNoPeer = svc.downloadByRequest(sha256(chartNoPeer), null, null, null, List.of(), null, null);
                check(!outNoPeer.matchedCharts().isEmpty()
                        && Files.isRegularFile(root.resolve("ipfs/nopeer/song/np.bms"))
                        && kubo.callsOf("pin/add").size() == pinsBeforeNoPeer,
                        "#4/#6 unavailable peer in addPartialPins preserves verified lazy install with zero unattributed pins");
            } finally {
                kubo.hooks.remove("id");
                ChickPkgConfig.update(data, c -> c.seeding = ChickPkgConfig.Seeding.full_pack);
            }

            // P1: CLI unpin of unknown target reports ok=false with exit 1 (never fabricated ok=true).
            var cliUnknownUnpin = JsonCodec.parseObject(cli(data, 1, "unpin", "--id", "does-not-exist", "--game-dir", root.toString()));
            check(Boolean.FALSE.equals(cliUnknownUnpin.get("ok")) && "UNKNOWN".equals(cliUnknownUnpin.get("seedingState")),
                    "#5 CLI unpin of unknown target reports ok=false and UNKNOWN: " + cliUnknownUnpin);

            // DRIFT_MFS detach forgets local tracking only.
            String foreign = "b" + "u".repeat(58);
            kubo.mfs.put(fullMfs, foreign);
            var fullDriftRec = svc.reconcile("full", false, null).packages().get(0);
            check(fullDriftRec.drifts().contains(PackageService.DriftKind.DRIFT_MFS),
                    "foreign MFS entry is DRIFT_MFS: " + fullDriftRec);
            int mfsWrites = kubo.callsOf("files/rm").size() + kubo.callsOf("files/cp").size();
            svc.detachMfsDrift("full", false);
            fullPins = ChickPkgConfig.State.load(data).kuboPeers.get(kubo.peerId).packages.get("full");
            check(fullPins.mfsPath.isEmpty() && fullPins.mfsCid.isEmpty() && cidF.equals(fullPins.pinnedCid)
                    && foreign.equals(kubo.mfs.get(fullMfs))
                    && mfsWrites == kubo.callsOf("files/rm").size() + kubo.callsOf("files/cp").size()
                    && !svc.reconcile("full", false, null).packages().get(0).drifts()
                            .contains(PackageService.DriftKind.DRIFT_MFS), "#7 detach leaves remote MFS untouched");
            expectIOException("Unknown target on current peer", () -> svc.detachMfsDrift("nope", false));
            var cliDetach = JsonCodec.parseObject(cli(data, 1, "mfs-detach", "--id", "nope", "--game-dir", root.toString()));
            check(Boolean.FALSE.equals(cliDetach.get("ok")), "CLI mfs-detach reports unknown targets");

            // Remove with releasePins=false keeps the pin; the orphan record can still be released by ID.
            var kept = svc.removeSubscription("full", false, null, false);
            var afterKeep = ChickPkgConfig.State.load(data);
            check(!kept.pinsRemoved() && "recursive".equals(kubo.pins.get(cidF)) && foreign.equals(kubo.mfs.get(fullMfs))
                    && !afterKeep.packages.containsKey("full")
                    && afterKeep.kuboPeers.get(kubo.peerId).packages.containsKey("full")
                    && ChickPkgConfig.load(data).subscriptions.stream().noneMatch(s -> s.id().equals("full")),
                    "#4 releasePins=false keeps Kubo pins");
            var orphan = svc.unpinTarget("full", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
            check(orphan.ownershipReleased() && orphan.verified() && orphan.peerKnown()
                    && "UNPINNED".equals(orphan.seedingState()) && !kubo.pins.containsKey(cidF)
                    && foreign.equals(kubo.mfs.get(fullMfs))
                    && !ChickPkgConfig.State.load(data).kuboPeers.get(kubo.peerId).packages.containsKey("full"),
                    "#5 orphan peer pins are released by ID");
            var unknown = svc.unpinTarget("full", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
            check(!unknown.ownershipReleased() && !unknown.verified() && "UNKNOWN".equals(unknown.seedingState())
                    && unknown.warning().contains("Unknown target"), "#5 unknown target is not UNPINNED");

            // full_pack -> installed_only adds child pins before removing the recursive root.
            String cidD = "b" + "k".repeat(58);
            consumerPack(root.resolve("down"), "down", cidD, "", Map.of("song/d.bms", "#TITLE D\n", "song/d.wav", "wav-d"),
                    signer, keyHome, kubo.bodies, kubo.ls);
            ChickPkgConfig.update(data, c -> c.subscriptions.add(
                    new ChickPkgConfig.Subscription("down", "down", cidD, true, snapshot, fullInstall)));
            svc.syncSubscriptions("down", null, null);
            check("recursive".equals(kubo.pins.get(cidD)), "full_pack root pin");
            ChickPkgConfig.update(data, c -> c.seeding = ChickPkgConfig.Seeding.installed_only);
            int mark = kubo.calls.size();
            svc.syncSubscriptions("down", null, null);
            var downCalls = List.copyOf(kubo.calls.subList(mark, kubo.calls.size()));
            int childAdd = indexOf(downCalls, c -> c.startsWith("pin/add " + cidD + "/"));
            int rootRm = indexOf(downCalls, c -> c.startsWith("pin/rm " + cidD + " "));
            check(childAdd >= 0 && rootRm > childAdd && "direct".equals(kubo.pins.get(cidD))
                    && "recursive".equals(kubo.pins.get(cidD + "/song/d.bms")),
                    "#4 downgrade pins children before pin/rm of the root: " + downCalls);
            var removed = JsonCodec.parseObject(cli(data, 0, "remove", "--id", "down", "--game-dir", root.toString()));
            check(Boolean.TRUE.equals(removed.get("ok")) && Boolean.TRUE.equals(removed.get("releasePins"))
                    && Boolean.TRUE.equals(removed.get("pinsRemoved"))
                    && kubo.pins.keySet().stream().noneMatch(p -> p.startsWith(cidD))
                    && Files.notExists(root.resolve("ipfs/down")), "#4 CLI remove releases pins by default");

            // installed_only tolerates a root already pinned recursively outside chick-pkg.
            String cidX = "b" + "m".repeat(58);
            consumerPack(root.resolve("ext"), "ext", cidX, "", Map.of("song/x.bms", "#TITLE X\n"), signer, keyHome,
                    kubo.bodies, kubo.ls);
            kubo.pins.put(cidX, "recursive");
            ChickPkgConfig.update(data, c -> c.subscriptions.add(
                    new ChickPkgConfig.Subscription("ext", "ext", cidX, true, snapshot, fullInstall)));
            svc.syncSubscriptions("ext", null, null);
            check(kubo.calls.contains("pin/add " + cidX + " recursive=false") && "recursive".equals(kubo.pins.get(cidX))
                    && ChickPkgConfig.State.load(data).packages.get("ext").lifecycle == ChickPkgConfig.PackageLifecycle.INSTALLED
                    && Files.isRegularFile(root.resolve("ipfs/ext/song/x.bms")),
                    "#4 'is pinned recursively' is tolerated for installed_only");

            // On-demand cid-<16> records are never overwritten by a colliding CID.
            String odCid = "b" + "r".repeat(58);
            String odId = "cid-" + odCid.substring(0, 16);
            String squatterCid = odCid.substring(0, 16) + "t".repeat(43);
            var st = ChickPkgConfig.State.load(data);
            var squatter = new ChickPkgConfig.State.PackageRecord();
            squatter.id = squatter.name = odId;
            squatter.origin = "SUBSCRIPTION";
            squatter.lastCid = squatterCid;
            st.packages.put(odId, squatter);
            st.save(data);
            String missingChart = sha256("#TITLE nowhere\n");
            expectIOException("On-demand package ID collision",
                    () -> svc.downloadByRequest(missingChart, null, odCid, null, List.of(), null, null));
            st = ChickPkgConfig.State.load(data);
            st.packages.get(odId).origin = "ON_DEMAND";
            st.save(data);
            expectIOException("On-demand package ID collision",
                    () -> svc.downloadByRequest(missingChart, null, odCid, null, List.of(), null, null));
            var kept16 = ChickPkgConfig.State.load(data).packages.get(odId);
            check(squatterCid.equals(kept16.lastCid) && Files.notExists(root.resolve("ipfs/" + odId))
                    && kubo.callsOf("cat").stream().noneMatch(c -> c.contains(odCid)),
                    "#5 on-demand ID collisions are refused without overwriting");
        }
    }

    /** #3 worker split and async unpin, #5 honest unknown-target unpin, #7 correlation IDs. */
    private static void operatorDaemon(Path data) throws Exception {
        Files.createDirectories(data);
        String reconcileJob;
        try (var kubo = new OpKubo()) {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = kubo.endpoint();
            cfg.save(data);
            var slow = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            kubo.hooks.put("version", (ex, q) -> {
                entered.countDown();
                try {
                    slow.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            });
            DebugLog.configure(data, "stdio", true);
            try (var session = new DaemonSession(data, data)) {
                session.send(rpcRequest(1, "pack.reconcile", "{}"));
                reconcileJob = JsonCodec.asString(JsonCodec.asObject(session.await(1, 5000), "result"), "jobId");
                check(entered.await(10, TimeUnit.SECONDS), "reconcile is waiting on Kubo");
                long t = System.nanoTime();
                session.send(downloadRequest(2, sha256("#TITLE nowhere\n"), "https://example.com/chart"));
                var download = JsonCodec.asObject(session.await(2, 5000), "error");
                check(download != null && Long.valueOf(StdioDaemon.ERR_NOT_FOUND).equals(download.get("code"))
                        && System.nanoTime() - t < TimeUnit.SECONDS.toNanos(3)
                        && session.jobStatus(reconcileJob, "SUCCEEDED") == null,
                        "#3 download is answered while reconcile is still blocked");
                session.send(rpcRequest(3, "ipfs.pinControl", "{\"action\":\"unpin\",\"id\":\"nope\"}"));
                var accepted = JsonCodec.asObject(session.await(3, 2000), "result");
                String unpinJob = JsonCodec.asString(accepted, "jobId");
                check(Boolean.TRUE.equals(accepted.get("accepted")) && "ACCEPTED".equals(accepted.get("jobState")),
                        "#3 unpin is accepted as an async job");
                slow.countDown();
                session.awaitJob(reconcileJob, "SUCCEEDED", 30_000);
                var unpin = JsonCodec.asObject(session.awaitJob(unpinJob, "SUCCEEDED", 30_000), "result");
                check(Boolean.FALSE.equals(unpin.get("ok")) && "UNKNOWN".equals(unpin.get("seedingState"))
                        && Boolean.FALSE.equals(unpin.get("ownershipReleased")) && Boolean.FALSE.equals(unpin.get("verified"))
                        && String.valueOf(unpin.get("warning")).contains("Unknown target"),
                        "#5 RPC unpin of an unknown target is not UNPINNED: " + unpin);

                // P0 regression: pack.syncNow and download serialize cleanly on downloadWorker without -32004 DataLockBusyException.
                kubo.hooks.remove("version");
                String syncCid = "b" + "w".repeat(58);
                var syncSubKey = ChickPkgKeyStore.generateKey(data, "sync-pub", KeyScope.publisher);
                consumerPack(data.resolveSibling("sync-src"), "syncpack", syncCid, "", Map.of("song/s.bms", "#TITLE SyncSerialize\n"),
                        syncSubKey, data, kubo.bodies, kubo.ls);
                ChickPkgConfig.update(data, c -> c.subscriptions.add(new ChickPkgConfig.Subscription(
                        "syncpack", "syncpack", syncCid, true,
                        ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.index_only)));
                var syncHold = new CountDownLatch(1);
                var syncInFlight = new CountDownLatch(1);
                kubo.hooks.put("ls", (ex, q) -> {
                    syncInFlight.countDown();
                    try {
                        syncHold.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                });
                session.send(rpcRequest(4, "pack.syncNow", "{\"id\":\"syncpack\"}"));
                String syncJob = JsonCodec.asString(JsonCodec.asObject(session.await(4, 5000), "result"), "jobId");
                check(syncInFlight.await(10, TimeUnit.SECONDS), "pack.syncNow entered transfer phase");
                session.send(downloadRequest(5, sha256("#TITLE SyncSerialize\n"), "https://example.com/chart"));
                Thread.sleep(2200); // exceed 2s L0 backoff while syncNow holds L0
                syncHold.countDown();
                session.awaitJob(syncJob, "SUCCEEDED", 30_000);
                var queuedDownload = session.await(5, 10_000);
                var queuedErr = JsonCodec.asObject(queuedDownload, "error");
                check(queuedErr == null || !Long.valueOf(StdioDaemon.ERR_PLACEMENT).equals(queuedErr.get("code")),
                        "#3 pack.syncNow and download serialize without -32004 DataLockBusyException: " + queuedDownload);
            } finally {
                slow.countDown();
                DebugLog.configure(null, "cli", false);
            }
        }
        String log = Files.readString(data.resolve("debug.log"));
        check(log.contains(" job=" + reconcileJob + "] reconcile ") && log.contains(" dl=2] rpc.download.start"),
                "#7 job and download correlation IDs reach downstream logs");
    }

    /** #7 two processes rotate debug.log at 2 MiB without losing lines, with sanitized content. */
    private static void operatorDebugLogRotation(Path data) throws Exception {
        Files.createDirectories(data);
        Path log = data.resolve("debug.log");
        int fillerLines = 0;
        try (var writer = Files.newBufferedWriter(log, StandardCharsets.UTF_8)) {
            long size = 0;
            String pad = "f".repeat(200);
            while (size < DebugLog.MAX_BYTES - 48 * 1024) {
                String line = "filler " + fillerLines++ + " " + pad + "\n";
                writer.write(line);
                size += line.length();
            }
        }
        Path go = data.resolve("go");
        int perChild = 120;
        var first = childJvm("--debuglog-writer", data.toString(), "w1", String.valueOf(perChild), go.toString());
        var second = childJvm("--debuglog-writer", data.toString(), "w2", String.valueOf(perChild), go.toString());
        try {
            awaitFile(data.resolve("go.w1.ready"), 60_000);
            awaitFile(data.resolve("go.w2.ready"), 60_000);
            Files.writeString(go, "go");
            awaitExit(first);
            awaitExit(second);
        } finally {
            first.destroyForcibly();
            second.destroyForcibly();
        }
        Path rotated = data.resolve("debug.log.1");
        check(Files.isRegularFile(rotated) && Files.size(log) < DebugLog.MAX_BYTES, "debug.log rotated once");
        var lines = new ArrayList<>(Files.readAllLines(rotated, StandardCharsets.UTF_8));
        lines.addAll(Files.readAllLines(log, StandardCharsets.UTF_8));
        long fillers = lines.stream().filter(l -> l.startsWith("filler ")).count();
        check(fillers == fillerLines, "pre-rotation lines survive concurrent rotation");
        for (String tag : List.of("w1", "w2")) {
            for (int i = 0; i < perChild; i++) {
                String needle = " job=" + tag + "] stress tag=" + tag + " seq=" + i + " ";
                check(lines.stream().filter(l -> l.contains(needle)).count() == 1, "#7 no lost or duplicated line: " + needle);
            }
        }
        check(lines.stream().noneMatch(l -> l.contains("secret") || l.contains(" "))
                && lines.stream().anyMatch(l -> l.contains("?token=[REDACTED]"))
                && lines.stream().anyMatch(l -> l.contains("X-API-Key: [REDACTED]")), "#7 sanitized diagnostics");
        String extraSanitized = DebugLog.sanitize("{\"X-API-Key\":\"topsecret\"} X-API-Key=alsotop");
        check(!extraSanitized.contains("topsecret") && !extraSanitized.contains("alsotop"),
                "#7 JSON and form X-API-Key spellings redacted: " + extraSanitized);
    }

    private static String rpcRequest(long id, String method, String paramsJson) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + paramsJson + "}";
    }

    private static int indexOf(List<String> items, java.util.function.Predicate<String> match) {
        for (int i = 0; i < items.size(); i++) if (match.test(items.get(i))) return i;
        return -1;
    }

    /** Child JVM entry points used to prove cross-process lock and log behavior. */
    private static void childHelper(String[] args) throws Exception {
        switch (args[0]) {
            case "--hold-ipns-lock" -> {
                Path marker = Path.of(args[4]);
                try (var l1 = AtomicFiles.acquireIpnsLock(Path.of(args[1]), args[2], null)) {
                    Path tmp = marker.resolveSibling(marker.getFileName() + ".tmp");
                    Files.writeString(tmp, "acquired=" + System.currentTimeMillis() + "\n");
                    Files.move(tmp, marker, StandardCopyOption.ATOMIC_MOVE);
                    Thread.sleep(Long.parseLong(args[3]));
                }
                Files.writeString(marker, "released=" + System.currentTimeMillis() + "\n", StandardOpenOption.APPEND);
            }
            case "--debuglog-writer" -> {
                Path data = Path.of(args[1]);
                String tag = args[2];
                Path go = Path.of(args[4]);
                DebugLog.configure(data, "cli", true);
                DebugLog.setContext("job=" + tag);
                Files.writeString(go.resolveSibling(go.getFileName() + "." + tag + ".ready"), "ready");
                long deadline = System.currentTimeMillis() + 60_000L;
                while (Files.notExists(go) && System.currentTimeMillis() < deadline) Thread.sleep(5);
                String pad = "p".repeat(400);
                for (int i = 0; i < Integer.parseInt(args[3]); i++) {
                    DebugLog.log("stress", "tag=" + tag + " seq=" + i + "   GET /x?token=secret&n=" + i
                            + " X-API-Key: secret " + pad);
                    Thread.sleep(1);
                }
            }
            default -> throw new IllegalArgumentException("Unknown helper: " + args[0]);
        }
    }

    private static Process childJvm(String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ChickPkgTestSuite.class.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private static void awaitFile(Path file, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (Files.notExists(file)) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("Timed out waiting for " + file);
            Thread.sleep(10);
        }
    }

    private static void awaitExit(Process process) throws InterruptedException {
        check(process.waitFor(90, TimeUnit.SECONDS) && process.exitValue() == 0, "child JVM exit");
    }

    private static long markerValue(Path marker, String key) throws IOException {
        for (String line : Files.readAllLines(marker)) {
            if (line.startsWith(key + "=")) return Long.parseLong(line.substring(key.length() + 1));
        }
        throw new AssertionError("Missing " + key + " in " + marker);
    }

    /** Stateful fake Kubo: pins, MFS, keys and content with a call log and per-endpoint hooks. */
    static final class OpKubo implements AutoCloseable {
        interface Hook { boolean handle(HttpExchange ex, Map<String, List<String>> query) throws IOException; }

        final Map<String, String> bodies = new ConcurrentHashMap<>();
        final Map<String, List<Map<String, Object>>> ls = new ConcurrentHashMap<>();
        final Map<String, String> pins = new ConcurrentHashMap<>();
        final Map<String, String> pinAliases = new ConcurrentHashMap<>();
        final Map<String, String> mfs = new ConcurrentHashMap<>();
        final Map<String, String> keys = new ConcurrentHashMap<>();
        final Map<String, Hook> hooks = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final AtomicReference<String> nextAddCid = new AtomicReference<>("");
        final String peerId = "peer-op";
        private final HttpServer server;

        OpKubo() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "operator-kubo");
                t.setDaemon(true);
                return t;
            }));
            server.createContext("/api/v0/", this::serve);
            server.start();
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        List<String> callsOf(String method) {
            return calls.stream().filter(c -> c.startsWith(method + " ")).toList();
        }

        private void serve(HttpExchange ex) throws IOException {
            String method = ex.getRequestURI().getPath().substring("/api/v0/".length());
            var q = parseQuery(ex.getRequestURI().getRawQuery());
            String arg = first(q, "arg");
            ex.getRequestBody().readAllBytes();
            calls.add(method + " " + (arg == null ? "" : arg)
                    + (q.containsKey("recursive") ? " recursive=" + first(q, "recursive") : ""));
            Hook hook = hooks.get(method);
            if (hook != null && hook.handle(ex, q)) return;
            switch (method) {
                case "version" -> sendText(ex, 200, "{\"Version\":\"0.43.0\"}");
                case "diag/healthy" -> sendText(ex, 200, "ok");
                case "id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", peerId)));
                case "cat" -> {
                    String body = bodies.get(arg);
                    if (body == null) sendText(ex, 404, "not found: " + arg);
                    else sendText(ex, 200, body);
                }
                case "ls" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Objects",
                        List.of(Map.of("Links", ls.getOrDefault(arg, List.of()))))));
                case "add" -> sendText(ex, 200, "{\"Name\":\"\",\"Hash\":\"" + nextAddCid.get() + "\"}\n");
                case "pin/add" -> {
                    boolean recursive = !"false".equals(first(q, "recursive"));
                    if (!recursive && "recursive".equals(pins.get(arg))) {
                        sendText(ex, 500, "{\"Message\":\"pin: " + arg + " is pinned recursively\",\"Type\":\"error\"}");
                        return;
                    }
                    pins.merge(arg, recursive ? "recursive" : "direct", (old, now) -> "recursive".equals(old) ? old : now);
                    String resolved = KuboClient.isValidCid(arg) ? arg
                            : "b" + String.format("%058x", Math.abs(arg.hashCode())).replace('0', 'a').replace('1', 'b').replace('8', 'c').replace('9', 'd');
                    if (!KuboClient.isValidCid(arg)) pinAliases.put(resolved, arg);
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(resolved))));
                }
                case "pin/rm" -> {
                    String key = pinAliases.getOrDefault(arg, arg);
                    if (pins.remove(key) == null) sendText(ex, 500, "not pinned or pinned indirectly");
                    else sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(arg))));
                }
                case "pin/ls" -> {
                    boolean recursiveOnly = "recursive".equals(first(q, "type"));
                    Map<String, Object> found = new LinkedHashMap<>();
                    List<String> args = q.getOrDefault("arg", List.of());
                    if (args.isEmpty()) pins.forEach((k, v) -> {
                        if (!recursiveOnly || "recursive".equals(v)) found.put(k, Map.of("Type", v));
                    });
                    for (String target : args) {
                        String key = pinAliases.getOrDefault(target, target);
                        String type = pins.get(key);
                        if (type == null || recursiveOnly && !"recursive".equals(type)) {
                            sendText(ex, 500, "path '" + target + "' is not pinned");
                            return;
                        }
                        found.put(target, Map.of("Type", type));
                    }
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", found)));
                }
                case "files/stat" -> {
                    String cid = mfs.get(arg);
                    if (cid == null) sendText(ex, 500, "file does not exist");
                    else sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", cid, "Type", "directory")));
                }
                case "files/mkdir" -> sendText(ex, 200, "");
                case "files/rm" -> {
                    mfs.remove(arg);
                    sendText(ex, 200, "");
                }
                case "files/cp" -> {
                    List<String> args = q.getOrDefault("arg", List.of());
                    mfs.put(args.get(1), args.get(0).substring("/ipfs/".length()));
                    sendText(ex, 200, "");
                }
                case "key/list" -> {
                    var list = new ArrayList<Map<String, Object>>();
                    keys.forEach((name, id) -> list.add(Map.of("Name", name, "Id", id)));
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", list)));
                }
                case "name/publish" -> sendText(ex, 200, JsonCodec.stringify(Map.of(
                        "Name", keys.getOrDefault(first(q, "key"), ""), "Value", arg)));
                default -> sendText(ex, 404, "unsupported " + method);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    interface TestBody { void run() throws Exception; }

    private static void run(String name, TestBody body) throws Exception {
        body.run();
        passed++;
        System.out.println("[PASS] " + name);
    }

    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    static void expectIOException(String message, TestBody body) {
        IOException error = expectThrows(IOException.class, message, body);
        check(error.getMessage().contains(message), "unexpected error: " + error);
    }

    static <T extends Throwable> T expectThrows(Class<T> exType, String label, TestBody body) {
        try {
            body.run();
        } catch (Throwable t) {
            if (exType.isInstance(t)) return exType.cast(t);
            throw new AssertionError(label + ": expected " + exType.getSimpleName() + ", got " + t, t);
        }
        throw new AssertionError(label + ": expected " + exType.getSimpleName() + " but succeeded");
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    static String md5(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static final String META = """
            schema = 1
            id = 'sample'
            name = "Sample #1" # comment
            version = '2000-01-01-r1'
            authors = ["One", "Two"]
            [bga]
            include = ["extra.png"]
            exclude = ["keep.mp4"]
            [preserve]
            paths = ["readme.txt"]
            """;

    private static void testToml() throws Exception {
        var parsed = TomlCodec.parse(META + "\n[[items]]\nx = true\n[[items]]\nx = false\n");
        check(parsed.equals(TomlCodec.parse(TomlCodec.stringify(parsed))), "round trip tables and arrays");
        check(TomlCodec.asTableArray(parsed, "items").size() == 2, "array of tables");
        expectThrows(IOException.class, "duplicate", () -> TomlCodec.parse("a=1\na=2"));
        expectThrows(IOException.class, "invalid value", () -> TomlCodec.parse("a=unquoted"));
        var meta = ChickPkgToml.parse(META);
        check(meta.name.equals("Sample #1") && meta.authors.size() == 2 && meta.preserveStagefile, "metadata");
        check(ChickPkgToml.parse(META.replace("2000-01-01-r1", "2026-12-28-r1")).version.equals("2026-12-28-r1"),
                "hyphenated date version format");
        check(ChickPkgToml.parse(META.replace("2000-01-01-r1", "2026-1-5-r1")).version.equals("2026-1-5-r1"),
                "variable-digit date version format without zero padding");
        check(ChickPkgToml.parse(META.replace("2000-01-01-r1", "2026-1-5")).version.equals("2026-1-5"),
                "variable-digit date version without tag");
        check(meta.version.equals("2000-01-01-r1"), "hyphenated date and tag");
        for (String bad : List.of(META.replace("sample", "BAD"), META.replace("schema = 1", "schema = 2"),
                META.replace("2000-01-01-r1", "v1")))
            expectThrows(IOException.class, "invalid metadata", () -> ChickPkgToml.parse(bad));
        Path data = Files.createTempDirectory("config");
        try {
            var defaults = ChickPkgConfig.load(data);
            check(defaults.includeBga && defaults.preserveOrig && !defaults.gatewayFallback
                    && defaults.seeding == ChickPkgConfig.Seeding.none && defaults.ipfsRoot.equals("ipfs"), "defaults");
            Files.writeString(data.resolve("api"), "/ip4/127.0.0.1/tcp/5002");
            check(KuboClient.discoverLoopbackEndpoints(data.toString(), null).get(0).getPort() == 5002, "api file");
            Files.writeString(data.resolve("config.json"), "{\"includeBga\":false,\"kuboBearerToken\":\"secret\"}");
            var cfg = ChickPkgConfig.load(data);
            check(!cfg.includeBga && cfg.kuboBearerToken.equals("secret"), "legacy fallback");
            cfg.includeBga = true;
            cfg.authTokenEnv = "CHICKPKG_MISSING_" + UUID.randomUUID().toString().replace("-", "_");
            var missingEnvCfg = ChickPkgConfig.fromMap(cfg.toMap(null));
            expectIOException("Environment variable " + cfg.authTokenEnv + " is not set",
                    () -> new PackageService(data, data).openKubo(missingEnvCfg));
            cfg.authTokenEnv = "";
            ChickPkgConfig.appendPendingAddedCharts(data, List.of(data.resolve("song.bms")));
            try (var lock = ChickPkgConfig.acquireDataLock(data)) {
                expectIOException("already in progress in this JVM",
                        () -> ChickPkgConfig.appendPendingAddedCharts(data, List.of(data.resolve("blocked.bms"))));
                expectIOException("already in progress in this JVM", () -> ChickPkgConfig.drainPendingAddedCharts(data));
            }
            check(ChickPkgConfig.drainPendingAddedCharts(data).equals(List.of(data.resolve("song.bms"))), "pending retained");
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("a", "A", "example.org", false));
            cfg.save(data);
            var loaded = ChickPkgConfig.load(data);
            check(loaded.includeBga && !loaded.subscriptions.get(0).enabled()
                    && loaded.authTokenEnv.equals(cfg.authTokenEnv), "toml priority");
            check(!Files.readString(data.resolve("config.toml")).contains("secret"), "no token persisted");
            var json = loaded.toMap(new ChickPkgConfig.State());
            check(json.equals(ChickPkgConfig.fromMap(json).toMap(new ChickPkgConfig.State())), "config JSON roundtrip");
            Files.writeString(data.resolve("config.toml"), "[policy]\nseeding='bad'");
            expectThrows(IOException.class, "invalid policy", () -> ChickPkgConfig.load(data));
        } finally {
            WalUpdater.deleteTree(data);
        }
    }

    private static void testToml10Boundary() throws Exception {
        String base = "schema = 1\nid = \"sample\"\n";
        Map<String, String> v11Vectors = new LinkedHashMap<>();
        v11Vectors.put("multiline inline table", base + "extra = {\n  a = 1\n}\n");
        v11Vectors.put("trailing comma in inline table", base + "extra = { a = 1, }\n");
        v11Vectors.put("\\e escape", base + "name = \"esc\\echar\"\n");
        v11Vectors.put("\\xHH escape", base + "name = \"hex\\x41char\"\n");
        v11Vectors.put("HH:MM time literal", base + "release_time = 12:30\n");

        for (var entry : v11Vectors.entrySet()) {
            String label = entry.getKey();
            String toml = entry.getValue();
            IOException codecErr = expectThrows(IOException.class, "TomlCodec rejects " + label,
                    () -> TomlCodec.parse(toml));
            String codecMsg = codecErr.getMessage() == null ? "" : codecErr.getMessage();
            check(codecMsg.startsWith("Invalid TOML syntax:") && codecMsg.contains("TOML 1.0.0"),
                    "TomlCodec error hint for " + label + ": " + codecMsg);

            IOException pkgErr = expectThrows(IOException.class, "ChickPkgToml rejects " + label,
                    () -> ChickPkgToml.parse(toml));
            String pkgMsg = pkgErr.getMessage() == null ? "" : pkgErr.getMessage();
            check(pkgMsg.startsWith("Invalid TOML syntax:") && pkgMsg.contains("TOML 1.0.0"),
                    "ChickPkgToml error hint for " + label + ": " + pkgMsg);
        }

        String validV10 = base + "name = \"hex\\u0041char\"\nextra = { a = 1 }\nrelease_time = 12:30:00\n";
        var parsedMap = TomlCodec.parse(validV10);
        check("hexAchar".equals(TomlCodec.asString(parsedMap, "name"))
                && LocalTime.of(12, 30, 0).equals(parsedMap.get("release_time")),
                "valid TOML 1.0.0 control vector parses cleanly");
        var parsedPkg = ChickPkgToml.parse(validV10.replace("extra =", "version='2026-1-1'\n[etc.test]\nextra ="));
        check("hexAchar".equals(parsedPkg.name), "ChickPkgToml accepts valid TOML 1.0.0 control vector");
    }

    private static void testClassifier() throws Exception {
        Path root = Files.createTempDirectory("scan");
        try {
            Path song = Files.createDirectories(root.resolve("group/sub/song"));
            Files.writeString(root.resolve("chick-pkg.toml"), META);
            Files.writeString(song.resolve("a.bms"), "#BMP01 movie.avi\n#BMP02 cover.png\n#STAGEFILE cover.png\n");
            Files.writeString(song.resolve("movie.mp4"), "video");
            Files.writeString(song.resolve("movie.png"), "stem");
            Files.writeString(song.resolve("cover.png"), "cover");
            Files.writeString(Files.createDirectories(root.resolve("docs")).resolve("movie.mp4"), "docs");
            Files.writeString(Files.createDirectories(root.resolve("child")).resolve("chick-pkg.toml"), META);
            Files.writeString(root.resolve("child/other.bms"), "other");
            Files.writeString(root.resolve("readme.txt"), "text");
            Files.writeString(root.resolve("extra.png"), "extra");
            var scan = BgaClassifier.scanLocalPackage(root);
            var bga = ChickPkgManifest.Category.BGA;
            check(scan.excludedNestedPackages().equals(List.of("child")) && !scan.files().containsKey("child/other.bms"),
                    "nested package boundary");
            check(scan.files().get("group/sub/song/movie.mp4").category() == bga
                    && scan.files().get("group/sub/song/movie.png").category() == ChickPkgManifest.Category.OTHER, "video-only stem fallback");
            check(scan.files().get("docs/movie.mp4").category() != bga, "non-song");
            check(scan.files().get("group/sub/song/cover.png").category() != bga, "stage protected");
            Path clips = Files.createDirectory(song.resolve("clips"));
            for (String name : List.of("one", "two", "invalid")) Files.writeString(clips.resolve(name + ".mp4"), name);
            Files.writeString(song.resolve("stage.mp4"), "stage");
            Files.writeString(song.resolve("mac.bms"), "#BMP01\t clips/one.mp4  \r#videoFile clips/two.mp4\r"
                    + "#BMPé1 clips/invalid.mp4\r#BMP02 " + " ".repeat(8192) + "\r#STAGEFILE stage.mp4 \r");
            var mac = BgaClassifier.scanLocalPackage(root).files();
            check(mac.get("group/sub/song/clips/one.mp4").category() == bga
                    && mac.get("group/sub/song/clips/two.mp4").category() == bga
                    && mac.get("group/sub/song/clips/invalid.mp4").category() != bga
                    && mac.get("group/sub/song/stage.mp4").category() != bga, "CR-only BMS headers");
            check(scan.files().get("extra.png").category() == bga && scan.files().get("readme.txt").preserve(), "globs");
            Files.writeString(root.resolve("chick-pkg.toml"), "preserve_stagefile=false\n" + META);
            check(BgaClassifier.scanLocalPackage(root).files().get("group/sub/song/cover.png").category() == ChickPkgManifest.Category.OTHER,
                    "static image retained without stage protection");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    static final String ROOT_CID = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";

    private static void testLeafSongs() throws Exception {
        Path root = Files.createTempDirectory("leaf");
        try {
            Files.writeString(root.resolve("chick-pkg.toml"), META);
            String leaf = "Random/_play_like_you_never_did_before";
            Path song = Files.createDirectories(root.resolve(leaf));
            Files.writeString(song.resolve("chart.bme"), """
                    #BMP01 BGA.mpg
                    #BMP02 art.bmp
                    #BMP03 art.png
                    #RANDOM 2
                    #IF 1
                    #STAGEFILE first.mp4
                    #ENDIF
                    #IF 2
                    #STAGEFILE second.mpg
                    #ENDIF
                    #ENDRANDOM
                    """);
            String legal = "[Aoi] !nterroban(？,, ・遽.bms";
            Files.writeString(song.resolve(legal), "#TITLE test");
            var other = List.of("first.mp4", "second.mpg", "art.bmp", "art.png", "extra.bms_", "extra.xxx", "readme.txt");
            for (var name : other) Files.writeString(song.resolve(name), name);
            var videos = List.of("BGA.mpg", "BGA.mp4");
            for (var name : videos) Files.writeString(song.resolve(name), name);
            var scan = BgaClassifier.scanLocalPackage(root);
            check(scan.songDirs().equals(List.of(leaf)), "leaf only");
            check(scan.files().get(leaf + "/" + legal).category() == ChickPkgManifest.Category.CHART, "legal chart");
            for (var name : videos)
                check(scan.files().get(leaf + "/" + name).category() == ChickPkgManifest.Category.BGA, name);
            for (var name : other)
                check(scan.files().get(leaf + "/" + name).category() == ChickPkgManifest.Category.OTHER, name);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testBoundaries() throws Exception {
        Path root = Files.createTempDirectory("boundaries");
        try {
            var config = root.resolve("chick-pkg.toml");
            var ignore = "\n[ignore]\npatterns=['*.tmp']\n";
            Files.writeString(config, META + ignore);
            Files.writeString(Files.createDirectory(root.resolve(".beatoraja-archives")).resolve("cache.bms"), "");
            for (var file : List.of(".DS_Store", "Thumbs.db", "desktop.ini", "cache.tmp"))
                Files.writeString(root.resolve(file), "ignored");
            Path child = Files.createDirectory(root.resolve("child"));
            Files.writeString(child.resolve("chick-pkg.toml"), META);
            Files.writeString(child.resolve("chart.bms"), "#TITLE child");
            var separate = BgaClassifier.scanLocalPackage(root);
            check(separate.files().keySet().equals(Set.of("chick-pkg.toml"))
                    && separate.ignoredPaths().size() == 5 && separate.excludedNestedPackages().contains("child"), "filters");
            Files.writeString(config, "absorb_nested=true\n" + META + ignore);
            check(BgaClassifier.scanLocalPackage(root).files().keySet().equals(Set.of("chick-pkg.toml", "child/chart.bms")),
                    "absorb only child content");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testSignatures() throws Exception {
        Path root = Files.createTempDirectory("signing");
        try {
            var publisher = ChickPkgKeyStore.generateKey(root, "publisher", KeyScope.publisher);
            var childPublisher = ChickPkgKeyStore.generateKey(root, "child-pub", KeyScope.publisher);
            if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
                check(Files.getPosixFilePermissions(root.resolve("keys/publisher.json")).equals(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")), "private key permissions");
            }
            var key = ChickPkgKeyStore.generateKey(root, "child", KeyScope.package_scope);
            check(key.ipnsId().startsWith("k51") && Arrays.equals(ChickPkgKeyStore.rawPublicKeyFromIpnsId(key.ipnsId()),
                    Base64.getDecoder().decode(key.publicKeyB64())), "Ed25519 IPNS round trip");
            check(ChickPkgKeyStore.listKeys(root).size() == 3 && !JsonCodec.stringify(key.toPublicMap())
                    .contains(key.privateKeyPkcs8B64()), "public only");
            Path pack = Files.createDirectory(root.resolve("pack"));
            Path child = Files.createDirectory(pack.resolve("child"));
            check(!key.toString().contains(key.privateKeyPkcs8B64()), "private key redacted");
            var stored = JsonCodec.parseObject(Files.readString(root.resolve("keys/child.json")));
            String childMeta = META.replace("'sample'", "'child'");
            Files.writeString(child.resolve("chick-pkg.toml"), "key_scope='publisher'\n" + childMeta);
            expectIOException("Package signing requires an offline publisher key",
                    () -> LocalPackageSigner.signLocalPackage(child, key));
            Files.writeString(child.resolve("chick-pkg.toml"), "key_scope='package'\n" + childMeta);
            expectIOException("Package signing requires an offline publisher key",
                    () -> LocalPackageSigner.signLocalPackage(child, childPublisher));
            Files.writeString(child.resolve("chick-pkg.toml"), childMeta);
            Files.writeString(pack.resolve("chick-pkg.toml"), "absorb_nested=true\n" + META + """
                    [[subpackages]]
                    id='fixed'
                    cid='%s'
                    [[subpackages]]
                    id='child'
                    ipns='%s'
                    public_key='%s'
                    """.formatted(ROOT_CID, key.ipnsId(), childPublisher.publicKeyB64()));
            Path chart = Files.writeString(pack.resolve("song.bms"), "#TITLE original");
            var parent = LocalPackageSigner.signLocalPackage(pack, publisher);
            var signedChild = LocalPackageSigner.signLocalPackage(child, null, childPublisher, 0L, key.ipnsId());
            var signature = new LinkedHashMap<>(signedChild.toMap());
            for (var fields : List.of(stored, signature)) {
                check("ed25519".equals(fields.get("key_algo"))
                        && "pem-pkcs8-cleartext".equals(fields.get("key_format")), "key metadata");
            }
            signature.put("key_algo", "unsupported");
            expectIOException("Unsupported key_algo", () -> ChickPkgWireV010Test.parseSignature(signedChild, signature));
            check(!PackageSigner.verifySubpackageChain(parent, "child", null, signedChild, null, null).valid(), "missing digest");
            check(parent.keyScope() == KeyScope.publisher
                    && signedChild.keyScope() == KeyScope.publisher
                    && key.ipnsId().equals(signedChild.delegatedIpns()), "scopes and delegation");
            check(LocalPackageSigner.verifyLocalPackage(pack, publisher.publicKeyB64()).valid()
                    && LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.SIGNED, "signed");
            check(PackageSigner.verifySubpackageChain(parent, "fixed", ROOT_CID, null, null, null).valid()
                    && !PackageSigner.verifySubpackageChain(parent, "fixed", "wrong", null, null, null).valid(), "pinned CID");
            check(PackageSigner.verifySubpackageChain(parent, "child", null, signedChild, signedChild.filesDigest(), signedChild.chartsDigest()).valid(),
                    "trusted child");
            var wrong = LocalPackageSigner.signLocalPackage(child, publisher);
            check(!PackageSigner.verifySubpackageChain(parent, "child", null, wrong, signedChild.filesDigest(), signedChild.chartsDigest()).valid(),
                    "wrong child key");
            Files.writeString(chart, "#TITLE changed");
            check(LocalPackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.DIRTY, "dirty");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    static String cli(Path root, int expectedExit, String... args) throws Exception {
        return cliWithInput(root, expectedExit, "", args);
    }

    private static String cliWithInput(Path root, int expectedExit, String input, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                Main.class.getName(), "--data-dir", root.toString(), "--cli"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.UTF_8));
        }
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        check(process.waitFor() == expectedExit, args[0] + " exit code");
        return output;
    }

    private static void testAuthorCli() throws Exception {
        Path parent = Files.createTempDirectory("author-cli");
        try {
            Path root = Files.createDirectory(parent.resolve("data"));
            Path dir = Files.createDirectory(parent.resolve("pack"));
            Files.writeString(dir.resolve("chick-pkg.toml"), "key_scope='publisher'\n" + META);
            var generated = cli(root, 0, "key-gen", "--name", "test", "--scope", "publisher");
            var listed = cli(root, 0, "key-list");
            var key = ChickPkgKeyStore.loadKey(root, "test");
            var publicKey = JsonCodec.parseObject(generated);
            check(Boolean.TRUE.equals(publicKey.remove("ok")) && publicKey.equals(key.toPublicMap())
                    && JsonCodec.parseObject(listed).equals(Map.of("ok", true, "keys", List.of(publicKey))), "only public fields");
            var typo = JsonCodec.parseObject(cli(root, 2, "verify-sig", "--dir", dir.toString(), "--trust", key.ipnsId()));
            check(Boolean.FALSE.equals(typo.get("ok")) && typo.get("error").toString().contains("--trust"), "unknown flag");
            var missing = JsonCodec.parseObject(cli(root, 2, "sign", "--dir"));
            check(Boolean.FALSE.equals(missing.get("ok")) && missing.containsKey("error"), "missing option value");
            var signed = JsonCodec.parseObject(cli(root, 0, "sign", "--dir", dir.toString(), "--key", "test"));
            check(Boolean.TRUE.equals(signed.get("ok")) && "SIGNED".equals(signed.get("authoring_state"))
                    && key.ipnsId().equals(signed.get("ipns_id")),
                    "sign result");
            var scan = JsonCodec.parseObject(cli(root, 0, "scan-local", "--dir", dir.toString()));
            check(scan.keySet().containsAll(List.of("ignored_count", "song_dirs", "excluded_nested", "authoring_state")),
                    "scan fields");
            var verified = cli(root, 0, "verify-sig", "--dir", dir.toString(), "--trusted", key.ipnsId());
            var valid = JsonCodec.parseObject(verified);
            check(Boolean.TRUE.equals(valid.get("ok")) && Boolean.TRUE.equals(valid.get("valid")), "verify exit success");
            Files.writeString(dir.resolve("extra.xxx"), "changed");
            var dirty = JsonCodec.parseObject(cli(root, 1, "verify-sig", "--dir", dir.toString()));
            check(Boolean.FALSE.equals(dirty.get("ok")) && Boolean.FALSE.equals(dirty.get("valid"))
                    && "DIRTY".equals(dirty.get("authoring_state")), "verify invalid");
        } finally {
            WalUpdater.deleteTree(parent);
        }
    }

    private static void testPublisher() throws Exception {
        Path parent = Files.createTempDirectory("publisher");
        Path data = Files.createDirectory(parent.resolve("data"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            Path pack = Files.createDirectory(parent.resolve("My Pack"));
            Path song = Files.createDirectory(pack.resolve("[artist] ★Song★"));
            Path chart = Files.writeString(song.resolve("chart.bms"), "#TITLE Test\n");
            Files.writeString(pack.resolve(".DS_Store"), "excluded");
            var authors = List.of("Team \"A\"", "作者\\B");
            String event = "Event #1\nFinal";
            String revision = ChickPkgToml.parse(META).version;
            Path toml = pack.resolve(ChickPkgToml.FILE_NAME);
            var today = LocalDate.now();
            var defaults = JsonCodec.parseObject(cli(data, 0, "meta-get", "--dir", pack.toString()));
            check(Files.notExists(toml) && defaults.equals(Map.of("ok", true, "exists", false,
                    "id", "my-pack", "name", "My Pack", "authors", List.of(), "event", "",
                    "version", today.format(DateTimeFormatter.ofPattern("y-M-d")) + "-r1",
                    "preserve_stagefile", true, "absorb_nested", false, "source_sha256", "")), "metadata suggestions without writing");
            var fields = new LinkedHashMap<String, Object>(Map.of("id", "test-pack", "name", "Test",
                    "version", revision, "authors", authors, "event", event, "preserve_stagefile", false));
            var saved = JsonCodec.parseObject(cliWithInput(data, 0, JsonCodec.stringify(fields),
                    "meta-save", "--dir", pack.toString()));
            check(saved.equals(Map.of("ok", true, "path", toml.toString())), "metadata save path");
            var existing = JsonCodec.parseObject(cli(data, 0, "meta-get", "--dir", pack.toString()));
            fields.put("ok", true);
            fields.put("exists", true);
            fields.put("absorb_nested", false);
            fields.put("source_sha256", ThreeWayDiff.sha256OfFile(toml));
            check(existing.equals(fields), "saved metadata CLI round trip");
            fields.put("authors", List.of(42));
            var rejected = JsonCodec.parseObject(cliWithInput(data, 1, JsonCodec.stringify(fields),
                    "meta-save", "--dir", pack.toString()));
            check(Boolean.FALSE.equals(rejected.get("ok")), "reject non-string authors");
            Files.writeString(toml, "\n[ignore]\npatterns = [\"*.tmp\"]\n", StandardOpenOption.APPEND);
            Files.writeString(pack.resolve("hidden.tmp"), "excluded");
            PackagePublisher.writeMetadataToml(pack, "test-pack", "Test", revision + ".2", authors, event, false);
            var meta = ChickPkgToml.parse(Files.readString(toml));
            check(meta.id.equals("test-pack") && meta.name.equals("Test") && meta.version.equals(revision + ".2")
                    && meta.authors.equals(authors) && meta.event.equals(event) && !meta.preserveStagefile
                    && meta.ignorePatterns.equals(List.of("*.tmp")), "metadata round trip");
            expectThrows(IOException.class, "invalid id", () -> PackagePublisher.writeMetadataToml(
                    pack, "Bad", "Test", meta.version, authors, event, true));
            var pubKey = ChickPkgKeyStore.generateKey(data, "author", KeyScope.publisher);
            var key = ChickPkgKeyStore.generateKey(data, "pack-ipns", KeyScope.package_scope);
            var calls = new CopyOnWriteArrayList<String>();
            String prefix = "/proxy/api/v0/";
            server.createContext(prefix, ex -> {
                String method = ex.getRequestURI().getPath().substring(prefix.length());
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                calls.add(method);
                if (!"POST".equals(ex.getRequestMethod())) { sendText(ex, 405, ""); return; }
                switch (method) {
                    case "add" -> {
                        if (!"true".equals(first(q, "wrap-with-directory")) || !"1".equals(first(q, "cid-version"))
                                || !"true".equals(first(q, "raw-leaves")) || !"false".equals(first(q, "pin"))
                                || !"size-1048576".equals(first(q, "chunker"))
                                || !body.contains("filename=\"%5Bartist%5D%20%E2%98%85Song%E2%98%85/chart.bms\"")
                                || !body.contains("#TITLE Test") || body.contains("filename=\"chick-pkg-sig.json\"")
                                || !body.contains("filename=\"chick-pkg-index.json\"")
                                || !body.contains("filename=\"chick-pkg.toml\"") || body.contains(".DS_Store")
                                || body.contains("hidden.tmp") || body.contains("excluded")) {
                            sendText(ex, 400, "unexpected upload"); return;
                        }
                        sendText(ex, 200, "{\"Name\":\"chart.bms\",\"Hash\":\"leaf\"}\n"
                                + "{\"Name\":\"\",\"Hash\":\"" + ROOT_CID + "\"}");
                    }
                    case "id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", "publisher")));
                    case "pin/ls" -> sendText(ex, 200, "{\"Keys\":{}}");
                    case "pin/add" -> sendText(ex, 200, "{}");
                    case "files/stat" -> sendText(ex, 500, "file does not exist");
                    case "files/mkdir" -> sendText(ex, "/chick-pkg/pub".equals(first(q, "arg"))
                            && "true".equals(first(q, "parents")) ? 200 : 400, "");
                    case "files/rm" -> sendText(ex, "/chick-pkg/pub/test-pack".equals(first(q, "arg"))
                            && "true".equals(first(q, "recursive")) ? 500 : 400, "file does not exist");
                    case "files/cp" -> {
                        List<String> args = q.getOrDefault("arg", List.of());
                        sendText(ex, args.equals(List.of("/ipfs/" + ROOT_CID, "/chick-pkg/pub/test-pack")) ? 200 : 400, "");
                    }
                    case "key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "key/import" -> sendText(ex, body.contains("BEGIN PRIVATE KEY") ? 200 : 400,
                            JsonCodec.stringify(Map.of("Id", key.ipnsId())));
                    case "name/publish" -> sendText(ex, ("/ipfs/" + ROOT_CID).equals(first(q, "arg"))
                            && "pack-ipns".equals(first(q, "key")) && "8760h".equals(first(q, "lifetime")) ? 200 : 400,
                            JsonCodec.stringify(Map.of("Name", key.ipnsId())));
                    default -> sendText(ex, 404, "");
                }
            });
            server.start();
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy/";
            cfg.save(data);
            var messages = new ArrayList<String>();
            var result = PackagePublisher.publish(data, data, pack, pubKey.keyId(), key.keyId(), true, true, null,
                    null, new KuboClient.CancellationToken(), messages::add, null, false);
            check(calls.equals(List.of("id", "add", "id", "pin/ls", "pin/ls", "pin/add", "files/stat", "files/mkdir", "files/cp", "key/list", "id", "key/import", "name/publish")),
                    "publish sequence: " + calls);
            var publication = ChickPkgConfig.State.load(data);
            var pins = publication.kuboPeers.get("publisher").published.get(meta.id);
            check(publication.published.get(meta.id).cid.equals(ROOT_CID) && pins.pinnedCid.equals(ROOT_CID)
                    && pins.mfsPath.equals(result.mfsPath()) && pins.mfsCid.equals(ROOT_CID), "publication state");
            check(result.cid().equals(ROOT_CID) && result.ipnsPublished() && result.ipnsId().equals(key.ipnsId())
                    && result.signerIpnsId().equals(pubKey.ipnsId())
                    && "/chick-pkg/pub/test-pack".equals(result.mfsPath())
                    && messages.contains("1 chart.bms") && result.fileCount() == 3
                    && result.totalBytes() == Files.size(chart) + Files.size(toml)
                    + Files.size(pack.resolve(ChickPkgIndex.FILE_NAME)), "published package");
            calls.clear();
            var output = JsonCodec.parseObject(cli(data, 0, "publish", "--dir", pack.toString(), "--key", "author"));
            check(Boolean.TRUE.equals(output.get("ok")) && ROOT_CID.equals(output.get("cid"))
                    && meta.id.equals(output.get("id")) && meta.name.equals(output.get("name"))
                    && meta.version.equals(output.get("version")) && "".equals(output.get("ipnsId"))
                    && pubKey.ipnsId().equals(output.get("signerIpnsId"))
                    && "/chick-pkg/pub/test-pack".equals(output.get("mfsPath"))
                    && "author".equals(output.get("keyName")) && JsonCodec.asLong(output, "fileCount") == result.fileCount()
                    && JsonCodec.asLong(output, "totalBytes") > 0
                    && Boolean.FALSE.equals(output.get("ipnsPublished"))
                    && calls.equals(List.of("id", "add", "id", "pin/add", "files/stat", "files/mkdir", "files/cp")),
                    "CID-only CLI publish");
            calls.clear();
            try (var client = new PackageService(data, data).openKubo()) {
                var cancelled = new KuboClient.CancellationToken();
                cancelled.cancel();
                expectThrows(KuboClient.CancelledException.class, "cancel upload",
                        () -> client.addDirectory(pack, List.of("chick-pkg.toml"), true, cancelled, null));
                expectThrows(IOException.class, "reject traversal",
                        () -> client.addDirectory(pack, List.of("../config.toml"), true, null, null));
                check(calls.isEmpty(), "no request on cancellation or invalid input");
            }
            PackagePublisher.addCidSubscription(data, meta.id, meta.name, ROOT_CID);
            check(ChickPkgConfig.load(data).subscriptions.size() == 1, "subscription added");
            String updated = "b" + "a".repeat(58);
            PackagePublisher.addCidSubscription(data, meta.id, "Updated", updated);
            check(ChickPkgConfig.load(data).subscriptions.equals(List.of(
                    new ChickPkgConfig.Subscription(meta.id, "Updated", updated, true))), "subscription replaced");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(parent);
        }
    }

    private static void testKeyRecovery() throws Exception {
        Path root = Files.createTempDirectory("key-import");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            var key = ChickPkgKeyStore.generateKey(root, "restore", KeyScope.package_scope);
            var pem = ChickPkgKeyStore.toPkcs8Pem(ChickPkgKeyStore.loadKey(root, "restore"));
            for (String endpoint : List.of("http://192.0.2.1", "https://192.0.2.1")) {
                try (var client = new KuboClient(URI.create(endpoint), "")) {
                    expectIOException("Refusing private-key import", () -> client.keyImportPkcs8Pem("restore", "dummy"));
                }
            }
            AtomicBoolean present = new AtomicBoolean();
            server.createContext("/api/v0/", ex -> {
                var query = parseQuery(ex.getRequestURI().getRawQuery());
                var info = Map.of("Name", "restore", "Id", key.ipnsId());
                if (!"POST".equals(ex.getRequestMethod())) { sendText(ex, 405, ""); return; }
                switch (ex.getRequestURI().getPath()) {
                    case "/api/v0/key/import" -> {
                        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        if (!"restore".equals(first(query, "arg")) || !"pem-pkcs8-cleartext".equals(first(query, "format"))
                                || !ex.getRequestHeaders().getFirst("Content-Type").startsWith("multipart/form-data; boundary=")
                                || !body.contains("name=\"file\"") || !body.contains(pem)) {
                            sendText(ex, 400, "bad multipart");
                            return;
                        }
                        present.set(true);
                        sendText(ex, 200, JsonCodec.stringify(info));
                    }
                    case "/api/v0/key/rm" -> sendText(ex, present.getAndSet(false) ? 200 : 500, "key does not exist");
                    case "/api/v0/key/list" -> sendText(ex, 200, JsonCodec.stringify(
                            Map.of("Keys", present.get() ? List.of(info) : List.of())));
                    case "/api/v0/id" -> sendText(ex, 200, "{\"ID\":\"recovery-peer\"}");
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"test\"}");
                    default -> sendText(ex, 401, "unauthorized");
                }
            });
            server.start();
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.save(root);
            var imported = cli(root, 0, "key-import-kubo", "--name", "restore");
            check(present.get() && key.ipnsId().equals(JsonCodec.parseObject(imported).get("ipns_id"))
                    && !imported.contains(key.privateKeyPkcs8B64()), "CLI import");
            var reimported = cli(root, 0, "key-import-kubo", "--name", "restore");
            check(Boolean.TRUE.equals(JsonCodec.parseObject(reimported).get("already_present")), "CLI re-import idempotent");
            try (var client = new PackageService(root, root).openKubo(cfg)) {
                check("DEGRADED".equals(client.healthCheck().get("nodeState")), "unauthorized diagnostic");
                client.keyRemove("restore");
                check(client.keyImportPkcs8Pem("restore", pem).equals(key.ipnsId()), "import ID");
                check(client.keyList().equals(Map.of("restore", key.ipnsId())), "listed");
                client.keyRemove("restore");
                check(client.keyList().isEmpty() && client.keyImportPkcs8Pem("restore", pem).equals(key.ipnsId()), "restore");
                server.stop(0);
                check("OFFLINE".equals(client.healthCheck().get("nodeState")), "offline");
            }
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testSignedSync() throws Exception {
        var legacy = ChickPkgConfig.State.PackageRecord.fromMap("old", Map.of("files",
                Map.of("song.bms", Map.of("state", "INSTALLED", "category", "chart"))));
        check(legacy.lifecycle == ChickPkgConfig.PackageLifecycle.UNINSTALLED
                && legacy.files.get("song.bms").state() == ChickPkgConfig.FileState.MANAGED, "legacy state");
        Path root = Files.createTempDirectory("signed");
        Path source = Files.createDirectory(root.resolve("author"));
        var bodies = new ConcurrentHashMap<String, String>();
        var links = new CopyOnWriteArrayList<Map<String, Object>>();
        HttpServer server = startContentServer(bodies, Map.of(ROOT_CID, links));
        try {
            var signer = ChickPkgKeyStore.generateKey(root, "first", KeyScope.publisher);
            var other = ChickPkgKeyStore.generateKey(root, "other", KeyScope.publisher);
            var pkgIpns = ChickPkgKeyStore.generateKey(root, "pack-ipns", KeyScope.package_scope);
            Files.writeString(source.resolve("chick-pkg.toml"), META);
            Files.writeString(source.resolve("song.bms"), "#TITLE original");
            var envelope = LocalPackageSigner.signLocalPackage(source, null, signer, 0L, pkgIpns.ipnsId());
            for (String name : List.of("chick-pkg.toml", "song.bms", ChickPkgIndex.FILE_NAME)) {
                bodies.put(ROOT_CID + "/" + name, Files.readString(source.resolve(name)));
                links.add(Map.of("Name", name, "Type", 2, "Hash", ROOT_CID));
            }
            server.createContext("/api/v0/name/resolve", ex -> sendText(ex, 200, "{\"Path\":\"/ipfs/" + ROOT_CID + "\"}"));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Pack", ROOT_CID, true));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("wrong", "Wrong", other.ipnsId(), true));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("right", "Right", pkgIpns.ipnsId(), true));
            cfg.save(root);
            var svc = new PackageService(root, root);
            expectThrows(IOException.class, "wrong IPNS key", () -> svc.syncSubscriptions("wrong", null, null));
            svc.syncSubscriptions("right", null, null);
            check(signer.ipnsId().equals(ChickPkgConfig.State.load(root).packages.get("right").trustedIpnsId),
                    "delegated IPNS subscription pins publisher key as trustedIpnsId");
            svc.syncSubscriptions("sub", null, null);
            var installed = ChickPkgConfig.State.load(root);
            var rec = installed.packages.get("sub");
            check(rec.signedAtEpochMs == envelope.signedAtEpochMs() && rec.signedAtEpochMs > 0
                    && envelope.id().equals(rec.authenticatedPackageId), "authenticated version persisted");
            rec.signedAtEpochMs++;
            installed.save(root);
            expectIOException("Signed package rollback rejected", () -> svc.syncSubscriptions("sub", null, null));
            rec.signedAtEpochMs = envelope.signedAtEpochMs();
            rec.authenticatedPackageId = "different";
            installed.save(root);
            expectIOException("previously authenticated package ID", () -> svc.syncSubscriptions("sub", null, null));
            rec.authenticatedPackageId = envelope.id();
            installed.save(root);
            check(rec.trustedIpnsId.equals(signer.ipnsId()) && rec.keyScope.equals("publisher")
                    && rec.lifecycle == ChickPkgConfig.PackageLifecycle.INSTALLED, "trusted signer persisted");
            var status = JsonCodec.parseObject(cli(root, 0, "status"));
            var item = (Map<?, ?>) JsonCodec.asList(status, "subscriptions").get(0);
            check("INSTALLED".equals(item.get("lifecycle")) && "UNPINNED".equals(item.get("seedingState")), "CLI status");
            var changed = new ChickPkgConfig.Subscription("sub", "Pack", ROOT_CID.replace("gdyr", "gdyq"), true);
            check(ChickPkgConfig.lifecycleOf(changed, rec) == ChickPkgConfig.PackageLifecycle.UPDATE_AVAILABLE, "changed CID");
            String before = Files.readString(root.resolve("state.json"));
            String idxKey = ROOT_CID + "/" + ChickPkgIndex.FILE_NAME;
            String origIdxJson = bodies.get(idxKey);
            LocalPackageSigner.signLocalPackage(source, other);
            bodies.put(idxKey, Files.readString(source.resolve(ChickPkgIndex.FILE_NAME)));
            expectThrows(IOException.class, "changed signer", () -> svc.syncSubscriptions("sub", null, null));
            var original = cfg.subscriptions.set(0, new ChickPkgConfig.Subscription("sub", "Pack", other.ipnsId(), true));
            cfg.save(root);
            expectIOException("Signer key changed from previously trusted IPNS ID", () -> svc.syncSubscriptions("sub", null, null));
            cfg.subscriptions.set(0, original);
            cfg.save(root);
            bodies.put(idxKey, origIdxJson);
            bodies.put(ROOT_CID + "/chick-pkg.toml", META + "\n# tampered\n");
            expectThrows(IOException.class, "changed payload", () -> svc.syncSubscriptions("sub", null, null));
            bodies.put(ROOT_CID + "/chick-pkg.toml", META);
            bodies.put(idxKey, origIdxJson.replace(envelope.signatureB64(), Base64.getEncoder().encodeToString(new byte[64])));
            String input = """
                    {"id":1,"method":"pack.syncNow","params":{"id":"sub"}}
                    {"id":2,"method":"shutdown"}
                    """;
            var out = new ByteArrayOutputStream();
            new StdioDaemon(root, root, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out, System.err).run();
            check(out.toString(StandardCharsets.UTF_8).contains("\"jobState\":\"FAILED\""), "bad signature fails job");
            var unsignedIdx = JsonCodec.parseObject(origIdxJson);
            unsignedIdx.remove("signature");
            bodies.put(idxKey, JsonCodec.stringify(unsignedIdx));
            expectThrows(IOException.class, "missing signature", () -> svc.syncSubscriptions("sub", null, null));
            check(Files.readString(root.resolve("state.json")).equals(before) && Files.notExists(root.resolve("tx.journal"))
                    && Files.readString(root.resolve("ipfs/Pack/song.bms")).equals("#TITLE original"), "no WAL mutation");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testReconcile() throws Exception {
        Path root = Files.createTempDirectory("reconcile");
        Path data = Files.createDirectories(root.resolve("data"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var content = Map.of("chick-pkg.toml", META, "song.bms", "#TITLE Song");
        String reconcileIndex = unsignedIndexJson(META, content);
        var links = new ArrayList<Map<String, Object>>();
        content.keySet().forEach(n -> links.add(Map.of("Name", n, "Type", 2, "Hash", ROOT_CID)));
        links.add(Map.of("Name", ChickPkgIndex.FILE_NAME, "Type", 2, "Hash", ROOT_CID));
        var pins = new ConcurrentHashMap<String, String>();
        var pinAliases = new ConcurrentHashMap<String, String>();
        var mfs = new ConcurrentHashMap<String, String>();
        var info = new ConcurrentHashMap<String, String>();
        var calls = new CopyOnWriteArrayList<String>();
        info.put("peer", "first");
        String foreign = "b" + "a".repeat(58);
        String sub = "/chick-pkg/sub/sub";
        String pub = "/chick-pkg/pub/sample";
        server.createContext("/api/v0/", ex -> {
            var q = parseQuery(ex.getRequestURI().getRawQuery());
            String arg = first(q, "arg");
            String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
            calls.add(op);
            switch (op) {
                case "id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", info.get("peer"))));
                case "version" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Version", "test")));
                case "diag/healthy" -> sendText(ex, 200, "ok");
                case "ls" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", links)))));
                case "cat" -> {
                    String rel = arg.substring(ROOT_CID.length() + 1);
                    sendText(ex, 200, ChickPkgIndex.FILE_NAME.equals(rel) ? reconcileIndex : content.get(rel));
                }
                case "add" -> {
                    ex.getRequestBody().readAllBytes();
                    info.put("pin", first(q, "pin"));
                    if ("true".equals(info.get("pin"))) pins.put(ROOT_CID, "true");
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Name", "", "Hash", ROOT_CID)));
                }
                case "pin/add" -> {
                    pins.put(arg, first(q, "recursive"));
                    String resolved = arg.equals(ROOT_CID) ? ROOT_CID
                            : "b" + String.format("%058x", Math.abs(arg.hashCode())).replace('0', 'a').replace('1', 'b').replace('8', 'c').replace('9', 'd');
                    if (!arg.equals(ROOT_CID)) pinAliases.put(resolved, arg);
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(resolved))));
                }
                case "pin/rm" -> {
                    String key = pinAliases.getOrDefault(arg, arg);
                    pins.remove(key, first(q, "recursive"));
                    sendText(ex, 200, "{}");
                }
                case "pin/ls" -> {
                    if (arg == null || arg.isBlank()) calls.add("unfiltered");
                    String key = pinAliases.getOrDefault(arg, arg);
                    boolean found = key != null && pins.containsKey(key)
                            && ("all".equals(first(q, "type")) || "true".equals(pins.get(key)));
                    String pinType = "true".equals(pins.get(key)) ? "recursive" : "direct";
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", found ? Map.of(arg, Map.of("Type", pinType)) : Map.of())));
                }
                case "files/stat" -> {
                    if (mfs.containsKey(arg)) sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", mfs.get(arg))));
                    else sendText(ex, 500, "file does not exist");
                }
                case "files/mkdir" -> sendText(ex, 200, "{}");
                case "files/rm" -> {
                    mfs.remove(arg);
                    sendText(ex, 200, "{}");
                }
                case "files/cp" -> {
                    mfs.put(q.get("arg").get(1), arg.substring("/ipfs/".length()));
                    sendText(ex, 200, "{}");
                }
                case "key/list" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", info.containsKey("key")
                        ? List.of(Map.of("Name", "pack-ipns", "Id", info.get("key"))) : List.of())));
                case "key/import" -> {
                    ex.getRequestBody().readAllBytes();
                    info.put("key", info.getOrDefault("expectedIpns", ""));
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Name", "pack-ipns", "Id", info.get("key"))));
                }
                case "name/publish" -> sendText(ex, 200, JsonCodec.stringify(Map.of(
                        "Name", info.getOrDefault("expectedIpns", ""), "Value", "/ipfs/" + ROOT_CID)));
                default -> sendText(ex, 404, "");
            }
        });
        server.start();
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Pack", ROOT_CID, true));
            var svc = new PackageService(data, root);
            for (var mode : List.of(ChickPkgConfig.Seeding.none, ChickPkgConfig.Seeding.installed_only,
                    ChickPkgConfig.Seeding.full_pack)) {
                cfg.seeding = mode;
                cfg.save(data);
                svc.syncSubscriptions(null, null, null);
                if (mode != ChickPkgConfig.Seeding.full_pack)
                    check(mfs.isEmpty() && !calls.contains("files/cp"), "no partial MFS");
                if (mode == ChickPkgConfig.Seeding.installed_only)
                    check("false".equals(pins.get(ROOT_CID)) && "true".equals(pins.get(ROOT_CID + "/song.bms")),
                            "recursive file pin");
            }
            check(ROOT_CID.equals(mfs.get(sub)) && pins.equals(Map.of(ROOT_CID, "true")), "full link");
            var online = svc.reconcile(null, true, null);
            check(online.nodeState() == PackageService.NodeReconcileState.ONLINE
                    && !online.packages().get(0).localDrift() && online.packages().get(0).drifts().isEmpty(),
                    "online: " + online);
            cfg.seeding = ChickPkgConfig.Seeding.installed_only;
            cfg.save(data);
            svc.syncSubscriptions(null, null, null);
            check(mfs.isEmpty() && "false".equals(pins.get(ROOT_CID)), "downgrade releases link");
            cfg.seeding = ChickPkgConfig.Seeding.full_pack;
            cfg.save(data);
            svc.syncSubscriptions(null, null, null);
            var removed = svc.unpinSubscription("sub");
            check(removed.mfsRemoved() && removed.pinsRemoved() && pins.isEmpty() && mfs.isEmpty(), "matched unpin");
            svc.syncSubscriptions(null, null, null);
            mfs.put(sub, foreign);
            calls.clear();
            var blocked = svc.unpinSubscription("sub");
            check(blocked.mfsDriftBlocked() && !calls.contains("files/rm") && pins.isEmpty()
                    && foreign.equals(mfs.get(sub)), "foreign entry protected");
            check(svc.reconcile("sub", false, null).packages().get(0).drifts()
                    .contains(PackageService.DriftKind.DRIFT_MFS), "blocked path tracked");
            var key = ChickPkgKeyStore.generateKey(data, "author", KeyScope.publisher);
            Path pack = Files.createDirectories(root.resolve("source"));
            Files.writeString(pack.resolve("chick-pkg.toml"), META);
            Files.writeString(pack.resolve("song.bms"), "#TITLE Song");
            calls.clear();
            var result = PackagePublisher.publish(data, root, pack, "author", false, false, null, null, null);
            check(result.mfsPath().isEmpty() && "false".equals(info.get("pin")) && !calls.contains("files/cp"),
                    "unseeded publication");
            check(svc.reconcile("sample", false, null).keyDrifts().isEmpty(),
                    "offline publisher key never triggers DRIFT_KEY");
            var ipnsKey = ChickPkgKeyStore.generateKey(data, "pack-ipns", KeyScope.package_scope);
            info.put("expectedIpns", ipnsKey.ipnsId());
            PackagePublisher.publish(data, root, pack, key.keyId(), ipnsKey.keyId(),
                    true, true, null, null, null, null, null, false);
            check(ROOT_CID.equals(mfs.get(pub)), "publication link");
            info.remove("key");
            check(svc.reconcile("sample", false, null).keyDrifts().contains(PackageService.DriftKind.DRIFT_KEY),
                    "missing package key");
            info.put("key", ipnsKey.ipnsId() + "x");
            pins.clear();
            mfs.put(pub, foreign);
            var faults = svc.reconcile("sample", false, null).published().get(0).drifts();
            check(faults.containsAll(EnumSet.of(PackageService.DriftKind.DRIFT_PIN,
                    PackageService.DriftKind.DRIFT_MFS, PackageService.DriftKind.KEY_MISMATCH)), "faults " + faults);
            var json = JsonCodec.parseObject(cli(data, 0, "reconcile", "--id", "sample", "--verify-hashes"));
            check(Boolean.TRUE.equals(json.get("ok")) && "ONLINE".equals(json.get("nodeState"))
                    && JsonCodec.asList(json, "published").size() == 1 && !calls.contains("unfiltered"), "CLI reconcile");
            var unpin = JsonCodec.parseObject(cli(data, 0, "unpin", "--id", "sample"));
            check(Boolean.TRUE.equals(unpin.get("mfsDriftBlocked")) && Boolean.TRUE.equals(unpin.get("pinsRemoved"))
                    && Boolean.FALSE.equals(unpin.get("mfsRemoved")) && foreign.equals(mfs.get(pub)), "CLI unpin");
            info.put("peer", "second");
            var changed = svc.reconcile(null, false, null);
            check(changed.peerChanged() && changed.packages().get(0).drifts()
                    .contains(PackageService.DriftKind.PEER_CHANGED), "peer changed");
            info.put("peer", "first");
            svc.reconcile(null, false, null);
            server.stop(0);
            Files.writeString(root.resolve("ipfs/Pack/song.bms"), "#TITLE Edit");
            var offline = svc.reconcile(null, true, null);
            check(offline.nodeState() == PackageService.NodeReconcileState.KUBO_OFFLINE
                    && offline.packages().get(0).localDrift() && offline.published().get(0).drifts().isEmpty(),
                    "offline local audit");
            Path journal = data.resolve("tx.journal");
            for (String stage : List.of("STAGING", "COMMITTED")) {
                String tx = JsonCodec.stringify(Map.of("schemaVersion", 3, "packageId", "sub", "packageName", "Pack",
                        "stage", stage));
                Files.writeString(journal, tx);
                var pending = svc.reconcile("sub", false, null).packages().get(0);
                String expected = stage.equals("STAGING") ? "RECOVERY_PENDING" : "CLEANUP_PENDING";
                check(pending.localDrift() && expected.equals(pending.localStatus())
                        && Files.readString(journal).equals(tx), "journal retained");
            }
            Files.delete(journal);
            check(ChickPkgConfig.State.load(data).packages.get("sub").lifecycle
                    == ChickPkgConfig.PackageLifecycle.INSTALLED, "journal overlay not persisted");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testPolicies() throws Exception {
        String cid = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        var content = Map.of("chick-pkg.toml", META, "song.bms", "#BMP01 frame.mpg", "frame.mpg", "frame",
                "edit.mp4", "original", "removed.mp4", "removed", "keep.mp4", "keep");
        String policiesIndex = unsignedIndexJson(META, content);
        var links = new ArrayList<Map<String, Object>>();
        content.keySet().forEach(n -> links.add(Map.of("Name", n, "Type", 2, "Hash", cid)));
        links.add(Map.of("Name", ChickPkgIndex.FILE_NAME, "Type", 2, "Hash", cid));
        List<String> pins = new CopyOnWriteArrayList<>();
        AtomicInteger diagnostics = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/", ex -> {
            if (!ex.getRequestMethod().equals("POST")) { sendText(ex, 405, ""); return; }
            var query = parseQuery(ex.getRequestURI().getRawQuery());
            String arg = first(query, "arg");
            switch (ex.getRequestURI().getPath()) {
                case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"test\"}");
                case "/api/v0/diag/healthy" -> {
                    diagnostics.incrementAndGet();
                    sendText(ex, 200, "ok");
                }
                case "/api/v0/ls" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", links)))));
                case "/api/v0/cat" -> {
                    String rel = arg.substring(cid.length() + 1);
                    sendText(ex, 200, ChickPkgIndex.FILE_NAME.equals(rel) ? policiesIndex : content.get(rel));
                }
                case "/api/v0/pin/add" -> {
                    pins.add(first(query, "recursive") + ":" + arg);
                    sendText(ex, 200, "{}");
                }
                case "/api/v0/pin/ls" -> sendText(ex, 200, "{\"Keys\":{}}");
                case "/api/v0/pin/rm" -> sendText(ex, 200, "{}");
                default -> sendText(ex, 404, "unsupported");
            }
        });
        server.start();
        Path root = Files.createTempDirectory("policies");
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Pack", cid, true));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("disabled", "Other", cid, false));
            cfg.save(root);
            var service = new PackageService(root, root);
            var installed = service.syncSubscriptions(null, null, null);
            check(installed.size() == 1 && installed.get(0).downloadedFiles() == content.size() && pins.isEmpty(), "none");
            Path pack = root.resolve("ipfs/Pack");
            Files.writeString(pack.resolve("edit.mp4"), "mine");
            Files.delete(pack.resolve("removed.mp4"));
            cfg.includeBga = false;
            cfg.seeding = ChickPkgConfig.Seeding.installed_only;
            cfg.save(root);
            var off = service.syncSubscriptions(null, null, null).get(0);
            check(off.deletedFiles() == 1 && Files.notExists(pack.resolve("frame.mpg")), "off only deletes unmodified BGA");
            check(Files.exists(pack.resolve("keep.mp4")) && Files.readString(pack.resolve("edit.mp4")).equals("mine"), "keep edits");
            var state = ChickPkgConfig.State.load(root);
            check(state.packages.get("disabled").lifecycle == ChickPkgConfig.PackageLifecycle.DISABLED, "disabled");
            var installedRecord = state.packages.get("sub");
            check(installedRecord.lifecycle == ChickPkgConfig.PackageLifecycle.INSTALLED
                    && installedRecord.seedingState() == ChickPkgConfig.SeedingState.PINNED_INSTALLED, "installed only");
            var files = installedRecord.files;
            check(files.get("frame.mpg").state() == ChickPkgConfig.FileState.EXCLUDED_BY_POLICY
                    && files.get("removed.mp4").state() == ChickPkgConfig.FileState.USER_DELETED
                    && files.get("edit.mp4").state() == ChickPkgConfig.FileState.MODIFIED_BY_USER
                    && files.get("song.bms").state() == ChickPkgConfig.FileState.MANAGED, "four file states");
            check(Set.copyOf(pins).equals(Set.of("false:" + cid, "true:" + cid + "/song.bms",
                    "true:" + cid + "/keep.mp4", "true:" + cid + "/chick-pkg.toml")), "installed pins");
            pins.clear();
            cfg.seeding = ChickPkgConfig.Seeding.full_pack;
            cfg.save(root);
            var full = service.syncSubscriptions(null, null, null).get(0);
            check(ChickPkgConfig.State.load(root).packages.get("sub").seedingState()
                    == ChickPkgConfig.SeedingState.PINNED_FULL, "recursive pin");
            check(pins.equals(List.of("true:" + cid)) && full.warnings().stream().anyMatch(w -> w.contains("full_pack")), "full warning");
            cfg.includeBga = true;
            cfg.seeding = ChickPkgConfig.Seeding.none;
            cfg.save(root);
            check(service.syncSubscriptions(null, null, null).get(0).downloadedFiles() == 1, "on restores only excluded");
            check(Files.readString(pack.resolve("frame.mpg")).equals("frame") && Files.notExists(pack.resolve("removed.mp4"))
                    && Files.readString(pack.resolve("edit.mp4")).equals("mine"), "toggle preserves user intent");
            testControls(root, cid);
            check(diagnostics.get() == 1, "health diagnostics");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testControls(Path root, String cid) throws Exception {
        String input = """
                {"id":1,"method":"ipfs.healthCheck"}
                {"id":2,"method":"pack.syncNow","params":{"id":"sub"}}
                {"id":3,"method":"ipfs.pinControl","params":{"action":"pin","cid":"%s"}}
                {"id":4,"method":"ipfs.pinControl","params":{"action":"list"}}
                {"id":5,"method":"ipfs.pinControl","params":{"action":"unpin","cid":"%s"}}
                {"id":6,"method":"ipfs.pinControl","params":{"action":"invalid"}}
                {"id":7,"method":"shutdown"}
                """.formatted(cid, cid);
        var out = new ByteArrayOutputStream();
        long start = System.nanoTime();
        new StdioDaemon(root, root, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out, System.err).run();
        check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10), "control deadline");
        Set<String> accepted = new HashSet<>();
        Set<Long> responses = new HashSet<>();
        String unpinJob = null;
        boolean unpinCompleted = false;
        for (String line : out.toString(StandardCharsets.UTF_8).lines().toList()) {
            var msg = JsonCodec.parseObject(line);
            if ("chickpkg/jobStatus".equals(msg.get("method"))) {
                var status = JsonCodec.asObject(msg, "params");
                if ("RUNNING".equals(status.get("jobState"))) {
                    check(accepted.contains(status.get("jobId")), line);
                    continue;
                }
                check("SUCCEEDED".equals(status.get("jobState")) && accepted.remove(status.get("jobId")) && "completed".equals(status.get("status")), line);
                if (status.get("jobId").equals(unpinJob)) {
                    var unpinned = JsonCodec.asObject(status, "result");
                    check("UNPINNED".equals(unpinned.get("seedingState")) && Boolean.TRUE.equals(unpinned.get("ok"))
                            && Boolean.TRUE.equals(unpinned.get("verified")), line);
                    unpinCompleted = true;
                }
                continue;
            }
            long id = JsonCodec.asLong(msg, "id");
            check(responses.add(id), "unique response");
            var result = JsonCodec.asObject(msg, "result");
            if (id == 6) check(msg.containsKey("error"), line);
            else check(result != null, line);
            if (id == 1) check("ONLINE".equals(result.get("nodeState")) && Boolean.TRUE.equals(result.get("healthy")), line);
            if (id == 4) check(result.containsKey("Keys"), line);
            if (id == 2 || id == 3 || id == 5) check(Boolean.TRUE.equals(result.get("accepted"))
                    && "ACCEPTED".equals(result.get("jobState")) && accepted.add(JsonCodec.asString(result, "jobId")), line);
            if (id == 5) unpinJob = JsonCodec.asString(result, "jobId");
        }
        check(responses.size() == 7 && accepted.isEmpty() && unpinCompleted, "responses and completion notifications");
    }

    private static void testControlDeadline() throws Exception {
        Path data = Files.createTempDirectory("deadline");
        var release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/version", ex -> {
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.save(data);
            String input = """
                    {"id":1,"method":"ipfs.healthCheck"}
                    {"id":2,"method":"pack.syncNow"}
                    {"id":3,"method":"shutdown"}
                    """;
            var out = new ByteArrayOutputStream();
            long start = System.nanoTime();
            new StdioDaemon(data, data, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                    out, System.err).run();
            check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10), "timeout budget");
            var lines = out.toString(StandardCharsets.UTF_8).lines().map(JsonCodec::parseObject).toList();
            check(Long.valueOf(2).equals(lines.get(0).get("id"))
                    && Boolean.TRUE.equals(JsonCodec.asObject(lines.get(0), "result").get("accepted")), "immediate acceptance");
            var health = lines.stream().filter(m -> Long.valueOf(1).equals(m.get("id"))).toList();
            check(health.size() == 1 && health.get(0).containsKey("error"), "one timeout response");
        } finally {
            release.countDown();
            server.stop(0);
            WalUpdater.deleteTree(data);
        }
    }

    private static void testJsonCodec() {
        Map<String, Object> obj = JsonCodec.parseObject("{\"a\":1,\"b\":\"한글\\n줄\",\"c\":[true,null,false]}");
        check(JsonCodec.asLong(obj, "a") == 1L, "int parse");
        check("한글\n줄".equals(JsonCodec.asString(obj, "b")), "unicode escape");
        check(JsonCodec.asList(obj, "c").size() == 3, "array size");
        String wire = JsonCodec.stringify(obj);
        check(!wire.contains("\n"), "single-line NDJSON");
        check(JsonCodec.parseObject(wire).equals(obj), "round-trip");
        expectThrows(IllegalArgumentException.class, "trailing garbage", () -> JsonCodec.parse("{\"a\":1} extra"));
        expectThrows(IllegalArgumentException.class, "control char", () -> JsonCodec.parse("\"raw\nnewline\""));
    }

    private static void testPathSafety() throws Exception {
        expectThrows(IOException.class, "wire separator", () -> PathSafety.normalizeRelativePath("song01\\chart.bms"));
        expectThrows(IOException.class, "traversal", () -> PathSafety.normalizeRelativePath("a/../b.bms"));
        expectThrows(IOException.class, "absolute", () -> PathSafety.normalizeRelativePath("/etc/passwd"));
        expectThrows(IOException.class, "drive", () -> PathSafety.normalizeRelativePath("C:/Windows/a.bms"));
        expectThrows(IOException.class, "ads", () -> PathSafety.normalizeRelativePath("song/a.bms:stream"));
        expectThrows(IOException.class, "reserved CON", () -> PathSafety.normalizeRelativePath("song/CON.bms"));
        expectThrows(IOException.class, "trailing dot", () -> PathSafety.normalizeRelativePath("song/bad./a.bms"));
        expectThrows(IOException.class, "case collision",
                () -> PathSafety.checkCaseCollisions(List.of("Song/Chart.bms", "song/chart.bms")));
        check(PathSafety.isCp932Encodable("song01/日本語.bms"), "CP932 Japanese");
        check(!PathSafety.isCp932Encodable("song01/한국어.bms"), "Non-CP932 Korean warning");
        check("pack-01".equals(PathSafety.validatePackageName("pack-01")), "valid package name");
        expectThrows(IOException.class, "dot package name", () -> PathSafety.validatePackageName(".hidden"));
    }

    private static void testRpcEndpoints() throws Exception {
        var resolve = KuboClient.class.getDeclaredMethod("resolveApiUri", URI.class, String.class);
        resolve.setAccessible(true);
        String api = "api/v0/cat?arg=a%2Fb%20c%25&other=x+y";
        for (String prefix : List.of("https://host/ipfs-api", "https://host:8443/ipfs%20api")) {
            URI expected = URI.create(prefix + "/" + api);
            check(expected.equals(resolve.invoke(null, URI.create(prefix), "/" + api)), "raw API path and query");
            check(expected.equals(resolve.invoke(null, URI.create(prefix + "/"), api)), "trailing slash on endpoint");
        }
        var service = new PackageService(Path.of("."), Path.of("."));
        var automatic = ChickPkgConfig.fromMap(TomlCodec.parse("[kubo]\nrpc_url='   '"));
        check(automatic.localNodeOnly && KuboClient.isLoopbackUri(URI.create(automatic.kuboEndpoint)),
                "blank RPC URL requires loopback discovery");

        var lan = ChickPkgConfig.fromMap(TomlCodec.parse("""
                [kubo]
                rpc_url = 'http://192.168.1.50:5001'
                [policy]
                gateway_fallback = false
                """));
        check(!lan.localNodeOnly && !lan.gatewayFallback, "explicit RPC independent of gateway fallback");
        try (var client = service.openKubo(lan)) {
            check(client.endpoint().equals(URI.create("http://192.168.1.50:5001")), "LAN RPC without token");
        }
        lan.kuboBearerToken = "tok";
        expectThrows(IllegalArgumentException.class, "reject Bearer over plain HTTP remote",
                () -> service.openKubo(lan));

        var secure = ChickPkgConfig.fromMap(TomlCodec.parse("""
                [kubo]
                rpc_url = 'https://kubo.example.test:5001'
                """));
        secure.kuboBearerToken = "tok";
        try (var client = service.openKubo(secure)) {
            check(client.endpoint().equals(URI.create("https://kubo.example.test:5001")), "HTTPS RPC with token");
        }

        for (String url : List.of("http://user:pass@192.168.1.50:5001", "http:///missing", "ftp://example.test")) {
            var config = TomlCodec.parse("[kubo]\nrpc_url='" + url + "'");
            expectThrows(IOException.class, "invalid TOML endpoint", () -> ChickPkgConfig.fromMap(config));
            URI endpoint = URI.create(url);
            expectThrows(IllegalArgumentException.class, "invalid client endpoint",
                    () -> new KuboClient(endpoint, "", false, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        }
    }

    private static void testKuboClient() throws Exception {
        String cidV1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidV2 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
        String sampleData = "#TITLE Hello\n#BPM 120\n";
        String sampleSha = sha256(sampleData);

        AtomicBoolean sawAuthHeader = new AtomicBoolean(false);
        AtomicBoolean sawLsFlags = new AtomicBoolean(false);
        AtomicInteger pinAddCount = new AtomicInteger(0);
        AtomicInteger pinUpdateCount = new AtomicInteger(0);
        AtomicBoolean isV1Pinned = new AtomicBoolean(false);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "chickpkg-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/api/v0/", ex -> {
            if (!"POST".equals(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            if ("Bearer secret-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                sawAuthHeader.set(true);
            }
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
            switch (path) {
                case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\",\"Commit\":\"abc123\"}");
                case "/api/v0/id" -> sendText(ex, 200, "{\"ID\":\"12D3KooWTest\"}");
                case "/api/v0/name/resolve" -> sendText(ex, 200, "{\"Path\":\"/ipfs/" + cidV1 + "\"}");
                case "/api/v0/ls" -> {
                    boolean noSize = "false".equals(first(q, "size"));
                    boolean noResolve = "false".equals(first(q, "resolve-type"));
                    if (noSize && noResolve) sawLsFlags.set(true);
                    sendText(ex, 200, "{\"Objects\":[{\"Links\":[{\"Name\":\"song.bms\",\"Hash\":\"" + cidV2 + "\",\"Type\":2}]}]}");
                }
                case "/api/v0/cat" -> {
                    String arg = first(q, "arg");
                    if (arg != null && arg.contains("stall")) {
                        ex.sendResponseHeaders(200, 0);
                        OutputStream os = ex.getResponseBody();
                        os.write("partial".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                        ex.close();
                        return;
                    }
                    if (arg != null && arg.contains("streamerr")) {
                        ex.getResponseHeaders().add("X-Stream-Error", "block not found");
                        sendText(ex, 200, "corrupt");
                        return;
                    }
                    sendText(ex, 200, sampleData);
                }
                case "/api/v0/pin/ls" -> {
                    String arg = first(q, "arg");
                    if (isV1Pinned.get() && cidV1.equals(arg)) {
                        sendText(ex, 200, "{\"Keys\":{\"" + cidV1 + "\":{\"Type\":\"recursive\"}}}");
                    } else {
                        sendText(ex, 500, "{\"Message\":\"path '" + arg + "' is not pinned\"}");
                    }
                }
                case "/api/v0/pin/add" -> {
                    pinAddCount.incrementAndGet();
                    sendText(ex, 200, "{\"Pins\":[\"" + first(q, "arg") + "\"]}");
                }
                case "/api/v0/pin/update" -> {
                    pinUpdateCount.incrementAndGet();
                    sendText(ex, 200, "{\"Pins\":[\"" + cidV1 + "\",\"" + cidV2 + "\"]}");
                }
                case "/api/v0/pin/rm" -> sendText(ex, 200, "{\"Pins\":[\"" + first(q, "arg") + "\"]}");
                default -> sendText(ex, 404, "Not Found");
            }
        });
        server.start();
        Path tmpDir = Files.createTempDirectory("chickpkg-kubo-test-");
        try (KuboClient client = new KuboClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "secret-token",
                Duration.ofSeconds(5),
                Duration.ofMillis(350))) {
            KuboClient.VersionInfo ver = client.version();
            check("0.43.1".equals(ver.version()), "version parse");
            check(sawAuthHeader.get(), "Bearer header sent");
            check(cidV1.equals(client.resolveName("_dnslink.pack.example.org")), "name/resolve");
            List<KuboClient.LsLink> links = client.listDir(cidV1);
            check(sawLsFlags.get() && links.size() == 1 && links.get(0).isFile(), "ls flags and parse");

            Path out = tmpDir.resolve("song.bms");
            KuboClient.CatResult res = client.catToFile(cidV1 + "/song.bms", out, 1024, (long) sampleData.length(), sampleSha, null, null);
            check(res.bytes() == sampleData.length() && sampleSha.equals(res.sha256()), "catToFile verified");

            // Watchdog timeout on stalled /api/v0/cat
            expectThrows(IOException.class, "stalled stream watchdog",
                    () -> client.catToFile(cidV1 + "/stall", tmpDir.resolve("stall.bin"), 1024, null, null, null, null));

            // X-Stream-Error rejection
            expectThrows(IOException.class, "X-Stream-Error",
                    () -> client.catToFile(cidV1 + "/streamerr", tmpDir.resolve("err.bin"), 1024, null, null, null, null));

            // pinUpdateSafe fallback when unpinned -> calls pin/add
            isV1Pinned.set(false);
            client.pinUpdateSafe(cidV1, cidV2);
            check(pinAddCount.get() == 1 && pinUpdateCount.get() == 0, "unpinned fallback calls pin/add");

            // pinUpdateSafe when pinned -> calls pin/update
            isV1Pinned.set(true);
            client.pinUpdateSafe(cidV1, cidV2);
            check(pinUpdateCount.get() == 1, "pinned uses pin/update");

            // Multiaddr loopback & remote policy check
            check(URI.create("http://127.0.0.1:5001").equals(KuboClient.apiFromMultiaddr("/ip4/127.0.0.1/tcp/5001")), "loopback multiaddr");
            check(KuboClient.apiFromMultiaddr("/ip4/192.168.1.50/tcp/5001") == null, "reject non-loopback");
            expectThrows(IllegalArgumentException.class, "enforceLoopback rejects remote",
                    () -> new KuboClient(URI.create("http://192.168.1.50:5001"), "", true, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(tmpDir);
        }
    }

    private static void testManifest() throws Exception {
        String h1 = sha256("chart-a");
        String m1 = md5("chart-a");
        String org = md5("base-chart");
        String json = """
                {
                  "schemaVersion": 1,
                  "id": "pack-1",
                  "version": "2026-1-1-r1",
                  "package_kind":"pack",
                  "toml":{"path":"chick-pkg.toml","fileSize":7,"sha256":"%2$s","category":"other","preserve":false},
                  "charts": [
                    {"path": "a/diff.bms", "md5": "%s", "sha256": "%s", "org_md5": ["%s"]},
                    {"path": "a/diff2.bms", "md5": "%s", "sha256": "%s", "org_md5": ["%s"]}
                  ],
                  "files": [
                    {"path": "a/diff.bms", "fileSize": 7, "sha256": "%s", "category": "chart", "preserve": false},
                    {"path": "a/diff2.bms", "fileSize": 7, "sha256": "%s", "category": "chart", "preserve": true}
                  ]
                }
                """.formatted(m1, h1, org, m1, h1, org, h1, h1);
        ChickPkgIndex idx = ChickPkgIndex.parse(json);
        check(idx.charts().size() == 2 && idx.files().size() == 3, "index charts & files parsed");
        check(idx.toManifestFiles().get("a/diff2.bms").preserve(), "preserve flag");
        // Kubo delegation: >4 GiB fileSize is accepted without artificial Limits caps
        String hugeJson = json.replace("\"fileSize\": 7", "\"fileSize\": 5368709120");
        ChickPkgIndex hugeIdx = ChickPkgIndex.parse(hugeJson);
        check(hugeIdx.files().get(0).fileSize() == 5368709120L, "unbounded payload fileSize accepted");
    }

    private static void testThreeWayDiff() throws Exception {
        Path pkgDir = Files.createTempDirectory("chickpkg-diff-");
        try {
            String v1Chart = "#TITLE v1\n";
            String v2Chart = "#TITLE v2\n";
            String userEdit = "#TITLE user-edited\n";
            String v1Pres = "pres-v1";
            String v2Pres = "pres-v2";
            String userPres = "pres-user";
            String v1Bga = "bga-bytes";
            String removedData = "old-file";

            // Write local disk state
            Files.createDirectories(pkgDir.resolve("s"));
            Files.writeString(pkgDir.resolve("s/normal.bms"), v1Chart);
            Files.writeString(pkgDir.resolve("s/unchanged_edited.bms"), userEdit);
            Files.writeString(pkgDir.resolve("s/conflict.bms"), userEdit);
            Files.writeString(pkgDir.resolve("s/preserve.txt"), userPres);
            // Note: s/bga.mp4 intentionally deleted by user!
            Files.writeString(pkgDir.resolve("s/CaseRename.bms"), v1Chart);
            Files.writeString(pkgDir.resolve("s/removed.bms"), removedData);
            Files.writeString(pkgDir.resolve("s/custom_user.bms"), "my-custom-diff");

            Map<String, ChickPkgConfig.State.ManagedFile> prev = new LinkedHashMap<>();
            prev.put("s/normal.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/unchanged_edited.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/conflict.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/preserve.txt", new ChickPkgConfig.State.ManagedFile(sha256(v1Pres), v1Pres.length(), ChickPkgManifest.Category.OTHER, true));
            prev.put("s/bga.mp4", new ChickPkgConfig.State.ManagedFile(sha256(v1Bga), v1Bga.length(), ChickPkgManifest.Category.BGA, false));
            prev.put("s/CaseRename.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/removed.bms", new ChickPkgConfig.State.ManagedFile(sha256(removedData), removedData.length(), ChickPkgManifest.Category.CHART, false));

            Map<String, ChickPkgManifest.FileEntry> next = new LinkedHashMap<>();
            next.put("s/normal.bms", new ChickPkgManifest.FileEntry("s/normal.bms", v2Chart.length(), sha256(v2Chart), ChickPkgManifest.Category.CHART, false));
            next.put("s/unchanged_edited.bms", new ChickPkgManifest.FileEntry("s/unchanged_edited.bms", v1Chart.length(), sha256(v1Chart), ChickPkgManifest.Category.CHART, false));
            next.put("s/conflict.bms", new ChickPkgManifest.FileEntry("s/conflict.bms", v2Chart.length(), sha256(v2Chart), ChickPkgManifest.Category.CHART, false));
            next.put("s/preserve.txt", new ChickPkgManifest.FileEntry("s/preserve.txt", v2Pres.length(), sha256(v2Pres), ChickPkgManifest.Category.OTHER, true));
            next.put("s/bga.mp4", new ChickPkgManifest.FileEntry("s/bga.mp4", v1Bga.length(), sha256(v1Bga), ChickPkgManifest.Category.BGA, false));
            next.put("s/caserename.bms", new ChickPkgManifest.FileEntry("s/caserename.bms", v1Chart.length(), sha256(v1Chart), ChickPkgManifest.Category.CHART, false));

            ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(prev, next, pkgDir, true, true);
            Map<String, ThreeWayDiff.ActionKind> byPath = new HashMap<>();
            for (var a : plan.actions()) byPath.put(a.path(), a.kind());

            check(byPath.get("s/normal.bms") == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE, "normal H1->H2");
            check(byPath.get("s/unchanged_edited.bms") == ThreeWayDiff.ActionKind.KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT, "H1==H2 keeps user edit");
            check(byPath.get("s/conflict.bms") == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE, "conflict -> .orig");
            check(byPath.get("s/preserve.txt") == ThreeWayDiff.ActionKind.SKIP_PRESERVED_CONFLICT, "preserve=true skipped");
            check(byPath.get("s/bga.mp4") == ThreeWayDiff.ActionKind.SKIP_DELETED_BGA, "deleted BGA not resurrected");
            boolean caseSensitiveFs = !Files.exists(pkgDir.resolve("s/caserename.bms"), LinkOption.NOFOLLOW_LINKS);
            if (caseSensitiveFs) {
                check(byPath.get("s/caserename.bms") == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE,
                        "POSIX case-only rename downloads new casing");
                check(byPath.get("s/CaseRename.bms") == ThreeWayDiff.ActionKind.DELETE_MANAGED,
                        "POSIX case-only rename deletes pristine old casing");
            } else {
                check(!byPath.containsKey("s/caserename.bms"), "case-insensitive rename keeps current file");
                check(!byPath.containsKey("s/CaseRename.bms"), "case-only rename does not delete physical file");
            }
            check(byPath.get("s/removed.bms") == ThreeWayDiff.ActionKind.DELETE_MANAGED, "removed managed deleted");
            check(!byPath.containsKey("s/custom_user.bms"), "untracked user file untouched");
            check(plan.warnings().stream().anyMatch(w -> w.contains("Song DB Update")), "DB refresh warning");
        } finally {
            WalUpdater.deleteTree(pkgDir);
        }
    }

    private static void testStateAndKubo() throws Exception {
        record Reply(String request, int status, String body) {}
        Queue<Reply> replies = new ConcurrentLinkedQueue<>();
        String path = "/chick-pkg/pub/item";
        String stat = "files/stat?arg=" + path;
        String rm = "files/rm?arg=" + path + "&recursive=true";
        String source = "/ipfs/" + ROOT_CID;
        replies.add(new Reply(stat, 200, JsonCodec.stringify(Map.of("Hash", ROOT_CID))));
        replies.add(new Reply(stat, 404, "missing"));
        replies.add(new Reply(stat, 500, "does not exist"));
        replies.add(new Reply(stat, 200, "{\"Hash\":\"invalid\"}"));
        replies.add(new Reply(stat, 200, JsonCodec.stringify(Map.of("Hash", ROOT_CID))));
        replies.add(new Reply(rm, 200, "{}"));
        replies.add(new Reply(stat, 404, "missing"));
        replies.add(new Reply(stat, 500, "not found"));
        replies.add(new Reply(stat, 200, JsonCodec.stringify(Map.of("Hash", ROOT_CID))));
        replies.add(new Reply(rm, 500, "permission denied"));
        replies.add(new Reply(stat, 500, "does not exist"));
        replies.add(new Reply("files/mkdir?arg=/chick-pkg/pub&parents=true", 200, "{}"));
        replies.add(new Reply("files/cp?arg=" + source + "&arg=" + path, 200, "{}"));
        replies.add(new Reply("pin/ls?arg=" + source + "&type=recursive", 200,
                JsonCodec.stringify(Map.of("Keys", Map.of(ROOT_CID, Map.of())))));
        replies.add(new Reply("pin/ls?arg=" + ROOT_CID + "&type=recursive", 500, "not pinned"));
        replies.add(new Reply("pin/ls?arg=" + ROOT_CID + "&type=recursive", 500, "not pinned"));
        replies.add(new Reply("pin/ls?arg=" + ROOT_CID + "&type=direct", 200, "{\"Keys\":{}}"));
        replies.add(new Reply("pin/add?arg=" + ROOT_CID + "&recursive=true", 500, "already pinned"));
        replies.add(new Reply("pin/add?arg=" + ROOT_CID + "&recursive=false", 500, "already pinned"));
        replies.add(new Reply("pin/rm?arg=" + source + "&recursive=false", 500, "not pinned"));
        replies.add(new Reply("id", 200, "{\"ID\":\"peer\"}"));
        for (int status : List.of(404, 405, 501, 500)) replies.add(new Reply("id", status, "unavailable"));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/", ex -> {
            Reply reply = replies.poll();
            String actual = URLDecoder.decode(ex.getRequestURI().toString(), StandardCharsets.UTF_8);
            if (reply == null || !ex.getRequestMethod().equals("POST") || !actual.equals("/api/v0/" + reply.request())) {
                sendText(ex, 400, "Unexpected " + actual + ", expected " + reply);
            } else {
                sendText(ex, reply.status(), reply.body());
            }
        });
        server.start();
        try (var client = new KuboClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "")) {
            for (String bad : Arrays.asList(null, "", " ", "/", "relative", "/a\\b", "/a\0", "/a\n", "/./a", "/a/..", "//a")) {
                expectThrows(IOException.class, "unsafe path", () -> client.filesRm(bad));
            }
            check(client.filesStat(path).orElseThrow().equals(ROOT_CID), "stat hash");
            check(client.filesStat(path).isEmpty() && client.filesStat(path).isEmpty(), "missing stat");
            expectIOException("Invalid CID", () -> client.filesStat(path));
            for (int i = 0; i < 3; i++) client.filesRm(path);
            expectIOException("permission denied", () -> client.filesRm(path));
            check(path.equals(client.mfsLinkPath(path, ROOT_CID)), "MFS link target");
            check(client.isPinned(source, false), "targeted path lookup");
            check(!client.isPinned(ROOT_CID, true) && !client.isPinned(ROOT_CID, false), "absent pins");
            client.pinAdd(ROOT_CID);
            client.pinAddFile(ROOT_CID);
            client.pinRemove(source, false);
            check(client.tryPeerId().orElseThrow().equals("peer"), "peer ID");
            for (int i = 0; i < 3; i++) check(client.tryPeerId().isEmpty(), "unsupported ID");
            expectIOException("500", client::tryPeerId);
            check(replies.isEmpty(), "all requests received");

            Path dir = Files.createTempDirectory("state-test");
            try {
                testStateMigration(dir, client);
            } finally {
                WalUpdater.deleteTree(dir);
            }
        } finally {
            server.stop(0);
        }
    }

    private static void testStateMigration(Path dir, KuboClient client) throws Exception {
        Path file = dir.resolve("state.json");
        Path backup = dir.resolve("state.json.v1.bak");
        String legacy = """
                {"schemaVersion":1,"packages":{"sub":{"pinnedCid":"old"},
                "cid-item":{"directPins":["direct"]},"empty":{}}}
                """;
        Files.writeString(file, legacy);
        var state = ChickPkgConfig.State.load(dir);
        check(state.loadedSchemaVersion == 1 && Files.notExists(backup) && Files.readString(file).equals(legacy),
                "read-only migration");
        check(state.packages.get("sub").origin.equals("SUBSCRIPTION")
                && state.packages.get("cid-item").origin.equals("ON_DEMAND"), "legacy origins");
        var subOwner = new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.SUBSCRIPTION, "sub");
        var pubOwner = new ChickPkgConfig.State.OwnerKey(ChickPkgConfig.State.OwnerKind.PUBLISHED, "pub");
        check(state.isCidPinnedByOther("", subOwner, "direct"), "flat fallback");
        state.packages.get("cid-item").directPins.clear();
        check(state.kuboPeers.isEmpty() && state.legacyUnattributed.size() == 2
                && state.legacyUnattributed.get("sub").pinnedCid.equals("old")
                && state.legacyUnattributed.get("cid-item").directPins.equals(List.of("direct")), "independent legacy pins");
        state.save(dir);
        check(state.loadedSchemaVersion == 2 && Files.readString(backup).equals(legacy)
                && JsonCodec.asLong(JsonCodec.parseObject(Files.readString(file)), "schemaVersion") == 2L, "first save");

        var installed = new ChickPkgConfig.State.PeerPinRecord();
        check(installed.isEmpty(), "empty peer pin");
        installed.pinnedCid = ROOT_CID;
        installed.mfsPath = "/installed";
        installed.mfsCid = ROOT_CID;
        var published = new ChickPkgConfig.State.PeerPinRecord();
        published.directPins.add("leaf");
        published.mfsPath = "/published";
        state.peerState("A").packages.put("sub", installed);
        state.peerState("B").published.put("pub", published);
        check(state.isCidPinnedByOther("A", pubOwner, ROOT_CID) && state.isMfsPathUsedByOther("A", pubOwner, "/installed")
                && !state.isCidPinnedByOther("B", pubOwner, ROOT_CID) && !state.isMfsPathUsedByOther("B", pubOwner, "/installed"),
                "isolated package pins");
        check(state.isCidPinnedByOther("B", subOwner, "leaf") && state.isMfsPathUsedByOther("B", subOwner, "/published")
                && !state.isCidPinnedByOther("A", subOwner, "leaf") && !state.isMfsPathUsedByOther("A", subOwner, "/published"),
                "isolated publication pins");
        check(!state.isCidPinnedByOther("A", subOwner, ROOT_CID) && !state.isMfsPathUsedByOther("B", pubOwner, "/published")
                && state.isCidPinnedByOther("A", pubOwner, "old"), "exclude self, protect legacy ownership");
        var pub = new ChickPkgConfig.State.PublishedRecord();
        pub.id = "pub";
        pub.cid = ROOT_CID;
        pub.ipnsPublished = true;
        pub.publishedAtEpochMs = 12;
        state.published.put(pub.id, pub);
        state.lastActivePeerId = "B";
        state.lastReconciledEpochMs = 42;
        var updater = new WalUpdater(dir, Files.createDirectory(dir.resolve("content")), client);
        for (int version : List.of(3, 2)) {
            state.packages.get("sub").lastCid = "after";
            state.save(dir);
            Files.writeString(updater.journalFile(), JsonCodec.stringify(Map.of("schemaVersion", version,
                    "stage", "MOVED_NEW", "packageId", "sub", "packageName", "Pack",
                    "prevRecord", Map.of("lastCid", "before", "pinnedCid", "stale"))));
            check(updater.recoverIfNeeded(), "rollback");
            var recovered = ChickPkgConfig.State.load(dir);
            var sub = recovered.packages.get("sub");
            check(sub.lastCid.equals("before") && sub.pinnedCid.equals("old"), "only local fields rolled back");
            check(recovered.kuboPeers.get("A").toMap().equals(state.kuboPeers.get("A").toMap())
                    && recovered.kuboPeers.get("B").toMap().equals(state.kuboPeers.get("B").toMap())
                    && recovered.published.get("pub").toMap().equals(pub.toMap())
                    && recovered.legacyUnattributed.get("cid-item").directPins.equals(List.of("direct"))
                    && recovered.lastActivePeerId.equals("B") && recovered.lastReconciledEpochMs == 42,
                    "rollback preserves peer and publication state");
        }
        check(Files.readString(backup).equals(legacy), "original backup retained");
        Files.writeString(file, "{\"schemaVersion\":99}");
        expectIOException("Unsupported state.json schemaVersion: 99", () -> ChickPkgConfig.State.load(dir));
    }

    private static void testWalUpdater() throws Exception {
        String cidV1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidV2 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
        String contentV1 = "#TITLE v1\n";
        String contentV2 = "#TITLE v2\n";
        String newFileV2 = "#TITLE extra\n";

        HttpServer server = startContentServer(Map.of(
                cidV1 + "/s/a.bms", contentV1,
                cidV2 + "/s/a.bms", contentV2,
                cidV2 + "/s/new.bms", newFileV2
        ));
        Path root = Files.createTempDirectory("chickpkg-wal-");
        Path dataDir = root.resolve("data");
        Path ipfsRoot = root.resolve("ipfs");
        try (KuboClient kubo = new KuboClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "")) {
            ChickPkgConfig.State state = new ChickPkgConfig.State();
            ChickPkgConfig.State.PackageRecord rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = "p1";
            rec.name = "PackOne";
            rec.address = cidV1;

            // Install v1 cleanly
            ChickPkgManifest m1 = new ChickPkgManifest(1, "p1", "PackOne", "1", "", List.of(),
                    Map.of("s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", contentV1.length(), sha256(contentV1), ChickPkgManifest.Category.CHART, false)),
                    List.of());
            WalUpdater normalUpdater = new WalUpdater(dataDir, ipfsRoot, kubo);
            ThreeWayDiff.DiffPlan p1 = ThreeWayDiff.compute(rec.files, m1.files, ipfsRoot.resolve("PackOne"), true, true);
            normalUpdater.apply(state, rec, cidV1, m1, p1, true, true, null, null);
            check(contentV1.equals(Files.readString(ipfsRoot.resolve("PackOne/s/a.bms"))), "v1 installed");
            check(!Files.exists(normalUpdater.journalFile()), "journal cleaned");

            // Simulate crash right BEFORE COMMITTED (after state.save)
            ChickPkgManifest m2 = new ChickPkgManifest(1, "p1", "PackOne", "2", "", List.of(),
                    Map.of(
                            "s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", contentV2.length(), sha256(contentV2), ChickPkgManifest.Category.CHART, false),
                            "s/new.bms", new ChickPkgManifest.FileEntry("s/new.bms", newFileV2.length(), sha256(newFileV2), ChickPkgManifest.Category.CHART, false)
                    ),
                    List.of());
            WalUpdater crashingUpdater = new WalUpdater(dataDir, ipfsRoot, kubo, next -> {
                if (next == WalUpdater.Stage.COMMITTED) throw new IOException("Simulated power loss before COMMITTED");
            });
            ThreeWayDiff.DiffPlan p2 = ThreeWayDiff.compute(rec.files, m2.files, ipfsRoot.resolve("PackOne"), true, true);
            expectThrows(IOException.class, "crash before COMMITTED",
                    () -> crashingUpdater.apply(state, rec, cidV2, m2, p2, true, true, null, null));
            check(ChickPkgConfig.State.load(dataDir).packages.get("p1").lifecycle
                    == ChickPkgConfig.PackageLifecycle.RECOVERY_PENDING, "pending rollback");
            check(Files.exists(crashingUpdater.journalFile()), "journal persisted on crash");
            check(JsonCodec.asLong(JsonCodec.parseObject(Files.readString(crashingUpdater.journalFile())),
                    "schemaVersion") == 3L, "journal version");

            if (File.separatorChar == '\\') {
                try (var lock = java.nio.channels.FileChannel.open(ipfsRoot.resolve("PackOne/s/new.bms"),
                        StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                    expectThrows(IOException.class, "locked rollback", normalUpdater::recoverIfNeeded);
                    check(Files.readString(normalUpdater.journalFile()).contains("RECOVERY_PENDING"), "recovery marker");
                }
            }
            Path backup = ipfsRoot.resolve(".staging-PackOne/rollback/s/a.bms");
            Path saved = Files.move(backup, root.resolve("saved-backup"));
            expectIOException("Missing or invalid rollback backup:", normalUpdater::recoverIfNeeded);
            check(Files.isRegularFile(normalUpdater.journalFile()), "missing backup retains journal");
            Files.move(saved, backup);
            // Recover -> must roll back BOTH files AND state.json lastCid back to v1!
            check(normalUpdater.recoverIfNeeded(), "recovery ran");
            check(contentV1.equals(Files.readString(ipfsRoot.resolve("PackOne/s/a.bms"))), "rolled back to v1");
            check(!Files.exists(ipfsRoot.resolve("PackOne/s/new.bms")), "partial new file removed");
            check(!Files.exists(ipfsRoot.resolve(".staging-PackOne")), "staging cleaned");
            ChickPkgConfig.State recoveredState = ChickPkgConfig.State.load(dataDir);
            check(cidV1.equals(recoveredState.packages.get("p1").lastCid), "state.json rolled back to cidV1");

            if (File.separatorChar == '\\') {
                List<java.nio.channels.FileChannel> locks = new ArrayList<>();
                var locked = new WalUpdater(dataDir, ipfsRoot, kubo, next -> {
                    if (next == WalUpdater.Stage.COMMITTED) {
                        locks.add(java.nio.channels.FileChannel.open(ipfsRoot.resolve(".staging-PackOne/rollback/s/a.bms"),
                                StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE));
                    }
                });
                try {
                    expectThrows(IOException.class, "locked cleanup", () -> locked.apply(recoveredState,
                            recoveredState.packages.get("p1"), cidV2, m2, p2, true, true, null, null));
                    check(ChickPkgConfig.State.load(dataDir).packages.get("p1").lifecycle
                            == ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING, "pending cleanup");
                    check(Files.readString(locked.journalFile()).contains("CLEANUP_PENDING"), "cleanup marker");
                } finally {
                    for (var lock : locks) lock.close();
                }
                check(normalUpdater.recoverIfNeeded() && Files.notExists(locked.journalFile()), "cleanup resumed");
                check(contentV2.equals(Files.readString(ipfsRoot.resolve("PackOne/s/a.bms"))), "commit survived cleanup");
            }
            // Malicious journal targeting traversal path is refused without touching outside files
            Path outsideVictim = root.resolve("victim.txt");
            Files.writeString(outsideVictim, "safe");
            Files.writeString(normalUpdater.journalFile(),
                    "{\"schemaVersion\":2,\"stage\":\"MOVED_NEW\",\"packageId\":\"p1\",\"packageName\":\"..\",\"createdTargets\":[\"../victim.txt\"]}");
            expectThrows(IOException.class, "malicious journal refused", normalUpdater::recoverIfNeeded);
            check("safe".equals(Files.readString(outsideVictim)), "outside file untouched");
            Files.deleteIfExists(normalUpdater.journalFile());
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testAppendCommit() throws Exception {
        String chart = "#TITLE Added\n";
        HttpServer server = startContentServer(Map.of(ROOT_CID + "/first.bms", chart, ROOT_CID + "/second.txt", "new"),
                Map.of(ROOT_CID, List.of(Map.of("Name", "first.bms", "Hash", ROOT_CID, "Type", 2),
                        Map.of("Name", "second.txt", "Hash", ROOT_CID, "Type", 2))));
        Path root = Files.createTempDirectory("append");
        try {
            Path data = root.resolve("data");
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.preserveOrig = false;
            cfg.save(data);
            Path base = Files.createDirectories(cfg.resolveIpfsRoot(root).resolve("base"));
            Files.writeString(base.resolve("parent.bms"), "parent");
            Path first = base.resolve("first.bms");
            Path second = Files.writeString(base.resolve("second.txt"), "old");
            var record = new ChickPkgConfig.State.PackageRecord();
            record.id = record.name = "base";
            record.chartHashIndex.put("md5:" + md5("parent"), "parent.bms");
            var state = new ChickPkgConfig.State();
            state.packages.put(record.id, record);
            state.save(data);
            var sawAppendTransfer = new AtomicBoolean();
            TestBody append = () -> new PackageService(data, root).downloadByRequest(
                    sha256(chart), null, null, ROOT_CID, List.of(md5("parent")), null, bytes -> {
                        try {
                            check(AtomicFiles.holdsWalLock(data) && !AtomicFiles.holdsDataLock(data)
                                    && Files.notExists(data.resolve("tx.journal")), "append stages under WAL alone");
                            sawAppendTransfer.set(true);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
            expectIOException("Refusing to overwrite existing file", append);
            check(sawAppendTransfer.get(), "append transfer observed before collision");
            check(Files.notExists(first) && Files.readString(second).equals("old"), "late collision leaves base intact");

            cfg.preserveOrig = true;
            cfg.save(data);
            append.run();
            check(Files.readString(first).equals(chart) && Files.readString(second).equals("new"), "append committed");
            Files.writeString(first, "edited");
            if (File.separatorChar == '\\') {
                try (var lock = java.nio.channels.FileChannel.open(second, StandardOpenOption.READ,
                        com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                    expectThrows(IOException.class, "second move blocked", append);
                    check(Files.readString(first).equals("edited") && Files.notExists(base.resolve("first.bms.orig")),
                            "rollback restores earlier target and removes temporary backup");
                }
            }
            append.run();
            check(Files.readString(base.resolve("second.txt.orig")).equals("old")
                    && Files.readString(base.resolve("second.txt.orig.1")).equals("new")
                    && Files.readString(base.resolve("first.bms.orig")).equals("edited"), "numbered append backups");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testStdioDaemon() throws Exception {
        String cidPack = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidDiff = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
        String chartText = "#TITLE TestSong\n#BPM 140\n";
        String chartSha = sha256(chartText);
        String chartMd5 = md5(chartText);
        String bmsonDiff = "\uFEFF{\"version\":\"1.0.0\",\"info\":{\"title\":\"Diff\"}}"; // BOM-prefixed bmson
        String bmsonSha = sha256(bmsonDiff);
        String tomlText = "schema = 1\nid = \"demo-pack\"\nname = \"DemoPack\"\nversion = \"2026-1-1-r1\"\n";
        String indexJson = unsignedIndexJson(tomlText, Map.of("song/main.bms", chartText));

        Map<String, String> files = new LinkedHashMap<>();
        files.put(cidPack + "/chick-pkg.toml", tomlText);
        files.put(cidPack + "/chick-pkg-index.json", indexJson);
        files.put(cidPack + "/song/main.bms", chartText);
        files.put(cidDiff, bmsonDiff);
        HttpServer server = startContentServer(files, Map.of(
                cidPack, List.of(
                        Map.of("Name", "chick-pkg.toml", "Hash", cidDiff, "Type", 2),
                        Map.of("Name", "chick-pkg-index.json", "Hash", cidDiff, "Type", 2)),
                cidDiff, List.of()
        ));

        Path root = Files.createTempDirectory("chickpkg-rpc-");
        Path dataDir = root.resolve("data");
        Path gameDir = root.resolve("game");
        Files.createDirectories(gameDir.resolve("ipfs"));

        ChickPkgConfig cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        cfg.save(dataDir);

        try {
            StringBuilder input = new StringBuilder();
            // 1. initialize (bmsRoots omits ipfs -> expects stderr warning; libraryAdded=true)
            input.append("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":1,\"bmsRoots\":[],\"capabilities\":{\"libraryAdded\":true}}}\n");
            // 2. download with hints.ipfs
            input.append("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"download\",\"params\":{\"sha256\":\"").append(chartSha)
                    .append("\",\"md5\":\"").append(chartMd5).append("\",\"hints\":{\"ipfs\":\"").append(cidPack).append("\"}}}\n");
            // 3. download diff with appendIpfs (bmson) matching parentMd5
            input.append("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"download\",\"params\":{\"sha256\":\"").append(bmsonSha)
                    .append("\",\"hints\":{\"appendIpfs\":\"").append(cidDiff).append("\",\"parentMd5\":[\"").append(chartMd5).append("\"]}}}\n");
            // 4. download missing hints -> -32001
            input.append("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"download\",\"params\":{\"md5\":\"00000000000000000000000000000000\"}}\n");
            // 5. unknown method -> -32601
            input.append("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"unknown/op\"}\n");

            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            PipedOutputStream pipeWrite = new PipedOutputStream();
            PipedInputStream pipeRead = new PipedInputStream(pipeWrite);

            StdioDaemon daemon = new StdioDaemon(dataDir, gameDir, pipeRead, outBuf, new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            Thread runner = new Thread(() -> {
                try { daemon.run(); } catch (IOException ignored) {}
            });
            runner.start();

            pipeWrite.write(input.toString().getBytes(StandardCharsets.UTF_8));
            pipeWrite.flush();

            // Wait for 5 responses (id 1..5)
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline) {
                String current = outBuf.toString(StandardCharsets.UTF_8);
                long count = Arrays.stream(current.split("\n")).filter(l -> l.contains("\"id\":")).count();
                if (count >= 5) break;
                Thread.sleep(25);
            }
            // Send shutdown
            pipeWrite.write("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"shutdown\"}\n".getBytes(StandardCharsets.UTF_8));
            pipeWrite.flush();
            pipeWrite.close();
            runner.join(5000);
            check(!runner.isAlive(), "daemon exited cleanly on shutdown");

            String[] lines = outBuf.toString(StandardCharsets.UTF_8).split("\n");
            Map<Long, Map<String, Object>> responses = new HashMap<>();
            for (String l : lines) {
                if (l.isBlank()) continue;
                Map<String, Object> msg = JsonCodec.parseObject(l); // Verifies every stdout line is valid JSON!
                Long id = JsonCodec.asLong(msg, "id");
                if (id != null) responses.put(id, msg);
            }
            check(JsonCodec.asLong(JsonCodec.asObject(responses.get(1L), "result"), "maxConcurrent") == 1L, "initialize maxConcurrent=1");
            check(errBuf.toString(StandardCharsets.UTF_8).contains("bmsRoots"), "stderr warning for missing ipfs root");
            List<Object> dlFiles = JsonCodec.asList(JsonCodec.asObject(responses.get(2L), "result"), "files");
            check(dlFiles != null && !dlFiles.isEmpty() && dlFiles.get(0).toString().endsWith("main.bms"), "download returned main.bms");
            List<Object> diffFiles = JsonCodec.asList(JsonCodec.asObject(responses.get(3L), "result"), "files");
            check(diffFiles != null && diffFiles.get(0).toString().endsWith(".bmson"), "single-file diff preserved .bmson extension");
            check(JsonCodec.asLong(JsonCodec.asObject(responses.get(4L), "error"), "code") == -32001L, "missing hints -> -32001");
            check(JsonCodec.asLong(JsonCodec.asObject(responses.get(5L), "error"), "code") == -32601L, "unknown method -> -32601");
            check(JsonCodec.asObject(responses.get(6L), "result") != null, "shutdown result {}");

            // library/added UTF-8 byte-budget chunking test (Korean/Japanese 3-byte UTF-8 paths)
            List<Path> manyCharts = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                manyCharts.add(gameDir.resolve("ipfs/한국어팩_日本語_" + i + "/악보_" + i + ".bms"));
            }
            List<String> chunks = StdioDaemon.buildLibraryAddedLines(manyCharts, 10_000, 400);
            check(chunks.size() > 1, "chunked by UTF-8 byte budget");
            for (String chunk : chunks) {
                check(chunk.getBytes(StandardCharsets.UTF_8).length + 1 <= 400, "each chunk <= byte limit");
                Map<String, Object> parsed = JsonCodec.parseObject(chunk);
                check("library/added".equals(JsonCodec.asString(parsed, "method")), "valid library/added JSON");
            }
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testPackageServiceSync() throws Exception {
        String cidV1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String chartText = "#TITLE SubPack\n";
        Path root = Files.createTempDirectory("chickpkg-sync-");
        Path dataDir = root.resolve("data");
        Path gameDir = root.resolve("game");
        Path authorDir = Files.createDirectories(root.resolve("author-src"));
        Files.createDirectories(authorDir.resolve("a"));
        Files.writeString(authorDir.resolve("chick-pkg.toml"),
                "schema = 1\nid = \"sub1\"\nname = \"SubPack\"\nversion = \"2026-1-1-r1\"\n");
        Files.writeString(authorDir.resolve("a/c.bms"), chartText);
        var pubKey = ChickPkgKeyStore.generateKey(root.resolve("author-data"), "sub-pub", KeyScope.publisher);
        LocalPackageSigner.signLocalPackage(authorDir, pubKey);
        String tomlText = Files.readString(authorDir.resolve("chick-pkg.toml"));
        String indexJson = Files.readString(authorDir.resolve(ChickPkgIndex.FILE_NAME));

        AtomicBoolean failResolve = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/", ex -> {
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
            switch (path) {
                case "/api/v0/name/resolve" -> {
                    if (failResolve.get()) sendText(ex, 500, "offline");
                    else sendText(ex, 200, "{\"Path\":\"/ipfs/" + cidV1 + "\"}");
                }
                case "/api/v0/ls" -> sendText(ex, 200, "{\"Objects\":[{\"Links\":["
                        + "{\"Name\":\"chick-pkg.toml\",\"Hash\":\"" + cidV1 + "\",\"Type\":2},"
                        + "{\"Name\":\"chick-pkg-index.json\",\"Hash\":\"" + cidV1 + "\",\"Type\":2}"
                        + "]}]}");
                case "/api/v0/cat" -> {
                    String arg = first(q, "arg");
                    if (arg != null && arg.endsWith("chick-pkg-index.json")) sendText(ex, 200, indexJson);
                    else if (arg != null && arg.endsWith("chick-pkg.toml")) sendText(ex, 200, tomlText);
                    else sendText(ex, 200, chartText);
                }
                case "/api/v0/pin/ls" -> sendText(ex, 500, "not pinned");
                case "/api/v0/pin/add", "/api/v0/pin/rm" -> sendText(ex, 200, "{\"Pins\":[]}");
                default -> sendText(ex, 404, "Not Found");
            }
        });
        server.start();

        try {
            ChickPkgConfig cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.seeding = ChickPkgConfig.Seeding.full_pack;
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub1", "SubPack", "_dnslink.sub.example.org", true));
            cfg.save(dataDir);

            PackageService svc = new PackageService(dataDir, gameDir);
            List<PackageService.SyncSummary> s1 = svc.syncSubscriptions("sub1", null, null);
            check(s1.size() == 1 && !s1.get(0).upToDate() && s1.get(0).downloadedFiles() == 2, "initial sync downloaded 2 (toml + chart)");
            check(ChickPkgConfig.drainPendingAddedCharts(dataDir).equals(s1.get(0).addedCharts())
                    && !s1.get(0).addedCharts().isEmpty(), "sync appends under its existing lock");

            // DNSLink failure keeps cached lastCid cleanly
            failResolve.set(true);
            List<PackageService.SyncSummary> s2 = svc.syncSubscriptions("sub1", null, null);
            check(s2.get(0).upToDate() && cidV1.equals(s2.get(0).resolvedCid()), "offline fallback keeps cached CID");
            check(ChickPkgConfig.State.load(dataDir).packages.get("sub1").lifecycle
                    == ChickPkgConfig.PackageLifecycle.INSTALLED, "cached fallback retains installed lifecycle");

            svc.unpinSubscription("sub1");
            ChickPkgConfig.State st = ChickPkgConfig.State.load(dataDir);
            check(st.packages.get("sub1").pinnedCid.isEmpty(), "unpin cleared pinnedCid");
            ChickPkgConfig cfgAfterUnpin = ChickPkgConfig.load(dataDir);
            check(cfgAfterUnpin.subscriptions.get(0).enabled(), "unpin keeps subscription enabled");

            // Verify legacy package (no chick-pkg.json) records real SHA-256 & chartHashIndex
            failResolve.set(false);
            ChickPkgConfig.State legacyState = ChickPkgConfig.State.load(dataDir);
            check(!legacyState.packages.get("sub1").files.get("a/c.bms").sha256().isBlank(), "real SHA-256 stored");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static String unsignedIndexJson(String toml, Map<String, String> payloadFiles) throws IOException {
        Path tmp = Files.createTempDirectory("idx-build-");
        try {
            Files.writeString(tmp.resolve(ChickPkgToml.FILE_NAME), toml);
            for (var e : payloadFiles.entrySet()) {
                if (ChickPkgToml.FILE_NAME.equals(e.getKey())) continue;
                Path target = tmp.resolve(e.getKey());
                Files.createDirectories(target.getParent());
                Files.writeString(target, e.getValue());
            }
            var scan = BgaClassifier.scanLocalPackage(tmp);
            return ChickPkgIndex.fromScan(scan, tmp).toJson();
        } finally {
            WalUpdater.deleteTree(tmp);
        }
    }

    private static HttpServer startContentServer(Map<String, String> catBodies) throws IOException {
        return startContentServer(catBodies, Map.of());
    }

    static HttpServer startContentServer(Map<String, String> catBodies, Map<String, List<Map<String, Object>>> lsMap) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "chickpkg-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/api/v0/", ex -> {
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
            String arg = first(q, "arg");
            switch (path) {
                case "/api/v0/cat" -> {
                    String body = catBodies.get(arg);
                    if (body == null) sendText(ex, 404, "not found: " + arg);
                    else sendText(ex, 200, body);
                }
                case "/api/v0/ls" -> {
                    List<Map<String, Object>> links = lsMap.getOrDefault(arg, List.of());
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", links)))));
                }
                case "/api/v0/pin/ls" -> sendText(ex, 500, "not pinned");
                case "/api/v0/pin/add", "/api/v0/pin/update", "/api/v0/pin/rm" -> sendText(ex, 200, "{\"Pins\":[]}");
                default -> sendText(ex, 404, "unknown");
            }
        });
        server.start();
        return server;
    }

    static void sendText(HttpExchange ex, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    static Map<String, List<String>> parseQuery(String raw) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8) : pair;
            String v = eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            map.computeIfAbsent(k, ignored -> new ArrayList<>()).add(v);
        }
        return map;
    }

    static String first(Map<String, List<String>> q, String key) {
        List<String> list = q.get(key);
        return list == null || list.isEmpty() ? null : list.get(0);
    }

    private static void testStandaloneGuiContract() throws Exception {
        var manifest = JsonCodec.parseObject(Files.readString(Path.of("tool.json"), StandardCharsets.UTF_8));
        check(!manifest.containsKey("panel"), "tool.json must not declare a host-coupled panel");
        var gui = JsonCodec.asObject(manifest, "gui");
        check(gui != null, "tool.json declares standalone gui commands");
        List<String> expectedGui = List.of("${java}", "-cp", "lib/*", "chickpkg.Main", "--gui");
        for (String os : List.of("windows", "macos", "linux")) {
            check(expectedGui.equals(JsonCodec.asList(gui, os)), "gui command for " + os + ": " + gui.get(os));
        }

        Class<?> type = Class.forName("chickpkg.ui.ChickPkgGui", false, ChickPkgTestSuite.class.getClassLoader());
        var ui = (chickpkg.ui.ChickPkgGui) type.getConstructor().newInstance();
        ui.dispose();

        Locale en = Locale.ENGLISH, ja = Locale.JAPANESE, ko = Locale.KOREAN;
        check(PanelText.seedingHint(en, ChickPkgConfig.Seeding.none, true).contains("0 extra"), "none hint");
        check(PanelText.seedingHint(en, ChickPkgConfig.Seeding.installed_only, false).contains("BGA excluded"),
                "installed_only hint reflects BGA");
        check(!PanelText.seedingHint(en, ChickPkgConfig.Seeding.installed_only, true).contains("BGA"), "BGA included hint");
        check(PanelText.seedingHint(ko, ChickPkgConfig.Seeding.full_pack, true).contains("/chick-pkg/sub/<id>"), "full_pack hint");
        check(PanelText.t(Locale.GERMAN, "btn.check").equals("Check Kubo"), "English fallback");
        check(PanelText.t(ja, "badge.unchecked").equals("未確認"), "Japanese labels");
        check(PanelText.t(ko, "badge.unchecked").equals("미확인"), "Korean labels");

        check(PanelText.subscriptionSummary(en, "200208 behappy1", "INSTALLED", false, List.of(), "full_pack")
                .equals("200208 behappy1 [UNCHECKED · full_pack]"), "unchecked summary");
        check(PanelText.subscriptionSummary(en, "a", "INSTALLED", true, List.of(), "full_pack")
                .equals("a [SYNCED · full_pack]"), "synced summary");
        check(PanelText.subscriptionSummary(en, "a", "INSTALLED", true,
                        List.of("DRIFT_MFS", "DRIFT_PIN", "PEER_CHANGED"), "full_pack")
                .equals("a [DRIFT_MFS, DRIFT_PIN, PEER_CHANGED · full_pack]"), "all drift flags listed");
        check(PanelText.summaryLine(en, 3, 1, 0).equals("3 subscriptions · 1 seeding"), "summary line");
        check(PanelText.summaryLine(en, 3, 1, 2).endsWith(" · 2 published"), "published count");
        check(PanelText.badge(en, null, "", "", false).equals("UNCHECKED"), "initial badge");
        check(PanelText.badge(en, "KUBO_OFFLINE", "", "", false).equals("KUBO_OFFLINE"), "offline badge");
        check(PanelText.badge(en, "ONLINE", "0.43.0", "12D3KooWabcdefgh", true).equals("PEER_CHANGED · Peer 12D3…efgh"),
                "peer badge");
        check(PanelText.badge(en, "ONLINE", "0.43.0", "12D3KooWabcdefgh", false).equals("Kubo v0.43.0 · Peer 12D3…efgh"),
                "online badge");

        check(!PanelText.isRemoteRpc(""), "blank RPC is local discovery");
        check(!PanelText.isRemoteRpc("http://127.0.0.1:5001"), "loopback RPC");
        check(!PanelText.isRemoteRpc("http://[::1]:5001"), "IPv6 loopback RPC");
        check(PanelText.isRemoteRpc("https://kubo.example.org"), "remote RPC");
        check(PanelText.keyImportNeedsConfirm("https://kubo.example.org", "", ""), "remote key import confirms");
        check(PanelText.keyImportNeedsConfirm("http://127.0.0.1:5001", "peerA", "peerB"), "changed peer confirms");
        check(PanelText.keyImportNeedsConfirm("http://127.0.0.1:5001", "peerA", ""), "unknown peer confirms");
        check(!PanelText.keyImportNeedsConfirm("http://127.0.0.1:5001", "peerA", "peerA"), "same local peer");
        check(!PanelText.keyImportNeedsConfirm("", "", "peerA"), "first local peer");

        // Verify scoped unpin does not cross-unpin colliding subscription/published IDs
        Path scopeTmp = Files.createTempDirectory("chick-pkg-unpin-scope-");
        try {
            Path dataDir = scopeTmp.resolve("data");
            Path gameRoot = scopeTmp.resolve("game");
            Files.createDirectories(dataDir);
            Files.createDirectories(gameRoot);
            String subCid = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
            String pubCid = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
            var removedPins = Collections.synchronizedList(new ArrayList<String>());
            var removedMfs = Collections.synchronizedList(new ArrayList<String>());
            var mfsMap = new ConcurrentHashMap<String, String>(Map.of(
                    "/chick-pkg/sub/shared-pack", subCid,
                    "/chick-pkg/pub/shared-pack", pubCid
            ));
            HttpServer mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            mock.createContext("/api/v0/", ex -> {
                String path = ex.getRequestURI().getPath();
                Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
                String arg = first(q, "arg");
                switch (path) {
                    case "/api/v0/id" -> sendText(ex, 200, "{\"ID\":\"12D3KooWScopePeer\"}");
                    case "/api/v0/pin/ls" -> sendText(ex, 200, arg == null ? "{\"Keys\":{}}"
                            : JsonCodec.stringify(Map.of("Keys", Map.of(arg, Map.of("Type", "recursive")))));
                    case "/api/v0/pin/rm" -> {
                        if (arg != null) removedPins.add(arg);
                        sendText(ex, 200, "{\"Pins\":[]}");
                    }
                    case "/api/v0/files/stat" -> {
                        String hash = arg == null ? null : mfsMap.get(arg);
                        if (hash == null) sendText(ex, 500, "file does not exist");
                        else sendText(ex, 200, "{\"Hash\":\"" + hash + "\",\"Type\":\"directory\"}");
                    }
                    case "/api/v0/files/rm" -> {
                        if (arg != null) {
                            removedMfs.add(arg);
                            mfsMap.remove(arg);
                        }
                        sendText(ex, 200, "");
                    }
                    default -> sendText(ex, 404, "unknown");
                }
            });
            mock.start();
            try {
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + mock.getAddress().getPort();
                cfg.save(dataDir);
                var st = new ChickPkgConfig.State();
                st.lastActivePeerId = "12D3KooWScopePeer";
                var pkgRec = new ChickPkgConfig.State.PackageRecord();
                pkgRec.id = "shared-pack";
                pkgRec.name = "Shared Pack";
                pkgRec.lastCid = subCid;
                pkgRec.pinnedCid = subCid;
                st.packages.put("shared-pack", pkgRec);
                var pubRec = new ChickPkgConfig.State.PublishedRecord();
                pubRec.id = "shared-pack";
                pubRec.name = "Shared Pack";
                pubRec.cid = pubCid;
                st.published.put("shared-pack", pubRec);
                var peer = st.peerState("12D3KooWScopePeer");
                var subPin = new ChickPkgConfig.State.PeerPinRecord();
                subPin.pinnedCid = subCid;
                subPin.mfsPath = "/chick-pkg/sub/shared-pack";
                subPin.mfsCid = subCid;
                peer.packages.put("shared-pack", subPin);
                var pubPin = new ChickPkgConfig.State.PeerPinRecord();
                pubPin.pinnedCid = pubCid;
                pubPin.mfsPath = "/chick-pkg/pub/shared-pack";
                pubPin.mfsCid = pubCid;
                peer.published.put("shared-pack", pubPin);
                st.save(dataDir);

                var svc = new PackageService(dataDir, gameRoot);
                var r1 = svc.unpinTarget("shared-pack", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
                check(r1.pinsRemoved() && r1.mfsRemoved(), "sub-only unpin succeeded");
                check(removedPins.equals(List.of(subCid)), "only sub pin removed: " + removedPins);
                check(removedMfs.equals(List.of("/chick-pkg/sub/shared-pack")), "only sub mfs removed: " + removedMfs);
                var stAfterSub = ChickPkgConfig.State.load(dataDir);
                check(pubCid.equals(stAfterSub.peerState("12D3KooWScopePeer").published.get("shared-pack").pinnedCid),
                        "published pin untouched after sub-only unpin");

                var r2 = svc.unpinTarget("shared-pack", PackageService.UnpinScope.PUBLISHED_ONLY);
                check(r2.pinsRemoved() && r2.mfsRemoved(), "pub-only unpin succeeded");
                check(removedPins.equals(List.of(subCid, pubCid)), "pub pin removed second: " + removedPins);
                check(removedMfs.equals(List.of("/chick-pkg/sub/shared-pack", "/chick-pkg/pub/shared-pack")),
                        "pub mfs removed second: " + removedMfs);
            } finally {
                mock.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(scopeTmp);
        }

        check(PanelText.subscriptionId("Be Happy!", "x", List.of("be-happy")).equals("be-happy-2"), "unique ID");
        check(PanelText.subscriptionId("", "songs.example.org", List.of()).equals("songs-example-org"), "ID from source");

        String url = PanelText.stylesheetDataUrl();
        check(url.startsWith("data:text/css;base64,"), "stylesheet is a data URL");
        String css = new String(Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1)), StandardCharsets.UTF_8);
        for (String cls : List.of(".cp-card", ".cp-section-title", ".cp-badge", ".cp-hint"))
            check(css.contains(cls), "stylesheet defines " + cls);

        Path jar = Path.of("build", "libs", "chick-pkg.jar");
        check(Files.isRegularFile(jar), "jar built before tests");
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var names = zip.stream().map(java.util.zip.ZipEntry::getName).toList();
            check(names.contains("chickpkg/ui/ChickPkgGui.class"), "jar contains ChickPkgGui");
            check(names.stream().noneMatch(n -> n.startsWith("bms/player/beatoraja/")), "jar excludes host classes");
        }
    }

    private static void testP0P1Regressions() throws Exception {
        // 1. P0-1: Raw RFC 7230 X-Stream-Error chunked trailer on missing files/rm
        AtomicInteger rmCalls = new AtomicInteger();
        AtomicBoolean statPresent = new AtomicBoolean(false);
        AtomicBoolean raceDisappear = new AtomicBoolean(false);
        var mfsStore = new ConcurrentHashMap<String, String>();
        try (var rawServer = new java.net.ServerSocket(0, 16, java.net.InetAddress.getLoopbackAddress())) {
            int port = rawServer.getLocalPort();
            Thread acceptLoop = new Thread(() -> {
                while (!rawServer.isClosed()) {
                    try (var sock = rawServer.accept()) {
                        var in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
                        String reqLine = in.readLine();
                        if (reqLine == null) continue;
                        String line;
                        while ((line = in.readLine()) != null && !line.isEmpty()) {}
                        String uri = reqLine.split(" ")[1];
                        int qIdx = uri.indexOf('?');
                        String path = qIdx >= 0 ? uri.substring(0, qIdx) : uri;
                        var q = parseQuery(qIdx >= 0 ? uri.substring(qIdx + 1) : "");
                        String arg = first(q, "arg");
                        OutputStream out = sock.getOutputStream();
                        if ("/api/v0/files/stat".equals(path)) {
                            String hash = arg == null ? null : mfsStore.get(arg);
                            if (hash == null && statPresent.get()) {
                                hash = ROOT_CID;
                                if (raceDisappear.get()) statPresent.set(false);
                            }
                            if (hash != null) {
                                byte[] b = JsonCodec.stringify(Map.of("Hash", hash)).getBytes(StandardCharsets.UTF_8);
                                out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                                out.write(b);
                            } else {
                                byte[] b = "file does not exist".getBytes(StandardCharsets.UTF_8);
                                out.write(("HTTP/1.1 500 Internal Server Error\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                                out.write(b);
                            }
                        } else if ("/api/v0/files/rm".equals(path)) {
                            rmCalls.incrementAndGet();
                            if (arg != null && mfsStore.remove(arg) != null) {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            } else {
                                // Exact Kubo v0.43.1 chunked X-Stream-Error trailer response
                                out.write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: X-Stream-Error\r\nConnection: close\r\n\r\n"
                                        + "0\r\nX-Stream-Error: can't remove some files\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            }
                        } else if ("/api/v0/files/mkdir".equals(path)) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        } else if ("/api/v0/files/cp".equals(path)) {
                            mfsStore.put(q.get("arg").get(1), arg.substring("/ipfs/".length()));
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        }
                        out.flush();
                    } catch (IOException ignored) {}
                }
            }, "trailer-mock");
            acceptLoop.setDaemon(true);
            acceptLoop.start();
            try (var kubo = new KuboClient(URI.create("http://127.0.0.1:" + port), "")) {
                String target = "/chick-pkg/pub/fresh-pack";
                check(target.equals(kubo.mfsLinkPath(target, ROOT_CID)), "fresh MFS link succeeds");
                check(rmCalls.get() == 0, "fresh MFS link skips files/rm: calls=" + rmCalls.get());
                check(target.equals(kubo.mfsLinkPath(target, ROOT_CID)), "same-CID MFS link is no-op");
                check(rmCalls.get() == 0, "same-CID MFS link skips files/rm");
                kubo.filesRm("/chick-pkg/pub/missing-entry");
                check(rmCalls.get() == 0, "filesRm on missing path checks filesStat first");
                // Race: stat says present, disappears before rm -> trailer error re-verified absent
                statPresent.set(true);
                raceDisappear.set(true);
                kubo.filesRm("/chick-pkg/pub/race-entry");
                check(rmCalls.get() == 1, "raced filesRm confirmed absent after trailer");
                // Still present after trailer error -> MUST fail closed!
                statPresent.set(true);
                raceDisappear.set(false);
                expectIOException("trailer", () -> kubo.filesRm("/chick-pkg/pub/stuck-entry"));
                statPresent.set(false);
            }
        }

        // 2. P0-4 & P1-3a: Strict schemaVersion & corrupt tx.journal fail-closed
        Path dir = Files.createTempDirectory("chickpkg-p0p1-");
        try {
            Path dataDir = Files.createDirectories(dir.resolve("data"));
            Path gameDir = Files.createDirectories(dir.resolve("game"));
            Path stateFile = dataDir.resolve("state.json");
            for (String bad : List.of(
                    "{\"schemaVersion\":\"2\",\"kuboPeers\":{\"p\":{}}}",
                    "{\"schemaVersion\":2.5}",
                    "{\"schemaVersion\":-1}",
                    "{\"schemaVersion\":null}",
                    "{\"schemaVersion\":1,\"kuboPeers\":{}}",
                    "{\"kuboPeers\":{}}")) {
                Files.writeString(stateFile, bad);
                expectThrows(IOException.class, "reject bad schema: " + bad, () -> ChickPkgConfig.State.load(dataDir));
                check(bad.equals(Files.readString(stateFile)), "original state.json bytes preserved");
            }
            Files.delete(stateFile);
            Path journal = dataDir.resolve("tx.journal");
            Files.writeString(journal, "{corrupt");
            expectIOException("Corrupt tx.journal", () -> ChickPkgConfig.State.load(dataDir));
            Files.delete(journal);

            // 3. P0-3, P1-1, P1-2, P1-3b, P0-6, P1-4a, P1-4c, P1-5 against stateful mock Kubo
            String sameCid = ROOT_CID;
            String foreignCid = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
            String onDemandCid = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7llz";
            String chartText = "#TITLE Test\n";
            String onDemandChart = "#TITLE OnDemandUnique\n";
            String sameToml = "schema = 1\nid = \"same-id\"\nname = \"SamePack\"\nversion = \"2026-1-1-r1\"\n";
            String sameIndex = unsignedIndexJson(sameToml, Map.of("a.bms", chartText));
            String odToml = "schema = 1\nid = \"cid-" + onDemandCid.substring(0, 16) + "\"\nname = \"OnDemandPack\"\nversion = \"2026-1-1-r1\"\n";
            String odIndex = unsignedIndexJson(odToml, Map.of("a.bms", onDemandChart));
            var peerRef = new java.util.concurrent.atomic.AtomicReference<>("PeerA");
            var pinMap = new ConcurrentHashMap<String, String>(); // target -> "recursive" | "direct"
            var mfsMap = new ConcurrentHashMap<String, String>();
            var keyImports = new AtomicInteger();
            var rmLog = Collections.synchronizedList(new ArrayList<String>());
            var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/api/v0/", ex -> {
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String arg = first(q, "arg");
                String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
                switch (op) {
                    case "id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", peerRef.get())));
                    case "version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\"}");
                    case "diag/healthy" -> sendText(ex, 200, "ok");
                    case "key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "key/import" -> {
                        ex.getRequestBody().readAllBytes();
                        keyImports.incrementAndGet();
                        sendText(ex, 200, "{\"Name\":\"k\",\"Id\":\"k51dummy\"}");
                    }
                    case "pin/ls" -> {
                        String t = arg == null ? null : pinMap.get(arg);
                        if (t == null) sendText(ex, 500, "not pinned");
                        else sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(arg, Map.of("Type", t)))));
                    }
                    case "pin/add" -> {
                        pinMap.put(arg, "true".equals(first(q, "recursive")) ? "recursive" : "direct");
                        sendText(ex, 200, "{\"Pins\":[\"" + arg + "\"]}");
                    }
                    case "pin/rm" -> {
                        String existing = pinMap.get(arg);
                        String reqType = "true".equals(first(q, "recursive")) ? "recursive" : "direct";
                        if ("recursive".equals(existing) && "direct".equals(reqType)) {
                            sendText(ex, 500, arg + " is pinned recursively");
                        } else {
                            pinMap.remove(arg);
                            rmLog.add(reqType + ":" + arg);
                            sendText(ex, 200, "{\"Pins\":[\"" + arg + "\"]}");
                        }
                    }
                    case "files/stat" -> {
                        String h = arg == null ? null : mfsMap.get(arg);
                        if (h == null) sendText(ex, 500, "file does not exist");
                        else sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", h)));
                    }
                    case "files/mkdir" -> sendText(ex, 200, "");
                    case "files/rm" -> { mfsMap.remove(arg); sendText(ex, 200, ""); }
                    case "files/cp" -> { mfsMap.put(q.get("arg").get(1), arg.substring("/ipfs/".length())); sendText(ex, 200, ""); }
                    case "ls" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links",
                            List.of(
                                    Map.of("Name", ChickPkgToml.FILE_NAME, "Hash", foreignCid, "Type", 2),
                                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", foreignCid, "Type", 2),
                                    Map.of("Name", "a.bms", "Hash", foreignCid, "Type", 2)))))));
                    case "cat" -> {
                        boolean od = arg != null && arg.startsWith(onDemandCid);
                        if (arg != null && arg.endsWith("/" + ChickPkgToml.FILE_NAME)) sendText(ex, 200, od ? odToml : sameToml);
                        else if (arg != null && arg.endsWith("/" + ChickPkgIndex.FILE_NAME)) sendText(ex, 200, od ? odIndex : sameIndex);
                        else sendText(ex, 200, od ? onDemandChart : chartText);
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            try {
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + http.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.full_pack;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("same-id", "SamePack", sameCid, true));
                cfg.save(dataDir);

                // P0-3: Same ID & SAME CID in BOTH packages & published -> PUBLISHED_ONLY must keep subscription pin!
                var st = new ChickPkgConfig.State();
                st.lastActivePeerId = "PeerA";
                var pkgRec = new ChickPkgConfig.State.PackageRecord();
                pkgRec.id = "same-id";
                pkgRec.name = "SamePack";
                pkgRec.lastCid = sameCid;
                pkgRec.pinnedCid = sameCid;
                st.packages.put("same-id", pkgRec);
                var pubRec = new ChickPkgConfig.State.PublishedRecord();
                pubRec.id = "same-id";
                pubRec.name = "SamePack";
                pubRec.cid = sameCid;
                st.published.put("same-id", pubRec);
                var pA = st.peerState("PeerA");
                var subP = new ChickPkgConfig.State.PeerPinRecord();
                subP.pinnedCid = sameCid;
                subP.mfsPath = "/chick-pkg/sub/same-id";
                subP.mfsCid = sameCid;
                pA.packages.put("same-id", subP);
                var pubP = new ChickPkgConfig.State.PeerPinRecord();
                pubP.pinnedCid = sameCid;
                pubP.mfsPath = "/chick-pkg/pub/same-id";
                pubP.mfsCid = sameCid;
                pA.published.put("same-id", pubP);
                st.save(dataDir);
                pinMap.put(sameCid, "recursive");
                mfsMap.put("/chick-pkg/sub/same-id", sameCid);
                mfsMap.put("/chick-pkg/pub/same-id", sameCid);

                var svc = new PackageService(dataDir, gameDir);
                var pubOnly = svc.unpinTarget("same-id", PackageService.UnpinScope.PUBLISHED_ONLY);
                check(pubOnly.pinsRemoved() && pubOnly.mfsRemoved(), "PUBLISHED_ONLY succeeded");
                check("recursive".equals(pinMap.get(sameCid)), "P0-3: subscription pin kept on Kubo!");
                check(sameCid.equals(mfsMap.get("/chick-pkg/sub/same-id")) && !mfsMap.containsKey("/chick-pkg/pub/same-id"),
                        "P0-3: only pub MFS removed");

                // P0-6: Raw CID unpin refused while subscription owns sameCid
                expectThrows(PackageService.PolicyRefusedException.class, "raw CID unpin refused for owned CID",
                        () -> svc.unpinRawCid(sameCid));
                check("recursive".equals(pinMap.get(sameCid)), "P0-6: owned CID still pinned");

                // Now SUBSCRIPTION_ONLY removes the last owner -> physical pin removed
                svc.unpinTarget("same-id", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
                check(!pinMap.containsKey(sameCid), "P0-3: last owner removal unpins CID");

                // P1-1: installed_only record whose root CID is actually pinned RECURSIVE on Kubo
                st = ChickPkgConfig.State.load(dataDir);
                var instP = st.peerState("PeerA").packages.get("same-id");
                instP.pinnedCid = sameCid;
                instP.directPins = new ArrayList<>(List.of(sameCid, sameCid + "/a.bms"));
                st.save(dataDir);
                pinMap.put(sameCid, "recursive");
                pinMap.put(sameCid + "/a.bms", "recursive");
                rmLog.clear();
                svc.unpinTarget("same-id", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
                check(!pinMap.containsKey(sameCid) && rmLog.contains("recursive:" + sameCid),
                        "P1-1: recursive pin cleanly removed without HTTP 500: " + rmLog);

                // P1-2: PeerID change persists across repeated reconciles until explicit peer-ack
                peerRef.set("PeerB");
                check(svc.reconcile(null, false, null).peerChanged(), "P1-2: 1st reconcile sees peerChanged");
                check(svc.reconcile(null, false, null).peerChanged(), "P1-2: 2nd reconcile STILL sees peerChanged");
                // P1-4a: Key import on changed peer refused without approval, 0 key/import calls
                var key = ChickPkgKeyStore.generateKey(dataDir, "k", KeyScope.package_scope);
                expectIOException("explicit peer confirmation", () -> svc.importKeyToKubo(key, null));
                check(keyImports.get() == 0, "P1-4a: 0 key/import on unconfirmed changed peer");
                // Stale approval (probed PeerA, now PeerB) refused with 0 key/import calls
                expectIOException("changed after confirmation", () -> svc.importKeyToKubo(key,
                        new PackageService.KeyExportApproval(cfg.kuboEndpoint, "PeerA", false)));
                check(keyImports.get() == 0, "P1-4a: 0 key/import on TOCTOU peer change");
                check("PeerB".equals(svc.acknowledgePeer("PeerB")), "P1-2: peer-ack succeeds");
                check(!svc.reconcile(null, false, null).peerChanged(), "P1-2: peerChanged cleared after ack");

                // P1-3b: Blocked sync MFS overwrite keeps DRIFT_MFS visible across reconcile & protects foreign entry on unpin
                mfsMap.put("/chick-pkg/sub/same-id", foreignCid);
                var syncRes = svc.syncSubscriptions("same-id", null, null);
                check(syncRes.get(0).warnings().stream().anyMatch(w -> w.contains("DRIFT_MFS")), "P1-3b: sync warns DRIFT_MFS");
                var recAfter = svc.reconcile("same-id", false, null).packages().get(0);
                check(recAfter.drifts().contains(PackageService.DriftKind.DRIFT_MFS), "P1-3b: reconcile still reports DRIFT_MFS");
                var unpinBlocked = svc.unpinTarget("same-id", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
                check(unpinBlocked.mfsDriftBlocked() && foreignCid.equals(mfsMap.get("/chick-pkg/sub/same-id")),
                        "P1-3b: foreign MFS entry preserved on unpin");

                // P1-5: On-demand download sets origin=ON_DEMAND and links /chick-pkg/ondemand/<id>
                svc.downloadByRequest(sha256(onDemandChart), null, onDemandCid, null, List.of(), null, null);
                String odId = "cid-" + onDemandCid.substring(0, 16);
                var odState = ChickPkgConfig.State.load(dataDir);
                check("ON_DEMAND".equals(odState.packages.get(odId).origin), "P1-5: origin is ON_DEMAND");
                check(mfsMap.containsKey("/chick-pkg/ondemand/" + odId) && !mfsMap.containsKey("/chick-pkg/sub/" + odId),
                        "P1-5: on-demand MFS uses /chick-pkg/ondemand/");
            } finally {
                http.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(dir);
        }
    }

    private static void testE1AndDipContract() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-e1-dip-");
        try {
            // 0. E1 Portable dataDir priority (tools/chick-pkg -> tools/chick-pkg/data; else ~/.chick-pkg)
            if (System.getenv("CHICK_PKG_HOME") == null || System.getenv("CHICK_PKG_HOME").isBlank()) {
                Path fakeBundle = root.resolve("game/tools/chick-pkg").toAbsolutePath().normalize();
                check(fakeBundle.resolve("data").equals(ChickPkgConfig.defaultDataDir(fakeBundle)),
                        "E1: tools/chick-pkg defaults to portable tools/chick-pkg/data");
                Path standaloneDir = root.resolve("dev/chick-pkg").toAbsolutePath().normalize();
                check(Path.of(System.getProperty("user.home"), ".chick-pkg").toAbsolutePath().normalize()
                        .equals(ChickPkgConfig.defaultDataDir(standaloneDir)),
                        "E1: non-bundle cwd falls back to ~/.chick-pkg");
            }
            Path dataDir = Files.createDirectories(root.resolve("data"));
            Path gameDir = Files.createDirectories(root.resolve("game"));
            Files.createDirectories(gameDir.resolve("ipfs"));

            // 1. Unknown key/table roundtrip preservation (config.toml & state.json v2)
            String customToml = """
                    [kubo]
                    rpc_url = ""
                    auth_token_env = ""

                    [policy]
                    gateway_fallback = true
                    seeding = "none"
                    include_bga = true
                    preserve_orig = true
                    ipfs_root = "ipfs"

                    [future_section]
                    enabled = true
                    """;
            Files.writeString(dataDir.resolve("config.toml"), customToml);
            var cfgLoaded = ChickPkgConfig.load(dataDir);
            check(cfgLoaded.gatewayFallback, "gateway_fallback preserved in config");
            cfgLoaded.save(dataDir);
            var savedToml = TomlCodec.parse(Files.readString(dataDir.resolve("config.toml")));
            check(savedToml.containsKey("future_section"), "unknown TOML section preserved");

            String customState = "{\"schemaVersion\":2,\"lastActivePeerId\":\"PeerX\",\"futureExt\":\"keep-me\",\"packages\":{}}";
            Files.writeString(dataDir.resolve("state.json"), customState);
            var stLoaded = ChickPkgConfig.State.load(dataDir);
            stLoaded.save(dataDir);
            var savedState = JsonCodec.parseObject(Files.readString(dataDir.resolve("state.json")));
            check("keep-me".equals(JsonCodec.asString(savedState, "futureExt")), "unknown state.json key preserved");
            Files.delete(dataDir.resolve("state.json"));

            // 2. Fake Kubo serving a pack whose chart hash does NOT match requested sha256
            String cidWrong = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
            String cidDiff = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
            String wrongChart = "#TITLE WrongChart\n";
            String diffChart = "#TITLE DiffChart\n";
            String wrongToml = "schema = 1\nid = \"wrong-pack\"\nname = \"WrongPack\"\nversion = \"2026-1-1-r1\"\n";
            String wrongIndex = unsignedIndexJson(wrongToml, Map.of("wrong.bms", wrongChart));
            AtomicInteger kuboCalls = new AtomicInteger();
            AtomicInteger pinCalls = new AtomicInteger();
            AtomicInteger mfsCalls = new AtomicInteger();
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v0/", ex -> {
                kuboCalls.incrementAndGet();
                String path = ex.getRequestURI().getPath();
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String arg = first(q, "arg");
                switch (path) {
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\"}");
                    case "/api/v0/diag/healthy" -> sendText(ex, 200, "ok");
                    case "/api/v0/id" -> sendText(ex, 200, "{\"ID\":\"TransientPeer\"}");
                    case "/api/v0/key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "/api/v0/ls" -> {
                        if (cidWrong.equals(arg)) {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links",
                                    List.of(
                                            Map.of("Name", ChickPkgToml.FILE_NAME, "Hash", cidWrong, "Type", 2),
                                            Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", cidWrong, "Type", 2),
                                            Map.of("Name", "wrong.bms", "Hash", cidWrong, "Type", 2)))))));
                        } else {
                            sendText(ex, 200, "{\"Objects\":[{\"Links\":[]}]}");
                        }
                    }
                    case "/api/v0/cat" -> {
                        if ((cidWrong + "/" + ChickPkgToml.FILE_NAME).equals(arg)) sendText(ex, 200, wrongToml);
                        else if ((cidWrong + "/" + ChickPkgIndex.FILE_NAME).equals(arg)) sendText(ex, 200, wrongIndex);
                        else sendText(ex, 200, cidDiff.equals(arg) ? diffChart : wrongChart);
                    }
                    case "/api/v0/pin/add" -> { pinCalls.incrementAndGet(); sendText(ex, 200, "{}"); }
                    case "/api/v0/files/cp" -> { mfsCalls.incrementAndGet(); sendText(ex, 200, "{}"); }
                    default -> sendText(ex, 404, "");
                }
            });
            server.start();
            try {
                // E1-1: Transient Check Kubo probes overrideCfg without touching config.toml or state.json
                String cfgBefore = Files.readString(dataDir.resolve("config.toml"));
                var overrideCfg = new ChickPkgConfig();
                overrideCfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
                var probeSvc = new PackageService(dataDir, gameDir);
                var rep = probeSvc.reconcile(overrideCfg, null, false, null);
                check(rep.nodeState() == PackageService.NodeReconcileState.ONLINE
                        && "TransientPeer".equals(rep.peerId()), "E1-1: transient reconcile hits override endpoint");
                check(Files.readString(dataDir.resolve("config.toml")).equals(cfgBefore),
                        "E1-1: config.toml untouched by transient check");
                check(Files.notExists(dataDir.resolve("state.json")),
                        "E1-1: state.json not created/mutated by transient check");

                // Configure real endpoint with full_pack seeding for DIP tests
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.full_pack;
                cfg.save(dataDir);

                // DIP-2a: Fast-fail with 0 Kubo RPCs when no hints and no local match
                kuboCalls.set(0);
                expectThrows(PackageService.NotFoundException.class, "fast-fail no hints",
                        () -> new PackageService(dataDir, gameDir).downloadByRequest(
                                "0".repeat(64), null, null, null, List.of(), null, null));
                check(kuboCalls.get() == 0, "DIP-2a: 0 Kubo RPC calls on fast-fail");

                // DIP-2b: Verify-Before-Commit zero-trace when hints.ipfs CID does NOT contain requested chart hash
                pinCalls.set(0);
                mfsCalls.set(0);
                expectThrows(PackageService.NotFoundException.class, "hash mismatch rejected in staging",
                        () -> new PackageService(dataDir, gameDir).downloadByRequest(
                                "f".repeat(64), null, cidWrong, null, List.of(), null, null));
                String wrongPkgId = "cid-" + cidWrong.substring(0, 16);
                check(Files.notExists(gameDir.resolve("ipfs/" + wrongPkgId)), "DIP-2b: zero orphan folder");
                check(Files.notExists(gameDir.resolve("ipfs/.staging-" + wrongPkgId)), "DIP-2b: staging cleaned");
                check(Files.notExists(dataDir.resolve("tx.journal")), "DIP-2b: journal cleaned");
                check(ChickPkgConfig.State.load(dataDir).packages.isEmpty(), "DIP-2b: zero state.json record");
                check(pinCalls.get() == 0 && mfsCalls.get() == 0, "DIP-2b: zero pin/MFS mutations");

                // DIP-2c: appendIpfs commits & indexes chartHashIndex so 2nd request hits local cache with 0 Kubo calls
                var svc = new PackageService(dataDir, gameDir);
                svc.downloadByRequest(sha256(wrongChart), null, cidWrong, null, List.of(), null, null);
                svc.downloadByRequest(sha256(diffChart), null, null, cidDiff, List.of(md5(wrongChart)), null, null);
                kuboCalls.set(0);
                var cached = svc.downloadByRequest(sha256(diffChart), null, null, cidDiff, List.of(md5(wrongChart)), null, null);
                check(kuboCalls.get() == 0 && !cached.matchedCharts().isEmpty(),
                        "DIP-2c: repeated appendIpfs hits local chartHashIndex with 0 Kubo calls");

                // E1-3 + DIP-1: StdioDaemon parent bmsRoots coverage + error code / fallbackUrl chain signals
                String fallback = "https://example.org/chart.zip";
                StringBuilder rpcIn = new StringBuilder();
                rpcIn.append(JsonCodec.stringify(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize",
                        "params", Map.of("protocolVersion", 1, "bmsRoots", List.of(gameDir.toString()))))).append("\n");
                rpcIn.append(JsonCodec.stringify(Map.of("jsonrpc", "2.0", "id", 2, "method", "download",
                        "params", Map.of("sha256", "1".repeat(64), "hints", Map.of("url", fallback))))).append("\n");
                rpcIn.append(JsonCodec.stringify(Map.of("jsonrpc", "2.0", "id", 3, "method", "download",
                        "params", Map.of("sha256", "2".repeat(64),
                                "hints", Map.of("appendIpfs", cidDiff, "parentMd5", List.of("0".repeat(32)), "url", fallback))))).append("\n");
                rpcIn.append("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"shutdown\"}\n");
                ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
                ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
                new StdioDaemon(dataDir, gameDir, new ByteArrayInputStream(rpcIn.toString().getBytes(StandardCharsets.UTF_8)),
                        outBuf, new PrintStream(errBuf, true, StandardCharsets.UTF_8)).run();
                Map<Long, Map<String, Object>> resById = new HashMap<>();
                for (String line : outBuf.toString(StandardCharsets.UTF_8).split("\n")) {
                    if (line.isBlank()) continue;
                    var msg = JsonCodec.parseObject(line);
                    Long mid = JsonCodec.asLong(msg, "id");
                    if (mid != null) resById.put(mid, msg);
                }
                check(Boolean.TRUE.equals(JsonCodec.asObject(resById.get(1L), "result").get("ipfsRootCovered")),
                        "E1-3: parent bmsRoots covers ipfs_root");
                check(!errBuf.toString(StandardCharsets.UTF_8).contains("bmsRoots"),
                        "E1-3: no bmsRoots warning when parent covers ipfs_root");
                var err2 = JsonCodec.asObject(resById.get(2L), "error");
                check(JsonCodec.asLong(err2, "code") == -32001L
                        && fallback.equals(JsonCodec.asString(JsonCodec.asObject(err2, "data"), "fallbackUrl")),
                        "DIP-1: -32001 carries fallbackUrl");
                var err3 = JsonCodec.asObject(resById.get(3L), "error");
                check(JsonCodec.asLong(err3, "code") == -32002L
                        && fallback.equals(JsonCodec.asString(JsonCodec.asObject(err3, "data"), "fallbackUrl")),
                        "DIP-1: -32002 carries fallbackUrl");

                // DIP-1 (-32003 offline carries fallbackUrl)
                server.stop(0);
                String offlineReq = JsonCodec.stringify(Map.of("jsonrpc", "2.0", "id", 10, "method", "download",
                        "params", Map.of("sha256", "3".repeat(64), "hints", Map.of("ipfs", cidWrong, "url", fallback))))
                        + "\n{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"shutdown\"}\n";
                ByteArrayOutputStream offOut = new ByteArrayOutputStream();
                new StdioDaemon(dataDir, gameDir, new ByteArrayInputStream(offlineReq.getBytes(StandardCharsets.UTF_8)),
                        offOut, System.err).run();
                Map<String, Object> offErr = null;
                for (String line : offOut.toString(StandardCharsets.UTF_8).split("\n")) {
                    if (line.isBlank()) continue;
                    var msg = JsonCodec.parseObject(line);
                    if (Long.valueOf(10L).equals(JsonCodec.asLong(msg, "id"))) offErr = JsonCodec.asObject(msg, "error");
                }
                check(offErr != null && JsonCodec.asLong(offErr, "code") == -32003L
                        && fallback.equals(JsonCodec.asString(JsonCodec.asObject(offErr, "data"), "fallbackUrl")),
                        "DIP-1: -32003 offline carries fallbackUrl: " + offErr);

                // Round 3: Opt-in DebugLog (zero I/O when off, secret redaction, 2 MiB rotation, config roundtrip)
                Path dbgDir = Files.createDirectories(root.resolve("dbg-data"));
                Path dbgFile = dbgDir.resolve("debug.log");
                Path dbgRotated = dbgDir.resolve("debug.log.1");
                try {
                    var dbgCfg = new ChickPkgConfig();
                    check(!dbgCfg.debugLog, "debug_log defaults to false");
                    DebugLog.configure(dbgDir, "gui", false);
                    DebugLog.log("should.not.write", "hello");
                    check(Files.notExists(dbgFile), "debug_log=false creates zero files");

                    dbgCfg.debugLog = true;
                    dbgCfg.save(dbgDir);
                    check(ChickPkgConfig.load(dbgDir).debugLog, "debug_log=true persists in config.toml");

                    DebugLog.configure(dbgDir, "stdio", true);
                    DebugLog.log("secret.test", "Authorization: Bearer supersecret-123 Bearer tok-456 -----BEGIN PRIVATE KEY-----MIIEvgIBADAN");
                    String logged = Files.readString(dbgFile, StandardCharsets.UTF_8);
                    String expectedPrefix = "[stdio:" + ProcessHandle.current().pid() + "] secret.test";
                    check(logged.contains(expectedPrefix), "log format contains mode:pid and event: " + logged);
                    check(!logged.contains("supersecret-123") && !logged.contains("tok-456")
                            && !logged.contains("MIIEvgIBADAN") && !logged.contains("BEGIN PRIVATE KEY"),
                            "secrets and PEM keys redacted from debug.log: " + logged);

                    // 2 MiB single-file rotation
                    Files.write(dbgFile, new byte[(int) DebugLog.MAX_BYTES + 16]);
                    DebugLog.log("after.rotate", "ok=true");
                    check(Files.isRegularFile(dbgRotated) && Files.size(dbgRotated) >= DebugLog.MAX_BYTES,
                            "debug.log rotated to debug.log.1 at 2 MiB");
                    check(Files.readString(dbgFile, StandardCharsets.UTF_8).contains("after.rotate ok=true"),
                            "fresh debug.log receives post-rotation event");
                } finally {
                    DebugLog.configure(null, "cli", false);
                }

                // Round 2 UX: Localized tree summary (no raw enum) + removeSubscription safety & offline handling
                check(PanelText.subscriptionSummary(Locale.KOREAN, "happy 1", "INSTALLED", false, List.of(),
                        PanelText.seedingLabel(Locale.KOREAN, ChickPkgConfig.Seeding.none))
                        .equals("happy 1 [미확인 · 없음]"), "UX: localized Korean seeding label in tree");

                // Prepare a fresh subscription + co-existing same-ID publication sharing cidWrong
                Path remData = Files.createDirectories(root.resolve("rem-data"));
                Path remGame = Files.createDirectories(root.resolve("rem-game"));
                Path remIpfs = Files.createDirectories(remGame.resolve("ipfs"));
                Path subDir = Files.createDirectories(remIpfs.resolve("PackSub"));
                Files.writeString(subDir.resolve("chart.bms"), wrongChart);
                Path pubSrcDir = Files.createDirectories(remGame.resolve("authoring/PackSub"));
                Files.writeString(pubSrcDir.resolve("chart.bms"), wrongChart);

                var remPins = new ConcurrentHashMap<String, String>(Map.of(cidWrong, "recursive"));
                var remMfs = new ConcurrentHashMap<String, String>(Map.of(
                        "/chick-pkg/sub/pack-sub", cidWrong,
                        "/chick-pkg/pub/pack-sub", cidWrong));
                var remServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                remServer.createContext("/api/v0/", ex -> {
                    var q = parseQuery(ex.getRequestURI().getRawQuery());
                    String arg = first(q, "arg");
                    String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
                    switch (op) {
                        case "id" -> sendText(ex, 200, "{\"ID\":\"RemPeer\"}");
                        case "pin/ls" -> {
                            String t = arg == null ? null : remPins.get(arg);
                            if (t == null) sendText(ex, 500, "not pinned");
                            else sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(arg, Map.of("Type", t)))));
                        }
                        case "pin/rm" -> { remPins.remove(arg); sendText(ex, 200, "{}"); }
                        case "files/stat" -> {
                            String h = arg == null ? null : remMfs.get(arg);
                            if (h == null) sendText(ex, 500, "file does not exist");
                            else sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", h)));
                        }
                        case "files/rm" -> { remMfs.remove(arg); sendText(ex, 200, ""); }
                        default -> sendText(ex, 404, "");
                    }
                });
                remServer.start();
                try {
                    var rCfg = new ChickPkgConfig();
                    rCfg.kuboEndpoint = "http://127.0.0.1:" + remServer.getAddress().getPort();
                    rCfg.seeding = ChickPkgConfig.Seeding.full_pack;
                    rCfg.subscriptions.add(new ChickPkgConfig.Subscription("pack-sub", "PackSub", cidWrong, true));
                    rCfg.subscriptions.add(new ChickPkgConfig.Subscription("pack-off", "PackOff", cidDiff, true));
                    rCfg.save(remData);

                    var rSt = new ChickPkgConfig.State();
                    rSt.lastActivePeerId = "RemPeer";
                    var sr = new ChickPkgConfig.State.PackageRecord();
                    sr.id = "pack-sub"; sr.name = "PackSub"; sr.lastCid = cidWrong; sr.pinnedCid = cidWrong;
                    rSt.packages.put("pack-sub", sr);
                    var or = new ChickPkgConfig.State.PackageRecord();
                    or.id = "pack-off"; or.name = "PackOff"; or.lastCid = cidDiff; or.pinnedCid = cidDiff;
                    rSt.packages.put("pack-off", or);
                    var pr = new ChickPkgConfig.State.PublishedRecord();
                    pr.id = "pack-sub"; pr.name = "PackSub"; pr.cid = cidWrong; pr.localDir = pubSrcDir.toString();
                    rSt.published.put("pack-sub", pr);
                    var pRec = rSt.peerState("RemPeer");
                    var sp = new ChickPkgConfig.State.PeerPinRecord();
                    sp.pinnedCid = cidWrong; sp.mfsPath = "/chick-pkg/sub/pack-sub"; sp.mfsCid = cidWrong;
                    pRec.packages.put("pack-sub", sp);
                    var opPin = new ChickPkgConfig.State.PeerPinRecord();
                    opPin.pinnedCid = cidDiff;
                    pRec.packages.put("pack-off", opPin);
                    var pp = new ChickPkgConfig.State.PeerPinRecord();
                    pp.pinnedCid = cidWrong; pp.mfsPath = "/chick-pkg/pub/pack-sub"; pp.mfsCid = cidWrong;
                    pRec.published.put("pack-sub", pp);
                    rSt.save(remData);

                    var remSvc = new PackageService(remData, remGame);
                    var remRes = remSvc.removeSubscription("pack-sub", false);
                    check(remRes.filesDeleted() && remRes.pinsRemoved() && remRes.mfsRemoved(), "removeSubscription full cleanup");
                    check(Files.notExists(subDir), "local subscription folder deleted");
                    check(Files.exists(pubSrcDir.resolve("chart.bms")), "published localDir untouched");
                    check("recursive".equals(remPins.get(cidWrong)), "shared published pin protected on remove");
                    check(!remMfs.containsKey("/chick-pkg/sub/pack-sub") && cidWrong.equals(remMfs.get("/chick-pkg/pub/pack-sub")),
                            "only sub MFS removed, pub MFS protected");
                    check(ChickPkgConfig.load(remData).subscriptions.stream().noneMatch(s -> s.id().equals("pack-sub")),
                            "removed from config.toml");
                    check(!ChickPkgConfig.State.load(remData).packages.containsKey("pack-sub"),
                            "removed from state.json packages");

                    // Offline remove: fails without allowOffline, succeeds with allowOffline=true
                    Path offDir = Files.createDirectories(remIpfs.resolve("PackOff"));
                    Files.writeString(offDir.resolve("c.bms"), diffChart);
                    remServer.stop(0);
                    expectThrows(PackageService.KuboOfflineOnRemoveException.class, "offline remove prompts",
                            () -> remSvc.removeSubscription("pack-off", false));
                    check(Files.exists(offDir) && ChickPkgConfig.load(remData).subscriptions.size() == 1,
                            "offline refusal keeps folder and subscription intact");
                    var offRes = remSvc.removeSubscription("pack-off", true);
                    check(offRes.filesDeleted() && offRes.kuboOfflineSkipped() && Files.notExists(offDir)
                            && ChickPkgConfig.load(remData).subscriptions.isEmpty(),
                            "offline allowOffline=true deletes local folder & subscription");
                } finally {
                    remServer.stop(0);
                }
            } finally {
                server.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testRound4BatchAndDebugLog() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-r4-");
        try {
            Path dataDir = Files.createDirectories(root.resolve("data"));
            Path gameDir = Files.createDirectories(root.resolve("game"));
            Path dbgFile = dataDir.resolve("debug.log");
            String cidPack = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lr4";
            String cidForeign = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lf4";
            String chart1 = "#TITLE R4Chart1\n";
            String chart2 = "#TITLE R4Chart2\n";
            String sha1 = sha256(chart1);
            String sha2 = sha256(chart2);

            var pinned = ConcurrentHashMap.<String>newKeySet();
            var mfs = new ConcurrentHashMap<String, String>();
            var pinLsCalls = new AtomicInteger();
            var unfilteredCalls = new AtomicInteger();
            var singleCalls = new AtomicInteger();

            var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/api/v0/", ex -> {
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
                List<String> args = q.getOrDefault("arg", List.of());
                String arg = args.isEmpty() ? null : args.get(0);
                switch (op) {
                    case "version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\"}");
                    case "diag/healthy" -> sendText(ex, 200, "ok");
                    case "id" -> sendText(ex, 200, "{\"ID\":\"PeerR4\"}");
                    case "key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "pin/ls" -> {
                        pinLsCalls.incrementAndGet();
                        if (args.isEmpty()) {
                            unfilteredCalls.incrementAndGet();
                            sendText(ex, 500, "unfiltered forbidden");
                            return;
                        }
                        if (args.size() == 1) singleCalls.incrementAndGet();
                        Map<String, Object> keys = new LinkedHashMap<>();
                        for (String a : args) {
                            if (!pinned.contains(a)) {
                                sendText(ex, 500, "{\"Message\":\"path '" + a + "' is not pinned\"}");
                                return;
                            }
                            keys.put(a, Map.of("Type", "recursive"));
                        }
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", keys)));
                    }
                    case "pin/add" -> {
                        if (arg != null) pinned.add(arg);
                        sendText(ex, 200, "{\"Pins\":[\"" + arg + "\"]}");
                    }
                    case "pin/rm" -> {
                        if (arg != null) pinned.remove(arg);
                        sendText(ex, 200, "{\"Pins\":[\"" + arg + "\"]}");
                    }
                    case "files/stat" -> {
                        String h = arg == null ? null : mfs.get(arg);
                        if (h == null) sendText(ex, 500, "file does not exist");
                        else sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", h)));
                    }
                    case "files/mkdir" -> sendText(ex, 200, "");
                    case "files/rm" -> { if (arg != null) mfs.remove(arg); sendText(ex, 200, ""); }
                    case "files/cp" -> { mfs.put(args.get(1), args.get(0).substring("/ipfs/".length())); sendText(ex, 200, ""); }
                    case "ls" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", List.of(
                            Map.of("Name", ChickPkgToml.FILE_NAME, "Hash", cidForeign, "Type", 2),
                            Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", cidForeign, "Type", 2),
                            Map.of("Name", "a.bms", "Hash", cidForeign, "Type", 2, "Size", chart1.length()),
                            Map.of("Name", "b.bms", "Hash", cidForeign, "Type", 2, "Size", chart2.length())))))));
                    case "cat" -> {
                        String r4Toml = "schema = 1\nid = \"pack-r4\"\nname = \"PackR4\"\nversion = \"2026-1-1-r1\"\n";
                        if (arg != null && arg.endsWith("/" + ChickPkgToml.FILE_NAME)) sendText(ex, 200, r4Toml);
                        else if (arg != null && arg.endsWith("/" + ChickPkgIndex.FILE_NAME))
                            sendText(ex, 200, unsignedIndexJson(r4Toml, Map.of("a.bms", chart1, "b.bms", chart2)));
                        else if (arg != null && arg.endsWith("/a.bms")) sendText(ex, 200, chart1);
                        else if (arg != null && arg.endsWith("/b.bms")) sendText(ex, 200, chart2);
                        else sendText(ex, 404, "not found");
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            try {
                int port = http.getAddress().getPort();
                String endpoint = "http://127.0.0.1:" + port;
                DebugLog.configure(dataDir, "gui", true);

                // 1. Batch findMissingPins: 100 pinned targets -> 2 batch calls, 0 unfiltered, 0 single-arg
                List<String> targets = new ArrayList<>();
                for (int i = 0; i < 100; i++) {
                    String t = cidPack + "/song_" + i + ".bms";
                    targets.add(t);
                    pinned.add(t);
                }
                try (var kubo = new KuboClient(URI.create(endpoint), "", true,
                        Duration.ofSeconds(5), Duration.ofSeconds(5))) {
                    kubo.version();
                    var missing0 = kubo.findMissingPins(targets, true, null);
                    check(missing0.isEmpty(), "R4: all 100 pinned -> 0 missing");
                    check(pinLsCalls.get() == 2 && unfilteredCalls.get() == 0 && singleCalls.get() == 0,
                            "R4: expected 2 batch pin/ls calls (got total=" + pinLsCalls.get()
                                    + " unfiltered=" + unfilteredCalls.get() + " single=" + singleCalls.get() + ")");

                    // Remove 1 target from chunk 2 -> chunk 1 stays batched (1 call), chunk 2 falls back
                    String dropTarget = targets.get(80);
                    pinned.remove(dropTarget);
                    pinLsCalls.set(0);
                    var missing1 = kubo.findMissingPins(targets, true, null);
                    check(missing1.equals(Set.of(dropTarget)), "R4: exact missing target reported: " + missing1);
                    check(unfilteredCalls.get() == 0 && pinLsCalls.get() == 2 + 36,
                            "R4: fallback only on failed chunk (calls=" + pinLsCalls.get() + ")");
                }

                // Verify noise reduction + host:port on control call & 500 error
                String log1 = Files.readString(dbgFile, StandardCharsets.UTF_8);
                check(log1.contains("[gui:" + ProcessHandle.current().pid() + "]"), "R4: PID in log prefix");
                check(log1.contains("kubo.http host=127.0.0.1:" + port + " path=/api/v0/version status=200"),
                        "R4: host:port logged on control call");
                check(!log1.contains("path=/api/v0/pin/ls status=200"),
                        "R4: fast 200 pin/ls suppressed for noise reduction");
                check(log1.contains("host=127.0.0.1:" + port + " path=/api/v0/pin/ls status=500"),
                        "R4: 500 pin/ls error still logged with host:port");

                // 2. Sync with ProgressCallback.onFile + MFS link/drift + Reconcile summary + Download routing + Lock + Migration
                // Seed v1 state.json to verify v1->v2 migration log
                Files.writeString(dataDir.resolve("state.json"),
                        "{\"schemaVersion\":1,\"packages\":{\"old\":{\"name\":\"Old\",\"pinnedCid\":\"" + cidForeign + "\"}}}");
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = endpoint;
                cfg.seeding = ChickPkgConfig.Seeding.full_pack;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack-r4", "PackR4", cidPack, true));
                cfg.save(dataDir);

                var svc = new PackageService(dataDir, gameDir);
                var fileProgressCalls = new ArrayList<String>();
                KuboClient.ProgressCallback progress = new KuboClient.ProgressCallback() {
                    @Override public void onBytes(long b) {}
                    @Override public void onFile(int c, int t, long tb) { fileProgressCalls.add(c + "/" + t + ":" + tb); }
                };
                svc.syncSubscriptions("pack-r4", null, progress);
                int r4TomlLen = "schema = 1\nid = \"pack-r4\"\nname = \"PackR4\"\nversion = \"2026-1-1-r1\"\n".length();
                check(fileProgressCalls.equals(List.of(
                                "1/3:" + chart1.length(),
                                "2/3:" + (chart1.length() + chart2.length()),
                                "3/3:" + (chart1.length() + chart2.length() + r4TomlLen))),
                        "R4: ProgressCallback.onFile tracks cumulative files & bytes: " + fileProgressCalls);

                // Trigger MFS drift_blocked on unpin + reconcile summary
                mfs.put("/chick-pkg/sub/pack-r4", cidForeign);
                svc.reconcile(null, false, null);
                svc.unpinTarget("pack-r4", PackageService.UnpinScope.SUBSCRIPTION_ONLY);

                // Trigger download routes: fast_not_found, local_hit, staging.verify fail
                expectThrows(PackageService.NotFoundException.class, "fast_not_found",
                        () -> svc.downloadByRequest("f".repeat(64), null, null, null, List.of(), null, null));
                svc.downloadByRequest(sha1, null, null, null, List.of(), null, null);
                expectThrows(PackageService.NotFoundException.class, "staging fail",
                        () -> svc.downloadByRequest("e".repeat(64), null, cidPack, null, List.of(), null, null));

                // Trigger lock contention log
                try (var outer = ChickPkgConfig.acquireDataLock(dataDir)) {
                    expectIOException("already in progress", () -> ChickPkgConfig.acquireDataLock(dataDir));
                }

                String logAll = Files.readString(dbgFile, StandardCharsets.UTF_8);
                check(!logAll.contains("path=/api/v0/cat status=200") && !logAll.contains("path=/api/v0/pin/add status=200"),
                        "R4: fast 200 cat/pin/add suppressed");
                check(logAll.contains("sync.apply pkg=pack-r4 files=3 bytes=" + (chart1.length() + chart2.length() + r4TomlLen) + " pins=1"),
                        "R4: sync.apply summary logged");
                check(logAll.contains("reconcile endpoint=" + endpoint + " node=ONLINE peerId=PeerR4"),
                        "R4: reconcile summary logged");
                check(logAll.contains("mfs.link path=/chick-pkg/sub/pack-r4") && logAll.contains("outcome=linked"),
                        "R4: mfs.link logged");
                check(logAll.contains("mfs.rm path=/chick-pkg/sub/pack-r4") && logAll.contains("outcome=drift_blocked"),
                        "R4: mfs.rm drift_blocked logged");
                check(logAll.contains("download.route branch=fast_not_found")
                        && logAll.contains("download.route branch=local_hit")
                        && logAll.contains("download.route branch=hints_ipfs"),
                        "R4: download.route branches logged");
                check(logAll.contains("staging.verify pkg=cid-") && logAll.contains("outcome=fail cleaned=true"),
                        "R4: staging.verify fail logged");
                check(logAll.contains("state.migrate from=1 to=2"), "R4: state.migrate logged");
                check(logAll.contains("lock.contention kind=in_jvm"), "R4: lock.contention logged");
            } finally {
                DebugLog.configure(null, "cli", false);
                http.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testRound5PublishRecovery() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-r5-");
        try {
            Path dataDir = Files.createDirectories(root.resolve("data"));
            Path packDir = Files.createDirectories(root.resolve("PackR5"));
            Files.writeString(packDir.resolve("song.bms"), "#TITLE R5PublishTest\n");
            PackagePublisher.writeMetadataToml(packDir, "pack-r5", "Pack R5", "2026-12-28-r1",
                    List.of("Author"), "Event", true);
            var pubKey = ChickPkgKeyStore.generateKey(dataDir, "r5pub", KeyScope.publisher);
            var key = ChickPkgKeyStore.generateKey(dataDir, "r5key", KeyScope.package_scope);

            String uploadedCid = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lr5";
            String foreignCid = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lf5";
            var failIpns = new AtomicBoolean(true);
            var addCalls = new AtomicInteger();
            var mfs = new ConcurrentHashMap<String, String>();
            var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/api/v0/", ex -> {
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
                List<String> args = q.getOrDefault("arg", List.of());
                String arg = args.isEmpty() ? null : args.get(0);
                switch (op) {
                    case "add" -> {
                        ex.getRequestBody().readAllBytes();
                        addCalls.incrementAndGet();
                        sendText(ex, 200, "{\"Name\":\"song.bms\",\"Hash\":\"" + foreignCid + "\"}\n"
                                + "{\"Name\":\"\",\"Hash\":\"" + uploadedCid + "\"}\n");
                    }
                    case "id" -> sendText(ex, 200, "{\"ID\":\"PeerR5\"}");
                    case "pin/ls" -> sendText(ex, 200, "{\"Keys\":{}}");
                    case "pin/add" -> sendText(ex, 200, "{}");
                    case "files/stat" -> {
                        String h = arg == null ? null : mfs.get(arg);
                        if (h == null) sendText(ex, 500, "file does not exist");
                        else sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", h)));
                    }
                    case "files/mkdir" -> sendText(ex, 200, "");
                    case "files/cp" -> { mfs.put(args.get(1), args.get(0).substring("/ipfs/".length())); sendText(ex, 200, ""); }
                    case "key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "key/import" -> {
                        ex.getRequestBody().readAllBytes();
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Name", key.name(), "Id", key.ipnsId())));
                    }
                    case "name/publish" -> {
                        if (failIpns.get()) sendText(ex, 500, "routing timeout");
                        else sendText(ex, 200, JsonCodec.stringify(Map.of("Name", key.ipnsId())));
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            try {
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + http.getAddress().getPort();
                cfg.save(dataDir);

                // 1. Upload succeeds + MFS links + IPNS fails -> PartialPublishException preserves CID & state.json
                var seenStages = Collections.synchronizedList(new ArrayList<PackagePublisher.PublishStage>());
                var maxBytesSent = new java.util.concurrent.atomic.AtomicLong(0L);
                PackagePublisher.PublishProgress progress = (st, done, total, bytes, totalBytes, detail) -> {
                    if (seenStages.isEmpty() || seenStages.get(seenStages.size() - 1) != st) seenStages.add(st);
                    if (st == PackagePublisher.PublishStage.UPLOADING) {
                        maxBytesSent.accumulateAndGet(bytes, Math::max);
                    }
                };
                var partial = expectThrows(PackagePublisher.PartialPublishException.class, "IPNS failure preserves CID",
                        () -> PackagePublisher.publish(dataDir, root, packDir, pubKey.keyId(), key.keyId(),
                                true, true, null, null, new KuboClient.CancellationToken(), null, progress, false));
                check(seenStages.equals(List.of(
                        PackagePublisher.PublishStage.SIGNING,
                        PackagePublisher.PublishStage.UPLOADING,
                        PackagePublisher.PublishStage.MFS_LINKING,
                        PackagePublisher.PublishStage.IPNS_PUBLISHING)),
                        "R5: ordered publish stages: " + seenStages);
                check(maxBytesSent.get() > 0L, "R5: streaming upload bytes reported");
                check(uploadedCid.equals(partial.partialResult().cid())
                        && !partial.partialResult().ipnsPublished()
                        && "/chick-pkg/pub/pack-r5".equals(partial.partialResult().mfsPath()),
                        "R5: partialResult preserves CID & MFS");
                var savedAfterPartial = ChickPkgConfig.State.load(dataDir);
                check(uploadedCid.equals(savedAfterPartial.published.get("pack-r5").cid)
                        && !savedAfterPartial.published.get("pack-r5").ipnsPublished,
                        "R5: state.json preserves uploaded CID with ipnsPublished=false");

                // 2. publishIpnsOnly retries IPNS with 0 re-uploads and marks ipnsPublished=true
                failIpns.set(false);
                addCalls.set(0);
                String publishedIpns = PackagePublisher.publishIpnsOnly(dataDir, root, "pack-r5", uploadedCid,
                        "r5key", null, null, new KuboClient.CancellationToken(), null);
                check(addCalls.get() == 0 && key.ipnsId().equals(publishedIpns),
                        "R5: publishIpnsOnly zero re-upload & returns IPNS ID");
                check(ChickPkgConfig.State.load(dataDir).published.get("pack-r5").ipnsPublished,
                        "R5: state.json updated to ipnsPublished=true");

                // 3. MFS drift warning surfaces on PublishResult.warnings() without losing CID
                mfs.put("/chick-pkg/pub/pack-r5", foreignCid);
                var driftRes = PackagePublisher.publish(dataDir, root, packDir, pubKey.keyId(), true, false, null,
                        null, new KuboClient.CancellationToken(), null, null);
                check(uploadedCid.equals(driftRes.cid())
                        && driftRes.warnings().stream().anyMatch(w -> w.contains("DRIFT_MFS")),
                        "R5: MFS drift warning returned with CID preserved: " + driftRes.warnings());

                // 4. Multi-file single-stream multipart upload (120 small files) verifies byte-exact streaming & progress
                Path manyDir = Files.createDirectories(root.resolve("ManyFiles"));
                List<String> rels = new ArrayList<>();
                long expectedBytes = 0L;
                for (int i = 0; i < 120; i++) {
                    String name = String.format(Locale.ROOT, "wav/s_%03d.wav", i);
                    Path f = manyDir.resolve(name);
                    Files.createDirectories(f.getParent());
                    byte[] content = ("WAVE-DATA-" + i).getBytes(StandardCharsets.UTF_8);
                    Files.write(f, content);
                    rels.add(name);
                    expectedBytes += content.length;
                }
                var streamedFiles = new AtomicInteger();
                var streamedBytes = new java.util.concurrent.atomic.AtomicLong();
                try (var kubo = new KuboClient(URI.create(cfg.kuboEndpoint), "", true,
                        Duration.ofSeconds(10), Duration.ofSeconds(10))) {
                    String cidMany = kubo.addDirectory(manyDir, rels, false, new KuboClient.CancellationToken(), null,
                            (idx, tot, bytes, path) -> {
                                streamedFiles.set(Math.max(streamedFiles.get(), idx));
                                streamedBytes.set(Math.max(streamedBytes.get(), bytes));
                            });
                    check(uploadedCid.equals(cidMany) && streamedFiles.get() == 120 && streamedBytes.get() == expectedBytes,
                            "R5: 120-file single-stream multipart progress=" + streamedFiles.get()
                                    + " bytes=" + streamedBytes.get() + "/" + expectedBytes);
                }
            } finally {
                http.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testDesignReviewP0Regressions() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-p0rev-");
        try {
            // 1. Secret redaction: private_key_pkcs8 & raw token pasted into auth_token_env
            check(!DebugLog.sanitize("{\"private_key_pkcs8\":\"SUPERSECRET_B64\"}").contains("SUPERSECRET_B64"),
                    "P0rev: private_key_pkcs8 redacted");
            var badCfgErr = expectThrows(IOException.class, "raw secret in auth_token_env",
                    () -> ChickPkgConfig.fromMap(Map.of(
                            "kubo", Map.of("rpc_url", "", "auth_token_env", "Bearer my-live-secret-token-999"),
                            "policy", Map.of(),
                            "subscriptions", List.of())));
            check(!badCfgErr.getMessage().contains("my-live-secret-token-999"),
                    "P0rev: raw token not echoed in auth_token_env error: " + badCfgErr.getMessage());

            // 2. WAL idempotent ROLLED_BACK cleanup (no missing backup failure after partial cleanup)
            Path walData = Files.createDirectories(root.resolve("wal-data"));
            Path walIpfs = Files.createDirectories(root.resolve("wal-ipfs"));
            Files.writeString(walData.resolve("tx.journal"), JsonCodec.stringify(Map.of(
                    "schemaVersion", 3,
                    "stage", "ROLLED_BACK",
                    "ipfsRoot", walIpfs.toAbsolutePath().normalize().toString(),
                    "packageId", "p1",
                    "packageName", "Pack1",
                    "targetCid", ROOT_CID,
                    "backups", List.of("missing-backup.bms"),
                    "createdTargets", List.of())));
            check(new WalUpdater(walData, walIpfs, null).recoverIfNeeded(), "P0rev: ROLLED_BACK recovers idempotently");
            check(Files.notExists(walData.resolve("tx.journal")), "P0rev: ROLLED_BACK deletes tx.journal");

            // 3. .orig collision reservation when package also contains song.bms.orig
            Path origPkg = Files.createDirectories(root.resolve("orig-pkg"));
            Path songFile = Files.writeString(origPkg.resolve("song.bms"), "user-edited");
            Set<String> reserved = new HashSet<>(Set.of("song.bms", "song.bms.orig"));
            Path chosenOrig = WalUpdater.nextOrigPath(origPkg, songFile, reserved);
            check(chosenOrig.getFileName().toString().equals("song.bms.orig.1"),
                    "P0rev: .orig avoids colliding with planned payload song.bms.orig: " + chosenOrig);

            // 4. Shared leaf CID protection + MFS final stat check + pinType("indirect through ...") +
            //    persistent keyExportPendingPeerId + stale publishIpnsOnly + on-demand tampered sig + Remove installRoot/journal guards
            Path dataDir = Files.createDirectories(root.resolve("data"));
            Path gameDir = Files.createDirectories(root.resolve("game"));
            String cidA = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lpa";
            String cidB = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lpb";
            String cidLeafShared = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lsh";
            String cidSigned = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lsg";
            String cidMfsOther = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lmf";
            String chartBody = "#TITLE SharedLeaf\n";
            String bgmBody = "IDENTICAL-BGM-BYTES";

            var peerRef = new java.util.concurrent.atomic.AtomicReference<>("PeerOld");
            var pinRmTargets = Collections.synchronizedList(new ArrayList<String>());
            var namePublishCalls = new AtomicInteger();
            var mfsVal = new java.util.concurrent.atomic.AtomicReference<>(cidA);

            var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/api/v0/", ex -> {
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
                List<String> args = q.getOrDefault("arg", List.of());
                String arg = args.isEmpty() ? null : args.get(0);
                switch (op) {
                    case "id" -> sendText(ex, 200, JsonCodec.stringify(Map.of("ID", peerRef.get())));
                    case "version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\"}");
                    case "diag/healthy" -> sendText(ex, 200, "ok");
                    case "key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "key/import" -> { ex.getRequestBody().readAllBytes(); sendText(ex, 200, "{\"Name\":\"k\",\"Id\":\"k51dummy\"}"); }
                    case "name/publish" -> { namePublishCalls.incrementAndGet(); sendText(ex, 200, "{\"Name\":\"k51dummy\"}"); }
                    case "pin/add" -> {
                        String resolved = arg != null && arg.endsWith("/bgm.ogg") ? cidLeafShared : arg;
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(resolved))));
                    }
                    case "pin/ls" -> {
                        if (cidMfsOther.equals(arg)) {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(cidMfsOther, Map.of("Type", "indirect through " + cidA)))));
                        } else {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(arg == null ? "" : arg, Map.of("Type", "recursive")))));
                        }
                    }
                    case "pin/rm" -> { pinRmTargets.add(arg); sendText(ex, 200, "{\"Pins\":[\"" + arg + "\"]}"); }
                    case "files/stat" -> sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", mfsVal.get())));
                    case "files/rm" -> sendText(ex, 200, "");
                    case "ls" -> {
                        if (cidSigned.equals(arg)) {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", List.of(
                                    Map.of("Name", "chick-pkg.toml", "Hash", cidLeafShared, "Type", 2),
                                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", cidLeafShared, "Type", 2),
                                    Map.of("Name", "a.bms", "Hash", cidLeafShared, "Type", 2)))))));
                        } else {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", List.of(
                                    Map.of("Name", ChickPkgToml.FILE_NAME, "Hash", cidLeafShared, "Type", 2),
                                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", cidLeafShared, "Type", 2),
                                    Map.of("Name", "a.bms", "Hash", cidLeafShared, "Type", 2, "Size", chartBody.length()),
                                    Map.of("Name", "bgm.ogg", "Hash", cidLeafShared, "Type", 2, "Size", bgmBody.length())))))));
                        }
                    }
                    case "cat" -> {
                        if (arg != null && arg.startsWith(cidSigned) && arg.endsWith("/chick-pkg.toml")) {
                            sendText(ex, 200, "schema = 1\nid = \"signed-od\"\nname = \"SignedOD\"\nversion = \"2026-12-28-r1\"\n");
                        } else if (arg != null && arg.startsWith(cidSigned) && arg.endsWith("/" + ChickPkgIndex.FILE_NAME)) {
                            sendText(ex, 200, "{\"schemaVersion\":1,\"id\":\"signed-od\",\"version\":\"2026-12-28-r1\",\"files\":[],\"charts\":[],\"signature\":{\"schema\":1,\"key_algo\":\"Ed25519\",\"signature\":\"AAAA\"}}");
                        } else if (arg != null && arg.endsWith("/chick-pkg.toml")) {
                            String id = arg.startsWith(cidB) ? "pack-b" : "pack-a";
                            sendText(ex, 200, "schema = 1\nid = \"" + id + "\"\nname = \"" + id + "\"\nversion = \"2026-12-28-r1\"\n");
                        } else if (arg != null && arg.endsWith("/" + ChickPkgIndex.FILE_NAME)) {
                            String id = arg.startsWith(cidB) ? "pack-b" : "pack-a";
                            String t = "schema = 1\nid = \"" + id + "\"\nname = \"" + id + "\"\nversion = \"2026-12-28-r1\"\n";
                            sendText(ex, 200, unsignedIndexJson(t, Map.of("a.bms", chartBody, "bgm.ogg", bgmBody)));
                        } else if (arg != null && arg.endsWith("/a.bms")) {
                            sendText(ex, 200, chartBody);
                        } else if (arg != null && arg.endsWith("/bgm.ogg")) {
                            sendText(ex, 200, bgmBody);
                        } else {
                            sendText(ex, 404, "not found");
                        }
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            try {
                String ep = "http://127.0.0.1:" + http.getAddress().getPort();
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = ep;
                cfg.seeding = ChickPkgConfig.Seeding.installed_only;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack-a", "PackA", cidA, true));
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack-b", "PackB", cidB, true));
                cfg.save(dataDir);

                // P1 pinType("indirect through ...") + P0-07 filesRmIfMatches
                try (var kubo = new KuboClient(URI.create(ep), "", true, Duration.ofSeconds(5), Duration.ofSeconds(5))) {
                    check(kubo.pinType(cidMfsOther) == KuboClient.PinKind.INDIRECT, "P0rev: indirect through <cid> parsed as INDIRECT");
                    mfsVal.set(cidMfsOther);
                    check(!kubo.filesRmIfMatches("/chick-pkg/sub/pack-a", cidA), "P0rev: filesRmIfMatches blocks changed CID");
                }

                // P0-01: Sync both pack-a and pack-b (both share cidLeafShared for bgm.ogg), unpin pack-a -> MUST NOT unpin bgm.ogg!
                var svc = new PackageService(dataDir, gameDir);
                svc.syncSubscriptions(null, null, null);
                var afterSync = ChickPkgConfig.State.load(dataDir);
                check(cidLeafShared.equals(afterSync.peerState("PeerOld").packages.get("pack-a").resolvedPins.get(cidA + "/bgm.ogg")),
                        "P0rev: resolved leaf CID recorded");
                check(!afterSync.packages.get("pack-a").installRoot.isBlank(), "P0rev: installRoot recorded");
                pinRmTargets.clear();
                svc.unpinTarget("pack-a", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
                check(!pinRmTargets.contains(cidA + "/bgm.ogg") && !pinRmTargets.contains(cidLeafShared),
                        "P0rev: shared leaf CID NOT unpinned while pack-b owns it: " + pinRmTargets);

                // P0-03 & P0-04: Remove blocked when tx.journal active; Remove protects unrelated folder after save-folder change
                Path fakeJournal = Files.writeString(dataDir.resolve("tx.journal"), "{\"schemaVersion\":3,\"stage\":\"STAGING\"}");
                expectIOException("Pending transaction journal", () -> svc.removeSubscription("pack-b", false));
                Files.delete(fakeJournal);

                Path newRoot = Files.createDirectories(gameDir.resolve("custom-songs"));
                Path unrelatedDir = Files.createDirectories(newRoot.resolve("PackB"));
                Path userKeep = Files.writeString(unrelatedDir.resolve("keep.txt"), "precious");
                ChickPkgConfig.update(dataDir, c -> c.ipfsRoot = newRoot.toString());
                var remDiffRoot = svc.removeSubscription("pack-b", false);
                check(!remDiffRoot.filesDeleted() && Files.exists(userKeep)
                        && remDiffRoot.warning().contains("different root"),
                        "P0rev: Remove skips deleting unrelated folder under changed root");

                // P0-08: On-demand signed package with tampered signature is rejected
                expectThrows(IOException.class, "tampered on-demand signature rejected",
                        () -> svc.downloadByRequest(sha256(chartBody), null, cidSigned, null, List.of(), null, null));

                // P0-09: Stale publishIpnsOnly refused without calling name/publish
                var key = ChickPkgKeyStore.generateKey(dataDir, "k", KeyScope.package_scope, "my-pub");
                var st = ChickPkgConfig.State.load(dataDir);
                var pub = new ChickPkgConfig.State.PublishedRecord();
                pub.id = "my-pub"; pub.name = "MyPub"; pub.cid = cidB;
                pub.ipnsKeyId = key.keyId(); pub.ipnsKeyName = key.kuboKeyName(); pub.ipnsId = key.ipnsId();
                st.published.put("my-pub", pub);
                st.save(dataDir);
                namePublishCalls.set(0);
                expectIOException("stale IPNS publish",
                        () -> PackagePublisher.publishIpnsOnly(dataDir, gameDir, "my-pub", cidA, "k", null, null, null, null));
                check(namePublishCalls.get() == 0, "P0rev: 0 name/publish calls on stale retry");

                // acknowledgePeer persists keyExportPendingPeerId across fresh service/GUI restart
                peerRef.set("PeerNew");
                svc.acknowledgePeer("PeerNew");
                check("PeerNew".equals(ChickPkgConfig.State.load(dataDir).keyExportPendingPeerId),
                        "P0rev: keyExportPendingPeerId persisted in state.json");
                var restartedSvc = new PackageService(dataDir, gameDir);
                expectIOException("explicit peer confirmation", () -> restartedSvc.importKeyToKubo(key, null));
            } finally {
                http.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
        testOnDemandWalRollbackOnApplyFailure();
    }

    private static void testOnDemandWalRollbackOnApplyFailure() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-ondemand-wal-rollback-");
        try {
            Path dataDir = Files.createDirectories(root.resolve("data"));
            Path gameDir = Files.createDirectories(root.resolve("game"));
            String cidSub1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbsub";
            String cidSub2 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbsu2";
            String cidOnDemand = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbond";
            String onDemandPkgId = "cid-" + cidOnDemand.substring(0, 16);
            String subChart = "#TITLE SubChart\n#WAV01 a.ogg\n";
            String onDemandChart = "#TITLE OnDemandChart\n#WAV01 first.ogg\n";
            String firstOgg = "OGG-FIRST-PAYLOAD";
            String subToml = "schema = 1\nid = \"sub-rollback\"\nname = \"SubRollback\"\nversion = \"2026-1-1-r1\"\n";
            String subIndex = unsignedIndexJson(subToml, Map.of("sub.bms", subChart));
            String onDemandToml = "schema = 1\nid = \"" + onDemandPkgId + "\"\nname = \"OnDemandPack\"\nversion = \"2026-1-1-r1\"\n";
            String onDemandIndex = unsignedIndexJson(onDemandToml, Map.of("first.ogg", firstOgg, "song.bms", onDemandChart));

            AtomicBoolean failOnDemandChartCat = new AtomicBoolean(true);
            AtomicBoolean sawJournalDuringCatFault = new AtomicBoolean(false);
            AtomicBoolean sawStagingDuringCatFault = new AtomicBoolean(false);
            AtomicBoolean sawJournalDuringCancel = new AtomicBoolean(false);

            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/api/v0/", ex -> {
                String path = ex.getRequestURI().getPath();
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String arg = first(q, "arg");
                switch (path) {
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\"}");
                    case "/api/v0/diag/healthy" -> sendText(ex, 200, "ok");
                    case "/api/v0/id" -> sendText(ex, 200, "{\"ID\":\"PeerRollback\"}");
                    case "/api/v0/key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "/api/v0/pin/add", "/api/v0/pin/rm", "/api/v0/files/mkdir", "/api/v0/files/cp", "/api/v0/files/rm" ->
                            sendText(ex, 200, "{}");
                    case "/api/v0/pin/ls" -> sendText(ex, 200, "{\"Keys\":{}}");
                    case "/api/v0/files/stat" -> sendText(ex, 500, "file does not exist");
                    case "/api/v0/ls" -> {
                        if (cidSub1.equals(arg) || cidSub2.equals(arg)) {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", List.of(
                                    Map.of("Name", ChickPkgToml.FILE_NAME, "Hash", arg, "Type", 2),
                                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", arg, "Type", 2),
                                    Map.of("Name", "sub.bms", "Hash", arg, "Type", 2)))))));
                        } else if (cidOnDemand.equals(arg)) {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", List.of(
                                    Map.of("Name", ChickPkgToml.FILE_NAME, "Hash", cidOnDemand, "Type", 2),
                                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", cidOnDemand, "Type", 2),
                                    Map.of("Name", "first.ogg", "Hash", cidOnDemand, "Type", 2),
                                    Map.of("Name", "song.bms", "Hash", cidOnDemand, "Type", 2)))))));
                        } else {
                            sendText(ex, 200, "{\"Objects\":[{\"Links\":[]}]}");
                        }
                    }
                    case "/api/v0/cat" -> {
                        if ((cidSub1 + "/" + ChickPkgToml.FILE_NAME).equals(arg)
                                || (cidSub2 + "/" + ChickPkgToml.FILE_NAME).equals(arg)) {
                            sendText(ex, 200, subToml);
                        } else if ((cidSub1 + "/" + ChickPkgIndex.FILE_NAME).equals(arg)
                                || (cidSub2 + "/" + ChickPkgIndex.FILE_NAME).equals(arg)) {
                            sendText(ex, 200, subIndex);
                        } else if ((cidOnDemand + "/" + ChickPkgToml.FILE_NAME).equals(arg)) {
                            sendText(ex, 200, onDemandToml);
                        } else if ((cidOnDemand + "/" + ChickPkgIndex.FILE_NAME).equals(arg)) {
                            sendText(ex, 200, onDemandIndex);
                        } else if ((cidSub1 + "/sub.bms").equals(arg) || (cidSub2 + "/sub.bms").equals(arg)) {
                            sendText(ex, 200, subChart);
                        } else if ((cidOnDemand + "/first.ogg").equals(arg)) {
                            sendText(ex, 200, firstOgg);
                        } else if ((cidOnDemand + "/song.bms").equals(arg)) {
                            Path jf = dataDir.resolve("tx.journal");
                            Path stg = gameDir.resolve("ipfs/.staging-" + onDemandPkgId);
                            if (failOnDemandChartCat.get()) {
                                sawJournalDuringCatFault.set(Files.isRegularFile(jf, LinkOption.NOFOLLOW_LINKS));
                                sawStagingDuringCatFault.set(Files.isDirectory(stg, LinkOption.NOFOLLOW_LINKS));
                                sendText(ex, 500, "simulated kubo cat error during staging");
                            } else {
                                sendText(ex, 200, onDemandChart);
                            }
                        } else {
                            sendText(ex, 404, "not found");
                        }
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            http.start();
            try {
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = "http://127.0.0.1:" + http.getAddress().getPort();
                cfg.seeding = ChickPkgConfig.Seeding.none;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub-cat", "SubCat", cidSub1, true));
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub-cancel", "SubCancel", cidSub2, true));
                cfg.save(dataDir);

                var svc = new PackageService(dataDir, gameDir);
                svc.syncSubscriptions(null, null, null);
                String stateBeforeCatFault = Files.readString(dataDir.resolve("state.json"), StandardCharsets.UTF_8);

                // Case 1: Kubo cat failure during on-demand staging, before any tx.journal is written
                expectIOException("simulated kubo cat error", () -> svc.downloadByRequest(
                        sha256(onDemandChart), null, cidOnDemand, null, List.of(), null, null));
                check(!sawJournalDuringCatFault.get(), "on-demand rollback: no tx.journal while staging transfers run");
                check(sawStagingDuringCatFault.get(), "on-demand rollback: .staging-cid-* existed when cat faulted");
                check(Files.notExists(dataDir.resolve("tx.journal")), "on-demand rollback: tx.journal removed after cat fault");
                check(Files.notExists(gameDir.resolve("ipfs/.staging-" + onDemandPkgId)),
                        "on-demand rollback: .staging-cid-* removed after cat fault");
                check(Files.notExists(gameDir.resolve("ipfs/" + onDemandPkgId)),
                        "on-demand rollback: target folder not left behind after cat fault");
                check(Files.readString(dataDir.resolve("state.json"), StandardCharsets.UTF_8).equals(stateBeforeCatFault),
                        "on-demand rollback: state.json restored after cat fault");
                var remCat = svc.removeSubscription("sub-cat", false);
                check("sub-cat".equals(remCat.id()) && remCat.filesDeleted()
                                && !ChickPkgConfig.State.load(dataDir).packages.containsKey("sub-cat"),
                        "on-demand rollback: removeSubscription succeeds immediately after cat fault");

                // Case 2: Cancellation during on-demand staging, before any tx.journal is written
                failOnDemandChartCat.set(false);
                var cancelTok = new KuboClient.CancellationToken();
                KuboClient.ProgressCallback cancelAfterFirstFile = new KuboClient.ProgressCallback() {
                    @Override
                    public void onBytes(long bytesRead) {}

                    @Override
                    public void onFile(int done, int total, long bytesRead) {
                        if (done >= 1) {
                            sawJournalDuringCancel.set(Files.isRegularFile(dataDir.resolve("tx.journal"), LinkOption.NOFOLLOW_LINKS));
                            cancelTok.cancel();
                        }
                    }
                };
                String stateBeforeCancel = Files.readString(dataDir.resolve("state.json"), StandardCharsets.UTF_8);
                expectThrows(KuboClient.CancelledException.class, "on-demand cancelled during staging",
                        () -> svc.downloadByRequest(
                                sha256(onDemandChart), null, cidOnDemand, null, List.of(), cancelTok, cancelAfterFirstFile));
                check(!sawJournalDuringCancel.get(), "on-demand rollback: no tx.journal when cancelled during staging");
                check(Files.notExists(dataDir.resolve("tx.journal")), "on-demand rollback: tx.journal removed after cancel");
                check(Files.notExists(gameDir.resolve("ipfs/.staging-" + onDemandPkgId)),
                        "on-demand rollback: .staging-cid-* removed after cancel");
                check(Files.notExists(gameDir.resolve("ipfs/" + onDemandPkgId)),
                        "on-demand rollback: target folder not left behind after cancel");
                check(Files.readString(dataDir.resolve("state.json"), StandardCharsets.UTF_8).equals(stateBeforeCancel),
                        "on-demand rollback: state.json restored after cancel");
                var remCancel = svc.removeSubscription("sub-cancel", false);
                check("sub-cancel".equals(remCancel.id()) && remCancel.filesDeleted()
                                && !ChickPkgConfig.State.load(dataDir).packages.containsKey("sub-cancel"),
                        "on-demand rollback: removeSubscription succeeds immediately after cancel");
            } finally {
                http.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testGsonTomlJCodecs() throws Exception {
        // 1. Gson Strictness.STRICT rejections, no HTML escaping, exact Long vs Double, depth cap
        for (String badJson : List.of(
                "",
                "   ",
                "{a:1}",
                "{'a':1}",
                "{\"a\":1,}",
                "{\"a\":1} // comment",
                "/* c */ {\"a\":1}",
                "{\"a\":1} trailing",
                "{\"a\":NaN}",
                "{\"a\":Infinity}",
                "{\"schemaVersion\":99,\"schemaVersion\":2}",
                "{\"a\":{\"x\":1,\"x\":2}}",
                "{\"a\":1,\"\\u0061\":2}",
                "\"raw\nnewline\"",
                "[".repeat(70) + "]".repeat(70))) {
            expectThrows(IllegalArgumentException.class, "strict reject: " + badJson,
                    () -> JsonCodec.parse(badJson));
        }
        String htmlLike = "https://example.test/?a=1&b=<tag>";
        String compact = JsonCodec.stringify(Map.of("url", htmlLike));
        check(compact.contains(htmlLike) && !compact.contains("\\u003d") && !compact.contains("\\u003c"),
                "no HTML escaping in compact JSON: " + compact);
        String pretty = JsonCodec.stringifyPretty(Map.of("url", htmlLike));
        check(pretty.contains(htmlLike) && pretty.endsWith("\n"), "no HTML escaping in pretty JSON");
        expectThrows(IllegalArgumentException.class, "reject NaN serialize",
                () -> JsonCodec.stringify(Map.of("x", Double.NaN)));
        var nums = JsonCodec.parseObject("{\"i\":2,\"f\":2.0,\"d\":2.5}");
        check(nums.get("i") instanceof Long && nums.get("f") instanceof Double && nums.get("d") instanceof Double,
                "exact Long vs Double preserved");
        for (Number n : List.of(1L, 1, (short) 1, (byte) 1, 1.9, 1.0f)) {
            Map<String, Object> values = Map.of("n", n);
            Long expected = n instanceof Double || n instanceof Float ? null : 1L;
            check(Objects.equals(JsonCodec.asLong(values, "n"), expected)
                    && Objects.equals(TomlCodec.asLong(values, "n"), expected), "exact integer type " + n.getClass());
        }
        check("0.1".equals(JsonCodec.stringify(0.1f)), "float precision retained");
        expectThrows(IllegalArgumentException.class, "non-string key", () -> JsonCodec.stringify(Map.of(1, true)));
        expectThrows(IllegalArgumentException.class, "null key",
                () -> JsonCodec.stringify(Collections.singletonMap(null, true)));
        List<Object> cyclic = new ArrayList<>();
        cyclic.add(Map.of("self", cyclic));
        expectThrows(IllegalArgumentException.class, "cycle", () -> JsonCodec.stringifyPretty(cyclic));
        var shared = List.of(1);
        check("[[1],[1]]".equals(JsonCodec.stringify(List.of(shared, shared))), "shared JSON subtrees allowed");
        String deep = "[".repeat(64) + "0" + "]".repeat(64);
        Object atLimit = JsonCodec.parse(deep);
        check(deep.equals(JsonCodec.stringify(atLimit)), "JSON depth 64 allowed");
        expectThrows(IllegalArgumentException.class, "JSON depth 65", () -> JsonCodec.stringify(List.of(atLimit)));

        Path root = Files.createTempDirectory("chickpkg-g30-");
        try {
            // 2. state.json & tx.journal schemaVersion strict fail-closed at JsonElement tree stage
            Path dataDir = Files.createDirectories(root.resolve("data"));
            Path stateFile = dataDir.resolve("state.json");
            for (String badState : List.of(
                    "{\"schemaVersion\":\"2\",\"packages\":{}}",
                    "{\"schemaVersion\":2.5,\"packages\":{}}",
                    "{\"schemaVersion\":2.0,\"packages\":{}}",
                    "{\"schemaVersion\":99,\"packages\":{}}",
                    "{\"schemaVersion\":0,\"packages\":{}}",
                    "{\"schemaVersion\":true,\"packages\":{}}",
                    "{\"schemaVersion\":null,\"packages\":{}}",
                    "{\"schemaVersion\":2,\"x\":1e400}",
                    "{\"schemaVersion\":99,\"schemaVersion\":2}",
                    "{\"schemaVersion\":2} trailing")) {
                Files.writeString(stateFile, badState, StandardCharsets.UTF_8);
                expectThrows(IOException.class, "state.json fail-closed: " + badState,
                        () -> ChickPkgConfig.State.load(dataDir));
                check(badState.equals(Files.readString(stateFile, StandardCharsets.UTF_8)),
                        "original state.json bytes untouched on error");
            }
            for (String prefix : List.of("", "\"schemaVersion\":1,")) {
                for (String field : List.of("lastActivePeerId", "keyExportPendingPeerId", "lastReconciledEpochMs",
                        "published", "kuboPeers", "legacyUnattributed")) {
                    Files.writeString(stateFile, "{" + prefix + "\"" + field + "\":null}");
                    expectIOException("v2 fields", () -> ChickPkgConfig.State.load(dataDir));
                }
            }
            String validWithUnknown = "{\"schemaVersion\":2,\"packages\":{},\"customMeta\":{\"keep\":true}}";
            Files.writeString(stateFile, validWithUnknown, StandardCharsets.UTF_8);
            var loadedState = ChickPkgConfig.State.load(dataDir);
            loadedState.save(dataDir);
            var savedState = JsonCodec.parseObject(Files.readString(stateFile, StandardCharsets.UTF_8));
            check(Boolean.TRUE.equals(JsonCodec.asObject(savedState, "customMeta").get("keep")),
                    "state.json unknown keys preserved via extraFields");
            Files.delete(stateFile);

            Path journal = dataDir.resolve("tx.journal");
            Path ipfs = root.resolve("ipfs");
            Path staged = Files.createDirectories(ipfs.resolve(".staging-pack")).resolve("pending");
            Path target = Files.createDirectories(ipfs.resolve("pack")).resolve("new.txt");
            Files.writeString(staged, "pending");
            Files.writeString(target, "installed");
            var updater = new WalUpdater(dataDir, ipfs, null);
            for (String version : List.of("2.9", "3.0", "3e0", "\"3\"", "99", "")) {
                String badJournal = "{" + (version.isEmpty() ? "" : "\"schemaVersion\":" + version + ",")
                        + "\"stage\":\"STAGING\",\"packageName\":\"pack\",\"createdTargets\":[\"new.txt\"]}";
                Files.writeString(journal, badJournal);
                if (!version.isEmpty()) {
                    expectThrows(IOException.class, "tx.journal fail-closed: " + badJournal,
                            () -> ChickPkgConfig.State.load(dataDir));
                }
                expectIOException("schemaVersion", updater::recoverIfNeeded);
                check(Files.readString(journal).equals(badJournal) && Files.readString(staged).equals("pending")
                        && Files.readString(target).equals("installed"), "rejected recovery leaves files intact: " + version);
            }
            Files.delete(journal);

            // 3. config.toml lossless preservation (comments, blank lines, key order, unknown keys/tables)
            String handEditedConfig = """
                    # Global chick-pkg config header

                    [policy]
                    # Keep this seeding comment
                    seeding = "none" # inline seeding comment
                    custom_policy_flag = 42
                    include_bga = true
                    preserve_orig = true
                    ipfs_root = "ipfs"
                    gateway_fallback = false
                    debug_log = false

                    [kubo]
                    # Kubo connection block
                    rpc_url = ""
                    auth_token_env = ""
                    custom_kubo_note = "stay"

                    [future_ext]
                    feature_x = "keep-section"

                    [[subscriptions]]
                    # Sub A comment
                    id = " sub-a "
                    name = "SubA"
                    source = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi"
                    enabled = true
                    sub_extra = "keep-sub-extra"

                    [[subscriptions]]
                    id = "sub-remove"
                    name = "SubRemove"
                    source = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly"
                    enabled = true
                    """;
            Path cfgFile = dataDir.resolve("config.toml");
            Files.writeString(cfgFile, handEditedConfig.replace("\n", "\r\n"));
            ChickPkgConfig.update(dataDir, cfg -> {
                cfg.seeding = ChickPkgConfig.Seeding.full_pack;
                cfg.subscriptions.removeIf(s -> s.id().equals("sub-remove"));
                cfg.subscriptions.replaceAll(s -> s.id().equals("sub-a")
                        ? new ChickPkgConfig.Subscription(s.id(), s.name(), s.source(), false) : s);
                cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub-b", "SubB", "example.org", true));
            });
            String savedCfgText = Files.readString(cfgFile, StandardCharsets.UTF_8);
            check(savedCfgText.contains("\r\n") && !savedCfgText.replace("\r\n", "").contains("\n"),
                    "config CRLF preserved");
            check(savedCfgText.contains("# Global chick-pkg config header"), "config top comment preserved");
            check(savedCfgText.contains("# Keep this seeding comment"), "config key-above comment preserved");
            check(savedCfgText.contains("# inline seeding comment"), "config inline comment preserved");
            check(savedCfgText.contains("# Kubo connection block"), "config table comment preserved");
            check(savedCfgText.contains("# Sub A comment"), "config subscription comment preserved");
            check(savedCfgText.contains("custom_policy_flag = 42"), "unknown policy key preserved");
            check(savedCfgText.contains("custom_kubo_note = \"stay\""), "unknown kubo key preserved");
            check(savedCfgText.contains("feature_x = \"keep-section\""), "unknown table preserved");
            check(savedCfgText.contains("sub_extra = \"keep-sub-extra\""), "unknown subscription key preserved");
            check(savedCfgText.indexOf("[policy]") < savedCfgText.indexOf("[kubo]"), "original table order preserved");
            check(!savedCfgText.contains("sub-remove"), "removed subscription deleted");
            var reloadedCfg = ChickPkgConfig.load(dataDir);
            check(reloadedCfg.seeding == ChickPkgConfig.Seeding.full_pack
                    && reloadedCfg.subscriptions.size() == 2
                    && !reloadedCfg.subscriptions.get(0).enabled()
                    && reloadedCfg.subscriptions.get(1).id().equals("sub-b"),
                    "updated config values reloaded cleanly");

            ChickPkgConfig.update(dataDir, cfg -> Collections.reverse(cfg.subscriptions));
            String reordered = Files.readString(cfgFile);
            var rows = TomlCodec.asTableArray(TomlCodec.parse(reordered), "subscriptions");
            check(rows.size() == 2 && "sub-b".equals(rows.get(0).get("id")) && "sub-a".equals(rows.get(1).get("id"))
                    && "keep-sub-extra".equals(rows.get(1).get("sub_extra")) && reordered.contains("# Sub A comment"),
                    "reordered subscriptions retain comments and unknown keys by trimmed id");
            Map<String, Object> sub = Map.of("id", "sub-a");
            expectIOException("Duplicate", () -> TomlCodec.updateConfigDocument(null, Map.of(), Map.of(),
                    List.of(sub, Map.of("id", " sub-a "))));
            String duplicateRows = "[[subscriptions]]\nid = 'sub-a'\n[[subscriptions]]\nid = ' sub-a '\n";
            expectIOException("Duplicate", () -> TomlCodec.updateConfigDocument(duplicateRows, Map.of(), Map.of(),
                    List.of(sub)));

            // Removing all subscriptions leaves comments & unknown sections intact
            ChickPkgConfig.update(dataDir, cfg -> cfg.subscriptions.clear());
            String afterClear = Files.readString(cfgFile, StandardCharsets.UTF_8);
            check(!afterClear.contains("[[subscriptions]]") && afterClear.contains("# Global chick-pkg config header")
                    && afterClear.contains("feature_x = \"keep-section\""),
                    "clearing subscriptions keeps comments and unknown tables");

            for (String kubo : List.of("kubo = { rpc_url = \"\" }", "kubo.rpc_url = \"\"")) {
                Files.writeString(cfgFile, kubo + "\n");
                ChickPkgConfig.update(dataDir, cfg -> cfg.authTokenEnv = "CHICKPKG_TEST_TOKEN");
                check("CHICKPKG_TEST_TOKEN".equals(ChickPkgConfig.load(dataDir).authTokenEnv),
                        "config update roundtrip: " + kubo);
            }
            String beforeInvalid = Files.readString(cfgFile);
            var invalid = ChickPkgConfig.load(dataDir);
            invalid.authTokenEnv = "invalid variable";
            expectIOException("Invalid auth_token_env", () -> invalid.save(dataDir));
            invalid.authTokenEnv = " TRIMMED ";
            expectIOException("does not match", () -> invalid.save(dataDir));
            check(beforeInvalid.equals(Files.readString(cfgFile)), "invalid config saves preserve original");

            Map<String, Object> temporal = Map.of("day", LocalDate.of(2026, 12, 29),
                    "time", LocalTime.of(12, 30, 45), "local", LocalDateTime.parse("2026-12-29T12:30:45"),
                    "offset", OffsetDateTime.parse("2026-12-29T12:30:45+09:00"));
            check(TomlCodec.parse(TomlCodec.stringify(temporal)).equals(temporal), "temporal TOML values roundtrip");
            Files.writeString(cfgFile, TomlCodec.stringify(Map.of("custom", temporal)));
            ChickPkgConfig.update(dataDir, cfg -> cfg.debugLog = true);
            check(temporal.equals(TomlCodec.parse(Files.readString(cfgFile)).get("custom")),
                    "config save preserves unknown temporal fields");
            Map<String, Object> mixed = Map.of("items", List.of(Map.of("n", 1L), "text"));
            check(TomlCodec.parse(TomlCodec.stringify(mixed)).equals(mixed), "mixed arrays are not table arrays");

            // Syntax error in config.toml fails closed on load AND save (no silent overwrite)
            String brokenCfg = "[policy]\nseeding = [unclosed\n";
            Files.writeString(cfgFile, brokenCfg, StandardCharsets.UTF_8);
            expectThrows(IOException.class, "TomlJ.hasErrors() load fail-closed", () -> ChickPkgConfig.load(dataDir));
            expectThrows(IOException.class, "TomlJ.hasErrors() save fail-closed",
                    () -> new ChickPkgConfig().save(dataDir));
            check(brokenCfg.equals(Files.readString(cfgFile, StandardCharsets.UTF_8)),
                    "broken config.toml untouched");

            // 4. chick-pkg.toml lossless comment/blank-line/section preservation & fail-closed
            Path packDir = Files.createDirectories(root.resolve("pack"));
            Path metaFile = packDir.resolve(ChickPkgToml.FILE_NAME);
            for (String schema : List.of("1.9", "4294967297")) {
                String badSchema = "schema = " + schema + "\nid = 'my-pack'\n";
                expectIOException("Unsupported chick-pkg.toml schema", () -> ChickPkgToml.parse(badSchema));
                expectThrows(IOException.class, "invalid index schema", () -> ChickPkgIndex.parse(
                        "{\"schemaVersion\":" + schema + "}"));
                Files.writeString(metaFile, badSchema);
                expectIOException("Unsupported package schema", () -> PackagePublisher.writeMetadataToml(
                        packDir, "my-pack", "New Pack", "2026-12-29", List.of(), "", false));
                check(badSchema.equals(Files.readString(metaFile)), "unsupported metadata untouched");
            }
            for (String extra : List.of("", "note = 'stay'\n")) {
                Files.writeString(metaFile, "[meta]\nauthors = ['Old']\nevent = 'Past'\n" + extra);
                String original = Files.readString(metaFile);
                expectIOException("Unknown key: meta", () -> PackagePublisher.writeMetadataToml(
                        packDir, "my-pack", "New Pack", "2026-12-29", List.of(), "", false));
                check(Files.readString(metaFile).equals(original), "no implicit legacy metadata migration");
            }
            String commentedMeta = TomlCodec.updateTable("[meta] # keep\r\nevent = 'Past'\r\n",
                    Map.of(), List.of(List.of("meta", "event")));
            check(commentedMeta.contains("[meta] # keep") && commentedMeta.endsWith("\r\n"),
                    "preserve commented meta header and CRLF");
            String standalone = TomlCodec.updateTable("[meta]\n# keep\n\nevent = 'Past'\n",
                    Map.of(), List.of(List.of("meta", "event")));
            check(standalone.contains("[meta]") && standalone.contains("# keep"), "preserve standalone meta comment");
            String handEditedMeta = """
                    # Author package header
                    schema = 1 # schema comment

                    id = "my-pack"
                    name = "Old Pack"
                    version = "2026-1-1-r1"

                    # BGA overrides comment
                    [bga]
                    include = ["extra.png"]

                    [etc.custom_meta]
                    note = "preserve-me"
                    """;
            Files.writeString(metaFile, handEditedMeta, StandardCharsets.UTF_8);
            PackagePublisher.writeMetadataToml(packDir, "my-pack", "New Pack", "2026-12-29-r2",
                    List.of("Alice"), "Event 2026", true);
            String savedMeta = Files.readString(metaFile, StandardCharsets.UTF_8);
            check(savedMeta.contains("# Author package header"), "chick-pkg.toml top comment preserved");
            check(savedMeta.contains("# schema comment"), "chick-pkg.toml inline comment preserved");
            check(savedMeta.contains("# BGA overrides comment"), "chick-pkg.toml section comment preserved");
            check(savedMeta.contains("note = \"preserve-me\""), "chick-pkg.toml unknown section preserved");
            check(savedMeta.indexOf("version = \"2026-12-29-r2\"") < savedMeta.indexOf("[bga]"),
                    "chick-pkg.toml key ordering preserved");
            var parsedMeta = ChickPkgToml.parse(savedMeta);
            check("New Pack".equals(parsedMeta.name) && "2026-12-29-r2".equals(parsedMeta.version)
                    && parsedMeta.authors.equals(List.of("Alice")) && parsedMeta.bgaIncludeGlobs.equals(List.of("extra.png")),
                    "chick-pkg.toml updated fields parsed");

            String brokenMeta = "schema = 1\nid = \"unterminated\n";
            Files.writeString(metaFile, brokenMeta, StandardCharsets.UTF_8);
            expectThrows(IOException.class, "chick-pkg.toml parse fail-closed", () -> ChickPkgToml.parse(brokenMeta));
            expectThrows(IOException.class, "chick-pkg.toml write fail-closed",
                    () -> PackagePublisher.writeMetadataToml(packDir, "my-pack", "New", "2026-12-29-r2", List.of(), "", true));
            check(brokenMeta.equals(Files.readString(metaFile, StandardCharsets.UTF_8)),
                    "broken chick-pkg.toml untouched");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    // ---- Group 34: 2-tier TUF-lite key delegation ----

    private static void testTwoTierTufLiteDelegation() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-g34-");
        try {
            // 1. publisher key isolation & package key signing refusal
            Path data = Files.createDirectories(root.resolve("data"));
            Path game = Files.createDirectories(root.resolve("game"));
            Path pack = Files.createDirectories(root.resolve("pack"));
            Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME),
                    "schema = 1\nid = 'tuf-pack'\nname = 'TUF Pack'\nversion = '2026-12-29-r1'\n");
            Files.writeString(pack.resolve("song.bms"), "#TITLE TufTest\n");

            var pubKey = ChickPkgKeyStore.generateKey(data, "test happy test", KeyScope.publisher);
            var pkgKey = ChickPkgKeyStore.generateKey(data, "Pack IPNS Key 1", KeyScope.package_scope);
            var pkgKey2 = ChickPkgKeyStore.generateKey(data, "Pack IPNS Key 2", KeyScope.package_scope);
            var svc = new PackageService(data, game);

            expectIOException("Publisher keys are offline-only and cannot be imported to Kubo",
                    () -> ChickPkgKeyStore.toPkcs8Pem(pubKey));
            expectIOException("Publisher keys are offline-only and cannot be imported to Kubo",
                    () -> svc.importKeyToKubo(pubKey, null));
            expectIOException("Package signing requires an offline publisher key",
                    () -> LocalPackageSigner.signLocalPackage(pack, pkgKey));
            expectIOException("Package signing requires an offline publisher key",
                    () -> ChickPkgKeyStore.open(data).openSigner(pkgKey.keyId()));

            Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME),
                    "schema = 1\nid = 'tuf-pack'\nname = 'TUF Pack'\nversion = '2026-12-29-r1'\nkey_scope = 'package'\n");
            expectIOException("Package signing requires an offline publisher key",
                    () -> LocalPackageSigner.signLocalPackage(pack, pubKey));
            Files.writeString(pack.resolve(ChickPkgToml.FILE_NAME),
                    "schema = 1\nid = 'tuf-pack'\nname = 'TUF Pack'\nversion = '2026-12-29-r1'\n");

            // 2. Free-form displayName + immutable keyId + public meta separation + ACL + recovery code
            check(pubKey.keyId().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
                    && "test happy test".equals(pubKey.displayName())
                    && pubKey.kuboKeyName().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"),
                    "G34: free-form displayName with Kubo-safe immutable keyId: " + pubKey.keyId());
            Path pubSecretFile = data.resolve("keys").resolve(pubKey.keyId() + ".json");
            Path pubMetaFile = data.resolve("keys").resolve(pubKey.keyId() + ".meta.json");
            check(Files.isRegularFile(pubSecretFile) && Files.isRegularFile(pubMetaFile),
                    "G34: secret and public meta files created");
            String metaJsonText = Files.readString(pubMetaFile, StandardCharsets.UTF_8);
            check(!metaJsonText.contains("private_key_pkcs8") && !metaJsonText.contains(pubKey.privateKeyPkcs8B64()),
                    "G34: .meta.json contains zero private_key_pkcs8");
            if (Files.getFileStore(data).supportsFileAttributeView("posix")) {
                check(Files.getPosixFilePermissions(pubSecretFile).equals(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")),
                        "G34: POSIX 0600 on secret file");
            } else {
                var aclView = Files.getFileAttributeView(pubSecretFile,
                        java.nio.file.attribute.AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (aclView != null && aclView.getOwner() != null) {
                    var acl = aclView.getAcl();
                    check(acl.size() == 1 && acl.get(0).principal().equals(aclView.getOwner()),
                            "G34: Windows owner-only ACL on secret file");
                }
            }

            // listProfiles reads ONLY .meta.json and never touches private keys
            Path corruptData = Files.createDirectories(root.resolve("corrupt-data"));
            var corruptProfile = ChickPkgKeyStore.generateKey(corruptData, "Public Meta Test", KeyScope.publisher);
            Path corruptSecret = corruptData.resolve("keys").resolve(corruptProfile.keyId() + ".json");
            Files.writeString(corruptSecret,
                    Files.readString(corruptSecret).replace(corruptProfile.privateKeyPkcs8B64(), "CORRUPT_PRIVATE_KEY"),
                    StandardCharsets.UTF_8);
            var profilesWithCorruptSecret = ChickPkgKeyStore.listProfiles(corruptData);
            check(profilesWithCorruptSecret.size() == 1
                    && profilesWithCorruptSecret.get(0).keyId().equals(corruptProfile.keyId())
                    && "Public Meta Test".equals(profilesWithCorruptSecret.get(0).displayName()),
                    "G34: listProfiles succeeds without reading private key");
            expectThrows(IOException.class, "loadKey rejects corrupt private key",
                    () -> ChickPkgKeyStore.loadKey(corruptData, corruptProfile.keyId()));

            // renameProfile preserves immutable keyId, kuboKeyName, ipnsId, and signing key
            byte[] probeMsg = "rename-signing-continuity".getBytes(StandardCharsets.UTF_8);
            byte[] sigBeforeRename = ChickPkgKeyStore.sign(pubKey, probeMsg);
            var renamed = ChickPkgKeyStore.renameProfile(data, pubKey.keyId(), "Event Team 2026");
            check("Event Team 2026".equals(renamed.displayName())
                    && renamed.keyId().equals(pubKey.keyId())
                    && renamed.kuboKeyName().equals(pubKey.kuboKeyName())
                    && renamed.ipnsId().equals(pubKey.ipnsId()),
                    "G34: renameProfile keeps immutable keyId/kuboKeyName/ipnsId");
            var reloadedAfterRename = ChickPkgKeyStore.loadKey(data, pubKey.keyId());
            check(reloadedAfterRename.privateKeyPkcs8B64().equals(pubKey.privateKeyPkcs8B64())
                    && ChickPkgKeyStore.verify(Base64.getDecoder().decode(reloadedAfterRename.publicKeyB64()),
                    probeMsg, sigBeforeRename),
                    "G34: signing key unchanged across rename");

            // deleteProfile removes both .meta.json and .json
            var tempKey = ChickPkgKeyStore.generateKey(data, "Temp To Delete", KeyScope.publisher);
            Path tempSecret = data.resolve("keys").resolve(tempKey.keyId() + ".json");
            Path tempMeta = data.resolve("keys").resolve(tempKey.keyId() + ".meta.json");
            check(Files.exists(tempSecret) && Files.exists(tempMeta), "G34: temp key pair exists");
            ChickPkgKeyStore.deleteProfile(data, tempKey.keyId());
            check(Files.notExists(tempSecret) && Files.notExists(tempMeta),
                    "G34: deleteProfile removes both .json and .meta.json");

            // Recovery code export/import roundtrip & wrong passphrase rejection
            String recoveryCode = ChickPkgKeyStore.exportRecoveryCode(data, pubKey.keyId(), "correct-horse-99".toCharArray());
            check(recoveryCode.startsWith(ChickPkgKeyStore.RECOVERY_PREFIX), "G34: recovery code prefix");
            Path freshData = Files.createDirectories(root.resolve("fresh-data"));
            expectIOException("wrong passphrase", () -> ChickPkgKeyStore.importRecoveryCode(
                    freshData, recoveryCode, "wrong-passphrase".toCharArray()));
            var restored = ChickPkgKeyStore.importRecoveryCode(freshData, recoveryCode, "correct-horse-99".toCharArray());
            check(restored.ipnsId().equals(pubKey.ipnsId()) && "Event Team 2026".equals(restored.displayName())
                    && restored.keyScope() == KeyScope.publisher,
                    "G34: recovery code roundtrip preserves ipnsId and displayName");
            var restoredKey = ChickPkgKeyStore.loadKey(freshData, restored.keyId());
            check(ChickPkgKeyStore.verify(Base64.getDecoder().decode(restoredKey.publicKeyB64()),
                    probeMsg, ChickPkgKeyStore.sign(restoredKey, probeMsg)),
                    "G34: restored recovery key signs validly");

            // 3. chick-pkg-sig-v4 & delegated_ipns invariants (embedded in chick-pkg-index.json)
            var cidOnlyEnv = LocalPackageSigner.signLocalPackage(pack, data, reloadedAfterRename, 0L, "");
            var cidOnlySigObj = JsonCodec.asObject(JsonCodec.parseObject(
                    Files.readString(pack.resolve(ChickPkgIndex.FILE_NAME), StandardCharsets.UTF_8)), "signature");
            check(!cidOnlySigObj.containsKey("delegated_ipns")
                    && cidOnlyEnv.delegatedIpns().isEmpty()
                    && LocalPackageSigner.verifyLocalPackage(pack, pubKey.ipnsId()).valid(),
                    "G34: CID-only omits delegated_ipns and verifies OK");

            var delegatedEnv = LocalPackageSigner.signLocalPackage(pack, data, reloadedAfterRename, 0L, pkgKey.ipnsId());
            var delegatedSigObj = JsonCodec.asObject(JsonCodec.parseObject(
                    Files.readString(pack.resolve(ChickPkgIndex.FILE_NAME), StandardCharsets.UTF_8)), "signature");
            check(pkgKey.ipnsId().equals(delegatedSigObj.get("delegated_ipns"))
                    && LocalPackageSigner.verifyLocalPackage(pack, pubKey.ipnsId(), pkgKey.ipnsId()).valid(),
                    "G34: delegated_ipns embedded and verifies OK");

            expectIOException("Delegated IPNS must not equal publisher signer key",
                    () -> LocalPackageSigner.signLocalPackage(pack, data, reloadedAfterRename, 0L, pubKey.ipnsId()));
            Map<String, Object> selfDelMap = new LinkedHashMap<>(delegatedEnv.toMap());
            selfDelMap.put("delegated_ipns", pubKey.ipnsId());
            expectIOException("Delegated IPNS must not equal publisher signer key",
                    () -> ChickPkgWireV010Test.parseSignature(delegatedEnv, selfDelMap));

            Map<String, Object> tamperedMap = new LinkedHashMap<>(delegatedEnv.toMap());
            tamperedMap.put("delegated_ipns", pkgKey2.ipnsId());
            var tamperedEnv = ChickPkgWireV010Test.parseSignature(delegatedEnv, tamperedMap);
            var tamperedVerify = PackageSigner.verifyEnvelope(tamperedEnv, delegatedEnv.id(), delegatedEnv.version(),
                    delegatedEnv.packageKind(), KeyScope.publisher, delegatedEnv.filesDigest(),
                    delegatedEnv.chartsDigest(), delegatedEnv.sabun(), delegatedEnv.subpackages(),
                    pubKey.ipnsId(), pkgKey2.ipnsId());
            check(!tamperedVerify.valid() && tamperedVerify.reason().contains("Invalid Ed25519 signature"),
                    "G34: tampering delegated_ipns invalidates Ed25519 signature: " + tamperedVerify.reason());

            // 4 & 5. End-to-end publisher promotion, reuse, reconcile isolation, consumer 2-layer verification, hijack defense & CLI
            var attackerPub = ChickPkgKeyStore.generateKey(data, "Attacker Pub", KeyScope.publisher);
            var kuboKeys = new ConcurrentHashMap<String, String>();
            var ipnsBindings = new ConcurrentHashMap<String, String>();
            var cidFiles = new ConcurrentHashMap<String, Map<String, byte[]>>();
            var kuboPins = new ConcurrentHashMap<String, String>();
            var kuboMfs = new ConcurrentHashMap<String, String>();
            var cidSeq = new AtomicInteger(0);
            var nextUploadSourceDir = new AtomicReference<>(pack);

            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v0/", ex -> {
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
                List<String> args = q.getOrDefault("arg", List.of());
                String arg = args.isEmpty() ? null : args.get(0);
                switch (op) {
                    case "id" -> sendText(ex, 200, "{\"ID\":\"PeerG34\"}");
                    case "version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\"}");
                    case "diag/healthy" -> sendText(ex, 200, "ok");
                    case "add" -> {
                        ex.getRequestBody().readAllBytes();
                        String cid = "b" + String.valueOf((char) ('g' + cidSeq.getAndIncrement())).repeat(58);
                        Map<String, byte[]> snapshot = new LinkedHashMap<>();
                        Path src = nextUploadSourceDir.get();
                        try (var walk = Files.walk(src)) {
                            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                                String rel = src.relativize(p).toString().replace('\\', '/');
                                snapshot.put(rel, Files.readAllBytes(p));
                            }
                        }
                        cidFiles.put(cid, snapshot);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Name", "", "Hash", cid)));
                    }
                    case "pin/ls" -> {
                        if (arg == null) {
                            Map<String, Object> all = new LinkedHashMap<>();
                            kuboPins.forEach((k, v) -> all.put(k, Map.of("Type", v)));
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", all)));
                        } else if (kuboPins.containsKey(arg)) {
                            sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(arg, Map.of("Type", kuboPins.get(arg))))));
                        } else {
                            sendText(ex, 500, "not pinned");
                        }
                    }
                    case "pin/add" -> {
                        String type = "false".equals(first(q, "recursive")) ? "direct" : "recursive";
                        kuboPins.put(arg, type);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(arg))));
                    }
                    case "pin/rm" -> { kuboPins.remove(arg); sendText(ex, 200, JsonCodec.stringify(Map.of("Pins", List.of(arg)))); }
                    case "files/stat" -> {
                        String h = arg == null ? null : kuboMfs.get(arg);
                        if (h == null) sendText(ex, 500, "file does not exist");
                        else sendText(ex, 200, JsonCodec.stringify(Map.of("Hash", h)));
                    }
                    case "files/mkdir" -> sendText(ex, 200, "{}");
                    case "files/rm" -> { kuboMfs.remove(arg); sendText(ex, 200, "{}"); }
                    case "files/cp" -> {
                        kuboMfs.put(args.get(1), args.get(0).substring("/ipfs/".length()));
                        sendText(ex, 200, "{}");
                    }
                    case "key/list" -> {
                        List<Map<String, Object>> list = new ArrayList<>();
                        kuboKeys.forEach((n, id) -> list.add(Map.of("Name", n, "Id", id)));
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", list)));
                    }
                    case "key/import" -> {
                        ex.getRequestBody().readAllBytes();
                        String keyName = first(q, "arg");
                        String id = ChickPkgKeyStore.loadProfileMeta(data, keyName).ipnsId();
                        kuboKeys.put(keyName, id);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Name", keyName, "Id", id)));
                    }
                    case "name/publish" -> {
                        String keyName = first(q, "key");
                        String val = first(q, "arg");
                        String id = kuboKeys.get(keyName);
                        if (id == null) { sendText(ex, 500, "unknown key"); return; }
                        ipnsBindings.put(id, val);
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Name", id, "Value", val)));
                    }
                    case "name/resolve" -> {
                        String target = first(q, "arg");
                        if (target != null && target.startsWith("/ipns/")) target = target.substring(6);
                        String val = target == null ? null : ipnsBindings.get(target);
                        if (val == null) sendText(ex, 500, "could not resolve name");
                        else sendText(ex, 200, JsonCodec.stringify(Map.of("Path", val)));
                    }
                    case "ls" -> {
                        Map<String, byte[]> files = arg == null ? null : cidFiles.get(arg);
                        if (files == null) { sendText(ex, 500, "not found"); return; }
                        List<Map<String, Object>> links = new ArrayList<>();
                        for (var e : files.entrySet()) {
                            links.add(Map.of("Name", e.getKey(), "Hash", arg, "Type", 2, "Size", e.getValue().length));
                        }
                        sendText(ex, 200, JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links", links)))));
                    }
                    case "cat" -> {
                        int slash = arg == null ? -1 : arg.indexOf('/');
                        if (slash <= 0) { sendText(ex, 404, "bad path"); return; }
                        String c = arg.substring(0, slash);
                        String rel = arg.substring(slash + 1);
                        Map<String, byte[]> files = cidFiles.get(c);
                        byte[] bytes = files == null ? null : files.get(rel);
                        if (bytes == null) { sendText(ex, 404, "missing"); return; }
                        ex.sendResponseHeaders(200, bytes.length);
                        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
                    }
                    default -> sendText(ex, 404, "");
                }
            });
            server.start();
            try {
                String ep = "http://127.0.0.1:" + server.getAddress().getPort();
                var pubCfg = new ChickPkgConfig();
                pubCfg.kuboEndpoint = ep;
                pubCfg.save(data);

                // 5a. CID-only publish with offline publisher key -> ipnsId="", reconcile has NO DRIFT_KEY & NO IPNS_PENDING
                var cidOnlyPub = PackagePublisher.publish(data, game, pack, pubKey.keyId(), null,
                        true, false, null, null, null, null, null, false);
                var recAfterCid = ChickPkgConfig.State.load(data).published.get("tuf-pack");
                check(cidOnlyPub.ipnsId().isEmpty() && !cidOnlyPub.ipnsPublished() && recAfterCid.ipnsId.isEmpty()
                        && pubKey.ipnsId().equals(recAfterCid.signerIpnsId),
                        "G34: CID-only publish leaves ipnsId empty");
                var reconCidOnly = svc.reconcile("tuf-pack", false, null);
                pubCfg.save(freshData);
                var reconPubOnlyStore = new PackageService(freshData, game).reconcile(null, false, null);
                check(reconPubOnlyStore.keyDrifts().isEmpty()
                        && reconCidOnly.keyDetails().stream().noneMatch(d -> d.contains(pubKey.kuboKeyName()))
                        && !reconCidOnly.published().get(0).drifts().contains(PackageService.DriftKind.DRIFT_KEY)
                        && !reconCidOnly.published().get(0).drifts().contains(PackageService.DriftKind.IPNS_PENDING),
                        "G34: reconcile ignores offline publisher key and does not flag IPNS_PENDING for CID-only");

                // 5b. Promote CID-only -> IPNS with package key WITHOUT --allow-republish-change
                var promoted = PackagePublisher.publish(data, game, pack, pubKey.keyId(), pkgKey.keyId(),
                        true, true, null, null, null, null, null, false);
                check(promoted.ipnsPublished() && pkgKey.ipnsId().equals(promoted.ipnsId())
                        && pubKey.ipnsId().equals(promoted.signerIpnsId())
                        && kuboKeys.containsKey(pkgKey.kuboKeyName())
                        && !kuboKeys.containsKey(pubKey.kuboKeyName()),
                        "G34: CID-only promoted to IPNS without --allow-republish-change; only package key imported");
                var promotedEnv = ChickPkgIndex.parse(Files.readString(pack.resolve(ChickPkgIndex.FILE_NAME))).signature();
                check(pkgKey.ipnsId().equals(promotedEnv.delegatedIpns()), "G34: promoted signature embeds delegated_ipns");

                // 5c. Re-publish with same publisher + same package key + unchanged files -> reuses signature
                long signedAtBefore = promotedEnv.signedAtEpochMs();
                var reused = PackagePublisher.publish(data, game, pack, pubKey.keyId(), pkgKey.keyId(),
                        true, true, null, null, null, null, null, false);
                var reusedEnv = ChickPkgIndex.parse(Files.readString(pack.resolve(ChickPkgIndex.FILE_NAME))).signature();
                check(reusedEnv.signedAtEpochMs() == signedAtBefore && reused.ipnsPublished(),
                        "G34: unchanged republish reuses existing signature");

                // 5d. Switching to a different package key without --allow-republish-change -> rejected
                expectIOException("--allow-republish-change",
                        () -> PackagePublisher.publish(data, game, pack, pubKey.keyId(), pkgKey2.keyId(),
                                true, true, null, null, null, null, null, false));

                // 5e. publishIpnsOnly with publisher key -> rejected; with package key -> succeeds
                expectIOException("IPNS publishing requires a package key",
                        () -> PackagePublisher.publishIpnsOnly(data, game, "tuf-pack", reused.cid(),
                                pubKey.keyId(), null, null, null, null));
                String ipnsOnlyOut = PackagePublisher.publishIpnsOnly(data, game, "tuf-pack", reused.cid(),
                        pkgKey.keyId(), null, null, null, null);
                check(pkgKey.ipnsId().equals(ipnsOnlyOut), "G34: publishIpnsOnly succeeds with package key");

                // 4. Consumer 2-layer verification & hijack defense
                Path consumerData = Files.createDirectories(root.resolve("consumer-data"));
                Path consumerGame = Files.createDirectories(root.resolve("consumer-game"));
                var consumerCfg = new ChickPkgConfig();
                consumerCfg.kuboEndpoint = ep;
                consumerCfg.subscriptions.add(new ChickPkgConfig.Subscription(
                        "tuf-pack", "TUF Pack", "ipns://" + pkgKey.ipnsId(), true,
                        ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install));
                consumerCfg.save(consumerData);
                var consumerSvc = new PackageService(consumerData, consumerGame);
                consumerSvc.syncSubscriptions("tuf-pack", null, null);

                var cRec = ChickPkgConfig.State.load(consumerData).packages.get("tuf-pack");
                check(pubKey.ipnsId().equals(cRec.trustedIpnsId) && !pkgKey.ipnsId().equals(cRec.trustedIpnsId),
                        "G34: consumer pins publisher key as trustedIpnsId (NOT package key)");
                check(consumerSvc.verifyOffline("tuf-pack", PackageService.OfflineVerifyMode.FULL).status()
                        == PackageService.OfflineVerifyStatus.PASS,
                        "G34: verifyOffline FULL PASS");
                check(consumerSvc.verifyOffline("tuf-pack", PackageService.OfflineVerifyMode.INSTALLED_ONLY).status()
                        == PackageService.OfflineVerifyStatus.PASS,
                        "G34: verifyOffline INSTALLED_ONLY PASS");

                // Hijack Case A: compromised package IPNS points to valid pack signed by DIFFERENT publisher key (even with matching delegated_ipns)
                Path hijackADir = Files.createDirectories(root.resolve("hijack-a"));
                Files.writeString(hijackADir.resolve(ChickPkgToml.FILE_NAME),
                        "schema = 1\nid = 'tuf-pack'\nname = 'TUF Pack'\nversion = '2026-12-29-r2'\n");
                Files.writeString(hijackADir.resolve("song.bms"), "#TITLE HijackA\n");
                var scanA = BgaClassifier.scanLocalPackage(hijackADir, data);
                Files.writeString(hijackADir.resolve(ChickPkgIndex.FILE_NAME), ChickPkgIndex.fromScan(scanA, hijackADir).toJson());
                LocalPackageSigner.signLocalPackage(hijackADir, data, attackerPub, cRec.signedAtEpochMs + 10, pkgKey.ipnsId());
                String hijackACid = "b" + "x".repeat(58);
                Map<String, byte[]> hijackAFiles = new LinkedHashMap<>();
                for (String f : List.of(ChickPkgToml.FILE_NAME, "song.bms", ChickPkgIndex.FILE_NAME)) {
                    hijackAFiles.put(f, Files.readAllBytes(hijackADir.resolve(f)));
                }
                cidFiles.put(hijackACid, hijackAFiles);
                ipnsBindings.put(pkgKey.ipnsId(), "/ipfs/" + hijackACid);
                expectIOException("Signer key changed from previously trusted IPNS ID",
                        () -> consumerSvc.syncSubscriptions("tuf-pack", null, null));

                // Hijack Case B1: compromised package IPNS points to pack signed by SAME publisher with DIFFERENT delegated_ipns
                Path hijackBDir = Files.createDirectories(root.resolve("hijack-b"));
                Files.writeString(hijackBDir.resolve(ChickPkgToml.FILE_NAME),
                        "schema = 1\nid = 'tuf-pack'\nname = 'TUF Pack'\nversion = '2026-12-29-r3'\n");
                Files.writeString(hijackBDir.resolve("song.bms"), "#TITLE HijackB\n");
                var scanB = BgaClassifier.scanLocalPackage(hijackBDir, data);
                Files.writeString(hijackBDir.resolve(ChickPkgIndex.FILE_NAME), ChickPkgIndex.fromScan(scanB, hijackBDir).toJson());
                LocalPackageSigner.signLocalPackage(hijackBDir, data, reloadedAfterRename, cRec.signedAtEpochMs + 20, pkgKey2.ipnsId());
                String hijackBCid = "b" + "y".repeat(58);
                Map<String, byte[]> hijackBFiles = new LinkedHashMap<>();
                for (String f : List.of(ChickPkgToml.FILE_NAME, "song.bms", ChickPkgIndex.FILE_NAME)) {
                    hijackBFiles.put(f, Files.readAllBytes(hijackBDir.resolve(f)));
                }
                cidFiles.put(hijackBCid, hijackBFiles);
                ipnsBindings.put(pkgKey.ipnsId(), "/ipfs/" + hijackBCid);
                expectIOException("Delegated IPNS mismatch",
                        () -> consumerSvc.syncSubscriptions("tuf-pack", null, null));

                // Hijack Case B2: compromised package IPNS points to pack signed by SAME publisher with EMPTY delegated_ipns
                LocalPackageSigner.signLocalPackage(hijackBDir, data, reloadedAfterRename, cRec.signedAtEpochMs + 30, "");
                String hijackB2Cid = "b" + "z".repeat(58);
                Map<String, byte[]> hijackB2Files = new LinkedHashMap<>();
                for (String f : List.of(ChickPkgToml.FILE_NAME, "song.bms", ChickPkgIndex.FILE_NAME)) {
                    hijackB2Files.put(f, Files.readAllBytes(hijackBDir.resolve(f)));
                }
                cidFiles.put(hijackB2Cid, hijackB2Files);
                ipnsBindings.put(pkgKey.ipnsId(), "/ipfs/" + hijackB2Cid);
                expectIOException("Delegated IPNS mismatch",
                        () -> consumerSvc.syncSubscriptions("tuf-pack", null, null));

                // 5f. CLI end-to-end tests: key-gen, key-list, key-rename, key-delete, key-import-kubo refusal, sign, publish
                Path cliData = Files.createDirectories(root.resolve("cli-data"));
                Path cliPack = Files.createDirectories(root.resolve("cli-pack"));
                Files.writeString(cliPack.resolve(ChickPkgToml.FILE_NAME),
                        "schema = 1\nid = 'cli-tuf'\nname = 'CLI TUF'\nversion = '2026-12-29-r1'\n");
                Files.writeString(cliPack.resolve("chart.bms"), "#TITLE CliTuf\n");
                pubCfg.save(cliData);
                nextUploadSourceDir.set(cliPack);

                var cliPubGen = JsonCodec.parseObject(cli(cliData, 0, "key-gen", "--name", "test happy test"));
                String cliPubId = JsonCodec.asString(cliPubGen, "key_id");
                check(Boolean.TRUE.equals(cliPubGen.get("ok"))
                        && "test happy test".equals(cliPubGen.get("display_name"))
                        && "publisher".equals(cliPubGen.get("key_scope"))
                        && cliPubId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"),
                        "G34 CLI: key-gen free-form displayName");
                var cliPkgGen = JsonCodec.parseObject(cli(cliData, 0, "key-gen", "--name", "CLI Pkg IPNS", "--scope", "package"));
                String cliPkgId = JsonCodec.asString(cliPkgGen, "key_id");
                String cliPkgIpns = JsonCodec.asString(cliPkgGen, "ipns_id");
                kuboKeys.put(cliPkgId, cliPkgIpns);

                var cliListed = JsonCodec.parseObject(cli(cliData, 0, "key-list"));
                check(JsonCodec.asList(cliListed, "keys").size() == 2, "G34 CLI: key-list returns both profiles");

                var cliRenamed = JsonCodec.parseObject(cli(cliData, 0, "key-rename", "--id", cliPubId, "--name", "Renamed CLI Pub"));
                check(Boolean.TRUE.equals(cliRenamed.get("ok"))
                        && "Renamed CLI Pub".equals(JsonCodec.asObject(cliRenamed, "key").get("display_name"))
                        && cliPubId.equals(JsonCodec.asObject(cliRenamed, "key").get("key_id")),
                        "G34 CLI: key-rename preserves key_id");

                var cliTempGen = JsonCodec.parseObject(cli(cliData, 0, "key-gen", "--name", "Temp CLI Delete"));
                String cliTempId = JsonCodec.asString(cliTempGen, "key_id");
                var cliDeleted = JsonCodec.parseObject(cli(cliData, 0, "key-delete", "--id", cliTempId));
                check(Boolean.TRUE.equals(cliDeleted.get("ok")) && cliTempId.equals(cliDeleted.get("id"))
                        && JsonCodec.asList(JsonCodec.parseObject(cli(cliData, 0, "key-list")), "keys").size() == 2,
                        "G34 CLI: key-delete removes profile");

                var cliImportRefused = JsonCodec.parseObject(cli(cliData, 1, "key-import-kubo", "--name", cliPubId));
                check(Boolean.FALSE.equals(cliImportRefused.get("ok"))
                        && String.valueOf(cliImportRefused.get("error")).contains("offline-only"),
                        "G34 CLI: key-import-kubo rejects publisher key");

                var cliSigned = JsonCodec.parseObject(cli(cliData, 0, "sign", "--dir", cliPack.toString(),
                        "--key", cliPubId, "--ipns-key", cliPkgId));
                check(Boolean.TRUE.equals(cliSigned.get("ok"))
                        && cliPkgIpns.equals(cliSigned.get("delegated_ipns"))
                        && "SIGNED".equals(cliSigned.get("authoring_state")),
                        "G34 CLI: sign --key <pub> --ipns-key <pkg>");

                var cliPublished = JsonCodec.parseObject(cli(cliData, 0, "publish", "--dir", cliPack.toString(),
                        "--key", cliPubId, "--ipns", "--ipns-key", cliPkgId));
                check(Boolean.TRUE.equals(cliPublished.get("ok"))
                        && Boolean.TRUE.equals(cliPublished.get("ipnsPublished"))
                        && cliPkgIpns.equals(cliPublished.get("ipnsId"))
                        && cliPubGen.get("ipns_id").equals(cliPublished.get("signerIpnsId")),
                        "G34 CLI: publish --key <pub> --ipns --ipns-key <pkg>");
            } finally {
                server.stop(0);
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testKuboIoWalPerfAndPosixCaseRename() throws Exception {
        // 1. Bounded sendRaw / sendRawCancellable (Content-Length cap, chunked cap, idle stall)
        //    + early Content-Length rejection in catToFile / catBytes + shared watchdog close safety
        byte[] samplePayload = new byte[4096];
        Arrays.fill(samplePayload, (byte) 'A');
        String sampleSha = sha256(new String(samplePayload, StandardCharsets.UTF_8));
        AtomicBoolean catStallHit = new AtomicBoolean(false);

        HttpServer kuboServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        kuboServer.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "chickpkg-g40-http");
            t.setDaemon(true);
            return t;
        }));
        kuboServer.createContext("/api/v0/", ex -> {
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
            switch (path) {
                case "/api/v0/version" -> {
                    long oversized = KuboClient.MAX_CONTROL_RESPONSE_BYTES + 1024L;
                    ex.sendResponseHeaders(200, oversized);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write("{\"Version\":\"0.43.1\"}".getBytes(StandardCharsets.UTF_8));
                    } catch (IOException ignored) {}
                }
                case "/api/v0/id" -> {
                    // Chunked response exceeding MAX_CONTROL_RESPONSE_BYTES
                    ex.sendResponseHeaders(200, 0);
                    byte[] chunk = new byte[64 * 1024];
                    Arrays.fill(chunk, (byte) ' ');
                    long sent = 0;
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write('{');
                        while (sent <= KuboClient.MAX_CONTROL_RESPONSE_BYTES + 64 * 1024L) {
                            os.write(chunk);
                            sent += chunk.length;
                        }
                    } catch (IOException ignored) {}
                }
                case "/api/v0/ls" -> {
                    // Stalls past streamIdleTimeout on sendRawCancellable
                    ex.sendResponseHeaders(200, 0);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write('{');
                        os.flush();
                        Thread.sleep(1500);
                    } catch (IOException | InterruptedException ignored) {}
                }
                case "/api/v0/cat" -> {
                    String arg = first(q, "arg");
                    if (arg != null && arg.contains("stall")) {
                        catStallHit.set(true);
                        ex.sendResponseHeaders(200, 0);
                        try (OutputStream os = ex.getResponseBody()) {
                            os.write("part".getBytes(StandardCharsets.UTF_8));
                            os.flush();
                            Thread.sleep(1500);
                        } catch (IOException | InterruptedException ignored) {}
                        return;
                    }
                    ex.sendResponseHeaders(200, samplePayload.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(samplePayload);
                    } catch (IOException ignored) {}
                }
                default -> sendText(ex, 404, "Not Found");
            }
        });
        kuboServer.start();
        Path tmp = Files.createTempDirectory("chickpkg-g40-");
        try {
            URI ep = URI.create("http://127.0.0.1:" + kuboServer.getAddress().getPort());
            try (KuboClient client = new KuboClient(ep, "", Duration.ofSeconds(5), Duration.ofMillis(300))) {
                expectIOException("exceeds limit", client::version);
                expectIOException("exceeds limit", client::tryPeerId);
                expectIOException("stalled", () -> client.listDir(ROOT_CID, false, new KuboClient.CancellationToken()));

                // Early Content-Length rejection must not create parent dirs or partial files
                Path oversizedOut = tmp.resolve("no-dir-1/over.bin");
                expectIOException("exceeds maximum", () -> client.catToFile(
                        ROOT_CID + "/ok.bin", oversizedOut, 100, null, null, null, null, false));
                check(Files.notExists(oversizedOut) && Files.notExists(oversizedOut.getParent()),
                        "G40: oversized Content-Length creates no partial file");

                Path mismatchOut = tmp.resolve("no-dir-2/mismatch.bin");
                expectIOException("Size mismatch", () -> client.catToFile(
                        ROOT_CID + "/ok.bin", mismatchOut, 8192, 2048L, null, null, null, false));
                check(Files.notExists(mismatchOut) && Files.notExists(mismatchOut.getParent()),
                        "G40: mismatched Content-Length creates no partial file");

                expectIOException("exceeds limit", () -> client.catBytes(ROOT_CID + "/ok.bin", 100, null));
                byte[] okBytes = client.catBytes(ROOT_CID + "/ok.bin", 8192, null);
                check(Arrays.equals(samplePayload, okBytes), "G40: catBytes pre-sized read exact");

                Path nonDurableOut = tmp.resolve("staged/ok.bin");
                KuboClient.CatResult nonDurableRes = client.catToFile(
                        ROOT_CID + "/ok.bin", nonDurableOut, 8192, (long) samplePayload.length, sampleSha, null, null, false);
                check(nonDurableRes.bytes() == samplePayload.length && sampleSha.equals(nonDurableRes.sha256()),
                        "G40: catToFile(durable=false) verified");
            }

            // Shared watchdog: closing multiple clients must not spawn extra threads or break sibling clients
            for (int i = 0; i < 8; i++) {
                try (KuboClient transientClient = new KuboClient(ep, "", Duration.ofSeconds(2), Duration.ofMillis(250))) {
                    transientClient.catBytes(ROOT_CID + "/ok.bin", 8192, null);
                }
            }
            KuboClient siblingA = new KuboClient(ep, "", Duration.ofSeconds(2), Duration.ofMillis(250));
            KuboClient siblingB = new KuboClient(ep, "", Duration.ofSeconds(2), Duration.ofMillis(250));
            siblingA.close();
            try (siblingB) {
                byte[] fromB = siblingB.catBytes(ROOT_CID + "/ok.bin", 8192, null);
                check(Arrays.equals(samplePayload, fromB), "G40: sibling client works after closing another");
                catStallHit.set(false);
                expectIOException("stalled", () -> siblingB.catBytes(ROOT_CID + "/stall", 8192, null));
                check(catStallHit.get(), "G40: shared watchdog still enforces idle stall on sibling client");
            }
            long watchdogThreads = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> "chickpkg-kubo-watchdog".equals(t.getName()) && t.isAlive())
                    .count();
            check(watchdogThreads == 1L, "G40: single shared watchdog thread, got=" + watchdogThreads);

            // 2. WalUpdater deferred staging fsync, unconditional BACKUP_OLD journal, Stage 2 mutation check, .orig, legacy MD5 reuse
            String cid1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
            String cid2 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
            String cid3 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7llz";
            String aV1 = "#TITLE A1\n";
            String bV1 = "#TITLE B1\n";
            String bV2 = "#TITLE B2-updated\n";
            String cV2 = "#TITLE C2-new\n";
            HttpServer walServer = startContentServer(Map.of(
                    cid1 + "/s/a.bms", aV1,
                    cid1 + "/s/b.bms", bV1,
                    cid2 + "/s/a.bms", aV1,
                    cid2 + "/s/b.bms", bV2,
                    cid2 + "/s/c.bms", cV2,
                    cid3 + "/s/caserename.bms", aV1
            ));
            try (KuboClient kubo = new KuboClient(URI.create("http://127.0.0.1:" + walServer.getAddress().getPort()), "")) {
                Path dataDir = tmp.resolve("wal-data");
                Path ipfsRoot = tmp.resolve("wal-ipfs");
                ChickPkgConfig.State st = new ChickPkgConfig.State();
                ChickPkgConfig.State.PackageRecord rec = new ChickPkgConfig.State.PackageRecord();
                rec.id = "g40-pack";
                rec.name = "G40Pack";
                rec.address = cid1;

                ChickPkgManifest m1 = new ChickPkgManifest(1, "g40-pack", "G40Pack", "1", "", List.of(),
                        Map.of(
                                "s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", aV1.length(), sha256(aV1), ChickPkgManifest.Category.CHART, false),
                                "s/b.bms", new ChickPkgManifest.FileEntry("s/b.bms", bV1.length(), sha256(bV1), ChickPkgManifest.Category.CHART, false)
                        ), List.of());
                WalUpdater wal = new WalUpdater(dataDir, ipfsRoot, kubo);
                var plan1 = ThreeWayDiff.compute(rec.files, m1.files, ipfsRoot.resolve("G40Pack"), true, true);
                wal.apply(st, rec, cid1, m1, plan1, false, true, null, null);
                check(aV1.equals(Files.readString(ipfsRoot.resolve("G40Pack/s/a.bms"))), "G40 WAL: v1 a.bms installed");
                check(bV1.equals(Files.readString(ipfsRoot.resolve("G40Pack/s/b.bms"))), "G40 WAL: v1 b.bms installed");

                // Stage 2 mid-staging modification detection
                ChickPkgManifest m2 = new ChickPkgManifest(1, "g40-pack", "G40Pack", "2", "", List.of(),
                        Map.of(
                                "s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", aV1.length(), sha256(aV1), ChickPkgManifest.Category.CHART, false),
                                "s/b.bms", new ChickPkgManifest.FileEntry("s/b.bms", bV2.length(), sha256(bV2), ChickPkgManifest.Category.CHART, false),
                                "s/c.bms", new ChickPkgManifest.FileEntry("s/c.bms", cV2.length(), sha256(cV2), ChickPkgManifest.Category.CHART, false)
                        ), List.of());
                var plan2 = ThreeWayDiff.compute(rec.files, m2.files, ipfsRoot.resolve("G40Pack"), true, true);
                expectIOException("Local file changed during staging", () -> wal.apply(st, rec, cid2, m2, plan2,
                        ChickPkgConfig.Seeding.none, true, null, null, payloadDir ->
                                Files.writeString(ipfsRoot.resolve("G40Pack/s/b.bms"), "mutated-mid-staging")));
                check(wal.recoverIfNeeded(), "G40 WAL: recover after Stage 2 mutation");
                // Restore pristine b.bms
                Files.writeString(ipfsRoot.resolve("G40Pack/s/b.bms"), bV1);

                // Crash at BACKUP_OLD and MOVED_NEW hooks both fire and roll back cleanly
                List<WalUpdater.Stage> seenStages = new ArrayList<>();
                WalUpdater failAtBackup = new WalUpdater(dataDir, ipfsRoot, kubo, next -> {
                    seenStages.add(next);
                    if (next == WalUpdater.Stage.BACKUP_OLD) throw new IOException("fault at BACKUP_OLD");
                });
                expectIOException("fault at BACKUP_OLD", () -> failAtBackup.apply(st, rec, cid2, m2, plan2, false, true, null, null));
                check(seenStages.equals(List.of(WalUpdater.Stage.BACKUP_OLD)), "G40 WAL: BACKUP_OLD hook invoked");
                check(wal.recoverIfNeeded() && bV1.equals(Files.readString(ipfsRoot.resolve("G40Pack/s/b.bms"))),
                        "G40 WAL: recovery after BACKUP_OLD fault");

                seenStages.clear();
                WalUpdater failAtMoved = new WalUpdater(dataDir, ipfsRoot, kubo, next -> {
                    seenStages.add(next);
                    if (next == WalUpdater.Stage.MOVED_NEW) throw new IOException("fault at MOVED_NEW");
                });
                expectIOException("fault at MOVED_NEW", () -> failAtMoved.apply(st, rec, cid2, m2, plan2, false, true, null, null));
                check(seenStages.equals(List.of(WalUpdater.Stage.BACKUP_OLD, WalUpdater.Stage.MOVED_NEW)),
                        "G40 WAL: both BACKUP_OLD and MOVED_NEW hooks invoked");
                Map<String, Object> backupJournal = JsonCodec.parseObject(Files.readString(wal.journalFile()));
                check("BACKUP_OLD".equals(backupJournal.get("stage")) && "G40Pack".equals(backupJournal.get("packageName")),
                        "G40 WAL: unconditional BACKUP_OLD journal persisted with packageName");
                check(wal.recoverIfNeeded() && Files.notExists(ipfsRoot.resolve("G40Pack/s/c.bms"))
                        && bV1.equals(Files.readString(ipfsRoot.resolve("G40Pack/s/b.bms"))),
                        "G40 WAL: recovery after MOVED_NEW fault");

                // Legacy chart MD5 reuse: inject sentinel MD5 for unchanged s/a.bms
                rec.chartHashIndex.entrySet().removeIf(e -> e.getKey().startsWith("md5:") && "s/a.bms".equals(e.getValue()));
                rec.chartHashIndex.put("md5:sentinel-reused-md5", "s/a.bms");
                st.save(dataDir);
                wal.apply(st, rec, cid2, m2, plan2, false, true, null, null);
                check("s/a.bms".equals(rec.chartHashIndex.get("md5:sentinel-reused-md5")),
                        "G40 WAL: unchanged legacy chart MD5 reused");
                check("s/b.bms".equals(rec.chartHashIndex.get("md5:" + md5(bV2))),
                        "G40 WAL: updated legacy chart MD5 recomputed");
                check("s/c.bms".equals(rec.chartHashIndex.get("md5:" + md5(cV2))),
                        "G40 WAL: new legacy chart MD5 computed");

                // COMMITTED journal overlays CLEANUP_PENDING cleanly in State.load and recovers to INSTALLED
                Files.createDirectories(ipfsRoot.resolve(".staging-G40Pack/payload"));
                Files.writeString(wal.journalFile(), JsonCodec.stringifyPretty(Map.of(
                        "schemaVersion", 3,
                        "stage", "COMMITTED",
                        "pending", "CLEANUP_PENDING",
                        "ipfsRoot", ipfsRoot.toAbsolutePath().normalize().toString(),
                        "packageId", "g40-pack",
                        "packageName", "G40Pack",
                        "targetCid", cid2,
                        "backups", List.of(),
                        "createdTargets", List.of()
                )));
                check(ChickPkgConfig.State.load(dataDir).packages.get("g40-pack").lifecycle
                        == ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING, "G40 WAL: COMMITTED overlays CLEANUP_PENDING");
                check(wal.recoverIfNeeded() && Files.notExists(wal.journalFile())
                        && Files.notExists(ipfsRoot.resolve(".staging-G40Pack")), "G40 WAL: COMMITTED recovery cleans up");
                check(ChickPkgConfig.State.load(dataDir).packages.get("g40-pack").lifecycle
                        == ChickPkgConfig.PackageLifecycle.INSTALLED, "G40 WAL: lifecycle restored to INSTALLED");

                // 3. ThreeWayDiff lazy hashing (BGA exclusion, size mismatch, unknown size fallback)
                Path diffDir = Files.createDirectories(tmp.resolve("lazy-diff"));
                Files.createDirectories(diffDir.resolve("s"));
                Files.writeString(diffDir.resolve("s/untracked-bga.mp4"), "local-bga-bytes");
                Files.writeString(diffDir.resolve("s/managed-bga.mp4"), "edited-bga-different-size");
                Files.writeString(diffDir.resolve("s/unknown-size.bms"), aV1);
                Map<String, ChickPkgConfig.State.ManagedFile> lazyPrev = new LinkedHashMap<>();
                lazyPrev.put("s/managed-bga.mp4", new ChickPkgConfig.State.ManagedFile(
                        sha256("orig"), 4, ChickPkgManifest.Category.BGA, false));
                lazyPrev.put("s/unknown-size.bms", new ChickPkgConfig.State.ManagedFile(
                        sha256(aV1), -1, ChickPkgManifest.Category.CHART, false));
                Map<String, ChickPkgManifest.FileEntry> lazyNext = new LinkedHashMap<>();
                lazyNext.put("s/untracked-bga.mp4", new ChickPkgManifest.FileEntry(
                        "s/untracked-bga.mp4", 10, sha256("remote-bga"), ChickPkgManifest.Category.BGA, false));
                lazyNext.put("s/managed-bga.mp4", new ChickPkgManifest.FileEntry(
                        "s/managed-bga.mp4", 4, sha256("orig"), ChickPkgManifest.Category.BGA, false));
                lazyNext.put("s/unknown-size.bms", new ChickPkgManifest.FileEntry(
                        "s/unknown-size.bms", -1, sha256(aV1), ChickPkgManifest.Category.CHART, false));
                var lazyPlan = ThreeWayDiff.compute(lazyPrev, lazyNext, diffDir, false, true);
                Map<String, ThreeWayDiff.ActionKind> lazyByPath = new HashMap<>();
                for (var a : lazyPlan.actions()) lazyByPath.put(a.path(), a.kind());
                check(lazyByPath.get("s/untracked-bga.mp4") == ThreeWayDiff.ActionKind.SKIP_PRESERVED_CONFLICT,
                        "G40 diff: excluded untracked BGA kept");
                check(lazyByPath.get("s/managed-bga.mp4") == ThreeWayDiff.ActionKind.SKIP_PRESERVED_CONFLICT,
                        "G40 diff: size-mismatched managed BGA kept");
                check(!lazyByPath.containsKey("s/unknown-size.bms"),
                        "G40 diff: unknown fileSize (<0) falls back to SHA-256 and skips unchanged file");

                // 4. POSIX case-only renames (pristine, H1==H2 edited, H1!=H2 edited, disabled BGA, WalUpdater apply)
                Path caseDir = Files.createDirectories(ipfsRoot.resolve("CasePack"));
                Files.createDirectories(caseDir.resolve("s"));
                Files.writeString(caseDir.resolve("s/CaseRename.bms"), aV1);
                boolean caseSensitiveFs = !Files.exists(caseDir.resolve("s/caserename.bms"), LinkOption.NOFOLLOW_LINKS);
                String userEdit = "#TITLE local-user-edit\n";
                Files.writeString(caseDir.resolve("s/EditedSame.bms"), userEdit);
                Files.writeString(caseDir.resolve("s/EditedDiff.bms"), userEdit);
                Files.writeString(caseDir.resolve("s/Video.mp4"), "bga-v1");

                Map<String, ChickPkgConfig.State.ManagedFile> casePrev = new LinkedHashMap<>();
                casePrev.put("s/CaseRename.bms", new ChickPkgConfig.State.ManagedFile(sha256(aV1), aV1.length(), ChickPkgManifest.Category.CHART, false));
                casePrev.put("s/EditedSame.bms", new ChickPkgConfig.State.ManagedFile(sha256(aV1), aV1.length(), ChickPkgManifest.Category.CHART, false));
                casePrev.put("s/EditedDiff.bms", new ChickPkgConfig.State.ManagedFile(sha256(aV1), aV1.length(), ChickPkgManifest.Category.CHART, true));
                casePrev.put("s/Video.mp4", new ChickPkgConfig.State.ManagedFile(sha256("bga-v1"), 6, ChickPkgManifest.Category.BGA, false));

                Map<String, ChickPkgManifest.FileEntry> caseNext = new LinkedHashMap<>();
                caseNext.put("s/caserename.bms", new ChickPkgManifest.FileEntry("s/caserename.bms", aV1.length(), sha256(aV1), ChickPkgManifest.Category.CHART, false));
                caseNext.put("s/editedsame.bms", new ChickPkgManifest.FileEntry("s/editedsame.bms", aV1.length(), sha256(aV1), ChickPkgManifest.Category.CHART, false));
                caseNext.put("s/editeddiff.bms", new ChickPkgManifest.FileEntry("s/editeddiff.bms", bV2.length(), sha256(bV2), ChickPkgManifest.Category.CHART, true));
                caseNext.put("s/video.mp4", new ChickPkgManifest.FileEntry("s/video.mp4", 6, sha256("bga-v1"), ChickPkgManifest.Category.BGA, false));

                var casePlan = ThreeWayDiff.compute(casePrev, caseNext, caseDir, false, true);
                Map<String, ThreeWayDiff.ActionKind> caseByPath = new HashMap<>();
                for (var a : casePlan.actions()) caseByPath.put(a.path(), a.kind());
                if (caseSensitiveFs) {
                    check(caseByPath.get("s/caserename.bms") == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE,
                            "G40 POSIX: pristine case-only rename downloads new casing");
                    check(caseByPath.get("s/CaseRename.bms") == ThreeWayDiff.ActionKind.DELETE_MANAGED,
                            "G40 POSIX: pristine case-only rename deletes old casing");
                    check(caseByPath.get("s/editedsame.bms") == ThreeWayDiff.ActionKind.KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT,
                            "G40 POSIX: H1==H2 edited case-only rename keeps local edit");
                    check(caseByPath.get("s/EditedSame.bms") == ThreeWayDiff.ActionKind.KEEP_MODIFIED_ON_REMOVAL,
                            "G40 POSIX: H1==H2 edited old casing preserved on removal");
                    check(caseByPath.get("s/editeddiff.bms") == ThreeWayDiff.ActionKind.SKIP_PRESERVED_CONFLICT,
                            "G40 POSIX: H1!=H2 edited preserve=true skipped");
                    check(caseByPath.get("s/EditedDiff.bms") == ThreeWayDiff.ActionKind.KEEP_MODIFIED_ON_REMOVAL,
                            "G40 POSIX: H1!=H2 edited old casing preserved on removal");
                    check(caseByPath.get("s/video.mp4") == ThreeWayDiff.ActionKind.SKIP_EXCLUDED_BGA,
                            "G40 POSIX: disabled BGA case-only rename skips new casing");
                    check(caseByPath.get("s/Video.mp4") == ThreeWayDiff.ActionKind.DELETE_MANAGED,
                            "G40 POSIX: disabled BGA case-only rename deletes pristine old casing");

                    // Apply via WalUpdater and verify on-disk result
                    ChickPkgConfig.State.PackageRecord caseRec = new ChickPkgConfig.State.PackageRecord();
                    caseRec.id = "case-pack";
                    caseRec.name = "CasePack";
                    caseRec.address = cid3;
                    caseRec.files.putAll(casePrev);
                    st.packages.put(caseRec.id, caseRec);
                    st.save(dataDir);
                    ChickPkgManifest caseManifest = new ChickPkgManifest(1, "case-pack", "CasePack", "2", "", List.of(), caseNext, List.of());
                    wal.apply(st, caseRec, cid3, caseManifest, casePlan, false, false, null, null);
                    check(Files.isRegularFile(caseDir.resolve("s/caserename.bms"), LinkOption.NOFOLLOW_LINKS)
                            && aV1.equals(Files.readString(caseDir.resolve("s/caserename.bms"))),
                            "G40 POSIX apply: new casing installed");
                    check(Files.notExists(caseDir.resolve("s/CaseRename.bms"), LinkOption.NOFOLLOW_LINKS),
                            "G40 POSIX apply: pristine old casing removed");
                    check(Files.isRegularFile(caseDir.resolve("s/EditedSame.bms"), LinkOption.NOFOLLOW_LINKS)
                            && userEdit.equals(Files.readString(caseDir.resolve("s/EditedSame.bms")))
                            && Files.notExists(caseDir.resolve("s/editedsame.bms"), LinkOption.NOFOLLOW_LINKS),
                            "G40 POSIX apply: edited old casing preserved without duplicate");
                    check(Files.notExists(caseDir.resolve("s/Video.mp4"), LinkOption.NOFOLLOW_LINKS),
                            "G40 POSIX apply: disabled pristine BGA old casing removed");
                }
            } finally {
                walServer.stop(0);
            }
        } finally {
            kuboServer.stop(0);
            WalUpdater.deleteTree(tmp);
        }
    }
}
