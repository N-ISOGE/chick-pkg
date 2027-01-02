<!-- Translation Source: docs/README.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# chick-pkg

`chick-pkg`는 beatoraja 0.9.0+용 독립 실행형 외부 곡 다운로더 및 게시 플러그인(`tools/chick-pkg/`)입니다. beatoraja의 프로세스 격리 외부 도구 모델(호스트 Java 클래스 계약 없음, 호스트 수정 없음)을 따릅니다. `--stdio`는 JSON-RPC 다운로드를 처리하고 `"gui"`는 독립 JavaFX 17 설정 및 게시 창을 실행합니다.

## 설치 및 설정

1. `chick-pkg-0.1.0.zip`을 `<beatoraja>/tools/` 디렉터리에 압축 해제하여 `tools/chick-pkg/tool.json`과 `tools/chick-pkg/lib/chick-pkg.jar`가 존재하도록 배치합니다.
2. IPFS Kubo 노드(IPFS Desktop 또는 Kubo v0.42+ / v0.43+)를 시작합니다.
3. beatoraja 런처 → **External Tools**를 열고 **Song Downloader**로 `chick-pkg`를 선택한 뒤, BMS 루트에 `ipfs/`가 포함되어 있는지 확인합니다.
4. **Open settings**를 클릭하여 `chick-pkg` 설정 및 게시 창(`chickpkg.Main --gui`)을 열거나 터미널에서 `--cli` 명령을 실행합니다.

## 독립 설정 및 게시 창 (`--gui`)

`tool.json`은 Windows, macOS, Linux용 `"gui"`(`${java} -cp lib/* chickpkg.Main --gui`)를 선언하며, beatoraja와의 Java 클래스 결합 없이 별도 프로세스로 실행됩니다.

1. **연결 및 저장소(Connection & Storage):** Kubo RPC URL(비워 두면 `$IPFS_PATH/api` → `~/.ipfs/api` → `http://127.0.0.1:5001` 순으로 로컬 루프백 자동 감지), Bearer 토큰 **환경 변수 이름**(원시 시크릿 값 금지), 저장 폴더, **Kubo 확인(Check Kubo)** 버튼 및 상태 배지. 창을 열 때는 로컬 파일만 읽습니다(`UNCHECKED`, Kubo RPC 호출 0회).
2. **구독 / CID 목록(Subscriptions / CIDs):** 각 구독/게시 패키지의 수명 주기, 지역화된 시딩 상태, Root/Pinned/MFS CID, 로컬 파일 상태, PeerID, 그리고 동시 발생하는 패키지/게시 드리프트 플래그(`DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`)를 표시하는 `TreeView`입니다. `Sync now`(실시간 파일/바이트 진행률 포함), `Unpin`, `Remove`, 접을 수 있는 `PublishBanner`(실시간 단계/파일/바이트 막대, `Cancel`, 그리고 `Retry IPNS only`, `Copy CID`, `Add to subscriptions`, `Retry` 등의 결과별 작업 버튼), 하단 도킹 `Name` / `Address` / `+ Add` 바를 제공합니다.
3. **정책(Policy):** 1줄 MFS/디스크 영향 안내가 실시간 표시되는 시딩 선택기와 **Include BGA**, **Preserve user edits (`.orig`)** 토글을 제공합니다.
4. **패키지 게시(Publish package, 기본 접힘):** 3단계 제작 흐름을 제공합니다.
   - 메타데이터(`chick-pkg.toml`, 기본 버전 형식 `<year>-<month>-<day>-<tag>`)
   - 2계층 키 서명(엄격하게 오프라인으로 유지되는 **Publisher key (local signing)** + 이름 변경/삭제/`chickpkg-key-v1:` 암호화 복구 코드 내보내기·가져오기를 지원하는 **Manage keys...** 대화 상자, **Keep seeding / Expose in MFS**, 그리고 체크 시 Tier 2 **Pack IPNS key (online pointer)** 선택기를 표시하는 선택적 **Also publish to IPNS**)
   - 원클릭 복사 및 구독 추가를 지원하는 CID 출력
   CID, 핀, MFS는 IPNS 게시 **전에** 영속화되므로 IPNS 실패 시에도 업로드된 CID가 유실되지 않으며 재업로드 없이 재시도할 수 있습니다(`Retry IPNS only`는 오래된 CID 롤백을 거부함). Tier 2 패키지 IPNS 키를 비루프백 노드, 미검증 노드 또는 PeerID가 변경된 노드로 전송할 때는 명시적 확인과 전송 직전 재검증이 필요합니다. 오프라인 `publisher` 키는 Kubo로 절대 업로드되지 않습니다.
