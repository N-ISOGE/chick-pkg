# chick-pkg

## English

`chick-pkg` is a standalone external song-downloader and publisher plugin (`tools/chick-pkg/`) for beatoraja 0.9.0+. It follows beatoraja's process-isolated external tool model (zero host Java class contracts, zero host modifications): `--stdio` handles JSON-RPC downloads and `"gui"` launches the standalone JavaFX 17 settings and publishing window.

### Installation & Setup

1. Extract `chick-pkg-0.1.0.zip` directly into your `<beatoraja>/tools/` directory so `tools/chick-pkg/tool.json` and `tools/chick-pkg/lib/chick-pkg.jar` exist. *(Unlike upstream plugin ZIPs with a top-level `tools/` folder, `chick-pkg-0.1.0.zip` has `chick-pkg/` at its root, so extract it directly into `<beatoraja>/tools/`. Do not place a symbolic link at `tools/chick-pkg` — beatoraja forbids symlinks at `tools/<id>`.)*
2. Start an IPFS Kubo node (IPFS Desktop or Kubo v0.42+ / v0.43+).
3. Open the beatoraja launcher → **External Tools** → select `chick-pkg` as the **Song Downloader**, and ensure `ipfs/` is included in your BMS roots.
4. Click **Open settings** to launch the `chick-pkg` settings and publishing window (`chickpkg.Main --gui`), or run `--cli` commands from a terminal.

### Standalone Settings & Publishing Window (`--gui`)

`tool.json` declares `"gui"` (`${java} -cp lib/* chickpkg.Main --gui`) for Windows, macOS, and Linux, running in its own process with zero Java class coupling to beatoraja:

1. **Connection & Storage:** Kubo RPC URL (blank = auto-detect local loopback via `$IPFS_PATH/api` → `~/.ipfs/api` → `http://127.0.0.1:5001`), bearer token **environment variable name** (never the raw secret), save folder, **Check Kubo**, and status badge. Opening the window reads only local files (`UNCHECKED`, zero Kubo RPC).
2. **Subscriptions / CIDs:** `TreeView` showing each subscribed/published package's lifecycle, localized seeding state, Root/Pinned/MFS CIDs, local file status, PeerID, and concurrent package/publication drift flags (`DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`), paired with `Sync now` (with live file/byte progress), `Unpin`, `Remove`, a collapsible `PublishBanner` (live stage/file/byte bar, `Cancel`, and outcome actions such as `Retry IPNS only`, `Copy CID`, `Add to subscriptions`, `Retry`), and a docked `Name` / `Address` / mode / `+ Add` bar whose mode selector defaults to **`index_only`**. Each subscription shows its last successful sync time alongside any `stale` marker.
3. **Policy:** Seeding selector with a live 1-line MFS/disk impact hint, plus toggles for **Include BGA** and **Preserve user edits (`.orig`)**.
4. **Publish package (collapsed by default):** 3-step authoring flow — metadata (`chick-pkg.toml`, default `<year>-<month>-<day>-<tag>` version), 2-tier key signing (**Publisher key (local signing)** that stays strictly offline + **Manage keys...** dialog for Rename / Delete / `chickpkg-key-v1:` encrypted recovery export & import, **Keep seeding / Expose in MFS**, and optional **Also publish to IPNS** revealing the Tier 2 **Pack IPNS key (online pointer)** selector), and CID output with one-click copy and subscription add. CID, pins, and MFS are persisted before IPNS publishing so an IPNS failure never loses the uploaded CID and can be retried without re-uploading (`Retry IPNS only` refuses stale CID rollbacks). Sending a Tier 2 package IPNS key to a non-loopback node, unverified node, or changed PeerID requires explicit confirmation and pre-send re-verification; offline publisher keys are never uploaded to Kubo.
5. **Language (EN / JA / KO):** the first source naming a supported language wins — `--gui --locale <tag>`, then `CHICK_PKG_LOCALE` or `-Dchickpkg.locale`, then `config.toml` `[ui] locale` (`"auto"` skips it), then a `locale` / `language` field in the game folder's `config_sys.json` / `config_player.json` (read-only; unreadable files are ignored), then the JVM default locale, else English.
6. **Footer bar:** Opt-in **Debug log** toggle (`[policy] debug_log = false` by default; zero I/O when off, 2 MiB single-file rotation `debug.log.1`, symlink refusal, `[<mode>:<pid>]` prefix, and automatic PEM/Bearer/`private_key_pkcs8`/Authorization redaction), live status line, and **Close** (confirms before closing if a job is running or RPC edits are unapplied). Policy (`Seeding`, `Include BGA`, `Preserve user edits`) auto-saves on change and **Save folder** auto-saves on Enter/focus-loss/Browse; **Kubo RPC** and **Token env** persist when **Check Kubo** verifies a reachable node (acknowledging `PEER_CHANGED` while persisting `keyExportPendingPeerId` in `state.json` so the private-key export confirmation gate survives window restarts). **Unpin** stops seeding on this node while keeping local files and the subscription; **Remove** refuses while a `tx.journal` is pending, checks recorded `installRoot` and `published.localDir` overlap, uses junction-safe deletion, releases subscription pins/MFS (`SUBSCRIPTION_ONLY`) unless you clear the confirmation checkbox to keep the pins and MFS on the node (`--cli remove --keep-pins`), and removes the subscription.

