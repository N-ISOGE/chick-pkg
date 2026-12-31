<!-- Translation Source: docs/protocol.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# 호스트 프로토콜 v1, 독립 GUI, 상태 모델 및 CLI

`chick-pkg`는 beatoraja 0.9.0의 엄격한 프로세스 격리 외부 도구 아키텍처(호스트 Java 클래스 계약 없음, 호스트 수정 없음)를 따릅니다.
1. **외부 곡 다운로더 프로토콜 v1 (`--stdio`):** 영구 NDJSON JSON-RPC 2.0 데몬(`tool.json` capabilities: `{"song.download": [1], "library.notify": [1], "chart.resolve": [1]}`; capability 목록은 `tool.json`에만 존재하며 `initialize`에서 반복하지 않음).
2. **독립 설정 및 게시 창 (`tool.json` `"gui"`):** 런처의 **Open settings** 버튼으로 실행되는 별도 JavaFX 17 프로세스(`chickpkg.Main --gui`).
3. **단발성 스크립팅 CLI (`--cli`):** 자동화를 위한 헤드리스 한 줄 JSON 명령.

---

## 1. 호스트 프로토콜 v1 (`--stdio`)

- **전송 계층:** stdin/stdout을 통한 UTF-8(BOM 없음) NDJSON(출력 프레임 상한 1 MiB). `stdout`은 엄격하게 JSON-RPC 2.0 프레임만 전달하며 진단 로그는 `stderr`(및 `debug_log = true`일 때 선택적으로 `<dataDir>/debug.log`)로 출력됩니다.
- **`initialize`:**
  - `protocolVersion == 1`을 검증합니다(오류 시 재시작 루프 없이 다운로더를 비활성화).
  - WAL을 재생하지 않고 `recoveryPending`을 반환합니다. `params.capabilities.libraryAdded == true`이고 대기 중인 저널이 없을 때만 `library/added`용 대기 차트를 비웁니다.
  - `params.bmsRoots` 커버리지(구성된 `ipfs/` 디렉터리와 정확히 일치하거나 이를 포함하는 상위 디렉터리)를 확인하고, 포함되지 않으면 `stderr`에 경고를 기록하며 `{"maxConcurrent": 1, "recoveryPending": true|false, "ipfsRoot": "...", "ipfsRootCovered": true|false}`를 반환합니다.
- **워커 분리:** 다운로드 워커는 전송 전반에 걸쳐 데이터 잠금 `L0`를 유지하는 두 작업(`download`와 `pack.syncNow`)을 직렬화합니다. 도착 순서대로 한 번에 하나씩 실행되므로 동기화와 인게임 `download`가 `L0`에서 `-32004`로 실패하지 않고 서로 뒤에 대기합니다. 유지 보수 작업(`pack.reconcile`, `ipfs.pinControl` `pin` 및 `unpin`)은 별도의 유지 보수 워커에서 한 번에 하나씩 실행됩니다. reconcile 감사는 네트워크 검사 중 `L0`를 해제합니다. 두 워커 모두 쓰기 시 `L0`를 공유하며, `unpin`은 Kubo 호출 중 `L0`를 유지할 수 있으므로 다운로드가 대기하거나 타임아웃될 수 있습니다. 읽기 전용 제어(`ipfs.healthCheck`, `chart.resolve`, `ipfs.pinControl` `list`)는 2-스레드 제어 풀에서 실행됩니다.
- **제어 요청 예산:** 동기 제어 호출(`runControl`)은 9초 데드라인을 적용합니다. 핀이나 상태를 변경하는 모든 작업(`pack.syncNow`, `pack.reconcile`, `ipfs.pinControl` `pin` 및 `unpin`)은 즉시 수락(`{"accepted": true, "jobId": "...", "jobState": "ACCEPTED"}`)되고 `chickpkg/jobStatus` 알림으로 보고됩니다(크기 초과 시 1 MiB로 제한되며 `truncated: true` 설정).
- **`download`:**
  - `sha256` / `md5` 및 선택적 `hints`(`ipfs`, `appendIpfs`, `parentMd5`, `url`)를 사용합니다.
  - **4단계 해석 순서** (차트를 처음 찾은 단계가 우선):
    1. **로컬 `chartHashIndex`:** 기록된 인덱스를 통해 찾은 설치 차트를 즉시 재해싱(일반 파일, 최대 16 MiB)하여 Kubo RPC 0회로 반환합니다.
    2. **저장된 구독 인덱스 (`resolveChartSource`):** `<dataDir>/indexes/*.json`의 검증된 세대를 고정 순서(서명된 세대 우선 → `config.toml` 구독 순서 → 패키지 ID; 비활성화된 구독은 건너뜀)로 검색합니다. 일치하면 WAL **`PARTIAL_APPLY`**로 해당 차트의 곡 폴더만 지연 설치합니다(`StagingVerifier`가 커밋 전에 요청 해시를 증명하며 곡 외부 파일과 기록된 정책은 건드리지 않음. `installed_only`에서는 MFS 변경 없이 세대에 걸쳐 파일 및 중간 디렉터리 핀이 누적됨). 경로는 `download.result.files`로만 반환되며 `pending-added.jsonl`에 쓰거나 `library/added`를 보내지 않습니다.
    3. **레거시 힌트:** 기존과 동일하게 `hints.ipfs` / `hints.appendIpfs`를 처리합니다.
    4. **찾을 수 없음:** `-32001`(`hints.url`이 `http(s)` URL이면 `error.data.fallbackUrl` 포함)을 반환하며 힌트가 없으면 Kubo RPC를 0회 호출합니다.
  - 서명된 패키지의 서명을 검증하고, 폴더·상태·핀·MFS를 커밋하기 전에 스테이징에서 요청된 차트 해시를 검증합니다(단독 `hints.ipfs` 및 인덱스 곡 설치).
  - **쓰기 잠금 백오프:** 다른 쓰기 작업이 `chick-pkg.lock`(데이터 잠금 `L0`)을 점유하고 있으면 모든 쓰기 주체는 최대 2,000 ms 동안 25 ms마다 폴링합니다(취소 여부 확인). 이후에도 얻지 못하면 `download`는 `-32004`와 `fallbackUrl`로 실패하고 CLI/GUI 쓰기는 lock-busy 오류를 보고합니다. `download`와 sync는 전송 중 `L0`를 유지하며, reconcile 감사·업로드·IPNS `name/publish` 중에는 잠금이 해제됩니다.
  - **잠금 계층 (`L1` → `L0`):** IPNS 이름으로 게시할 때는 먼저 IPNS-ID별 잠금 `L1`(`<dataDir>/locks/ipns-<id>.lock`, 모든 프로세스 공유)을 획득한 뒤 짧은 커밋을 위해 `L0`를 획득합니다. `L0`를 점유한 상태에서 `L1`을 획득하려 하면 즉시 실패합니다. 동일한 IPNS 이름에 대한 두 게시는 직렬화되고 서로 다른 이름은 병렬 실행됩니다.
  - 최소 100 ms 간격으로 쓰로틀링된 `download/progress` 알림을 발행합니다.
  - 오류 코드는 체인 제어 신호로 동작합니다. `-32001`(찾을 수 없음), `-32002`(정책/한도 거부), `-32003`(Kubo/네트워크 오류), `-32004`(배치/검증 오류)는 `hints.url`이 `http://` 또는 `https://`로 시작할 때 `error.data.fallbackUrl`을 포함하여 호스트나 오케스트레이터가 폴백 체인을 이어갈 수 있게 합니다. `-32800`(취소됨)은 체인을 즉시 중단하도록 `fallbackUrl`을 생략합니다.
