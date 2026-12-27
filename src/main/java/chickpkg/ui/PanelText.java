package chickpkg.ui;

import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.ChickPkgConfig;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** JavaFX-free labels and formatting for the embedded panel. */
public final class PanelText {
    private PanelText() {}

    static final String CSS = """
            .cp-card { -fx-background-color: -fx-control-inner-background; -fx-background-radius: 6; \
            -fx-border-color: -fx-box-border; -fx-border-radius: 6; -fx-padding: 10; -fx-spacing: 8; }
            .cp-section-title { -fx-font-weight: bold; -fx-font-size: 1.08em; }
            .cp-badge { -fx-background-color: derive(-fx-base, -6%); -fx-background-radius: 10; \
            -fx-border-color: -fx-box-border; -fx-border-radius: 10; -fx-padding: 2 8 2 8; -fx-font-size: 0.92em; }
            .cp-hint { -fx-text-fill: derive(-fx-text-base-color, 40%); -fx-font-size: 0.92em; }
            """;

    /** Stylesheet as a data URL, so no jar URL connection stays open after the class loader closes. */
    public static String stylesheetDataUrl() {
        return "data:text/css;base64," + Base64.getEncoder().encodeToString(CSS.getBytes(StandardCharsets.UTF_8));
    }

    private static final Map<String, String[]> TEXT = new HashMap<>();

    private static void put(String key, String en, String ja, String ko) {
        TEXT.put(key, new String[] { en, ja, ko });
    }

