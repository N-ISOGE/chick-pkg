package chickpkg.ui;

import chickpkg.crypto.PublisherProfileMeta;
import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.LocalizedMessage;
import chickpkg.pkg.PackageService;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** JavaFX-free labels and formatting for the standalone GUI. */
public final class PanelText {
    private PanelText() {}

    static final String CSS = """
            .cp-card { -fx-background-color: -fx-control-inner-background; -fx-background-radius: 6; \
            -fx-border-color: -fx-box-border; -fx-border-radius: 6; -fx-padding: 10; -fx-spacing: 8; }
            .cp-section-title { -fx-font-weight: bold; -fx-font-size: 1.08em; }
            .cp-badge { -fx-background-color: derive(-fx-base, -6%); -fx-background-radius: 10; \
            -fx-border-color: -fx-box-border; -fx-border-radius: 10; -fx-padding: 2 8 2 8; -fx-font-size: 0.92em; }
            .cp-hint { -fx-text-fill: derive(-fx-text-base-color, 40%); -fx-font-size: 0.92em; }
            .cp-recovery { -fx-background-color: derive(-fx-accent, 85%); -fx-border-color: -fx-accent; \
            -fx-border-width: 0 0 1 0; }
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
        put("win.title", "chick-pkg Settings", "chick-pkg 設定", "chick-pkg 설정");
        put("btn.save", "Save", "保存", "저장");
        put("btn.close", "Close", "閉じる", "닫기");
        put("btn.dontSave", "Don't Save", "保存しない", "저장 안 함");
        put("dlg.unsaved", "Save changes before closing?", "閉じる前に変更を保存しますか?", "닫기 전에 변경 사항을 저장할까요?");
        put("dlg.unsavedConn", "Kubo RPC / Token settings have not been verified & applied via 'Check Kubo'. Close without applying?",
                "Kubo RPC・トークン設定はまだ「Kubo を確認」で検証・適用されていません。適用せずに閉じますか?",
                "Kubo RPC / 토큰 설정이 아직 'Kubo 확인'으로 검증·적용되지 않았습니다. 적용하지 않고 닫을까요?");
        put("tip.unpin", "Keep subscription and local song files; only stop seeding (unpin & remove MFS) on this node.",
                "購読とローカル曲ファイルは残し、このノードのシード(ピン・MFS)のみ停止します。",
                "구독과 로컬 곡 파일은 유지하고 이 노드의 시딩(핀·MFS)만 중지합니다.");
        put("tip.remove", "Delete local package folder, optionally release subscription pins/MFS on this node, and remove from subscriptions.",
                "ローカルフォルダーを削除し、必要に応じてこのノードの購読ピン・MFS を解除して購読一覧から削除します。",
                "로컬 패키지 폴더를 삭제하고, 선택 시 이 노드의 구독 핀·MFS를 해제한 뒤 구독 목록에서 제거합니다.");
        put("chk.removeReleasePins", "Also release Kubo pins & MFS", "Kubo のピンと MFS も解除する",
                "Kubo 핀·MFS도 함께 해제");
        put("btn.detachMfs", "Detach MFS", "MFS を切り離す", "MFS 분리");
        put("tip.detachMfs", "Stop tracking a drifted MFS entry on this node. The MFS entry itself is not changed.",
                "このノードでずれた MFS 項目の追跡のみを解除します。MFS 項目自体は変更しません。",
                "이 노드에서 어긋난 MFS 항목의 추적만 해제합니다. MFS 항목 자체는 변경하지 않습니다.");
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
        put("hint.legacy", "Pin records from an older state version have no known Kubo PeerID and stay quarantined: they are protected from automatic unpinning and never bound automatically. Re-pin or manage them manually.",
                "古い状態バージョンのピン記録は Kubo PeerID が不明なため隔離されたままです。自動でピン解除されず、自動で関連付けられることもありません。手動で再ピン留めまたは管理してください。",
                "이전 상태 버전의 핀 기록은 Kubo PeerID를 알 수 없어 격리된 상태로 유지됩니다. 자동으로 핀 해제되지 않으며 자동으로 연결되지도 않습니다. 수동으로 다시 핀 고정하거나 관리하세요.");
        put("rec.banner", "An interrupted install transaction (tx.journal) is pending. Recover it before syncing or changing the save folder.",
                "中断されたインストール処理 (tx.journal) が残っています。同期や保存フォルダーの変更の前に復旧してください。",
                "중단된 설치 트랜잭션(tx.journal)이 남아 있습니다. 동기화하거나 저장 폴더를 바꾸기 전에 복구하세요.");
        put("btn.recoverNow", "Recover Now", "今すぐ復旧", "지금 복구");
        put("st.recovering", "Recovering interrupted transaction...", "中断された処理を復旧中...", "중단된 트랜잭션 복구 중...");
        put("st.recovered", "Recovery complete", "復旧が完了しました", "복구 완료");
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
        put("chk.debug", "Debug log", "デバッグログ", "디버그 로그");
        put("tip.debug", "Write diagnostic events to %s (excludes private keys and tokens).",
                "診断ログを %s に記録します(秘密鍵・トークンは除外)。",
                "진단 로그를 %s에 기록합니다(개인 키·토큰 제외).");
        put("st.debugOn", "Debug log enabled: %s", "デバッグログを有効化: %s", "디버그 로그 켜짐: %s");
        put("st.debugOff", "Debug log disabled", "デバッグログを無効化しました", "디버그 로그 꺼짐");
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
        put("lbl.publisherKey", "Publisher key (local signing)", "発行者キー (ローカル署名)", "발행자 키 (로컬 서명)");
        put("lbl.packIpnsKey", "Pack IPNS key (online pointer)", "パックIPNSキー (オンライン)", "팩 IPNS 키 (온라인 포인터)");
        put("hint.keyBackup", "Keys are stored in %s; back them up before deleting tools/chick-pkg/.",
                "鍵は %s に保存されます。tools/chick-pkg/ 削除前にバックアップしてください。",
                "키는 %s에 저장됩니다. tools/chick-pkg/ 삭제 전에 백업하세요.");
        put("hint.publisherKey", "Local-only signing key — never uploaded to Kubo.",
                "ローカル専用の署名キー — Kuboサーバーへは送信されません。",
                "로컬 전용 서명 키 — Kubo 서버로 전송되지 않습니다.");
        put("hint.packIpnsKey", "The publisher key signs a delegation to this pack IPNS key. Only this key is imported to Kubo.",
                "発行者キーがこのパックのIPNSキーに署名委任します。リモートKuboにはこのキーのみ登録されます。",
                "발행자 키가 이 팩의 IPNS 키를 서명 위임합니다. 원격 Kubo에는 이 키만 등록됩니다.");
        put("btn.newKey", "New key...", "新しい鍵...", "새 키...");
        put("btn.newPublisherKey", "+ New publisher key", "+ 新規発行者キー", "+ 새 발행자 키");
        put("btn.newPackIpnsKey", "+ New pack IPNS key", "+ 新規パックIPNSキー", "+ 새 팩 IPNS 키");
        put("btn.manageKeys", "Manage keys...", "キー管理...", "키 관리...");
        put("btn.importKey", "Import to Kubo", "Kubo に取り込む", "Kubo로 가져오기");
        put("chk.keep", "Keep seeding / Expose in MFS", "シード継続 / MFS に公開", "시딩 유지 / MFS에 노출");
        put("chk.ipns", "Also publish to IPNS", "IPNS にも公開", "IPNS에도 게시");
        put("btn.publish", "Publish", "公開", "게시");
        put("lbl.cid", "CID", "CID", "CID");
        put("btn.copy", "Copy", "コピー", "복사");
        put("btn.addSub", "Add to subscriptions", "購読に追加", "구독에 추가");
        put("dlg.newKey", "Key name", "鍵の名前", "키 이름");
        put("dlg.newPublisherKey", "Display name", "表示名", "표시 이름");
        put("dlg.newPackIpnsKey", "Display name", "表示名", "표시 이름");
        put("prompt.publisherKeyName", "e.g. My Event Team", "例: My Event Team", "예: My Event Team");
        put("prompt.packIpnsKeyName", "e.g. my-pack-ipns", "例: my-pack-ipns", "예: my-pack-ipns");
        put("dlg.keyManager", "Key Management", "キー管理", "키 관리");
        put("col.keyName", "Display name", "表示名", "표시 이름");
        put("col.keyRole", "Role", "役割", "역할");
        put("col.keySync", "Kubo sync", "Kubo 同期", "Kubo 동기화");
        put("col.keyCreated", "Created", "作成日", "생성일");
        put("col.keyLastUsed", "Last used", "最終使用", "최근 사용");
        put("role.publisher", "Publisher signing", "制作者署名", "제작자 서명");
        put("role.package", "IPNS pointer", "IPNS ポインター", "IPNS 포인터");
        put("sync.localOnly", "Local only", "ローカル専用", "로컬 전용");
        put("sync.syncedKubo", "Synced to Kubo", "Kubo 同期済み", "Kubo 동기화됨");
        put("sync.pendingSync", "Not synced", "未同期", "미동기화");
        put("sync.drift", "Drift", "ドリフト", "드리프트");
        put("btn.keyRename", "Rename...", "名前変更...", "이름 변경...");
        put("btn.keyDelete", "Delete...", "削除...", "삭제...");
        put("btn.keyExportRecovery", "Export recovery code...", "リカバリーコード出力...", "복구 코드 내보내기...");
        put("btn.keyImportRecovery", "Import recovery code...", "リカバリーコード取込...", "복구 코드 가져오기...");
        put("dlg.keyRename", "New display name", "新しい表示名", "새 표시 이름");
        put("dlg.keyDelete", "Delete key '%s' (%s)?\n\nThis cannot be undone unless you backed up a recovery code. You will no longer be able to sign or update packages using this key.",
                "キー '%s' (%s) を削除しますか?\n\nリカバリーコードをバックアップしていない場合、元に戻せません。このキーによる署名・パッケージ更新ができなくなります。",
                "키 '%s' (%s)을(를) 삭제할까요?\n\n복구 코드를 백업하지 않았다면 되돌릴 수 없습니다. 이 키로 서명하거나 패키지를 업데이트할 수 없게 됩니다.");
        put("dlg.keyExportTitle", "Export Recovery Code", "リカバリーコード出力", "복구 코드 내보내기");
        put("dlg.keyExportPrompt", "Enter a passphrase (at least 8 characters) to encrypt '%s' into a single-line recovery code.",
                "'%s' を1行リカバリーコードに暗号化するためのパスフレーズ(8文字以上)を入力してください。",
                "'%s' 키를 한 줄 복구 코드로 암호화할 암호(최소 8자)를 입력하세요.");
        put("dlg.keyExportResult", "Store this encrypted recovery code and passphrase in a safe place. Never share them publicly.",
                "この暗号化リカバリーコードとパスフレーズは安全に保管し、公開しないでください。",
                "이 암호화된 복구 코드와 암호를 안전한 곳에 보관하고 공개하지 마세요.");
        put("dlg.keyImportTitle", "Import Recovery Code", "リカバリーコード取込", "복구 코드 가져오기");
        put("lbl.passphrase", "Passphrase", "パスフレーズ", "암호");
        put("lbl.passphraseConfirm", "Confirm passphrase", "パスフレーズ確認", "암호 확인");
        put("lbl.recoveryCode", "Recovery code", "リカバリーコード", "복구 코드");
        put("err.passphraseShort", "Passphrase must be at least 8 characters.",
                "パスフレーズは8文字以上で入力してください。",
                "암호는 최소 8자 이상이어야 합니다.");
        put("err.passphraseMismatch", "Passphrases do not match.",
                "パスフレーズが一致しません。",
                "암호가 일치하지 않습니다.");
        put("err.selectPublisherKey", "Select or create a publisher key before publishing.",
                "公開する前に発行者キーを選択または作成してください。",
                "게시하기 전에 발행자 키를 선택하거나 생성하세요.");
        put("err.selectPackIpnsKey", "Select or create a pack IPNS key when publishing to IPNS.",
                "IPNS に公開する場合はパック IPNS キーを選択または作成してください。",
                "IPNS에 게시하려면 팩 IPNS 키를 선택하거나 생성하세요.");
        put("hint.keyManagerEmpty", "No keys yet. Create a publisher key or import a recovery code.",
                "キーがまだありません。発行者キーを作成するか、リカバリーコードを取り込んでください。",
                "등록된 키가 없습니다. 발행자 키를 생성하거나 복구 코드를 가져오세요.");
        put("st.keyCreated", "Key created: %s", "キーを作成しました: %s", "키 생성됨: %s");
        put("st.keyRenamed", "Key renamed: %s", "キー名を変更しました: %s", "키 이름 변경됨: %s");
        put("st.keyDeleted", "Key deleted: %s", "キーを削除しました: %s", "키 삭제됨: %s");
        put("st.keyRecovered", "Key imported from recovery code: %s",
                "リカバリーコードからキーを取り込みました: %s", "복구 코드에서 키를 가져왔습니다: %s");
        put("st.copied", "Copied to clipboard", "クリップボードにコピーしました", "클립보드에 복사됨");
        put("dlg.importKey", "Send the private signing key to the Kubo node at %s?",
                "署名用の秘密鍵を %s の Kubo ノードへ送信しますか?", "서명용 개인 키를 %s의 Kubo 노드로 보낼까요?");
        put("dlg.remote", "This endpoint is not on this computer.", "この接続先はこのコンピューター上にありません。",
                "이 연결 대상은 이 컴퓨터에 있지 않습니다.");
        put("dlg.peer", "The Kubo PeerID differs from the last known node.", "Kubo の PeerID が前回のノードと異なります。",
                "Kubo PeerID가 마지막으로 확인한 노드와 다릅니다.");
        put("dlg.peerUnknown", "The Kubo PeerID could not be verified.", "Kubo の PeerID を確認できませんでした。",
                "Kubo PeerID를 확인할 수 없습니다.");
        put("dlg.replaceSub", "Subscription '%s' already exists. Replace its source with '%s'?\n\nSwitching between subscription addresses keeps the pinned publisher and clears the cached index. Switching to or from a fixed CID snapshot resets stored signer trust. Installed files are kept.",
                "購読 '%s' は既に存在します。ソースを '%s' に置き換えますか?\n\n購読アドレス間の変更では固定済みの発行者(publisher)を維持し、キャッシュ済みインデックスを消去します。固定 CID スナップショットとの切り替えでは保存済みの署名者の信頼もリセットされます。インストール済みファイルは保持されます。",
                "구독 '%s'이(가) 이미 있습니다. 원본을 '%s'(으)로 바꿀까요?\n\n구독 주소 간 전환은 고정된 발행자(publisher) 신뢰를 유지하고 캐시된 인덱스만 비웁니다. 고정 CID 스냅샷으로(또는 스냅샷에서) 전환하면 저장된 서명자 신뢰도 초기화됩니다. 설치된 파일은 유지됩니다.");
        put("err.endpointChanged", "Kubo endpoint or PeerID changed before key export; retry to confirm.",
                "鍵を送信する前に Kubo の接続先または PeerID が変わりました。再度確認してください。",
                "키를 보내기 전에 Kubo 연결 대상 또는 PeerID가 바뀌었습니다. 다시 확인해 주세요.");
        put("dlg.unpinSub", "Stop seeding '%s' on this Kubo node (unpin & remove MFS)?\n\nLocal song files and the subscription will be kept.",
                "この Kubo ノードで '%s' のシード(ピン・MFS)を停止しますか?\n\nローカルの曲ファイルと購読は維持されます。",
                "이 Kubo 노드에서 '%s'의 시딩(핀·MFS)만 중지할까요?\n\n로컬 곡 파일과 구독은 그대로 유지됩니다.");
        put("dlg.unpinPub", "Unpin & remove MFS for published copy '%s' on this Kubo node?\n\nThe source folder and any subscription will be kept.",
                "この Kubo ノードで公開済み '%s' のピン・MFS を解除しますか?\n\n元フォルダーおよび購読は維持されます。",
                "이 Kubo 노드에서 게시본 '%s'의 핀·MFS만 해제할까요?\n\n원본 폴더와 구독은 그대로 유지됩니다.");
        put("dlg.remove", "Remove subscription '%s'?\n\nLocal folder to delete:\n%s\n\nKubo pins cannot tell whether other tools also rely on them. Clear the option below to keep this node's subscription pin/MFS (any published copy is always preserved).",
                "購読 '%s' を削除しますか?\n\n削除されるローカルフォルダー:\n%s\n\nKubo のピンは他のツールでも使われているか判別できません。この Kubo ノードの購読ピン・MFS を残す場合は下のチェックを外してください(公開済みコピーは常に保護されます)。",
                "구독 '%s'을(를) 제거할까요?\n\n삭제될 로컬 폴더:\n%s\n\nKubo 핀은 다른 도구도 사용하는지 판별할 수 없습니다. 이 Kubo 노드의 구독 핀·MFS를 유지하려면 아래 선택을 해제하세요(게시본은 항상 보호됩니다).");
        put("dlg.detachMfs", "Detach the drifted MFS entry for '%s'?\n\nThe MFS entry on the Kubo node is left untouched; chick-pkg only stops tracking it on this node. Pins are not changed.",
                "'%s' のずれた MFS 項目を切り離しますか?\n\nKubo ノード上の MFS 項目はそのまま残り、chick-pkg はこのノードでの追跡のみを解除します。ピンは変更しません。",
                "'%s'의 어긋난 MFS 항목을 분리할까요?\n\nKubo 노드의 MFS 항목은 그대로 두고, chick-pkg는 이 노드에서 추적만 해제합니다. 핀은 변경하지 않습니다.");
        put("st.mfsDetached", "Detached MFS tracking for %s", "%s の MFS 追跡を解除しました", "%s MFS 추적 해제됨");
        put("dlg.removeOffline", "Kubo is unreachable, so pins/MFS on the node could not be released.\n\nDelete local folder (%s) and remove subscription '%s' anyway?",
                "Kubo に接続できないためノード上のピン・MFS を解除できませんでした。\n\nローカルフォルダー(%s)と購読 '%s' のみ削除を続行しますか?",
                "Kubo에 연결할 수 없어 노드의 핀·MFS를 해제하지 못했습니다.\n\n로컬 폴더(%s)와 구독 '%s'만 제거를 계속할까요?");
        put("dlg.busyClose", "An operation (sync/publish) is currently running. Closing will cancel it. Close anyway?",
                "処理(同期・公開)が実行中です。閉じるとキャンセルされます。閉じますか?",
                "작업(동기화·게시)이 진행 중입니다. 닫으면 작업이 취소됩니다. 그대로 닫을까요?");
        put("st.checking", "Checking Kubo...", "Kubo を確認中...", "Kubo 확인 중...");
        put("st.checked", "Kubo check complete", "Kubo の確認が完了しました", "Kubo 확인 완료");
        put("st.connApplied", "Kubo verified & connection saved", "Kubo を確認し接続設定を保存しました", "Kubo 확인 및 연결 설정 저장됨");
        put("st.syncing", "Syncing...", "同期中...", "동기화 중...");
        put("st.syncingFiles", "Syncing... %d/%d files (%s)", "同期中... %d/%d ファイル (%s)", "동기화 중... %d/%d 파일 (%s)");
        put("st.syncingBytes", "Syncing... %s", "同期中... %s", "동기화 중... %s");
        put("st.synced", "Sync complete: %d package(s)", "同期完了: %d 件", "동기화 완료: %d개");
        put("st.unpinned", "Unpinned %s", "%s のピンを解除しました", "%s 핀 해제됨");
        put("st.unpinUnverified", "Unpin of %s not confirmed", "%s のピン解除を確認できませんでした", "%s 핀 해제를 확인하지 못함");
        put("st.removed", "Removed %s", "%s を削除しました", "%s 제거됨");
        put("st.saved", "Saved", "保存しました", "저장됨");
        put("st.seedingSyncHint", "Saved · Click 'Sync now' to apply pin/MFS changes to existing subscriptions",
                "保存しました · 既存の購読にピン・MFS を適用するには「今すぐ同期」を押してください",
                "저장됨 · 기존 구독에 핀·MFS를 적용하려면 '지금 동기화'를 누르세요");
        put("st.scanned", "Scanned %s", "%s をスキャンしました", "%s 스캔 완료");
        put("st.publishing", "Publishing...", "公開中...", "게시 중...");
        put("st.published", "Published %s", "%s を公開しました", "%s 게시됨");
        put("btn.cancel", "Cancel", "キャンセル", "취소");
        put("btn.retry", "Retry", "再試行", "재시도");
        put("btn.retryIpns", "Retry IPNS only", "IPNS のみ再試行", "IPNS만 재시도");
        put("btn.dismiss", "Dismiss", "閉じる", "닫기");
        put("pub.signing", "Publishing %s · Signing...", "%s を公開中 · 署名中...", "%s 게시 중 · 서명 중...");
        put("pub.uploading", "Publishing %s · Uploading %d/%d (%s / %s)", "%s を公開中 · アップロード中 %d/%d (%s / %s)",
                "%s 게시 중 · 업로드 중 %d/%d (%s / %s)");
        put("pub.mfs", "Publishing %s · Linking MFS...", "%s を公開中 · MFS リンク中...", "%s 게시 중 · MFS 연결 중...");
        put("pub.ipns", "Publishing %s · Publishing IPNS...", "%s を公開中 · IPNS 公開中...", "%s 게시 중 · IPNS 발행 중...");
        put("pub.cancelling", "Cancelling publish...", "公開をキャンセル中...", "게시 취소 중...");
        put("pub.ok", "Published %s · CID %s", "%s の公開完了 · CID %s", "%s 게시 완료 · CID %s");
        put("pub.okIpns", "Published %s · CID %s · IPNS active", "%s の公開完了 · CID %s · IPNS 公開済み",
                "%s 게시 완료 · CID %s · IPNS 발행됨");
        put("pub.warnMfs", "Published %s · CID %s (MFS note: %s)", "%s の公開完了 · CID %s (MFS 注意: %s)",
                "%s 게시 완료 · CID %s (MFS 주의: %s)");
        put("pub.partialIpns", "CID uploaded (%s), IPNS failed: %s", "CID アップロード完了 (%s)、IPNS 失敗: %s",
                "CID 업로드 완료 (%s), IPNS 실패: %s");
        put("pub.cancelled", "Publish cancelled", "公開がキャンセルされました", "게시 취소됨");
        put("pub.failed", "Publish failed: %s", "公開失敗: %s", "게시 실패: %s");
        put("pub.ipnsRetried", "IPNS published: %s", "IPNS を公開しました: %s", "IPNS 발행 완료: %s");
        put("pub.stage.waiting", "Waiting", "待機中", "대기 중");
        put("pub.stage.signing", "Signing", "署名中", "서명 중");
        put("pub.stage.uploading", "Uploading", "アップロード中", "업로드 중");
        put("pub.stage.mfs", "MFS", "MFS", "MFS");
        put("pub.stage.ipns", "IPNS", "IPNS", "IPNS");
        put("pub.stage.done", "Done", "完了", "완료");
        put("pub.stage.partial", "Partial", "一部完了", "부분 완료");
        put("pub.stage.failed", "Failed", "失敗", "실패");
        put("pub.stage.cancelled", "Cancelled", "キャンセル", "취소됨");
        put("pub.d.uploading", "%d/%d · %s / %s", "%d/%d · %s / %s", "%d/%d · %s / %s");
        put("pub.d.ok", "CID %s", "CID %s", "CID %s");
        put("pub.d.okIpns", "CID %s · IPNS active", "CID %s · IPNS 公開済み", "CID %s · IPNS 발행됨");
        put("pub.d.warnMfs", "CID %s (MFS note: %s)", "CID %s (MFS 注意: %s)", "CID %s (MFS 주의: %s)");
        put("pub.ipnsStale", "CID uploaded (%s), IPNS not updated: the publication changed while publishing (retry IPNS to update the pointer)",
                "CID アップロード完了 (%s)、IPNS は未更新: 公開中に公開内容が変わりました (IPNS を再試行してポインターを更新してください)",
                "CID 업로드 완료 (%s), IPNS 미갱신: 게시 중 게시 내용이 바뀌었습니다 (IPNS를 재시도해 포인터를 갱신하세요)");
        put("pub.partialCancelled", "CID uploaded (%s), IPNS publish cancelled",
                "CID アップロード完了 (%s)、IPNS 公開はキャンセルされました",
                "CID 업로드 완료 (%s), IPNS 발행이 취소되었습니다");
        put("pub.partialUnknown", "CID uploaded (%s), IPNS outcome unknown: %s (retry to verify)",
                "CID アップロード完了 (%s)、IPNS の結果が不明です: %s (再試行して確認してください)",
                "CID 업로드 완료 (%s), IPNS 결과를 알 수 없습니다: %s (재시도하여 확인하세요)");
        put("btn.copyCid", "Copy CID", "CID をコピー", "CID 복사");
        put("btn.dismissRow", "×", "×", "×");
        put("chk.absorb", "Absorb nested roots", "ネストされたルートを吸収", "중첩 루트 흡수");
        put("tip.absorb", "Treat undeclared sub-folders that contain their own chick-pkg.toml as part of this package instead of separate roots.",
                "宣言されていないサブフォルダーが独自の chick-pkg.toml を持つ場合、別ルートではなくこのパッケージの一部として扱います。",
                "선언되지 않은 하위 폴더에 자체 chick-pkg.toml이 있어도 별도 루트가 아니라 이 패키지의 일부로 취급합니다.");
        put("prompt.authors", "One author per line", "1行に1人ずつ入力", "한 줄에 한 명씩 입력");
        put("st.saveTomlFirst", "chick-pkg.toml has unsaved or unscanned changes. Scan the folder and click 'Save chick-pkg.toml' before publishing.",
                "chick-pkg.toml に未保存または未スキャンの変更があります。公開前にフォルダーをスキャンし「chick-pkg.toml を保存」を押してください。",
                "chick-pkg.toml에 저장되지 않았거나 스캔하지 않은 변경 사항이 있습니다. 게시하기 전에 폴더를 스캔하고 'chick-pkg.toml 저장'을 누르세요.");
        put("st.scanFirst", "Scan this folder first so chick-pkg.toml can be saved safely.",
                "chick-pkg.toml を安全に保存するため、先にこのフォルダーをスキャンしてください。",
                "chick-pkg.toml을 안전하게 저장하려면 먼저 이 폴더를 스캔하세요.");
        put("lbl.keyScope", "Key scope", "鍵の用途", "키 범위");
        put("scope.publisher", "publisher · multi-package signing", "publisher · 複数パッケージの署名",
                "publisher · 여러 패키지 서명");
        put("scope.package", "package · 1:1 package signing + IPNS", "package · パッケージ 1:1 署名 + IPNS",
                "package · 패키지 1:1 서명 + IPNS");
        put("lbl.peerId", "PeerID: %s", "PeerID: %s", "PeerID: %s");
        put("peer.unknown", "(unknown)", "(不明)", "(알 수 없음)");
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

        // Node states & badges
        put("badge.checking", "CHECKING", "確認中", "확인 중");
        put("badge.online", "ONLINE", "オンライン", "온라인");
        put("badge.degraded", "DEGRADED", "機能低下", "성능 저하");
        put("badge.offline", "KUBO_OFFLINE", "Kubo オフライン", "Kubo 오프라인");
        put("badge.peerChanged", "PEER_CHANGED", "ピア変更", "피어 변경");
        put("badge.peer", "Kubo v%s · Peer %s", "Kubo v%s · ピア %s", "Kubo v%s · 피어 %s");

        // Status & lifecycle states
        put("status.synced", "SYNCED", "同期済み", "동기화됨");
        put("lifecycle.UNINSTALLED", "UNINSTALLED", "未インストール", "미설치");
        put("lifecycle.SYNCING", "SYNCING", "同期中", "동기화 중");
        put("lifecycle.APPLYING", "APPLYING", "適用中", "적용 중");
        put("lifecycle.INSTALLED", "INSTALLED", "インストール済み", "설치됨");
        put("lifecycle.UPDATE_AVAILABLE", "UPDATE_AVAILABLE", "更新あり", "업데이트 있음");
        put("lifecycle.CLEANUP_PENDING", "CLEANUP_PENDING", "クリーンアップ待ち", "정리 대기");
        put("lifecycle.RECOVERY_PENDING", "RECOVERY_PENDING", "復旧待ち", "복구 대기");
        put("lifecycle.DISABLED", "DISABLED", "無効", "비활성");
        put("lifecycle.PUBLISHED", "PUBLISHED", "公開済み", "게시됨");

        // Local states
        put("local.unsynced", "unsynced", "未同期", "미동기화");
        put("local.local_missing", "local_missing", "ローカル欠損", "로컬 누락");
        put("local.installed", "installed", "インストール済み", "설치됨");
        put("local.OK", "OK", "正常", "정상");
        put("local.DRIFT", "DRIFT", "ドリフト", "드리프트");
        put("local.MISSING", "MISSING", "欠損", "누락");

        // Seeding states
        put("seedState.UNPINNED", "UNPINNED", "ピンなし", "핀 없음");
        put("seedState.PINNED_INSTALLED", "PINNED_INSTALLED", "インストール済みピン", "설치 파일 핀");
        put("seedState.PINNED_FULL", "PINNED_FULL", "全体ピン", "전체 핀");
        put("seedState.SHARED", "SHARED", "共有ピン", "공유 핀");
        put("seedState.UNKNOWN", "UNKNOWN", "不明", "알 수 없음");
        put("seedState.DRIFT_MFS", "DRIFT_MFS", "MFS ずれ", "MFS 어긋남");

        // Drift kinds (all 7 values, never masked)
        put("drift.DRIFT_PIN", "DRIFT_PIN", "ピンずれ", "핀 어긋남");
        put("drift.DRIFT_MFS", "DRIFT_MFS", "MFS ずれ", "MFS 어긋남");
        put("drift.DRIFT_KEY", "DRIFT_KEY", "鍵なし", "키 누락");
        put("drift.KEY_MISMATCH", "KEY_MISMATCH", "鍵不一致", "키 불일치");
        put("drift.PEER_CHANGED", "PEER_CHANGED", "ピア変更", "피어 변경");
        put("drift.RECHECK", "RECHECK", "再確認", "재확인");
        put("drift.IPNS_PENDING", "IPNS_PENDING", "IPNS 未公開", "IPNS 미발행");

        // Scan file counts & warnings
        put("st.scanFiles", "%d files", "%d ファイル", "%d개 파일");
        put("warn.cp932", "CP932: %s", "CP932 警告: %s", "CP932 경고: %s");

        // Structured backend messages (all placeholders use %s)
        put("msg.sync.nonCp932", "Non-CP932 path (LR2 compatibility warning): %s",
                "非 CP932 パス (LR2 互換性警告): %s", "비-CP932 경로 (LR2 호환성 경고): %s");
        put("msg.sync.indexOnlySkippedFullPack", "Index-only sync skipped full_pack seeding and MFS",
                "インデックスのみ同期のため、パッケージ全体のシードと MFS をスキップしました",
                "인덱스 전용 동기화이므로 전체 패키지 시딩과 MFS를 건너뛰었습니다");
        put("msg.sync.offlineFallback", "Resolution failed; keeping cached CID %s: %s",
                "名前解決に失敗したため、キャッシュ済み CID %s を維持します: %s",
                "이름 확인에 실패하여 캐시된 CID %s을(를) 유지합니다: %s");
        put("msg.sync.mfsSkipped", "MFS skipped: %s", "MFS をスキップしました: %s", "MFS 건너뜀: %s");
        put("msg.sync.fullPackIncludesBga", "full_pack pins all content including excluded BGA.",
                "パッケージ全体シードでは除外された BGA を含む全コンテンツがピン留めされます。",
                "전체 패키지 시딩은 제외된 BGA를 포함한 모든 콘텐츠를 핀 고정합니다.");

        put("msg.unpin.unknownTarget", "Unknown target", "対象が見つかりません", "대상을 찾을 수 없습니다");
        put("msg.unpin.peerUnavailableDetail", "Peer unavailable: %s", "ピアに接続できません: %s", "피어를 사용할 수 없습니다: %s");
        put("msg.unpin.peerUnavailableRetained", "Peer unavailable, scoped records retained",
                "ピアに接続できないため、対象レコードを保持しました", "피어를 사용할 수 없어 대상 기록을 유지했습니다");
        put("msg.unpin.peerUnavailable", "Peer unavailable.", "ピアに接続できません。", "피어를 사용할 수 없습니다.");
        put("msg.unpin.mfsRemoveFailed", "MFS removal failed: %s", "MFS の削除に失敗しました: %s", "MFS 제거 실패: %s");
        put("msg.unpin.mfsDriftRetained", "DRIFT_MFS: foreign entry retained.",
                "MFS ずれ: 外部の MFS 項目を保持しました。", "MFS 어긋남: 외부 MFS 항목을 유지했습니다.");
        put("msg.unpin.unsafeLegacyId", "Unsafe legacy ID; ownership retained",
                "安全でない旧形式の ID のため、所有権を保持しました",
                "안전하지 않은 레거시 ID이므로 소유권을 유지했습니다");

        put("msg.remove.unknownSubscription", "Unknown subscription", "不明な購読です", "알 수 없는 구독입니다");
        put("msg.remove.skippedDifferentRoot", "Skipped deleting folder: installed under different root (%s)",
                "フォルダー削除をスキップしました: 別のルートにインストールされています (%s)",
                "폴더 삭제를 건너뛰었습니다: 다른 루트에 설치되어 있습니다 (%s)");
        put("msg.remove.skippedSaveFolderChanged", "Skipped deleting folder: save folder changed before removal",
                "フォルダー削除をスキップしました: 削除前に保存フォルダーが変更されました",
                "폴더 삭제를 건너뛰었습니다: 제거 전에 저장 폴더가 변경되었습니다");
        put("msg.remove.mfsDriftRetained", "DRIFT_MFS: foreign entry retained",
                "MFS ずれ: 外部の MFS 項目を保持しました", "MFS 어긋남: 외부 MFS 항목을 유지했습니다");
        put("msg.remove.kuboOfflineSkipped", "Kubo offline: pins/MFS on node were not released",
                "Kubo がオフラインのため、ノード上のピン・MFS は解除されませんでした",
                "Kubo 오프라인: 노드의 핀·MFS가 해제되지 않았습니다");
        put("msg.remove.skippedPublishedOverlap", "Skipped deleting folder overlapping published source directory",
                "公開元のフォルダーと重複するため、フォルダー削除をスキップしました",
                "게시 원본 폴더와 겹쳐 폴더 삭제를 건너뛰었습니다");
        put("msg.remove.unsafeLegacyId", "Unsafe legacy ID: skipped artifact paths and remote changes",
                "安全でない旧形式の ID: ファイル削除とリモート変更をスキップしました",
                "안전하지 않은 레거시 ID: 아티팩트 경로 및 원격 변경을 건너뛰었습니다");

        put("msg.reconcile.missingKuboKey", "Missing Kubo key: %s", "Kubo 鍵が見つかりません: %s", "Kubo 키가 없습니다: %s");
        put("msg.reconcile.differentKuboKeyId", "Different Kubo key ID: %s",
                "Kubo 鍵の ID が異なります: %s", "Kubo 키 ID가 다릅니다: %s");
        put("msg.reconcile.missingPin", "Missing pin: %s", "ピンが見つかりません: %s", "핀이 없습니다: %s");
        put("msg.reconcile.expectedDirectOrRecursivePin", "Expected direct or recursive pin: %s (%s)",
                "直接または再帰ピンが必要です: %s (%s)", "직접 또는 재귀 핀이 필요합니다: %s (%s)");
        put("msg.reconcile.pinCheckFailed", "Pin check failed: %s", "ピン確認に失敗しました: %s", "핀 확인 실패: %s");
        put("msg.reconcile.missingOrDifferentMfs", "Missing or different MFS entry: %s",
                "MFS 項目がないか内容が異なります: %s", "MFS 항목이 없거나 내용이 다릅니다: %s");
        put("msg.reconcile.mfsCheckFailed", "MFS check failed: %s", "MFS 確認に失敗しました: %s", "MFS 확인 실패: %s");
        put("msg.reconcile.missingOrChangedFile", "Missing or changed file: %s",
                "ファイルが欠損または変更されています: %s", "파일이 누락되었거나 변경되었습니다: %s");
        put("msg.reconcile.cannotInspectFile", "Cannot inspect %s: %s", "%s を確認できません: %s", "%s을(를) 검사할 수 없습니다: %s");
        put("msg.reconcile.peerCheckFailed", "Peer check failed: %s", "ピア確認に失敗しました: %s", "피어 확인 실패: %s");
        put("msg.reconcile.keyCheckFailed", "Key check failed: %s", "鍵確認に失敗しました: %s", "키 확인 실패: %s");
        put("msg.reconcile.missingPubDir", "Missing publication directory",
                "公開元フォルダーが見つかりません", "게시 원본 폴더가 없습니다");
        put("msg.reconcile.ipnsPending", "IPNS_PENDING: current CID has not been published to IPNS",
                "IPNS 未公開: 現在の CID はまだ IPNS に公開されていません",
                "IPNS 미발행: 현재 CID가 아직 IPNS에 발행되지 않았습니다");
        put("msg.reconcile.recheckPackage", "RECHECK: package or transaction changed during audit",
                "再確認: 検査中にパッケージまたは処理が変更されました",
                "재확인: 검사 중 패키지 또는 트랜잭션이 변경되었습니다");
        put("msg.reconcile.recheckPublication", "RECHECK: publication changed during audit",
                "再確認: 検査中に公開内容が変更されました", "재확인: 검사 중 게시 내용이 변경되었습니다");

        put("msg.publish.signing", "Signing %s", "%s に署名中", "%s 서명 중");
        put("msg.publish.uploading", "Uploading %s files (%s bytes)",
                "%s ファイルをアップロード中 (%s バイト)", "%s개 파일 업로드 중 (%s바이트)");
        put("msg.publish.cid", "CID %s", "CID %s", "CID %s");
        put("msg.publish.mfs", "MFS %s", "MFS %s", "MFS %s");
        put("msg.publish.cidCommitted", "CID_COMMITTED %s", "CID 確定 %s", "CID 확정 %s");
        put("msg.publish.ipns", "IPNS %s", "IPNS %s", "IPNS %s");
        put("msg.publish.ipnsStale", "IPNS_STALE: publication changed during name/publish for %s",
                "IPNS 未更新: %s の公開中に内容が変更されました", "IPNS 미갱신: %s 발행 중 게시 내용이 변경되었습니다");
        put("msg.publish.mfsRefusedReplace", "DRIFT_MFS: refused to replace %s",
                "MFS ずれ: %s の上書きを拒否しました", "MFS 어긋남: %s 덮어쓰기를 거부했습니다");
        put("msg.publish.mfsRefusedRemove", "DRIFT_MFS: refused to remove %s",
                "MFS ずれ: %s の削除を拒否しました", "MFS 어긋남: %s 제거를 거부했습니다");
        put("msg.publish.mfsPreservedRollback", "DRIFT_MFS: preserved foreign entry during rollback at %s",
                "MFS ずれ: ロールバック中に %s の外部項目を保持しました",
                "MFS 어긋남: 롤백 중 %s의 외부 항목을 유지했습니다");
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
        if (drifts != null && !drifts.isEmpty()) {
            List<String> translated = new ArrayList<>(drifts.size());
            for (String d : drifts) translated.add(driftLabel(locale, d));
            status = String.join(", ", translated);
        } else if (!checked) {
            status = t(locale, "badge.unchecked");
        } else {
            status = "INSTALLED".equals(lifecycle) ? t(locale, "status.synced") : lifecycleLabel(locale, lifecycle);
        }
        return name + " [" + status + " · " + seeding + "]";
    }

    public static String summaryLine(Locale locale, int subscriptions, int seeding, int published) {
        String text = t(locale, "summary", subscriptions, seeding);
        return published > 0 ? text + t(locale, "summary.pub", published) : text;
    }

    public static String badge(Locale locale, String nodeState, String version, String peerId, boolean peerChanged) {
        if (nodeState == null || "UNCHECKED".equals(nodeState)) return t(locale, "badge.unchecked");
        if ("KUBO_OFFLINE".equals(nodeState)) return t(locale, "badge.offline");
        if ("CHECKING".equals(nodeState)) return t(locale, "badge.checking");
        if (peerChanged) return t(locale, "badge.peerChanged");
        String text = t(locale, "badge.peer", Objects.toString(version, ""), shortPeer(peerId));
        return "DEGRADED".equals(nodeState) ? text + " · " + t(locale, "badge.degraded") : text;
    }

    public static String nodeStateLabel(Locale locale, PackageService.NodeReconcileState state) {
        return state == null ? t(locale, "badge.unchecked") : nodeStateLabel(locale, state.name());
    }

    public static String nodeStateLabel(Locale locale, String nodeState) {
        if (nodeState == null || nodeState.isBlank()) return t(locale, "badge.unchecked");
        return switch (nodeState) {
            case "UNCHECKED" -> t(locale, "badge.unchecked");
            case "CHECKING" -> t(locale, "badge.checking");
            case "ONLINE" -> t(locale, "badge.online");
            case "DEGRADED" -> t(locale, "badge.degraded");
            case "KUBO_OFFLINE" -> t(locale, "badge.offline");
            case "PEER_CHANGED" -> t(locale, "badge.peerChanged");
            default -> nodeState;
        };
    }

    public static String lifecycleLabel(Locale locale, ChickPkgConfig.PackageLifecycle lifecycle) {
        return lifecycle == null ? "" : lifecycleLabel(locale, lifecycle.name());
    }

    public static String lifecycleLabel(Locale locale, String lifecycle) {
        if (lifecycle == null || lifecycle.isBlank()) return "";
        String key = "lifecycle." + lifecycle;
        return TEXT.containsKey(key) ? t(locale, key) : lifecycle;
    }

    public static String localStatusLabel(Locale locale, String localStatus) {
        if (localStatus == null || localStatus.isBlank()) return "";
        String key = "local." + localStatus;
        if (TEXT.containsKey(key)) return t(locale, key);
        String lcKey = "lifecycle." + localStatus;
        return TEXT.containsKey(lcKey) ? t(locale, lcKey) : localStatus;
    }

    public static String seedingStateLabel(Locale locale, ChickPkgConfig.SeedingState state) {
        return state == null ? t(locale, "seedState.UNKNOWN") : seedingStateLabel(locale, state.name());
    }

    public static String seedingStateLabel(Locale locale, String seedingState) {
        if (seedingState == null || seedingState.isBlank()) return t(locale, "seedState.UNKNOWN");
        String key = "seedState." + seedingState;
        return TEXT.containsKey(key) ? t(locale, key) : seedingState;
    }

    public static String driftLabel(Locale locale, PackageService.DriftKind drift) {
        return drift == null ? "" : driftLabel(locale, drift.name());
    }

    public static String driftLabel(Locale locale, String drift) {
        if (drift == null || drift.isBlank()) return "";
        String key = "drift." + drift;
        return TEXT.containsKey(key) ? t(locale, key) : drift;
    }

    public static String driftLabels(Locale locale, Collection<PackageService.DriftKind> drifts) {
        if (drifts == null || drifts.isEmpty()) return t(locale, "none");
        List<String> parts = new ArrayList<>(drifts.size());
        for (var d : drifts) parts.add(driftLabel(locale, d));
        return String.join(", ", parts);
    }

    public static String formatMessage(Locale locale, LocalizedMessage msg) {
        if (msg == null) return "";
        String[] values = TEXT.get(msg.key());
        if (values == null) return msg.fallback().isEmpty() ? msg.key() : msg.fallback();
        String template = values[lang(locale)];
        if (msg.args().isEmpty()) return template;
        try {
            return String.format(locale == null ? Locale.ROOT : locale, template, msg.args().toArray());
        } catch (IllegalFormatException e) {
            return msg.fallback().isEmpty() ? template : msg.fallback();
        }
    }

    public static String formatMessages(Locale locale, List<LocalizedMessage> messages, String fallbackText, String delimiter) {
        if (messages != null && !messages.isEmpty()) {
            List<String> formatted = new ArrayList<>(messages.size());
            for (LocalizedMessage m : messages) {
                String text = formatMessage(locale, m);
                if (!text.isBlank()) formatted.add(text);
            }
            if (!formatted.isEmpty()) return String.join(delimiter, formatted);
        }
        return Objects.toString(fallbackText, "");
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

    public static String compactDate(long epochMs) {
        if (epochMs <= 0) return "-";
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(epochMs));
    }

    public static String keyRoleLabel(Locale locale, PublisherProfileMeta meta) {
        if (meta == null) return "";
        if (meta.isPublisher()) return t(locale, "role.publisher");
        String base = t(locale, "role.package");
        return meta.boundPackageId().isBlank() ? base : base + " (" + meta.boundPackageId() + ")";
    }

    public static String syncStateLabel(Locale locale, PublisherProfileMeta.SyncState state) {
        if (state == null) return t(locale, "sync.pendingSync");
        return switch (state) {
            case LOCAL_ONLY -> t(locale, "sync.localOnly");
            case SYNCED_KUBO -> t(locale, "sync.syncedKubo");
            case PENDING_SYNC -> t(locale, "sync.pendingSync");
            case DRIFT -> t(locale, "sync.drift");
        };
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