### Data Directory, Seeding & MFS

- Plugin data (`config.toml`, `state.json` v2, `tx.journal` v3, `keys/<keyId>.meta.json` + `<keyId>.json` with best-effort owner-only permissions, per-subscription `indexes/<id>.json` (with the embedded signature) + volatile `cache/<id>.json`, permanent lock files under `locks/`, opt-in `debug.log`) resolves in order: `--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` (when launched inside `tools/chick-pkg/`, keeping plugin installs portable and preserving `data/` across ZIP upgrades) → `~/.chick-pkg/` (standalone CLI fallback). Back up `data/keys/` (or export encrypted `chickpkg-key-v1:` recovery codes) before deleting `tools/chick-pkg/`.
- Installed song packages live under `<gameRoot>/ipfs/<package-name>/`.

| Seeding policy | Kubo pins | Kubo MFS (`/chick-pkg/...`) | Disk impact |
| --- | --- | --- | --- |
| `none` (default) | None | Not created | Minimal (files stored under `ipfs/` only) |
| `installed_only` | Installed files (`recursive=true`, shared leaf CIDs protected via `resolvedPins`) + package root (`recursive=false`) | Not created (prevents GC-protecting excluded video BGA) | Installed files only |
| `full_pack` | Full package root (`recursive=true`) | `/chick-pkg/sub/<id>` (or `/chick-pkg/ondemand/<id>`) | Entire package including excluded BGA |

An `index_only` sync creates no pins or MFS links and keeps any that already exist. A song installed on demand (`PARTIAL`) under `installed_only` adds direct `<cid>/<path>` pins that accumulate across package generations, without MFS. Kubo does not reference-count pins, so `chick-pkg` cannot detect "external" pins: anything it did not record is left alone, pins migrated from an older state file are always protected, and releasing pins when you remove a subscription is your explicit choice. Run one `chick-pkg` data directory per Kubo instance.

Publishing with **Keep seeding / Expose in MFS** enabled pins the uploaded root and links `/chick-pkg/pub/<id>`. Before overwriting or removing any `/chick-pkg/...` MFS entry, `chick-pkg` checks `/api/v0/files/stat` (and re-verifies immediately before removal via `filesRmIfMatches`) against recorded `mfsCid`, blocking external modifications with `DRIFT_MFS`.

### Indexed Sync, `index_only` & Offline Verification

