package chickpkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.LocalizedMessage;
import chickpkg.pkg.PackageService;
import chickpkg.pkg.WalUpdater;
import chickpkg.ui.ChickPkgGui;
import chickpkg.ui.GuiHelpers;
import chickpkg.ui.GuiHelpers.SyncRowStatus;
import chickpkg.ui.PanelText;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Group 37: GUI UX &amp; localization pack. Run with the test runtime classpath alongside ChickPkgTestSuite. */
public final class ChickPkgGuiPackTest {
    private static final Locale EN = Locale.ENGLISH, JA = Locale.JAPANESE, KO = Locale.KOREAN;
    private static final String CID = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
    private static final String IPNS = "k51qzi5uqu5dlvj2baxnqndepeb86cbk3ng7n3i46uzyxzyqj2xjonzllnv0v8";

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("[PASS] GUI UX & localization pack (Group 37)");
    }

    public static void runAll() throws Exception {
        texts();
        messages();
        helpers();
        styling();
        Path root = Files.createTempDirectory("gui-pack");
        try {
            peerFlows(root.resolve("peer"));
            syncCancel(root.resolve("sync"));
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static void texts() {
        check(PanelText.t(EN, "st.copied", "ipns://x").equals("Copied: ipns://x"), "EN st.copied");
        check(PanelText.t(JA, "st.copied", "x").equals("コピーしました: x"), "JA st.copied");
        check(PanelText.t(KO, "st.copied", "x").equals("복사됨: x"), "KO st.copied");
        check(PanelText.t(EN, "st.copiedClipboard").equals("Copied to clipboard"), "st.copiedClipboard");
        check(PanelText.t(KO, "btn.copyIpns").equals("IPNS 복사"), "btn.copyIpns");
        check(PanelText.seedingStateLabel(EN, "UNKNOWN").equals("Unknown")
                && PanelText.seedingStateLabel(JA, "UNKNOWN").equals("不明")
                && PanelText.seedingStateLabel(KO, "UNKNOWN").equals("알 수 없음"), "unknown seeding labels");
        check(PanelText.t(EN, "sync.ok").equals("sync.ok"), "duplicate sync.ok key removed (st.synced is used)");

        // Key export copy names only the pack IPNS pointer key; the publisher signing key never leaves the computer.
        String en = PanelText.t(EN, "dlg.importKey", "http://127.0.0.1:5001");
        check(en.contains("pack IPNS pointer key") && en.contains("signing key stays") && !en.contains("private signing key"),
                "EN dlg.importKey: " + en);
        check(PanelText.t(JA, "dlg.importKey", "x").contains("パック IPNS ポインターキー"), "JA dlg.importKey");
        check(PanelText.t(KO, "dlg.importKey", "x").contains("팩 IPNS 포인터 키")
                && !PanelText.t(KO, "dlg.importKey", "x").startsWith("서명용"), "KO dlg.importKey");
        check(PanelText.t(EN, "peer.banner.body").contains("will not accept this node automatically"), "peer.banner.body");
        check(PanelText.t(EN, "peer.banner.keyExportNote").contains("pack IPNS key"), "peer.banner.keyExportNote");

        // KO glossary: IPNS publish is 게시 (never 발행); DEGRADED is a partial check failure.
        List<String> ipnsKo = List.of(PanelText.t(KO, "pub.ipns", "p"), PanelText.t(KO, "pub.okIpns", "p", "c"),
                PanelText.t(KO, "pub.ipnsRetried", "i"), PanelText.t(KO, "pub.d.okIpns", "c"),
                PanelText.t(KO, "pub.partialCancelled", "c"), PanelText.t(KO, "drift.IPNS_PENDING"),
                PanelText.t(KO, "msg.reconcile.ipnsPending"));
        for (String s : ipnsKo) check(s.contains("게시") && !s.contains("발행"), "KO IPNS publish term: " + s);
        String degradedKo = PanelText.badge(KO, "DEGRADED", "0.43.0", "12D3KooWabcdefgh", false);
        check(degradedKo.endsWith("일부 점검 실패") && !degradedKo.contains("성능 저하"), "KO DEGRADED: " + degradedKo);

        // Badges: English keeps wire tokens; unsaved edits prefix but never hide offline / peer-changed.
        check(PanelText.badge(EN, "KUBO_OFFLINE", "", "", false).equals("KUBO_OFFLINE"), "EN offline token");
        check(PanelText.badge(EN, true, null, "", "", false).equals("UNSAVED"), "dirty unchecked badge");
        check(PanelText.badge(EN, true, "KUBO_OFFLINE", "", "", false).equals("UNSAVED · KUBO_OFFLINE"), "dirty offline");
        check(PanelText.badge(EN, true, "ONLINE", "0.43.0", "12D3KooWabcdefgh", true).equals("UNSAVED · PEER_CHANGED"),
                "dirty peer change");
        check(PanelText.badge(EN, false, "ONLINE", "0.43.0", "12D3KooWabcdefgh", false)
                .equals("Kubo v0.43.0 · Peer 12D3…efgh"), "clean online badge");
        check(PanelText.badge(KO, true, "KUBO_OFFLINE", "", "", false).equals("저장 안 됨 · Kubo 오프라인"), "KO dirty offline");
        check(PanelText.badge(JA, "ONLINE", "0.43.0", "12D3KooWabcdefgh", true).equals("ピア変更"), "JA peer badge");

        for (String key : List.of("btn.revert", "conn.dirtyBar", "tip.unsavedConn", "st.connSaved", "st.connReverted",
                "dlg.unsavedConn", "badge.unsaved", "peer.banner.title", "peer.banner.previous", "peer.banner.detected",
                "btn.acceptPeer", "st.acceptingPeer", "st.peerAccepted", "sync.cancelling", "sync.cancelled",
                "sync.checkSkipped", "sync.stage.running", "sync.all", "mode.full_install", "mode.index_only",
                "tip.mode", "row.mode", "local.index_only", "local.partial")) {
            String e = PanelText.t(EN, key), j = PanelText.t(JA, key), k = PanelText.t(KO, key);
            check(!e.equals(key) && !j.equals(e) && !k.equals(e) && !k.equals(j), "localized " + key);
        }
        check(PanelText.modeLabel(KO, ChickPkgConfig.SubscriptionMode.index_only).equals("인덱스만"), "KO mode label");
        check(PanelText.modeLabel(EN, null).equals("Full install"), "default mode label");

        // Tree summary: every drift translated and listed (none masked); English unchanged.
        List<String> all = Arrays.stream(PackageService.DriftKind.values()).map(Enum::name).toList();
        check(PanelText.subscriptionSummary(EN, "a", "INSTALLED", true, all, "x").contains(String.join(", ", all)),
                "EN drift tokens");
        for (Locale loc : List.of(JA, KO)) {
            String summary = PanelText.subscriptionSummary(loc, "a", "INSTALLED", true, all, "x");
            for (String d : all) {
                String label = PanelText.t(loc, "drift." + d);
                check(!label.equals(d) && summary.contains(label), loc + " drift " + d);
            }
        }
        check(PanelText.subscriptionSummary(KO, "a", "INSTALLED", true, List.of(), "x").equals("a [동기화됨 · x]"),
                "KO synced");
        check(PanelText.subscriptionSummary(JA, "a", "UPDATE_AVAILABLE", true, List.of(), "x").equals("a [更新あり · x]"),
                "JA lifecycle");
        check(PanelText.subscriptionSummary(KO, "a", "FUTURE", true, List.of(), "x").equals("a [FUTURE · x]"),
                "unknown lifecycle passes through");
        check(PanelText.driftLabels(KO, EnumSet.noneOf(PackageService.DriftKind.class)).equals("(없음)"), "no drifts");
        check(PanelText.seedingStateLabel(KO, "PINNED_FULL").equals("전체 핀"), "KO seeding state");
        check(PanelText.localStatusLabel(EN, "installed").equals("installed"), "EN local token");
        check(PanelText.localStatusLabel(KO, "partial").equals("일부 설치됨 (필요 시)"), "KO partial");
    }

    private static void messages() throws Exception {
        var m = LocalizedMessage.of("msg.reconcile.missingPin", "Missing pin: " + CID, CID);
        check(PanelText.formatMessage(EN, m).equals("Missing pin: " + CID), "EN message");
        check(PanelText.formatMessage(KO, m).equals("핀이 없습니다: " + CID), "KO message");
        check(PanelText.formatMessage(JA, LocalizedMessage.of("msg.reconcile.cannotInspectFile", "f", "a.bms", "denied"))
                .equals("a.bms を確認できません: denied"), "JA two-arg message");
        // Never leak a raw %s: missing arguments fall back to the English text (or nothing).
        String noArgs = PanelText.formatMessage(KO, LocalizedMessage.of("msg.reconcile.missingPin", "Missing pin: ?"));
        check(noArgs.equals("Missing pin: ?"), "missing args use fallback: " + noArgs);
        check(PanelText.formatMessage(KO, LocalizedMessage.of("msg.reconcile.missingPin", "")).isEmpty(),
                "missing args without fallback: empty, not %s");
        check(PanelText.formatMessage(KO, LocalizedMessage.of("msg.future", "English text")).equals("English text"),
                "unknown key uses fallback");
        check(PanelText.formatMessage(KO, LocalizedMessage.fallbackOnly("Raw %s text")).equals("Raw %s text"),
                "fallback-only text is verbatim");
        check(PanelText.formatMessage(KO, null).isEmpty(), "null message");
        check(PanelText.formatMessages(EN, List.of(LocalizedMessage.fallbackOnly("a"), LocalizedMessage.fallbackOnly(""),
                LocalizedMessage.fallbackOnly("b")), "; ").equals("a; b"), "joined messages skip blanks");

        var lm = LocalizedMessage.of("k", "f", "x", null);
        check(lm.args().equals(List.of("x", "")), "null argument becomes empty string");
        expectUnsupported("LocalizedMessage.args immutable", () -> lm.args().add("y"));
        check(LocalizedMessage.fallbackOnly("t").key().isEmpty(), "fallback-only has no key");

        // SyncSummary: CLI/JSON unchanged; structured list is immutable and derived for legacy callers.
        var legacy = new PackageService.SyncSummary("id", "Pack", CID, true, 0, 0, 0, List.of(), List.of("w1", "w2"));
        check(legacy.warningMessages().size() == 2 && legacy.warningMessages().get(1).fallback().equals("w2"),
                "legacy SyncSummary derives fallback messages");
        check(!legacy.toMap().containsKey("warningMessages") && legacy.toMap().get("warnings").equals(List.of("w1", "w2")),
                "SyncSummary toMap unchanged");
        expectUnsupported("SyncSummary.warningMessages immutable",
                () -> legacy.warningMessages().add(LocalizedMessage.fallbackOnly("x")));

        // Reconcile entries: detailMessages parallels details with the same (mutable) policy; JSON unchanged.
        var details = new ArrayList<>(List.of("Missing pin: x"));
        var entry = new PackageService.PackageReconcileEntry("id", "n", "o", "INSTALLED", "OK", false, "UNPINNED", CID,
                "", "", "", "", EnumSet.noneOf(PackageService.DriftKind.class), details, "FULL");
        check(entry.detailMessages().size() == entry.details().size(), "package detailMessages parallel details");
        entry.details().add("RECHECK");
        entry.detailMessages().add(LocalizedMessage.fallbackOnly("RECHECK"));
        check(entry.detailMessages().size() == 2 && !entry.toMap().containsKey("detailMessages"),
                "package entry mutable like details, absent from JSON");
        var pub = new PackageService.PublishedReconcileEntry("id", "n", "1", "", "OK", false, CID, "", "", "", "", "",
                EnumSet.noneOf(PackageService.DriftKind.class), new ArrayList<>(List.of("a", "b")));
        check(pub.detailMessages().size() == 2 && !pub.toMap().containsKey("detailMessages"), "published entry parallel");
    }

    private interface Body { void run() throws Exception; }

    private static void expectUnsupported(String label, Body body) throws Exception {
        try {
            body.run();
        } catch (UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError(label);
    }

    private static void helpers() {
        check(GuiHelpers.resolveShareAddress(CID, "", false).equals(CID), "CID-only share address");
        check(GuiHelpers.resolveShareAddress(CID, IPNS, false).equals(CID), "unpublished IPNS falls back to CID");
        check(GuiHelpers.resolveShareAddress(CID, "  ", true).equals(CID), "blank IPNS falls back to CID");
        check(GuiHelpers.resolveShareAddress(CID, IPNS, true).equals("ipns://" + IPNS), "active IPNS share address");
        check(GuiHelpers.resolveShareAddress(null, null, false).isEmpty(), "no result, no address");

        check(!GuiHelpers.kuboActionDisabled(false, false, true), "idle clean action enabled");
        check(GuiHelpers.kuboActionDisabled(false, true, true), "dirty connection gates Kubo action");
        check(GuiHelpers.kuboActionDisabled(true, false, true), "busy gates Kubo action");
        check(GuiHelpers.kuboActionDisabled(false, false, false), "missing target gates Kubo action");
        check(GuiHelpers.canAcceptPeer(false, false, "12D3KooWB"), "accept enabled");
        check(!GuiHelpers.canAcceptPeer(false, true, "12D3KooWB"), "accept gated while connection edits are unsaved");
        check(!GuiHelpers.canAcceptPeer(true, false, "12D3KooWB"), "accept gated while busy");
        check(!GuiHelpers.canAcceptPeer(false, false, " "), "accept needs a PeerID");
        check(GuiHelpers.connectionCurrent(false, 4, 4) && !GuiHelpers.connectionCurrent(true, 4, 4)
                && !GuiHelpers.connectionCurrent(false, 4, 6) && !GuiHelpers.connectionCurrent(true, 4, 5),
                "probe and save callbacks reject dirty, edited or reverted connections");
        check(!GuiHelpers.isActiveSeeding("UNKNOWN") && !GuiHelpers.isActiveSeeding("UNPINNED")
                && GuiHelpers.isActiveSeeding("PINNED_FULL") && GuiHelpers.isActiveSeeding("PINNED_INSTALLED"),
                "only confirmed pins count toward active seeding");

        var cancelled = new KuboClient.CancelledException();
        check(GuiHelpers.syncRowStatus(true, false, null) == SyncRowStatus.COMPLETED, "completed");
        var readFailure = new IOException("local read failed");
        var refresh = GuiHelpers.refreshAfterSync(() -> { throw readFailure; });
        check(refresh.value() == null && refresh.error() == readFailure
                && GuiHelpers.syncRowStatus(true, true, refresh.error()) == SyncRowStatus.COMPLETED_UNCHECKED,
                "late cancellation plus local read failure leaves committed sync done");
        check(GuiHelpers.syncRowStatus(true, true, cancelled) == SyncRowStatus.COMPLETED_UNCHECKED,
                "cancel during post-sync check keeps the sync completed");
        check(GuiHelpers.syncRowStatus(true, false, new IOException("x")) == SyncRowStatus.COMPLETED_UNCHECKED,
                "failed post-sync check keeps the sync completed");
        check(GuiHelpers.syncRowStatus(false, false, cancelled) == SyncRowStatus.CANCELLED, "cancelled sync");
        check(GuiHelpers.syncRowStatus(false, true, new IOException("lock")) == SyncRowStatus.CANCELLED,
                "user cancel wins over the error type");
        check(GuiHelpers.syncRowStatus(false, false, new IOException("x")) == SyncRowStatus.FAILED, "failed sync");
        check(GuiHelpers.shouldCheckAfterSync(true, false), "check after completed sync");
        check(!GuiHelpers.shouldCheckAfterSync(true, true), "no check after cancel request");
        check(!GuiHelpers.shouldCheckAfterSync(false, false), "no automatic check after failure");

        var full = ChickPkgConfig.SubscriptionMode.full_install;
        var index = ChickPkgConfig.SubscriptionMode.index_only;
        check(GuiHelpers.localStatus(index, "", CID, "", false, false).equals("index_only"), "index-only synced");
        check(GuiHelpers.localStatus(index, "", "", "", false, false).equals("unsynced"), "index-only never synced");
        check(GuiHelpers.localStatus(index, "", CID, "PARTIAL", false, true).equals("partial"), "on-demand partial");
        check(GuiHelpers.localStatus(full, "", CID, "PARTIAL", true, true).equals("local_missing"), "partial drift");
        check(GuiHelpers.localStatus(full, "", "", "", false, false).equals("unsynced"), "full unsynced");
        check(GuiHelpers.localStatus(full, CID, CID, "FULL", false, true).equals("installed"), "installed");
        check(GuiHelpers.localStatus(full, CID, CID, "FULL", false, false).equals("local_missing"), "folder missing");

        // State/gating helpers stay out of PanelText and the window class' public static surface.
        Set<String> guiStatics = new TreeSet<>();
        for (Method method : ChickPkgGui.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers()))
                guiStatics.add(method.getName());
        }
        check(guiStatics.equals(Set.of("launch")), "ChickPkgGui public statics: " + guiStatics);
        for (Method method : PanelText.class.getMethods()) {
            check(!method.getName().equals("isKuboActionDisabled") && !method.getName().equals("kuboActionTooltipKey"),
                    "PanelText holds no gating state helper: " + method.getName());
        }
    }

    private static void styling() throws IOException {
        String url = PanelText.stylesheetDataUrl();
        String css = new String(Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1)), StandardCharsets.UTF_8);
        check(css.split(Pattern.quote(".cp-btn-primary"), -1).length == 2, ".cp-btn-primary defined exactly once");
        check(css.contains(".cp-btn-primary { -fx-base: -fx-accent;"), "primary button follows the Modena accent");
        for (String cls : List.of(".cp-badge-warn", ".cp-notice", ".cp-mono"))
            check(css.contains(cls), "stylesheet defines " + cls);
        Pattern hex = Pattern.compile("#[0-9A-Fa-f]{3,8}\\b");
        check(!hex.matcher(css).find(), "stylesheet uses Modena variables, no hex colors");
        try (var files = Files.list(Path.of("src", "main", "java", "chickpkg", "ui"))) {
            for (Path file : files.toList()) {
                check(!hex.matcher(Files.readString(file, StandardCharsets.UTF_8)).find(),
                        "no hardcoded hex colors in " + file.getFileName());
            }
        }
        // The backend message type stays UI-free (pure java.util).
        String source = Files.readString(Path.of("src", "main", "java", "chickpkg", "pkg", "LocalizedMessage.java"),
                StandardCharsets.UTF_8);
        for (String line : source.lines().filter(l -> l.startsWith("import ")).toList())
            check(line.startsWith("import java.util."), "LocalizedMessage import: " + line);

        Path jar = Path.of("build", "libs", "chick-pkg.jar");
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            var names = zip.stream().map(java.util.zip.ZipEntry::getName).toList();
            for (String cls : List.of("chickpkg/ui/PeerChangeBanner.class", "chickpkg/ui/GuiHelpers.class",
                    "chickpkg/pkg/LocalizedMessage.class"))
                check(names.contains(cls), "jar contains " + cls);
        }
    }

    private static HttpServer kubo(String version, String peerId) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/", ex -> {
            switch (ex.getRequestURI().getPath()) {
                case "/api/v0/version" -> send(ex, 200, "{\"Version\":\"" + version + "\"}");
                case "/api/v0/diag/healthy" -> send(ex, 200, "true");
                case "/api/v0/id" -> send(ex, 200, "{\"ID\":\"" + peerId + "\"}");
                case "/api/v0/key/list" -> send(ex, 200, "{\"Keys\":[]}");
                case "/api/v0/pin/ls" -> send(ex, 200, "{\"Keys\":{}}");
                default -> send(ex, 404, "unknown");
            }
        });
        server.start();
        return server;
    }

    private static void send(HttpExchange ex, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, body.length);
        try (var out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    /** Only switching endpoints or explicitly approving the reported peer accepts a change. */
    private static void peerFlows(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path game = Files.createDirectories(root.resolve("game"));
        String prev = "12D3KooWPeerA000000", next = "12D3KooWPeerB111111", third = "12D3KooWPeerC222222";
        HttpServer nodeB = kubo("0.43.0", next), nodeC = kubo("0.44.0", third);
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + nodeB.getAddress().getPort();
            cfg.save(data);
            var st = new ChickPkgConfig.State();
            st.lastActivePeerId = prev;
            var rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = "pack-a";
            rec.name = "Pack A";
            rec.lastCid = CID;
            st.packages.put("pack-a", rec);
            st.save(data);

            var first = GuiHelpers.checkKubo(data, game, null, null, null);
            var second = GuiHelpers.checkKubo(data, game, null, null, null);
            check(!first.applied() && !second.applied(), "unchanged endpoint check saves nothing");
            check(first.report().peerChanged() && second.report().peerChanged(), "repeated check still reports change");
            check(prev.equals(second.report().previousPeerId()) && next.equals(second.report().peerId()),
                    "report carries both PeerIDs for the banner");
            check(prev.equals(ChickPkgConfig.State.load(data).lastActivePeerId), "repeated check does not accept the peer");
            // Clearing a configured token name exercises a token-only edit without using a real credential.
            ChickPkgConfig.update(data, c -> c.authTokenEnv = "GUI_TEST_TOKEN");
            var tokenOnly = GuiHelpers.checkKubo(data, game, c -> c.authTokenEnv = "", null, null);
            check(tokenOnly.applied() && tokenOnly.report().peerChanged()
                    && ChickPkgConfig.load(data).authTokenEnv.isEmpty()
                    && prev.equals(ChickPkgConfig.State.load(data).lastActivePeerId), "token edit cannot accept peer");
            for (String rpc : List.of(cfg.kuboEndpoint, cfg.kuboEndpoint + "/")) {
                var reverted = GuiHelpers.checkKubo(data, game, c -> c.kuboEndpoint = rpc, null, null);
                check(reverted.applied() && reverted.report().peerChanged()
                        && prev.equals(ChickPkgConfig.State.load(data).lastActivePeerId), "same RPC cannot accept peer");
            }

            try {
                GuiHelpers.acceptPeer(data, game, third, null);
                throw new AssertionError("accepting a PeerID the node does not report must fail");
            } catch (IOException e) {
                check(e.getMessage().contains("mismatch"), "TOCTOU mismatch: " + e.getMessage());
            }
            check(prev.equals(ChickPkgConfig.State.load(data).lastActivePeerId), "mismatched accept changes nothing");

            var accepted = GuiHelpers.acceptPeer(data, game, next, null);
            check(!accepted.peerChanged()
                    && !accepted.packages().get(0).drifts().contains(PackageService.DriftKind.PEER_CHANGED),
                    "explicit accept clears PEER_CHANGED");
            var stAccepted = ChickPkgConfig.State.load(data);
            check(next.equals(stAccepted.lastActivePeerId) && next.equals(stAccepted.keyExportPendingPeerId),
                    "accept records the peer and keeps key export confirmation armed");

            var saved = new AtomicBoolean();
            String urlC = "http://127.0.0.1:" + nodeC.getAddress().getPort();
            var edited = GuiHelpers.checkKubo(data, game, c -> c.kuboEndpoint = urlC, () -> saved.set(true), null);
            check(edited.applied() && saved.get() && urlC.equals(ChickPkgConfig.load(data).kuboEndpoint),
                    "edited endpoint is saved after a reachable check");
            check(!edited.report().peerChanged() && third.equals(edited.report().peerId()),
                    "edited endpoint becomes the active peer");
        } finally {
            nodeB.stop(0);
            nodeC.stop(0);
        }
    }

    /** Cancelling a sync mid-resolve throws promptly and does not fall back to (and mark stale) the cached CID. */
    private static void syncCancel(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path game = Files.createDirectories(root.resolve("game"));
        var entered = new CountDownLatch(1);
        String chart = "#TITLE First\n";
        String sha = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(chart.getBytes(StandardCharsets.UTF_8)));
        String manifest = """
                {"schemaVersion":1,"id":"first","name":"First","version":"1",
                 "charts":[{"path":"a.bms","sha256":"%1$s"}],
                 "files":[{"path":"a.bms","fileSize":%2$d,"sha256":"%1$s","category":"chart","preserve":false}]}
                """.formatted(sha, chart.length());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "gui-pack-kubo");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/api/v0/", ex -> {
            switch (ex.getRequestURI().getPath()) {
                case "/api/v0/version" -> send(ex, 200, "{\"Version\":\"0.43.1\"}");
                case "/api/v0/id" -> send(ex, 200, "{\"ID\":\"12D3KooWSync\"}");
                case "/api/v0/ls" -> send(ex, 200, """
                        {"Objects":[{"Links":[{"Name":"chick-pkg.json","Hash":"%s","Type":2}]}]}
                        """.formatted(CID));
                case "/api/v0/cat" -> send(ex, 200, ex.getRequestURI().getQuery().contains("chick-pkg.json")
                        ? manifest : chart);
                case "/api/v0/name/resolve" -> {
                    entered.countDown();
                    try {
                        Thread.sleep(8000);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    ex.close();
                }
                default -> send(ex, 404, "unknown");
            }
        });
        server.start();
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("first", "First", CID, true));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("stall-sub", "Stall Pack", "stall.example.org", true));
            cfg.save(data);
            var st = new ChickPkgConfig.State();
            var rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = "stall-sub";
            rec.name = "Stall Pack";
            rec.address = "stall.example.org";
            rec.resolvedCid = CID;
            rec.lastCid = CID;
            st.packages.put("stall-sub", rec);
            st.save(data);

            var token = new KuboClient.CancellationToken();
            Thread canceller = new Thread(() -> {
                try {
                    if (entered.await(5, TimeUnit.SECONDS)) token.cancel();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            canceller.setDaemon(true);
            canceller.start();
            long t0 = System.nanoTime();
            try {
                var results = new PackageService(data, game).syncSubscriptions(null, token, null);
                throw new AssertionError("cancelled sync must throw; resolve entered=" + (entered.getCount() == 0)
                        + " results=" + results.stream().map(PackageService.SyncSummary::toMap).toList());
            } catch (KuboClient.CancelledException expected) {
                // Mid-flight cancellation of name/resolve.
            }
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            canceller.join(2000);
            check(entered.getCount() == 0 && ms < 6000, "cancel interrupted name/resolve (" + ms + " ms)");
            Path installed = cfg.resolveIpfsRoot(game).resolve("First/a.bms");
            check(Files.readString(installed).equals(chart)
                    && ChickPkgConfig.drainPendingAddedCharts(data).equals(List.of(installed)),
                    "cancelling the second pack preserves the first pack's chart notification exactly once");
            check(!ChickPkgConfig.State.load(data).packages.get("stall-sub").stale,
                    "cancelled sync keeps the cached package unmarked (no offline fallback)");
        } finally {
            server.stop(0);
        }
    }
}
