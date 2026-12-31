package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.rpc.StdioDaemon;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static chickpkg.crypto.KeyScope.package_scope;
import static chickpkg.crypto.KeyScope.publisher;

/** Group 35. Run with the test runtime classpath alongside ChickPkgTestSuite. */
public final class ChickPkgTest {
    private static final String CID = "b" + "a".repeat(58);
    private static final String NEXT = "b" + "b".repeat(58);
    private static final String DIFF = "b" + "c".repeat(58);
    private static final String META = "schema = 1\nid = 'sample'\nname = 'Sample'\nversion = '2026-12-29-r1'\n";
    private static final String SONG = "#TITLE Sample\n";

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("[PASS] Hardening regression suite (Group 35)");
    }

    public static void runAll() throws Exception {
        Path root = Files.createTempDirectory("hardening");
        try (var node = new Node()) {
            keys(root.resolve("keys-test"));
            recovery(root.resolve("wal"));
            publication(root.resolve("publication"), node);
            downloads(root.resolve("consumer"), node);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private interface Action { void run() throws Exception; }

    private static void refused(String reason, Action action) throws Exception {
        try {
            action.run();
        } catch (IOException e) {
            if (e.getMessage().contains(reason)) return;
            throw new AssertionError("Expected " + reason, e);
        }
        throw new AssertionError("Expected refusal: " + reason);
    }

    private static Map<String, Object> cli(Path data, int exit, String... args) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(), "--data-dir", data.toString(),
                "--game-dir", data.toString(), "--cli"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        process.getOutputStream().close();
        String json = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        check(process.waitFor() == exit, args[0] + " exit code: " + json);
        return JsonCodec.parseObject(json);
    }

    private static Path pack(Path data) throws IOException {
        Path path = Files.createDirectories(data.resolveSibling(data.getFileName() + "-source"));
        Files.writeString(path.resolve(ChickPkgToml.FILE_NAME), META);
        Files.writeString(path.resolve("song.bms"), SONG);
        return path;
    }

    private static void keys(Path data) throws Exception {
        var pub = ChickPkgKeyStore.generateKey(data, "foo", publisher);
        var pointer = ChickPkgKeyStore.generateKey(data, "foo.meta", package_scope, "other-pack");
        check(!pointer.keyId().endsWith(".meta") && ChickPkgKeyStore.listProfiles(data).size() == 2,
                "display name cannot collide with a sidecar");
        var third = ChickPkgKeyStore.generateKey(data, "third", publisher);
        ChickPkgKeyStore.renameProfile(data, third.keyId(), "renamed");
        refused("already exists", () -> ChickPkgKeyStore.generateKey(data, third.keyId(), publisher));
        refused("Invalid recovery code format", () -> ChickPkgKeyStore.importRecoveryCode(
                data, "chickpkg-key-v1:" + "!".repeat(16385), null));
        Path source = pack(data);
        var result = cli(data, 1, "sign", "--dir", source.toString(), "--key", pub.keyId(),
                "--ipns-key", pointer.keyId());
        check(result.get("error").toString().contains("Key already bound to other-pack")
                && Files.notExists(source.resolve(ChickPkgIndex.FILE_NAME)), "sign refuses foreign binding");
        var delegated = ChickPkgKeyStore.generateKey(data, "delegated", package_scope);
        cli(data, 0, "sign", "--dir", source.toString(), "--key", pub.keyId(), "--ipns-key", delegated.keyId());
        check("sample".equals(ChickPkgKeyStore.loadKey(data, delegated.keyId()).boundPackageId()), "first binding");
        var duplicate = ChickPkgKeyStore.generateKey(data, "duplicate", package_scope);
        var collision = cli(data, 1, "sign", "--dir", source.toString(), "--key", pub.keyId(),
                "--ipns-key", duplicate.keyId());
        check(collision.get("error").toString().contains("Package already bound"), "reverse binding check");

        var envelope = LocalPackageSigner.signLocalPackage(source, pub);
        var fields = new LinkedHashMap<>(envelope.toMap());
        fields.put("delegated_ipns", "");
        refused("Invalid delegated_ipns", () -> PackageSigner.parseEnvelope(JsonCodec.stringify(fields)));
        fields.put("delegated_ipns", "k51Q" + pointer.ipnsId().substring(4));
        refused("IPNS CIDv1", () -> PackageSigner.parseEnvelope(JsonCodec.stringify(fields)));

        Path dir = ChickPkgKeyStore.keysDir(data);
        for (var key : List.of(pub, pointer)) {
            Path path = dir.resolve(key.keyId() + ".meta.json");
            String original = Files.readString(path);
            var tampered = JsonCodec.parseObject(original);
            if (key == pub) tampered.put("key_scope", "package");
            else tampered.put("bound_package_id", "sample");
            Files.writeString(path, JsonCodec.stringify(tampered));
            refused("metadata/secret mismatch", () -> ChickPkgKeyStore.loadKey(data, key.keyId()));
            refused(key == pub ? "offline-only" : "metadata/secret mismatch", () -> ChickPkgKeyStore.toPkcs8Pem(key));
            Files.writeString(path, original);
        }

        Path secret = dir.resolve(third.keyId() + ".json");
        Path sidecar = dir.resolve(third.keyId() + ".meta.json");
        byte[] orphan = Files.readAllBytes(secret);
        try (var watcher = dir.getFileSystem().newWatchService()) {
            dir.register(watcher, StandardWatchEventKinds.ENTRY_DELETE);
            ChickPkgKeyStore.deleteProfile(data, third.keyId());
            var deletion = watcher.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            check(deletion != null && secret.getFileName().equals(deletion.pollEvents().get(0).context())
                    && Files.notExists(secret) && Files.notExists(sidecar), "delete secret before metadata");
        }
        Files.write(secret, orphan);
        check(ChickPkgKeyStore.listProfiles(data).stream().noneMatch(k -> k.keyId().equals(third.keyId())),
                "orphan schema 2 secret is not a legacy profile");
        refused("Missing or invalid keystore metadata", () -> ChickPkgKeyStore.loadKey(data, third.keyId()));
    }

    private static void recovery(Path data) throws Exception {
        var cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = "http://127.0.0.1:1";
        cfg.save(data);
        Path ipfs = cfg.resolveIpfsRoot(data);
        Path chart = Files.writeString(Files.createDirectories(ipfs.resolve("Pack")).resolve("song.bms"), SONG);
        Files.writeString(Files.createDirectories(ipfs.resolve(".staging-Pack/rollback")).resolve("song.bms"), SONG);
        Files.setLastModifiedTime(chart, FileTime.fromMillis(1234567800000L));
        var before = Files.getLastModifiedTime(chart);
        var journal = new LinkedHashMap<String, Object>();
        journal.put("schemaVersion", 3);
        journal.put("stage", "BACKUP_OLD");
        journal.put("packageId", "pending");
        journal.put("packageName", "Pack");
        journal.put("ipfsRoot", ipfs.toString());
        journal.put("backups", List.of("song.bms"));
        journal.put("createdTargets", List.of());
        journal.put("prevRecord", null);
        Path tx = Files.writeString(data.resolve("tx.journal"), JsonCodec.stringify(journal));
        cfg.subscriptions.add(new ChickPkgConfig.Subscription("disabled", "Disabled", CID, false));
        cfg.save(data);
        String raw = Files.readString(data.resolve("state.json"));
        check(raw.contains("disabled") && !raw.contains("pending") && !raw.contains("RECOVERY_PENDING"),
                "config save must not persist a synthetic recovery record");
        String config = Files.readString(data.resolve("config.toml"));
        cfg.ipfsRoot = "different";
        refused("ipfs_root", () -> cfg.save(data));
        check(config.equals(Files.readString(data.resolve("config.toml"))), "root change leaves config intact");
        ChickPkgConfig.appendPendingAddedCharts(data, List.of(chart));
        Path outbox = data.resolve("pending-added.jsonl");
        String queued = Files.readString(outbox);
        String init = "\"method\":\"initialize\",\"params\":{\"protocolVersion\":1,\"capabilities\":{\"libraryAdded\":true}}";
        String oversized = "{\"id\":9,\"padding\":\"" + "x".repeat(1 << 20) + "\"," + init + "}\n";
        String input = oversized + "{" + init + "}\n{\"id\":1," + init + "}\n";
        var stdout = new ByteArrayOutputStream();
        new StdioDaemon(data, data, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), stdout,
                new PrintStream(OutputStream.nullOutputStream())).run();
        var output = stdout.toString(StandardCharsets.UTF_8).lines().toList();
        check(output.size() == 1 && Long.valueOf(1).equals(JsonCodec.parseObject(output.get(0)).get("id"))
                && Boolean.TRUE.equals(JsonCodec.asObject(JsonCodec.parseObject(output.get(0)),
                "result").get("recoveryPending")) && Files.exists(tx) && queued.equals(Files.readString(outbox)),
                "bounded input, silent notification, deferred recovery and outbox");
        for (String command : List.of("status", "key-list", "config-get")) cli(data, 0, command);
        cli(data, 0, "lookup", "--sha256", "a".repeat(64));
        cli(data, 1, "verify-offline", "--id", "pending");
        check(Files.exists(tx) && raw.equals(Files.readString(data.resolve("state.json"))), "read-only CLI");
        check(Boolean.TRUE.equals(cli(data, 0, "recover").get("recovered")) && Files.notExists(tx)
                && before.equals(Files.getLastModifiedTime(chart)), "offline recovery skips unchanged target");
        check(Boolean.FALSE.equals(cli(data, 0, "recover").get("recovered")), "recovery is idempotent");

        journal.put("stage", "COMMITTED");
        Files.writeString(tx, JsonCodec.stringify(journal));
        cfg.ipfsRoot = ChickPkgConfig.load(data).ipfsRoot;
        cfg.subscriptions.add(new ChickPkgConfig.Subscription("extra", "Extra", CID, false));
        cfg.save(data);
        String clean = Files.readString(data.resolve("state.json"));
        check(!clean.contains("CLEANUP_PENDING") && !clean.contains("pending"), "no cleanup overlay persisted");
        new WalUpdater(data, ipfs, null).recoverIfNeeded();
        check(clean.equals(Files.readString(data.resolve("state.json"))), "cleanup loads the raw snapshot");
    }

    private static PackagePublisher.PublishResult publish(Path data, Path pack, String key, boolean allow)
            throws IOException {
        return PackagePublisher.publish(data, data, pack, "signer", key, false, key != null,
                null, null, null, null, null, allow);
    }

    private static void publication(Path data, Node node) throws Exception {
        node.config().save(data);
        Path source = pack(data);
        var signer = ChickPkgKeyStore.generateKey(data, "signer", publisher);
        var a = ChickPkgKeyStore.generateKey(data, "first", package_scope);
        var b = ChickPkgKeyStore.generateKey(data, "second", package_scope);
        var service = new PackageService(data, data);
        publish(data, source, null, false);
        check(service.reconcile(null, false, null).keyDrifts().isEmpty(), "unused package keys are not missing");
        node.keys.put("first", a.ipnsId());
        check(publish(data, source, "first", false).ipnsPublished(), "first IPNS promotion");
        var state = ChickPkgConfig.State.load(data);
        var old = state.published.get("sample");
        old.lastPublishedIpnsId = old.lastSignerIpnsId = old.ipnsKeyName = "";
        old.keyName = "first";
        state.save(data);
        node.keys.clear();
        check(service.reconcile("sample", false, null).published().get(0).drifts()
                .contains(PackageService.DriftKind.DRIFT_KEY), "legacy key name fallback");
        publish(data, source, null, false);
        var after = ChickPkgConfig.State.load(data).published.get("sample");
        check(!after.ipnsPublished && after.ipnsId.isEmpty() && a.ipnsId().equals(after.lastPublishedIpnsId)
                && signer.ipnsId().equals(after.lastSignerIpnsId), "CID-only preserves legacy identities");
        refused("--allow-republish-change", () -> publish(data, source, "second", false));
        ChickPkgKeyStore.deleteProfile(data, "first");
        node.keys.put("second", b.ipnsId());
        check(publish(data, source, "second", true).ipnsPublished(), "confirmed pointer change");
        ChickPkgKeyStore.deleteProfile(data, "second");
        var replacement = ChickPkgKeyStore.generateKey(data, "second", package_scope);
        node.keys.put("second", replacement.ipnsId());
        refused("--allow-republish-change", () -> publish(data, source, "second", false));
        check(replacement.ipnsId().equals(publish(data, source, "second", true).ipnsId()), "recreated pointer");
        ChickPkgKeyStore.deleteProfile(data, "signer");
        var recreated = ChickPkgKeyStore.generateKey(data, "signer", publisher);
        refused("--allow-republish-change", () -> publish(data, source, null, false));
        check(recreated.ipnsId().equals(publish(data, source, null, true).signerIpnsId()), "recreated signer");
    }

    private static void downloads(Path data, Node node) throws Exception {
        Path author = data.resolve("author");
        var signer = ChickPkgKeyStore.generateKey(author, "publisher", publisher);
        var pointer = ChickPkgKeyStore.generateKey(author, "pointer", package_scope);
        var other = ChickPkgKeyStore.generateKey(author, "other", package_scope);
        var impostor = ChickPkgKeyStore.generateKey(author, "different", publisher);
        String address = "ipns://" + pointer.ipnsId();
        Path source = pack(author);
        node.sign(CID, source, signer, pointer.ipnsId());
        node.current = CID;
        var cfg = node.config();
        cfg.debugLog = true;
        cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Sample", address, true,
                ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.index_only));
        cfg.save(data);
        var service = new PackageService(data, data);
        String original = Files.readString(data.resolve("config.toml"));
        node.calls.clear();
        var report = cli(data, 0, "inspect", "--address", address);
        check(Boolean.TRUE.equals(report.get("ok")) && Boolean.TRUE.equals(report.get("signatureValid"))
                && "IPNS".equals(report.get("sourceKind")) && signer.ipnsId().equals(report.get("publisherIpnsId"))
                && pointer.ipnsId().equals(report.get("delegatedIpns")) && "sample".equals(report.get("packageId"))
                && "Sample".equals(report.get("packageName")) && CID.equals(report.get("resolvedCid"))
                && List.of(Map.of("path", "song.bms")).equals(report.get("charts"))
                && Long.valueOf(1).equals(report.get("chartCount")), "signed remote inspection");
        check(report.equals(cli(data, 0, "inspect", "--id", "sub")), "inspect by subscription ID");
        check("CID".equals(service.inspectRemote(CID).get("sourceKind"))
                && "DNSLINK".equals(service.inspectRemote("example.org").get("sourceKind")), "inspection sources");
        check(original.equals(Files.readString(data.resolve("config.toml")))
                && Set.of("ls", "cat", "name/resolve").containsAll(node.calls), "inspection only reads Kubo");
        for (String path : List.of("indexes", "signatures", "ipfs", "debug.log", "state.json"))
            check(Files.notExists(data.resolve(path)), "inspection wrote " + path);

        String sha = ThreeWayDiff.sha256OfFile(source.resolve("song.bms"));
        Path hints = data.resolve("hints");
        node.config().save(hints);
        var onDemand = new PackageService(hints, hints);
        Path installed = onDemand.downloadByRequest(sha, null, address, null, null, null, null).matchedCharts().get(0);
        var rec = ChickPkgConfig.State.load(hints).packages.values().iterator().next();
        check(rec.trustedIpnsId.equals(signer.ipnsId()) && rec.delegatedIpns.equals(pointer.ipnsId())
                && rec.sourceKind.equals("IPNS") && SONG.equals(Files.readString(installed)), "on-demand trust");
        Files.writeString(source.resolve("song.bms"), "#TITLE Update\n");
        String update = ThreeWayDiff.sha256OfFile(source.resolve("song.bms"));
        node.current = NEXT;
        node.sign(NEXT, source, signer, other.ipnsId());
        refused("Delegated IPNS mismatch", () ->
                onDemand.downloadByRequest(update, null, address, null, null, null, null));
        var bad = service.inspectRemote(address);
        check(Boolean.FALSE.equals(bad.get("signatureValid")) && Boolean.FALSE.equals(bad.get("ok"))
                && bad.get("signatureError").toString().contains("Delegated IPNS mismatch"), "inspect wrong pointer");
        node.sign(NEXT, source, impostor, pointer.ipnsId());
        refused("Signer key changed", () ->
                onDemand.downloadByRequest(update, null, "/ipns/" + pointer.ipnsId(), null, null, null, null));
        check(ChickPkgConfig.State.load(hints).packages.size() == 1, "spoofed update leaves no record");
        node.sign(NEXT, source, signer, pointer.ipnsId());
        onDemand.downloadByRequest(update, null, address, null, null, null, null);
        check(ChickPkgConfig.State.load(hints).packages.size() == 2, "publisher continuity across CIDs");
        node.current = CID;
        node.sign(NEXT, pack(author), signer, other.ipnsId());
        service.syncSubscriptions("sub", null, null);
        var sub = ChickPkgConfig.State.load(data).packages.get("sub");
        check(pointer.ipnsId().equals(sub.delegatedIpns) && "IPNS".equals(sub.sourceKind), "stored index trust");
        Path idxFile = data.resolve("indexes/sub.json");
        check(Files.notExists(data.resolve("signatures")), "no separate signatures directory");
        String good = Files.readString(idxFile);
        var goodStored = PackageIndexStore.loadIndex(data, "sub").orElseThrow();
        var wrongSig = ChickPkgIndex.parse(node.files.get(NEXT).get(ChickPkgIndex.FILE_NAME)).signature();
        check(goodStored.index().signature().filesDigest().equals(wrongSig.filesDigest()),
                "same files, wrong delegation");
        var swapped = JsonCodec.parseObject(good);
        JsonCodec.asObject(swapped, "index").put("signature", wrongSig.toMap());
        Files.writeString(idxFile, JsonCodec.stringify(swapped));
        cfg.subscriptions.clear();
        cfg.save(data);
        var full = PackageService.OfflineVerifyMode.FULL;
        check(service.verifyOffline("sub", full).detail().contains("Delegated IPNS mismatch"),
                "offline verification enforces stored delegation after removal");
        cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Sample", "ipns://" + other.ipnsId(), true));
        cfg.save(data);
        refused("No IPFS hint", () -> service.downloadByRequest(sha, null, null, null, null, null, null));
        Files.writeString(idxFile, good);
        service.downloadByRequest(sha, null, null, null, null, null, null);
        check(service.verifyOffline("sub", PackageService.OfflineVerifyMode.INSTALLED_ONLY).status()
                == PackageService.OfflineVerifyStatus.PASS, "stored delegation survives changed subscription");
        cfg.subscriptions.set(0, new ChickPkgConfig.Subscription("sub", "Sample", "example.org", true));
        cfg.save(data);
        service.syncSubscriptions("sub", null, null);
        sub = ChickPkgConfig.State.load(data).packages.get("sub");
        check(sub.delegatedIpns.isEmpty() && "DNSLINK".equals(sub.sourceKind), "full DNSLink generation");
        var mutable = ChickPkgConfig.SourceKind.subscription;
        var install = ChickPkgConfig.SubscriptionMode.full_install;
        refused("pointer change requires confirmation", () ->
                service.convertSubscriptionSource("sub", address, mutable, install, false));
        service.convertSubscriptionSource("sub", address, mutable, install, true);
        check(signer.ipnsId().equals(ChickPkgConfig.State.load(data).packages.get("sub").trustedIpnsId),
                "confirmed DNSLink to IPNS retains publisher");
        service.syncSubscriptions("sub", null, null);
        cfg = ChickPkgConfig.load(data);
        cfg.subscriptions.clear();
        cfg.save(data);
        check(service.verifyOffline("sub", full).status() == PackageService.OfflineVerifyStatus.PASS,
                "valid full generation survives removal");
        append(hints, installed, node, signer);
    }

    private static void append(Path data, Path parent, Node node, ChickPkgKeyStore.KeyRecord signer) throws Exception {
        Path base = parent.getParent();
        String diff = "#TITLE Diff\n";
        var service = new PackageService(data, data);
        String hash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(diff.getBytes(StandardCharsets.UTF_8)));
        Action request = () -> service.downloadByRequest(hash, null, null, DIFF,
                List.of(PackageService.md5OfFile(parent)), null, null);
        Files.writeString(base.resolve("chick-pkg.json"), "keep");
        for (String path : List.of("CHICK-PKG.JSON", "Chick-Pkg.toml", "CHICK-PKG-INDEX.JSON",
                "chick-pkg-sig.JSON", "song.bms")) {
            if (path.equals("song.bms")) {
                String owHash = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest("overwrite".getBytes(StandardCharsets.UTF_8)));
                String diffMd5 = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5")
                        .digest(diff.getBytes(StandardCharsets.UTF_8)));
                String owMd5 = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("MD5")
                        .digest("overwrite".getBytes(StandardCharsets.UTF_8)));
                var diffIdx = new ChickPkgIndex(1, "diff", "2026-4-12", List.of(
                        new ChickPkgIndex.ChartEntry("diff.bms", diffMd5, hash, List.of()),
                        new ChickPkgIndex.ChartEntry("song.bms", owMd5, owHash, List.of())
                ), List.of(
                        new ChickPkgIndex.FileEntry("diff.bms", diff.length(), hash, ChickPkgManifest.Category.CHART, false),
                        new ChickPkgIndex.FileEntry("song.bms", "overwrite".length(), owHash, ChickPkgManifest.Category.CHART, false)
                ));
                node.files.put(DIFF, Map.of("diff.bms", diff, path, "overwrite", ChickPkgIndex.FILE_NAME, diffIdx.toJson()));
            } else {
                node.files.put(DIFF, Map.of("diff.bms", diff, path, "overwrite"));
            }
            refused(path.equals("song.bms") ? "managed file" : "Reserved metadata",
                    request);
            check(Files.notExists(base.resolve("diff.bms")) && SONG.equals(Files.readString(parent))
                    && "keep".equals(Files.readString(base.resolve("chick-pkg.json"))), "append isolation: " + path);
        }

        Path source = Files.createDirectories(data.resolve("diff-source"));
        Files.writeString(source.resolve("chick-pkg.toml"), META.replace("sample", "diff"));
        Files.writeString(source.resolve("diff.bms"), diff);
        Files.writeString(source.resolve("extra.txt"), "fresh");
        node.sign(DIFF, source, signer, "");
        var files = node.files.get(DIFF);
        String indexJson = files.get(ChickPkgIndex.FILE_NAME);
        var invalidIdx = JsonCodec.parseObject(indexJson);
        JsonCodec.asObject(invalidIdx, "signature").put("signature", Base64.getEncoder().encodeToString(new byte[64]));
        files.put(ChickPkgIndex.FILE_NAME, JsonCodec.stringify(invalidIdx));
        refused("Invalid Ed25519 signature", request);
        files.put(ChickPkgIndex.FILE_NAME, indexJson);
        files.put("extra.txt", "wrong");
        refused("SHA-256 mismatch", request);
        check(Files.notExists(base.resolve("diff.bms")) && Files.notExists(base.resolve("extra.txt")),
                "reject altered sibling before commit");
        files.put("extra.txt", "fresh");
        Files.writeString(base.resolve("extra.txt"), "local");
        request.run();
        check(diff.equals(Files.readString(base.resolve("diff.bms")))
                && "local".equals(Files.readString(base.resolve("extra.txt.orig")))
                && META.equals(Files.readString(base.resolve("chick-pkg.toml"))), "signed append preserves originals");
    }

    /** Loopback fixture. No local node, keys, pins or public network required. */
    private static final class Node implements AutoCloseable {
        final HttpServer server;
        final Map<String, String> keys = new ConcurrentHashMap<>();
        final Map<String, Map<String, String>> files = new ConcurrentHashMap<>();
        final Set<String> calls = ConcurrentHashMap.newKeySet();
        volatile String current = CID;

        Node() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v0/", this::serve);
            server.start();
        }

        ChickPkgConfig config() {
            var config = new ChickPkgConfig();
            config.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            return config;
        }

        void sign(String cid, Path dir, ChickPkgKeyStore.KeyRecord key, String delegation) throws IOException {
            LocalPackageSigner.signLocalPackage(dir, null, key, 0, delegation);
            var contents = new ConcurrentHashMap<String, String>();
            try (var entries = Files.list(dir)) {
                for (var file : entries.toList()) contents.put(file.getFileName().toString(), Files.readString(file));
            }
            files.put(cid, contents);
        }

        private void serve(HttpExchange exchange) throws IOException {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String method = exchange.getRequestURI().getPath().substring("/api/v0/".length());
                calls.add(method);
                Map<String, String> query = new HashMap<>();
                for (String item : Objects.toString(exchange.getRequestURI().getRawQuery(), "").split("&")) {
                    String[] pair = item.split("=", 2);
                    if (pair.length == 2) query.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
                }
                String arg = query.getOrDefault("arg", "");
                String response = switch (method) {
                    case "version" -> "{\"Version\":\"0.43.0\"}";
                    case "diag/healthy" -> "ok";
                    case "id" -> "{\"ID\":\"test-peer\"}";
                    case "add" -> JsonCodec.stringify(Map.of("Name", "", "Hash", current));
                    case "key/list" -> JsonCodec.stringify(Map.of("Keys", keys.entrySet().stream()
                            .map(e -> Map.of("Name", e.getKey(), "Id", e.getValue())).toList()));
                    case "name/publish" -> JsonCodec.stringify(Map.of("Name", keys.get(query.get("key")), "Value", arg));
                    case "name/resolve" -> JsonCodec.stringify(Map.of("Path", "/ipfs/" + current));
                    case "ls" -> JsonCodec.stringify(Map.of("Objects", List.of(Map.of("Links",
                            files.getOrDefault(arg, Map.of()).keySet().stream()
                                    .map(name -> Map.of("Name", name, "Type", 2, "Hash", arg)).toList()))));
                    case "cat" -> {
                        String[] path = arg.split("/", 2);
                        yield path.length == 2 ? files.getOrDefault(path[0], Map.of()).get(path[1]) : null;
                    }
                    default -> null;
                };
                byte[] bytes = Objects.toString(response, "not found").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(response == null ? 404 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        public void close() { server.stop(0); }
    }
}