- **Two metadata files:** a package root has `chick-pkg.toml` and the generated `chick-pkg-index.json` (`schemaVersion: 1`), which lists every file and chart and carries the embedded `chick-pkg-sig-v4` signature. Subscribers verify a release by reading only these two files, then fetch each changed file exactly once. The verified index is stored under `data/indexes/`, outside `ipfs/<package-name>/`.
- **Subscription fields (`config.toml`):** `source_kind = "snapshot" | "subscription"` and `mode = "full_install" | "index_only"`. `index_only` stores the verified index without touching files. It is the default of the GUI Add bar (0 pins, 0 payload files downloaded on subscribe); choose `full_install` there to install all files upfront. A `config.toml` entry that omits `mode` is still read as `full_install` for compatibility. Switching a subscription from `full_install` to `index_only` keeps all local files. Changing the source kind or signer needs the explicit, confirmed `convertSubscriptionSource` operation.
- **On-demand downloads:** the host's chart request is answered from the local chart index, then from stored subscription indexes (only the requested song's folder is installed lazily, with cumulative file pins under `installed_only` and no MFS changes), then from legacy hints. `chart.resolve` / `--cli lookup` answer "where is this chart?" read-only, without locks, network or writes.
- **Offline-first:** if IPNS or DNSLink resolution fails, the last verified CID is kept and the package is marked `stale` until the next successful sync. Only such a failure sets `stale`: a fixed-CID snapshot or a merely offline node does not. The subscription tree shows the last successful sync time (`resolvedAtEpochMs`) alongside `stale`. `--cli verify-offline --id <id> [--mode full|non_bga|installed_only]` re-checks installed files against the stored index and its embedded signature (`PASS`, `DRIFT`, `INCOMPLETE`, `FAIL`).

### Security Model & Destructive Operations

- **Verified by default:** 2-tier TUF-lite Ed25519 signatures embedded in `chick-pkg-index.json` (`chick-pkg-sig-v4` canonical payload over `files_digest` and `charts_digest`, optional `delegated_ipns`, 2-layer `ipns://<package-k51>` delegation + TOFU verification, rollback & package-ID continuity). Only offline `publisher` keys sign packages. Kubo import refuses them; only optional Tier 2 `package` IPNS keys are imported to Kubo under loopback-only or HTTPS+Bearer restriction + persistent peer-change gate (`keyExportPendingPeerId`). A `snapshot` source (a fixed CID) is self-certifying and may be unsigned, while a `subscription` source (IPNS / DNSLink) always requires a signature and pins its publisher signer on first use; pre-commit chart hash verification for on-demand downloads; junction-safe `deleteTree` and `installRoot`/`published.localDir` checks on `Remove`.
- **Explicitly not verified / user-owned:** Unsigned legacy plain trees (song directories without package metadata) have no author signature (chart hash is still verified); `Remove` deletes the entire contained package folder under `ipfs/` (including `.orig` backups and user edits) only when `installRoot` matches and no published source overlaps; `Unpin` never deletes local files.

### BGA Toggle & Signatures

- **BGA classification:** Only video files (`.mp4`, `.wmv`, `.mpg`, `.webm`, `.avi`, etc.) are classified as BGA by default; static images and `#STAGEFILE` / `#BANNER` / `#BACKBMP` are kept when `preserve_stagefile = true` (default) unless overridden by `[bga].include`. Turning **Include BGA** off deletes only unmodified `MANAGED` files classified as BGA, including non-video overrides, (`EXCLUDED_BY_POLICY`) and preserves `MODIFIED_BY_USER` files; turning it back on restores only `EXCLUDED_BY_POLICY` files (`USER_DELETED` stays deleted).
- **Ed25519 signatures:** Packages are CID-first. The `signature` object in `chick-pkg-index.json` records `payload_version`, `key_algo`, `key_format`, `signed_at_epoch_ms` and both digests. Tampered, mismatched, downgraded, or rolled-back releases are rejected before local files are modified. Packages signed with the older format v3 (`chick-pkg-sig.json`) are not supported: the publisher republishes them with `v0.1.0` or later, and installed files stay untouched. See [Publishing Guide](publishing.md).

