package chickpkg.ui;

import chickpkg.crypto.KeyScope;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgManifest;
import chickpkg.pkg.LocalPackageSigner;
import chickpkg.pkg.LocalizedMessage;
import chickpkg.pkg.PackagePublisher.PublishStage;
import chickpkg.pkg.PackageService;
import chickpkg.pkg.WalUpdater;
import chickpkg.ui.PublishFlowModel.PublishedInfo;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/**
 * Group 39: headless UI presentation models (same package, no JavaFX toolkit), the locale resolution chain,
 * structured backend warnings and the crypto / pkg split keeping the v3 signing bytes unchanged.
 */
public final class ChickPkgUiModelTest {
    private static final Locale EN = Locale.ENGLISH, JA = Locale.JAPANESE, KO = Locale.KOREAN;
    private static final String CID = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
    private static final String CID2 = "bafybeihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku";
    private static final String IPNS = "k51qzi5uqu5dlvj2baxnqndepeb86cbk3ng7n3i46uzyxzyqj2xjonzllnv0v8";
    private static final String PEER = "12D3KooWabcdefgh";

    private ChickPkgUiModelTest() {}

    public static void main(String[] args) throws Exception {
        runAll();
        System.out.println("[PASS] Headless UI models (Group 39)");
    }

    public static void runAll() throws Exception {
        publishFlow();
        syncFlow();
        panelText();
        structuredWarnings();
        signingBytesUnchanged();
        Path root = Files.createTempDirectory("ui-model");
        try {
            localeChain(root);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private interface Body { void run() throws Exception; }

    private static void expect(Class<? extends Throwable> type, String label, Body body) throws Exception {
        try {
            body.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) return;
            throw t;
        }
        throw new AssertionError(label);
    }

    private static PublishedInfo info(String cid, boolean ipnsPublished) {
        return new PublishedInfo("pack", "Pack", cid, IPNS, ipnsPublished, "pub-key", "ipns-key", "Pack IPNS");
    }

    private static void publishFlow() {
        var flow = new PublishFlowModel();
        check(flow.stage() == PublishFlowModel.Stage.IDLE && flow.cidText().isEmpty() && !flow.cidIssued(), "idle");

        // Publishing (게시) nests stage 1 CID issuance and stage 2 IPNS pointer publishing.
        flow.folderSelected("pkgA");
        flow.started("pkgA");
        check(flow.stage() == PublishFlowModel.Stage.CID_ISSUING, "stage 1 starts");
        flow.progressed(PublishStage.UPLOADING);
        check(flow.stage() == PublishFlowModel.Stage.CID_ISSUING, "upload is stage 1");
        flow.progressed(PublishStage.IPNS_PUBLISHING);
        check(flow.stage() == PublishFlowModel.Stage.IPNS_PUBLISHING, "stage 2 after the CID commit");
        var done = info(CID, true);
        check(flow.committed("pkgA", done, true, false) == PublishFlowModel.Stage.DONE, "DONE");
        check(flow.lastPublish() == done && flow.cidText().equals(CID) && flow.cidIssued(), "DONE fills CID field");
        check(flow.shareAddress().equals("ipns://" + IPNS) && flow.hasActiveIpns(), "DONE shares the IPNS address");
        flow.progressed(PublishStage.SIGNING);
        check(flow.stage() == PublishFlowModel.Stage.DONE, "late progress never reopens a finished attempt");

        // PARTIAL: CID committed, IPNS failed or pending; Copy offers the CID until IPNS is retried.
        flow.started("pkgA");
        check(flow.lastPublish() == done, "a same-folder attempt keeps the previous result while running");
        var partial = info(CID2, false);
        check(flow.committed("pkgA", partial, true, true) == PublishFlowModel.Stage.PARTIAL, "PARTIAL on IPNS failure");
        check(flow.cidText().equals(CID2) && flow.shareAddress().equals(CID2) && !flow.hasActiveIpns(),
                "PARTIAL shares the committed CID");
        flow.started("pkgA");
        check(flow.committed("pkgA", partial, true, false) == PublishFlowModel.Stage.PARTIAL,
                "PARTIAL when requested IPNS was not updated (stale)");
        check(flow.committed("pkgA", partial, false, false) == PublishFlowModel.Stage.DONE, "CID-only publish is DONE");
        flow.ipnsRetryFailed();
        check(flow.stage() == PublishFlowModel.Stage.PARTIAL && flow.cidText().equals(CID2), "retry failure keeps CID");
        flow.ipnsRetried(partial.withIpnsPublished(IPNS));
        check(flow.stage() == PublishFlowModel.Stage.DONE && flow.hasActiveIpns()
                && flow.shareAddress().equals("ipns://" + IPNS), "IPNS retry completes stage 2");

        // FAILED before the CID commit (same folder) preserves; CANCELLED before the commit clears.
        var kept = flow.lastPublish();
        flow.started("pkgA");
        check(flow.aborted(false) == PublishFlowModel.Stage.FAILED && flow.lastPublish() == kept
                && flow.cidText().equals(CID2), "FAILED preserves the same-folder result");
        flow.started("pkgA");
        check(flow.aborted(true) == PublishFlowModel.Stage.CANCELLED && flow.lastPublish() == null
                && flow.cidText().isEmpty() && flow.shareAddress().isEmpty(), "CANCELLED clears the result");

        // Switching or scanning another folder clears a stale CID; the same normalized folder keeps it.
        flow.started("pkgA");
        flow.committed("pkgA", done, false, false);
        check(!flow.folderSelected(" pkgA" + java.io.File.separator + "."), "same normalized folder keeps result");
        check(flow.folderSelected("pkgB") && flow.lastPublish() == null && flow.cidText().isEmpty(),
                "other folder clears the stale CID");
        check(!flow.folderSelected("pkgB"), "nothing left to clear");

        // A result committed after the user switched folders is never shown in Step 3.
        flow.started("pkgA");
        flow.folderSelected("pkgC");
        check(flow.committed("pkgA", done, false, false) == PublishFlowModel.Stage.DONE && flow.lastPublish() == null,
                "result of a previously selected folder is not offered");
        check(PublishFlowModel.normalize("  ").isEmpty(), "blank folder");

        // Banner retry of folder A while folder B is selected: the selection and B's Step 3 result are kept,
        // and A's completion / cancellation never touches B.
        var retry = new PublishFlowModel();
        retry.folderSelected("pkgB");
        retry.started("pkgB");
        var bResult = info(CID2, false);
        retry.committed("pkgB", bResult, false, false);
        retry.started("pkgA");
        check(retry.selectedFolder().equals(PublishFlowModel.normalize("pkgB"))
                && retry.attemptFolder().equals(PublishFlowModel.normalize("pkgA"))
                && retry.lastPublish() == bResult, "retrying A keeps B selected with its result");
        check(retry.committed("pkgA", done, false, false) == PublishFlowModel.Stage.DONE
                && retry.lastPublish() == bResult && retry.cidText().equals(CID2), "A's completion never clobbers B");
        retry.started("pkgA");
        check(retry.aborted(true) == PublishFlowModel.Stage.CANCELLED && retry.lastPublish() == bResult,
                "cancelling A's retry keeps B's result");

        var copied = done.withIpnsPublished("");
        check(copied.ipnsPublished() && copied.ipnsId().isEmpty() && copied.shareAddress().equals(CID),
                "blank IPNS id falls back to the CID");
    }

    private static void syncFlow() throws Exception {
        var ok = new SyncFlowModel();
        check(ok.state() == SyncFlowModel.State.SYNCING && ok.outcome() == null, "starts syncing");
        check(ok.syncCommitted(false) && ok.state() == SyncFlowModel.State.RECONCILING, "reconcile after commit");
        var online = report(PackageService.NodeReconcileState.ONLINE);
        ok.reconciled(online, null);
        check(ok.outcome() == SyncFlowModel.State.DONE && ok.error() == null && ok.report() == online,
                "SYNCING -> RECONCILING -> DONE");

        // reconcile returns KUBO_OFFLINE / DEGRADED (incl. incomplete audits) without throwing: never DONE.
        for (var state : List.of(PackageService.NodeReconcileState.KUBO_OFFLINE,
                PackageService.NodeReconcileState.DEGRADED, PackageService.NodeReconcileState.UNCHECKED)) {
            var incomplete = new SyncFlowModel();
            incomplete.syncCommitted(false);
            var rep = report(state);
            incomplete.reconciled(rep, null);
            check(incomplete.outcome() == SyncFlowModel.State.DONE_UNVERIFIED && incomplete.report() == rep
                    && incomplete.error() == null, state + " report is DONE_UNVERIFIED and retained");
        }

        var cancelledCheck = new SyncFlowModel();
        cancelledCheck.syncCommitted(false);
        cancelledCheck.reconciled(null, new KuboClient.CancelledException());
        check(cancelledCheck.outcome() == SyncFlowModel.State.DONE_UNVERIFIED
                && cancelledCheck.error() instanceof KuboClient.CancelledException,
                "cancelled reconcile after commit is DONE_UNVERIFIED, never CANCELLED");

        var failedCheck = new SyncFlowModel();
        failedCheck.syncCommitted(false);
        failedCheck.reconciled(null, new IOException("offline"));
        check(failedCheck.outcome() == SyncFlowModel.State.DONE_UNVERIFIED, "failed reconcile is DONE_UNVERIFIED");

        var lateCancel = new SyncFlowModel();
        check(!lateCancel.syncCommitted(true) && lateCancel.outcome() == SyncFlowModel.State.DONE_UNVERIFIED
                && lateCancel.error() instanceof KuboClient.CancelledException, "cancel after commit skips the check");

        var cancelled = new SyncFlowModel();
        check(cancelled.syncAborted(false, new KuboClient.CancelledException()) == SyncFlowModel.State.CANCELLED,
                "SYNCING -> CANCELLED");
        cancelled.localRefresh();
        check(cancelled.state() == SyncFlowModel.State.LOCAL_REFRESH
                && cancelled.outcome() == SyncFlowModel.State.CANCELLED, "CANCELLED -> LOCAL_REFRESH");
        expect(IllegalStateException.class, "no remote reconcile after a cancelled sync",
                () -> cancelled.syncCommitted(false));

        var userCancel = new SyncFlowModel();
        check(userCancel.syncAborted(true, new IOException("lock")) == SyncFlowModel.State.CANCELLED,
                "a user cancel wins over the error type");

        var failed = new SyncFlowModel();
        check(failed.syncAborted(false, new IOException("x")) == SyncFlowModel.State.FAILED, "SYNCING -> FAILED");
        failed.localRefresh();
        check(failed.state() == SyncFlowModel.State.LOCAL_REFRESH, "FAILED -> LOCAL_REFRESH");
        expect(IllegalStateException.class, "no reconcile after a failed sync", () -> failed.reconciled(online, null));

        expect(IllegalStateException.class, "local refresh never follows a committed sync", ok::localRefresh);
        expect(IllegalStateException.class, "a committed sync cannot be aborted",
                () -> ok.syncAborted(true, new KuboClient.CancelledException()));
        expect(IllegalStateException.class, "reconcile needs a committed sync", () -> new SyncFlowModel().reconciled(online, null));
    }

    private static PackageService.ReconcileReport report(PackageService.NodeReconcileState state) {
        return new PackageService.ReconcileReport(state, "0.43.0", "http://127.0.0.1:5001", PEER, PEER, false, 0L,
                false, List.of(), List.of(), EnumSet.noneOf(PackageService.DriftKind.class), List.of());
    }

    private static void panelText() {
        check(PanelText.badge(EN, "ONLINE", "0.43.0", PEER, true).equals("PEER_CHANGED · Peer 12D3…efgh"), "EN badge");
        check(PanelText.badge(KO, "ONLINE", "0.43.0", PEER, true).equals("피어 변경 · 피어 12D3…efgh"), "KO badge");
        check(PanelText.badge(JA, "DEGRADED", "0.43.0", PEER, true).equals("ピア変更 · ピア 12D3…efgh"), "JA badge");
        for (String blank : Arrays.asList(null, "", " ")) {
            check(PanelText.badge(EN, "ONLINE", "0.43.0", blank, true).equals("PEER_CHANGED"), "EN badge, no peer");
            check(PanelText.badge(KO, "ONLINE", "0.43.0", blank, true).equals("피어 변경"), "KO badge, no peer");
            check(PanelText.badge(JA, "ONLINE", "0.43.0", blank, true).equals("ピア変更"), "JA badge, no peer");
        }
        check(PanelText.t(EN, "peer.banner.body").contains("same endpoint")
                && PanelText.t(EN, "peer.banner.keyExportNote").contains("pack IPNS key")
                && PanelText.t(EN, "peer.banner.keyExportNote").contains("publisher signing key never leaves"),
                "peer banner states the same-endpoint and 2-tier key rules");

        // formatMessage never throws or leaks %s on argument count / type mismatches.
        String fallback = "Missing pin: fb";
        check(PanelText.formatMessage(KO, LocalizedMessage.of("msg.reconcile.missingPin", fallback, "a", "b"))
                .equals(fallback), "too many args fall back");
        check(PanelText.formatMessage(JA, LocalizedMessage.of("msg.reconcile.cannotInspectFile", fallback, "a"))
                .equals(fallback), "too few args fall back");
        check(PanelText.formatMessage(KO, LocalizedMessage.of("msg.reconcile.missingPin", fallback, CID))
                .equals("핀이 없습니다: " + CID), "matching args format");

        // KO publish glossary: 게시 = whole publish / IPNS reflection, 발행 = CID commit.
        check(PanelText.t(KO, "drift.IPNS_PENDING").equals("IPNS 미게시"), "KO IPNS_PENDING");
        check(PanelText.t(KO, "msg.reconcile.ipnsPending").equals("IPNS 미게시: 발행된 CID가 아직 IPNS에 반영되지 않았습니다"),
                "KO ipnsPending");
        check(PanelText.t(KO, "pub.ipnsStale", "bafy…abc").startsWith("IPNS 미갱신: bafy…abc IPNS 반영 중 새 CID가 발행되었습니다"),
                "KO ipnsStale");
        check(PanelText.t(KO, "pub.uploading", "p", 1, 2, "1 B", "2 B").contains("게시 중 · CID 발행"),
                "KO upload is CID issuance inside publishing");
        check(PanelText.t(KO, "pub.ipns", "p").contains("IPNS 반영"), "KO stage 2 is IPNS reflection");
        check(PanelText.t(KO, "pub.partialIpns", "c", "e").startsWith("CID 발행 완료"), "KO partial keeps CID issued");
        for (String key : List.of("sync.doneUnverified", "pub.stage.done_unverified", "badge.peerShort")) {
            String e = PanelText.t(EN, key), j = PanelText.t(JA, key), k = PanelText.t(KO, key);
            check(!e.equals(key) && !j.equals(e) && !k.equals(e) && !k.equals(j), "localized " + key);
        }
        check(PanelText.t(EN, "sync.doneUnverified", 2).equals("Sync complete (unverified): 2 package(s)")
                && PanelText.t(KO, "sync.doneUnverified", 2).equals("동기화 완료 (미검증): 2개"), "DONE_UNVERIFIED status");
        check(PanelText.t(JA, "pub.stage." + PublishBanner.Stage.DONE_UNVERIFIED.name().toLowerCase(Locale.ROOT))
                .equals("完了 (未検証)"), "DONE_UNVERIFIED banner stage");
    }

    private static void structuredWarnings() throws Exception {
        // PinOwnership emits keyed messages at the source (package-private API reached reflectively from here).
        var state = new ChickPkgConfig.State();
        var record = new ChickPkgConfig.State.PackageRecord();
        record.id = "cid-legacy";
        List<LocalizedMessage> warnings = new ArrayList<>();
        Method partial = pinOwnership("addPartialPins");
        partial.invoke(null, null, state, record, Set.of("a.bms"), null, warnings);
        Method reconcile = pinOwnership("reconcilePins");
        reconcile.invoke(null, null, state, record, CID, Set.of(), null, warnings);
        check(warnings.stream().map(LocalizedMessage::key).toList()
                .equals(List.of("msg.pin.seedingSkippedLegacyOwner", "msg.pin.mfsSkippedLegacyOwner")),
                "PinOwnership keys: " + warnings);
        check(warnings.get(1).fallback().equals("MFS skipped: invalid legacy owner ID; pins unchanged"),
                "English fallback text unchanged");
        check(PanelText.formatMessage(KO, warnings.get(0)).equals("시딩을 건너뛰었습니다: 이전 형식의 소유자 ID가 잘못되었습니다"),
                "KO pin warning");

        var unresolved = LocalizedMessage.of("msg.pin.unresolvedCid", "Unresolved pin CID: a.bms", "a.bms");
        var applied = new WalUpdater.ApplyResult(List.of(), 1, 0, 0, List.of(unresolved));
        check(applied.warnings().equals(List.of("Unresolved pin CID: a.bms"))
                && applied.warningMessages().equals(List.of(unresolved)), "ApplyResult keeps the string fallback");
        check(PanelText.formatMessage(JA, applied.warningMessages().get(0)).equals("ピンの CID を解決できません: a.bms"),
                "JA apply warning");
        expect(UnsupportedOperationException.class, "ApplyResult warnings immutable",
                () -> applied.warningMessages().add(unresolved));
        expect(UnsupportedOperationException.class, "ApplyResult string warnings immutable",
                () -> applied.warnings().add("x"));

        List<String> text = new ArrayList<>();
        LocalizedMessage.fallbackSink(text).add(unresolved);
        check(text.equals(List.of("Unresolved pin CID: a.bms")), "fallback sink writes through");

        // Reconcile entries copy detailMessages: immutable, and later edits to the source list do not leak in.
        var source = new ArrayList<>(List.of(unresolved));
        var entry = new PackageService.PublishedReconcileEntry("id", "n", "1", "", "OK", false, CID, "", "", "", "",
                "", EnumSet.noneOf(PackageService.DriftKind.class), new ArrayList<>(List.of("x")), source);
        source.add(unresolved);
        check(entry.detailMessages().size() == 1, "detailMessages copied");
        expect(UnsupportedOperationException.class, "published detailMessages immutable",
                () -> entry.detailMessages().add(unresolved));
        check(!entry.toMap().containsKey("detailMessages") && entry.toMap().get("details").equals(List.of("x")),
                "toMap unchanged");
    }

    private static Method pinOwnership(String name) throws ClassNotFoundException {
        for (Method m : Class.forName("chickpkg.pkg.PinOwnership").getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new AssertionError("PinOwnership." + name);
    }

    /** The crypto core works on pure value records; the canonical v4 bytes and files digest are deterministic. */
    private static void signingBytesUnchanged() throws Exception {
        String pub = "MCowBQYDK2VwAyEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        String digest = "0".repeat(64);
        byte[] plain = PackageSigner.canonicalSigningPayload("pack", "2026-1-1", "ed25519", "raw32-base64",
                KeyScope.publisher, pub, IPNS, IPNS, digest, List.of(), 1700000000000L);
        byte[] withSub = PackageSigner.canonicalSigningPayload("pack", "2026-1-1", "ed25519", "raw32-base64",
                KeyScope.publisher, pub, IPNS, IPNS, digest,
                List.of(new PackageSigner.SubpackageEntry("child", "c", "", IPNS, "")), 1700000000000L);
        check(plain.length == 552 && sha256(plain).equals("32e8d8770bb8e581e447c1219cf4db81102899e631f5a481a940bfd66482508b"),
                "v4 payload bytes without subpackages");
        check(withSub.length == 684 && sha256(withSub).equals("b216d04aed04e39d784d55730df7efc93d939abf1fdd0ce48c7befcccfe3c441"),
                "v4 payload bytes with a subpackage");

        var files = new LinkedHashMap<String, ChickPkgManifest.FileEntry>();
        files.put("song/b.ogg", new ChickPkgManifest.FileEntry("song/b.ogg", 7, "AB".repeat(32),
                ChickPkgManifest.Category.AUDIO, true));
        files.put("song/a.bms", new ChickPkgManifest.FileEntry("song/a.bms", 12, "cd".repeat(32),
                ChickPkgManifest.Category.CHART, false));
        files.put("chick-pkg-index.json", new ChickPkgManifest.FileEntry("chick-pkg-index.json", 1, "ee".repeat(32),
                ChickPkgManifest.Category.OTHER, false));
        files.put("chick-pkg-sig.json", new ChickPkgManifest.FileEntry("chick-pkg-sig.json", 1, "ee".repeat(32),
                ChickPkgManifest.Category.OTHER, false));
        String expected = "9484e6ba0615ee25139d480af7c1665c4f059aa5f87426b52e0c4467ebff7088";
        check(LocalPackageSigner.computeFilesDigest(files).equals(expected), "files digest unchanged");
        check(PackageSigner.computeFilesDigest(List.of(
                new PackageSigner.DigestEntry("song/a.bms", 12, "cd".repeat(32), "chart", false),
                new PackageSigner.DigestEntry("song/b.ogg", 7, "ab".repeat(32), "audio", true))).equals(expected),
                "crypto digest over pure entries");
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void localeChain(Path root) throws Exception {
        Path data = Files.createDirectories(root.resolve("data"));
        Path game = Files.createDirectories(root.resolve("game"));
        Files.writeString(data.resolve("config.toml"), "# user comment\n[ui]\nlocale = \"ko\"\n", StandardCharsets.UTF_8);
        Files.writeString(game.resolve("config_sys.json"), "{\"language\": \"ja\"}", StandardCharsets.UTF_8);
        Map<String, String> env = new HashMap<>(), props = new HashMap<>();

        check(resolve("en-US", env, props, data, game, KO) == EN, "1. --locale wins");
        env.put(LocaleResolver.ENV_VAR, "ja_JP");
        props.put(LocaleResolver.SYSTEM_PROPERTY, "en");
        check(resolve(null, env, props, data, game, KO) == JA, "2. environment");
        check(resolve("fr", env, props, data, game, KO) == JA, "unsupported --locale falls through");
        env.clear();
        check(resolve(null, env, props, data, game, KO) == EN, "2. system property");
        props.clear();
        check(resolve(null, env, props, data, game, EN) == KO, "3. config.toml [ui] locale");

        ChickPkgConfig.update(data, cfg -> cfg.uiLocale = ChickPkgConfig.UI_LOCALE_AUTO);
        String saved = Files.readString(data.resolve("config.toml"), StandardCharsets.UTF_8);
        check(saved.contains("# user comment") && saved.contains("locale = \"auto\""), "lossless [ui] update: " + saved);
        check(resolve(null, env, props, data, game, KO) == JA, "\"auto\" falls through to 4. host config");
        ChickPkgConfig.update(data, cfg -> cfg.gatewayFallback = true);
        check(Files.readString(data.resolve("config.toml"), StandardCharsets.UTF_8).contains("locale = \"auto\"")
                && ChickPkgConfig.load(data).uiLocale.equals("auto"), "unrelated saves keep [ui]");

        Files.writeString(game.resolve("config_sys.json"), "{not json", StandardCharsets.UTF_8);
        Files.writeString(game.resolve("config_player.json"), "{\"locale\": \"ko_KR\"}", StandardCharsets.UTF_8);
        check(resolve(null, env, props, data, game, EN) == KO, "malformed config_sys.json is skipped");
        Files.delete(game.resolve("config_player.json"));
        check(resolve(null, env, props, data, game, JA) == JA, "5. JVM default");
        check(resolve(null, env, props, data, game, Locale.FRENCH) == EN, "unsupported default falls back to English");
        check(resolve(null, env, props, root.resolve("missing"), root.resolve("none"), null) == EN, "nothing set");

        Path fresh = Files.createDirectories(root.resolve("fresh"));
        ChickPkgConfig.update(fresh, cfg -> cfg.gatewayFallback = true);
        check(!Files.readString(fresh.resolve("config.toml"), StandardCharsets.UTF_8).contains("[ui]"),
                "default locale writes no [ui] table");

        check(LocaleResolver.supported("auto") == null && LocaleResolver.supported(" ") == null
                && LocaleResolver.supported("KO") == KO && LocaleResolver.supported("ja-JP") == JA, "tag normalization");
        check(LocaleResolver.supported("ko_KR") == KO && LocaleResolver.supported("EN") == EN
                && LocaleResolver.supported("kok-IN") == null && LocaleResolver.supported("jam") == null
                && LocaleResolver.supported("eng") == null, "exact primary language subtag only");
        // An unsupported tag sharing a prefix (Konkani) must fall through to lower-priority sources.
        check(resolve("kok-IN", env, props, data, game, JA) == JA, "kok-IN --locale falls through");
    }

    private static Locale resolve(String cli, Map<String, String> env, Map<String, String> props, Path data,
            Path game, Locale systemDefault) {
        return new LocaleResolver(cli, env::get, props::get, data, game, systemDefault).resolve();
    }
}