5. **언어(EN / JA / KO):** 지원 언어를 지정하는 첫 번째 출처가 우선합니다. `--gui --locale <tag>` → `CHICK_PKG_LOCALE` 또는 `-Dchickpkg.locale` → `config.toml` `[ui] locale`(`"auto"`는 건너뜀) → 게임 폴더의 `config_sys.json` / `config_player.json` 내 `locale` / `language` 필드(읽기 전용; 읽을 수 없는 파일은 무시) → JVM 기본 로케일 → 최종 폴백 영어.
6. **하단 푸터 바(Footer bar):** 옵트인 **Debug log** 토글(`[policy] debug_log = false` 기본값; OFF 시 I/O 0, 2 MiB 단일 파일 로테이션 `debug.log.1`, 심볼릭 링크 거부, `[<mode>:<pid>]` 접두사, PEM/Bearer/`private_key_pkcs8`/Authorization 자동 마스킹), 실시간 상태 줄, 그리고 **Close**(작업 실행 중이거나 미적용 RPC 편집이 있으면 닫기 전 확인). 정책(`Seeding`, `Include BGA`, `Preserve user edits`)은 변경 시 즉시 자동 저장되며 **Save folder**는 Enter/포커스 이탈/Browse 시 자동 저장됩니다. **Kubo RPC**와 **Token env**는 **Check Kubo**가 도달 가능한 노드를 검증할 때 저장됩니다(`PEER_CHANGED`를 승인하고 창 재시작 후에도 개인 키 내보내기 확인 게이트가 유지되도록 `state.json`에 `keyExportPendingPeerId`를 영속화함). **Unpin**은 로컬 파일과 구독을 유지한 채 이 노드에서의 시딩만 중단합니다. **Remove**는 대기 중인 `tx.journal`이 있으면 거부하고, 기록된 `installRoot`와 `published.localDir` 겹침을 검사하며, junction 안전 삭제를 수행하고, 확인 체크박스를 해제하지 않는 한(`--cli remove --keep-pins`) 구독 핀/MFS(`SUBSCRIPTION_ONLY`)를 해제한 뒤 구독을 삭제합니다.

## 데이터 디렉터리, 시딩 및 MFS

- 플러그인 데이터(`config.toml`, `state.json` v2, `tx.journal` v3, `keys/<keyId>.meta.json` + 최선 노력 소유자 전용 권한의 `<keyId>.json`, 구독별 `indexes/<id>.json` + `signatures/<id>.json` + 휘발성 `cache/<id>.json`, `locks/` 아래 영구 잠금 파일, 옵트인 `debug.log`)는 다음 우선순위로 결정됩니다: `--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/`(`tools/chick-pkg/` 내부에서 실행된 경우; 플러그인 설치의 이식성을 유지하고 ZIP 업그레이드 시 `data/` 보존) → `~/.chick-pkg/`(독립 CLI 폴백). `tools/chick-pkg/`를 삭제하기 전에 `data/keys/`를 백업하거나 암호화된 `chickpkg-key-v1:` 복구 코드를 내보내세요.
- 설치된 곡 패키지는 `<gameRoot>/ipfs/<package-name>/` 아래에 위치합니다.

| 시딩 정책 | Kubo 핀 | Kubo MFS (`/chick-pkg/...`) | 디스크 영향 |
| --- | --- | --- | --- |
| `none` (기본값) | 없음 | 생성 안 함 | 최소 (`ipfs/` 아래 파일만 저장) |
| `installed_only` | 설치된 파일(`recursive=true`, 공유 leaf CID는 `resolvedPins`로 보호) + 패키지 루트(`recursive=false`) | 생성 안 함 (제외된 동영상 BGA가 GC 보호되는 것을 방지) | 설치된 파일만 |
| `full_pack` | 전체 패키지 루트(`recursive=true`) | `/chick-pkg/sub/<id>` (또는 `/chick-pkg/ondemand/<id>`) | 제외된 BGA 포함 패키지 전체 |

`index_only` 동기화는 핀이나 MFS 링크를 생성하지 않으며 기존 항목을 유지합니다. `installed_only`에서 온디맨드로 설치된 곡(`PARTIAL`)은 MFS 없이 패키지 세대에 걸쳐 누적되는 직접 `<cid>/<path>` 핀을 추가합니다. Kubo는 핀 참조 카운팅을 지원하지 않으므로 `chick-pkg`는 "외부" 핀을 감지할 수 없습니다. 자신이 기록하지 않은 핀은 건드리지 않으며, 이전 상태 파일에서 마이그레이션된 핀은 항상 보호되고, 구독 제거 시 핀을 해제할지 여부는 사용자의 명시적 선택에 따릅니다. Kubo 인스턴스당 하나의 `chick-pkg` 데이터 디렉터리만 사용하세요.