    static {
        put("title.conn", "Connection & Storage", "接続と保存先", "연결 및 저장소");
        put("badge.unchecked", "UNCHECKED", "未確認", "미확인");
        put("btn.check", "Check Kubo", "Kubo を確認", "Kubo 확인");
        put("lbl.rpc", "Kubo RPC", "Kubo RPC", "Kubo RPC");
        put("lbl.token", "Token env", "トークン環境変数", "토큰 환경 변수");
        put("lbl.save", "Save folder", "保存フォルダー", "저장 폴더");
        put("btn.browse", "Browse...", "参照...", "찾아보기...");
        put("title.subs", "Subscriptions / CIDs", "購読 / CID", "구독 / CID");
        put("summary", "%d subscriptions · %d seeding", "購読 %d 件 · シード %d 件", "구독 %d개 · 시딩 %d개");
        put("summary.pub", " · %d published", " · 公開 %d 件", " · 게시 %d개");
        put("btn.sync", "Sync now", "今すぐ同期", "지금 동기화");
        put("btn.unpin", "Unpin", "ピン解除", "핀 해제");
        put("btn.remove", "Remove", "削除", "제거");
        put("lbl.name", "Name", "名前", "이름");
        put("lbl.source", "DNSLink, IPNS, or CID", "DNSLink・IPNS・CID", "DNSLink, IPNS 또는 CID");
        put("btn.add", "+ Add", "+ 追加", "+ 추가");
        put("hint.legacy", "Older pin records will bind to the active Kubo PeerID on the next Check or Sync.",
                "以前のピン記録は次回の確認または同期で現在の Kubo PeerID に関連付けられます。",
                "이전 핀 기록은 다음 확인 또는 동기화 때 현재 Kubo PeerID에 연결됩니다.");
        put("title.policy", "Policy", "ポリシー", "정책");
        put("lbl.seeding", "Seeding", "シード", "시딩");
        put("seed.none", "None", "なし", "없음");
        put("seed.installed_only", "Installed files only", "インストール済みのみ", "설치된 파일만");
        put("seed.full_pack", "Full package", "パッケージ全体", "전체 패키지");
        put("hint.none", "No pinning, no MFS, 0 extra IPFS disk usage",
                "ピンなし・MFS なし・IPFS の追加ディスク使用 0", "핀 없음, MFS 없음, IPFS 추가 디스크 사용 0");
        put("hint.installed_only", "Installed files pinned, no MFS link",
                "インストール済みファイルをピン留め、MFS リンクなし", "설치된 파일 핀 고정, MFS 링크 없음");
        put("hint.installed_only.nobga", "Installed files pinned (BGA excluded), no MFS link",
                "インストール済みファイルをピン留め (BGA 除く)、MFS リンクなし", "설치된 파일 핀 고정 (BGA 제외), MFS 링크 없음");
        put("hint.full_pack", "Full package pinned + /chick-pkg/sub/<id> MFS pointer for IPFS Desktop",
                "パッケージ全体をピン留め + IPFS Desktop 用 MFS ポインター /chick-pkg/sub/<id>",
                "전체 패키지 핀 고정 + IPFS Desktop용 MFS 포인터 /chick-pkg/sub/<id>");
        put("chk.bga", "Include BGA", "BGA を含める", "BGA 포함");
        put("chk.preserve", "Preserve user edits (.orig)", "ユーザー編集を保持 (.orig)", "사용자 수정 보존 (.orig)");
        put("chk.gateway", "Allow HTTP gateway fallback", "HTTP ゲートウェイへのフォールバックを許可", "HTTP 게이트웨이 대체 허용");
        put("title.publish", "Publish package", "パッケージを公開", "패키지 게시");
        put("step.source", "1. Source & metadata", "1. ソースとメタデータ", "1. 원본 및 메타데이터");
        put("step.sign", "2. Signing & Kubo publish", "2. 署名と Kubo 公開", "2. 서명 및 Kubo 게시");
        put("step.result", "3. Result", "3. 結果", "3. 결과");
        put("lbl.folder", "Folder", "フォルダー", "폴더");
        put("btn.scan", "Scan", "スキャン", "스캔");
        put("lbl.id", "ID", "ID", "ID");
        put("lbl.version", "Version", "バージョン", "버전");
        put("lbl.authors", "Authors", "作者", "제작자");
        put("lbl.event", "Event", "イベント", "이벤트");
        put("chk.stagefile", "Keep stagefile", "STAGEFILE を保持", "STAGEFILE 유지");
        put("btn.saveToml", "Save chick-pkg.toml", "chick-pkg.toml を保存", "chick-pkg.toml 저장");
        put("lbl.key", "Signing key", "署名鍵", "서명 키");
        put("btn.newKey", "New key...", "新しい鍵...", "새 키...");
        put("btn.importKey", "Import to Kubo", "Kubo に取り込む", "Kubo로 가져오기");
        put("chk.keep", "Keep seeding / Expose in MFS", "シード継続 / MFS に公開", "시딩 유지 / MFS에 노출");
        put("chk.ipns", "Also publish to IPNS", "IPNS にも公開", "IPNS에도 게시");
        put("btn.publish", "Publish", "公開", "게시");
        put("lbl.cid", "CID", "CID", "CID");
        put("btn.copy", "Copy", "コピー", "복사");
        put("btn.addSub", "Add to subscriptions", "購読に追加", "구독에 추가");
        put("dlg.newKey", "Key name", "鍵の名前", "키 이름");
        put("dlg.importKey", "Send the private signing key to the Kubo node at %s?",
                "署名用の秘密鍵を %s の Kubo ノードへ送信しますか?", "서명용 개인 키를 %s의 Kubo 노드로 보낼까요?");
        put("dlg.remote", "This endpoint is not on this computer.", "この接続先はこのコンピューター上にありません。",
                "이 연결 대상은 이 컴퓨터에 있지 않습니다.");
        put("dlg.peer", "The Kubo PeerID differs from the last known node.", "Kubo の PeerID が前回のノードと異なります。",
                "Kubo PeerID가 마지막으로 확인한 노드와 다릅니다.");
        put("dlg.peerUnknown", "The Kubo PeerID could not be verified.", "Kubo の PeerID を確認できませんでした。",
                "Kubo PeerID를 확인할 수 없습니다.");
        put("dlg.replaceSub", "Subscription '%s' already exists. Replace its source with '%s'?",
                "購読 '%s' は既に存在します。ソースを '%s' に置き換えますか?",
                "구독 '%s'이(가) 이미 있습니다. 원본을 '%s'(으)로 바꿀까요?");
        put("err.endpointChanged", "Kubo endpoint or PeerID changed before key export; retry to confirm.",
                "鍵を送信する前に Kubo の接続先または PeerID が変わりました。再度確認してください。",
                "키를 보내기 전에 Kubo 연결 대상 또는 PeerID가 바뀌었습니다. 다시 확인해 주세요.");
        put("dlg.remove", "Remove subscription '%s'? Installed files and recorded pins are kept; use Unpin first to release pins.",
                "購読 '%s' を削除しますか? インストール済みファイルとピン記録は残ります。ピンを外すには先にピン解除を使ってください。",
                "구독 '%s'을(를) 제거할까요? 설치된 파일과 핀 기록은 남습니다. 핀을 풀려면 먼저 핀 해제를 사용하세요.");
        put("st.checking", "Checking Kubo...", "Kubo を確認中...", "Kubo 확인 중...");
        put("st.checked", "Kubo check complete", "Kubo の確認が完了しました", "Kubo 확인 완료");
        put("st.syncing", "Syncing...", "同期中...", "동기화 중...");
        put("st.synced", "Sync complete: %d package(s)", "同期完了: %d 件", "동기화 완료: %d개");
        put("st.unpinned", "Unpinned %s", "%s のピンを解除しました", "%s 핀 해제됨");
        put("st.saved", "Saved", "保存しました", "저장됨");
        put("st.scanned", "Scanned %s", "%s をスキャンしました", "%s 스캔 완료");
        put("st.publishing", "Publishing...", "公開中...", "게시 중...");
        put("st.published", "Published %s", "%s を公開しました", "%s 게시됨");
        put("st.keyImported", "Key imported to Kubo: %s", "Kubo に鍵を取り込みました: %s", "Kubo로 키를 가져왔습니다: %s");
        put("st.error", "Error: %s", "エラー: %s", "오류: %s");
        put("err.source", "Enter a DNSLink, IPNS name, or CID", "DNSLink・IPNS 名・CID を入力してください",
                "DNSLink, IPNS 이름 또는 CID를 입력하세요");
        put("grp.published", "Published", "公開済み", "게시됨");
        put("row.source", "Source", "ソース", "원본");
        put("row.root", "Root CID", "ルート CID", "루트 CID");
        put("row.pin", "Pin", "ピン", "핀");
        put("row.mfs", "MFS", "MFS", "MFS");
        put("row.local", "Local", "ローカル", "로컬");
        put("row.peer", "PeerID", "PeerID", "PeerID");
        put("row.checked", "Last checked", "最終確認", "마지막 확인");
        put("row.drift", "Drift", "ドリフト", "드리프트");
        put("row.version", "Version", "バージョン", "버전");
        put("none", "(none)", "(なし)", "(없음)");
        put("never", "never", "未実施", "없음");
    }

