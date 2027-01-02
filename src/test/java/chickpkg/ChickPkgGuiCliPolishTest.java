package chickpkg;

import chickpkg.ipfs.PathSafety;
import chickpkg.json.JsonCodec;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgConfig.State;
import chickpkg.pkg.ChickPkgConfig.SubscriptionMode;
import chickpkg.pkg.ChickPkgToml;
import chickpkg.pkg.LocalizedMessage;
import chickpkg.pkg.WalUpdater;
import chickpkg.ui.GuiHelpers;
import chickpkg.ui.PanelText;
import chickpkg.util.AtomicFiles;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static chickpkg.ChickPkgTestSuite.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class ChickPkgGuiCliPolishTest {
    private static final String CID = "b" + "a".repeat(58);

    public static void main(String[] args) throws Exception {
        runAll();
    }

    static void runAll() throws Exception {
        ids();
        subscriptionLabels();
        labelsAndStyles();
        Path root = Files.createTempDirectory("gui-cli");
        try {
            savedBeforePeerFailure(root.resolve("connection"));
            help(root.resolve("help"));
            status(root.resolve("status"));
            recover(root.resolve("recover"));
            configAndScan(root.resolve("cli"));
            progress(root.resolve("download"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static String id(String name, String source, String... taken) throws IOException {
        String id = PanelText.subscriptionId(name, source, List.of(taken));
        ChickPkgConfig.validateNewSubscriptionId(id);
        PathSafety.validatePackageName(id);
        check(Arrays.stream(taken).noneMatch(id::equalsIgnoreCase), "duplicate " + id);
        return id;
    }

    private static void ids() throws IOException {
        for (String name : List.of("cid-foo", "CID-BAR", "CON", "nul", "PRN", "aux")) id(name, "");
        for (int n = 0; n <= 9; n++) {
            id("COM" + n, "");
            id("LPT" + n, "");
        }
        check(PanelText.subscriptionId("Pack", null, null).equals("pack"), "null existing IDs");
        check(PanelText.subscriptionId("Pack", "", Arrays.asList(null, "", "  ", "pack")).equals("pack-2"),
                "ignore null and blank IDs while detecting collisions");
        check(id(null, null).equals("sub-0"), "null name and source");
        check(id("", "").equals("sub-0"), "empty name and source");
        check(id("  ", "  ").startsWith("sub-"), "blank name and source");
        check(id(null, "Pack").equals("pack"), "null name falls back to source");
        id("노래", "音楽");
        id("CID-" + "a".repeat(200), "");
        id("cid", "", "CID", "SUB-CID");
        check(id("Pack", "", "pack", "pack-2").equals("pack-3"), "numbered collisions");
        check(id("Pack", "", "PACK", "PaCk-2").equals("pack-3"), "case-insensitive collisions");
        check(id("CON", "", "Sub-Con").equals("sub-con-2"), "prefixed collision");
        check(id("Be Happy!", "x", "be-happy").equals("be-happy-2"), "existing slug");
        check(id("", "songs.example.org").equals("songs-example-org"), "source fallback");
        check(id("a".repeat(200), "", "A".repeat(48)).equals("a".repeat(48) + "-2"), "long slug");
    }

    private static void subscriptionLabels() {
        check(GuiHelpers.defaultAddSubscriptionMode() == SubscriptionMode.index_only, "add defaults to index only");
        check(GuiHelpers.lastSyncTimestampMs(0L, 0L) == 0L, "no sync or resolve");
        check(GuiHelpers.lastSyncTimestampMs(-1L, -2L) == 0L, "ignore negative timestamps");
        check(GuiHelpers.lastSyncTimestampMs(12L, 8L) == 12L, "sync is newer");
        check(GuiHelpers.lastSyncTimestampMs(8L, 12L) == 12L, "resolve is newer");

        subscriptionLabels(Locale.ENGLISH, "Last sync", "installed (may be outdated)",
                "Unpin withheld: unresolved legacy v1 pin path retained");
        subscriptionLabels(Locale.JAPANESE, "最終同期", "installed（古い可能性あり）",
                "ピン解除を保留しました: 未解決の旧 v1 ピン経路を保持しています");
        subscriptionLabels(Locale.KOREAN, "최근 동기화", "installed (오래되었을 수 있음)",
                "핀 해제를 보류했습니다: 미해석 구 v1 핀 경로를 유지합니다");
    }

    private static void subscriptionLabels(Locale locale, String synced, String installedStale, String withheld) {
        var message = LocalizedMessage.of("msg.pin.unpinWithheldLegacyUnresolved",
                "Unpin withheld: unresolved legacy v1 pin path");
        check(PanelText.formatMessage(locale, message).equals(withheld), "legacy unpin warning " + locale);
        for (boolean stale : List.of(false, true)) {
            checkRootLabel(locale, "installed", CID, stale, stale ? installedStale : "installed", synced);
            checkRootLabel(locale, " ", CID, stale,
                    PanelText.t(locale, stale ? "root.stale" : "root.resolved", CID), synced);
            checkRootLabel(locale, null, " ", stale, PanelText.t(locale, "none"), synced);
        }
    }

    private static void checkRootLabel(Locale locale, String installed, String resolved, boolean stale,
            String expected, String synced) {
        String context = locale + " stale=" + stale + " root=" + expected;
        check(PanelText.rootCidLabel(locale, installed, resolved, stale).equals(expected), "short overload " + context);
        check(PanelText.rootCidLabel(locale, installed, resolved, stale, 0L, 0L).equals(expected), "no time " + context);
        long latest = 1_700_000_000_000L;
        String timed = expected + " · " + synced + ": " + PanelText.time(locale, latest);
        for (long older : List.of(0L, latest - 60_000L)) {
            check(PanelText.rootCidLabel(locale, installed, resolved, stale, latest, older).equals(timed),
                    "latest sync " + context);
            check(PanelText.rootCidLabel(locale, installed, resolved, stale, older, latest).equals(timed),
                    "latest resolve " + context);
        }
    }

    private static void labelsAndStyles() throws Exception {
        check(!GuiHelpers.canDismissBannerRow(true) && GuiHelpers.canDismissBannerRow(false), "busy dismissal");
        var field = PanelText.class.getDeclaredField("TEXT");
        field.setAccessible(true);
        Map<?, ?> text = (Map<?, ?>) field.get(null);
        check(!text.isEmpty(), "translations present");
        text.forEach((key, entry) -> {
            String[] values = (String[]) entry;
            check(values.length == 3 && Arrays.stream(values).allMatch(v -> v != null && !v.isBlank()),
                    "missing translation for " + key);
        });
        for (var locale : List.of(Locale.ENGLISH, Locale.JAPANESE, Locale.KOREAN)) {
            String fresh = PanelText.rootCidLabel(locale, " ", CID, false);
            String stale = PanelText.rootCidLabel(locale, null, CID, true);
            check(fresh.startsWith(CID) && fresh.length() > CID.length() && stale.startsWith(CID)
                    && !fresh.equals(stale) && stale.contains(switch (locale.getLanguage()) {
                        case "ja" -> "古い";
                        case "ko" -> "오래";
                        default -> "outdated";
                    }), "localized resolution and staleness " + locale);
        }
        Path ui = Path.of("src/main/java/chickpkg/ui");
        var hex = Pattern.compile("(?i)#[0-9a-f]{3,8}\\b");
        try (var files = Files.newDirectoryStream(ui, "*.java")) {
            for (Path file : files) check(!hex.matcher(Files.readString(file)).find(), "hex color in " + file);
        }
        var fx = Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?javafx\\.");
        for (String name : List.of("PanelText", "GuiHelpers", "PublishFlowModel", "SyncFlowModel", "LocaleResolver"))
            check(!fx.matcher(Files.readString(ui.resolve(name + ".java"))).find(), "JavaFX import in " + name);

        // Check the FX wiring without starting a toolkit. A folder change must invalidate older checks,
        // whereas the save callback belongs to the very check whose result we still want to display.
        String gui = Files.readString(ui.resolve("ChickPkgGui.java"));
        String defaultMode = "addMode.setValue(GuiHelpers.defaultAddSubscriptionMode())";
        String add = methodBody(gui, "addSubscription");
        check(gui.substring(gui.indexOf("addMode = new ComboBox"), gui.indexOf("HBox addBar")).contains(defaultMode),
                "initialize add mode");
        check(add.contains("addMode.getValue() == null ? GuiHelpers.defaultAddSubscriptionMode() : addMode.getValue()"),
                "use default when no mode selected");
        check(add.substring(add.indexOf("loaded ->")).contains(defaultMode), "reset mode after save");
        check(methodBody(gui, "rebuildTree").contains("rec.lastSyncEpochMs, rec.resolvedAtEpochMs"),
                "show sync and resolve times in subscription tree");
        String folder = methodBody(gui, "autoSaveSaveFolder");
        int invalidate = folder.indexOf("invalidateCheck();");
        check(invalidate >= 0 && invalidate < folder.indexOf("rebuildTree();"), "invalidate before folder refresh");
        String reset = methodBody(gui, "invalidateCheck");
        check(reset.contains("checkGeneration++") && reset.contains("report = null") && reset.contains("updateBadge()"),
                "discard cached and in-flight reports");
        String checkKubo = methodBody(gui, "checkKubo");
        String saved = checkKubo.substring(checkKubo.indexOf("Runnable onSaved"), checkKubo.indexOf("GuiHelpers.checkKubo"));
        check(saved.contains("this::readLocal") && saved.contains("local = fresh.value()")
                && saved.contains("editGeneration == edit.generation()") && saved.contains("connectionDirty = false")
                && saved.contains("updateConnectionDirtyUi()") && !saved.contains("checkGeneration")
                && !saved.contains("invalidateCheck()"), "save refreshes gating without cancelling its own check");
    }

    private static String methodBody(String source, String name) {
        int start = source.indexOf("private void " + name + "()");
        return source.substring(start, source.indexOf("\n    }", start));
    }

    private static void savedBeforePeerFailure(Path data) throws Exception {
        try (var node = new OpKubo()) {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint() + "/old";
            cfg.save(data);
            var state = new State();
            state.lastActivePeerId = "previous-peer";
            state.save(data);
            var local = new AtomicReference<ChickPkgConfig>();
            node.hooks.put("id", (exchange, query) -> {
                if (local.get() == null) return false;
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return true;
            });
            Runnable onSaved = () -> {
                var refresh = GuiHelpers.refreshAfterSync(() -> ChickPkgConfig.load(data));
                check(refresh.error() == null && node.endpoint().equals(refresh.value().kuboEndpoint),
                        "save is visible to the worker before peer acknowledgement");
                local.set(refresh.value());
            };
            expectIOException("Kubo PeerID unavailable", () -> GuiHelpers.checkKubo(data, data,
                    edit -> edit.kuboEndpoint = node.endpoint(), onSaved, null));
            check(node.callsOf("id").size() >= 2 && node.endpoint().equals(local.get().kuboEndpoint)
                    && node.endpoint().equals(ChickPkgConfig.load(data).kuboEndpoint), "saved Revert baseline");
            check("previous-peer".equals(State.load(data).lastActivePeerId), "failed acknowledgement");
        }
    }

    private static Process start(Path data, String... args) throws IOException {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command);
        builder.environment().put("CHICK_PKG_HOME", data.toString());
        return builder.start();
    }

    private static CompletableFuture<String> drain(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                return new String(stream.readAllBytes(), UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static void stop(Process process) {
        if (!process.isAlive()) return;
        process.destroyForcibly();
        try {
            check(process.waitFor(2, TimeUnit.SECONDS), "process did not terminate");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted during process cleanup", e);
        }
    }

    private record Output(String stdout, String stderr) {
        Map<String, Object> json(int exit) throws IOException {
            check(stdout.lines().count() == 1, "CLI JSON line: " + stdout);
            var json = JsonCodec.parseObject(stdout);
            check(Boolean.valueOf(exit == 0).equals(json.get("ok")), "CLI ok: " + stdout);
            return json;
        }
    }

    private record CliProcess(Process process, CompletableFuture<String> stdout,
                              CompletableFuture<String> stderr) implements AutoCloseable {
        CliProcess(Process process) {
            this(process, drain(process.getInputStream()), drain(process.getErrorStream()));
        }

        Output await(int exit) throws Exception {
            check(process.waitFor(15, TimeUnit.SECONDS), "CLI timeout");
            var output = new Output(stdout.get(2, TimeUnit.SECONDS), stderr.get(2, TimeUnit.SECONDS));
            check(process.exitValue() == exit, "CLI exit " + process.exitValue() + ": " + output);
            return output;
        }

        @Override public void close() {
            stop(process);
        }
    }

    private static Output runCli(Path data, int exit, String input, String... args) throws Exception {
        try (var child = new CliProcess(start(data, args))) {
            try (var stdin = child.process().getOutputStream()) {
                stdin.write(input.getBytes(UTF_8));
            }
            return child.await(exit);
        }
    }

    private static Map<String, Object> cli(Path data, int exit, String input, String... args) throws Exception {
        return runCli(data, exit, input, args).json(exit);
    }

    private static void help(Path data) throws Exception {
        String usage = JsonCodec.asString(cli(data, 0, "", "--help"), "usage");
        check(usage != null && !usage.isBlank() && usage.equals(cli(data, 0, "", "-h").get("usage")), "global help");
        check(usage.lines().map(String::strip).filter(s -> s.matches("--cli [a-z-]+( .*|$)")).distinct().count() == 30,
                "all command usage lines");
        var bare = runCli(data, 2, "");
        check(bare.stdout().isEmpty() && bare.stderr().lines().toList().equals(usage.lines().toList()),
                "bare invocation shows the same usage and exits 2");
        check(usage.equals(cli(data, 0, "", "--data-dir", data.toString(), "--help").get("usage")), "data-dir help");
        for (String cmd : List.of("status", "unpin", "diag-export")) {
            var result = cli(data, 0, "", "--cli", cmd, cmd.equals("unpin") ? "-h" : "--help");
            String line = JsonCodec.asString(result, "usage");
            check(cmd.equals(result.get("command")) && line.startsWith("--cli " + cmd)
                    && line.lines().count() == 1 && usage.contains(line), "specific help for " + cmd);
            if (cmd.equals("unpin")) check(line.contains("--id") && line.contains("--scope"), "unpin options");
        }
        cli(data, 2, "", "--cli", "unknown", "--help");
        var badHelp = runCli(data, 2, "", "--stdio", "--cli", "unknown", "--help");
        check(badHelp.stdout().isEmpty(), "stdio help error leaves stdout empty");
        check(badHelp.stderr().lines().count() == 1 && JsonCodec.parseObject(badHelp.stderr()).equals(
                Map.of("ok", false, "error", "Unknown --cli command: unknown")), "stdio help error JSON on stderr");
        check("Missing option value: --data-dir".equals(cli(data, 2, "", "--data-dir", "--help").get("error")),
                "help cannot replace a required value");
        check(Files.notExists(data), "help creates no data directory");
        Files.createDirectory(data);
        Files.writeString(data.resolve("config.toml"), "[policy]\ndebug_log=true\n");
        cli(data, 0, "", "--data-dir", data.toString(), "--cli", "config-set", "--help");
        try (var files = Files.list(data)) {
            check(files.toList().equals(List.of(data.resolve("config.toml"))), "help never starts debug logging");
        }
    }

    private static void status(Path data) throws Exception {
        try (var node = new OpKubo()) {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("pack", "Pack", CID, true,
                    ChickPkgConfig.SourceKind.snapshot, ChickPkgConfig.SubscriptionMode.index_only));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("other", "Other", "songs.example.org", true));
            cfg.save(data);
            var state = new State();
            var rec = new State.PackageRecord();
            rec.id = "pack";
            rec.name = "Pack";
            rec.resolvedCid = CID;
            state.packages.put(rec.id, rec);
            state.save(data);
            try (var lock = AtomicFiles.acquireDataLock(data)) {
                var items = JsonCodec.asList(cli(data, 0, "", "--cli", "status"), "subscriptions");
                var pack = (Map<?, ?>) items.get(0);
                var other = (Map<?, ?>) items.get(1);
                check("index_only".equals(pack.get("mode")) && "snapshot".equals(pack.get("sourceKind"))
                        && CID.equals(pack.get("resolvedCid")) && "".equals(pack.get("lastCid")), "index status");
                check("full_install".equals(other.get("mode")) && "subscription".equals(other.get("sourceKind"))
                        && "".equals(other.get("resolvedCid")), "status without state");
            }
            check(node.calls.isEmpty(), "status uses no Kubo RPCs");
        }
    }

    private static void recover(Path data) throws Exception {
        var cfg = new ChickPkgConfig();
        try (var offline = new OpKubo()) {
            cfg.kuboEndpoint = offline.endpoint();
        }
        cfg.debugLog = true;
        cfg.save(data);
        try (var lock = AtomicFiles.acquireDataLock(data);
             var child = new CliProcess(start(data, "--cli", "recover"))) {
            var process = child.process();
            // Wait for JVM startup before timing contention against the two-second backoff.
            Path log = data.resolve("debug.log");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (Files.notExists(log) && process.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
            check(Files.exists(log) && !process.waitFor(300, TimeUnit.MILLISECONDS), "recover waits for L0");
            lock.close();
            check(Boolean.FALSE.equals(child.await(0).json(0).get("recovered")), "offline recovery with no journal");
        }
    }

    private static void configAndScan(Path data) throws Exception {
        Files.createDirectory(data);
        Path config = data.resolve("config.toml");
        Files.writeString(config, "# keep\n[ui]\nlocale='ja'\n");
        var got = cli(data, 0, "", "--cli", "config-get");
        check(Map.of("locale", "ja").equals(got.get("ui")), "config-get locale");
        cli(data, 0, JsonCodec.stringify(got), "--cli", "config-set");
        check("ja".equals(ChickPkgConfig.load(data).uiLocale) && Files.readString(config).contains("# keep"),
                "locale and TOML comments round trip");
        Path dir = Files.createDirectory(data.resolveSibling("scan-source"));
        Files.writeString(dir.resolve(ChickPkgToml.FILE_NAME), "schema=1\nversion='2026-1-1'\nid='sample'\n");
        Files.writeString(dir.resolve("chart.bms"), "#TITLE Test\n");
        Files.writeString(Files.createDirectory(dir.resolve("child")).resolve(ChickPkgToml.FILE_NAME),
                "schema=1\nversion='2026-1-1'\nid='child'\n");
        var scan = cli(data, 0, "", "--cli", "scan-local", "--dir", dir.toString());
        check(List.of("child").equals(scan.get("excluded_nested"))
                && scan.get("excluded_nested").equals(scan.get("excludedNestedPackages")), "both nested fields");
        check("--name or --id is required for key-import-kubo".equals(
                cli(data, 1, "", "--cli", "key-import-kubo").get("error")), "key reference required");
        check("--dir and --key are required for sign".equals(
                cli(data, 1, "", "--cli", "sign", "--dir", dir.toString()).get("error")), "signing key required");
        check("--id, --cid and --ipns-key (or --key) are required for publish-ipns-only".equals(
                cli(data, 1, "", "--cli", "publish-ipns-only", "--id", "pack", "--cid", CID).get("error")),
                "pointer key required");
    }

    private static void progress(Path data) throws Exception {
        try (var node = new OpKubo()) {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = node.endpoint();
            cfg.save(data);
            var pack = consumerPack(data.resolveSibling("download-source"), "sample", CID, "",
                    Map.of("song.bms", "#TITLE Song\n"), null, data, node.bodies, node.ls);
            String hash = pack.index().charts().get(0).sha256();
            Process daemon = start(data, "--stdio", "--game-dir", data.toString());
            try (var stdin = daemon.outputWriter(UTF_8)) {
                var stderr = drain(daemon.getErrorStream());
                stdin.write("""
                        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"bmsRoots":[%s]}}
                        {"jsonrpc":"2.0","id":2,"method":"download","params":{"sha256":"%s","hints":{"ipfs":"%s"}}}
                        """.formatted(JsonCodec.stringify(cfg.resolveIpfsRoot(data).toString()), hash, CID));
                stdin.flush();
                CompletableFuture.runAsync(() -> {
                    try {
                        var stdout = daemon.inputReader(UTF_8);
                        boolean progress = false;
                        for (String line; (line = stdout.readLine()) != null;) {
                            var msg = JsonCodec.parseObject(line);
                            check(!msg.containsKey("error"), "daemon error: " + line);
                            if ("download/progress".equals(msg.get("method"))) {
                                var params = JsonCodec.asObject(msg, "params");
                                check(params.keySet().equals(Set.of("id", "receivedBytes"))
                                        && JsonCodec.asLong(params, "id") == 2L
                                        && JsonCodec.asLong(params, "receivedBytes") > 0, "byte progress: " + line);
                                progress = true;
                            }
                            if (Long.valueOf(2).equals(JsonCodec.asLong(msg, "id"))) {
                                check(progress && msg.containsKey("result"), "progress before download result");
                                stdin.write("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"shutdown\"}\n");
                                stdin.flush();
                                stdout.transferTo(Writer.nullWriter());
                                return;
                            }
                        }
                        throw new AssertionError("missing download result");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }).get(15, TimeUnit.SECONDS);
                check(daemon.waitFor(10, TimeUnit.SECONDS), "daemon shutdown timeout");
                check(daemon.exitValue() == 0, "daemon shutdown: " + stderr.get(2, TimeUnit.SECONDS));
            } finally {
                stop(daemon);
            }
        }
    }
}