**Keep seeding / Expose in MFS**를 활성화하고 게시하면 업로드된 루트를 핀하고 `/chick-pkg/pub/<id>`를 연결합니다. `/chick-pkg/...` MFS 항목을 덮어쓰거나 삭제하기 전에 `chick-pkg`는 `/api/v0/files/stat`를 확인(삭제 직전 `filesRmIfMatches`로 재검증)하여 기록된 `mfsCid`와 대조하고, 외부 수정이 감지되면 `DRIFT_MFS`로 차단합니다.

## 인덱스 동기화, `index_only` 및 오프라인 검증

- **파생 인덱스:** `--cli publish`는 `chick-pkg-index.json`(`schemaVersion: 1`: `id`, `version`, `charts[]`, `files[]`, `toml` 디스크립터)을 생성하여 `chick-pkg-sig.json` 옆에 업로드합니다. 구독자는 인덱스, TOML, 서명만 읽어 릴리스를 검증한 뒤 변경된 각 파일을 정확히 한 번만 가져옵니다. 구독자는 인덱스와 서명을 `ipfs/<package-name>/` 외부의 `data/indexes/` 및 `data/signatures/`에 저장합니다.
- **구독 필드(`config.toml`):** `source_kind = "snapshot" | "subscription"` 및 `mode = "full_install" | "index_only"`. `index_only`는 파일을 건드리지 않고 검증된 인덱스만 저장하며, 구독을 `full_install`에서 `index_only`로 전환해도 모든 로컬 파일이 유지됩니다. `source_kind`나 서명자를 변경하려면 명시적 확인을 거치는 `convertSubscriptionSource` 작업이 필요합니다.
- **온디맨드 다운로드:** 호스트의 차트 요청은 로컬 차트 인덱스 → 저장된 구독 인덱스(요청된 곡 폴더만 지연 설치; `installed_only`에서 누적 파일 핀 추가, MFS 변경 없음) → 레거시 힌트 순으로 응답합니다. `chart.resolve` / `--cli lookup`은 잠금, 네트워크, 쓰기 없이 읽기 전용으로 "이 차트가 어디에 있는지"를 조회합니다.
- **오프라인 우선:** 해석에 실패하면 마지막으로 검증된 CID를 유지하고 다음 성공 동기화 전까지 패키지를 `stale`로 표시합니다. `--cli verify-offline --id <id> [--mode full|non_bga|installed_only]`는 저장된 인덱스 및 서명과 대조하여 설치된 파일을 재검사합니다(`PASS`, `DRIFT`, `INCOMPLETE`, `FAIL`).

## 보안 모델 및 파괴적 작업

- **기본 검증 항목:** 구독 패키지 및 `chick-pkg-sig.json`이 포함된 온디맨드 패키지에 대한 2계층 TUF-lite Ed25519 서명(`SIG_SCHEMA = 1`, 선택적 `delegated_ipns`가 포함된 `chick-pkg-sig-v3` 정규 페이로드, 2계층 `ipns://<package-k51>` 위임 + TOFU 검증, 롤백 및 패키지 ID 연속성). 오프라인 `publisher` 키만 패키지에 서명할 수 있습니다. Kubo 가져오기는 `publisher` 키를 거부하며, 선택적 Tier 2 `package` IPNS 키만 루프백 전용 또는 HTTPS+Bearer 제한 및 영속적 피어 변경 게이트(`keyExportPendingPeerId`) 아래에서 Kubo로 가져올 수 있습니다. `snapshot` 소스(고정 CID)는 자기 인증적이므로 서명이 없어도 되지만, `subscription` 소스(IPNS / DNSLink)는 인덱스 릴리스에 서명이 필수이며 최초 사용 시 발행자 서명자를 고정합니다. 온디맨드 다운로드에 대한 커밋 전 차트 해시 검증, `Remove` 시 junction 안전 `deleteTree` 및 `installRoot`/`published.localDir` 검사도 수행합니다.
- **명시적으로 미검증 / 사용자 소유 항목:** 서명되지 않은 레거시 평면 트리는 제작자 서명이 없습니다(차트 해시는 여전히 검증됨). `Remove`는 `installRoot`가 일치하고 게시 원본과 겹치지 않을 때만 `ipfs/` 아래의 해당 패키지 폴더 전체(`.orig` 백업 및 사용자 편집 포함)를 삭제합니다. `Unpin`은 로컬 파일을 절대 삭제하지 않습니다.

## BGA 토글 및 서명