### Known Limitations & Removal

- Protocol v1 has no `library/removed` notification; run **Song DB Update** in the launcher after an update removes charts.
- `[[subpackages]]`: Stage 1 covers local declarations, parent signing, and chain verification (`verifySubpackageChain`). Automatic recursive remote download is planned for Stage 2.
- To uninstall, deselect `chick-pkg` in **External Tools** and remove `tools/chick-pkg/` (and optionally `~/.chick-pkg/`).
- **Operator recovery (CLI):** `--cli remove --id <id> [--keep-pins] [--allow-offline]` removes a subscription with or without releasing its Kubo pins (a kept-pins removal can be released later with `--cli unpin --id <id>`); `--cli mfs-detach --id <id> [--published]` stops tracking a `DRIFT_MFS` entry without touching the node; `--cli journal-quarantine` moves a corrupt `tx.journal` aside (`tx.journal.corrupt-*`) so syncing can resume. A pack published to IPNS whose update is still pending is shown by `reconcile` as `IPNS_PENDING`.
- **Responsive daemon:** in the beatoraja integration, long maintenance work (`pack.reconcile`, `ipfs.pinControl` `unpin`) runs on its own worker. Syncs and downloads hold `locks/wal.lock` during a transfer and the shared data lock only for short commits, so the commit of an in-game `download` may still wait briefly. `pack.syncNow` queues with in-game downloads, one at a time, instead of failing on the WAL lock. `unpin` is an asynchronous job whose result reports honestly whether the pins were released.

### Documentation Index

#### Quick Guides (Compact Human Guides)

- [Quick Guides Overview](guides/README.md) — Role-based 1-page guides
- [Player Quick Guide](guides/quickstart-player.md) — Install, subscribe (`full_install` / `index_only`), BGA/seeding, offline verification
- [Author Quick Guide](guides/quickstart-author.md) — 2-tier keys, Key Manager/recovery codes, CID vs IPNS publishing
- [Operator & Seeder Cheat Sheet](guides/quickstart-operator.md) — Drift response table, `--keep-pins`, `mfs-detach`, `journal-quarantine`, `debug.log`

#### Technical Reference

- [Architecture & UML Reference](architecture-uml.md)
- [Host Protocol v1, Settings, State & CLI](protocol.md)
- [Package Format (`chick-pkg.toml`)](package-format.md)
- [Publishing & Signing Guide](publishing.md)
- [Legacy Difficulty-Table IPFS Rules](legacy-table-ipfs.md)

#### Release Planning

- [Release Cutline & Roadmap](release-cutline.md) ([한국어](release-cutline.ko.md)) — What lands in `v0.1.0`, `v0.1.x` and `v0.2+`

#### Normative Specifications

