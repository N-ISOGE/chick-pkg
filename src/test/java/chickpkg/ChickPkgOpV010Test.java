package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.pkg.ChickPkgConfig.State;
import chickpkg.util.AtomicFiles;
import chickpkg.util.DebugLog;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static chickpkg.ChickPkgTestSuite.*;

/** WAL/data lock separation and the read-only diagnostic export. */
final class ChickPkgOpV010Test {
    private static final String CID = "b" + "a".repeat(58);
    private static final String OTHER_CID = "b" + "c".repeat(58);
    private static final String PEER = "12D3KooWabcdefghijklmnopqrstuvwxyz";
    private static final String TOKEN_ENV = "CHICKPKG_TEST_TOKEN";

    static void runAll() throws Exception {
        Path root = Files.createTempDirectory("op-v010");
        try {
            lockHierarchy(root.resolve("locks-data"));
            recoveryOrder(root.resolve("recovery"));
            transferOutsideDataLock(root.resolve("sync"), true);
            transferOutsideDataLock(root.resolve("download"), false);
            configChangeDuringTransfer(root.resolve("changed"));
            diagOnline(root.resolve("online"));
            diagOfflineAndSecrets(root.resolve("offline"));
            diagInvalidConfigToken(root.resolve("invalid-token"));
            diagLogBounds(root.resolve("log-bounds"));
            diagLegacyReadOnly(root.resolve("legacy"));
            diagJournal(root.resolve("journal"));
            diagOut(root.resolve("out"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    // ---- locks ----

    private static void refusedOrder(String label, TestBody body) throws Exception {
        try {
            body.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError(label + " must be refused");
    }

    private static void lockHierarchy(Path data) throws Exception {
        Path wal = data.resolve("locks/wal.lock");
        try (var l0 = AtomicFiles.acquireDataLock(data)) {
            refusedOrder("L0 -> WAL", () -> AtomicFiles.acquireWalLock(data).close());
            refusedOrder("L0 -> IPNS", () -> AtomicFiles.acquireIpnsLock(data, "k51test", null).close());
        }
        try (var l1 = AtomicFiles.acquireWalLock(data)) {
            refusedOrder("WAL -> IPNS", () -> AtomicFiles.acquireIpnsLock(data, "k51test", null).close());
            var l0 = AtomicFiles.acquireDataLock(data, 0L, null);
            check(AtomicFiles.holdsWalLock(data.resolve("x/..")) && AtomicFiles.holdsDataLock(data), "WAL -> L0 tracked");
            l0.close();
            l0.close();
            check(!AtomicFiles.holdsDataLock(data) && AtomicFiles.holdsWalLock(data), "L0 release is idempotent");
            try (var again = AtomicFiles.acquireDataLock(data, 0L, null)) {
                l0.close();
                check(AtomicFiles.holdsDataLock(data), "a stale close does not untrack the next holder");
            }
            expectIOException("already in progress", () -> AtomicFiles.acquireWalLock(data, 0L, null));
            check(AtomicFiles.holdsWalLock(data), "a refused re-entry keeps the first hold");
        }
        check(Files.isRegularFile(wal), "wal.lock is permanent");
        try (var l1 = AtomicFiles.acquireIpnsLock(data, "k51test", null)) {
            refusedOrder("IPNS -> WAL", () -> AtomicFiles.acquireWalLock(data).close());
            AtomicFiles.acquireDataLock(data, 0L, null).close();
        }

        // Two directories nest, and releasing one keeps the other tracked.
        Path second = data.resolveSibling("locks-other");
        try (var outer = AtomicFiles.acquireDataLock(data)) {
            AtomicFiles.acquireDataLock(second).close();
            refusedOrder("L0 -> WAL after nested release", () -> AtomicFiles.acquireWalLock(second).close());
        }

        // Released on another thread: the acquiring thread must not stay marked as a holder.
        var moved = AtomicFiles.acquireDataLock(data);
        var closer = new FutureTask<Void>(() -> {
            moved.close();
            return null;
        });
        new Thread(closer).start();
        closer.get(10, TimeUnit.SECONDS);
        check(!AtomicFiles.holdsDataLock(data), "released on another thread");
        AtomicFiles.acquireWalLock(data).close();
        check(Files.isRegularFile(wal), "wal.lock is still present");
    }

    private static void writeJournal(Path data, String stage) throws IOException {
        Files.createDirectories(data);
        Files.writeString(data.resolve("tx.journal"), JsonCodec.stringify(Map.of("schemaVersion", 3, "stage", stage,
                "packageId", "SECRET_PACKAGE", "packageName", "Pack", "ipfsRoot", data.resolve("ipfs").toString(),
                "backups", List.of(), "createdTargets", List.of("SECRET_PATH/song.bms"))));
    }

    private static void recoveryOrder(Path data) throws Exception {
        var updater = new WalUpdater(data, data.resolve("ipfs"), null);
        var executor = Executors.newSingleThreadExecutor();
        try (var wal = AtomicFiles.acquireWalLock(data)) {
            check(!executor.submit(updater::recoverIfNeeded).get(1, TimeUnit.SECONDS),
                    "without a journal, recovery does not wait for a running transfer");
        } finally {
            executor.shutdownNow();
        }
        writeJournal(data, "STAGING");
        try (var l0 = AtomicFiles.acquireDataLock(data)) {
            refusedOrder("recovery under L0 only", updater::recoverIfNeeded);
        }
        try (var lock = ChickPkgConfig.acquireDataLock(data)) {
            check(AtomicFiles.holdsWalLock(data) && updater.recoverIfNeeded(), "manual recovery locks WAL first");
        }
        check(!AtomicFiles.holdsWalLock(data) && !AtomicFiles.holdsDataLock(data), "both locks released");
        writeJournal(data, "STAGING");
        check(updater.recoverIfNeeded() && Files.notExists(data.resolve("tx.journal")), "standalone recovery");
    }

    /** A served package whose chart transfer blocks until {@link #release} is called. */
    private static final class Transfer implements AutoCloseable {
        final OpKubo node = new OpKubo();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final ExecutorService executor = Executors.newCachedThreadPool();
        final PackageService service;
        final String sha256;

        Transfer(Path data) throws Exception {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack", "pack", CID, true));
            cfg.save(data);
            Path keys = data.resolveSibling(data.getFileName() + "-keys");
            var key = ChickPkgKeyStore.generateKey(keys, "author", KeyScope.publisher);
            var pack = consumerPack(data.resolveSibling(data.getFileName() + "-source"), "pack", CID, "",
                    Map.of("song/a.bms", "#TITLE " + data.getFileName() + "\n"), key, keys, node.bodies, node.ls);
            sha256 = pack.index().charts().get(0).sha256();
            node.hooks.put("cat", (ex, q) -> {
                if (!q.get("arg").get(0).endsWith("a.bms")) return false;
                entered.countDown();
                try {
                    gate.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            });
            service = new PackageService(data, data);
        }

        void release() { gate.countDown(); }

        @Override
        public void close() {
            release();
            executor.shutdownNow();
            node.close();
        }
    }

    private static void transferOutsideDataLock(Path data, boolean sync) throws Exception {
        try (var transfer = new Transfer(data)) {
            var svc = transfer.service;
            Callable<Object> job = sync ? () -> svc.syncSubscriptions(null, null, null)
                    : () -> svc.downloadByRequest(transfer.sha256, null, CID, null, null, null, null);
            var running = transfer.executor.submit(job);
            check(transfer.entered.await(20, TimeUnit.SECONDS), "transfer in flight");

            long t = System.nanoTime();
            try (var l0 = AtomicFiles.acquireDataLock(data, 200, null)) {
                check(System.nanoTime() - t < TimeUnit.SECONDS.toNanos(1), "L0 is free during the transfer");
            }
            check(Files.notExists(data.resolve("tx.journal")), "no journal before the commit");
            try {
                AtomicFiles.acquireWalLock(data, 100, null).close();
                throw new AssertionError("WAL lock must stay held during the transfer");
            } catch (AtomicFiles.LockBusyException expected) {
                // Held by the transfer.
            }
            expectIOException(sync ? "already in progress" : "Data lock busy", job::call);
            // A short write during the transfer must survive the commit.
            svc.acknowledgePeer(transfer.node.peerId);

            String folder = sync ? "pack" : "cid-" + CID.substring(0, 16);
            Path chart = data.resolve("ipfs").resolve(folder).resolve("song/a.bms");
            try (var l0 = AtomicFiles.acquireDataLock(data)) {
                transfer.release();
                Thread.sleep(400);
                check(!running.isDone() && Files.notExists(chart), "the commit waits for L0");
            }
            running.get(30, TimeUnit.SECONDS);
            var state = State.load(data);
            check(Files.isRegularFile(chart) && state.packages.get(folder).lifecycle == ChickPkgConfig.PackageLifecycle.INSTALLED
                    && Files.notExists(data.resolve("tx.journal"))
                    && Files.notExists(data.resolve("ipfs/.staging-" + folder)), "clean commit");
            check(transfer.node.peerId.equals(state.lastActivePeerId), "concurrent state write preserved");
            AtomicFiles.acquireWalLock(data, 0L, null).close();
            check(Files.isRegularFile(data.resolve("locks/wal.lock")), "wal.lock kept after the operation");
        }
    }

    private static void configChangeDuringTransfer(Path data) throws Exception {
        try (var transfer = new Transfer(data)) {
            var running = transfer.executor.submit(() -> transfer.service.syncSubscriptions(null, null, null));
            check(transfer.entered.await(20, TimeUnit.SECONDS), "transfer in flight");
            ChickPkgConfig.update(data, cfg -> cfg.includeBga = false);
            transfer.release();
            try {
                running.get(30, TimeUnit.SECONDS);
                throw new AssertionError("stale configuration must not be committed");
            } catch (ExecutionException e) {
                check(e.getCause().getMessage().contains("Configuration changed"), "unexpected failure: " + e.getCause());
            }
            check(Files.notExists(data.resolve("ipfs/pack")) && Files.notExists(data.resolve("ipfs/.staging-pack"))
                    && Files.notExists(data.resolve("tx.journal")), "refused commit leaves no trace");
            transfer.service.syncSubscriptions(null, null, null);
            check(Files.isRegularFile(data.resolve("ipfs/pack/song/a.bms")), "retry installs");
        }
    }

    // ---- diagnostic export ----

    private static String cli(Path data, int exit, String... args) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(),
                "--data-dir", data.toString(), "--game-dir", data.toString(), "--cli", "diag-export"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put(TOKEN_ENV, "SECRET_ENVTOK");
        var process = builder.start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        check(process.waitFor() == exit, "diag-export exit " + process.exitValue() + ": " + out);
        return out;
    }

    /** Content and modification time of every file, so new lock files are detected too. */
    private static Map<String, String> snapshot(Path data) throws IOException {
        var result = new TreeMap<String, String>();
        try (var walk = Files.walk(data)) {
            for (Path p : walk.filter(Files::isRegularFile).toList())
                result.put(data.relativize(p).toString(), Files.getLastModifiedTime(p) + " "
                        + Base64.getEncoder().encodeToString(Files.readAllBytes(p)));
        }
        return result;
    }

    private static Map<String, Object> report(String raw) throws IOException {
        var report = JsonCodec.parseObject(raw);
        check(report.keySet().equals(Set.of("ok", "version", "os", "policy", "reconcile", "journal", "debugLogTail"))
                && Boolean.TRUE.equals(report.get("ok")) && "0.1.0".equals(report.get("version")), "report shape");
        check(Map.of("name", System.getProperty("os.name"), "version", System.getProperty("os.version"),
                "arch", System.getProperty("os.arch")).equals(report.get("os")), "OS fields");
        check(JsonCodec.asObject(report, "policy").keySet()
                .equals(Set.of("seeding", "include_bga", "preserve_orig", "debug_log")), "policy fields");
        check(JsonCodec.asObject(report, "reconcile").keySet()
                .equals(Set.of("nodeState", "peerId", "packages", "published")), "reconcile fields");
        return report;
    }

    private static State diagnosticState() {
        var state = new State();
        var rec = new State.PackageRecord();
        rec.id = "pack";
        rec.name = "Pack";
        rec.address = "https://example.org/?token=SECRET_ADDRESS";
        rec.lastCid = CID;
        rec.installedScope = "PARTIAL";
        rec.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
        rec.files.put("SECRET_FILE.bms", new State.ManagedFile("0".repeat(64), 1, ChickPkgManifest.Category.CHART, false));
        state.packages.put(rec.id, rec);
        var pins = new State.PeerPinRecord();
        pins.pinnedCid = OTHER_CID;
        state.peerState(PEER).packages.put(rec.id, pins);
        var pub = new State.PublishedRecord();
        pub.id = "pub";
        pub.cid = OTHER_CID;
        pub.localDir = "SECRET_MISSING_DIR";
        state.published.put(pub.id, pub);
        return state;
    }

    private static void checkReconcile(Map<String, Object> report, String node, String peer,
            List<String> packageDrifts, List<String> publishedDrifts) {
        var pack = Map.of("id", "pack", "installedScope", "PARTIAL", "lastCid", "baaaaaaa...aaaaaa",
                "drifts", packageDrifts);
        var pub = Map.of("id", "pub", "cid", "bccccccc...cccccc", "drifts", publishedDrifts);
        check(Map.of("nodeState", node, "peerId", peer, "packages", List.of(pack), "published", List.of(pub))
                .equals(report.get("reconcile")), "reconcile summary: " + report.get("reconcile"));
    }

    private static boolean respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
        return true;
    }

    private static void diagOnline(Path data) throws Exception {
        try (var node = new OpKubo()) {
            node.hooks.put("id", (ex, q) -> respond(ex, 200, JsonCodec.stringify(Map.of("ID", PEER))));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.seeding = ChickPkgConfig.Seeding.installed_only;
            cfg.includeBga = false;
            cfg.save(data);
            diagnosticState().save(data);

            var before = snapshot(data);
            String raw = cli(data, 0);
            check(before.equals(snapshot(data)), "online export changes and creates no files");
            var report = report(raw);
            check(Files.readString(Path.of("build.gradle.kts")).contains("\nversion = \"" + report.get("version") + "\""),
                    "version matches the build");
            check(Map.of("seeding", "installed_only", "include_bga", false, "preserve_orig", true, "debug_log", false)
                    .equals(report.get("policy")), "policy fields only: " + report.get("policy"));
            checkReconcile(report, "ONLINE", "12D3KooW...uvwxyz", List.of("DRIFT_PIN", "LOCAL_DRIFT"), List.of("LOCAL_DRIFT"));
            check(!raw.contains(CID) && !raw.contains(OTHER_CID) && !raw.contains(PEER) && !raw.contains("SECRET_")
                    && !raw.contains(node.endpoint()), "only shortened identifiers: " + raw);
            check(Map.of("present", false).equals(report.get("journal")), "no journal");
            check(List.of().equals(report.get("debugLogTail")), "absent log");
            var readOnly = Set.of("version", "diag/healthy", "id", "key/list", "pin/ls", "files/stat");
            check(!node.calls.isEmpty() && node.calls.stream().allMatch(c -> readOnly.contains(c.substring(0, c.indexOf(' ')))),
                    "read-only RPCs: " + node.calls);

            node.hooks.put("key/list", (ex, q) -> respond(ex, 500, "SECRET_RESPONSE"));
            node.hooks.put("pin/ls", (ex, q) -> respond(ex, 500, "SECRET_RESPONSE"));
            String failed = cli(data, 0);
            check(!failed.contains("SECRET_") && !failed.contains(node.endpoint()), "response bodies are withheld");
            checkReconcile(report(failed), "DEGRADED", "12D3KooW...uvwxyz", List.of("LOCAL_DRIFT"), List.of("LOCAL_DRIFT"));
            node.hooks.remove("key/list");
            node.hooks.remove("pin/ls");

            new PackageService(data, data).reconcile(null, false, null);
            var saved = State.load(data);
            check(PEER.equals(saved.lastActivePeerId) && saved.lastReconciledEpochMs > 0, "normal reconcile still persists");
        }
    }

    private static void diagOfflineAndSecrets(Path data) throws Exception {
        int port;
        try (var unused = new ServerSocket(0)) {
            port = unused.getLocalPort();
        }
        var key = ChickPkgKeyStore.generateKey(data, "author", KeyScope.publisher);
        Files.writeString(data.resolve("keys/extra.pem"), "-----BEGIN PRIVATE KEY-----\nSECRET_KEYFILE\n");
        String config = "# Authorization: Bearer SECRET_BEARER_CFG\n# X-API-Key: SECRET_APIKEY_CFG\n"
                + "[kubo]\nrpc_url = \"http://127.0.0.1:" + port + "/?token=SECRET_QTOK\"\n"
                + "auth_token_env = \"" + TOKEN_ENV + "\"\n"
                + "[policy]\nseeding = \"full_pack\"\ndebug_log = true\npreserve_orig = false\n";
        Files.writeString(data.resolve("config.toml"), config);
        diagnosticState().save(data);

        var log = new StringBuilder("SECRET_OLDEST ").append("x".repeat(300 * 1024)).append('\n');
        for (int i = 0; i < 250; i++) log.append("2026-01-01T00:00:00Z [cli:1] filler ").append(i).append('\n');
        for (String secret : List.of("Authorization: Bearer SECRET_BEARER", "Bearer SECRET_BARE", "X-API-Key: SECRET_APIKEY",
                "-----BEGIN PRIVATE KEY----- SECRET_PEM", "GET /x?token=SECRET_LOGTOK", "GET /x?a=1&access_token=SECRET_ACCESS",
                "GET /x?api_key=SECRET_QKEY&auth=SECRET_QAUTH", "\"privateKeyPkcs8B64\":\"" + key.privateKeyPkcs8B64() + "\"",
                "env value SECRET_ENVTOK")) log.append("2026-01-01T00:00:01Z [cli:1] ").append(secret).append('\n');
        // A raw multi-line block, which the logger itself never writes.
        log.append("-----BEGIN PRIVATE KEY-----\n").append("SECRET_BLOCK\n").append("-----END PRIVATE KEY-----\n")
                .append("2026-01-01T00:00:02Z [cli:1] last entry\n");
        Files.writeString(data.resolve("debug.log"), log);

        var before = snapshot(data);
        String raw = cli(data, 0);
        check(before.equals(snapshot(data)), "offline export changes and creates no files");
        check(!raw.contains("SECRET_") && !raw.contains(key.privateKeyPkcs8B64()) && !raw.contains("PRIVATE KEY")
                && !raw.contains("rpc_url") && !raw.contains(TOKEN_ENV), "no secrets: " + raw);
        var report = report(raw);
        checkReconcile(report, "KUBO_OFFLINE", "", List.of("LOCAL_DRIFT"), List.of("LOCAL_DRIFT"));
        check("full_pack".equals(JsonCodec.asObject(report, "policy").get("seeding")), "offline policy");
        var tail = JsonCodec.asList(report, "debugLogTail");
        check(tail.size() == 200 && tail.get(tail.size() - 1).toString().endsWith("last entry")
                && tail.stream().anyMatch(l -> l.toString().contains("[REDACTED]")), "bounded, redacted tail: " + tail.size());

        // A window that starts inside a key block has no BEGIN line to match.
        Files.writeString(data.resolve("debug.log"), "SECRET_CUT\n-----END PRIVATE KEY-----\n2026-01-01T00:00:00Z ok\n");
        // An endpoint that configuration loading rejects, and state that cannot be parsed.
        Files.writeString(data.resolve("config.toml"), config.replace("http://127.0.0.1", "ftp://SECRET_USER:SECRET_PASS@host"));
        Files.writeString(data.resolve("state.json"), "{SECRET_STATE");
        raw = cli(data, 0);
        report = report(raw);
        check(!raw.contains("SECRET_") && raw.contains("KUBO_OFFLINE")
                && "full_pack".equals(JsonCodec.asObject(report, "policy").get("seeding"))
                && Map.of("nodeState", "KUBO_OFFLINE", "peerId", "", "packages", List.of(), "published", List.of())
                .equals(report.get("reconcile")), "invalid files: " + raw);

        Path missing = data.resolveSibling("missing");
        cli(missing, 0);
        check(Files.notExists(missing), "an absent data directory is not created");
    }

    private static void diagInvalidConfigToken(Path data) throws Exception {
        Files.createDirectories(data);
        diagnosticState().save(data);
        Files.writeString(data.resolve("debug.log"), "opaque SECRET_ENVTOK via " + TOKEN_ENV + "\n");
        for (String invalid : List.of("rpc_url = 'ftp://invalid'\n",
                "[[subscriptions]]\nenabled = 'invalid'\n", "[policy]\nseeding = 'invalid'\n")) {
            Files.writeString(data.resolve("config.toml"), "[kubo]\nauth_token_env = '" + TOKEN_ENV + "'\n" + invalid);
            var before = snapshot(data);
            String raw = cli(data, 0);
            var report = report(raw);
            checkReconcile(report, "KUBO_OFFLINE", "", List.of(), List.of());
            check(!raw.contains("SECRET_ENVTOK") && !raw.contains(TOKEN_ENV)
                    && List.of("opaque [REDACTED] via [REDACTED]").equals(report.get("debugLogTail")),
                    "fallback redacts raw environment value and name, retaining the entry");
            check(before.equals(snapshot(data)), "invalid config export leaves files intact");
        }
    }

    private static void diagLogBounds(Path data) throws Exception {
        Files.createDirectories(data);
        Path file = data.resolve("debug.log");
        Files.createDirectory(file);
        check(List.of().equals(report(cli(data, 0)).get("debugLogTail")), "non-regular log");
        Files.delete(file);

        // Each complete line including LF occupies 512 UTF-8 bytes. Keep exactly the last 64 KiB.
        String row = "가".repeat(170) + "x";
        Files.writeString(file, "older\n" + (row + "\n").repeat(128));
        check(Collections.nCopies(128, row).equals(report(cli(data, 0)).get("debugLogTail")),
                "keep whole lines at the 64 KiB boundary");

        // These 150 lines fit before sanitization, but only 149 fit after token replacement.
        String prefix = "가".repeat(140) + "?token=";
        Files.writeString(file, (prefix + "x\n").repeat(150));
        var tail = JsonCodec.asList(report(cli(data, 0)), "debugLogTail");
        check(Collections.nCopies(149, prefix + "[REDACTED]").equals(tail), "bound sanitized UTF-8 output");
    }

    private static void diagLegacyReadOnly(Path data) throws Exception {
        try (var node = new OpKubo()) {
            Files.createDirectories(data);
            Files.writeString(data.resolve("config.toml"), "[kubo]\nrpc_url = '" + node.endpoint() + "'\n");
            Files.writeString(data.resolve("state.json"), "{\"schemaVersion\":1,\"packages\":{}}");
            var before = snapshot(data);
            DebugLog.configure(data, "cli", true);
            try {
                new PackageService(data, data).reconcileReadOnly(null);
                check(DebugLog.isEnabled(), "audit restores debug logging");
            } finally {
                DebugLog.configure(null, "cli", false);
            }
            check(!node.calls.isEmpty() && before.equals(snapshot(data)),
                    "read-only audit neither creates locks or logs nor migrates v1");
        }
    }

    private static void diagJournal(Path data) throws Exception {
        Path journal = data.resolve("tx.journal");
        for (String stage : List.of("MOVED_NEW", "COMMITTED")) {
            writeJournal(data, stage);
            var before = snapshot(data);
            String raw = cli(data, 0);
            check(before.equals(snapshot(data)), "journal is neither recovered nor changed");
            check(Map.of("present", true, "valid", true, "stage", stage, "kind", "apply")
                    .equals(report(raw).get("journal")), "journal summary: " + raw);
            check(!raw.contains("SECRET_") && !raw.contains("ipfsRoot") && !raw.contains("createdTargets"), "no raw journal: " + raw);
        }
        for (String kind : List.of("apply", "append")) {
            var tx = new LinkedHashMap<String, Object>();
            tx.put("schemaVersion", 3);
            tx.put("kind", kind);
            tx.put("stage", "MOVED_NEW");
            tx.put("packageName", "SECRET_PACK");
            tx.put("ipfsRoot", data.resolve("SECRET_ROOT").toString());
            if ("append".equals(kind)) {
                tx.put("stagingDir", ".staging-diff-123");
                tx.put("createdTargets", List.of("SECRET_PACK/SECRET_FILE.bms"));
                tx.put("origBackups", List.of(Map.of("target", "SECRET_PACK/x", "backup", "SECRET_PACK/x.orig")));
            }
            Files.writeString(journal, JsonCodec.stringify(tx));
            var before = snapshot(data);
            String raw = cli(data, 0);
            check(Map.of("present", true, "valid", true, "stage", "MOVED_NEW", "kind", kind)
                    .equals(report(raw).get("journal")), "valid " + kind + " journal");
            check(!raw.contains("SECRET_") && !raw.contains(".staging-diff-") && before.equals(snapshot(data)),
                    "journal paths withheld and transaction unchanged");
        }
        Files.writeString(journal, "{SECRET_JOURNAL");
        String raw = cli(data, 0);
        check(Map.of("present", true, "valid", false).equals(report(raw).get("journal"))
                && !raw.contains("SECRET_"), "corrupt journal: " + raw);
        Files.delete(journal);
        Files.createDirectory(journal);
        check(Map.of("present", true, "valid", false).equals(report(cli(data, 0)).get("journal")), "non-regular journal");
    }

    private static void diagOut(Path data) throws Exception {
        Files.createDirectories(data);
        Files.writeString(data.resolve("config.toml"), "[policy]\nseeding = \"none\"\n");
        Files.writeString(data.resolve("state.json"), "{\"schemaVersion\":2}");
        var before = snapshot(data);
        Path target = Files.createDirectory(data.resolveSibling("reports")).resolve("diag.json");
        String confirmation = cli(data, 0, "--out", target.toString());
        check(Map.of("ok", true, "path", target.toString()).equals(JsonCodec.parseObject(confirmation)), confirmation);
        check(report(cli(data, 0)).equals(report(Files.readString(target, StandardCharsets.UTF_8))), "same report in file");
        Files.writeString(target, "keep");
        check(cli(data, 1, "--out", target.toString()).contains("already exist")
                && "keep".equals(Files.readString(target)), "never overwrite existing output");
        try (var files = Files.list(target.getParent())) {
            check(files.toList().equals(List.of(target)), "no temporary files");
        }
        Path sensitive = target.resolveSibling("Bearer SECRET_PATH.json");
        String receipt = cli(data, 0, "--out", sensitive.toString());
        check(Files.isRegularFile(sensitive) && !receipt.contains("SECRET_PATH")
                && Map.of("ok", true, "path", DebugLog.sanitize(sensitive.toString())).equals(JsonCodec.parseObject(receipt)),
                "redact credentials in the output confirmation");
        Files.createDirectory(data.resolve("custom"));
        for (String own : List.of("config.toml", "state.json", "tx.journal", "keys/x.json", "locks/wal.lock",
                "report.json", "custom/report.json", "custom/../report.json"))
            check(Boolean.FALSE.equals(JsonCodec.parseObject(cli(data, 1, "--out", data.resolve(own).toString())).get("ok")),
                    "refuses " + own);
        check(cli(data, 1, "--out", data.toString()).contains("already exist"), "refuses a directory");
        check(cli(data, 1, "--id", "x").contains("Invalid option"), "unknown option");
        cli(data, 2, "--out");
        check(before.equals(snapshot(data)), "--out leaves the data directory unchanged");

        Path victim = DiagnosticExporter.checkTarget(data, data.resolveSibling("victim.txt").toString());
        Files.writeString(victim, "keep");
        expectIOException("already exist", () -> DiagnosticExporter.write(victim, Map.of()));
        check("keep".equals(Files.readString(victim)), "CREATE_NEW protects a file created during the audit");
        Path link = data.resolveSibling("link.json");
        try {
            Files.createSymbolicLink(link, victim);
        } catch (IOException | UnsupportedOperationException unavailable) {
            System.out.println("[SKIP] symbolic link checks: links cannot be created by this account");
            return;
        }
        check(cli(data, 1, "--out", link.toString()).contains("already exist") && Files.isSymbolicLink(link)
                && "keep".equals(Files.readString(victim)), "refuses a symbolic link");
        Files.delete(link);
        Files.createSymbolicLink(link, data.resolve("custom"));
        check(cli(data, 1, "--out", link.resolve("report.json").toString()).contains("outside dataDir")
                && before.equals(snapshot(data)), "refuses real parent within dataDir");
        Files.createSymbolicLink(data.resolve("debug.log"), victim);
        check(JsonCodec.asList(JsonCodec.parseObject(cli(data, 0)), "debugLogTail").isEmpty(), "linked log is skipped");
        // The tree cleanup refuses links.
        Files.delete(link);
        Files.delete(data.resolve("debug.log"));
    }
}