    private static int lang(Locale locale) {
        String l = locale == null ? "" : locale.getLanguage();
        return switch (l) {
            case "ja" -> 1;
            case "ko" -> 2;
            default -> 0;
        };
    }

    public static String t(Locale locale, String key) {
        String[] values = TEXT.get(key);
        return values == null ? key : values[lang(locale)];
    }

    public static String t(Locale locale, String key, Object... args) {
        return String.format(t(locale, key), args);
    }

    public static String seedingLabel(Locale locale, ChickPkgConfig.Seeding seeding) {
        return t(locale, "seed." + seeding.name());
    }

    /** One-line description of what the selected seeding policy costs on the IPFS node. */
    public static String seedingHint(Locale locale, ChickPkgConfig.Seeding seeding, boolean includeBga) {
        if (seeding == ChickPkgConfig.Seeding.installed_only && !includeBga)
            return t(locale, "hint.installed_only.nobga");
        return t(locale, "hint." + seeding.name());
    }

    /** Collapsed tree label: {@code Name [status · seeding]}; every drift flag is listed, none masked. */
    public static String subscriptionSummary(Locale locale, String name, String lifecycle, boolean checked,
            Collection<String> drifts, String seeding) {
        String status;
        if (drifts != null && !drifts.isEmpty()) status = String.join(", ", drifts);
        else if (!checked) status = t(locale, "badge.unchecked");
        else status = "INSTALLED".equals(lifecycle) ? "SYNCED" : lifecycle;
        return name + " [" + status + " · " + seeding + "]";
    }

    public static String summaryLine(Locale locale, int subscriptions, int seeding, int published) {
        String text = t(locale, "summary", subscriptions, seeding);
        return published > 0 ? text + t(locale, "summary.pub", published) : text;
    }

    public static String badge(Locale locale, String nodeState, String version, String peerId, boolean peerChanged) {
        if (nodeState == null || "UNCHECKED".equals(nodeState)) return t(locale, "badge.unchecked");
        if ("KUBO_OFFLINE".equals(nodeState)) return "KUBO_OFFLINE";
        if (peerChanged) return "PEER_CHANGED";
        String text = "Kubo v" + version + " · Peer " + shortPeer(peerId);
        return "DEGRADED".equals(nodeState) ? text + " · DEGRADED" : text;
    }

    public static String shortPeer(String peerId) {
        if (peerId == null || peerId.isBlank()) return "?";
        return peerId.length() <= 10 ? peerId : peerId.substring(0, 4) + "…" + peerId.substring(peerId.length() - 4);
    }

    /** True when the configured RPC URL leaves this computer; a blank URL means local auto-discovery. */
    public static boolean isRemoteRpc(String rpcUrl) {
        if (rpcUrl == null || rpcUrl.isBlank()) return false;
        try {
            return !KuboClient.isLoopbackUri(URI.create(rpcUrl.trim()));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /** Private key export needs confirmation for remote endpoints, unknown peers, or a changed node. */
    public static boolean keyImportNeedsConfirm(String rpcUrl, String lastPeerId, String currentPeerId) {
        boolean peerUnknown = currentPeerId == null || currentPeerId.isBlank();
        boolean peerChanged = lastPeerId != null && !lastPeerId.isBlank()
                && !peerUnknown && !lastPeerId.equals(currentPeerId);
        return isRemoteRpc(rpcUrl) || peerUnknown || peerChanged;
    }

    /** Derives a unique subscription ID from the display name, falling back to the source text. */
    public static String subscriptionId(String name, String source, Collection<String> existing) {
        String base = slug(name);
        if (base.isEmpty()) base = slug(source);
        if (base.isEmpty()) base = "sub-" + Integer.toHexString(Objects.hashCode(source));
        String id = base;
        for (int n = 2; existing.contains(id); n++) id = base + "-" + n;
        return id;
    }

    private static String slug(String text) {
        if (text == null) return "";
        String s = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        return s.length() > 48 ? s.substring(0, 48).replaceFirst("-+$", "") : s;
    }

    public static String time(Locale locale, long epochMs) {
        if (epochMs <= 0) return t(locale, "never");
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(epochMs));
    }

    public static String orNone(Locale locale, String value) {
        return value == null || value.isBlank() ? t(locale, "none") : value;
    }

    public static String message(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getMessage() == null) cause = cause.getCause();
        return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    }
}