- [Open Specifications](https://github.com/N-ISOGE/chick-pkg/tree/main/specs) (RFC-2119 repository-only suite; not part of the bundled docs)

#### Korean Translations (`docs/ko/`)

- [한국어 문서 전체 인덱스 (Korean Documentation Index)](ko/README.md)
- [한국어 규범 스펙 (Korean Open Specifications)](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/ko) (저장소 전용; `distZip`에 미포함)

---

## 日本語（要約 — 詳細仕様は上記 English を正本とします）

`chick-pkg` は、標準 IPFS Kubo HTTP RPC（`/api/v0/*`）を使って BMS 楽曲パッケージの取得・差分更新・署名検証・公開・ピン管理を行う beatoraja 0.9.0+ 向け独立プラグイン（`tools/chick-pkg/`）です。beatoraja 本体の外部ツール設計（Java クラス非契約・別プロセス分離）に完全準拠しており、本体改造なしで純正 beatoraja 0.9.0 上でそのまま動作します。

### 導入と起動
1. 配布 ZIP（`chick-pkg-0.1.0.zip`）を `<beatoraja>/tools/` フォルダに直接展開し、`tools/chick-pkg/tool.json` と `tools/chick-pkg/lib/chick-pkg.jar` を配置します（最上位に `tools/` を持つ上流 ZIP と異なり、本 ZIP の最上位フォルダは `chick-pkg/` のため `<beatoraja>/tools/` 直下に展開してください。また、beatoraja は `tools/<id>` へのシンボリックリンクを禁止しているため、実ディレクトリとして配置してください）。
2. Kubo ノード（IPFS Desktop または Kubo v0.42+ / v0.43+）を起動します。
3. ランチャーの **外部ツール連携** → **プラグイン** で Song Downloader に `chick-pkg` を選択し（BMS ルートに `ipfs/` を含める）、**Open settings** ボタンから独立設定・公開ウィンドウ（`--gui`）を開きます（スクリプトからは `--cli` も利用可能）。

### 主な仕様
- **起動時無通信と 3 平面 Reconcile:** 設定ウィンドウを開いただけでは Kubo に接続せず `UNCHECKED` で開始します。**Kubo を確認**または `--cli reconcile` で版・PeerID・ピン・MFS・ローカルファイルを照合し、同時発生したすべてのドリフト（`DRIFT_PIN` / `DRIFT_MFS` / `DRIFT_KEY` / `KEY_MISMATCH` / `PEER_CHANGED`）を表示します。
- **シーディング・MFS・削除保護:** 既定は `none`（ピンなし・MFS なし）。`installed_only` は導入済みファイル（共有 leaf CID を `resolvedPins` で保護）とルートのみピンし MFS を作成しません。`full_pack` および公開時の MFS 露出選択時のみ ID 単位の `/chick-pkg/{sub,pub,ondemand}/<id>` を作成し、変更・削除直前にも `/api/v0/files/stat` で CID を再照合します。**削除 (Remove)** は `installRoot`・公開元重複・未完了 `tx.journal`・junction を検証し、**ピン解除 (Unpin)** はローカルファイルを保持します。
- **インデックス同期:** パッケージルートのメタデータは `chick-pkg.toml` と、公開時に生成される `chick-pkg-index.json`（署名を内蔵）の 2 ファイルだけです。検証済みインデックスは `data/indexes/` に保存され、インストール先フォルダには置かれません。購読は `source_kind`（`snapshot` / `subscription`）と `mode`（`full_install` / `index_only`）を持ちます。GUI の追加バーの既定は `index_only`（購読時のピン 0、楽曲ファイルのダウンロード 0）で、全ファイルを先に導入したい場合は `full_install` に切り替えます（`config.toml` で `mode` を省略した項目は互換性のため `full_install` として扱います）。`stale` は IPNS / DNSLink の解決に失敗したときだけ付き、購読ツリーには最後に同期に成功した時刻も表示されます。読み取り専用の `chart.resolve`（`--cli lookup`）と、オフライン検証 `--cli verify-offline` を利用できます。
- **2階層鍵分離・署名・公開・診断ログ:** 設定と状態は優先順位（`--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` → `~/.chick-pkg/`）で解決され、`config.toml`、`state.json` v2、`tx.journal` v3、`keys/`（公開メタ `<keyId>.meta.json` と所有者限定権限の秘密鍵 `<keyId>.json` に分離）を保存します（`tools/chick-pkg/` 削除前に暗号化リカバリーコード `chickpkg-key-v1:` または `data/keys/` のバックアップを推奨）。ローカル専用の **発行者キー** が `chick-pkg-sig-v4` で署名し（Kubo へは一切送信しません。旧形式 v3 のパッケージは非対応で、発行者による再公開が必要です）、IPNS 公開時のみ別途 **パック IPNS キー** を委任（`delegated_ipns`）して Kubo に登録します。**キー管理...** ダイアログから名前変更・削除・リカバリーコード入出力が行えます。公開時は一覧上部に進捗バー・キャンセル・結果別リカバリ（IPNS 失敗時の **IPNS のみ再試行** 等）を表示し、CID・ピン・MFS を IPNS 前に永続化します。遠隔・PeerID 変更ノードへのパック IPNS キー送信は再起動後も確認ゲート（`keyExportPendingPeerId`）を要求します。フッター左端のオプトイン **デバッグログ**（既定 OFF・2 MiB ローテーション・秘密情報マスク）で実機トラブルシュートが可能です。詳細は[アーキテクチャ](architecture-uml.md)・[プロトコル](protocol.md)・[公開ガイド](publishing.md)・[リリース範囲（英語）](release-cutline.md)を参照してください。
- **運用者向け回復手段:** `--cli remove --id <id> [--keep-pins]` は購読の削除時に Kubo ピンを解放するか保持するかを選べます（保持した場合も後から `--cli unpin --id <id>` で解放可能）。`--cli mfs-detach` は `DRIFT_MFS` のローカル追跡のみを解除し、`--cli journal-quarantine` は破損した `tx.journal` を退避します。照合・`unpin` は別ワーカーで実行しますが、共有ロックで待つ場合があります。同期と `download` は同じキューを使います。`index_only` の同期ではピンも MFS も作成しません。後で曲を取得すると `installed_only` ではファイルのピンが累積します。

---

## 한국어 (요약 — 상세 정본은 상단 English 섹션 기준)

`chick-pkg`는 표준 IPFS Kubo HTTP RPC(`/api/v0/*`)를 통해 BMS 악보 패키지를 취득·증분 갱신·서명 검증·게시·핀 관리하는 beatoraja 0.9.0+ 독립 플러그인(`tools/chick-pkg/`)입니다. beatoraja의 프로세스 격리 외부 도구 원칙(Java 클래스 비계약 · 별도 프로세스 `"gui"`)을 그대로 따르므로 호스트 본체 수정 없이 순정 beatoraja 0.9.0에서 바로 동작합니다.

### 설치 및 실행
1. 배포 ZIP(`chick-pkg-0.1.0.zip`)을 `<beatoraja>/tools/` 폴더에 바로 풀어 `tools/chick-pkg/tool.json`과 `tools/chick-pkg/lib/chick-pkg.jar`를 배치합니다. *(최상위에 `tools/`를 두는 상류 ZIP과 달리 이 ZIP은 최상위 폴더가 `chick-pkg/`이므로 `<beatoraja>/tools/` 안에 바로 풀면 됩니다. 또한 beatoraja는 `tools/<id>` 위치의 심볼릭 링크를 금지하므로 실제 디렉터리로 배치하세요.)*
2. Kubo 노드(IPFS Desktop 또는 Kubo v0.42+ / v0.43+)를 실행합니다.
3. 런처 **External Tools**에서 곡 다운로더로 `chick-pkg`를 선택하고(BMS 루트에 `ipfs/` 포함), **Open settings** 버튼으로 독립 설정·게시 창(`--gui`)을 엽니다(터미널/스크립트에서는 `--cli`도 지원).

### 핵심 동작
- **초기 로드 무통신 & 3평면 Reconcile:** 설정 창을 열 때는 로컬 파일만 읽고 Kubo RPC를 호출하지 않습니다(`UNCHECKED` 배지). **Kubo 확인** 또는 `--cli reconcile`로 버전·PeerID·핀·MFS·로컬 파일을 대조하며 동시 발생한 모든 드리프트(`DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`)를 병기합니다.
- **시딩·MFS·제거 보호:** 기본값은 `none`(핀·MFS 없음). `installed_only`는 설치된 파일(공유 leaf CID를 `resolvedPins`로 보호)과 루트만 핀하고 MFS를 만들지 않습니다. `full_pack` 및 게시 시 MFS 노출 체크 시에만 ID 스코프 `/chick-pkg/{sub,pub,ondemand}/<id>`를 사용하며, 덮어쓰기·삭제 직전에도 `/api/v0/files/stat` CID 대조로 불일치 시 차단(`DRIFT_MFS`)합니다. **제거(Remove)** 는 `installRoot`·게시 원본 겹침·미완료 `tx.journal`·중첩 junction을 검증하며, **핀 해제(Unpin)** 는 로컬 파일을 유지합니다.
- **인덱스 동기화:** 패키지 루트의 메타데이터는 `chick-pkg.toml`과 게시 시 생성되는 `chick-pkg-index.json`(서명 내장) 두 파일뿐입니다. 검증된 인덱스는 `data/indexes/`에 보관되며 설치 폴더에는 놓이지 않습니다. 구독은 `source_kind`(`snapshot` / `subscription`)와 `mode`(`full_install` / `index_only`)를 가집니다. GUI 추가 막대의 기본값은 `index_only`(구독 시 핀 0개, 곡 파일 다운로드 0개)이며, 모든 파일을 미리 설치하려면 `full_install`로 바꿉니다(`config.toml`에서 `mode`를 생략한 항목은 호환성을 위해 `full_install`로 읽습니다). `stale`은 IPNS/DNSLink 조회에 실패했을 때만 표시되며, 구독 트리에는 마지막으로 동기화에 성공한 시각도 함께 나옵니다. 읽기 전용 `chart.resolve`(`--cli lookup`)와 오프라인 검증 `--cli verify-offline`을 사용할 수 있습니다.
- **2계층 키 분리·서명·게시·진단 로그:** 설정과 상태는 우선순위(`--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` → `~/.chick-pkg/`)로 결정되며 `config.toml`, PeerID 분리 `state.json` v2, `tx.journal` v3, `keys/`(공개 메타 `<keyId>.meta.json`과 소유자 전용 권한의 비밀 키 `<keyId>.json` 분리)를 보관합니다(`tools/chick-pkg/` 삭제 전 암호화 복구 코드 `chickpkg-key-v1:` 또는 `data/keys/` 백업 권장). 로컬 전용 **발행자 키**가 `chick-pkg-sig-v4`로 서명하며 Kubo로 절대 전송되지 않고(이전 형식 v3 패키지는 지원하지 않으므로 발행자가 다시 게시해야 합니다), IPNS 게시 시에만 별도 **팩 IPNS 키**를 위임(`delegated_ipns`)하여 Kubo에 등록합니다. **키 관리...** 대화 상자에서 이름 변경·삭제·복구 코드 내보내기/가져오기를 지원합니다. 게시 중 목록 상단에 실시간 진행바·취소·결과별 대처(IPNS 실패 시 재업로드 없는 **IPNS만 재시도** 등)가 표시되며, CID·핀·MFS는 IPNS 발행 전 선저장됩니다. 원격·PeerID 변경 노드로 팩 IPNS 키를 보낼 때 창 재시작 후에도 유지되는 확인 게이트(`keyExportPendingPeerId`)와 전송 직전 재검증을 거칩니다. 하단 좌측 옵트인 **디버그 로그**(기본 OFF · 2 MiB 로테이션 · 비밀정보 자동 마스킹)로 실기 진단을 지원합니다. 자세한 내용은 [아키텍처](architecture-uml.md)·[프로토콜](protocol.md)·[게시 가이드](publishing.md)·[릴리스 컷라인](release-cutline.ko.md)을 참고하세요.
- **운영자 복구 수단:** `--cli remove --id <id> [--keep-pins]`는 구독 삭제 시 Kubo 핀을 함께 해제할지 유지할지 선택할 수 있습니다(유지해도 나중에 `--cli unpin --id <id>`로 해제 가능). `--cli mfs-detach`는 `DRIFT_MFS`의 로컬 추적만 해제하고, `--cli journal-quarantine`은 손상된 `tx.journal`을 격리합니다. 대조와 `unpin`은 별도 워커에서 실행해도 공유 잠금을 기다릴 수 있습니다. 동기화와 `download`는 같은 큐를 사용합니다. `index_only` 동기화는 핀과 MFS를 만들지 않지만, 이후 곡을 받으면 `installed_only`에서는 파일 핀이 누적됩니다.
