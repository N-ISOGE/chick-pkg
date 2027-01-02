package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.pkg.ChickPkgConfig.State;
import chickpkg.rpc.StdioDaemon;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static chickpkg.ChickPkgTestSuite.*;

final class ChickPkgWave1bTest {
    private static final String ROOT = "b" + "a".repeat(58);
    private static final String DIR = "b" + "b".repeat(58);
    private static final String SUB = "b" + "c".repeat(58);
    private static final String SONG = "b" + "d".repeat(58);
    private static final String META = "schema=1\nid='pack'\nname='Pack'\nversion='2026-1-1'\n";
    private static final String CHART = "#TITLE Test\n";

    static void runAll() throws Exception {
        testPathSafetyHardening();
        testChickPkgTomlSubpackageHardening();
        testStdioDaemonNonObjectParams();
        testWalStage2AndAppendRecovery();
        testUpgradeCompatibilityRegressions();
        testAuthorConsumerOperatorE2E();
        testUnixFsAddParamsAndCidValidation();
        Path root = Files.createTempDirectory("chickpkg-ownership-");
        try {
            ipnsK51FailClosed(root.resolve("ipns"));
            mfsOverlapGuard(root.resolve("mfs"));
            reconcileLock2PeerPinChange(root.resolve("audit"));
            legacyPathPinProtection(root.resolve("legacy"));
            testJournalValidation(root.resolve("journal"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testPathSafetyHardening() throws Exception {
        expectThrows(IOException.class, "null segment", () -> PathSafety.validateSegment(null, "null"));
        expectThrows(IOException.class, "forward slash in segment", () -> PathSafety.validateSegment("a/b", "a/b"));
        expectThrows(IOException.class, "backslash in segment", () -> PathSafety.validateSegment("a\\b", "a\\b"));
        expectThrows(IOException.class, "DEL 0x7F in segment", () -> PathSafety.validateSegment("bad\u007Fname", "del"));
        expectThrows(IOException.class, "DEL 0x7F in relative path", () -> PathSafety.normalizeRelativePath("song/bad\u007F.bms"));

        PathSafety.validateSegment(".staging-my-pack", ".staging-my-pack");

        Path root = Files.createTempDirectory("chickpkg-pathsafety-");
        try {
            Path trustedRoot = Files.createDirectory(root.resolve("ipfs"));
            Path outside = Files.createDirectory(root.resolve("outside"));
            Path staged = PathSafety.validateContainedChildDir(trustedRoot, ".staging-my-pack");
            check(staged.equals(trustedRoot.toAbsolutePath().normalize().resolve(".staging-my-pack")),
                    "dot-prefixed staging dir accepted");
            expectThrows(IOException.class, "multi-segment forward slash child",
                    () -> PathSafety.validateContainedChildDir(trustedRoot, "a/b"));
            expectThrows(IOException.class, "multi-segment backslash child",
                    () -> PathSafety.validateContainedChildDir(trustedRoot, "a\\b"));
            expectThrows(IOException.class, "null child dir",
                    () -> PathSafety.validateContainedChildDir(trustedRoot, null));
            expectThrows(IOException.class, "DEL child dir",
                    () -> PathSafety.validateContainedChildDir(trustedRoot, "pack\u007F"));

            boolean symlinkCreated = false;
            try {
                Files.createSymbolicLink(trustedRoot.resolve("symdir"), outside);
                symlinkCreated = true;
            } catch (UnsupportedOperationException | IOException ignored) {
                // Environments without symlink privilege still enforce segment/parent containment above.
            }
            if (symlinkCreated) {
                expectThrows(IOException.class, "symlink escape via multi-segment child",
                        () -> PathSafety.validateContainedChildDir(trustedRoot, "symdir/newchild"));
                expectThrows(IOException.class, "direct symlink child",
                        () -> PathSafety.validateContainedChildDir(trustedRoot, "symdir"));
            }
        } finally {
            WalUpdater.deleteTree(root);
        }

        // File-vs-directory prefix collisions in both orders
        expectThrows(IOException.class, "file before dir collision",
                () -> PathSafety.checkCaseCollisions(List.of("song", "Song/chart.bms")));
        expectThrows(IOException.class, "dir before file collision",
                () -> PathSafety.checkCaseCollisions(List.of("Song/chart.bms", "song")));
        expectThrows(IOException.class, "nested file before dir collision",
                () -> PathSafety.checkCaseCollisions(List.of("a/b", "A/B/chart.bms")));
        expectThrows(IOException.class, "nested dir before file collision",
                () -> PathSafety.checkCaseCollisions(List.of("A/B/chart.bms", "a/b")));

        // Case-variant ancestor directory segments at root and nested depths
        expectThrows(IOException.class, "root dir case collision",
                () -> PathSafety.checkCaseCollisions(List.of("Song/chart.bms", "song/bga.mp4")));
        expectThrows(IOException.class, "nested dir case collision",
                () -> PathSafety.checkCaseCollisions(List.of("pack/Sub/chart.bms", "pack/sub/bga.mp4")));

        // Valid sibling files sharing identically cased parent directories
        PathSafety.checkCaseCollisions(List.of(
                "Song/chart.bms",
                "Song/bga.mp4",
                "Song/sub/a.wav",
                "Song/sub/b.wav"
        ));
    }

    private static void testChickPkgTomlSubpackageHardening() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-toml-sub-");
        try {
            Path dataDir = Files.createDirectory(root.resolve("data"));
            var key1 = ChickPkgKeyStore.generateKey(dataDir, "SubKey1", KeyScope.package_scope, "c1");
            var key2 = ChickPkgKeyStore.generateKey(dataDir, "SubKey2", KeyScope.publisher, null);
            String base = "schema = 1\nid = 'parent'\n";

            // Pipe and DEL (0x7F) rejected with field label
            expectIOException("subpackage ipns", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\nipns = 'k51bad|value'\n"));
            expectIOException("subpackage ipns", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\nipns = \"" + key1.ipnsId() + "\\u007F\"\n"));
            expectIOException("subpackage public_key", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\npublic_key = 'abc|def'\n"));
            expectIOException("subpackage public_key", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\npublic_key = \"" + key1.publicKeyB64() + "\\u007F\"\n"));

            // Malformed k51 strings rejected via canonical rawPublicKeyFromIpnsId
            for (String badIpns : List.of("k51UPPER", "k51short", "k51" + "0".repeat(59), "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi")) {
                expectThrows(IOException.class, "malformed k51: " + badIpns, () -> ChickPkgToml.parse(base
                        + "[[subpackages]]\nid = 'c1'\nipns = '" + badIpns + "'\n"));
            }

            ChickPkgToml delegated = ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\nipns = '" + key1.ipnsId() + "'\npublic_key = '" + key2.publicKeyB64() + "'\n");
            check(!key1.publicKeyB64().equals(key2.publicKeyB64())
                    && delegated.subpackages.get(0).ipns().equals(key1.ipnsId())
                    && delegated.subpackages.get(0).publicKey().equals(key2.publicKeyB64()),
                    "distinct IPNS pointer and signing key accepted");
            for (String bad : List.of("bad!", "AQID")) {
                expectThrows(IOException.class, "invalid signing key", () -> ChickPkgToml.parse(base
                        + "[[subpackages]]\nid='child'\npublic_key='" + bad + "'\n"));
            }
            ChickPkgToml matched = ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\nipns = '" + key1.ipnsId() + "'\npublic_key = '" + key1.publicKeyB64() + "'\n");
            check(matched.subpackages.size() == 1
                    && matched.subpackages.get(0).ipns().equals(key1.ipnsId())
                    && matched.subpackages.get(0).publicKey().equals(key1.publicKeyB64()),
                    "matching ipns and public_key accepted");

            // Reserved metadata paths rejected
            for (String reserved : List.of("chick-pkg.toml", "CHICK-PKG-SIG.JSON", "chick-pkg-index.json", "chick-pkg.sig.json", "chick-pkg.toml/sub")) {
                expectThrows(IOException.class, "reserved subpackage path: " + reserved, () -> ChickPkgToml.parse(base
                        + "[[subpackages]]\nid = 'c1'\npath = '" + reserved + "'\n"));
            }

            // Nested overlapping paths rejected in both orders (case-insensitive)
            expectThrows(IOException.class, "nested overlap parent then child", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\npath = 'packs/a'\n"
                    + "[[subpackages]]\nid = 'c2'\npath = 'packs/a/b'\n"));
            expectThrows(IOException.class, "nested overlap child then parent", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\npath = 'packs/a/b'\n"
                    + "[[subpackages]]\nid = 'c2'\npath = 'packs/a'\n"));
            expectThrows(IOException.class, "nested overlap case-insensitive", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\npath = 'Packs/A'\n"
                    + "[[subpackages]]\nid = 'c2'\npath = 'packs/a/b'\n"));
            expectThrows(IOException.class, "exact duplicate case-insensitive", () -> ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\npath = 'Packs/A'\n"
                    + "[[subpackages]]\nid = 'c2'\npath = 'packs/a'\n"));

            // Sibling prefixes without '/' boundary remain valid, and unresolved subpackages remain valid
            ChickPkgToml siblings = ChickPkgToml.parse(base
                    + "[[subpackages]]\nid = 'c1'\npath = 'packs/a'\n"
                    + "[[subpackages]]\nid = 'c2'\npath = 'packs/ab'\n");
            check(siblings.subpackages.size() == 2 && siblings.hasUnresolvedSubpackages(),
                    "sibling prefixes and unresolved subpackages accepted");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testStdioDaemonNonObjectParams() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-rpc-params-");
        Path dataDir = root.resolve("data");
        Path gameDir = root.resolve("game");
        Files.createDirectories(gameDir.resolve("ipfs"));
        ChickPkgConfig cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = "http://127.0.0.1:1";
        cfg.save(dataDir);

        try {
            StringBuilder input = new StringBuilder();
            long id = 0;
            for (String method : List.of("initialize", "pack.syncNow", "pack.reconcile", "ipfs.healthCheck",
                    "ipfs.pinControl", "chart.resolve", "download", "$/cancelRequest", "shutdown")) {
                for (String invalid : List.of("null", "[]", "\"text\"", "123", "false")) {
                    input.append("{\"jsonrpc\":\"2.0\",\"id\":").append(++id)
                            .append(",\"method\":\"").append(method).append("\",\"params\":").append(invalid).append("}\n");
                }
            }
            for (String invalid : List.of("null", "1.0", "1e0", "\"1\"", "true", "4294967297", "9223372036854775808")) {
                input.append("{\"jsonrpc\":\"2.0\",\"id\":").append(++id)
                        .append(",\"method\":\"initialize\",\"params\":{\"protocolVersion\":").append(invalid).append("}}\n");
            }
            input.append("""
                    {"jsonrpc":"2.0","method":"pack.syncNow","params":null}
                    {"jsonrpc":"2.0","method":"shutdown","params":[]}
                    {"jsonrpc":"2.0","id":101,"method":"initialize"}
                    {"jsonrpc":"2.0","id":102,"method":"initialize","params":{"protocolVersion":1}}
                    {"jsonrpc":"2.0","id":103,"method":"shutdown","params":{}}
                    """);
            var output = new ByteArrayOutputStream();
            var daemon = new StdioDaemon(dataDir, gameDir,
                    new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)), output,
                    new PrintStream(OutputStream.nullOutputStream()));
            daemon.run();
            Map<Long, Map<String, Object>> responses = new HashMap<>();
            for (String line : output.toString(StandardCharsets.UTF_8).lines().toList()) {
                var msg = JsonCodec.parseObject(line);
                Long requestId = JsonCodec.asLong(msg, "id");
                check(requestId != null && responses.put(requestId, msg) == null, "unique response, silent notifications");
            }
            check(responses.size() == id + 3, "response count");
            for (long i = 1; i <= id; i++) {
                var error = JsonCodec.asObject(responses.get(i), "error");
                check(Long.valueOf(-32602L).equals(JsonCodec.asLong(error, "code")), "invalid params for request " + i);
            }
            for (long i = 101; i <= 103; i++) check(responses.get(i).containsKey("result"), "valid request " + i);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }


    private static void testWalStage2AndAppendRecovery() throws Exception {
        String cidV1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidV2 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
        String contentV1 = "#TITLE v1\n";
        String userEditedV1 = "#TITLE user-edited\n";
        String contentV2 = "#TITLE v2\n";
        String newFileV2 = "#TITLE new-upstream\n";
        String localAppeared = "#TITLE local-appeared\n";

        String appendExtraContent = "#TITLE AppendExtra\n";
        String nestedContent = "nested";
        String appendIndexJson = new ChickPkgIndex(1, "append-extra", "2026-01-01-r1",
                List.of(new ChickPkgIndex.ChartEntry("extra.bms", md5(appendExtraContent), sha256(appendExtraContent), List.of())),
                List.of(
                        new ChickPkgIndex.FileEntry("extra.bms", appendExtraContent.length(), sha256(appendExtraContent),
                                ChickPkgManifest.Category.CHART, false),
                        new ChickPkgIndex.FileEntry("sub/nested.txt", nestedContent.length(), sha256(nestedContent),
                                ChickPkgManifest.Category.OTHER, false)
                )).toJson();

        HttpServer server = startContentServer(Map.of(
                cidV1 + "/s/a.bms", contentV1,
                cidV2 + "/s/a.bms", contentV2,
                cidV2 + "/s/new.bms", newFileV2,
                ROOT_CID + "/" + ChickPkgIndex.FILE_NAME, appendIndexJson,
                ROOT_CID + "/extra.bms", appendExtraContent,
                ROOT_CID + "/sub/nested.txt", nestedContent
        ), Map.of(
                ROOT_CID, List.of(
                        Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", ROOT_CID, "Type", 2),
                        Map.of("Name", "extra.bms", "Hash", ROOT_CID, "Type", 2),
                        Map.of("Name", "sub", "Hash", cidV2, "Type", 1)
                ),
                cidV2, List.of(
                        Map.of("Name", "nested.txt", "Hash", cidV2, "Type", 2)
                )
        ));
        Path root = Files.createTempDirectory("chickpkg-wal-stage2-append-");
        try (KuboClient kubo = new KuboClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "")) {
            // 1. DOWNLOAD_NEW Stage 2 TOCTOU guard + no stray .orig before TOCTOU checks pass
            Path dataDir = root.resolve("data-wal");
            Path ipfsRoot = root.resolve("ipfs-wal");
            ChickPkgConfig.State state = new ChickPkgConfig.State();
            ChickPkgConfig.State.PackageRecord rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = "p1";
            rec.name = "PackOne";
            rec.address = cidV1;
            ChickPkgManifest m1 = new ChickPkgManifest(1, "p1", "PackOne", "1", "", List.of(),
                    Map.of("s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", contentV1.length(), sha256(contentV1),
                            ChickPkgManifest.Category.CHART, false)),
                    List.of());
            WalUpdater normalUpdater = new WalUpdater(dataDir, ipfsRoot, kubo);
            ThreeWayDiff.DiffPlan p1 = ThreeWayDiff.compute(rec.files, m1.files, ipfsRoot.resolve("PackOne"), true, true);
            normalUpdater.apply(state, rec, cidV1, m1, p1, ChickPkgConfig.Seeding.none, true, null, null);

            // Modify s/a.bms locally so v2 plans BACKUP_ORIG_AND_UPDATE for s/a.bms and DOWNLOAD_NEW for s/new.bms.
            Path packDir = ipfsRoot.resolve("PackOne");
            Files.writeString(packDir.resolve("s/a.bms"), userEditedV1);
            ChickPkgManifest m2 = new ChickPkgManifest(1, "p1", "PackOne", "2", "", List.of(),
                    Map.of(
                            "s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", contentV2.length(), sha256(contentV2),
                                    ChickPkgManifest.Category.CHART, false),
                            "s/new.bms", new ChickPkgManifest.FileEntry("s/new.bms", newFileV2.length(), sha256(newFileV2),
                                    ChickPkgManifest.Category.CHART, false)
                    ),
                    List.of());
            ThreeWayDiff.DiffPlan p2 = ThreeWayDiff.compute(rec.files, m2.files, packDir, true, true);

            // Simulate a local file appearing at DOWNLOAD_NEW path during Stage 1 staging.
            expectIOException("Local file appeared during staging", () -> normalUpdater.apply(
                    state, rec, cidV2, m2, p2, ChickPkgConfig.Seeding.none, true, null, null,
                    payloadDir -> Files.writeString(packDir.resolve("s/new.bms"), localAppeared)));
            check(localAppeared.equals(Files.readString(packDir.resolve("s/new.bms"))),
                    "DOWNLOAD_NEW TOCTOU guard preserves local file");
            check(Files.notExists(packDir.resolve("s/a.bms.orig")),
                    "TOCTOU failure aborts before writing .orig backup");
            check(normalUpdater.recoverIfNeeded(), "recovery cleans STAGING journal after TOCTOU failure");
            check(localAppeared.equals(Files.readString(packDir.resolve("s/new.bms"))),
                    "recovery leaves appeared local file untouched");
            Files.delete(packDir.resolve("s/new.bms"));

            // 2. BACKUP_ORIG_AND_UPDATE tracks .orig in plannedCreatedRels and cleans it up on rollback
            WalUpdater crashBeforeMoved = new WalUpdater(dataDir, ipfsRoot, kubo, next -> {
                if (next == WalUpdater.Stage.MOVED_NEW) throw new IOException("Crash after BACKUP_OLD .orig copy");
            });
            ThreeWayDiff.DiffPlan p2Retry = ThreeWayDiff.compute(rec.files, m2.files, packDir, true, true);
            expectThrows(IOException.class, "crash after BACKUP_OLD",
                    () -> crashBeforeMoved.apply(state, rec, cidV2, m2, p2Retry, ChickPkgConfig.Seeding.none, true, null, null));
            check(Files.isRegularFile(packDir.resolve("s/a.bms.orig")), ".orig written in Stage 2");
            var journalJson = JsonCodec.parseObject(Files.readString(normalUpdater.journalFile()));
            check("BACKUP_OLD".equals(journalJson.get("stage")), "persisted BACKUP_OLD before moving staged files");
            check(JsonCodec.asList(journalJson, "createdTargets").contains("s/a.bms.orig"),
                    ".orig tracked in journal createdTargets");
            check(normalUpdater.recoverIfNeeded(), "Stage 2 rollback ran");
            check(Files.notExists(packDir.resolve("s/a.bms.orig")), "Stage 2 rollback deleted .orig copy");
            check(userEditedV1.equals(Files.readString(packDir.resolve("s/a.bms"))),
                    "Stage 2 rollback preserved user-edited file");

            // Also verify crash right before COMMITTED cleans up .orig and restores file + state
            WalUpdater crashBeforeCommit = new WalUpdater(dataDir, ipfsRoot, kubo, next -> {
                if (next == WalUpdater.Stage.COMMITTED) throw new IOException("Crash before COMMITTED");
            });
            ThreeWayDiff.DiffPlan p2CommitCrash = ThreeWayDiff.compute(rec.files, m2.files, packDir, true, true);
            expectThrows(IOException.class, "crash before COMMITTED",
                    () -> crashBeforeCommit.apply(state, rec, cidV2, m2, p2CommitCrash, ChickPkgConfig.Seeding.none, true, null, null));
            WalFaultInjectionHelper.assertLockedRollback(dataDir, ipfsRoot, kubo, packDir.resolve("s/new.bms"));
            check(normalUpdater.recoverIfNeeded(), "Stage 3 rollback ran");
            check(Files.notExists(packDir.resolve("s/a.bms.orig")), "Stage 3 rollback deleted .orig copy");
            check(Files.notExists(packDir.resolve("s/new.bms")), "Stage 3 rollback deleted new file");
            check(userEditedV1.equals(Files.readString(packDir.resolve("s/a.bms"))),
                    "Stage 3 rollback restored user-edited file");

            // Clean commit preserves .orig backup as expected
            ChickPkgConfig.State cleanState = ChickPkgConfig.State.load(dataDir);
            ChickPkgConfig.State.PackageRecord cleanRec = cleanState.packages.get("p1");
            ThreeWayDiff.DiffPlan p2Clean = ThreeWayDiff.compute(cleanRec.files, m2.files, packDir, true, true);
            WalFaultInjectionHelper.assertLockedCleanupAndResume(dataDir, ipfsRoot, kubo, cleanState, cleanRec,
                    cidV2, m2, p2Clean, normalUpdater, packDir.resolve("s/a.bms"), contentV2);
            check(contentV2.equals(Files.readString(packDir.resolve("s/a.bms"))), "clean commit updated s/a.bms");
            check(userEditedV1.equals(Files.readString(packDir.resolve("s/a.bms.orig"))),
                    "clean commit keeps .orig backup");

            // 3. ChartDownloadService.managedPaths skips blank and invalid legacy names
            Path appendRoot = root.resolve("append-legacy");
            Path appendData = appendRoot.resolve("data");
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.preserveOrig = true;
            cfg.save(appendData);
            Path appendIpfsRoot = cfg.resolveIpfsRoot(appendRoot);
            Path base = Files.createDirectories(appendIpfsRoot.resolve("base"));
            Files.writeString(base.resolve("parent.bms"), "parent");

            var appendState = new ChickPkgConfig.State();
            var baseRec = new ChickPkgConfig.State.PackageRecord();
            baseRec.id = baseRec.name = "base";
            baseRec.chartHashIndex.put("md5:" + md5("parent"), "parent.bms");
            baseRec.files.put("parent.bms", new ChickPkgConfig.State.ManagedFile(
                    sha256("parent"), 6, ChickPkgManifest.Category.CHART, false, ChickPkgConfig.FileState.MANAGED));
            appendState.packages.put(baseRec.id, baseRec);

            var blankLegacy = new ChickPkgConfig.State.PackageRecord();
            blankLegacy.id = "legacy-blank";
            blankLegacy.name = "   ";
            blankLegacy.files.put("x.bms", new ChickPkgConfig.State.ManagedFile(
                    sha256("x"), 1, ChickPkgManifest.Category.CHART, false, ChickPkgConfig.FileState.MANAGED));
            appendState.packages.put(blankLegacy.id, blankLegacy);

            var invalidLegacy = new ChickPkgConfig.State.PackageRecord();
            invalidLegacy.id = "legacy-bad";
            invalidLegacy.name = "../escape";
            invalidLegacy.files.put("y.bms", new ChickPkgConfig.State.ManagedFile(
                    sha256("y"), 1, ChickPkgManifest.Category.CHART, false, ChickPkgConfig.FileState.MANAGED));
            appendState.packages.put(invalidLegacy.id, invalidLegacy);
            appendState.save(appendData);

            new PackageService(appendData, appendRoot).downloadByRequest(
                    sha256("#TITLE AppendExtra\n"), null, null, ROOT_CID, List.of(md5("parent")), null, null);
            check("#TITLE AppendExtra\n".equals(Files.readString(base.resolve("extra.bms"))),
                    "appendIpfs succeeds despite blank/invalid legacy package names");
            check("nested".equals(Files.readString(base.resolve("sub/nested.txt"))),
                    "appendIpfs created nested file");
            check(Files.notExists(appendData.resolve("tx.journal")),
                    "appendIpfs cleans up tx.journal after commit");

            WalFaultInjectionHelper.assertAppendSecondMoveRollback(base, base.resolve("extra.bms"),
                    "#TITLE AppendExtra\n", base.resolve("sub/nested.txt"), "nested");

            // 4. appendIpfs WAL crash recovery: restore .orig, remove partial files/empty dirs, clean .staging-diff-*
            Path recoverData = root.resolve("append-recover-data");
            Path recoverIpfs = Files.createDirectories(root.resolve("append-recover-ipfs"));
            Path recoverBase = Files.createDirectories(recoverIpfs.resolve("base"));
            Path partialDir = Files.createDirectories(recoverBase.resolve("newdir/nested"));
            Path partialFile = Files.writeString(partialDir.resolve("partial.bms"), "partial");
            Path collideTarget = Files.writeString(recoverBase.resolve("collide.bms"), "new-diff-content");
            Path collideOrig = Files.writeString(recoverBase.resolve("collide.bms.orig"), "original-content");
            Path leakedStaging = Files.createDirectories(recoverIpfs.resolve(".staging-diff-leaked99"));
            Files.writeString(leakedStaging.resolve("leftover.bms"), "staged");

            Map<String, Object> appendJournal = new LinkedHashMap<>();
            appendJournal.put("schemaVersion", 3);
            appendJournal.put("kind", "append");
            appendJournal.put("packageName", "base");
            appendJournal.put("stage", "MOVED_NEW");
            appendJournal.put("pending", "RECOVERY_PENDING");
            appendJournal.put("ipfsRoot", recoverIpfs.toAbsolutePath().normalize().toString());
            appendJournal.put("stagingDir", ".staging-diff-leaked99");
            appendJournal.put("createdTargets", List.of("base/newdir/nested/partial.bms"));
            appendJournal.put("createdDirs", List.of("base/newdir", "base/newdir/nested"));
            appendJournal.put("origBackups", List.of(Map.of(
                    "target", "base/collide.bms",
                    "backup", "base/collide.bms.orig"
            )));
            Files.createDirectories(recoverData);
            Path recoverJournalFile = recoverData.resolve("tx.journal");
            Files.writeString(recoverJournalFile, JsonCodec.stringifyPretty(appendJournal));

            WalUpdater appendUpdater = new WalUpdater(recoverData, recoverIpfs, null);
            check(appendUpdater.recoverIfNeeded(), "append crash recovery ran");
            check("original-content".equals(Files.readString(collideTarget)),
                    "append recovery restored .orig backup");
            check(Files.notExists(collideOrig), "append recovery removed .orig backup after restore");
            check(Files.notExists(partialFile), "append recovery deleted partial diff file");
            check(Files.notExists(recoverBase.resolve("newdir")),
                    "append recovery deleted empty created directories");
            check(Files.notExists(leakedStaging), "append recovery deleted leaked .staging-diff-* dir");
            check(Files.notExists(recoverJournalFile), "append recovery removed tx.journal");

            // 5. appendIpfs COMMITTED journal cleanup preserves committed files and removes staging + journal
            Path committedStaging = Files.createDirectories(recoverIpfs.resolve(".staging-diff-done1"));
            Files.writeString(committedStaging.resolve("tmp.bms"), "tmp");
            Path committedFile = Files.writeString(recoverBase.resolve("keep.bms"), "keep");
            appendJournal.put("stage", "COMMITTED");
            appendJournal.put("pending", "CLEANUP_PENDING");
            appendJournal.put("stagingDir", ".staging-diff-done1");
            appendJournal.put("createdTargets", List.of("base/keep.bms"));
            appendJournal.put("createdDirs", List.of());
            appendJournal.put("origBackups", List.of());
            Files.writeString(recoverJournalFile, JsonCodec.stringifyPretty(appendJournal));
            check(appendUpdater.recoverIfNeeded(), "COMMITTED append cleanup ran");
            check("keep".equals(Files.readString(committedFile)), "COMMITTED cleanup preserves committed file");
            check(Files.notExists(committedStaging) && Files.notExists(recoverJournalFile),
                    "COMMITTED cleanup removes staging dir and journal");

            // 6. Blocked append recovery retains tx.journal and succeeds idempotently once unblocked
            Path blockedStaging = Files.createDirectories(recoverIpfs.resolve(".staging-diff-retry1"));
            Path blockedTarget = Files.createDirectory(recoverBase.resolve("blocked-as-dir"));
            appendJournal.put("stage", "MOVED_NEW");
            appendJournal.put("pending", "RECOVERY_PENDING");
            appendJournal.put("stagingDir", ".staging-diff-retry1");
            appendJournal.put("createdTargets", List.of("base/blocked-as-dir"));
            Files.writeString(recoverJournalFile, JsonCodec.stringifyPretty(appendJournal));
            expectIOException("Refusing to delete directory", appendUpdater::recoverIfNeeded);
            check(Files.isRegularFile(recoverJournalFile) && Files.isDirectory(blockedStaging),
                    "failed append recovery retains tx.journal and staging dir");
            Files.delete(blockedTarget);
            Files.writeString(blockedTarget, "now-a-file");
            check(appendUpdater.recoverIfNeeded(), "retry append recovery succeeds idempotently");
            check(Files.notExists(blockedTarget) && Files.notExists(blockedStaging) && Files.notExists(recoverJournalFile),
                    "retry cleaned target, staging, and journal");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testUpgradeCompatibilityRegressions() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-upgrade-");
        try {
            // 1. Pre-resolvedCid upgraded record triggers explicit source conversion error on snapshot switch
            Path data1 = Files.createDirectories(root.resolve("data1"));
            Path game1 = Files.createDirectories(root.resolve("game1"));
            var cfg1 = new ChickPkgConfig();
            cfg1.kuboEndpoint = "http://127.0.0.1:1";
            cfg1.subscriptions.add(new ChickPkgConfig.Subscription(
                    "upgraded-sub", "Upgraded Sub", ROOT_CID, true,
                    ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.full_install));
            cfg1.save(data1);
            var st1 = new ChickPkgConfig.State();
            var rec1 = new ChickPkgConfig.State.PackageRecord();
            rec1.id = "upgraded-sub";
            rec1.name = "Upgraded Sub";
            rec1.address = "_dnslink.example.org";
            rec1.lastCid = ROOT_CID;
            rec1.resolvedCid = ""; // Pre-resolvedCid migrated record
            st1.packages.put(rec1.id, rec1);
            st1.save(data1);
            expectIOException("Source kind changed; use explicit source conversion",
                    () -> new PackageService(data1, game1).syncSubscriptions("upgraded-sub", null, null));

            // 2. Legacy config.json validation fails closed on invalid endpoint, invalid package name, and duplicate IDs
            Path dataBad = Files.createDirectories(root.resolve("data-bad"));
            Path badJson = dataBad.resolve("config.json");
            String badEndpoint = "{\"kuboEndpoint\":\"http://user:pass@127.0.0.1:5001\",\"subscriptions\":[]}";
            Files.writeString(badJson, badEndpoint);
            expectIOException("Invalid kubo.rpc_url", () -> ChickPkgConfig.load(dataBad));
            check(badEndpoint.equals(Files.readString(badJson)), "config.json never mutated on load");

            Files.writeString(badJson, "{\"subscriptions\":[{\"id\":\"ok-id\",\"name\":\"../evil\",\"address\":\"" + ROOT_CID + "\"}]}");
            expectThrows(IOException.class, "invalid package name in config.json", () -> ChickPkgConfig.load(dataBad));

            Files.writeString(badJson, "{\"subscriptions\":["
                    + "{\"id\":\"Dup\",\"name\":\"Pack A\",\"address\":\"" + ROOT_CID + "\"},"
                    + "{\"id\":\"dup\",\"name\":\"Pack B\",\"address\":\"" + ROOT_CID + "\"}"
                    + "]}");
            expectIOException("Missing or duplicate subscription", () -> ChickPkgConfig.load(dataBad));

            // 3. Valid legacy config.json without config.toml resolves stored charts via ChartDownloadService.orderedIndexes
            Path dataJson = Files.createDirectories(root.resolve("data-json"));
            Path gameJson = Files.createDirectories(root.resolve("game-json"));
            String validJson = "{\"kuboEndpoint\":\"http://127.0.0.1:5001\",\"subscriptions\":["
                    + "{\"id\":\"legacy-pack\",\"name\":\"Legacy Pack\",\"address\":\"" + ROOT_CID + "\"}"
                    + "]}";
            Files.writeString(dataJson.resolve("config.json"), validJson);
            check(Files.notExists(dataJson.resolve("config.toml")), "no config.toml present");
            String chartContent = "#TITLE LegacyJsonChart\n";
            String chartSha = sha256(chartContent);
            String chartMd5 = md5(chartContent);
            var idx = new ChickPkgIndex(1, "legacy-pack", "2026-01-01-r1",
                    List.of(new ChickPkgIndex.ChartEntry("s/chart.bms", chartMd5, chartSha, List.of())),
                    List.of(new ChickPkgIndex.FileEntry("s/chart.bms", chartContent.length(), chartSha,
                            ChickPkgManifest.Category.CHART, false)));
            PackageIndexStore.saveVerifiedGeneration(dataJson, new PackageIndexStore.StoredIndex(
                    "legacy-pack", ROOT_CID, System.currentTimeMillis(), false, false, "", 0L, "", idx));
            var resolution = ChartDownloadService.readOnly(dataJson, gameJson).resolveReadOnly(chartSha, null, false);
            check("index_hit".equals(resolution.status()) && resolution.candidates().size() == 1
                    && "legacy-pack".equals(resolution.candidates().get(0).packageId()),
                    "legacy config.json resolves stored chart index read-only");
            check(validJson.equals(Files.readString(dataJson.resolve("config.json"))),
                    "config.json untouched after lookup");

            // 4. Offline removeSubscription succeeds on quarantined v1 legacyUnattributed record (leaving quarantine intact),
            //    while still failing with KuboOfflineOnRemoveException for peer-attributed or non-quarantined legacy pins
            Path dataV1 = Files.createDirectories(root.resolve("data-v1"));
            Path gameV1 = Files.createDirectories(root.resolve("game-v1"));
            var cfgV1 = new ChickPkgConfig();
            cfgV1.kuboEndpoint = "http://127.0.0.1:1"; // unreachable
            cfgV1.subscriptions.add(new ChickPkgConfig.Subscription("v1-quarantined", "V1 Quarantined", ROOT_CID, true));
            cfgV1.subscriptions.add(new ChickPkgConfig.Subscription("v1-unquarantined", "V1 Unquarantined", ROOT_CID, true));
            cfgV1.subscriptions.add(new ChickPkgConfig.Subscription("v2-peer", "V2 Peer", ROOT_CID, true));
            cfgV1.save(dataV1);

            // 4a: Quarantined v1 record (empty kuboPeers, present in legacyUnattributed)
            Path legacyFile = dataV1.resolve("state.json");
            String v1Json = JsonCodec.stringify(Map.of("schemaVersion", 1, "packages", Map.of(
                    "v1-quarantined", Map.of("name", "V1 Quarantined", "lastCid", ROOT_CID,
                            "pinnedCid", ROOT_CID, "directPins", List.of(ROOT_CID + "/song.bms")))));
            Files.writeString(legacyFile, v1Json);
            var stV1 = State.load(dataV1);
            check(v1Json.equals(Files.readString(legacyFile)) && stV1.kuboPeers.isEmpty()
                    && ROOT_CID.equals(stV1.legacyUnattributed.get("v1-quarantined").pinnedCid),
                    "reading v1 quarantines pins without attributing them or rewriting state");

            var uqRec = new ChickPkgConfig.State.PackageRecord();
            uqRec.id = "v1-unquarantined";
            uqRec.name = "V1 Unquarantined";
            uqRec.lastCid = ROOT_CID;
            uqRec.pinnedCid = ROOT_CID;
            stV1.packages.put(uqRec.id, uqRec);
            stV1.save(dataV1);
            check(Long.valueOf(2L).equals(JsonCodec.asLong(JsonCodec.parseObject(Files.readString(legacyFile)), "schemaVersion"))
                    && State.load(dataV1).legacyUnattributed.get("v1-quarantined").directPins.equals(List.of(ROOT_CID + "/song.bms")),
                    "first save migrates to v2 and preserves v1 path ownership");

            var svcV1 = new PackageService(dataV1, gameV1);
            var removedQ = svcV1.removeSubscription("v1-quarantined", false, null, true);
            check(!removedQ.kuboOfflineSkipped() && !removedQ.pinsRemoved(),
                    "quarantined v1 record removes offline without contacting Kubo");
            var afterQ = ChickPkgConfig.State.load(dataV1);
            check(!afterQ.packages.containsKey("v1-quarantined")
                    && afterQ.legacyUnattributed.containsKey("v1-quarantined"),
                    "legacyUnattributed remains quarantined after removal");

            // 4b: Non-quarantined legacy mirror with empty kuboPeers still throws KuboOfflineOnRemoveException
            expectThrows(PackageService.KuboOfflineOnRemoveException.class,
                    "non-quarantined legacy mirror requires Kubo when allowOffline=false",
                    () -> svcV1.removeSubscription("v1-unquarantined", false, null, true));

            // 4c: Peer-attributed pins still throw KuboOfflineOnRemoveException
            var peerState = ChickPkgConfig.State.load(dataV1);
            var pRec = new ChickPkgConfig.State.PackageRecord();
            pRec.id = "v2-peer";
            pRec.name = "V2 Peer";
            pRec.lastCid = ROOT_CID;
            peerState.packages.put(pRec.id, pRec);
            var peerPin = new ChickPkgConfig.State.PeerPinRecord();
            peerPin.pinnedCid = ROOT_CID;
            peerState.peerState("12D3KooWPeerOffline").packages.put("v2-peer", peerPin);
            peerState.save(dataV1);
            expectThrows(PackageService.KuboOfflineOnRemoveException.class,
                    "peer-attributed pins require Kubo when allowOffline=false",
                    () -> svcV1.removeSubscription("v2-peer", false, null, true));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    /** Combined Author, Consumer, and Operator E2E (gen1/gen2 partial sourceCid, orphan reconcile, safe unpin). */
    private static void testAuthorConsumerOperatorE2E() throws Exception {
        Path root = Files.createTempDirectory("chickpkg-e2e-");
        try {
            String cidGen1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
            String cidGen2 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
            String chart1Body = "#TITLE E2E Song Gen1\n";
            String chart2Body = "#TITLE E2E Song Gen2\n";
            String chart1Sha = sha256(chart1Body);
            String chart1Md5 = md5(chart1Body);
            String chart2Sha = sha256(chart2Body);
            String chart2Md5 = md5(chart2Body);

            // Author creates and signs Gen 1 and Gen 2 packs
            Path authorData = Files.createDirectories(root.resolve("author-data"));
            var pubKey = ChickPkgKeyStore.generateKey(authorData, "E2E Author", KeyScope.publisher, "");
            var pkgKey = ChickPkgKeyStore.generateKey(authorData, "E2E Pack IPNS", KeyScope.package_scope, "e2e-pack");

            Path gen1Dir = Files.createDirectories(root.resolve("author-gen1"));
            Files.createDirectories(gen1Dir.resolve("s1"));
            Files.writeString(gen1Dir.resolve(ChickPkgToml.FILE_NAME),
                    "schema = 1\nid = 'e2e-pack'\nname = 'E2E Pack'\nversion = '2026-01-01-r1'\n");
            Files.writeString(gen1Dir.resolve("s1/a.bms"), chart1Body);
            Files.writeString(gen1Dir.resolve(ChickPkgIndex.FILE_NAME),
                    ChickPkgIndex.fromScan(BgaClassifier.scanLocalPackage(gen1Dir, authorData), gen1Dir).toJson());
            LocalPackageSigner.signLocalPackage(gen1Dir, authorData, pubKey, 1_700_000_001_000L, pkgKey.ipnsId());

            Path gen2Dir = Files.createDirectories(root.resolve("author-gen2"));
            Files.createDirectories(gen2Dir.resolve("s1"));
            Files.createDirectories(gen2Dir.resolve("s2"));
            Files.writeString(gen2Dir.resolve(ChickPkgToml.FILE_NAME),
                    "schema = 1\nid = 'e2e-pack'\nname = 'E2E Pack'\nversion = '2026-01-02-r1'\n");
            Files.writeString(gen2Dir.resolve("s1/a.bms"), chart1Body);
            Files.writeString(gen2Dir.resolve("s2/b.bms"), chart2Body);
            Files.writeString(gen2Dir.resolve(ChickPkgIndex.FILE_NAME),
                    ChickPkgIndex.fromScan(BgaClassifier.scanLocalPackage(gen2Dir, authorData), gen2Dir).toJson());
            LocalPackageSigner.signLocalPackage(gen2Dir, authorData, pubKey, 1_700_000_002_000L, pkgKey.ipnsId());

            try (var node = new OpKubo()) {
                String[] generations = {cidGen1, cidGen2};
                for (String cid : generations) {
                    Path dir = cid.equals(cidGen1) ? gen1Dir : gen2Dir;
                    List<Map<String, Object>> links = new ArrayList<>();
                    try (var paths = Files.walk(dir)) {
                        for (Path f : paths.filter(p -> !p.equals(dir)).toList()) {
                            String rel = dir.relativize(f).toString().replace('\\', '/');
                            if (Files.isRegularFile(f)) node.bodies.put(cid + "/" + rel, Files.readString(f));
                            if (f.getParent().equals(dir)) links.add(Map.of("Name", rel,
                                    "Hash", cid, "Type", Files.isDirectory(f) ? 1 : 2));
                        }
                    }
                    node.ls.put(cid, links);
                }
                var currentIpnsTarget = new AtomicReference<>("/ipfs/" + cidGen1);
                node.hooks.put("name/resolve", (ex, query) -> {
                    sendText(ex, 200, JsonCodec.stringify(Map.of("Path", currentIpnsTarget.get())));
                    return true;
                });
                var pins = node.pins;
                var mfs = node.mfs;
                // Consumer subscribes in index_only mode, syncs Gen 1, and lazily downloads s1/a.bms
                Path consumerData = Files.createDirectories(root.resolve("consumer-data"));
                Path consumerGame = Files.createDirectories(root.resolve("consumer-game"));
                var cfg = new ChickPkgConfig();
                cfg.kuboEndpoint = node.endpoint();
                cfg.seeding = ChickPkgConfig.Seeding.installed_only;
                cfg.subscriptions.add(new ChickPkgConfig.Subscription(
                        "e2e-pack", "E2E Pack", "ipns://" + pkgKey.ipnsId(), true,
                        ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.index_only));
                cfg.save(consumerData);

                var svc = new PackageService(consumerData, consumerGame);
                var dl = ChartDownloadService.readOnly(consumerData, consumerGame);
                svc.syncSubscriptions("e2e-pack", null, null);
                var dl1 = svc.downloadByRequest(chart1Sha, chart1Md5, null, null, null, null, null);
                check(dl1.matchedCharts().size() == 1, "gen1 chart downloaded lazily");

                // Author publishes Gen 2 -> Consumer syncs Gen 2 index and lazily downloads s2/b.bms
                currentIpnsTarget.set("/ipfs/" + cidGen2);
                svc.syncSubscriptions("e2e-pack", null, null);
                var dl2 = svc.downloadByRequest(chart2Sha, chart2Md5, null, null, null, null, null);
                check(dl2.matchedCharts().size() == 1, "gen2 chart downloaded lazily");

                var stAfterPartial = ChickPkgConfig.State.load(consumerData);
                var partialRec = stAfterPartial.packages.get("e2e-pack");
                check(cidGen2.equals(partialRec.lastCid), "applyPartial advanced record.lastCid to gen2");
                check(cidGen1.equals(partialRec.files.get("s1/a.bms").sourceCid()),
                        "gen1 file retains gen1 sourceCid");
                check(cidGen2.equals(partialRec.files.get("s2/b.bms").sourceCid()),
                        "gen2 file records gen2 sourceCid");

                // resolveReadOnly returns true per-file generation CIDs offline & lock-free
                var res1 = dl.resolveReadOnly(chart1Sha, null, false);
                var res2 = dl.resolveReadOnly(chart2Sha, null, false);
                check("local_hit".equals(res1.status()) && cidGen1.equals(res1.candidates().get(0).rootCid()),
                        "resolveReadOnly returns gen1 CID for gen1 chart");
                check("local_hit".equals(res2.status()) && cidGen2.equals(res2.candidates().get(0).rootCid()),
                        "resolveReadOnly returns gen2 CID for gen2 chart");

                // Backward-compatibility: state.json v2 ManagedFile without sourceCid falls back to rec.lastCid
                Path compatData = Files.createDirectories(root.resolve("compat-data"));
                Path compatGame = Files.createDirectories(root.resolve("compat-game"));
                cfg.save(compatData);
                Path compatFile = Files.createDirectories(compatGame.resolve("ipfs/E2E Pack/s1")).resolve("a.bms");
                Files.writeString(compatFile, chart1Body);
                var compatState = new ChickPkgConfig.State();
                var compatRec = new ChickPkgConfig.State.PackageRecord();
                compatRec.id = "e2e-pack";
                compatRec.name = "E2E Pack";
                compatRec.lastCid = cidGen1;
                compatRec.files.put("s1/a.bms", new ChickPkgConfig.State.ManagedFile(
                        chart1Sha, chart1Body.length(), ChickPkgManifest.Category.CHART, false));
                compatRec.chartHashIndex.put("sha256:" + chart1Sha, "s1/a.bms");
                compatState.packages.put(compatRec.id, compatRec);
                compatState.save(compatData);
                check(!Files.readString(compatData.resolve("state.json")).contains("sourceCid"),
                        "blank sourceCid omitted from v2 state.json");
                var compatRes = ChartDownloadService.readOnly(compatData, compatGame)
                        .resolveReadOnly(chart1Sha, null, false);
                check("local_hit".equals(compatRes.status()) && cidGen1.equals(compatRes.candidates().get(0).rootCid()),
                        "missing sourceCid falls back to rec.lastCid");

                // Operator switches to full_pack, syncs full Gen 2, then removes with --keep-pins (leaving orphan pins + MFS)
                cfg.seeding = ChickPkgConfig.Seeding.full_pack;
                cfg.subscriptions.set(0, new ChickPkgConfig.Subscription(
                        "e2e-pack", "E2E Pack", "ipns://" + pkgKey.ipnsId(), true,
                        ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install));
                cfg.save(consumerData);
                svc.syncSubscriptions("e2e-pack", null, null);
                check(pins.containsKey(cidGen2) && mfs.containsKey("/chick-pkg/sub/e2e-pack"),
                        "full_pack pinned gen2 and linked MFS");

                // Remove with releasePins=false (like --keep-pins or --allow-offline)
                svc.removeSubscription("e2e-pack", false, null, false);
                check(!ChickPkgConfig.State.load(consumerData).packages.containsKey("e2e-pack"),
                        "package removed from state.packages");

                // Operator runs reconcile -> orphaned peer.packages entry is surfaced as REMOVED
                var report = svc.reconcile(null, false, null);
                var orphanEntry = report.packages().stream()
                        .filter(e -> "e2e-pack".equals(e.id())).findFirst().orElse(null);
                check(orphanEntry != null
                        && "REMOVED".equals(orphanEntry.lifecycle())
                        && "REMOVED".equals(orphanEntry.localStatus())
                        && cidGen2.equals(orphanEntry.pinnedCid())
                        && "/chick-pkg/sub/e2e-pack".equals(orphanEntry.mfsPath())
                        && orphanEntry.drifts().isEmpty(),
                        "reconcile surfaces orphaned peer.packages entry with full audit: " + orphanEntry);

                // unpinRawCid is blocked while orphan owns cidGen2
                expectThrows(IOException.class, "unpinRawCid blocked by orphan pin",
                        () -> svc.unpinRawCid(cidGen2));

                // Operator explicitly releases orphan by package ID
                var unpinRes = svc.unpinTarget("e2e-pack", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
                check(unpinRes.ownershipReleased() && unpinRes.verified(),
                        "targeted unpin releases orphaned peer.packages entry");
                var reportAfter = svc.reconcile(null, false, null);
                check(reportAfter.packages().stream().noneMatch(e -> "e2e-pack".equals(e.id())),
                        "orphan gone from reconcile after targeted release");

                // Now raw unpin succeeds on cidGen2 (re-pin externally first so Kubo has it)
                pins.put(cidGen2, "recursive");
                svc.unpinRawCid(cidGen2);
                check(!pins.containsKey(cidGen2),
                        "unpinRawCid succeeds after orphan released");
            }
        } finally {
            WalUpdater.deleteTree(root);
        }
    }


    private static void testUnixFsAddParamsAndCidValidation() throws Exception {
        // 1. CID validation: CIDv0, 59-char sha2-256 CIDv1, 111-char sha2-512 CIDv1, and boundary/invalid cases
        String cidV0 = "QmYwAPJzv5CZsnA625s3Xf2nemtYgPpHdWEz79ojWnPbdG";
        String cidV1Sha256 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidV1Sha512 = "bafkrg" + "a".repeat(105); // 111 chars total (b + 110 base32 chars)
        String cidV1Min = "b" + "a".repeat(50);          // 51 chars total
        String cidV1Max = "b" + "7".repeat(128);         // 129 chars total
        check(cidV1Sha256.length() == 59 && cidV1Sha512.length() == 111
                && cidV1Min.length() == 51 && cidV1Max.length() == 129, "CID test fixture lengths");

        check(KuboClient.isValidCid(cidV0), "CIDv0 accepted");
        check(KuboClient.isValidCid(cidV1Sha256), "59-char sha2-256 base32 CIDv1 accepted");
        check(KuboClient.isValidCid(cidV1Sha512), "111-char sha2-512 base32 CIDv1 accepted");
        check(KuboClient.isValidCid(cidV1Min), "51-char min base32 CIDv1 accepted");
        check(KuboClient.isValidCid(cidV1Max), "129-char max base32 CIDv1 accepted");

        for (String bad : List.of(
                "",
                "Qm" + "a".repeat(43),                     // too short CIDv0
                "Qm" + "0".repeat(44),                     // invalid base58 char '0'
                "b" + "a".repeat(49),                      // too short CIDv1 (50 chars)
                "b" + "a".repeat(129),                     // over-129-char CIDv1 (130 chars)
                "B" + "a".repeat(58),                      // uppercase leading 'B'
                "bafy" + "A".repeat(55),                   // uppercase base32 chars
                "bafy" + "8".repeat(55),                   // invalid base32 digit '8'
                "bafy" + "0".repeat(55),                   // invalid base32 digit '0'
                cidV1Sha512 + "/evil",                     // trailing path
                "not-a-cid"
        )) {
            check(!KuboClient.isValidCid(bad), "Invalid CID rejected: " + bad);
        }
        check(!KuboClient.isValidCid(null), "null CID rejected");

        var parsedRaw = KuboClient.parseAddress(cidV1Sha512);
        var parsedUri = KuboClient.parseAddress("ipfs://" + cidV1Sha512 + "/sub/path");
        check("cid".equals(parsedRaw.kind()) && cidV1Sha512.equals(parsedRaw.target()),
                "parseAddress accepts raw 111-char sha2-512 CIDv1");
        check("cid".equals(parsedUri.kind()) && cidV1Sha512.equals(parsedUri.target()),
                "parseAddress accepts ipfs:// 111-char sha2-512 CIDv1");

        // 2. /api/v0/add query parameters pinned across both pin=false and pin=true calls
        Path root = Files.createTempDirectory("chickpkg-unixfs-add-");
        var capturedQueries = new CopyOnWriteArrayList<Map<String, List<String>>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/add", ex -> {
            capturedQueries.add(parseQuery(ex.getRequestURI().getRawQuery()));
            ex.getRequestBody().readAllBytes();
            sendText(ex, 200, JsonCodec.stringify(Map.of("Name", "", "Hash", cidV1Sha512)));
        });
        server.start();
        try {
            Files.writeString(root.resolve("chart.bms"), "#TITLE UnixFsPinTest\n");
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            try (var kubo = new KuboClient(endpoint, "")) {
                var upUnpinned = kubo.addDirectoryMeasured(root, List.of("chart.bms"), false, null, null, null);
                var upPinned = kubo.addDirectoryMeasured(root, List.of("chart.bms"), true, null, null, null);
                check(cidV1Sha512.equals(upUnpinned.cid()) && cidV1Sha512.equals(upPinned.cid()),
                        "addDirectoryMeasured returns 111-char sha2-512 CIDv1");
            }
            check(capturedQueries.size() == 2, "captured both /api/v0/add requests");
            for (int i = 0; i < capturedQueries.size(); i++) {
                var q = capturedQueries.get(i);
                String expectedPin = i == 0 ? "false" : "true";
                check("true".equals(first(q, "wrap-with-directory")), "wrap-with-directory=true");
                check("1".equals(first(q, "cid-version")), "cid-version=1");
                check("true".equals(first(q, "raw-leaves")), "raw-leaves=true");
                check("size-1048576".equals(first(q, "chunker")), "chunker=size-1048576");
                check("sha2-256".equals(first(q, "hash")), "hash=sha2-256");
                check("false".equals(first(q, "trickle")), "trickle=false");
                check("1024".equals(first(q, "max-file-links")), "max-file-links=1024");
                check("0".equals(first(q, "max-directory-links")), "max-directory-links=0");
                check("256".equals(first(q, "max-hamt-fanout")), "max-hamt-fanout=256");
                check(expectedPin.equals(first(q, "pin")), "pin=" + expectedPin);
            }
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void ipnsK51FailClosed(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path keysDir = Files.createDirectories(root.resolve("keys"));
        var publisher = ChickPkgKeyStore.generateKey(keysDir, "pub", KeyScope.publisher);
        var pointer = ChickPkgKeyStore.generateKey(keysDir, "ptr", KeyScope.package_scope);
        var pointer2 = ChickPkgKeyStore.generateKey(keysDir, "ptr2", KeyScope.package_scope);
        String validK51 = pointer.ipnsId();
        String fakeK51 = "k51" + "a".repeat(59);

        // 1. KuboClient.parseAddress accepts canonical lowercase k51, DNSLink, and CID.
        check(new KuboClient.ParsedAddress("ipns", validK51).equals(KuboClient.parseAddress(validK51)), "bare k51");
        check(new KuboClient.ParsedAddress("ipns", validK51).equals(KuboClient.parseAddress("ipns://" + validK51)), "ipns:// k51");
        check(new KuboClient.ParsedAddress("ipns", validK51).equals(KuboClient.parseAddress("/ipns/" + validK51)), "/ipns/ k51");
        check(new KuboClient.ParsedAddress("dnslink", "example.org").equals(KuboClient.parseAddress("example.org")), "dnslink");
        check(new KuboClient.ParsedAddress("dnslink", "example.org").equals(KuboClient.parseAddress("ipns://example.org")), "ipns dnslink");
        check(new KuboClient.ParsedAddress("cid", ROOT).equals(KuboClient.parseAddress(ROOT)), "cid");

        // 2. KuboClient.parseAddress rejects non-k51 IPNS encodings, uppercase k51, bare k2k4, and malformed targets.
        for (String bad : List.of(
                "ipns://12D3KooWRBhwfeP2Y4TCx1SM6s9rUoHhR5STiGwxBhgFRcw3UERE",
                "ipns://bafzaajaiaejcbzdibmxyzdjbbehgvizh6g24eat4w564225464225464225",
                "ipns://k2k4r8n9c2w2abcdef0123456789abcdef0123456789abcdef0123456789",
                "/ipns/12D3KooWRBhwfeP2Y4TCx1SM6s9rUoHhR5STiGwxBhgFRcw3UERE",
                "k2k4r8n9c2w2abcdef0123456789abcdef0123456789abcdef0123456789",
                fakeK51,
                validK51.toUpperCase(Locale.ROOT),
                "ipns://" + validK51.toUpperCase(Locale.ROOT),
                validK51 + "/path?q=1",
                validK51 + " extra",
                validK51.substring(0, 10) + "\n" + validK51.substring(10),
                "ipns://example..org",
                "ipns://example.org\u007f")) {
            expectThrows(IOException.class, "invalid IPNS", () -> KuboClient.parseAddress(bad));
        }

        // 3. convertSubscriptionSource and verifyOffline fail closed on invalid k51 or missing stored IPNS delegation.
        try (var node = new OpKubo()) {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Sub", "ipns://" + fakeK51, true));
            expectThrows(IOException.class, "invalid IPNS config", () -> cfg.save(data));
            check(Files.notExists(data.resolve("config.toml")), "invalid pointer rejected before config write");
            cfg.subscriptions.clear();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Sub", "ipns://" + validK51, true,
                    ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install));
            cfg.save(data);
            var svc = new PackageService(data, root);
            expectThrows(IOException.class, "invalid IPNS", () -> svc.convertSubscriptionSource("sub", "ipns://12D3KooWRBhwfeP2Y4TCx1SM6s9rUoHhR5STiGwxBhgFRcw3UERE",
                    ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install, true));
            expectThrows(IOException.class, "invalid IPNS", () -> svc.convertSubscriptionSource("sub", "ipns://" + fakeK51,
                    ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install, true));

            Path source = Files.createDirectories(root.resolve("pack-src"));
            Files.writeString(source.resolve("chick-pkg.toml"), "schema=1\nid='sub'\nname='Sub'\nversion='2026-1-1'\n");
            Files.writeString(source.resolve("song.bms"), CHART);
            var signed = LocalPackageSigner.signLocalPackage(source, data, publisher, 0L, validK51);
            var index = ChickPkgIndex.parse(Files.readString(source.resolve(ChickPkgIndex.FILE_NAME)));
            PackageIndexStore.saveVerifiedGeneration(data,
                    new PackageIndexStore.StoredIndex("sub", ROOT, System.currentTimeMillis(), true, false,
                            publisher.ipnsId(), signed.signedAtEpochMs(), signed.filesDigest(), index));
            var state = new State();
            var rec = new State.PackageRecord();
            rec.id = "sub";
            rec.name = "Sub";
            rec.sourceKind = "IPNS";
            rec.address = "ipns://" + validK51;
            rec.delegatedIpns = "";
            rec.trustedIpnsId = publisher.ipnsId();
            rec.resolvedCid = ROOT;
            rec.signedAtEpochMs = signed.signedAtEpochMs();
            rec.signedFilesDigest = signed.filesDigest();
            rec.authenticatedPackageId = "sub";
            state.packages.put("sub", rec);
            state.save(data);
            var offline = svc.verifyOffline("sub", PackageService.OfflineVerifyMode.FULL);
            check(offline.status() == PackageService.OfflineVerifyStatus.FAIL,
                    "stored IPNS record without delegatedIpns must fail offline verify: " + offline);

            // 4. ChartDownloadService rejects non-k51 and invalid-Ed25519 k51 hints before remote resolution.
            node.calls.clear();
            for (String badHint : List.of(
                    "ipns://12D3KooWRBhwfeP2Y4TCx1SM6s9rUoHhR5STiGwxBhgFRcw3UERE",
                    "ipns://bafzaajaiaejcbzdibmxyzdjbbehgvizh6g24eat4w564225464225464225",
                    "ipns://k2k4r8n9c2w2abcdef0123456789abcdef0123456789abcdef0123456789",
                    "ipns://" + fakeK51)) {
                expectThrows(IOException.class, "invalid IPNS", () -> svc.downloadByRequest("0".repeat(64), null, badHint, null, null, null, null));
            }
            check(node.callsOf("name/resolve").isEmpty(), "ipfsHint rejected before name/resolve: " + node.calls);

            // Set up an installed on-demand base so appendIpfsHint reaches append validation.
            String baseId = "cid-" + ROOT.substring(0, 16);
            Path baseDir = Files.createDirectories(cfg.resolveIpfsRoot(root).resolve(baseId));
            Path chartFile = baseDir.resolve("song.bms");
            Files.writeString(chartFile, CHART);
            String baseMd5 = PackageService.md5OfFile(chartFile);
            var baseState = State.load(data);
            var baseRec = new State.PackageRecord();
            baseRec.id = baseId;
            baseRec.name = baseId;
            baseRec.origin = "ON_DEMAND";
            baseRec.lastCid = ROOT;
            baseRec.resolvedCid = ROOT;
            baseRec.sourceKind = "IPNS";
            baseRec.address = "ipns://" + validK51;
            baseRec.delegatedIpns = validK51;
            baseRec.trustedIpnsId = publisher.ipnsId();
            baseRec.chartHashIndex.put("sha256:" + ThreeWayDiff.sha256OfFile(chartFile), "song.bms");
            baseRec.chartHashIndex.put("md5:" + baseMd5, "song.bms");
            baseState.packages.put(baseId, baseRec);
            baseState.save(data);

            node.calls.clear();
            for (String badAppend : List.of(
                    "ipns://12D3KooWRBhwfeP2Y4TCx1SM6s9rUoHhR5STiGwxBhgFRcw3UERE",
                    "ipns://k2k4r8n9c2w2abcdef0123456789abcdef0123456789abcdef0123456789",
                    "ipns://" + fakeK51)) {
                expectThrows(IOException.class, "invalid IPNS", () -> svc.downloadByRequest("1".repeat(64), null, null, badAppend, List.of(baseMd5), null, null));
            }
            check(node.callsOf("name/resolve").isEmpty(), "appendIpfsHint rejected before name/resolve: " + node.calls);

            // Conflicting IPNS hint against existing delegated on-demand record is rejected.
            expectThrows(IOException.class, "invalid IPNS", () -> svc.downloadByRequest("2".repeat(64), null, "ipns://" + pointer2.ipnsId(), null, null, null, null));
        }
    }

    private static void mfsOverlapGuard(Path root) throws Exception {
        try (var node = new OpKubo()) {
            Path data = Files.createDirectories(root.resolve("data"));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.seeding = ChickPkgConfig.Seeding.full_pack;
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack", "Pack", ROOT, true,
                    ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.full_install));
            cfg.save(data);
            var svc = new PackageService(data, root);
            String packIndex = new ChickPkgIndex(1, "pack", "2026-1-1",
                    List.of(new ChickPkgIndex.ChartEntry("song.bms", md5(CHART), sha256(CHART), List.of())),
                    List.of(new ChickPkgIndex.FileEntry("song.bms", CHART.length(), sha256(CHART),
                            ChickPkgManifest.Category.CHART, false))).toJson();
            node.ls.put(ROOT, List.of(
                    Map.of("Name", "chick-pkg.toml", "Hash", SUB, "Type", 2, "Size", META.length()),
                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", SUB, "Type", 2, "Size", packIndex.length()),
                    Map.of("Name", "song.bms", "Hash", SONG, "Type", 2, "Size", CHART.length())));
            node.bodies.put(ROOT + "/chick-pkg.toml", META);
            node.bodies.put(ROOT + "/" + ChickPkgIndex.FILE_NAME, packIndex);
            node.bodies.put(ROOT + "/song.bms", CHART);

            // 1. Exact overlap: another owner holds /chick-pkg/sub/pack.
            var state = new State();
            var pub = new State.PublishedRecord();
            pub.id = "pub";
            pub.cid = DIR;
            state.published.put("pub", pub);
            var pubPins = new State.PeerPinRecord();
            pubPins.pinnedCid = DIR;
            pubPins.mfsPath = "/chick-pkg/sub/pack";
            pubPins.mfsCid = DIR;
            state.peerState(node.peerId).published.put("pub", pubPins);
            state.save(data);
            node.mfs.put("/chick-pkg/sub/pack", DIR);

            var outExact = svc.syncSubscriptions("pack", null, null);
            var packExact = State.load(data).peerState(node.peerId).packages.get("pack");
            check(packExact.mfsPath.isEmpty() && packExact.mfsCid.isEmpty()
                    && outExact.get(0).warnings().stream().anyMatch(w -> w.contains("DRIFT_MFS")),
                    "exact overlap must not write phantom mfsPath: " + packExact.mfsPath + " / " + outExact.get(0).warnings());
            var unpinExact = svc.unpinTarget("pub", PackageService.UnpinScope.PUBLISHED_ONLY);
            check(unpinExact.ownershipReleased() && !unpinExact.mfsDriftBlocked() && !node.mfs.containsKey("/chick-pkg/sub/pack"),
                    "legitimate owner removeLink succeeds after exact overlap rejection: " + unpinExact);

            // 2. Nested overlap: another owner holds /chick-pkg/sub/pack/child.
            var state2 = State.load(data);
            state2.published.put("pub", pub);
            var nestedPins = new State.PeerPinRecord();
            nestedPins.pinnedCid = DIR;
            nestedPins.mfsPath = "/chick-pkg/sub/pack/child";
            nestedPins.mfsCid = DIR;
            state2.peerState(node.peerId).published.put("pub", nestedPins);
            state2.packages.get("pack").lastCid = "";
            state2.save(data);
            node.mfs.put("/chick-pkg/sub/pack/child", DIR);

            var outNested = svc.syncSubscriptions("pack", null, null);
            var packNested = State.load(data).peerState(node.peerId).packages.get("pack");
            check(packNested.mfsPath.isEmpty() && packNested.mfsCid.isEmpty()
                    && outNested.get(0).warnings().stream().anyMatch(w -> w.contains("DRIFT_MFS")),
                    "nested overlap must not write phantom mfsPath: " + packNested.mfsPath);
            var unpinNested = svc.unpinTarget("pub", PackageService.UnpinScope.PUBLISHED_ONLY);
            check(unpinNested.ownershipReleased() && !unpinNested.mfsDriftBlocked()
                    && !node.mfs.containsKey("/chick-pkg/sub/pack/child"),
                    "legitimate owner removeLink succeeds after nested overlap rejection: " + unpinNested);

            // 3. Unowned foreign Kubo MFS entry still records mfsPath and preserves foreign MFS data.
            var state3 = State.load(data);
            state3.published.clear();
            state3.peerState(node.peerId).published.clear();
            state3.packages.get("pack").lastCid = "";
            state3.save(data);
            node.mfs.clear();
            node.mfs.put("/chick-pkg/sub/pack", SONG);

            var outForeign = svc.syncSubscriptions("pack", null, null);
            var packForeign = State.load(data).peerState(node.peerId).packages.get("pack");
            check("/chick-pkg/sub/pack".equals(packForeign.mfsPath) && packForeign.mfsCid.isEmpty()
                    && SONG.equals(node.mfs.get("/chick-pkg/sub/pack"))
                    && outForeign.get(0).warnings().stream().anyMatch(w -> w.contains("DRIFT_MFS")),
                    "unowned foreign Kubo MFS entry records mfsPath for DRIFT_MFS without deleting foreign data");
        }
    }

    private static void reconcileLock2PeerPinChange(Path root) throws Exception {
        try (var node = new OpKubo()) {
            Path data = Files.createDirectories(root.resolve("data"));
            Path pubDir = Files.createDirectories(root.resolve("pub-dir"));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.save(data);
            var svc = new PackageService(data, root);

            // Helper to seed state with one package and one publication on node.peerId.
            Runnable seed = () -> {
                try {
                    var state = new State();
                    state.lastActivePeerId = node.peerId;
                    var rec = new State.PackageRecord();
                    rec.id = "pack";
                    rec.name = "Pack";
                    rec.lastCid = ROOT;
                    rec.resolvedCid = ROOT;
                    state.packages.put("pack", rec);
                    var pub = new State.PublishedRecord();
                    pub.id = "pub";
                    pub.name = "Pub";
                    pub.cid = DIR;
                    pub.localDir = pubDir.toString();
                    state.published.put("pub", pub);
                    var pkgPins = new State.PeerPinRecord();
                    pkgPins.pinnedCid = ROOT;
                    pkgPins.mfsPath = "/chick-pkg/sub/pack";
                    pkgPins.mfsCid = ROOT;
                    state.peerState(node.peerId).packages.put("pack", pkgPins);
                    var pubPins = new State.PeerPinRecord();
                    pubPins.pinnedCid = DIR;
                    pubPins.mfsPath = "/chick-pkg/pub/pub";
                    pubPins.mfsCid = DIR;
                    state.peerState(node.peerId).published.put("pub", pubPins);
                    state.save(data);
                    node.pins.clear();
                    node.pins.put(ROOT, "recursive");
                    node.pins.put(DIR, "recursive");
                    node.mfs.clear();
                    node.mfs.put("/chick-pkg/sub/pack", ROOT);
                    node.mfs.put("/chick-pkg/pub/pub", DIR);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            };

            // 1. Unchanged PeerPinRecord produces no RECHECK.
            seed.run();
            var clean = svc.reconcile(null, false, null);
            check(!clean.packages().get(0).drifts().contains(PackageService.DriftKind.RECHECK)
                    && !clean.published().get(0).drifts().contains(PackageService.DriftKind.RECHECK),
                    "unchanged PeerPinRecord has no RECHECK");

            // 2. Concurrent unpinTarget between Lock 1 and Lock 2 triggers RECHECK on both package and publication.
            seed.run();
            var unpinTriggered = new AtomicBoolean();
            node.hooks.put("pin/ls", (ex, q) -> {
                if (unpinTriggered.compareAndSet(false, true)) {
                    try {
                        svc.unpinTarget("pack", PackageService.UnpinScope.SUBSCRIPTION_ONLY);
                        svc.unpinTarget("pub", PackageService.UnpinScope.PUBLISHED_ONLY);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
                return false;
            });
            try {
                var rep = svc.reconcile(null, false, null);
                check(rep.packages().get(0).drifts().contains(PackageService.DriftKind.RECHECK)
                        && rep.published().get(0).drifts().contains(PackageService.DriftKind.RECHECK),
                        "concurrent unpinTarget triggers RECHECK: " + rep.packages().get(0).drifts()
                                + " / " + rep.published().get(0).drifts());
            } finally {
                node.hooks.remove("pin/ls");
            }

            // 3. Concurrent detachMfsDrift between Lock 1 and Lock 2 triggers RECHECK on both package and publication.
            seed.run();
            var detachTriggered = new AtomicBoolean();
            node.hooks.put("pin/ls", (ex, q) -> {
                if (detachTriggered.compareAndSet(false, true)) {
                    try {
                        svc.detachMfsDrift("pack", false);
                        svc.detachMfsDrift("pub", true);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
                return false;
            });
            try {
                var rep = svc.reconcile(null, false, null);
                check(rep.packages().get(0).drifts().contains(PackageService.DriftKind.RECHECK)
                        && rep.published().get(0).drifts().contains(PackageService.DriftKind.RECHECK),
                        "concurrent detachMfsDrift triggers RECHECK: " + rep.packages().get(0).drifts()
                                + " / " + rep.published().get(0).drifts());
            } finally {
                node.hooks.remove("pin/ls");
            }

            seed.run();
            var orphan = State.load(data);
            orphan.packages.clear();
            orphan.save(data);
            var changed = new AtomicBoolean();
            node.hooks.put("pin/ls", (ex, q) -> {
                if (changed.compareAndSet(false, true)) {
                    var latest = State.load(data);
                    latest.peerState(node.peerId).packages.get("pack").resolvedPins.put("old/song", SONG);
                    latest.save(data);
                }
                return false;
            });
            var report = svc.reconcile("pack", false, null);
            check(report.packages().get(0).drifts().contains(PackageService.DriftKind.RECHECK),
                    "concurrent orphan resolution change triggers RECHECK");
            node.hooks.remove("pin/ls");

            // 4. Offline/unverified peer with blank peerId and blank previous does not emit spurious RECHECK.
            var offlineState = new State();
            var offlineRec = new State.PackageRecord();
            offlineRec.id = "pack";
            offlineRec.name = "Pack";
            offlineRec.lastCid = ROOT;
            offlineState.packages.put("pack", offlineRec);
            offlineState.save(data);
            node.hooks.put("id", (ex, q) -> {
                byte[] bytes = "not found".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(404, bytes.length);
                try (var out = ex.getResponseBody()) {
                    out.write(bytes);
                }
                return true;
            });
            try {
                var rep = svc.reconcile(null, false, null);
                check(!rep.packages().get(0).drifts().contains(PackageService.DriftKind.RECHECK),
                        "offline/unverified peer produces no spurious RECHECK");
            } finally {
                node.hooks.remove("id");
            }
        }
    }

    private static void testJournalValidation(Path data) throws Exception {
        Files.createDirectories(data);
        Path ipfs = Files.createDirectories(data.resolve("ipfs"));
        Path marker = Files.writeString(Files.createDirectories(ipfs.resolve("Pack")).resolve("keep"), "safe");
        var updater = new WalUpdater(data, ipfs, null);
        WalFaultInjectionHelper.assertInvalidAppendNames(data, ipfs);
        var apply = Map.<String, Object>of("schemaVersion", 3, "stage", "MOVED_NEW", "packageName", "Pack");
        var corrupt = new ArrayList<Map<String, Object>>();
        for (String field : List.of("createdTargets", "backups", "prevRecord")) {
            for (Object bad : List.of(42, "text", List.of(1), List.of("../escape"), List.of("/absolute"))) {
                var tx = new LinkedHashMap<>(apply);
                tx.put(field, bad);
                corrupt.add(tx);
            }
        }

        var append = new LinkedHashMap<>(apply);
        append.put("kind", "append");
        append.put("stagingDir", ".staging-diff-test");
        append.put("createdTargets", List.of("Pack/keep"));
        append.put("ipfsRoot", ipfs.toString());
        for (var bad : List.of(Map.of("packageName", "../escape"), Map.of("packageName", "other"),
                Map.of("packageName", 42), Map.of("stagingDir", ".staging-diff-x/y"),
                Map.of("createdDirs", List.of("../escape")), Map.of("kind", "unknown"),
                Map.of("schemaVersion", 2), Map.of("origBackups", List.of(Map.of("target", "Pack/a", "backup", "Pack/b"))))) {
            var tx = new LinkedHashMap<>(append);
            tx.putAll(bad);
            corrupt.add(tx);
        }
        append.remove("packageName");
        corrupt.add(append);
        for (var bad : corrupt) {
            String raw = JsonCodec.stringify(bad);
            Files.writeString(updater.journalFile(), raw);
            expectIOException("Corrupt tx.journal", updater::recoverIfNeeded);
            expectIOException("Corrupt tx.journal", () -> State.load(data));
            check("safe".equals(Files.readString(marker)), "validation precedes recovery");
            check(raw.equals(Files.readString(PackageService.quarantineCorruptJournal(data))), "corrupt journal retained");
        }
    }

    private static void legacyPathPinProtection(Path root) throws Exception {
        try (var node = new OpKubo()) {
            Path data = Files.createDirectories(root.resolve("data"));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.seeding = ChickPkgConfig.Seeding.installed_only;
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack", "Pack", ROOT, true));
            cfg.save(data);
            var svc = new PackageService(data, root);
            String legacy = DIR + "/shared";
            String oldPath = SUB + "/old";
            String shared = SUB + "/shared";
            var state = new State();
            state.legacyUnattributed.put("legacy", new State.LegacyPinRecord(DIR, List.of(legacy)));
            var pins = new State.PeerPinRecord();
            pins.pinnedCid = ROOT;
            pins.directPins.addAll(List.of(oldPath, shared));
            pins.resolvedPins.put(oldPath, SUB);
            pins.resolvedPins.put(shared, SONG);
            state.peerState(node.peerId).packages.put("pack", pins);
            state.save(data);
            node.pins.put(ROOT, "recursive");
            node.pins.put(SUB, "recursive");
            node.pins.put(SONG, "recursive");
            String packIndex = new ChickPkgIndex(1, "pack", "2026-1-1",
                    List.of(new ChickPkgIndex.ChartEntry("song.bms", md5(CHART), sha256(CHART), List.of())),
                    List.of(new ChickPkgIndex.FileEntry("song.bms", CHART.length(), sha256(CHART),
                            ChickPkgManifest.Category.CHART, false))).toJson();
            node.ls.put(ROOT, List.of(
                    Map.of("Name", "chick-pkg.toml", "Hash", SUB, "Type", 2, "Size", META.length()),
                    Map.of("Name", ChickPkgIndex.FILE_NAME, "Hash", SUB, "Type", 2, "Size", packIndex.length()),
                    Map.of("Name", "song.bms", "Hash", SONG, "Type", 2, "Size", CHART.length())));
            node.bodies.put(ROOT + "/chick-pkg.toml", META);
            node.bodies.put(ROOT + "/" + ChickPkgIndex.FILE_NAME, packIndex);
            node.bodies.put(ROOT + "/song.bms", CHART);

            var sync = svc.syncSubscriptions("pack", null, null);
            var held = State.load(data).peerState(node.peerId).packages.get("pack");
            check(sync.get(0).warnings().stream().anyMatch(w -> w.contains("unresolved legacy"))
                    && node.callsOf("pin/rm").isEmpty(), "legacy resolution failure withholds all removals");
            check(ROOT.equals(held.pinnedCid) && !held.directPins.contains(ROOT)
                    && "recursive".equals(node.pins.get(ROOT)), "deferred downgrade still records recursive root");
            check(held.directPins.containsAll(List.of(oldPath, shared))
                    && SUB.equals(held.resolvedPins.get(oldPath)) && SONG.equals(held.resolvedPins.get(shared)),
                    "all obsolete paths and cached CIDs survive reload");
            expectThrows(PackageService.PolicyRefusedException.class, "legacy path blocks raw unpin",
                    () -> svc.unpinRawCid(ROOT_CID));

            node.hooks.put("pin/ls", (ex, q) -> {
                if (!List.of(legacy).equals(q.get("arg"))) return false;
                sendText(ex, 200, JsonCodec.stringify(Map.of("Keys", Map.of(SONG, Map.of("Type", "recursive")))));
                return true;
            });
            svc.syncSubscriptions("pack", null, null);
            var retried = State.load(data);
            var after = retried.peerState(node.peerId).packages.get("pack");
            check(after.directPins.contains(ROOT) && "direct".equals(node.pins.get(ROOT)),
                    "retry completes recursive to direct downgrade");
            check(!after.directPins.contains(oldPath) && !after.resolvedPins.containsKey(oldPath)
                    && !node.pins.containsKey(SUB), "retry unpins obsolete CID using retained resolution");
            check(SONG.equals(retried.legacyUnattributed.get("legacy").resolvedPins.get(legacy))
                    && node.pins.containsKey(SONG), "shared legacy leaf remains protected");
            expectThrows(PackageService.PolicyRefusedException.class, "resolved legacy pin", () -> svc.unpinRawCid(SONG));

            // An orphan's only root must also remain attributable while its release is deferred.
            var orphan = new State.PeerPinRecord();
            orphan.pinnedCid = ROOT_CID;
            orphan.resolvedPins.put(ROOT_CID, ROOT_CID);
            retried.peerState(node.peerId).packages.put("removed", orphan);
            retried.legacyUnattributed.get("legacy").resolvedPins.clear();
            retried.save(data);
            node.pins.put(ROOT_CID, "recursive");
            var resolver = node.hooks.remove("pin/ls");
            check(!svc.unpinSubscription("removed").ownershipReleased(), "withheld release is incomplete");
            var pending = State.load(data).peerState(node.peerId).packages.get("removed");
            check(pending.directPins.contains(ROOT_CID) && ROOT_CID.equals(pending.resolvedPins.get(ROOT_CID)),
                    "withheld old root stays in orphan bookkeeping");
            node.hooks.put("pin/ls", resolver);
            check(svc.unpinSubscription("removed").ownershipReleased() && !node.pins.containsKey(ROOT_CID),
                    "retry releases previously withheld orphan root");
        }
    }
}