- **`$/cancelRequest`:** 활성 다운로드(요청 `id` 기준, `-32800` 응답) 또는 비동기 제어 작업(`jobId` 기준, `CANCELLED` `chickpkg/jobStatus` 발행)을 취소합니다.
- **`library/added`:** 협상된 경우에만 발행되며 한 줄당 최대 10,000개 경로 및 최대 1 MiB UTF-8 JSON 바이트로 분할됩니다.
- **`shutdown` 및 `stdin` EOF:** 잠시 드레인(250 ms)한 뒤 활성 다운로드 및 비동기 작업을 취소하고 `{}`를 반환하며 실행기를 깔끔하게 종료합니다.

### 제어 RPC 확장 (`--stdio`)

| 메서드 | 매개변수 | 동작 |
| --- | --- | --- |
| `ipfs.healthCheck` | 없음 | 동기. Kubo `POST /api/v0/version` 및 `POST /api/v0/diag/healthy` 호출. |
| `pack.syncNow` | 선택적 `id` 또는 `subscriptionId` | 비동기(다운로드 워커, `download`와 직렬화): `{"accepted": true, "jobId": "...", "jobState": "ACCEPTED"}` 반환 후 `chickpkg/jobStatus` 발행. |
| `pack.reconcile` | 선택적 `id`/`subscriptionId`, 선택적 `verifyHashes` (`boolean`) | 비동기(유지 보수 워커): Kubo 감사 중 데이터 잠금을 점유하지 않고 3평면 대조를 실행하여 `chickpkg/jobStatus.result`에 `ReconcileReport`를 발행. |
| `chart.resolve` | `sha256` 및/또는 `md5` (hex), 선택적 `includeParent` (boolean, 기본 `false`) | 제어 풀에서 실행되는 동기 읽기 전용 조회(9초 데드라인; 다운로드 뒤에 대기하지 않음). 아래 [`chart.resolve`](#chartresolve-읽기-전용-조회) 참고. |
| `ipfs.pinControl` | `action`: `list` / `pin` / `unpin`; `id`/`subscriptionId` 또는 `cid`, 선택적 `scope` | `list`는 동기 읽기 전용 호출입니다. `pin`(`cid` 필수)과 `unpin`(`id` 또는 `cid` 기준)은 비동기 작업(`ACCEPTED` 후 `chickpkg/jobStatus` `SUCCEEDED` 또는 `FAILED`)입니다. `unpin` 결과는 `ok`, `seedingState`(`UNPINNED`, `SHARED`, `DRIFT_MFS`, `UNKNOWN`), `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, `verified`, `ownershipReleased`, `peerKnown`, `warning`을 정직하게 보고합니다. 알 수 없는 대상이나 접근 불가 피어는 절대 `UNPINNED`가 아니라 `ok: false` / `UNKNOWN`으로 보고됩니다. 원시 `cid` unpin은 핀을 재검사하여 `seedingState`, `verified`, `pinKind`를 보고합니다. |

### `chart.resolve` (읽기 전용 조회)

아무것도 설치하지 않고 호출자에게 차트가 어디에 있는지 알려줍니다. 요청 매개변수: `sha256`(64 hex) 및/또는 `md5`(32 hex), 선택적 `includeParent: false`. 문자열이 아닌 해시, boolean이 아닌 `includeParent`, 잘못된 형식의 해시(유효한 `sha256` 옆에 잘못된 `md5`가 있는 경우 포함) 또는 둘 다 없으면 `-32602`를 반환합니다. `sha256`이 주어지면 `sha256`만으로 직접 일치를 선택하며 `md5` 폴백은 하지 않습니다.

`chick-pkg.lock`을 획득하지 **않고**, WAL 복구를 실행하지 **않으며**, 네트워크/Kubo 호출도 하지 **않고** 아무것도 **쓰지 않습니다**. `tx.journal`이 존재하거나(읽기 전후로 재확인) 두 번의 15 ms 재시도 후에도 일시적 파일시스템 오류가 지속되면 데이터가 쓰기 중일 수 있으므로 후보 없이 `stale_local`을 반환합니다.

```json
{"status": "index_hit", "candidates": [{"packageId": "sample-pack", "relativePath": "song/hyper.bms", "kind": "direct", "rootCid": "bafy...", "signed": true, "stale": false}]}
```

- `status`: `local_hit`(설치된 차트가 여전히 해시와 일치), `index_hit`(저장된 세대에만 등재됨), `not_found` 또는 `stale_local`.
- `candidates[]`: 최대 **32개**(더 있으면 `truncated: true`), 각 항목은 `packageId`, `relativePath`, `kind`(`direct`, 또는 `includeParent`가 `true`이고 후보 차트의 `org_md5`에 요청된 `md5`가 포함된 경우 `parent`), 선택적 `rootCid`, `signed`, `stale`을 가집니다. 로컬 후보가 먼저 오고 그다음 인덱스 후보, 그다음 부모 후보 순입니다. 응답 프레임이 1 MiB를 초과하면 맞을 때까지 목록을 절반씩 줄입니다(`truncated` 표시).
- 후보는 포인터일 뿐이며 절대 경로를 얻으려면 `download`를 호출하세요(해시를 재검증함). 동일한 조회를 셸에서 오프라인으로 `--cli lookup`으로 사용할 수 있습니다.

### 소비자 대응 멀티 플러그인 계약 (DIP 최소 경계)

`chick-pkg`에 의존하는 외부 도구나 오케스트레이터(예: 검색/다운로드 체인)는 네 가지 최소 경계에 의존합니다.
- **탐색 및 전송:** `tools/*/tool.json`(`capabilities["song.download"]`, `capabilities["chart.resolve"]` + `rpc.command`)으로 탐색하고 `--stdio` JSON-RPC 2.0으로 호출합니다(직접 Java 클래스 import, 추가 HTTP/IPC 데몬, 하드코딩된 플러그인 이름 금지).
- **순수 조회 심(seam):** `chart.resolve`(RPC)와 `--cli lookup`(셸)은 부작용 없는 조회(`ChartDownloadService.resolveReadOnly` — 잠금 없음, Kubo 없음, 쓰기 없는 별도 읽기 전용 경로)를 노출하므로 호출자가 다운로드 의미를 바꾸지 않고 다운로드를 계획할 수 있습니다.
- **가산적(additive) 기계 판독 출력:** `stdout`은 엄격한 NDJSON/JSON을 유지하며 기존 키와 오류 코드(`-32001`, `-32002`, `-32003`, `-32004`, `-32800`)는 가산적으로만 진화합니다(기존 키 이름이나 타입을 절대 깨뜨리지 않음).
- **파일 소유권 및 프로세스 잠금:** `result.files`로 반환된 절대 경로는 `ipfs/` 아래에서 `chick-pkg`가 소유권을 유지합니다. 호출자는 이를 읽고 곡 DB에 색인할 수 있지만 이동하거나 삭제해서는 안 됩니다. 프로세스 간 상태 변경은 `chick-pkg.lock`(`AtomicFiles.acquireDataLock`)으로 보호됩니다.

---

## 2. 독립 런처 GUI (`tool.json` `"gui"`)

`tool.json`은 표준 beatoraja 0.9.0 `"gui"` 매니페스트 블록을 사용하므로 순정 beatoraja 0.9.0과 포크 모두에서 **Open settings**가 동일하게 동작합니다.

```json
"gui": {
  "windows": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
  "macos": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
  "linux": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"]
}
```

- **프로세스 격리:** `ExternalToolManager.launchGui()`는 런처의 Java 런타임(`${java}`)으로 `tools/chick-pkg/`에서 `chickpkg.Main --gui`를 시작합니다. `Main.inferGameBaseDir()`가 `<gameRoot>`(`../../`)를 자동으로 해석하며, `--gui`와 `--stdio`는 기본적으로 `chick-pkg.lock` 아래에서 `tools/chick-pkg/data/`(`--data-dir` > `CHICK_PKG_HOME` > `-Dchickpkg.home` > `tools/chick-pkg/data/` > `~/.chick-pkg/`)를 공유합니다. `tools/chick-pkg/`를 삭제하기 전에 `data/keys/`를 백업하세요.
- **호스트 결합 0:** `chick-pkg.jar`에는 `bms/player/beatoraja/` 클래스가 전혀 없으며(`verifyJarExcludesHostApi`) 호스트 JVM은 플러그인 JAR을 클래스 로더에 로드하지 않습니다.
- **열기 시 RPC 0회:** 창을 열면 로컬 설정, 상태, 프로필만 확인합니다(`UNCHECKED`). 쌍을 이룬 프로필은 `keys/*.meta.json`을 사용하며, 레거시 감지는 개인 키가 포함될 수 있는 단일 JSON 파일을 읽습니다. 대기 중인 저널이 있으면 복구 배너를 표시하고 저장 폴더를 잠급니다. 정책 편집은 즉시 자동 저장되며 **Save folder**는 Enter/포커스 이탈/Browse 시 자동 저장됩니다. **Kubo RPC**와 **Token env**는 **Check Kubo**가 도달 가능한 노드를 검증할 때 저장되므로 잘못되었거나 도달 불가능한 URL이 작동 중인 설정을 덮어쓰지 않습니다.

---

## 3. 설정 (`config.toml`) 및 Kubo RPC 정책

`tools/chick-pkg/`에서 실행 시 `tools/chick-pkg/data/config.toml`에 임시 파일 교체(지원되는 경우 원자적)로 저장됩니다(우선순위: `--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` → `~/.chick-pkg/`).

```toml
[kubo]
rpc_url = ""                             # 비어 있으면 로컬 루프백 자동 감지; 또는 명시적 LAN/원격 RPC URL
auth_token_env = ""                      # 기본 비어 있음. 환경 변수 이름만 설정 (예: CHICK_PKG_KUBO_TOKEN)

[policy]
gateway_fallback = false                 # 예약됨 (현재 미사용; HTTP 폴백은 error.data.fallbackUrl을 통해 호스트에 위임)
debug_log = false                        # 옵트인 진단 로그 (<dataDir>/debug.log, 2 MiB 로테이션, 시크릿 마스킹)
seeding = "none"                         # none | installed_only | full_pack
include_bga = true
preserve_orig = true                     # 사용자 수정 파일을 <file>.orig로 백업
ipfs_root = "ipfs"

[[subscriptions]]
id = "sample-pack"
name = "Sample Pack"
source = "_dnslink.pack.example.org"     # CID, DNSLink 또는 IPNS 이름
enabled = true
source_kind = "subscription"             # snapshot (고정 CID) | subscription (IPNS / DNSLink); 기본값은 `source`에서 추론
mode = "full_install"                    # full_install | index_only (인덱스만 해석·저장; 로컬 파일 유지)
```

- `source_kind`는 주소와 일치해야 하며(`snapshot`은 CID, `subscription`은 IPNS 또는 DNSLink) 설치 후 암묵적으로 변경되지 않습니다. 명시적 소스 전환을 사용하세요([게시 및 서명 가이드](publishing.md#3-서명-키-및-2계층-tuf-lite-위임) 참고).
- `index_only` 동기화는 `chick-pkg-index.json`, `chick-pkg.toml`, `chick-pkg-sig.json`만 읽어 검증하고 세대를 저장합니다(`state.json`의 `pendingIndexCid`). 페이로드 파일을 다운로드하거나 삭제하지 않으며 `full_pack`을 포함한 모든 `seeding` 값에서 Kubo 핀이나 MFS 링크를 생성하지 않습니다. 설치된 구독을 `full_install`에서 `index_only`로 전환해도 명시적으로 unpin하거나 제거할 때까지 모든 로컬 파일, 핀, MFS 링크가 유지됩니다. 이후 온디맨드 다운로드는 아래 부분 설치 규칙을 따릅니다.

### Kubo RPC 엔드포인트 및 보안 규칙
- **빈 `rpc_url`:** `$IPFS_PATH/api` → `~/.ipfs/api`(없으면 `/api`) → `http://127.0.0.1:5001` 순으로 루프백 Kubo를 자동 탐색합니다(IPv4/IPv6/localhost multiaddr 또는 `127.0.0.1:<port>` 허용; 비루프백 `api` 항목은 무시).
- **명시적 `rpc_url`:** 호스트가 있는 모든 `http`/`https` URL. 자격 증명이 내장된 URL(`user:pass@`)은 거부됩니다.
- **Bearer 토큰 및 개인 키:** 비어 있지 않은 `auth_token_env`는 `[A-Za-z_][A-Za-z0-9_]{0,127}`와 일치해야 합니다(원시 시크릿 값은 입력을 에코하지 않고 거부됨). 비루프백 엔드포인트에 `auth_token_env`가 설정된 경우 `rpc_url`은 `https://`를 사용해야 합니다. 오프라인 Tier 1 `publisher` 키만 패키지에 서명할 수 있으며 Kubo 가져오기는 이를 거부합니다(`Publisher keys are offline-only and cannot be imported to Kubo`). `key-import-kubo`(및 IPNS 게시 키 가져오기)는 Tier 2 `package` 키에만 적용되며 루프백 또는 `https://` + Bearer 토큰으로만 허용됩니다(평문 원격 HTTP 절대 불가). 원격·미검증·PeerID 변경 대상에는 명시적 확인과 전송 직전 재검증(CLI의 `--confirm-peer`, GUI/서비스의 영속적 `keyExportPendingPeerId` 게이트)이 필요합니다.
- **POST 전용 RPC 및 스트리밍 워치독:** 모든 Kubo v0 엔드포인트는 `POST`로 호출합니다. `/api/v0/ls`는 `size=false`를 전달합니다(최상위 매니페스트 감지는 `resolve-type=false`, 재귀 트리 순회는 `resolve-type=true`). `/api/v0/cat`은 유휴 워치독, 바이트 상한, 그리고 매니페스트나 `files/stat` 메타데이터가 있을 때 SHA-256/크기 검증과 함께 스트리밍합니다.

---

## 4. 시딩, MFS 소유권 및 `state.json` v2

### 인덱스 동기화, 구독별 아티팩트 및 Stat 캐시
- **이중 전송 0회:** `chick-pkg-index.json`이 있는 루트는 먼저 인덱스·TOML·서명만 읽어 *해석(RESOLVING)*한 뒤(다른 파일은 다운로드하거나 해싱하지 않음), 변경된 파일만 각각 한 번씩 가져와 *스테이징(STAGING)*합니다. 해석 시 읽은 TOML 바이트는 다시 가져오지 않고 스테이징에서 재사용합니다.
- **`<dataDir>` 아래 아티팩트(`<ipfsRoot>/<name>/` 내부에는 절대 저장 안 함):** `indexes/<id>.json`(검증된 인덱스 + 해석 메타데이터), `signatures/<id>.json`(원시 `chick-pkg-sig.json` 텍스트), `cache/<id>.json`(휘발성 stat 캐시). 인덱스가 마지막에 쓰이므로 중단된 교체는 감지 가능한 불일치 쌍을 남깁니다(`verify-offline`이 `INCOMPLETE` 보고).
- **Stat 캐시:** `cache/<id>.json`은 3-way diff가 크기와 수정 시각이 기록된 해시와 여전히 일치하는 관리 파일의 해싱만 건너뛸 수 있게 합니다. 자체 검증, 스테이징 검증 및 모든 파괴적 삭제에서는 우회되며, 인덱스 교체·WAL 적용/복구·구독 제거/전환·`ipfs_root` 변경 시 무효화됩니다.
- **오프라인 복원력:** 해석에 실패하면(Kubo 또는 이름 해석 도달 불가) 기록된 CID를 유지하고 세대와 레코드를 `stale`로 표시하며 경고와 함께 `upToDate: true`를 보고합니다. 이후 동기화가 성공하면 `stale`이 해제됩니다.
- **부분 설치:** 지연 설치된 곡(`download` 2단계)은 `installedScope: "PARTIAL"`을 기록하고 다른 파일과 기록된 정책을 건드리지 않습니다. `seeding = installed_only`에서는 설치된 곡의 재귀 파일 핀과 직접 중간 디렉터리 핀을 추가(루트는 미핀)하여 세대에 걸쳐 누적합니다(MFS 링크 없음). `none`에서는 핀을 추가하지 않으며 `full_pack`에서는 경고와 함께 시딩을 건너뜁니다. 이후 전체 동기화가 나머지를 완료하며, `PARTIAL` 레코드는 자신이 설치된 세대에 대해 `UPDATE_AVAILABLE`에 고착되지 않습니다.

### 시딩 및 ID 스코프 MFS
- **`none` (기본값):** 추가 Kubo 핀 없음, MFS 항목 없음.
- **`installed_only`:** 설치된 파일을 `recursive=true`로 핀하고(1 MiB 초과 다중 청크 파일 보존 및 패키지 간 공유 파일이 해제되지 않도록 `resolvedPins`에 해석된 파일·디렉터리 CID 추적) 중간 디렉터리와 전체 설치의 패키지 루트를 `recursive=false`로 핀합니다. 패키지 루트를 MFS에 연결하면 제외된 동영상 BGA 파일이 GC 보호되므로 **MFS 링크를 생성하지 않습니다**.
- **`full_pack`:** 패키지 루트를 재귀적으로 핀하고 `/chick-pkg/sub/<id>`(또는 `/chick-pkg/ondemand/<id>`)를 연결합니다.
- **게시된 팩 (`Keep seeding / Expose in MFS`):** 업로드된 루트를 재귀적으로 핀하고 `/chick-pkg/pub/<id>`를 연결합니다.
- **안전한 다운그레이드:** `full_pack`에서 `installed_only`로 전환할 때는 파일별 핀을 먼저 추가한 뒤 재귀 루트 핀을 제거하므로 중간에 차트가 미핀 상태로 남지 않습니다. Kubo가 루트가 `is pinned recursively`(예: 다른 패키지와 공유된 핀)라고 보고하면 실패 대신 해당 핀을 유지하고 경고합니다.
- **Kubo 핀은 참조 카운트되지 않음:** Kubo는 노드당 하나의 핀 테이블만 가지며 누가 CID를 핀했는지 알 수 없으므로 `chick-pkg`는 "외부" 소유자를 추측하지 않습니다. `state.json` v1에서 마이그레이션된 핀(`legacyUnattributed`)은 자동 해제에서 항상 보호되며, 구독 제거 시 핀도 함께 해제할지는 사용자가 명시적으로 선택합니다([운영자 복구 및 진단](#운영자-복구-및-진단) 참고). Kubo 인스턴스당 정확히 하나의 `chick-pkg` 데이터 디렉터리만 실행하세요.
- **양방향 CID 가드:** MFS 덮어쓰기(`PinOwnership.safeMfsLink`)와 MFS 제거(`PinOwnership.safeMfsRemove`) 모두 먼저 `/api/v0/files/stat`를 확인하고 제거 직전에 재검증(`KuboClient.filesRmIfMatches`)하여 해당 `peerId`의 `state.json` v2에 기록된 `mfsCid`와 대조합니다. 불일치 시 MFS 수정이 차단되고 `DRIFT_MFS`가 보고됩니다.

### 하이브리드 SoT 및 `state.json` v2 (`schemaVersion: 2`)
- **로컬 SoT (`packages.<id>`, `published.<id>`):** 설치된 파일, `installRoot`, 3-way 기준선, WAL 수명 주기, 서명/롤백 신뢰(`authenticatedPackageId`, `signedAtEpochMs`, `signedFilesDigest`), 가산적 인덱스 동기화 필드 `installedScope`(`FULL` / `NON_BGA` / `PARTIAL`), `resolvedCid`, `resolvedAtEpochMs`, `stale`(해석 실패 후 기록된 세대 유지), `pendingIndexCid`(설치된 파일보다 새로운 저장 인덱스) — 비어 있으면 생략 — 및 게시 로컬 메타데이터(가산적 2계층 키 필드 `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, 위임 `ipnsId` 또는 CID 전용 시 `""`, `publishedFilesDigest`, `signedAtEpochMs`, `cidProfile` 포함). 전적으로 `state.json`이 소유합니다.
- **PeerID별 Kubo 추적 (`kuboPeers.<peerId>.{packages, published}`):** `{ pinnedCid, directPins, resolvedPins, mfsPath, mfsCid }`가 Kubo PeerID별로 격리되어 노드를 전환해도 데몬 간 핀이 섞이지 않습니다.
- **안전한 마이그레이션 및 가드레일:**
  - 읽기 전용 로드는 디스크에 쓰지 않고 메모리에서 v1 스냅샷을 마이그레이션합니다.
  - 레거시 v1 평면 핀은 `legacyUnattributed` 아래에 격리됩니다(맹목적으로 귀속하거나 삭제하지 않음).
  - 최초 v2 쓰기 시 기존 파일이 없으면 `state.json.v1.bak`으로 백업합니다.
  - 엄격한 정수 `schemaVersion` 검증(`1` 또는 `2`만 허용; 알 수 없거나 손상된 스키마는 디스크를 덮어쓰지 않고 fail-closed).
  - 상위 호환성(Forward compatibility): 문서 루트뿐만 아니라 `packages.<id>`, `published.<id>`, `kuboPeers.<peerId>.*.<id>` 레코드 내부의 알 수 없는 키도 모든 로드/저장 시 보존되므로 최신 빌드의 가산 필드가 구형 빌드의 재작성에서도 살아남습니다.
  - `tx.journal` v3는 롤백 백업을 제거하기 전에 `ROLLED_BACK`을 영속화하며(충돌 멱등 롤백 정리) `kuboPeers{}`는 그대로 둡니다. 상태 로드와 복구는 하나의 공유 규칙(`schemaVersion` 존재 및 `2` 또는 `3`, 알려진 `stage`)으로 저널을 검증하며, 실패한 저널은 `--cli journal-quarantine`으로 격리하기 전까지 모든 동기화를 차단합니다. 핀 및 MFS 작업은 로컬 커밋보다 앞설 수 있으며 `reconcile`은 원격 드리프트를 복구하지 않고 보고만 합니다.
  - `PackageService.UnpinScope`(`SUBSCRIPTION_ONLY`, `PUBLISHED_ONLY`, `BOTH`)는 구독을 unpin할 때 동일 ID를 공유하는 게시 팩이 함께 unpin되는 것을 방지합니다(GUI는 특정 스코프를 전달하며 CLI/RPC는 `--scope`/`scope` 미지정 시 `BOTH` 기본값).
  - 새 구독 ID는 `cid-`(온디맨드 패키지 예약)로 시작하거나 경로 구분자를 포함할 수 없습니다. `cid-<16>` ID가 이미 구독이나 다른 CID에 속한 온디맨드 다운로드는 기존 레코드나 폴더를 덮어쓰지 않고 거부됩니다.

### 운영자 복구 및 진단

- **핀 포함/제외 구독 제거:** `--cli remove --id <id> [--keep-pins] [--allow-offline]`(및 GUI **Remove** 확인 체크박스)는 구독과 설치 폴더를 제거합니다. 기본적으로 구독의 Kubo 핀과 MFS 링크를 먼저 해제하며, `--keep-pins`(체크박스 해제)는 핀과 MFS를 노드에 남기고 Kubo에 접속하지 않으며 노드별 핀 레코드를 고아(orphan)로 유지합니다. `--allow-offline`은 Kubo에 도달할 수 없을 때 경고와 함께 계속 진행합니다.
- **남겨둔 핀 나중에 해제:** `--cli unpin --id <id>`(또는 `ipfs.pinControl` `unpin`)는 핀 유지 또는 오프라인 제거가 남긴 고아 레코드도 찾아 해제합니다(실시간 피어 검증, CID 해석 및 공유 소유권 검사 적용).
- **`DRIFT_MFS` 유지 또는 분리:** 추적 중인 MFS 경로의 외부 항목은 기본적으로 유지되고 플래그가 지정됩니다. `--cli mfs-detach --id <id> [--published]`는 원격 항목을 건드리지 않고 로컬 MFS 추적(`mfsPath`, `mfsCid`)만 지웁니다.
- **손상된 `tx.journal`:** `--cli journal-quarantine`은 검증에 실패한 저널을 `tx.journal.corrupt-<epochMs>`로 이동하여 sync와 reconcile을 재개할 수 있게 합니다. 유효한 저널은 거부하며 아무것도 삭제하지 않습니다.
- **진단 로그 (`debug_log = true`):** 동시 실행되는 GUI, 데몬, CLI 프로세스가 `debug.log`를 안전하게 공유합니다(별도 `debug.log.lock`이 2 MiB 로테이션을 보호). 제어 문자와 유니코드 줄 구분 문자(`U+2028`, `U+2029`, `U+0085`, bidi 제어)가 치환되고 URL 쿼리 토큰(`token`, `access_token`, `api_key`, `auth`) 및 `X-API-Key` 값이 마스킹되며, 한 요청의 로그를 추적할 수 있도록 `job=<id>`(비동기 작업) 또는 `dl=<n>`(다운로드)이 붙습니다.

규범 규칙은 [동기화, WAL 및 상태 명세 (한국어)](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/ko/04-sync-wal-and-state-spec.md)([영문 원문](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/04-sync-wal-and-state-spec.md))를 참고하세요.

---

## 5. 상태 모델 및 3평면 대조(Reconciliation)

### 3평면 직교 대조 (`--cli reconcile` / `pack.reconcile`)
Reconcile은 배치 멀티 인자 `pin/ls?type=recursive|all&arg=...`(64개 대상 / 6,000자 쿼리 청크, 실패 청크 시 대상별 폴백; 필터 없는 `pin/ls?type=all` 절대 금지) 및 대상 지정 `files/stat`를 사용합니다.
- **로컬 평면:** `PackageLifecycle`(`UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`) + `localStatus`(`OK`, `DRIFT`, `MISSING`, `CLEANUP_PENDING`, `RECOVERY_PENDING`) 및 boolean `localDrift`.
- **노드 평면 (`NodeReconcileState`):** `UNCHECKED`, `CHECKING`, `ONLINE`, `DEGRADED`, `KUBO_OFFLINE`. `rpc_url`, `seeding`, `include_bga`를 변경하면 GUI 배지가 `UNCHECKED`로 초기화됩니다.
- **드리프트 평면 (`EnumSet<DriftKind>`, 비마스킹):** `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`(`kuboKeyName`을 통해 Tier 2 `package` 키만 검사 — 오프라인 `publisher` 키는 절대 검사 안 함), `KEY_MISMATCH`, `PEER_CHANGED`, 그리고 `IPNS_PENDING`(위임 `ipnsId`가 있으나 현재 CID가 아직 IPNS에 게시되지 않은 게시물: `!ipnsPublished && !ipnsId.isBlank()`) 및 `RECHECK`(감사 도중 항목이 변경됨; 다시 reconcile 필요).
- **스냅샷 기반 무잠금 감사:** reconcile은 짧은 `state.json` 스냅샷을 로드하고 데이터 잠금 없이 Kubo를 감사한 뒤, 잠금을 잠깐 다시 잡아 `lastReconciledEpochMs`와 비어 있는 `lastActivePeerId`만 병합합니다. 각 패키지 항목은 `installedScope`(`NONE`, `PARTIAL`, `FULL`)도 보고하므로 `index_only` 레코드, 지연 설치된 곡, 전체 설치를 구분할 수 있습니다.

### 파일 3-Way 추적 및 제작 / 런타임 상태
- **파일 (클라이언트 3-way SHA-256):** `MANAGED`, `MODIFIED_BY_USER`, `EXCLUDED_BY_POLICY`, `USER_DELETED`, `UNTRACKED`(패키징 제외 파일은 인덱스에 들어가지 않음).
- **제작(Authoring, 발행자 로컬 축):** `DRAFT` → `INDEXED` → `SIGNED`, 이후 `DIRTY`(유효한 서명이 더 이상 현재 파일이나 서브패키지를 포괄하지 않음) 또는 `INVALID`(손상, 미지원, 미신뢰 또는 불일치 서명). 재서명하면 둘 다 `SIGNED`로 복귀합니다.
- **게시(Publication, 원격 축, 제작과 독립):** `UNPUBLISHED` → `UPLOADING` → `CID_COMMITTED` → `PUBLISHED_CID` / `PARTIAL_CID_ONLY` / `PUBLISHED_IPNS`. 실패한 게시는 `PublishOutcomeReason` `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` 또는 `FAILED`를 보고합니다. 패키지는 원격으로 `PUBLISHED_IPNS`이면서 로컬로 `DIRTY`일 수 있습니다.
- **런타임:** Job(`ACCEPTED` → `RUNNING` → `SUCCEEDED` / `FAILED` / `CANCELLED`), Kubo(`ONLINE` / `DEGRADED` / `OFFLINE`), Seeding(`UNPINNED` / `PINNED_INSTALLED` / `PINNED_FULL`).

---

## 6. CLI 레퍼런스 (`--cli`)

모든 `--cli` 명령은 `--data-dir <dir>`와 `--game-dir <dir>`를 허용하며 stdout에 정확히 하나의 JSON 객체를 출력합니다(`{"ok": true, ...}` 또는 0이 아닌 종료 코드와 함께 `{"ok": false, ...}`; `verify-sig`는 `valid`, `reason`, `authoring_state` 반환). CID를 이미 저장했지만 이후 단계(IPNS)에서 실패한 `publish`는 `partialResult`에 커밋된 `cid`를 담아 `{"ok": false, "partial": true, "reason": "CANCELLED|REMOTE_OUTCOME_UNKNOWN|FAILED", "partialResult": {...}, "error": "..."}`를 반환합니다. 별도 실행 모드: `--gui`(독립 JavaFX 창) 및 `--stdio`(영구 JSON-RPC 데몬).

| 명령 | 용도 |
| --- | --- |
| `--cli version-check` | Kubo `POST /api/v0/version`을 확인합니다. |
| `--cli status` | 구독과 마지막 저장 피어의 핀을 오프라인으로 읽습니다. `activePeerId`가 해당 저장 피어를 식별합니다. |
| `--cli inspect --address <address>` | 원격 메타데이터를 읽습니다. IPNS 해석은 `nocache=true`를 사용합니다. |
| `--cli reconcile [--id <id>] [--verify-hashes]` | 구성된 Kubo 노드 및 로컬 파일에 대해 3평면 대조를 실행합니다. |
| `--cli peer-ack [--confirm-peer <peerId>]` | 현재 Kubo PeerID를 `lastActivePeerId`로 명시 승인합니다(피어 변경 시 `keyExportPendingPeerId` 설정). |
| `--cli sync [--id <id>]` | CID/DNSLink/IPNS를 해석하고 서명을 검증한 뒤 3-way WAL v3 업데이트를 적용합니다. |
| `--cli unpin --id <id> [--scope both\|subscription_only\|published_only]` | 요청된 스코프 내에서 대상 패키지의 핀과 CID 검증 MFS 항목을 제거합니다(핀 유지 제거가 남긴 고아 핀 레코드 포함). 실패 시 종료 코드 1. `seedingState`, `verified`, `ownershipReleased`, `peerKnown`을 보고합니다. |
| `--cli remove --id <id> [--keep-pins] [--allow-offline]` | 구독과 설치 폴더를 제거합니다. `--keep-pins`가 없으면 Kubo 핀과 MFS를 먼저 해제하며, `--allow-offline`은 도달 불가능한 Kubo를 허용합니다. |
| `--cli mfs-detach --id <id> [--published]` | 원격 MFS 항목을 변경하지 않고 `DRIFT_MFS` 패키지(또는 게시물)의 로컬 MFS 추적을 지웁니다. |
| `--cli journal-quarantine` | 손상된 `tx.journal`을 `tx.journal.corrupt-<epochMs>`로 이동합니다. 유효한 저널은 거부합니다. |
| `--cli config-get` / `--cli config-set` | JSON stdin(`kubo`, `policy`, `subscriptions`)을 통해 `config.toml`을 내보내거나 교체합니다. `config-set`은 이 관리 섹션만 업데이트하며 TomlJ를 통해 `config.toml`의 기존 주석, 빈 줄, 알 수 없는 키/테이블을 보존합니다. 저널 대기 중에는 `ipfs_root` 변경이 거부됩니다. 상태 새로 고침은 원시 스냅샷을 사용합니다. |
| `--cli scan-local --dir <path>` | 로컬 패키지 분류(`chick-pkg.toml`, 리프 차트, 동영상 BGA 및 비동영상 재정의, 제외)를 드라이런하고 `authoring_state`를 보고합니다. 데이터 디렉터리와 패키지 폴더가 겹치면 실패합니다. |
| `--cli meta-get --dir <path>` / `--cli meta-save --dir <path>` | JSON stdin을 통해 `chick-pkg.toml` 메타데이터를 읽거나(또는 제안) 교체합니다. `meta-get`은 `absorb_nested`와 `source_sha256`도 반환합니다. `meta-save`는 `id`, `name`, `version`, `authors`(배열), `preserve_stagefile`, 선택적 `event`(빈 값 = 키 제거), 선택적 `absorb_nested`, 선택적 `source_sha256`(`meta-get`에서 받은 값; 이후 파일이 변경되었으면 저장 실패)을 받습니다. |
| `--cli key-gen --name <displayName> [--scope publisher\|package] [--bind-package <id>]` | `<dataDir>/keys/`에 Ed25519 키 쌍(`<keyId>.meta.json` + `<keyId>.json`)을 생성합니다(기본 스코프 `publisher`; `--bind-package`는 `package` 키에 유효; `self`는 예약됨). |
| `--cli key-list` | `.meta.json`에서 공개 키스토어 프로필(`key_id`, `display_name`, `kubo_key_name`, `key_algo`, `key_format`, `key_scope`, `public_key`, `ipns_id`, `sync_state`, 선택적 `bound_package_id`) 또는 레거시 단일 파일 레코드를 나열하며 비밀 필드는 출력에서 제외합니다. |
| `--cli key-rename --id <keyIdOrName> --name <newDisplayName>` | `key_id`와 `kubo_key_name`은 불변으로 유지한 채 사람이 읽을 수 있는 `display_name`을 변경합니다. |
| `--cli key-delete --id <keyIdOrName>` | `<dataDir>/keys/`에서 `<keyId>.meta.json`과 `<keyId>.json`을 모두 삭제합니다. |
| `--cli key-export-recovery --id <keyIdOrName> --passphrase-env <ENV>` | 키를 1줄 `chickpkg-key-v1:` 복구 코드로 암호화합니다(`PBKDF2WithHmacSHA256` + `AES-256-GCM`; `<ENV>`의 암호 문구 ≥ 8자). |
| `--cli key-import-recovery --code <code> --passphrase-env <ENV>` | `chickpkg-key-v1:` 복구 코드를 복호화·검증하여 기존 키를 덮어쓰지 않고 가져옵니다. |
| `--cli key-import-kubo --name <packageKeyOrId> [--confirm-peer <peerId>]` | Tier 2 `package` 키를 `kubo_key_name` 아래 Kubo로 가져옵니다(멱등; 루프백 또는 HTTPS+Bearer 전용; 원격/변경 피어에 `--confirm-peer` 필수; 오프라인 `publisher` 키 거부). |
| `--cli sign --dir <path> --key <publisherKey> [--ipns-key <packageKey>]` | `publisher` 키로 로컬 패키지에 오프라인 서명하고(`--ipns-key`는 `package` 키를 바인딩하고 비어 있지 않은 정규 소문자 k51을 `delegated_ipns`로 제공) `chick-pkg-sig.json`(`chick-pkg-sig-v3`)을 작성합니다. `authoring_state: "SIGNED"`를 보고합니다. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | `chick-pkg-sig.json`을 로컬에서 검증합니다(`id`, `version`, `key_scope`, `delegated_ipns`, `files_digest`, `subpackages`). `authoring_state`는 `SIGNED`, `DIRTY`, `INVALID` 또는 `INDEXED`이며 `SIGNED` 외에는 종료 코드 `1`. |
| `--cli publish --dir <path> --key <publisherKey> [--ipns --ipns-key <packageKey>] [--no-seeding\|--no-mfs] [--allow-republish-change] [--lifetime 8760h] [--confirm-peer <peerId>]` | 오프라인 `publisher` 키로 서명(또는 여전히 유효한 서명 재사용), `pin=false`(`cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`)로 Kubo에 업로드, 스트리밍된 파일별 SHA-256을 서명 인덱스와 대조 검증한 뒤 `--no-seeding`/`--no-mfs`가 아니면 핀 및 `/chick-pkg/pub/<id>` 연결, 선택적으로 위임 Tier 2 `package` 키로 IPNS 게시(`--ipns --ipns-key`). `--allow-republish-change`는 이미 게시된 `id`의 기록된 키나 폴더 변경을 허용합니다. 동일 발행자와 폴더에서의 최초 CID 전용 → IPNS 승격에는 재정의 플래그가 필요 없습니다. |
| `--cli lookup [--sha256 <64 hex>] [--md5 <32 hex>] [--include-parent]` | `chart.resolve` RPC와 동일한 읽기 전용 차트 조회(잠금 없음, Kubo 없음, 쓰기 없음). `status`, `candidates[]` 및 선택적 `truncated`를 출력합니다. 최소 하나의 해시가 필요합니다. |
| `--cli verify-offline --id <id> [--mode full\|non_bga\|installed_only]` | 저장된 인덱스 및 서명에 대한 설치 패키지의 오프라인 2단계 자체 검증(기본 `full`; `ipns://k51...` 구독의 `delegated_ipns` 검증 포함). `status`(`PASS`, `DRIFT`, `INCOMPLETE`, `FAIL`), `detail`, `driftFiles`, `missingFiles`, `tamperedFiles`를 출력하며 `PASS`일 때만 `ok`가 `true`이고 나머지는 종료 코드 `1`. [게시 및 서명 가이드](publishing.md#3-서명-키-및-2계층-tuf-lite-위임) 참고. |
| `--cli publish-ipns-only --id <id> --cid <cid> --ipns-key <packageKey> [--lifetime 8760h] [--confirm-peer <peerId>]` | 이미 업로드·기록된 CID를 재업로드 없이 바인딩된 Tier 2 `package` 키로 IPNS에 게시합니다(`--key`는 레거시 폴백으로 허용). 저장된 게시물과 일치하지 않는 CID, 키 또는 키 바인딩은 거부합니다. |

함께 보기: [개요 및 설정](README.md), [아키텍처 및 UML](architecture-uml.md), [패키지 포맷](package-format.md), [게시 및 서명 가이드](publishing.md), [레거시 난이도표 IPFS 규칙](legacy-table-ipfs.md).
