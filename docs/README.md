# chick-pkg

## English

`chick-pkg` is a standalone external song-downloader and publisher plugin (`tools/chick-pkg/`) for beatoraja 0.9.0+. It follows beatoraja's process-isolated external tool model (zero host Java class contracts, zero host modifications): `--stdio` handles JSON-RPC downloads and `"gui"` launches the standalone JavaFX 17 settings and publishing window.

### Installation & Setup

1. Extract `chick-pkg-0.1.0.zip` into your beatoraja root directory so `tools/chick-pkg/tool.json` and `tools/chick-pkg/lib/chick-pkg.jar` exist.
2. Start an IPFS Kubo node (IPFS Desktop or Kubo v0.42+ / v0.43+).
3. Open the beatoraja launcher → **External Tools** → select `chick-pkg` as the **Song Downloader**, and ensure `ipfs/` is included in your BMS roots.
4. Click **Open settings** to launch the `chick-pkg` settings and publishing window (`chickpkg.Main --gui`), or run `--cli` commands from a terminal.

### Standalone Settings & Publishing Window (`--gui`)

`tool.json` declares `"gui"` (`${java} -cp lib/* chickpkg.Main --gui`) for Windows, macOS, and Linux, running in its own process with zero Java class coupling to beatoraja:

1. **Connection & Storage:** Kubo RPC URL (blank = auto-detect local loopback via `$IPFS_PATH/api` → `~/.ipfs/api` → `http://127.0.0.1:5001`), bearer token **environment variable name** (never the raw secret), save folder, **Check Kubo**, and status badge. Opening the window reads only local files (`UNCHECKED`, zero Kubo RPC).
2. **Subscriptions / CIDs:** `TreeView` showing each package's lifecycle, localized seeding state, Root/Pinned/MFS/Subpackage CIDs, local file status, PeerID, and all concurrent drift flags (`DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`), paired with `Sync now` (with live file/byte progress), `Unpin`, `Remove`, a collapsible publish progress/recovery banner (live stage/file/byte bar, `Cancel`, and outcome actions such as `Retry IPNS only`, `Copy CID`, `Add to subscriptions`, `Retry`), and a docked `Name` / `Address` / `+ Add` bar.
3. **Policy:** Seeding selector with a live 1-line MFS/disk impact hint, plus toggles for **Include BGA** and **Preserve user edits (`.orig`)**.
4. **Publish package (collapsed by default):** 3-step authoring flow — metadata (`chick-pkg.toml`, default `<year>-<month>-<day>-<tag>` version), signing key + **Keep seeding / Expose in MFS** + optional IPNS publish, and CID/IPNS output with one-click subscription add. CID, pins, and MFS are persisted before IPNS publishing so an IPNS failure never loses the uploaded CID and can be retried without re-uploading. Sending a private signing key to a non-loopback node, unverified node, or changed PeerID requires explicit confirmation and pre-send re-verification.
5. **Footer bar:** Opt-in **Debug log** toggle (`[policy] debug_log = false` by default; zero I/O when off, 2 MiB single-file rotation `debug.log.1`, symlink refusal, and automatic PEM/Bearer/Authorization redaction), live status line, and **Close**. Policy (`Seeding`, `Include BGA`, `Preserve user edits`) and **Save folder** auto-save immediately to `config.toml`; **Kubo RPC** and **Token env** persist when **Check Kubo** succeeds (applying a new reachable node or re-checking acknowledges `PEER_CHANGED` while keeping the key-export security gate armed). **Unpin** stops seeding on this node while keeping local files and the subscription; **Remove** deletes the contained local folder under `ipfs/`, releases subscription pins/MFS (`SUBSCRIPTION_ONLY`), and removes the subscription.

### Data Directory, Seeding & MFS

- Plugin data (`config.toml`, `state.json` v2, `tx.journal` v3, `keys/`) resolves in order: `--data-dir` → `CHICK_PKG_HOME` → `tools/chick-pkg/data/` (when launched inside `tools/chick-pkg/`, keeping plugin installs portable and preserving `data/` across ZIP upgrades) → `~/.chick-pkg/` (standalone CLI fallback). Back up `data/keys/` before deleting `tools/chick-pkg/`.
- Installed song packages live under `<gameRoot>/ipfs/<package-name>/`.