- **BGA 분류:** 기본적으로 동영상 파일(`.mp4`, `.wmv`, `.mpg`, `.webm`, `.avi` 등)만 BGA로 분류됩니다. 정적 이미지와 `#STAGEFILE` / `#BANNER` / `#BACKBMP`는 `[bga].include`로 재정의되지 않는 한 `preserve_stagefile = true`(기본값)일 때 일반 파일로 유지됩니다. **Include BGA**를 끄면 비동영상 재정의를 포함해 BGA로 분류된 수정되지 않은 `MANAGED` 파일만 삭제(`EXCLUDED_BY_POLICY`)하고 `MODIFIED_BY_USER` 파일은 보존합니다. 다시 켜면 `EXCLUDED_BY_POLICY` 파일만 복원됩니다(`USER_DELETED`는 삭제 상태 유지).
- **Ed25519 서명:** 패키지는 CID 우선입니다(`chick-pkg-sig.json`은 `key_algo`, `key_format`, `signed_at_epoch_ms`, 패키지 `id`, 서브패키지를 기록). 변조되거나 불일치하거나 다운그레이드 또는 롤백된 릴리스는 로컬 파일이 수정되기 전에 거부됩니다. 자세한 내용은 [게시 및 서명 가이드](publishing.md)를 참고하세요.

## 알려진 제한 사항 및 제거

- 프로토콜 v1에는 `library/removed` 알림이 없으므로 업데이트로 차트가 제거된 후 런처에서 **Song DB Update**를 실행하세요.
- `[[subpackages]]`: Stage 1은 로컬 선언, 상위 서명 및 체인 검증(`verifySubpackageChain`)을 다룹니다. 자동 재귀 원격 다운로드는 Stage 2로 예정되어 있습니다.
- 제거하려면 **External Tools**에서 `chick-pkg` 선택을 해제하고 `tools/chick-pkg/`(및 선택적으로 `~/.chick-pkg/`)를 삭제하세요.
- **운영자 복구(CLI):** `--cli remove --id <id> [--keep-pins] [--allow-offline]`는 Kubo 핀을 해제하거나 유지하면서 구독을 제거합니다(핀을 유지한 제거는 나중에 `--cli unpin --id <id>`로 해제 가능). `--cli mfs-detach --id <id> [--published]`는 노드를 건드리지 않고 `DRIFT_MFS` 항목 추적을 중단합니다. `--cli journal-quarantine`은 손상된 `tx.journal`을 별도로 격리(`tx.journal.corrupt-*`)하여 동기화를 재개할 수 있게 합니다. IPNS로 게시했지만 업데이트가 아직 완료되지 않은 팩은 `reconcile`에서 `IPNS_PENDING`으로 표시됩니다.
- **응답성 있는 데몬:** beatoraja 연동에서 장시간 유지 보수 작업(`pack.reconcile`, `ipfs.pinControl` `unpin`)은 별도 워커에서 실행됩니다. 인게임 `download`는 공유 데이터 잠금을 기다릴 수 있습니다. `pack.syncNow`는 데이터 잠금으로 실패하는 대신 인게임 다운로드와 한 번에 하나씩 순차 대기열에 들어갑니다. `unpin`은 핀이 실제로 해제되었는지를 정직하게 보고하는 비동기 작업입니다.

## 문서 색인

### 빠른 가이드 (사람용 압축 가이드)

- [빠른 가이드 개요](guides/README.md) — 역할별 1페이지 가이드
- [플레이어 빠른 시작](guides/quickstart-player.md) — 설치, 구독(`full_install` / `index_only`), BGA/시딩, 오프라인 검증
- [제작자 게시 가이드](guides/quickstart-author.md) — 2계층 키, 키 관리/복구 코드, CID vs IPNS 게시
- [운영자·시더 복구 치트시트](guides/quickstart-operator.md) — 드리프트 대처 표, `--keep-pins`, `mfs-detach`, `journal-quarantine`, `debug.log`

### 기술 레퍼런스

- [아키텍처 및 UML 레퍼런스](architecture-uml.md)
- [호스트 프로토콜 v1, 설정, 상태 및 CLI](protocol.md)
- [패키지 포맷 (`chick-pkg.toml`)](package-format.md)
- [게시 및 서명 가이드](publishing.md)
- [레거시 난이도표 IPFS 규칙](legacy-table-ipfs.md)

### 공식 규범 명세

- [공개 명세 모음 (영문 원문)](https://github.com/N-ISOGE/chick-pkg/tree/main/specs) · [공개 명세 모음 (한국어 번역)](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/ko) (RFC-2119 저장소 전용 명세; 번들 문서에는 포함되지 않음)
