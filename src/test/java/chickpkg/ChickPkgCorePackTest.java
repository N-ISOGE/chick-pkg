package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.KeyScope;
import chickpkg.ipfs.KuboClient;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.*;
import chickpkg.pkg.ChickPkgConfig.State;
import chickpkg.util.AtomicFiles;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class ChickPkgCorePackTest {
    private static final String ROOT = "b" + "a".repeat(58);
    private static final String DIR = "b" + "b".repeat(58);
    private static final String SUB = "b" + "c".repeat(58);
    private static final String SONG = "b" + "d".repeat(58);
    private static final String META = "schema=1\nid='pack'\nname='Pack'\nversion='2026-1-1'\n";
    private static final String CHART = "#TITLE Test\n";

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            runAll();
            return;
        }
        try (var unexpected = AtomicFiles.acquireLock(Path.of(args[0]), 0, 1, null)) {
            throw new AssertionError("OS lock lost");
        } catch (AtomicFiles.LockBusyException expected) {
            check(!expected.getMessage().contains("this JVM"), "cross-process contention");
        }
    }

    static void runAll() throws Exception {
        Path root = Files.createTempDirectory("core-pack");
        try {
            locks(root.resolve("coordination.lock"));
            legacy(root);
            peers(root);
            installed(root.resolve("partial"), true);
            installed(root.resolve("full"), false);
            traversal(root);
            author(root);
            pinLsAvoidsIndirectScan();
            ipnsK51FailClosed(root.resolve("ipns-k51"));
            mfsOverlapGuard(root.resolve("mfs-overlap"));
            reconcileLock2PeerPinChange(root.resolve("reconcile-lock2"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private interface Action { void run() throws Exception; }

    private static void refused(Action action) throws Exception {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected rejection");
    }

    private static List<String> javaCommand(Class<?> main) {
        return new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), main.getName()));
    }

    private static void locks(Path file) throws Exception {
        var held = AtomicFiles.acquireLock(file, 0, 1, null);
        try {
            var contender = new FutureTask<>(() -> {
                try (var unexpected = AtomicFiles.acquireLock(file.resolveSibling(".").resolve(file.getFileName()),
                        25, 5, null)) {
                    return false;
                } catch (AtomicFiles.LockBusyException busy) {
                    return busy.getMessage().contains("this JVM");
                }
            });
            new Thread(contender).start();
            check(contender.get(5, TimeUnit.SECONDS), "JVM contention");
            var command = javaCommand(ChickPkgCorePackTest.class);
            command.add(file.toString());
            var probe = new ProcessBuilder(command).inheritIO().start();
            check(probe.waitFor(15, TimeUnit.SECONDS) && probe.exitValue() == 0, "OS lock survives contention");
        } finally {
            held.close();
        }
        try (var next = AtomicFiles.acquireLock(file, 0, 1, null)) {
            held.close();
            refused(() -> AtomicFiles.acquireLock(file, 0, 1, null));
        }
    }

    private static String cli(Path data, int exit, String input, String... args) throws Exception {
        var command = javaCommand(Main.class);
        command.addAll(List.of("--data-dir", data.toString(), "--game-dir", data.getParent().toString(), "--cli"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.UTF_8));
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        check(process.waitFor() == exit, args[0] + " exit " + process.exitValue() + ": " + output);
        return output;
    }

    private static void legacy(Path root) throws Exception {
        Path data = Files.createDirectory(root.resolve("legacy"));
        String id = "event/pack";
        Files.writeString(data.resolve("config.toml"),
                "[[subscriptions]]\nid='event/pack'\nsource='" + ROOT + "'\n");
        Files.writeString(data.resolve("state.json"), "{\"schemaVersion\":2,\"packages\":{\"event/pack\":{\"name\":\"Pack\"}}}");
        check(State.load(data).packages.containsKey(id), "legacy state");
        for (String cmd : List.of("status", "config-get"))
            check(cli(data, 0, "", cmd).contains(id), "legacy " + cmd);
        Files.writeString(data.resolve("tx.journal"), JsonCodec.stringify(Map.of("schemaVersion", 3,
                "stage", "COMMITTED", "packageId", id, "packageName", "Pack")));
        check(Boolean.TRUE.equals(JsonCodec.parseObject(cli(data, 0, "", "recover")).get("recovered")),
                "offline legacy recovery");
        cli(data, 0, "", "remove", "--id", id);
        check(ChickPkgConfig.load(data).subscriptions.isEmpty() && State.load(data).packages.isEmpty(), "legacy removal");
        for (String bad : List.of(id, " padded ", "cid-owned", "..", "a\\b"))
            refused(() -> PackagePublisher.addCidSubscription(data, bad, "Pack", ROOT));
        var config = new ChickPkgConfig();
        config.subscriptions.add(new ChickPkgConfig.Subscription(" padded ", "Pack", ROOT, true));
        cli(data, 1, JsonCodec.stringify(config.toMap(null)), "config-set");
        cli(data, 1, "", "unpin", "--id", "missing");
        cli(data, 1, "", "remove", "--id", "missing");

        // config-get omits [ui]: a config-get -> config-set round trip keeps the stored locale.
        Path ui = Files.createDirectory(root.resolve("ui-roundtrip"));
        Files.writeString(ui.resolve("config.toml"), "# keep\n[ui]\nlocale = \"ja\"\n");
        var got = new LinkedHashMap<>(JsonCodec.parseObject(cli(ui, 0, "", "config-get")));
        check(!got.containsKey("ui"), "config-get JSON stays backward-compatible (no ui)");
        cli(ui, 0, JsonCodec.stringify(got), "config-set");
        check(ChickPkgConfig.load(ui).uiLocale.equals("ja")
                && Files.readString(ui.resolve("config.toml")).contains("# keep"), "config-set keeps [ui] locale");
        got.put("ui", Map.of("locale", "ko"));
        cli(ui, 0, JsonCodec.stringify(got), "config-set");
        check(ChickPkgConfig.load(ui).uiLocale.equals("ko"), "explicit ui.locale is applied");
        // --locale belongs to --gui only.
        cli(ui, 1, "", "status", "--locale", "ko");
    }

    private static Map<String, Object> link(String name, String cid, int type) {
        return Map.of("Name", name, "Hash", cid, "Type", type);
    }

    private static final class Node implements AutoCloseable {
        final HttpServer server;
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<String, String> bodies = new ConcurrentHashMap<>();
        final Map<String, List<Map<String, Object>>> links = new ConcurrentHashMap<>();
        final Map<String, String> pins = new ConcurrentHashMap<>();
        final Map<String, String> aliases = Map.of(ROOT + "/a", DIR, ROOT + "/a/b", SUB,
                ROOT + "/a/b/song.bms", SONG, ROOT + "/chick-pkg.toml", "b" + "e".repeat(58));
        volatile int id = 200, diag = 200;
        volatile boolean collected, conflict;
        volatile String type = "file";

        Node() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v0/", this::respond);
            server.start();
        }

        String endpoint() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        public void close() { server.stop(0); }

        PackageService service(Path data, boolean partial) throws IOException {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = endpoint();
            cfg.seeding = ChickPkgConfig.Seeding.installed_only;
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack", "Pack", ROOT, true,
                    ChickPkgConfig.SourceKind.snapshot, partial ? ChickPkgConfig.SubscriptionMode.index_only
                            : ChickPkgConfig.SubscriptionMode.full_install));
            cfg.save(data);
            return new PackageService(data, data.getParent());
        }

        boolean called(String op) { return calls.stream().anyMatch(c -> c.startsWith(op + "?")); }

        void respond(HttpExchange ex) throws IOException {
            try (ex) {
                String op = ex.getRequestURI().getPath().substring("/api/v0/".length());
                String query = URLDecoder.decode(Objects.toString(ex.getRequestURI().getRawQuery(), ""),
                        StandardCharsets.UTF_8);
                calls.add(op + "?" + query);
                List<String> args = Arrays.stream(query.split("&")).filter(s -> s.startsWith("arg="))
                        .map(s -> s.substring(4)).toList();
                String arg = args.isEmpty() ? "" : args.get(0);
                String cid = aliases.getOrDefault(arg, arg);
                int status = 200;
                Object body = Map.of();
                switch (op) {
                    case "version" -> body = Map.of("Version", "test");
                    case "diag/healthy" -> status = diag;
                    case "id" -> {
                        status = id;
                        body = Map.of("ID", "peer");
                    }
                    case "key/list" -> body = Map.of("Keys", List.of());
                    case "name/resolve" -> body = Map.of("Path", "/ipfs/" + ROOT);
                    case "ls" -> body = Map.of("Objects", List.of(Map.of("Links", links.getOrDefault(arg, List.of()))));
                    case "files/stat" -> body = Map.of("Type", type, "Hash", ROOT);
                    case "cat" -> {
                        if (bodies.containsKey(arg)) body = bodies.get(arg);
                        else status = 404;
                    }
                    case "pin/add" -> {
                        if (cid.equals(DIR) && conflict) {
                            status = 500;
                            body = Map.of("Message", "is pinned recursively");
                        } else {
                            pins.put(cid, query.contains("recursive=false") ? "direct" : "recursive");
                            if (!cid.equals(SUB)) body = Map.of("Pins", List.of(cid));
                        }
                    }
                    case "pin/ls" -> {
                        var keys = new LinkedHashMap<String, Object>();
                        boolean recOnly = query.contains("type=recursive");
                        boolean dirOnly = query.contains("type=direct");
                        if (args.isEmpty()) {
                            for (var entry : pins.entrySet()) {
                                String kind = entry.getValue();
                                if ((!recOnly || "recursive".equals(kind)) && (!dirOnly || "direct".equals(kind))) {
                                    keys.put(entry.getKey(), Map.of("Type", kind));
                                }
                            }
                        } else {
                            for (String target : args) {
                                if (collected && target.startsWith(ROOT + "/")) {
                                    status = 500;
                                    body = "root collected";
                                    break;
                                }
                                String actual = aliases.getOrDefault(target, target);
                                String kind = pins.get(actual);
                                boolean match = kind != null
                                        && (!recOnly || "recursive".equals(kind))
                                        && (!dirOnly || "direct".equals(kind));
                                if (!match) {
                                    status = 500;
                                    body = "path '" + target + "' is not pinned";
                                    break;
                                }
                                keys.put(actual, Map.of("Type", kind));
                            }
                        }
                        if (status == 200) body = Map.of("Keys", keys);
                    }
                    case "pin/rm" -> pins.remove(cid);
                    default -> status = 404;
                }
                byte[] bytes = (body instanceof String s ? s : JsonCodec.stringify(body)).getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(status, bytes.length);
                ex.getResponseBody().write(bytes);
            }
        }
    }

    private static void peers(Path root) throws Exception {
        try (var node = new Node()) {
            Path data = root.resolve("peers");
            var svc = node.service(data, false);
            var state = new State();
            state.lastActivePeerId = "peer";
            var record = new State.PackageRecord();
            record.id = "pack";
            record.name = "Pack";
            record.pinnedCid = DIR;
            state.packages.put("pack", record);
            var pub = new State.PublishedRecord();
            pub.id = "pub";
            state.published.put(pub.id, pub);
            var peer = state.peerState("peer");
            var pins = new State.PeerPinRecord();
            pins.pinnedCid = ROOT;
            pins.mfsPath = "/chick-pkg/sub/pack";
            pins.mfsCid = ROOT;
            peer.packages.put("pack", pins);
            var other = new State.PeerPinRecord();
            other.pinnedCid = SONG;
            other.mfsPath = pins.mfsPath + "/sub/";
            peer.published.put("pub", other);
            state.save(data);
            check(state.packagePinView("other", record).pinnedCid().isEmpty(), "no stale fallback");
            check(cli(data, 0, "", "status").contains(ROOT) && cli(data, 0, "", "config-get").contains(ROOT)
                    && node.calls.isEmpty(), "offline scoped CLI");
            node.id = 404;
            var report = svc.reconcile(null, false, null);
            check(report.nodeState() == PackageService.NodeReconcileState.DEGRADED
                    && report.keyDetails().stream().anyMatch(s -> s.contains("unverified"))
                    && !node.called("pin/ls") && !node.called("files/stat"), "no stale audit");
            cli(data, 1, "", "unpin", "--id", "pack");
            refused(() -> svc.removeSubscription("pack", false));
            node.pins.put(ROOT, "recursive");
            node.pins.put(SUB, "direct");
            refused(() -> svc.unpinRawCid(SUB));
            check(!node.called("pin/rm") && !node.called("files/rm")
                    && ROOT.equals(State.load(data).peerState("peer").packages.get("pack").pinnedCid), "peer retained");
            node.links.put(ROOT, List.of(link("song.bms", SONG, 2)));
            node.bodies.put(ROOT + "/song.bms", CHART);
            ChickPkgConfig.update(data, cfg -> cfg.seeding = ChickPkgConfig.Seeding.none);
            svc.syncSubscriptions("pack", null, null);
            var saved = State.load(data).peerState("peer").packages.get("pack");
            check(ROOT.equals(saved.pinnedCid) && ROOT.equals(saved.mfsCid) && !node.called("pin/rm")
                    && !node.called("files/rm") && !node.called("pin/add"), "sync with unverified peer");
            node.calls.clear();
            node.id = 500;
            check(svc.reconcile(null, false, null).nodeState() == PackageService.NodeReconcileState.DEGRADED
                    && !node.called("files/stat"), "failed identity probe");
            node.id = 200;
            for (int status : List.of(404, 405, 501)) {
                node.diag = status;
                check(svc.reconcile(null, false, null).nodeState() == PackageService.NodeReconcileState.DEGRADED,
                        "diag unsupported " + status);
            }
            var owner = new State.OwnerKey(State.OwnerKind.PUBLISHED, "pub");
            check(state.isMfsPathUsedByOther("peer", owner, "/chick-pkg/sub")
                    && state.isMfsPathUsedByOther("peer", owner, pins.mfsPath + "/child")
                    && !state.isMfsPathUsedByOther("peer", owner, pins.mfsPath + "2"), "segment boundaries");
            var result = svc.unpinSubscription("pack");
            var retained = State.load(data);
            var kept = retained.peerState("peer").packages.get("pack");
            check(result.mfsDriftBlocked() && result.warning().contains("overlap") && !node.called("files/rm")
                    && pins.mfsPath.equals(kept.mfsPath) && ROOT.equals(kept.mfsCid), "nested overlap retained");
            retained.peerState("peer").published.get("pub").mfsPath = pins.mfsPath + "/";
            retained.save(data);
            check(svc.unpinSubscription("pack").ownershipReleased() && !node.called("files/rm"), "exact sharing");
        }
    }

    private static void installed(Path root, boolean partial) throws Exception {
        try (var node = new Node()) {
            Path data = root.resolve("data");
            var svc = node.service(data, partial);
            Path source = Files.createDirectories(root.resolve("source"));
            Files.writeString(source.resolve("chick-pkg.toml"), META);
            Files.writeString(Files.createDirectories(source.resolve("a/b")).resolve("song.bms"), CHART);
            var index = ChickPkgIndex.fromScan(BgaClassifier.scanLocalPackage(source, data), source);
            node.links.put(ROOT, List.of(link("chick-pkg-index.json", DIR, 0),
                    link("chick-pkg.toml", SUB, 2), link("a", SONG, 0)));
            node.bodies.put(ROOT + "/chick-pkg-index.json", index.toJson());
            node.bodies.put(ROOT + "/chick-pkg.toml", META);
            node.bodies.put(ROOT + "/a/b/song.bms", CHART);
            if (partial) {
                node.conflict = true;
                node.pins.put(DIR, "recursive");
                var state = new State();
                var other = new State.PeerPinRecord();
                other.pinnedCid = DIR;
                state.peerState("peer").packages.put("other", other);
                state.save(data);
            }
            svc.syncSubscriptions("pack", null, null);
            check(node.called("ls") && node.calls.stream().filter(c -> c.startsWith("ls?"))
                    .allMatch(c -> c.contains("resolve-type=false")), "cheap root probe");
            check(node.calls.stream().filter(c -> c.startsWith("files/stat?")).toList()
                    .equals(List.of("files/stat?arg=/ipfs/" + DIR)), "stat only unknown metadata");
            if (partial) {
                check(!node.called("pin/add"), "index only");
                svc.downloadByRequest(index.charts().get(0).sha256(), null, null, null, List.of(), null, null);
            }
            var state = State.load(data);
            var pins = state.peerState("peer").packages.get("pack");
            check(node.calls.contains("pin/add?arg=" + ROOT + "/a&recursive=false")
                    && node.calls.contains("pin/add?arg=" + ROOT + "/a/b&recursive=false")
                    && "recursive".equals(node.pins.get(SONG)) && partial == !node.pins.containsKey(ROOT),
                    "installed pin policy " + node.calls);
            check(DIR.equals(pins.resolvedPins.get(ROOT + "/a")) && SUB.equals(pins.resolvedPins.get(ROOT + "/a/b")),
                    "pin/ls fallback persisted");
            node.collected = partial;
            node.calls.clear();
            check(!svc.reconcile("pack", false, null).packages().get(0).drifts().contains(PackageService.DriftKind.DRIFT_PIN),
                    "direct and shared recursive pins");
            node.pins.put(SUB, "indirect through " + DIR);
            check(svc.reconcile("pack", false, null).packages().get(0).drifts().contains(PackageService.DriftKind.DRIFT_PIN),
                    "indirect does not protect directory");
            node.pins.put(SUB, "direct");
            if (!partial) {
                state.legacyUnattributed.put("old", new State.LegacyPinRecord(DIR, List.of()));
                state.save(data);
            }
            check(svc.unpinSubscription("pack").verified(), "release resolved targets");
            check(node.pins.containsKey(DIR) && !node.pins.containsKey(SUB) && !node.pins.containsKey(SONG)
                    && !node.pins.containsKey(ROOT), "other and legacy owners protected");
            var removes = node.calls.stream().filter(s -> s.startsWith("pin/rm?")).toList();
            check(removes.get(0).contains(SONG) && removes.get(1).contains(SUB)
                    && (partial || removes.get(removes.size() - 1).contains(ROOT)), "deepest first " + removes);
            check(node.calls.stream().noneMatch(c -> c.contains("arg=" + ROOT + "/")), "no root path after GC");

            var unresolved = State.load(data);
            var missing = unresolved.peerState("peer").packages.get("pack");
            missing.directPins.add(ROOT + "/missing");
            missing.directPins.add(ROOT + "/missing/child");
            unresolved.save(data);
            node.calls.clear();
            var refused = svc.unpinSubscription("pack");
            check(!refused.verified() && refused.warning().contains("unresolved") && !node.called("pin/rm")
                    && State.load(data).peerState("peer").packages.get("pack").directPins.contains(ROOT + "/missing"),
                    "unknown CID withheld and retained");
        }
    }

    private static void traversal(Path root) throws Exception {
        try (var node = new Node()) {
            Path data = root.resolve("view");
            var svc = node.service(data, false);
            var toml = link("chick-pkg.toml", DIR, 2);
            node.links.put(ROOT, List.of(toml, link("chick-pkg-sig.json\\payload.bms", SONG, 2)));
            refused(() -> svc.inspectRemote(ROOT));
            for (String invalid : List.of("CHICK-PKG.TOML", "chick-pkg.sig.json", "CHICK-PKG-SIG.JSON")) {
                node.links.put(ROOT, List.of(link(invalid, DIR, 2)));
                refused(() -> svc.inspectRemote(ROOT));
            }
            node.links.put(ROOT, List.of(link("chick-pkg.toml", DIR, 0)));
            node.type = "directory";
            refused(() -> svc.inspectRemote(ROOT));
            node.type = "unknown";
            refused(() -> svc.inspectRemote(ROOT));
            node.type = "file";
            node.bodies.put(ROOT + "/chick-pkg.toml", META);
            var song = link("song.bms", SONG, 2);
            node.links.put(ROOT, List.of(toml, song, song));
            check(svc.inspectRemote(ROOT).get("signatureError").toString().contains("Duplicate"), "duplicate paths");
            node.links.put(ROOT, List.of(toml, song, link(".hidden", SONG, 1), link("child", DIR, 1),
                    link("skip.txt", SUB, 2)));
            node.links.put(DIR, List.of(link("CHICK-PKG.TOML", SUB, 2), link("chick-pkg-sig.json", SUB, 2)));
            node.bodies.put(ROOT + "/song.bms", CHART);
            Path source = Files.createDirectory(root.resolve("walk"));
            Files.writeString(source.resolve("song.bms"), CHART);
            Files.writeString(source.resolve("skip.txt"), "");
            Files.writeString(Files.createDirectory(source.resolve(".hidden")).resolve("x.txt"), "");
            Files.writeString(Files.createDirectory(source.resolve("child")).resolve("CHICK-PKG.TOML"), META);
            Files.writeString(source.resolve("child/chick-pkg-sig.json"), "payload");
            for (boolean absorb : List.of(false, true)) {
                String meta = META + "absorb_nested=" + absorb + "\n[ignore]\npatterns=['skip.txt']\n";
                Files.writeString(source.resolve("chick-pkg.toml"), meta);
                node.bodies.put(ROOT + "/chick-pkg.toml", meta);
                var local = BgaClassifier.scanLocalPackage(source, data);
                var remote = svc.inspectRemote(ROOT);
                check(local.files().size() == (absorb ? 3 : 2)
                        && local.files().containsKey("child/chick-pkg-sig.json") == absorb
                        && remote.get("fileCount").equals(local.files().size()), "traversal parity " + remote);
            }
            try (var kubo = new KuboClient(URI.create(node.endpoint()), "")) {
                kubo.resolveName("example.org");
                check(node.calls.stream().noneMatch(s -> s.contains("nocache=true")), "default cached resolution");
            }
            cli(data, 0, "", "inspect", "--address", "example.org");
            check(node.calls.stream().anyMatch(s -> s.startsWith("name/resolve?") && s.contains("nocache=true")),
                    "manual inspect bypasses cache");
        }
    }

    private static void author(Path root) throws Exception {
        Path source = Files.createDirectory(root.resolve("source"));
        Path data = root.resolve("keys");
        Files.writeString(source.resolve("chick-pkg.toml"), META);
        String invalid = "{info: {'title':'invalid'}}";
        Files.writeString(source.resolve("a.bmson"), invalid);
        Files.writeString(source.resolve("Z.bms"), CHART);
        Files.writeString(source.resolve("movie.mp4"), "video");
        try {
            JsonCodec.parseObject(invalid);
            throw new AssertionError("JSON strictness");
        } catch (IllegalArgumentException expected) {
            // Optional chart classification tolerates a rejected header.
        }
        var scan = BgaClassifier.scanLocalPackage(source, data);
        check(scan.files().get("movie.mp4").category() == ChickPkgManifest.Category.BGA
                && new ArrayList<>(scan.files().keySet()).equals(List.of("Z.bms", "a.bmson", "chick-pkg.toml", "movie.mp4")),
                "Level 0 and UTF-16 ordering");
        var index = ChickPkgIndex.fromScan(scan, source);
        var charts = new ArrayList<>(index.charts());
        var files = new ArrayList<>(index.files());
        Collections.reverse(charts);
        Collections.reverse(files);
        var reversed = new ChickPkgIndex(index.schemaVersion(), index.id(), index.version(), charts, files);
        check(index.toJson().equals(reversed.toJson()) && index.toJson().indexOf("Z.bms") < index.toJson().indexOf("a.bmson"),
                "stable index order");
        check(LocalPackageSigner.computeFilesDigest(Map.of("CHICK-PKG-SIG.JSON", scan.files().get("Z.bms")))
                .equals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"), "v3 metadata exclusion");
        var publisher = ChickPkgKeyStore.generateKey(data, "author", KeyScope.publisher);
        var original = ChickPkgKeyStore.generateKey(data, "original", KeyScope.package_scope);
        ChickPkgKeyStore.bindPackageId(data, original.keyId(), "pack");
        var next = ChickPkgKeyStore.generateKey(data, "next", KeyScope.package_scope);
        try {
            PackagePublisher.publish(data, root, source, publisher.keyId(), next.keyId(), false, true,
                    null, null, null, null, null, false);
            throw new AssertionError("binding conflict");
        } catch (IOException conflict) {
            check(conflict.getMessage().contains("already bound") && !Files.exists(source.resolve("chick-pkg-sig.json")),
                    "binding precedes signing: " + conflict);
        }
    }

    private static void pinLsAvoidsIndirectScan() throws Exception {
        try (var node = new Node()) {
            node.pins.put(ROOT, "recursive");
            node.pins.put(DIR, "direct");
            try (var kubo = new KuboClient(URI.create(node.endpoint()), "")) {
                check(kubo.pinType(ROOT) == KuboClient.PinKind.RECURSIVE, "recursive pinType");
                check(kubo.pinType(DIR) == KuboClient.PinKind.DIRECT, "direct pinType");
                check(kubo.pinType(SONG) == KuboClient.PinKind.ABSENT, "absent pinType");
                check(kubo.isPinned(DIR, false) && !kubo.isPinned(SONG, false), "explicit isPinned");
                check(kubo.resolvedPinCid(DIR).equals(Optional.of(DIR)), "resolvedPinCid");
                check(kubo.findMissingPins(List.of(ROOT, DIR, SONG), false, null).equals(Set.of(SONG)),
                        "findMissingPins checks recursive and direct without type=all");
                var all = JsonCodec.asObject(kubo.pinList(), "Keys");
                check(all != null && all.containsKey(ROOT) && all.containsKey(DIR), "pinList merges explicit pins");
            }
            check(node.calls.stream().noneMatch(c -> c.startsWith("pin/ls?") && c.contains("type=all")),
                    "never issues type=all indirect DAG scan: " + node.calls);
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
                validK51.toUpperCase(Locale.ROOT),
                "ipns://" + validK51.toUpperCase(Locale.ROOT),
                validK51 + "/path?q=1",
                validK51 + " extra",
                validK51.substring(0, 10) + "\n" + validK51.substring(10),
                "ipns://example..org",
                "ipns://example.org\u007f")) {
            refused(() -> KuboClient.parseAddress(bad));
        }

        // 3. convertSubscriptionSource and verifyOffline fail closed on invalid k51 or missing stored IPNS delegation.
        try (var node = new Node()) {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Sub", "ipns://" + validK51, true,
                    ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install));
            cfg.save(data);
            var svc = new PackageService(data, root);
            refused(() -> svc.convertSubscriptionSource("sub", "ipns://12D3KooWRBhwfeP2Y4TCx1SM6s9rUoHhR5STiGwxBhgFRcw3UERE",
                    ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install, true));
            refused(() -> svc.convertSubscriptionSource("sub", "ipns://" + fakeK51,
                    ChickPkgConfig.SourceKind.subscription, ChickPkgConfig.SubscriptionMode.full_install, true));

            Path source = Files.createDirectories(root.resolve("pack-src"));
            Files.writeString(source.resolve("chick-pkg.toml"), "schema=1\nid='sub'\nname='Sub'\nversion='2026-1-1'\n");
            Files.writeString(source.resolve("song.bms"), CHART);
            var signed = LocalPackageSigner.signLocalPackage(source, data, publisher, 0L, validK51);
            var index = ChickPkgIndex.fromScan(BgaClassifier.scanLocalPackage(source, data), source);
            PackageIndexStore.saveVerifiedGeneration(data,
                    new PackageIndexStore.StoredIndex("sub", ROOT, System.currentTimeMillis(), true, false,
                            publisher.ipnsId(), signed.signedAtEpochMs(), signed.filesDigest(), index),
                    Files.readString(source.resolve(chickpkg.crypto.PackageSigner.SIG_FILE_NAME)));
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
                refused(() -> svc.downloadByRequest("0".repeat(64), null, badHint, null, null, null, null));
            }
            check(!node.called("name/resolve"), "ipfsHint rejected before name/resolve: " + node.calls);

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
                refused(() -> svc.downloadByRequest("1".repeat(64), null, null, badAppend, List.of(baseMd5), null, null));
            }
            check(!node.called("name/resolve"), "appendIpfsHint rejected before name/resolve: " + node.calls);

            // Conflicting IPNS hint against existing delegated on-demand record is rejected.
            refused(() -> svc.downloadByRequest("2".repeat(64), null, "ipns://" + pointer2.ipnsId(), null, null, null, null));
        }
    }

    private static void mfsOverlapGuard(Path root) throws Exception {
        try (var node = new ChickPkgTestSuite.OpKubo()) {
            Path data = Files.createDirectories(root.resolve("data"));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.seeding = ChickPkgConfig.Seeding.full_pack;
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack", "Pack", ROOT, true,
                    ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.full_install));
            cfg.save(data);
            var svc = new PackageService(data, root);
            node.ls.put(ROOT, List.of(
                    Map.of("Name", "chick-pkg.toml", "Hash", SUB, "Type", 2, "Size", META.length()),
                    Map.of("Name", "song.bms", "Hash", SONG, "Type", 2, "Size", CHART.length())));
            node.bodies.put(ROOT + "/chick-pkg.toml", META);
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
        try (var node = new ChickPkgTestSuite.OpKubo()) {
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
            var unpinTriggered = new java.util.concurrent.atomic.AtomicBoolean();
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
            var detachTriggered = new java.util.concurrent.atomic.AtomicBoolean();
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
}