| Seeding policy | Kubo pins | Kubo MFS (`/chick-pkg/...`) | Disk impact |
| --- | --- | --- | --- |
| `none` (default) | None | Not created | Minimal (files stored under `ipfs/` only) |
| `installed_only` | Installed files (`recursive=true`) + dir nodes (`recursive=false`) | Not created (prevents GC-protecting excluded video BGA) | Installed files only |
| `full_pack` | Full package root (`recursive=true`) | `/chick-pkg/sub/<id>` (or `/chick-pkg/ondemand/<id>`) | Entire package including excluded BGA |

Publishing with **Keep seeding / Expose in MFS** enabled pins the uploaded root and links `/chick-pkg/pub/<id>`. Before overwriting or removing any `/chick-pkg/...` MFS entry, `chick-pkg` checks `/api/v0/files/stat` against recorded `mfsCid` and aborts MFS modification with `DRIFT_MFS` on mismatch.

### BGA Toggle & Signatures

- **Video-only BGA:** Only video files (`.mp4`, `.wmv`, `.mpg`, `.webm`, `.avi`, etc.) are classified as BGA by default; static images and `#STAGEFILE` / `#BANNER` / `#BACKBMP` are always kept. Turning **Include BGA** off deletes only unmodified `MANAGED` videos (`EXCLUDED_BY_POLICY`) and preserves `MODIFIED_BY_USER` files; turning it back on restores only `EXCLUDED_BY_POLICY` files (`USER_DELETED` stays deleted).
- **Ed25519 signatures:** Packages are CID-first (`chick-pkg.sig.json` records `key_algo`, `key_format`, `signed_at_epoch_ms`, package `id`, and subpackages). Tampered, mismatched, downgraded, or rolled-back releases are rejected before local files are modified. See [Publishing Guide](publishing.md).

### Known Limitations & Removal

- Protocol v1 has no `library/removed` notification; run **Song DB Update** in the launcher after an update removes charts.
- `[[subpackages]]`: Stage 1 covers local declarations, parent signing, and chain verification (`verifySubpackageChain`). Automatic recursive remote download is planned for Stage 2.
- To uninstall, deselect `chick-pkg` in **External Tools** and remove `tools/chick-pkg/` (and optionally `~/.chick-pkg/`).

### Documentation Index

- [Architecture & UML Reference](architecture-uml.md)
- [Host Protocol v1, Settings, State & CLI](protocol.md)
- [Package Format (`chick-pkg.toml`)](package-format.md)
- [Publishing & Signing Guide](publishing.md)
- [Legacy Difficulty-Table IPFS Rules](legacy-table-ipfs.md)

---

## 日本語

`chick-pkg` は、標準 IPFS Kubo HTTP RPC（`/api/v0/*`）を使って BMS 楽曲パッケージの取得・差分更新・署名検証・公開・ピン管理を行う beatoraja 0.9.0+ 向け独立プラグイン（`tools/chick-pkg/`）です。beatoraja 本体の外部ツール設計（Java クラス非契約・別プロセス分離）に完全準拠しており、本体改造なしで純正 beatoraja 0.9.0 上でそのまま動作します。

### 導入と起動
1. 配布 ZIP（`chick-pkg-0.1.0.zip`）を beatoraja フォルダに展開し、`tools/chick-pkg/tool.json` と `tools/chick-pkg/lib/chick-pkg.jar` を配置します。
2. Kubo ノード（IPFS Desktop または Kubo v0.42+ / v0.43+）を起動します。
3. ランチャーの **External Tools** で Song Downloader に `chick-pkg` を選択し、**Open settings** ボタンから独立設定・公開ウィンドウ（`--gui`）を開きます（スクリプトからは `--cli` も利用可能）。

### 主な仕様
- **起動時無通信と 3 平面 Reconcile:** 設定ウィンドウを開いただけでは Kubo に接続せず `UNCHECKED` で開始します。**Kubo を確認**または `--cli reconcile` で版・PeerID・ピン・MFS・ローカルファイルを照合し、同時発生したすべてのドリフト（`DRIFT_PIN` / `DRIFT_MFS` / `DRIFT_KEY` / `KEY_MISMATCH` / `PEER_CHANGED`）を表示します。
- **シーディングと MFS:** 既定は `none`（ピンなし・MFS なし）。`installed_only` は導入済みファイルのみピンし MFS を作成しません（除外 BGA の誤保持防止）。`full_pack` および公開時の MFS 露出選択時のみ ID 単位の `/chick-pkg/{sub,pub,ondemand}/<id>` を作成し、上書き・削除前に `/api/v0/files/stat` で CID を照合します。
- **署名・公開・診断ログ:** 設定と状態は優先順位（`--data-dir` → `CHICK_PKG_HOME` → `tools/chick-pkg/data/` → `~/.chick-pkg/`）で解決され、`config.toml`、`state.json` v2、`tx.journal` v3、`keys/` を保存します（`tools/chick-pkg/` 削除前に `data/keys/` のバックアップを推奨）。公開時は一覧上部に進捗バー・キャンセル・結果別リカバリ（IPNS 失敗時の **IPNS のみ再試行** 等）を表示し、CID・ピン・MFS を IPNS 前に永続化します。フッター左端のオプトイン **デバッグログ**（既定 OFF・2 MiB ローテーション・秘密情報マスク）で実機トラブルシュートが可能です。Kubo トークンは値ではなく**環境変数名**で指定します。詳細は[アーキテクチャ](architecture-uml.md)・[プロトコル](protocol.md)・[公開ガイド](publishing.md)を参照してください。

---

## 한국어

`chick-pkg`는 표준 IPFS Kubo HTTP RPC(`/api/v0/*`)를 통해 BMS 악보 패키지를 취득·증분 갱신·서명 검증·게시·핀 관리하는 beatoraja 0.9.0+ 독립 플러그인(`tools/chick-pkg/`)입니다. beatoraja의 프로세스 격리 외부 도구 원칙(Java 클래스 비계약 · 별도 프로세스 `"gui"`)을 그대로 따르므로 호스트 본체 수정 없이 순정 beatoraja 0.9.0에서 바로 동작합니다.

### 설치 및 실행
1. 배포 ZIP(`chick-pkg-0.1.0.zip`)을 beatoraja 루트에 풀어 `tools/chick-pkg/tool.json`과 `tools/chick-pkg/lib/chick-pkg.jar`를 배치합니다.
2. Kubo 노드(IPFS Desktop 또는 Kubo v0.42+ / v0.43+)를 실행합니다.
3. 런처 **External Tools**에서 곡 다운로더로 `chick-pkg`를 선택하고 **Open settings** 버튼으로 독립 설정·게시 창(`--gui`)을 엽니다(터미널/스크립트에서는 `--cli`도 지원).

### 핵심 동작
- **초기 로드 무통신 & 3평면 Reconcile:** 설정 창을 열 때는 로컬 파일만 읽고 Kubo RPC를 호출하지 않습니다(`UNCHECKED` 배지). **Kubo 확인** 또는 `--cli reconcile`로 버전·PeerID·핀·MFS·로컬 파일을 대조하며 동시 발생한 모든 드리프트(`DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`)를 병기합니다.
- **시딩 및 MFS 정책:** 기본값은 `none`(핀·MFS 없음). `installed_only`는 설치된 파일만 핀하고 MFS를 만들지 않아 제외된 영상 BGA가 GC 보호되는 문제를 막습니다. `full_pack` 및 게시 시 MFS 노출 체크 시에만 ID 스코프 `/chick-pkg/{sub,pub,ondemand}/<id>`를 사용하며, 덮어쓰기·삭제 전 `/api/v0/files/stat` CID 대조로 불일치 시 차단(`DRIFT_MFS`)합니다.
- **서명·게시·진단 로그:** 설정과 상태는 우선순위(`--data-dir` → `CHICK_PKG_HOME` → `tools/chick-pkg/data/` → `~/.chick-pkg/`)로 결정되며 `config.toml`, PeerID 분리 `state.json` v2, `tx.journal` v3, `keys/`를 보관합니다(`tools/chick-pkg/` 삭제 전 `data/keys/` 백업 권장). 게시 중 목록 상단에 실시간 진행바·취소·결과별 대처(IPNS 실패 시 재업로드 없는 **IPNS만 재시도** 등)가 표시되며, CID·핀·MFS는 IPNS 발행 전 선저장됩니다. 하단 좌측 옵트인 **디버그 로그**(기본 OFF · 2 MiB 로테이션 · 비밀정보 자동 마스킹)로 실기 진단을 지원합니다. Kubo 토큰은 값이 아니라 **환경 변수 이름**으로 지정하며, 원격·PeerID 변경 노드로 개인 키를 보낼 때 명시적 확인과 재검증을 거칩니다. 자세한 내용은 [아키텍처](architecture-uml.md)·[프로토콜](protocol.md)·[게시 가이드](publishing.md)를 참고하세요.
