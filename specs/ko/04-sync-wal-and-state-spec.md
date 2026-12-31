<!-- Translation Source: specs/04-sync-wal-and-state-spec.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# Spec 04 — 동기화, 크래시 복구 WAL, 영구 상태 및 Kubo 소유권

| 필드 | 값 |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-04` |
| 상태 | Draft / v0.1.0에 구현됨 |
| 스키마/프로토콜 버전 | `state.json` `schemaVersion` `2` (`1`, `2` 읽기) · `tx.journal` `schemaVersion` `3` (`2`, `3` 읽기) · `chick-pkg-index.json` `schemaVersion` `1` (읽기, [Spec 01](./01-package-format-spec.md#6-파생-패키지-인덱스--chick-pkg-indexjson)) · `<dataDir>/indexes/<id>.json`, `signatures/<id>.json`, `cache/<id>.json` (버전 없음, §3.6) · `config.toml` (TOML v1.0, 버전 없음) · `pending-added.jsonl` (버전 없음) · Kubo HTTP RPC `/api/v0` |
| 참조 구현 | `chickpkg.pkg.{ThreeWayDiff, WalUpdater, PinOwnership, ChickPkgConfig, PackageService, ChickPkgIndex, PackageIndexStore}`, `chickpkg.ipfs.{KuboClient, MultipartDirectoryStream}`, `chickpkg.toml.TomlCodec`, `chickpkg.util.{AtomicFiles, DebugLog}` |

적합성 용어, 클래스, 버전 규칙은 [스펙 인덱스](./README.md)에 정의되어 있습니다. 이 스펙은 **클라이언트(Client)**에 적용됩니다. 패키지 메타데이터와 매니페스트는 [Spec 01](./01-package-format-spec.md)에, 서명은 [Spec 02](./02-signing-and-trust-spec.md)에, 호스트 대면 인터페이스는 [Spec 03](./03-host-protocol-spec.md)에 정의되어 있습니다.

**용어.**
`dataDir`, `gameBaseDir`, `ipfsRoot`는 Spec 03 §1.4에 따라 해석됩니다. 패키지는 `packageDir = <ipfsRoot>/<record.name>`에 설치됩니다. **H1**은 이전에 기록된 파일 인덱스, **H2**는 대상 매니페스트, **L**은 로컬 일반 파일의 SHA-256입니다(심볼릭 링크는 따라가지 않음). 해시는 대소문자를 구분하지 않고 비교합니다.

---

## 1. 3-Way OSTree 스타일 차분(Diff)

### 1.1 파일 상태

패키지 레코드의 각 파일은 다음 중 하나의 상태를 가집니다:

| 상태 | 의미 |
| --- | --- |
| `MANAGED` | 설치된 내용이 기록된 해시와 같음; Client가 업데이트하거나 삭제할 수 있습니다. |
| `MODIFIED_BY_USER` | 대상과 다름에도 로컬 파일이 유지됨(사용자 편집 또는 기존 파일). |
| `EXCLUDED_BY_POLICY` | `include_bga = false`로 인해 없거나 제거된 BGA 파일. 정책이 다시 활성화되면 복원됩니다. |
| `USER_DELETED` | 사용자가 삭제한 BGA 파일. 이후 동기화에서도 계속 부재 상태로 유지되어야 합니다(MUST). |
| `UNTRACKED` | 인덱스에 없음. 업스트림에서 제거되었지만 로컬에 유지된 파일, 그리고 매니페스트에 나열된 적 없는 파일은 미추적 상태입니다. 일반 WAL 재구성은 `UNTRACKED` 항목을 생성하지 않습니다. 상태 리더는 이 열거형 값을 수락하고, 직렬화기는 존재할 때 이를 기록합니다. |

`INSTALLED` 상태 또는 공백 상태를 가진 레거시 레코드는 `MANAGED`로 읽어야 합니다(MUST).

### 1.2 입력

`compute(H1, H2, packageDir, includeBga, preserveOrig)` — 각 H2 항목은 `path`, `category`(`CHART`, `BGA`, …; Spec 01), `sha256`(레거시 트리에서는 공백일 수 있음, MAY), `fileSize`, `preserve`를 가집니다. H1 항목은 정확한 경로로 먼저 조회하고, 없으면 대소문자를 무시하고 조회합니다.

### 1.3 결정 매트릭스 — H2에 존재하는 파일

규칙은 위에서 아래로 평가되며 첫 번째로 일치하는 규칙이 적용됩니다. "old"는 H1 항목(또는 없음)입니다.

| # | 조건 | 동작 | 기록되는 상태 |
| --- | --- | --- | --- |
| B1 | BGA, L 없음, old가 BGA이고 old.state ≠ `EXCLUDED_BY_POLICY` | `SKIP_DELETED_BGA` | `USER_DELETED` |
| B2 | BGA, `includeBga`, L 존재, old가 존재하며 sha256 공백, 그리고 H2 sha256 공백 또는 ≠ L | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| B3 | BGA, `!includeBga`, L 없음 | `SKIP_EXCLUDED_BGA` | `EXCLUDED_BY_POLICY` |
| B4 | BGA, `!includeBga`, old가 BGA, old.state = `MANAGED`, L = old.sha256 | `DELETE_MANAGED` | `EXCLUDED_BY_POLICY` |
| B5 | BGA, `!includeBga`, 그 외 | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| U0 | L 존재, H2 sha256 알려짐, L = H2 | 없음 (이미 최신) | `MANAGED` |
| N1 | old 없음, L 없음 | `DOWNLOAD_NEW` | `MANAGED` |
| N2 | old 없음, L 존재, `preserve` | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| N3 | old 없음, L 존재, `preserveOrig` | `BACKUP_ORIG_AND_UPDATE` | `MANAGED` |
| N4 | old 없음, L 존재 | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| E1 | L 존재, H1과 H2 sha256 알려짐, **H1 = H2** (업스트림 변경 없음, L 다름) | `KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT` | `MODIFIED_BY_USER` |
| U1 | L 없음, 또는 L = H1 | `DOWNLOAD_UPDATE` | `MANAGED` |
| C1 | L ≠ H1 (사용자 편집) 및 `preserve` | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| C2 | L ≠ H1 및 `preserveOrig` | `BACKUP_ORIG_AND_UPDATE` | `MANAGED` |
| C3 | L ≠ H1 | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |

규범적 귀결:

1. **업스트림이 변경되지 않은 상태에서의 사용자 편집은 절대 건드리지 않습니다(E1).** 백업도 다운로드도 없습니다.
2. **BGA 삭제만 지속적(sticky)입니다.** 삭제된 비-BGA 추적 파일은 다음 동기화 시 U1에 의해 복원됩니다.
3. **BGA 토글.** `include_bga`를 끄면 수정되지 않은 관리 BGA만 삭제하고(B4) 편집된 BGA는 유지합니다(B5). 다시 켜면 `EXCLUDED_BY_POLICY` 파일만 복원되며(B1을 통과해 U1로 진행), `USER_DELETED` 파일은 부재 상태를 유지합니다(B1).
4. **`preserve = true`**(Spec 01)는 충돌 행 N2와 C1에서 `.orig` 백업보다 우선합니다: 로컬 파일을 유지하고 경고를 방출합니다. H1과 일치하는 수정되지 않은 추적 파일은 여전히 U1 대상이며 계속 업데이트됩니다. E1은 보존 경고를 방출하지 않고 로컬 편집을 유지합니다.
5. `preserve_orig = false`는 모든 백업 예정 동작을 건너뛰기(N4, C3)로 바꿉니다.

### 1.4 결정 매트릭스 — H2에 없는 파일

H2에 존재하지 않는 각 H1 경로에 대해:

| # | 조건 | 동작 |
| --- | --- | --- |
| R0 | H2가 대소문자를 무시했을 때 같은 경로를 포함(대소문자만 변경된 이름 변경) | 없음 — 삭제해서는 안 됨(MUST NOT); 대소문자 비구분 파일시스템에서 물리 파일을 공유 |
| R1 | 로컬 파일이 없거나 일반 파일이 아님 | 없음 |
| R2 | H1 sha256이 알려졌고 L = H1 | `DELETE_MANAGED` |
| R3 | 그 외 | `KEEP_MODIFIED_ON_REMOVAL` (파일이 `UNTRACKED`가 됨; 경고) |

R2로 인해 채보가 하나라도 삭제되면 계획에는 Host의 곡 데이터베이스 재스캔이 필요하다는 경고가 포함되어야 합니다(MUST).

### 1.5 계획 출력

- `downloads` = `DOWNLOAD_NEW` ∪ `DOWNLOAD_UPDATE` ∪ `BACKUP_ORIG_AND_UPDATE`; `deletions` = `DELETE_MANAGED`.
- `estimatedDownloadBytes` = 다운로드 대상의 Σ max(0, `fileSize`)(오버플로 검사 포함). 패키지 다운로드 제한(Spec 01)을 초과하면 저널을 쓰기 전에 적용을 거부해야 합니다(MUST).

### 1.6 `.orig` 백업 및 예약

`<file>`의 백업은 `<file>.orig`, `<file>.orig.1`, …, `<file>.orig.999` 중 첫 번째 빈 이름을 사용합니다. 빈 이름이 없으면 적용이 실패합니다. 이름은 해당 위치에 아무것도 존재하지 않고(심볼릭 링크 포함) **그리고** 대소문자를 무시한 패키지 상대 경로가 예약되어 있지 않을 때만 비어 있습니다. 백업을 수행하기 전에 계획된 모든 다운로드 경로를 예약하고, 선택된 각 백업 이름도 예약 집합에 추가하므로 백업이 계획된 다운로드나 이전 백업이 차지할 경로를 가로채는 일은 발생하지 않습니다.

### 1.7 적용 후 기록되는 해시

각 H2 항목에 대해: 다운로드된 파일은 실제로 스트리밍된 바이트의 SHA-256과 크기를 기록하고, 그 외에는 H2 값을 기록합니다. H1 해시와 크기는 정확히 일치하는 상대 경로 키, 변경되지 않은 대상 CID, 공백인 H2 해시, 공백이 아닌 H1 해시를 가진 비다운로드 항목에 대해서만 이월됩니다. `chartHashIndex`는 매니페스트의 `charts[]`(`sha256:<hex>` / `md5:<hex>` → 상대 경로)에서 재구축됩니다. 매니페스트 `charts`가 없으면 공백이 아닌 해시를 가진 채보 확장자 경로를 SHA-256으로 인덱싱하고, 로컬 파일이 일반 파일이고 MD5 계산이 성공할 때만 MD5 항목을 추가합니다.

### 1.8 구독 동기화 절차

1. 데이터 락 아래에서: Kubo를 열고, 저널 복구를 실행하며, 상태를 로드하고, 구독 생명주기를 갱신합니다.
2. 활성화된 각 구독(선택적으로 단일 `id`)에 대해 설정된 `source_kind`를 주소(`Source kind does not match address`) 및 기록된 주소(`Source kind changed; use explicit source conversion`, Spec 02 §5.2.1)와 대조합니다. 소스를 해석합니다: `snapshot`은 리터럴 CID이고, `subscription`은 `name/resolve`(Spec 03 §2.5.2 단계 5.1)를 거칩니다. **오프라인 폴백.** 이름 해석이 실패하거나, 루트 목록 조회 또는 인덱싱된 세대 읽기가 전송 계층 실패로 실패했는데 레코드에 기록된 세대가 있다면, Client는 실패해서는 안 됩니다(MUST NOT). 기록된 CID(`resolvedCid`, 또는 `resolvedCid` 이전의 레코드이고 `installedScope`가 없으면 `lastCid`)를 유지하고, 저장된 세대와 레코드를 `stale`로 표시(`PackageRecord.stale = true`, `indexes/<id>.json`의 `stale: true`)하며, `state.json`을 저장하고, `upToDate: true`를 보고하며 경고 `Resolution failed; keeping cached CID <cid>: <reason>`를 추가합니다. 취소는 절대 이 방식으로 변환되지 않습니다. 서명, 스키마, 크기 또는 정책 실패는 연결 실패가 아니므로 그대로 전파됩니다. 기록된 세대가 없는 레코드는 원래 오류를 전파합니다.
3. 루트를 한 번 나열(`ls`, 타입 미해석)하고 예약 이름 `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`을 수집합니다. 디렉터리이거나 중복되거나 철자가 다른 예약 이름은 거부되어야 합니다(MUST)(`Reserved metadata path`). 루트에 `chick-pkg-index.json`이 있으면 **인덱싱된(indexed)** 루트입니다.
4. *신뢰 게이트.* `ipns://k51…`(또는 `k51…`) 구독은 해당 `k51…`을 `expectedDelegatedIpns`로 선택하고(계층 1 위임 일치: `envelope.delegated_ipns == <k51>` 및 `envelope.ipns_id != <k51>`), `rec.trustedIpnsId`는 TOFU를 통해 오프라인 `publisher` 서명자를 고정합니다(계층 2, Spec 02 §5.2). `ipns://k51…` 주소가 설정되었거나, 신뢰된 퍼블리셔 서명자가 기록되었거나, 인덱싱된 루트이면서 종류가 `subscription`인 경우 루트는 반드시 `chick-pkg-sig.json`을 포함해야 합니다(MUST)(`Missing signature for trusted package`). CID가 기록된 값과 다른 `snapshot`은 먼저 신뢰 레코드를 초기화합니다(Spec 02 §5.2.1). `mode = index_only` 구독은 인덱싱되지 않은 루트를 거부해야 합니다(MUST)(`Index-only sync requires chick-pkg-index.json`). 인덱싱된 루트는 또한 §3.6의 인덱스 및 서명 아티팩트 경로가 일반 파일이거나 부재일 것을 요구합니다(`Invalid generation path`).
5. *RESOLVING.* 인덱싱된 루트의 경우 Client는 정확히 세 개의 작은 문서만 읽습니다: `chick-pkg-index.json`, 존재할 때 `chick-pkg.toml`, 존재할 때 `chick-pkg-sig.json`(각각 최대 16 MiB). 항목 및 크기 제한을 검사하고, TOML을 인덱스에 바인딩하며, 인덱스에서 재구성한 다이제스트로 서명을 검증합니다(Spec 01 §6.3, Spec 02 §5.2). 이 단계에서는 어떤 페이로드 파일도 읽거나 해시하거나 전송하지 않습니다. 인덱스가 없는 루트는 기존 방식으로 읽습니다: 서명되지 않은 매니페스트는 CID가 변경되지 않았고 기록된 `files`가 비어 있지 않으며 레코드의 `includeBga` 또는 `tracksExclusions`가 `true`일 때만 다시 읽지 않고 H1에서 합성할 수 있습니다(MAY). 그 외에는 TOML 트리, JSON 매니페스트 또는 일반 트리를 읽습니다(Spec 01 §1).
6. `resolvedCid`를 기록하고 `resolvedAtEpochMs`를 현재 시각으로 설정하며 `stale`을 해제합니다.
7. *`index_only`.* `mode = index_only`인 경우 Client는 단계 6 이후 중단합니다. `pendingIndexCid = resolvedCid`를 기록하고, 설치된 적이 없으면(빈 `lastCid`) 생명주기를 `UNINSTALLED`, 기록된 파일과 함께 `resolvedCid`가 `lastCid`와 같으면 `INSTALLED`, 그 외에는 `UPDATE_AVAILABLE`로 설정합니다. 검증된 세대(§3.6)와 `state.json`을 저장하고 다운로드 및 삭제 파일 수 0을 보고합니다. **모든 `seeding` 값에 대해** 파일, 핀, MFS 항목은 변경되지 않습니다: 새로운 `index_only` 구독은 핀 0개와 MFS 링크 0개를 생성하며, `full_pack`에서도 팩을 핀하거나 다운로드하지 않습니다. `resolvedCid`가 이전에 기록된 `resolvedCid`와 같으면 `upToDate`는 `true`입니다.
8. *`full_install`, STAGING 및 적용.* 계획(§1) 후 적용(§2)합니다. 인덱싱된 루트의 경우 CID가 변경되지 않았고 기록된 `installRoot`가 현재 `ipfsRoot`와 같으면 계획이 stat 캐시(§1.9)를 사용할 수 있습니다(MAY). 레코드의 `installedScope`는 `include_bga`가 `true`이면 `FULL`, 아니면 `NON_BGA`가 되며 `pendingIndexCid`는 지워집니다. `STAGING`에서 Client는 계획된 다운로드만 파일당 한 번씩 가져옵니다. RESOLVING에서 이미 읽은 TOML 바이트는 다시 전송하지 않고 스테이징에 기록한 뒤 인덱싱된 크기 및 SHA-256과 대조 검증하므로 Kubo에서 같은 바이트를 두 번 읽지 않습니다. 적용 중 예외가 발생하면 구독 동기화는 오류를 전파하기 전에 즉시 복구를 시도합니다. (온디맨드 다운로드는 조회 전에 오프라인으로 복구하고 원격 힌트가 필요해 Kubo를 연 뒤 한 번 더 복구합니다. 온디맨드 적용 실패는 다음 복구를 위해 저널을 남길 수 있습니다. §2.3 참조.)
9. 인덱싱된 루트의 적용이 성공하면 Client는 검증된 세대와 새 stat 캐시(§3.6)를 저장합니다. 인덱싱되지 않았고 기록된 세대와 다른 CID를 가진 루트의 적용이 성공하면 저장된 세대 아티팩트를 삭제합니다.
10. 선택된 전체 동기화 루프가 성공적으로 완료된 후, 누적된 신규 추가 또는 업데이트된 채보 경로를 라이브러리 아웃박스에 추가합니다(Spec 03 §2.8). 락 또는 I/O 실패 시 전달이 지연될 수 있습니다.

`mode`를 `full_install`에서 `index_only`로 변경(예: `config-set`)해도 아무것도 삭제되지 않습니다. 설치된 파일, 기존 핀과 MFS 링크, 기록된 `lastCid`는 명시적인 언핀이나 제거(§4.6, §2.7) 전까지 그대로 유지되며, 이후 동기화는 저장된 세대와 `pendingIndexCid`만 갱신합니다. `mode`를 다시 `full_install`로 변경하면 다음 동기화가 단계 8과 같이 설치된 파일과 세대 간의 차분을 계획합니다.

### 1.9 Stat-Cache 힌트

`compute`는 캐시된 파일 통계 맵(§3.6)을 선택적으로 받습니다. 힌트는 변경되지 않은 파일을 건너뛰는 데에만 사용할 수 있습니다(MAY). 덮어쓰기, 백업 또는 삭제를 승인해서는 안 됩니다(MUST NOT). 경로는 **다음 조건이 모두 충족될 때만** 해싱 없이 건너뜁니다: 정확한 경로에 대한 캐시 항목 존재; 로컬 파일이 일반 파일로 존재; 이전 레코드 항목이 `MANAGED`; 파일이 BGA가 아니거나 `include_bga`가 `true`; 캐시된 SHA-256이 기록된 SHA-256 및 H2 SHA-256과 모두 일치; 캐시된 크기가 H2 `fileSize` 및 현재 파일 크기와 일치; 현재 마지막 수정 시각(밀리초)이 캐시된 `mtimeMs`와 일치. 그 외에는 새로 계산한 SHA-256으로 §1.3의 전체 결정을 따릅니다. 자체 검증, 스테이징 검증 및 모든 파괴적 삭제는 캐시를 무시해야 합니다(MUST)(Spec 02 §5.2.2, §2.2).

---

## 2. 4단계 크래시 복구 WAL

### 2.1 저널 문서 (`<dataDir>/tx.journal`, v3)

```json
{
  "schemaVersion": 3,
  "stage": "BACKUP_OLD",
  "pending": "RECOVERY_PENDING",
  "ipfsRoot": "/abs/game/ipfs",
  "packageId": "sample-pack",
  "packageName": "Sample Pack",
  "targetCid": "bafy…",
  "backups": ["song/a.bms"],
  "createdTargets": ["song/new.ogg"],
  "prevRecord": { "id": "sample-pack", "…": "…" }
}
```

| 필드 | 의미 |
| --- | --- |
| `schemaVersion` | 정확한 정수. 작성자는 `3`을 기록해야 하며(MUST), 리더는 `2`와 `3`만 수락해야 합니다(MUST). |
| `stage` | `STAGING`, `BACKUP_OLD`, `MOVED_NEW`, `COMMITTED`, `ROLLED_BACK`. |
| `pending` | `stage = COMMITTED`이면 `CLEANUP_PENDING`, 그 외에는 `RECOVERY_PENDING`. 이후 쓰기가 실패해도 미완료 의무를 알 수 있도록 영속화됩니다. |
| `ipfsRoot` | 쓰기 시점의 절대 배치 루트. |
| `packageId` | 복구 및 생명주기 오버레이에 사용되는 상태 레코드 키. |
| `packageName` | 폴더 이름; 복구 시 재검증됩니다. |
| `targetCid` | 롤백 완료 저널에 유지되는 대상 콘텐츠 CID. |
| `backups` | 롤백 영역에 복사된 패키지 상대 경로 목록. |
| `createdTargets` | 이동 전에 대상이 존재하지 않았던 다운로드 파일의 패키지 상대 경로 목록. |
| `prevRecord` | 이전 패키지 레코드의 스냅샷, 없었으면 `null`. |

`backups`와 `createdTargets`의 항목은 패키지 상대 경로여야 합니다(MUST). `ipfsRoot`는 절대 경로이며 신뢰된 현재 루트와 대조됩니다. 복구는 저널의 절대 경로가 아니라 **현재** 신뢰된 `ipfsRoot`와 검증된 `packageName`으로부터 모든 절대 경로를 재구성해야 합니다(MUST): `packageDir = <ipfsRoot>/<packageName>`, `stagingDir = <ipfsRoot>/.staging-<packageName>`, 그리고 하위 디렉터리 `payload/`와 `rollback/`.

### 2.2 적용 단계

```mermaid
stateDiagram-v2
    [*] --> STAGING: journal written, staging wiped
    STAGING --> STAGING: fetch + verify into payload/
    STAGING --> [*]: StagingVerifier fails (staging and journal deleted)
    STAGING --> BACKUP_OLD: rollback copies and .orig copies taken
    BACKUP_OLD --> MOVED_NEW: journal written BEFORE any move
    MOVED_NEW --> COMMITTED: files moved, deletions done, pins reconciled, state saved
    COMMITTED --> [*]: staging deleted, INSTALLED, journal deleted
    STAGING --> ROLLED_BACK: recovery
    BACKUP_OLD --> ROLLED_BACK: recovery
    MOVED_NEW --> ROLLED_BACK: recovery
    ROLLED_BACK --> [*]: staging deleted, journal deleted
```

0. **사전 조건.** 기존 저널 복구; 취소 확인; `record.name`을 패키지 이름으로 검증; 심볼릭 링크 또는 리파스 포인트인 `ipfsRoot` 거부; 계획 크기 제한(§1.5) 적용; 기존 레코드를 `prevRecord`로 스냅샷.
1. **`STAGING`.** 저널을 기록한 뒤 `payload/`와 `rollback/`을 비우고 다시 생성합니다. 계획된 각 다운로드를 다음 조건으로 `payload/<path>`에 가져옵니다:
   - 상한: min(파일당 제한, 남은 패키지 예산);
   - 예상 크기: H2의 크기, 또는 H2에 크기와 해시가 모두 없을 때 `files/stat`의 크기;
   - 예상 SHA-256: H2에 알려진 경우 해당 값.
   불일치 시 적용을 실패시켜야 합니다(MUST). 그다음 `StagingVerifier`(Spec 03 §3.3)를 실행합니다. 실패 시 Client는 스테이징 트리**와 저널을 모두** 삭제하고 예외를 다시 던져 흔적을 남기지 않아야 합니다(MUST). 마지막으로 `createdTargets`를 계산합니다.
2. **`BACKUP_OLD`.** 대상이 기존 일반 파일인 모든 `DOWNLOAD_UPDATE`, `BACKUP_ORIG_AND_UPDATE`, `DELETE_MANAGED`에 대해:
   - `DELETE_MANAGED`와 `DOWNLOAD_UPDATE`의 경우 대상을 재해시하여 기록된 해시와 여전히 일치하지 않으면 중단(`Local file changed during staging`);
   - 대상을 `rollback/<path>`로 복사;
   - `BACKUP_ORIG_AND_UPDATE`의 경우 예약된 `.orig` 슬롯(§1.6)으로도 복사. 이러한 사용자 대면 `.orig` 복사본은 저널링되지 않습니다.
   그다음 `backups`와 `createdTargets`를 담아 `BACKUP_OLD` 상태로 저널을 기록합니다.
3. **`MOVED_NEW`.** 첫 번째 이동 **이전에** `MOVED_NEW` 상태로 저널을 기록합니다. 각 페이로드 파일을 대상으로 이동하고, 각 `DELETE_MANAGED` 대상을 삭제하며, 레코드를 재구축(`lifecycle = RECOVERY_PENDING`, `lastCid`, `includeBga`, `tracksExclusions = true`, `lastSyncEpochMs`, `files`, `chartHashIndex`)하고, 설정된 Kubo 핀 및 MFS 변경(§4.4)을 적용하며, `installRoot = ipfsRoot`를 설정하고 `state.json`을 저장합니다.
4. **`COMMITTED`.** `COMMITTED` 상태로 저널을 기록하고, 레코드를 `CLEANUP_PENDING`으로 저장한 뒤, 스테이징 트리를 삭제하고, 레코드를 `INSTALLED`로 저장한 다음, 저널을 삭제합니다.

**`PARTIAL_APPLY`.** `download`(Spec 03 §2.5.2 단계 3)가 설치하는 단일 곡 단위와 같은 세대의 부분집합은 부분집합 매니페스트로 동일한 단계를 사용하며 단계 3의 커밋 재구축만 다릅니다. 패키지의 stat 캐시가 먼저 무효화됩니다.

- 범위 밖의 기록된 파일과 그 `chartHashIndex` 항목은 그대로 유지됩니다. 부분집합의 항목만 추가 또는 업데이트됩니다. 레코드의 `files`는 비워지지 않습니다.
- `lastCid`는 공백이었을 때만 대상 CID로 설정됩니다. `includeBga`와 `tracksExclusions`는 값을 유지하며 기록된 정책은 변경되지 않습니다.
- `installedScope`는 **동일한 `lastCid` 세대에 대해** 이미 `FULL` 또는 `NON_BGA`인 경우가 아니면 `PARTIAL`이 됩니다(대상 CID가 `lastCid`와 다르면 `installedScope`는 `PARTIAL`로 내려갑니다).
- MFS는 절대 건드리지 않으며, 기존 핀도 해제하거나 교체하지 않습니다. 핀은 `policy.seeding`(§4.4)을 따르며 **세대에 걸쳐 누적됩니다**: `none`은 핀을 추가하지 않음; `installed_only`는 루트를 핀하지 않고 각 중간 디렉터리를 direct 핀(`recursive=false`)하고 설치된 곡 단위의 각 `MANAGED` 파일에 recursive 핀 `<targetCid>/<path>`를 추가하여 이전 세대에 기록된 핀과 병합하므로 레코드가 `<cid1>/<song1>`과 `<cid2>/<song2>` 핀을 동시에 보유할 수 있음; `full_pack`은 팩의 나머지를 핀하거나 다운로드하지 않고 경고 `Partial install skipped full_pack seeding and MFS`를 추가합니다. 전체 팩 시딩은 전체 `sync` 이후에만 수행됩니다.
- Spec 03 §3.3의 `StagingVerifier`는 여전히 `BACKUP_OLD` 이전에 실행되며, 복구(§2.3)는 동일합니다.

이후 동일한 패키지에 대한 전체 `sync`는 기록된 파일을 기준으로 계획을 계산해 누락된 파일만 설치하므로, 부분 설치가 전체 설치를 방해하지 않습니다.

취소는 협력적이며 지정된 경계(파일 작업 및 `COMMITTED`까지의 단계 전환)에서 확인됩니다. 마지막 적용 가능 체크포인트 이후에 도착한 취소는 여전히 커밋과 성공을 허용할 수 있습니다.

### 2.3 복구

**읽기 전용 시작.** GUI를 열거나 `initialize`를 처리할 때 저널을 재생해서는 안 됩니다(MUST NOT). `handleInitialize`는 `recoveryPending`을 보고하고 `tx.journal`이 존재하는 동안 대기 중인 `library/added` 드레인을 지연합니다. GUI는 복구 배너를 표시합니다. 전송을 시작하지 않고 `L0` 아래에서 명시적 로컬 복구를 수행하려면 `--cli recover`를 사용합니다. 손상된 저널은 아래의 별도 격리 절차가 필요합니다.

복구는 모든 동기화 전과 모든 적용 시작 시 실행되어야 합니다(MUST). 온디맨드 다운로드는 조회 전에 오프라인으로 복구하고 원격 힌트가 필요해 Kubo를 연 뒤 한 번 더 복구합니다. 구독 동기화는 적용 실패 후 즉시 복구를 시도하며, 온디맨드 적용 실패는 다음 복구를 위해 저널을 남겨둘 수 있습니다. 스테이징 검증기 실패는 명시적으로 정리를 시도합니다(§2.2 단계 1).

1. 저널 파일 없음 → 할 일 없음.
2. 아래 상태 로드 오버레이와 공유되는 단일 저널 검증기로 엄격하게 파싱합니다(스펙 인덱스 §5). `schemaVersion`은 반드시 **존재**해야 하고 **{2, 3}** 중 정확한 정수여야 하며(작성자는 `3` 기록), `stage`는 알려진 단계여야 하고 `packageName`은 패키지 이름 검증(Spec 01)을 통과하는 문자열이어야 합니다(MUST). 그렇지 않으면 오류(`Corrupt tx.journal: …`)로 거부하고 **파일시스템 변경을 전혀 수행하지 않습니다**. 누락되거나 지원되지 않는 `schemaVersion`은 두 경로 모두에서 거부됩니다.
3. 저널에 `ipfsRoot`가 있고 현재 `ipfsRoot`와 다르면 거부합니다(`Restore previous ipfs_root before journal recovery`).
4. 검증된 이름을 사용하여 설정된 `ipfsRoot` 아래에 패키지 및 스테이징 디렉터리가 포함되는지 검사합니다.
5. **`COMMITTED`:** 스테이징 트리 삭제, 레코드(있으면)를 `INSTALLED`로 설정 및 저장, 저널 삭제.
6. **`ROLLED_BACK`:** 스테이징 트리 삭제, 저널 삭제.
7. **`STAGING`, `BACKUP_OLD`, `MOVED_NEW`:**
   1. 어떤 파일 변경보다 먼저 `backups`와 `createdTargets` 필드가 배열로 디코딩되는 경우 항목을 검증합니다: 각 `backups` 항목은 `packageDir`과 `rollback/` 내부로 해석되는 문자열이어야 하고 롤백 복사본이 일반 파일로 존재해야 하며, 각 `createdTargets` 항목은 `packageDir` 내부로 해석되는 문자열이어야 합니다. 누락되었거나 배열이 아닌 값은 빈 배열로 취급합니다.
   2. 모든 `createdTargets` 경로를 삭제합니다.
   3. 재시도된 복구에도 원본이 남아 있도록 각 롤백 파일을 이동이 아닌 **복사**로 대상 위치에 되돌립니다(필요한 상위 디렉터리 생성).
   4. 파일 복원 후 공백이 아닌 `packageId`에 대해서만 `prevRecord`를 처리합니다: `null`이면 레코드 삭제; 객체이면 레코드를 교체하되, Kubo 핀 소유권은 로컬 트랜잭션과 독립적으로 변경되므로 `pinnedCid`와 `directPins`는 현재 값을 유지합니다. 존재하지만 객체가 아닌 `prevRecord`는 `null`로 취급해 레코드를 삭제합니다. 파일 복원 이후에 레코드 역직렬화가 실패할 수 있습니다. `state.json`을 저장합니다.
   5. 정리 도중 크래시가 발생해도 멱등하도록 롤백 데이터를 삭제하기 **전에** 저널을 `ROLLED_BACK`(빈 목록, `prevRecord: null`)으로 기록합니다.
   6. 스테이징 트리를 삭제한 다음 저널을 삭제합니다.
8. 어떤 단계라도 실패하면 복구를 재시도할 수 있도록 저널을 유지해야 합니다(MUST).

롤백은 저널링된 백업 대상을 복원하고 저널링된 신규 생성 다운로드 대상을 제거하며 레코드를 복원합니다. 사용자 대면 `.orig` 복사본과 새로 생성된 패키지 디렉터리는 제거 대상으로 저널링되지 않으므로 롤백 후에도 남아 있을 수 있습니다.

**커밋 전 원격 효과.** 핀 및 MFS 호출은 업데이트된 상태 저장과 `COMMITTED` 기록 이전인 `MOVED_NEW` 중에 실행됩니다. 실패 시 원격 변경 중 일부만 적용되거나 피어 레코드가 Kubo와 어긋날 수 있습니다. 로컬 롤백은 `kuboPeers`를 보존하며 이러한 원격 호출을 되돌릴 수 없습니다. `reconcile`은 기록된 소유권을 감사하고 핀이나 MFS를 수정하지 않고 관측 가능한 드리프트를 보고합니다. 기록되지 않은 효과는 노드에서 직접 점검합니다. 후속 동기화로 정책을 다시 적용할 수 있으며, 외부 MFS 항목은 운영자 결정이 필요합니다.

**생명주기 오버레이.** `State.load`가 `state.json`을 읽을 때 저널이 존재하면 저널의 `packageId` 레코드는 `CLEANUP_PENDING`(단계가 `COMMITTED` 또는 `ROLLED_BACK`일 때) 또는 `RECOVERY_PENDING`(그 외 단계)으로 표시되어야 하며(MUST), 필요 시 플레이스홀더 레코드를 생성합니다. 이 읽기 경로는 복구 단계 2와 동일한 검증(공유 파서 1개)을 적용하고 이를 통과하지 못한 저널에 대해 fail-closed합니다. 오버레이는 읽기 전용 작업에 의해 영속화되어서는 안 됩니다(MUST NOT)(§5.1).

**손상된 저널 격리.** 위 검증에 실패한 저널은 모든 동기화, 복구 및 오버레이 인식 상태 로드를 차단하며 자동으로 삭제되지 않습니다. 운영자 명령 `--cli journal-quarantine`(Spec 03 §5.3)이 유일한 복구 경로입니다. `L0`(§2.6) 아래에서 `tx.journal`을 다시 읽고, UTF-8 텍스트로 읽기 또는 단계 2의 검증이 실패한 **경우에만** 이름 변경으로 첫 번째 빈 이름 `tx.journal.corrupt-<epochMs>`로 이동해야 합니다(MUST). 누락되었거나 공백이거나 안전하지 않은 `packageName`은 단계 2에서 실패합니다. 루트 불일치나 포함 실패는 손상의 증거가 아닙니다. 이 명령은 유효한 저널(`Refusing to quarantine valid tx.journal`)과 존재하지 않거나 일반 파일이 아니거나 심볼릭 링크인 저널을 거부해야 하며(MUST), 읽기 중 발생한 I/O 오류는 손상의 증거가 아니므로 그대로 발생시킵니다. 격리는 어떤 레코드, 파일, 핀 또는 스테이징 트리도 변경하지 않으며, 다음 동기화가 계획을 다시 계산합니다.

### 2.4 정션 안전 트리 삭제(Junction-Safe Tree Deletion)

`deleteTree(dir)`은 `dir` 또는 순회 중 도달한 어떤 디렉터리라도 심볼릭 링크 또는 리파스 포인트(NTFS 정션 또는 마운트 지점)이면 거부해야 합니다(MUST). 링크를 따라가서는 안 됩니다(MUST NOT). 리프로 만난 심볼릭 링크 파일은 따라가지 않고 링크 해제(unlink)만 합니다. 각 파일 및 디렉터리 삭제는 §2.5의 백오프를 사용합니다.

### 2.5 내구성 쓰기 및 파일시스템 백오프

1. **원자적 내구성 쓰기**(`state.json`, `config.toml`, `tx.journal`, §3.6의 구독별 아티팩트, 그리고 퍼블리셔의 `chick-pkg-index.json` 및 `chick-pkg-sig.json`에 사용): 배타적으로 생성한 형제 파일 `<name>.tmp.<uuid>`에 기록하고, 데이터를 `fsync`한 뒤, 대상 위에 원자적으로 이름 변경(원자적 이동이 지원되지 않는 경우에만 교체형 비원자적 이동으로 폴백)하며, 임시 파일은 항상 제거합니다.
2. **NTFS 백오프:** 백오프 헬퍼를 거치는 작업(공유 위반, 스캐너나 인덱서의 일시적 락)은 `FileSystemException` 발생 시 **50, 100, 200, 400, 800 ms** 간격으로 재시도(총 6회 시도)하고, 마지막 오류를 발생시킵니다. 직접 append 이동(Spec 03 §4.3)과 v1 백업 복사는 이 헬퍼를 사용하지 않습니다.

### 2.6 데이터 락 (`L1` → `L0`)

두 개의 OS 파일 락이 영구 상태를 직렬화합니다. 항상 **`L1` → `L0`** 순서로 획득합니다.

| 계층 | 파일 | 보호 대상 |
| --- | --- | --- |
| `L1` (IPNS 락) | `<dataDir>/locks/ipns-<id>.lock` | 모든 프로세스에 걸쳐 IPNS ID당 하나의 `name/publish`. `<id>`는 `[A-Za-z0-9_-]{1,80}`와 일치하면 IPNS ID 그대로, 아니면 UTF-8 바이트의 소문자 16진수 SHA-256. 서로 다른 ID의 락은 서로 차단하지 않습니다. 락 파일은 영구적이며 삭제해서는 안 됩니다(MUST NOT). |
| `L0` (데이터 락) | `<dataDir>/chick-pkg.lock` | 핀 및 MFS 소유권 커밋을 포함해 `state.json`, `config.toml`, `tx.journal`의 짧은 영구 상태 읽기-수정-쓰기 구간. |

1. 모든 실행 모드(GUI, CLI, 데몬)의 모든 영구 상태 읽기-수정-쓰기 구간은 `L0`에 대한 배타적 OS 파일 락을 보유해야 합니다(MUST). 이 락은 재진입(re-entrant)을 지원하지 않습니다.
2. **백오프.** `L0` 획득은 폴링 사이에 취소를 확인하면서 최대 **2,000 ms** 동안 **25 ms**마다 폴링하고, 실패 시 `Another chick-pkg operation is already in progress in this JVM` 또는 `Another chick-pkg operation is already in progress (<lockFile>)` 오류를 발생시킵니다. 같은 JVM 내 보유자도 다른 프로세스와 동일하게 경합으로 취급됩니다. `download` 요청은 최종 실패를 `Data lock busy: another chick-pkg write still holds it after 2000 ms`로 보고합니다(Spec 03 §2.5.2 단계 1). 라이브러리 아웃박스 추가 및 드레인(Spec 03 §2.8)은 대기하지 않고 즉시 실패합니다. `chart.resolve`와 `--cli lookup`은 `L0`을 획득하지 않습니다(Spec 03 §2.10).
3. **프로세스 조정.** 채널을 열기 전에 JVM 내부에서 정규 락 경로를 예약합니다. 예약을 해제하기 전에 OS 락을 해제하고 채널을 닫습니다. 경합자가 두 번째 디스크립터를 닫으면 프로세스의 POSIX 락이 해제될 수 있기 때문입니다.
4. **짧은 구간.** `L0`은 장시간 락 프리 Kubo 작업(`reconcile` 감사(§5.2), 배포 업로드 및 `name/publish`(Spec 02 §6.3, 아래 §4.4)) 동안 보유해서는 안 됩니다(MUST NOT). `download`와 `pack.syncNow`는 현재 전송 및 핀 커밋 전체에서 `L0`을 보유하므로 데몬의 다운로드 워커에서 직렬 실행됩니다(Spec 03 §2.2). 이러한 전송 쓰기 외에 `L0` 안에서 허용되는 Kubo 호출은 짧은 제어 검사(`/api/v0/id`, `pin/ls`)와 소유권 레코드 및 Kubo 상태가 하나의 임계 구역에서 변경되도록 하는 핀·MFS 소유권 커밋(`pin/add`, `pin/rm`, `files/*`)뿐이며 각각 §4.1의 타임아웃으로 제한됩니다. ID 기반 언핀은 이러한 커밋에 해당하며 제어 데드라인이 실행 중인 보유자를 중단시키지 않도록 비동기 데몬 작업으로 실행됩니다(Spec 03 §2.9).
5. **`L1` 선획득 후 `L0`.** 배포는 먼저 `L1`을 획득하고 `L1`을 보유한 상태에서 짧은 커밋 동안만 `L0`을 획득합니다. `L1` 대기는 취소 가능하며 데드라인 없이 250 ms마다 폴링하므로, 동일한 IPNS ID를 배포하는 두 프로세스는 직렬화되고 서로 다른 ID는 병렬로 진행됩니다. `L0`을 보유한 스레드가 `L1`을 획득하려 하면 역순 데드락을 방지하기 위해 대기하지 않고 즉시 `IllegalStateException`(`Lock hierarchy violation`)으로 실패해야 합니다(MUST).

### 2.7 제거 가드(Removal Guards)

구독 제거(`removeSubscription`)는 다음을 수행해야 합니다(MUST):

1. `tx.journal`이 존재하는 동안 거부합니다.
2. 기존 레코드에 공백이 아닌 `lastCid` 또는 비어 있지 않은 `files`와 공백이 아닌 이름이 있을 때만 폴더를 삭제합니다. 공백이 아닌 `installRoot`는 현재 `ipfsRoot`와 일치해야 하며(MUST), 그렇지 않으면 경고와 함께 폴더 삭제를 건너뜁니다. 호출자의 예상 디렉터리 가드는 제공된 경우에만 적용됩니다: 해석된 폴더가 다르면 경고와 함께 건너뜁니다.
3. 포함된 하위 항목 검증(검증된 패키지 이름, `ipfsRoot` 탈출 금지, 심볼릭 링크/정션 금지, 실제 경로 포함)을 통해서만 폴더를 해석합니다.
4. 폴더가 어떤 `published.<id>.localDir`와 같거나 이를 포함하거나 이에 포함되면 폴더 삭제를 건너뛰어 구독 제거가 퍼블리셔의 소스 트리를 삭제하지 못하게 합니다. 겹침 비교는 실제 경로를 사용하며 해석 실패 시 정규화된 절대 경로로 폴백합니다. 패키지 삭제를 건너뛰면 스테이징 디렉터리 삭제도 건너뜁니다.
5. 호출자가 `releasePins = false`를 전달하지 않는 한 파일을 삭제하기 전에 레코드 소유자 키의 핀과 MFS를 해제합니다(§4.6). `releasePins`의 기본값은 `true`이며, `--cli remove --keep-pins`와 GUI 확인 체크박스가 이를 `false`로 설정합니다. `false`이면 Client는 Kubo에 접속하지 않습니다: Kubo 핀과 MFS 링크는 그대로 남고, 피어별 레코드 `kuboPeers.<peerId>.packages.<id>`는 고아로 유지되어 해당 CID를 계속 보호하며(§3.4) 나중에 ID로 해제할 수 있습니다(§4.6 항목 1). `true`이면 기록된 Kubo 상태가 존재할 때만 Kubo에 접속합니다. 이때 Kubo에 연결할 수 없으면 호출자가 명시적으로 오프라인 제거(`--allow-offline`)를 허용하지 않는 한 전용 오프라인 오류로 실패하며, 허용된 경우 경고와 함께 계속 진행합니다.
6. `deleteTree`로 폴더와 `.staging-<name>` 디렉터리(항목 4로 건너뛴 경우 제외)를 삭제하고, 구독의 인덱스·서명·stat 캐시 아티팩트(§3.6)를 삭제하며, 레코드(및 MFS 제거가 차단된 경우를 제외한 빈 피어별 레코드)를 제거하고, `config.toml`에서 구독을 제거한 뒤 `state.json`과 `config.toml`을 저장합니다.

---

## 3. 영구 상태 및 설정

### 3.1 `state.json` v2 문서

```json
{
  "schemaVersion": 2,
  "lastActivePeerId": "12D3KooW…",
  "keyExportPendingPeerId": "12D3KooW…",
  "lastReconciledEpochMs": 0,
  "packages": { "<id>": { "…": "PackageRecord" } },
  "published": { "<id>": { "…": "PublishedRecord" } },
  "kuboPeers": { "<peerId>": { "packages": { "<id>": "PeerPinRecord" }, "published": { "<id>": "PeerPinRecord" } } },
  "legacyUnattributed": { "<id>": { "pinnedCid": "", "directPins": [] } }
}
```

§2.5를 통해 보기 좋게 정렬(공백 2칸 들여쓰기, LF, 후행 개행)하여 기록됩니다. `keyExportPendingPeerId`는 공백이면 생략됩니다.

**`PackageRecord`** (`packages.<id>`): `id`; `origin`(`SUBSCRIPTION` | `ON_DEMAND`; `id`가 `cid-`로 시작할 때만 기본값 `ON_DEMAND`); `name`; `installRoot`(공백이면 생략); `address`; `lifecycle`; `trustedIpnsId`; `signedAtEpochMs`; `authenticatedPackageId`; `signedFilesDigest`(공백이면 생략; 마지막 검증된 서명의 `files_digest`로, 동일한 `signedAtEpochMs`의 서로 다른 두 릴리스를 감지하는 데 사용, Spec 02 §5.2); `keyScope`; `lastCid`; `installedScope`, `resolvedCid`, `resolvedAtEpochMs`, `stale`, `pendingIndexCid`(아래의 가산적 인덱스 동기화 필드); `directPins`; `pinnedCid`; `includeBga`; `tracksExclusions`; `lastSyncEpochMs`; `files`(`<relPath>` → `{sha256, fileSize, category, preserve, state}`); `chartHashIndex`(`sha256:<hex>` / `md5:<hex>` → relPath). 레코드 수준의 `pinnedCid`/`directPins`는 호환성 미러이며 피어별 레코드가 정본입니다.

다음 **가산적(additive)** `PackageRecord` 필드는 `schemaVersion`을 변경하지 않습니다. 작성자는 각 필드가 기본값일 때 생략하며, 리더는 누락된 필드를 기본값으로 취급해야 합니다(MUST). 이 필드들이 존재하기 전에 작성된 레코드는 기본값으로 로드됩니다.

| 필드 | 타입 | 기본값 | 의미 |
| --- | --- | --- | --- |
| `installedScope` | string | 생략 (`""`) | 마지막 적용이 설치한 범위: `FULL`(모든 파일, `include_bga = true`), `NON_BGA`(`include_bga = false`) 또는 `PARTIAL`(곡 단위 부분집합, §2.2). 리더는 그 외의 값을 무시해야 합니다(MUST). |
| `resolvedCid` | string | 생략 (`""`) | 가장 최근에 해석 및 검증된 세대의 루트 CID. `index_only` 모드나 업데이트 실패 후에는 `lastCid`보다 최신일 수 있습니다. |
| `resolvedAtEpochMs` | integer | 생략 (`0`) | 해당 해석 시각. 음수 값은 `0`으로 읽습니다. |
| `stale` | boolean | 생략 (`false`) | 해석 실패 후 기록된 세대가 유지되는 동안 `true`(§1.8 단계 2). 다음 성공적 해석 시 해제됩니다. |
| `pendingIndexCid` | string | 생략 (`""`) | `index_only` 동기화가 해석된 CID로 설정합니다. 설치된 파일보다 최신인 저장된 세대를 표시합니다. 전체 적용 시 지워집니다. |

**`PublishedRecord`** (`published.<id>`): `id`, `name`, `version`, `localDir`, `cid`, `ipnsId`(IPNS 위임 시 위임된 Tier 2 패키지 `k51…`, CID 전용 배포 시 `""`), `ipnsPublished`, `keyName`(오프라인 퍼블리셔 키의 표시 이름), `publishedAtEpochMs`, 그리고 리더가 선택 사항으로 취급해야 하고(MUST) 작성자가 공백이나 0일 때 생략하는 일곱 개의 가산적 필드: `keyId`(불변 퍼블리셔 키 ID; 구 레코드 읽기 시 `keyName`으로 기본값 설정), `signerIpnsId`(오프라인 퍼블리셔의 `k51…` 신원), `ipnsKeyId`(위임된 Tier 2 패키지 키의 불변 ID), `ipnsKeyName`(위임된 패키지 키의 Kubo 안전 `kuboKeyName`), `publishedFilesDigest`(업로드된 서명의 `files_digest`), `signedAtEpochMs`(해당 서명의 `signed_at_epoch_ms`, `0`이면 생략), `cidProfile`(CID 구성 방식 식별자, 현재 `kubo-v0-rawleaves-cidv1-1m`: CIDv1, raw leaves, 1 MiB 청커). 다이제스트, 타임스탬프 및 키 ID는 재배포 가드와 단조 증가 `signed_at` 규칙(Spec 02 §6.5, §6.6)에 사용됩니다. 이 필드들이 존재하기 전에 작성된 레코드는 빈 값 또는 0으로 로드됩니다. `ipnsPublished`는 레코드의 현재 `cid`가 IPNS에 게시되지 않은 동안 `false`입니다. `!ipnsPublished && !ipnsId.isBlank()`일 때 이 영구 마커가 유일한 IPNS 보류 상태이며(§4.4), 연결 가능한 reconcile은 이를 `IPNS_PENDING`으로 보고합니다(§5.1). CID 전용 레코드(`ipnsId = ""`)는 절대 `IPNS_PENDING`이 되지 않습니다.

**`PeerPinRecord`**: `pinnedCid`(루트 핀), `directPins`(핀된 IPFS 경로 목록; `installed_only`에서는 전체 설치 시 루트 CID, 중간 디렉터리 및 대상 파일 경로를 포함, §4.4), `resolvedPins`(핀된 경로 → 해석된 디렉터리 또는 파일 CID; 비어 있으면 생략; 루트-대-루트 매핑을 포함할 수 있음, MAY), `mfsPath`, `mfsCid`.

**`LegacyPinRecord`**: `pinnedCid`, `directPins`.

**`PackageLifecycle`**: `UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`. 보고되는 생명주기: 영속화된 `RECOVERY_PENDING`/`CLEANUP_PENDING`이 최우선; 비활성화된 구독은 `DISABLED`; 레코드가 없으면 `UNINSTALLED`; 구독 소스가 `lastCid`와 다른 리터럴 CID인 설치된 레코드는 `UPDATE_AVAILABLE`. 단, `installedScope`가 `PARTIAL`인 레코드는 예외입니다: 소스 CID가 기록된 `resolvedCid`와 일치하는 동안(`lastCid`가 비어 있을 때도) `UPDATE_AVAILABLE`이 아니라 `INSTALLED`로 보고되어, 현재 세대에서 설치한 곡 단위가 레코드를 `UPDATE_AVAILABLE`에 고정시키지 않습니다.

### 3.2 로드 및 검증

1. 파일이 없으면 빈 v2 상태입니다.
2. 엄격하게 파싱합니다. 역직렬화 전에 **JSON 트리**에서 `schemaVersion`을 검증합니다(스펙 인덱스 §4.2): 존재하면 **{1, 2}** 중 정확한 정수여야 하며(MUST), 없으면 `1`을 의미합니다. 그 외의 경우 쓰기 없이 fail-closed해야 합니다(MUST).
3. 버전 1(명시적 또는 암묵적) 문서에 여섯 개의 v2 전용 최상위 키(`lastActivePeerId`, `keyExportPendingPeerId`, `lastReconciledEpochMs`, `published`, `kuboPeers`, `legacyUnattributed`) 중 하나라도 포함되어 있으면 거부해야 합니다(MUST)(명시적 v1: `schemaVersion 1 cannot contain v2 fields`; 버전 없음: `missing schemaVersion with v2 fields`).
4. `packages`, `published`, `kuboPeers`(및 각 피어의 `packages`/`published`), `legacyUnattributed`는 존재하고 null이 아닐 때 각각 객체의 객체(object of objects)여야 하며(MUST), 그렇지 않으면 손상으로 거부합니다. 알 수 없는 `lifecycle` 또는 파일 `state` 열거형 값은 손상으로 거부해야 합니다(MUST).
5. **알 수 없는 최상위 키**(`schemaVersion`, `packages` 및 여섯 개의 v2 키 외의 모든 키)는 매 재기록마다 키와 디코딩된 값으로 보존되어야 합니다(MUST). JSON 서식과 숫자 어휘 표현은 보존되지 않습니다: 부호 있는 64비트 범위에 들어가는 정수 토큰은 정확히 유지되고, 그 외의 숫자 토큰은 유한 double로 변환되어 정밀도가 손실될 수 있습니다. `PackageRecord`, `PublishedRecord`, `PeerPinRecord` 객체 **내부**(`kuboPeers` 하위 포함)의 알 수 없는 키도 모든 로드 및 저장에서 동일한 방식으로 보존되어야 하므로(MUST), 최신 작성자의 가산적 필드(예: `"futureField": 1`)가 구 빌드의 재기록 후에도 유지됩니다. 알려진 키는 항상 같은 이름의 보존된 키보다 우선합니다. 다른 객체(`legacyUnattributed` 항목 및 `files` 항목) 내부의 알 수 없는 키는 보존되지 않습니다.

### 3.3 v1 → v2 마이그레이션

1. v1 문서를 로드할 때는 메모리 내에서만 마이그레이션합니다. 읽기 전용 작업은 이를 기록해서는 안 됩니다(MUST NOT).
2. `pinnedCid` 또는 `directPins`를 보유한 모든 v1 패키지 레코드는 `legacyUnattributed.<id>`로 격리되어야 합니다(MUST). 격리된 핀은 어떤 피어에도 귀속되지 않고 자동으로 해제되지 않으며 원시 언핀으로부터 자신의 CID를 계속 보호합니다(§4.5).
3. v1으로 로드된 문서를 처음 저장할 때 `state.json.v1.bak`이 존재하지 않으면 원본 파일을 먼저 그 위치로 복사해야 합니다(MUST). 기존 백업은 덮어써서는 안 됩니다(MUST NOT). 그런 다음 문서를 v2로 기록합니다.

### 3.4 핀 소유권 키

`OwnerKey(kind, id)` — `kind` ∈ {`SUBSCRIPTION`, `ON_DEMAND`, `PUBLISHED`}. `SUBSCRIPTION`과 `ON_DEMAND`는 `packages` 네임스페이스를 공유하고 `PUBLISHED`는 `published`를 사용합니다. 같은 `id`를 가진 구독과 배포는 서로 다른 소유자입니다.

소유권 조회(각각 질의하는 소유자 자신은 제외):

- **`isCidPinnedByOther(peer, owner, cid)`** — 알려진 피어의 경우: 해당 피어의 다른 레코드 중 `pinnedCid`가 `cid`와 같거나, `directPins`에 포함하거나, `resolvedPins` 값에 포함하는 레코드가 있는지, **또는 이를 보유한 `legacyUnattributed` 레코드가 있는지** 검사. 알 수 없는 피어의 경우: 레코드 수준 핀, `published.*.cid`, 모든 피어 및 모든 `legacyUnattributed` 레코드에 대해 동일한 검사를 수행. 두 형태 모두 `legacyUnattributed` 레코드가 보유한 CID에 대해 `true`를 반환해야 하므로(MUST), 관리되는 어떤 `replacePins` 경로도 명시적 운영자 동작 없이 v1에서 마이그레이션된 핀(§3.3)을 해제할 수 없습니다.
- **`isCidPinnedByAny(peer, cid)`** — 제외 없이 위와 동일. 알려진 PeerID의 경우 해당 피어의 소유권 레코드, 모든 `legacyUnattributed` 레코드 및 모든 `published.*.cid`를 검사하고, 알 수 없는 PeerID의 경우 패키지 미러와 모든 피어까지 추가로 검사합니다. 다른 알려진 피어에만 기록된 소유권은 현재 피어의 원시 언핀을 차단하지 않습니다.
- **`isMfsPathUsedByOther(peer, owner, path)`** — 해당 피어의 다른 레코드 중 동일한 경로 또는 세그먼트 경계 상위/하위 경로를 사용하는 레코드가 있는지 검사. 후행 슬래시는 무시합니다. `/sub/a`와 `/sub/ab`는 서로소입니다.

`resolvedPins`는 서로 다른 경로를 통해 공유되는 파일 및 디렉터리 CID를 보호합니다. 제거 전에 실제 CID를 새 집합, 이 피어의 다른 소유자, 그리고 `legacyUnattributed`와 비교합니다(§4.4). 해석되지 않은 경로는 절대 제거를 승인하지 않습니다.

**피어 범위 지정(Peer scoping).** 라이브 `id` 응답만이 `kuboPeers.<peerId>` 변경, 핀 제거 또는 MFS 쓰기를 승인합니다. 저장된 `lastActivePeerId`는 오프라인 표시와 피어 변경 감지를 지원합니다. 엔드포인트에 `id`가 없으면 모든 피어 레코드를 유지합니다. 피어 이력이 없는 전체 설치는 핀을 추가하고 이를 `legacyUnattributed` 아래에 격리할 수 있습니다. 부분 설치는 검증된 피어 없이는 시딩을 건너뜁니다.

**Kubo 핀 모델 및 운영 경계.**

1. Kubo는 노드당 하나의 핀 테이블을 유지하며 참조 카운팅을 하지 않습니다: CID는 핀되어 있거나 아니거나 둘 중 하나이며 테이블에는 누가 요청했는지 기록되지 않습니다. 따라서 Client는 핀이 자신에 의해 만들어졌는지, 다른 도구에 의해 만들어졌는지, 사용자에 의해 만들어졌는지 알 수 없으며 "외부" 소유자를 추론해서는 안 됩니다(MUST NOT). 소유권은 오직 이 섹션의 피어별 레코드로만 존재합니다. 어떤 레코드도 주장하지 않는 CID는 그대로 두며, 레코드(`legacyUnattributed` 포함)가 주장하는 CID는 다른 레코드가 계속 주장하는 한 절대 해제되지 않습니다.
2. 따라서 공유 핀을 제거할지 여부는 제거 또는 언핀 시(`releasePins`, §2.7; `unpin`, §4.6) 운영자가 내리는 선택입니다.
3. 하나의 Kubo 인스턴스는 정확히 하나의 `dataDir`에 의해 관리되어야 합니다(MUST). 동일한 Kubo 인스턴스를 관리하는 두 개의 데이터 디렉터리는 서로의 핀과 MFS 링크를 해제할 수 있으며 Client는 이 상황을 감지하지 못합니다.

**식별자 네임스페이스.** `SUBSCRIPTION`과 `ON_DEMAND` 소유자는 `packages` 네임스페이스를 공유하며, 온디맨드 ID는 `cid-` 뒤에 CID 앞 16문자가 붙는 형식입니다(Spec 03 §2.5.2 단계 5.2). 둘을 분리하기 위해:

1. 새 구독 `id`는 `cid-`(대소문자 무관)로 시작해서는 안 되며(MUST NOT), `/`, `\`, `..`, 앞뒤 공백, 제어 문자가 없는 단일 안전 경로 세그먼트이자 유효한 패키지 이름이어야 합니다(MUST)(`Invalid or reserved subscription ID`). 이 규칙은 아직 설정에 없는 `id`에 적용되며 기존 레거시 ID는 이름이 변경되지 않습니다.
2. `cid-<16>` ID 아래에서 레코드를 발견한 온디맨드 다운로드는 해당 레코드가 `origin = ON_DEMAND`이고 기록된 `lastCid`(공백이 아닐 때)가 전체 해석된 CID와 같지 않은 한 fail-closed해야 합니다(MUST)(`On-demand package ID collision`). 설정된 구독이 대소문자 무시 기준으로 동일한 ID를 가진 경우에도 동일하게 실패합니다. 기존 레코드나 폴더를 절대 덮어쓰지 않습니다.

### 3.5 `config.toml`

```toml
[kubo]
rpc_url = ""                             # blank = auto-detect loopback node
auth_token_env = ""                      # environment variable NAME (e.g. "CHICK_PKG_KUBO_TOKEN"); blank = no environment-based authentication; the secret is never stored

[policy]
gateway_fallback = false                 # reserved, no effect
debug_log = false
seeding = "none"                         # none | installed_only | full_pack
include_bga = true
preserve_orig = true
ipfs_root = "ipfs"

[[subscriptions]]
id = "sample-pack"
name = "Sample Pack"
source = "_dnslink.pack.example.org"
enabled = true
source_kind = "subscription"             # snapshot | subscription (default inferred from source: a literal CID is snapshot)
mode = "full_install"                    # full_install | index_only
```

**검증** (fail closed, 정확한 TOML 타입, 기본값은 위 참조):

1. 문서는 TOML v1.0으로 파싱되어야 합니다(MUST). 파싱 오류가 있으면 로드**와** 재기록을 모두 거부합니다.
2. `kubo`, `policy`는 존재할 때 테이블이어야 하고 `subscriptions`는 테이블 배열이어야 합니다(MUST). 알려진 각 키는 문서화된 타입을 가져야 합니다(MUST).
3. `rpc_url`은 공백이 아닐 때 호스트가 있고 user-info가 없는 `http`/`https` URL이어야 합니다(MUST). 공백 값은 자동 탐지를 선택하고 루프백 전용 노드를 강제합니다(§4.1).
4. `auth_token_env`의 기본값은 `""`(환경 변수 기반 인증 없음)이며 `CHICK_PKG_KUBO_TOKEN`은 예시 이름일 뿐입니다. 공백이 아닐 때는 `[A-Za-z_][A-Za-z0-9_]{0,127}`와 일치해야 하며(MUST), 해당 변수의 값이 없거나 공백이면 Kubo 열기가 실패합니다. 실수로 붙여 넣은 비밀일 수 있으므로 오류에 변수 값을 에코해서는 안 됩니다(MUST NOT).
5. `seeding`은 `none`, `installed_only`, `full_pack` 중 하나여야 합니다(MUST).
6. 각 구독은 공백이 아닌 `id`와 `source`를 가져야 합니다(MUST). `id` 값은 고유해야 하고 `name` 값(기본값: `id`)은 대소문자를 무시하고 고유하며 유효한 패키지 이름(Spec 01)이어야 합니다(MUST). `enabled`의 기본값은 `true`입니다. `source_kind`는 `snapshot` 또는 `subscription`이어야 하고(MUST), `mode`는 `full_install` 또는 `index_only`여야 합니다(MUST). 그 외의 값이나 문자열이 아닌 값은 `Invalid source_kind or mode for <id>` 오류로 실패합니다. 누락된 `source_kind`는 `source`에서 추론하며(리터럴 CID는 `snapshot`, 그 외 모든 주소는 `subscription`), 누락된 `mode`는 `full_install`입니다. 구독 `id` 값은 대소문자를 무시하고 고유합니다. `config-get`은 항상 두 필드를 모두 방출하며, `config-set`은 다른 관리 키들과 함께 이를 기록합니다(Spec 03 §5.4). 읽기 시에는 저장된 조회 키의 과거 트리밍을 포함해 레거시 ID를 보존합니다. 새 ID는 트리밍 전에 검증합니다. 안전하지 않은 레거시 ID는 로컬 검사, WAL 복구 및 명시적 레코드 제거를 허용하며 안전하지 않은 아티팩트 경로와 원격 변경은 건너뜁니다.

**레이아웃 보존 쓰기.** 모든 쓰기는 Spec 03 §5.4의 관리 섹션 병합을 거치며 TomlJ `Keep.LAYOUT` 의미론으로 직렬화됩니다: 주석, 빈 줄, 키 순서, 알 수 없는 키 및 테이블, 파일의 줄바꿈 스타일(기존 파일에 CRLF가 있으면 CRLF)이 보존되어야 합니다(MUST). 출력은 원자적 내구성 쓰기 전에 다시 파싱 및 디코딩하여 요청된 설정과 동일한지 검증해야 합니다(MUST).

**복구 중 저장.** `L0` 아래에서 `saveLocked`는 설정을 쓰기 전에 활성 `tx.journal`을 검증하며 저널이 존재하는 동안 변경된 `ipfs_root`를 거부해야 합니다(MUST). 먼저 원래 루트에서 트랜잭션을 복구하거나 손상된 저널을 격리해야 합니다. 허용된 편집의 경우 `config.toml`을 기록하고 원시 `State.loadSnapshot` 결과로부터 구독 생명주기를 갱신합니다. 저널 뷰의 합성 레코드나 `RECOVERY_PENDING` / `CLEANUP_PENDING` 오버레이는 절대 영속화하지 않습니다. 설정 교체와 상태 교체는 별도의 쓰기입니다.

*레거시:* `config.toml`이 없을 때는 TOML 이전의 `config.json`을 폴백으로 읽습니다(기록하지 않음).

### 3.6 구독별 아티팩트

인덱싱된 루트를 해석한 각 구독에 대해 Client는 `<dataDir>` 아래에 세 개의 아티팩트를 보관합니다. `<id>`는 구독 ID와 동일한 유효한 패키지 이름이어야 하며(MUST), 각 디렉터리는 링크가 아닌 `<dataDir>`의 포함된 하위 항목이어야 합니다(MUST). 심볼릭 링크 또는 비일반 파일 아티팩트 경로는 거부됩니다. 세 아티팩트 중 어느 것도 `<ipfsRoot>/<name>/` 내부에 놓이지 않으므로 설치 폴더에는 페이로드 파일만 보관됩니다.

`ipns://<package-k51>` 구독의 경우 `verifyOffline`(Spec 02 §5.2.2)은 저장된 `signatures/<id>.json`을 기록된 오프라인 퍼블리셔 서명자(`rec.trustedIpnsId` / `stored.signerIpnsId`)와 설정된 위임 패키지 포인터(`envelope.delegated_ipns == <package-k51>`) **모두**에 대해 검증합니다.

**키스토어 레이아웃(`<dataDir>/keys/`).** 로컬 암호화 프로필은 키당 두 파일 쌍으로 저장됩니다: `<keyId>.meta.json`(공개 프로필 메타데이터 전용 — 비밀을 건드리지 않고 목록 조회 및 reconcile이 읽음)과 `<keyId>.json`(`private_key_pkcs8`을 포함하는 비밀 레코드, Spec 02 §2.1에 따라 소유자 전용 권한으로 생성).

| 아티팩트 | 내용 | 작성 주체 |
| --- | --- | --- |
| `indexes/<id>.json` | 검증된 세대 레코드: `id`, `rootCid`, `resolvedAtEpochMs`, `signed`, `stale`, `signerIpnsId`, `signedAtEpochMs`, `signedFilesDigest`, 그리고 `index`(파싱된 `chick-pkg-index.json`, [Spec 01 §6](./01-package-format-spec.md#6-파생-패키지-인덱스--chick-pkg-indexjson), `toml` 포함). 리더는 이 멤버 중 하나라도 없거나 `id`가 파일 이름과 다른 레코드를 거부해야 합니다(MUST). | 검증 후 Sync. `markStale`은 `stale`만 재기록. |
| `signatures/<id>.json` | 동일 세대의 원시 `chick-pkg-sig.json` 텍스트(바이트 단위 동일). 서명되지 않은 세대(`signed: false`)에서는 부재. | 인덱스와 함께 Sync. |
| `cache/<id>.json` | 휘발성 stat 캐시: `rootCid`, `signedFilesDigest`, `ipfsRoot`, `entries`(`<relPath>` → `{size, mtimeMs, sha256}`). | 인덱싱된 적용 성공 후 Sync. |

**세대 교체(Generation swap).** 작성자는 먼저 stat 캐시를 무효화한 다음 `signatures/<id>.json`을 기록(또는 서명되지 않은 세대이면 삭제)하고, 마지막으로 `indexes/<id>.json`을 기록해야 하며(MUST), 각각 §2.5의 원자적 내구성 쓰기를 사용합니다. 인덱스 쓰기가 실패하면 이전 서명을 복원해야 합니다(MUST). 두 교체 사이에 크래시가 발생하면 `signedFilesDigest`와 서명의 `files_digest`가 다른 쌍이 남습니다. 이 쌍은 감지 가능하며 `verify-offline`에서 `INCOMPLETE`로 보고됩니다(Spec 02 §5.2.2). 서명된 세대는 서명과 함께, 서명되지 않은 세대는 서명 없이 기록되어야 합니다(MUST)(`Incomplete generation`). 세대의 작성자와 리더는 데이터 락을 공유하지만, `chart.resolve`는 락 없이 읽으며 `tx.journal`을 재확인함으로써 찢어진 쌍을 허용합니다(Spec 03 §2.10).

**Stat 캐시.** 캐시는 `ThreeWayDiff`(§1.9)의 가속 힌트일 뿐 그 외의 용도가 아닙니다. `rootCid`, `signedFilesDigest`, `ipfsRoot`가 현재 동기화 값과 일치하고 모든 항목이 올바른 형식일 때만 로드됩니다. 형식이 잘못되었거나 불일치하는 캐시는 오류 없이 빈 것으로 취급하며, 캐시 저장은 어떤 작업도 실패시키지 않습니다. 자체 검증, 스테이징 검증 또는 파괴적 삭제에서는 캐시를 참조해서는 안 됩니다(MUST NOT). Client는 다음 중 하나가 발생할 때 캐시를 무효화(삭제)해야 합니다(MUST): 세대가 교체 또는 삭제될 때, WAL 적용이 시작되거나 저널 복구가 패키지를 처리할 때, 패키지가 제거되거나 소스 변환으로 초기화될 때, 또는 `ipfs_root`가 변경될 때(`ipfsRoot`가 다른 캐시는 무시되고 교체됨). 저장되는 항목은 기록된 크기와 함께 존재하는 `MANAGED` 파일만 포함합니다.

구독 제거와 리셋 변환(Spec 02 §5.2.1)은 세 아티팩트를 모두 삭제합니다. 오프라인 폴백(§1.8 단계 2)은 인덱스의 `stale` 플래그만 다시 씁니다.

---

## 4. Kubo HTTP RPC 전송 및 핀/MFS 소유권

### 4.1 전송(Transport)

1. 모든 호출은 `<endpoint>/api/v0/<command>`로의 HTTP `POST`여야 합니다(MUST). 엔드포인트 경로 접두사는 보존되고 쿼리 인자는 URL 인코딩됩니다. 리다이렉트는 따라가서는 안 됩니다(MUST NOT).
2. 토큰이 설정된 경우 `Authorization: Bearer <token>`으로 전송됩니다. Client는 비-루프백 호스트로 평문 `http`를 통해 베어러 토큰을 전송하는 것을 거부해야 합니다(MUST).
3. `rpc_url`이 공백일 때의 **엔드포인트 탐지** (처음 사용 가능한 항목 우선):
   1. `$IPFS_PATH/api`;
   2. `<user.home>/.ipfs/api`;
   3. 위 두 파일 모두 엔드포인트를 제공하지 못한 경우에만 `/api`;
   4. `http://127.0.0.1:5001`.

   `api` 파일은 멀티어드레스 `/ip4|ip6|dns4|dns6|dns/<host>/tcp/<port>[/http]` 또는 `127.0.0.1:<port>`를 포함해야 합니다(MUST). 호스트가 루프백 리터럴(또는 DNS 형식의 경우 `localhost`)이 아닌 항목은 무시해야 합니다(MUST). 자동 탐지된 엔드포인트는 루프백으로 제한됩니다.
4. **개인 키 내보내기**(`key/import`)는 루프백 엔드포인트 또는 베어러 토큰이 있는 `https` 엔드포인트만을 대상으로 해야 합니다(MUST). 또한 엔드포인트가 원격이거나, PeerID를 알 수 없거나, PeerID가 `lastActivePeerId`와 다르거나 `keyExportPendingPeerId`와 같을 때 피어 확인을 요구합니다(Spec 02).
5. **타임아웃:** 연결 3초; 제어 호출 10초; `name/resolve`, `ls`, `pin/add` 30초; `name/publish` 5분; `add` 24시간. 스트리밍 응답(`cat`, `add`)은 수신 청크 간 **유휴 워치독 30초**(기본 500 ms 간격 폴링)를 사용하고 64 KiB 버퍼로 읽으며, 응답 헤더는 호출 타임아웃 + 1초 이내에 도착해야 합니다. 스트리밍 HTTP 오류 본문은 최대 512바이트만 유지합니다.
6. **스트림 무결성:** 비어 있지 않은 `X-Stream-Error` 헤더, `Content-Length` 불일치, 예상 크기 불일치, 예상 SHA-256 불일치, 또는 바이트 상한 초과는 전송을 실패시키고 부분 파일을 삭제해야 합니다(MUST). 완료된 파일은 `fsync`됩니다.
7. **CID 문법:** `Qm[1-9A-HJ-NP-Za-km-z]{44}`(CIDv0) 또는 `b[a-z2-7]{50,100}`(base32 CIDv1).
8. **피어 신원:** `id`가 HTTP 404, 405 또는 501을 반환하면 "PeerID unknown"을 의미하고, 그 외의 실패는 오류입니다.
9. **상태(Health):** `version`이 성공하고 `diag/healthy`가 200을 반환하며 본문이 `false`가 아니고(공백 제거 후 대소문자 무시 비교), 본문이 `{`로 시작할 때 `Healthy`/`healthy`가 `false`가 아닌 경우에만 `ONLINE`입니다(JSON 상태 플래그는 이러한 본문에 대해서만 검사). HTTP 예외와 `IllegalArgumentException`은 `DEGRADED`를 생성합니다. `version`의 `Version` 누락이나 잘못된 JSON을 포함한 기타 `IOException` 실패는 `OFFLINE`을 생성합니다.

| 명령 | 사용 파라미터 |
| --- | --- |
| `version`, `diag/healthy`, `id`, `key/list` | — |
| `name/resolve` | `arg=/ipns/<name>`, 수동 검사 시 `nocache=true` (선행 `_dnslink.`는 먼저 제거; 응답 `Path`는 CID로 파싱되어야 함(MUST), Spec 03 §2.5.2 단계 5.1) |
| `name/publish` | `arg=/ipfs/<cid>`, `key`, `lifetime` |
| `ls` | `arg`, `size=false`, `resolve-type=false`(최상위, 인덱싱 동기화 포함, 알 수 없는 타입 메타데이터에는 표적 UnixFS `files/stat` 사용) 또는 `true`(트리 순회) |
| `cat` | `arg=<cid>` 또는 `arg=<cid>/<path>` |
| `files/stat` | `arg=<mfs path>` 또는 `/ipfs/<cid>/<path>` |
| `files/mkdir` | `arg`, `parents=true` |
| `files/cp` | `arg=/ipfs/<cid>`, `arg=<mfs path>` |
| `files/rm` | `arg`, `recursive=true` |
| `pin/add` | `arg`, `recursive=<bool>` |
| `pin/rm` | `arg`, `recursive=<bool>` |
| `pin/ls` | `type=recursive\|all`, 0개 이상의 `arg` (명시적 핀 목록 조회는 `arg` 없이 `type=all` 사용) |
| `add` | `wrap-with-directory=true`, `cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`, `pin=<bool>` |
| `key/import` | `arg=<name>`, `format=pem-pkcs8-cleartext` (multipart) |
| `key/rm` | `arg` |

### 4.2 단일 스트림 디렉터리 업로드

배포는 단일 스트리밍 소스(`MultipartDirectoryStream`)가 생성하는 하나의 `multipart/form-data` 요청 본문으로 전체 디렉터리를 업로드합니다:

1. 경계(boundary) `chickpkg-<uuid>`. 각 파트: `--<boundary>\r\nContent-Disposition: form-data; name="file"; filename="<path>"\r\nContent-Type: application/octet-stream\r\n\r\n<bytes>\r\n`, 종료 `--<boundary>--\r\n`.
2. `<path>`는 패키지 상대 경로이며 `/`는 리터럴 유지, 공백은 `%20`, `*`는 `%2A`, `~`는 리터럴로 URL 인코딩합니다.
3. 한 번에 정확히 하나의 파일만 열립니다. 각 경로는 열릴 때 포함된 비-심볼릭 링크 일반 파일인지 재검증됩니다. 스트림은 작은 파일들이 큰 읽기로 병합되도록 **256 KiB** 버퍼로 감싸지며, Kubo는 콘텐츠를 **1 MiB** 블록으로 청킹합니다(`chunker=size-1048576`).
4. 취소 시 스트림과 열린 파일을 즉시 닫습니다.
5. NDJSON `add` 응답을 줄 단위로 파싱합니다(각 줄 ≤ 1 MiB). 루트 CID는 `Name`이 비어 있는 항목의 `Hash`입니다.
6. 스트리밍하는 동안 소스는 각 파일의 모든 바이트를 SHA-256 컨텍스트에 공급하고 길이를 셉니다. 파일의 마지막 바이트를 읽으면 해당 파트의 `<path>` 아래에 다이제스트와 길이를 기록합니다. 이 파일별 다이제스트와 크기는 루트 CID와 함께 호출자에게 반환됩니다. 업로드는 종료 경계가 큐에 들어간 후에만 완료되므로, 조기 종료된 스트림은 결과 없이 `Incomplete directory upload`를 발생시킵니다. 퍼블리셔는 무언가를 커밋하기 전에 기록된 값을 스캔된 인덱스 및 서명 텍스트와 비교합니다(Spec 02 §6.3).

### 4.3 배치 핀 검증

`findMissingPins(targets, recursiveOnly)`:

1. 단일 대상은 하나의 `pin/ls?arg=<t>&type=<type>`으로 확인합니다.
2. 그 외에는 완전 인코딩된 `/api/v0/pin/ls?type=…` 경로 및 쿼리가 최대 **64**개의 `arg`와 최대 **6,000**자(항상 최소 1개의 `arg`)가 되도록 청크로 나누어 `type=recursive`(recursive 전용) 또는 `type=all`로 전송합니다.
3. 비어 있지 않은 `Keys`를 포함한 200 응답은 전체 청크를 존재함으로 표시합니다. 빈 `Keys`의 200, 본문에 `not pinned`를 포함한 500, 또는 400은 해당 청크에 대해서만 대상별 폴백을 트리거합니다. 그 외의 상태는 오류입니다.
4. Reconcile은 필터 없는 `pin/ls`를 발행해서는 안 됩니다(MUST NOT). 명시적인 `ipfs.pinControl` `list` 동작(Spec 03 §2.9)만 이를 수행합니다.

**`PinKind`** (`pin/ls?type=all&arg=<t>` 기준): recursive 항목이 하나라도 있으면 `RECURSIVE`; 아니면 `DIRECT`; 아니면 `INDIRECT`; 인식할 수 없는 타입의 항목이 있으면 `UNKNOWN`; 항목이 없거나 Kubo가 `not pinned`로 응답하면 `ABSENT`.

### 4.4 시딩 정책 및 핀 교체

`policy.seeding`은 모든 구독 및 온디맨드 적용의 목표 핀을 결정합니다:

| 정책 | 루트 핀 | Direct 핀 | MFS 링크 |
| --- | --- | --- | --- |
| `none` (기본값) | 없음 | 없음 | 제거됨 (CID 가드 적용) |
| `installed_only` | `recursive=false`로 `<cid>` | 각 중간 디렉터리를 `recursive=false`로, 각 대상 `MANAGED` 파일을 `recursive=true`로 핀. | 제외된 BGA가 유지되지 않도록 링크 제거. |
| `full_pack` | `recursive=true`로 `<cid>` | 없음 | `/chick-pkg/sub/<id>` (구독) 또는 `/chick-pkg/ondemand/<id>` (온디맨드). `include_bga = false`이면 경고 방출. |

이 표는 전체 적용을 설명합니다. `index_only` 구독은 이를 적용하지 않으며 모든 정책에서 핀 0개와 MFS 링크 0개를 생성합니다(§1.8 단계 7). `PARTIAL_APPLY`는 §2.2를 따릅니다: `installed_only`는 MFS 링크 0개로 루트를 핀하지 않고 중간 디렉터리 및 파일 핀을 누적하며, `none`은 아무것도 추가하지 않고, `full_pack`은 경고와 함께 건너뜁니다.

Direct 핀은 지정된 디렉터리 블록만 보호합니다. 내부 UnixFS HAMT 샤드의 유지는 보장하지 않습니다. GC 이후 부분 설치는 루트 기반 경로 탐색을 잃을 수 있습니다. 저장된 CID를 통해 루트를 다시 로드하지 않고도 검증 및 해제가 가능합니다. 해석되지 않은 경로의 복구에는 프로바이더가 필요할 수 있습니다.

배포(publication)는 `OwnerKind.PUBLISHED`를 사용합니다. 업로드된 루트는 recursive로 핀되고 `/chick-pkg/pub/<id>`에 링크됩니다. 배포 시 시딩과 MFS를 비활성화(`--no-mfs`)하면 핀과 링크를 모두 건너뛰고 해당 배포의 이전 핀과 링크를 해제합니다. 정리 및 MFS 드리프트 조건은 경고를 생성하지만 배포는 계속 진행됩니다. 배포는 두 단계로 실행됩니다(§2.6):

1. **1단계: 업로드 및 커밋.** 서명, `pin=false` 업로드(실패하거나 취소된 업로드가 핀을 남기지 않도록) 및 검증(Spec 02 §6.3)은 락 없이 실행됩니다. 시딩이 유지될 때(기본값)는 PeerID가 알려져 있어야 하며(MUST), 그렇지 않으면 `Cannot identify Kubo peer for pin ownership`으로 실패합니다. 이 검사는 업로드가 시작되기 **전에** 수행되므로 긴 업로드가 끝난 뒤에 이 이유로 실패하지 않습니다. 그다음 퍼블리셔는 `L0`을 획득하고 그 짧은 임계 구역 안에서 상태를 다시 읽고, 재배포 가드(Spec 02 §6.6)를 적용하고, recursive 루트 핀을 추가하고, 동일 배포의 이전 루트 핀을 해제하고, MFS 링크를 생성 또는 업데이트하며, `ipnsPublished = false`로 `state.json`을 저장합니다. 실패한 단계는 롤백(이전 핀과 링크 복원, 이번 시도에서 새로 만든 핀 제거)되며 실패가 전파됩니다. CID는 이 구간이 끝난 후에만 커밋된 것으로 보고됩니다.
2. **2단계: IPNS.** 위임된 Tier 2 `package` 키(`ipnsKey.ipnsId()`, `ipnsKey.kuboKeyName()`)를 사용하여 퍼블리셔는 패키지 IPNS ID에 대한 `L1`을 획득하고, 짧은 `L0` 구간에서 저장된 배포가 여전히 게시 중인 CID와 위임 IPNS 키를 보유하고 있는지 확인한 뒤, **`L0` 밖에서** 키 확인, 필요한 `package` 키 가져오기(오프라인 `publisher` 키는 절대 가져오지 않음), `name/publish`를 수행합니다. 이후 `L0`을 한 번 더 획득하여 저장된 배포가 여전히 동일한 CID와 위임 키를 보유한 경우에만 `ipnsPublished = true`를 기록합니다. `name/publish` 도중에 더 최신 CID가 커밋되었다면 이전 시도는 최신 레코드를 게시됨으로 표시해서는 안 되며(MUST NOT), 레코드를 변경하지 않고 경고 `IPNS_STALE`을 방출합니다. 실패 시 `ipnsPublished = false`로 남고 커밋된 CID·핀·MFS 링크는 유지되며 나중에 `publishIpnsOnly`로 배포를 완료할 수 있습니다(Spec 02 §6.3).

**MFS 교체 복구.** 기존 항목이 이미 제거된 뒤(예: `files/rm` 성공 후 `files/cp` 실패) 기존 배포 링크 교체가 실패한 경우, 보상 동작은 메모리 내 값에 의존해서는 안 됩니다(MUST NOT). `files/stat`으로 실제 경로를 조회하여 경로가 부재하거나 이번 시도의 CID를 보유할 때만 이전 링크를 복원합니다. 경로가 다른 CID를 보유하고 있으면 그 항목을 보존하고 이전 링크를 복원할 수 없었음을 경고로 보고합니다.

**`replacePins(owner, record, root, direct)`** 는 다음을 수행해야 합니다(MUST):

1. obsolete = 이전 `directPins` ∪ {이전 `pinnedCid`}를 계산합니다.
2. **다운그레이드** (동일 루트에서 `full_pack` → `installed_only`): 두 호출 사이에 어떤 채보도 보호 없이 방치되지 않도록 recursive 루트 핀을 제거하기 **전에** 새 direct 경로 핀(단계 3)을 먼저 추가해야 합니다(`pin/add` 후 `pin/rm`)(MUST). 그다음 루트가 다른 소유자와 공유되지 않고 현재 종류가 `RECURSIVE` 또는 `UNKNOWN`일 때만 recursive 핀을 제거하고 루트를 `recursive=false`로 핀합니다.
3. `installed_only`의 경우 목표 항목의 부모에서 디렉터리 경로를 한 번 분류합니다. 디렉터리는 direct로, 파일은 recursive로 핀합니다. 전체 설치 루트는 한 번 핀합니다. 이미 recursive로 핀되어 있으면 그 커버리지를 유지합니다. `pin/add`(`Pins[]`), 동일한 불변 경로의 이전 매핑, 또는 표적 `pin/ls`(`Keys`)의 단일 CID 키(recursive 충돌 이후 포함)에서 실제 CID를 저장합니다.
4. obsolete 경로는 가장 깊은 것부터 처리합니다. `pin/rm` 전에 실제 CID를 해석합니다. 해석되지 않은 CID 또는 `UNKNOWN` 핀 종류에 대해서는 제거를 보류하고 경고와 함께 추적을 유지합니다. 활성 상태이거나 공유된 경로 또는 CID는 건너뜁니다(§3.4). 실제 종류에 따라 CID로 제거합니다(`RECURSIVE`는 `recursive=true`, `DIRECT`는 `false`). `ABSENT`와 `INDIRECT`는 제거가 필요 없습니다.
5. 새 `pinnedCid`, `directPins`, `resolvedPins`를 저장합니다. 호출자는 이를 패키지 레코드에 미러링하고 `lastActivePeerId`가 공백이었을 때만 설정합니다.

### 4.5 MFS CID 가드

Client 소유의 모든 MFS 항목은 `/chick-pkg/{sub,pub,ondemand}/<id>` 아래에 위치합니다. MFS 경로는 절대 경로여야 하며 `\`, `//`, U+0020 미만 문자, `.`/`..` 세그먼트를 포함해서는 안 됩니다(MUST)(이 검사가 모든 유니코드 제어 문자를 포괄하지는 않음). 후행 `/`는 제거되며 `/` 자체는 절대 링크하거나 제거하지 않습니다. HTTP 404 또는 본문에 `does not exist`나 `not found`가 포함된 HTTP 500은 항목이 "없음"을 의미합니다.

**링크** (`safeMfsLink(path, expectedPrev, newCid)`):

1. 이 피어의 다른 소유자가 동일한 경로, 상위 경로 또는 하위 경로를 사용 중이면 거부하고 기존 추적을 보존합니다.
2. 경로에 `files/stat`을 호출합니다. `newCid`도 아니고 이 소유자가 기록한 CID(`expectedPrev`)도 아닌 CID로 존재하면 거부합니다: 기존 추적을 유지하거나 빈 `mfsCid`와 함께 새 `mfsPath`를 기록하고 `DRIFT_MFS` 경고를 방출합니다. 외부 콘텐츠는 절대 덮어쓰지 않습니다.
3. 그 외(`mfsLinkPathChecked`): 이미 `newCid`와 같으면 아무것도 하지 않습니다. 그렇지 않으면 부모에 `files/mkdir parents=true`를 호출하고, 방금 관측한 CID에 대해 `filesRmIfMatches`를 통해서만 기존 항목을 제거한 뒤(동시 변경 시 `DRIFT_MFS`로 중단), `files/cp /ipfs/<newCid> <path>`를 실행합니다.

**제거** (`safeMfsRemove(path, expectedCid)`):

1. 다른 소유자의 상위 또는 하위 경로는 제거를 차단합니다. `DRIFT_MFS`로 경고하고 `mfsPath`와 `mfsCid`를 모두 유지합니다. 정확한 경로만 공유되는 경우 원격 항목은 유지하고 선택된 소유자의 참조만 해제합니다.
2. 없음 → 성공. `expectedCid`와 다른 CID로 존재 → 차단(`DRIFT_MFS`, `mfsDriftBlocked: true`; 항목과 이 소유자의 참조 유지).
3. 그 외 `filesRmIfMatches`: `files/rm recursive=true` **직전에** 다시 `stat`하여 불일치 시 거부합니다. `files/rm`의 청크 전송 트레일러 프로토콜 오류는 후속 `stat`에서 항목이 사라진 것으로 확인될 때만 성공으로 간주합니다.

**원시 CID 언핀**은 `isCidPinnedByAny`가 성립할 때(§3.4에 정의된 피어 의존 규칙) 정책 오류로 거부해야 합니다(MUST). 그렇지 않으면 종류에 따라 핀을 제거합니다(`RECURSIVE` → recursive; `DIRECT`/`UNKNOWN` → non-recursive).

### 4.6 범위 지정 언핀(Scoped Unpin)

`unpinTarget(id, scope)` — `scope` ∈ {`BOTH`, `SUBSCRIPTION_ONLY`, `PUBLISHED_ONLY`}:

1. `L0` 아래에서 현재 피어의 패키지 소유자(`PUBLISHED_ONLY` 제외)와 배포 소유자(`SUBSCRIPTION_ONLY` 제외)를 선택합니다. 구독 대상은 패키지 레코드를 통해 선택됩니다. 패키지 레코드가 더 이상 존재하지 않는 경우(예: `releasePins = false`로 `removeSubscription` 수행, 오프라인 제거, 차단된 MFS 제거 또는 피어 전환 이후)에는 유지된 핀을 나중에 항상 해제할 수 있도록 **고아(orphan)** 레코드 `kuboPeers.<currentPeer>.packages.<id>`를 대신 선택합니다. 패키지 레코드, 고아 레코드, 선택된 배포 레코드가 모두 없으면 경고로 `Unknown target`을 반환합니다.
2. 각 소유자에 대해: 모든 핀을 해제(빈 목표 집합으로 §4.4 호출)한 다음 MFS 링크를 제거합니다(§4.5). MFS 실패는 경고가 됩니다. 해제 후 비어 있게 된 고아 레코드는 `kuboPeers`에서 제거됩니다.
3. PeerID를 알 수 없고 피어별 레코드가 존재하면 경고 `Peer unavailable, scoped records retained`와 함께 레코드를 유지합니다.
4. `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, `warning`(차단 시 `DRIFT_MFS` 포함)을 보고합니다. `pinsRemoved`는 선택된 소유권 레코드에 핀이 있었고 보류된 경로 해제가 없음을 나타냅니다. `mfsRemoved`는 이미 없거나 공유된 항목을 포함해 MFS 참조 해제가 성공했음을 나타냅니다. 두 플래그 모두 Kubo에서의 물리적 삭제를 보장하지는 않습니다.
5. 결과는 다음 가산적 필드에 실제로 일어난 일을 정직하게 보고해야 합니다(MUST): `peerKnown`(PeerID 사용 가능 여부), `ownershipReleased`(이후 선택된 모든 소유자 레코드가 비어 있는지 여부), `verified`(`peerKnown`, `ownershipReleased`이며 경고 없음), `seedingState` ∈ {`UNPINNED`, `SHARED`(해제된 CID를 다른 레코드가 여전히 점유), `DRIFT_MFS`, `UNKNOWN`}. 알 수 없는 대상, 사용 불가 피어 또는 해제되지 않은 소유자는 절대 `UNPINNED`가 아니라 `UNKNOWN`(또는 MFS 제거가 차단된 경우 `DRIFT_MFS`)을 반환해야 합니다(MUST).

**MFS 분리(MFS detach).** `DRIFT_MFS` 항목에 대해 운영자는 두 가지 선택을 할 수 있습니다. *유지(Keep)*가 기본값이며 외부 항목과 레코드가 유지되고 플래그됩니다. *분리(Detach)*(`--cli mfs-detach --id <id> [--published]`, `detachMfsDrift`)는 선택된 패키지(또는 배포) 레코드에서 이 피어의 로컬 추적 `mfsPath`와 `mfsCid`만 지웁니다. `files/rm`을 호출하거나 원격 MFS 항목 또는 핀을 변경해서는 안 되며(MUST NOT), 현재 피어가 추적하지 않는 대상에 대해서는 실패합니다. 외부 MFS 콘텐츠의 강제 덮어쓰기는 정의되지 않습니다.

---

## 5. 3평면 Reconcile 및 진단 로그

### 5.1 평면(Planes)

Reconcile은 **파일, 핀, MFS에 대해 읽기 전용**입니다. 서로를 가리지 않는 세 개의 직교 평면을 보고합니다:

| 평면 | 값 |
| --- | --- |
| Local | `lifecycle`(§3.1); `localStatus` ∈ {`OK`, `DRIFT`, `MISSING`, `CLEANUP_PENDING`, `RECOVERY_PENDING`}; 불리언 `localDrift = (localStatus ≠ OK)` |
| Node | `NodeReconcileState` ∈ {`UNCHECKED`, `CHECKING`, `ONLINE`, `DEGRADED`, `KUBO_OFFLINE`}. `UNCHECKED`/`CHECKING`은 UI 전용이며 reconcile이 반환하지 않습니다. |
| Drift | `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`, `RECHECK`, `IPNS_PENDING`의 집합, 열거형 순서의 배열로 보고 |

`IPNS_PENDING`은 `ipnsPublished`가 `false`**이고** 위임된 `ipnsId`가 공백이 아닌 배포(`!ipnsPublished && !ipnsId.isBlank()`, §4.4 2단계)에만 적용되며 노드에 연결 가능할 때 보고됩니다. CID 전용 배포(`ipnsId = ""`)는 절대 `IPNS_PENDING`을 발생시키지 않습니다. `RECHECK`는 락 없이 감사가 실행되는 동안 레코드나 배포가 변경된 항목을 표시합니다(§5.2 단계 6). 그 외의 평면은 이전 스냅샷을 설명하며 호출자는 다시 reconcile하는 것이 권장됩니다(SHOULD).

### 5.2 알고리즘

1. 짧은 `L0` 구간에서 설정과 상태(저널 오버레이 포함)를 스냅샷으로 로드한 뒤 `L0`을 해제합니다. 단계 2~5는 **어떤 락도 보유하지 않고** 그 스냅샷 위에서 실행됩니다(§2.6 항목 3). 스냅샷과 병합 구간은 여전히 `L0`을 경합합니다.
2. 헬스 체크 → `ONLINE` / `DEGRADED` / `KUBO_OFFLINE`. 연결 가능하지만 `id`가 없거나 실패한 엔드포인트는 `DEGRADED`입니다. 피어를 미검증으로 보고하고 원격 패키지·배포·키 검사를 건너뜁니다. 그렇지 않으면 `key/list`를 읽습니다(실패 시 노드 상태 `DEGRADED`). `package` 키의 공개 프로필만 검사합니다. 한 번도 가져온 적 없는 키는 Kubo가 나열하거나 동기화 상태가 `SYNCED_KUBO`/`DRIFT`이거나 배포 이력이 이전 사용을 나타내지 않는 한 건너뜁니다. 예상되는 키에 대해 `kuboKeyName`이 없으면 `DRIFT_KEY`, `Id`가 다르면 `KEY_MISMATCH`를 보고합니다. Kubo에 오프라인 `publisher` 키가 있다고 기대하지 않습니다.
3. `peerChanged` = 현재와 이전 `lastActivePeerId`가 모두 알려졌고 서로 다름. 감사되는 피어 평면은 연결 가능할 때 현재 피어, 아니면 마지막 활성 피어입니다.
4. **패키지별** (선택적으로 단일 `id`):
   - Local: `RECOVERY_PENDING`/`CLEANUP_PENDING` 상태의 레코드는 그 값을 보고합니다. 그렇지 않으면 모든 `MANAGED` 파일이 기록된 크기(및 `verifyHashes` 사용 시 기록된 SHA-256)의 일반 파일로 존재해야 하며, 아니면 상세 줄과 함께 `DRIFT`를 보고합니다.
   - 검증된 피어의 경우 해당하면 `PEER_CHANGED`를 추가합니다. 사용 가능할 때 저장된 해석 CID를 확인합니다. `full_pack` 루트와 파일 리프에는 recursive 핀을 요구합니다. 각 중간 디렉터리와 각 `installed_only` 루트는 표적 `pin/ls`로 확인합니다. `DIRECT` 또는 공유 `RECURSIVE` 커버리지만 유효합니다. `INDIRECT`, `UNKNOWN` 또는 커버리지 부재는 `DRIFT_PIN`을 발생시킵니다. 추적된 MFS 항목은 CID로 비교해 불일치 시 `DRIFT_MFS`를 보고합니다.
   - 핀 및 MFS 검사 예외는 노드 감사를 불완전으로 표시하고 노드 상태를 저하시키며, 절대 드리프트로 보고되지 않습니다. 반면 로컬 관리 파일 검사 예외는 `localStatus: DRIFT`, `localDrift: true`, 그리고 `Cannot inspect …` 상세를 생성합니다.
   - `seedingState`는 감사된 피어 레코드에서 도출됩니다: direct 핀 있음 → `PINNED_INSTALLED`, 루트만 있음 → `PINNED_FULL`, 그 외 → `UNPINNED`. 연결 가능한 피어를 식별할 수 없으면 `UNKNOWN`을 보고합니다.
5. **배포별:** `localDir`이 기존 디렉터리이면 `localStatus`는 `OK`, 아니면 `MISSING`. `!ipnsPublished && !ipnsId.isBlank()`인 배포는 상세 `IPNS_PENDING: current CID has not been published to IPNS`를, 노드가 연결 가능할 때는 드리프트 `IPNS_PENDING`을 가집니다. 검증된 피어가 있으면 위와 같이 핀과 MFS를 확인합니다. 이미 게시되었거나 이 ID로 이전 게시되었거나 Kubo에 나열된 비공백 `ipnsId`의 경우 `ipnsKeyName`(레거시 이름이 공백이면 `keyName` 폴백)을 사용해 원격 키 ID를 비교합니다.
6. **병합 및 영속화** (설정된 엔드포인트에만 적용; 오버라이드 설정을 사용한 일시적 프로브는 아무것도 영속화하지 않음): `L0`을 다시 획득(2초 백오프)하고 저널 오버레이 없이 최신 디스크 상태를 다시 로드한 뒤 **`lastReconciledEpochMs`**와, **공백인 경우에만** `lastActivePeerId`를 병합합니다. 감사는 그 외 아무것도 기록하지 않으며, 디스크 스냅샷에서 시작하므로 저널 생명주기 오버레이는 절대 영속화되지 않습니다. 기록된 `lastCid`, `installedScope`, `resolvedCid`, `cid` 또는 `ipnsPublished`가 스냅샷과 달라졌거나 해당 패키지에서 `tx.journal`이 나타나거나 사라진 모든 패키지·배포는 드리프트 `RECHECK`와 상세 줄로 표시됩니다. 보고서는 그대로 반환됩니다.

**`lastActivePeerId` 안정성.** 일반 reconcile, sync, 배포 소유권 기록, unpin은 `lastActivePeerId`가 공백일 때만 초기화하며 공백이 아닌 값을 덮어써서는 안 됩니다(MUST NOT). 명시적 확인(`peer-ack`)과 확인된 키 가져오기 성공만 이를 교체할 수 있습니다. 확인에는 연결 가능한 PeerID(선택적으로 확인된 값과 일치)가 필요하며, 이전 `lastActivePeerId`가 다르면 `lastActivePeerId`를 업데이트하기 전에 `keyExportPendingPeerId`를 설정합니다. 자동 키 가져오기는 IPNS 게시 성공 후 `lastActivePeerId`를 업데이트합니다. `keyExportPendingPeerId`는 확인된 PeerID와 같을 때만 해제되며, 기존 키 재사용과 알 수 없는 피어 승인은 이를 해제하지 않습니다.

### 5.3 보고서 형태

`ReconcileReport`: `nodeState`, `kuboVersion`, `endpoint`, `peerId`, `previousPeerId`, `peerChanged`, `checkedAtEpochMs`, `hasLegacyUnattributed`, `packages[]`, `published[]`, `keyDrifts[]`, `keyDetails[]`.

- `packages[]`: `id`, `name`, `origin`, `lifecycle`, `installedScope`, `localStatus`, `localDrift`, `seedingState`, `lastCid`, `pinnedCid`, `mfsPath`, `mfsCid`, `actualMfsCid`, `drifts[]`, `details[]`.
- `installedScope`는 빈 `index_only` 레코드, 곡 단위 부분집합, 전체 설치가 서로 혼동되지 않도록 레코드가 보유한 범위를 알려줍니다: `NONE`(설치된 것 없음, 예: 한 번도 설치되지 않은 `index_only` 구독), `PARTIAL`(`PARTIAL_APPLY` 부분집합, §2.2), 또는 `FULL`(BGA 포함/제외 전체 적용). `PARTIAL` 또는 `NONE` 레코드는 저장된 세대가 설치된 파일보다 최신이거나 크다는 이유만으로 드리프트가 되지 않습니다.
- `published[]`: `id`, `name`, `version`, `localDir`, `localStatus`, `localDrift`, `cid`, `pinnedCid`, `mfsPath`, `actualMfsCid`, `keyName`, `ipnsId`, `drifts[]`, `details[]`.

### 5.4 옵트인 진단 로그

1. `policy.debug_log = true`일 때만 활성화됩니다. 로깅은 프로세스 시작 시 초기화되며, GUI는 로컬 설정을 적용하거나 디버그 체크박스가 변경될 때도 로깅을 재구성합니다. 설정을 로드할 수 없으면 로깅은 비활성화 상태로 유지됩니다. 비활성화 상태일 때 로거는 **파일시스템 I/O를 전혀 수행해서는 안 됩니다(MUST)**.
2. 파일: `<dataDir>/debug.log`, UTF-8, 추가 전용(append-only). 줄 형식: `<ISO-8601 UTC instant> [<mode>:<pid>] <event> <detail>\n` (`<mode>` ∈ {`stdio`, `gui`, `cli`}). 현재 스레드에 상관 ID(correlation ID)가 설정되어 있으면 대괄호 안 PID 뒤에 이어집니다(`[ <mode>:<pid> <id> ]` 형식: `[<mode>:<pid> <id>]`). 데몬은 작업 기간 동안 비동기 제어 작업에는 `job=<jobId>`, `download` 요청에는 `dl=<n>`을 설정하므로 여러 워커가 공유하는 로그에서 단일 요청의 줄들을 구분할 수 있습니다. ID는 다른 텍스트와 동일하게 정제되며 작업 종료 시 지워집니다.
3. **로테이션:** 쓰기 전에 `debug.log`가 **2 MiB** 이상의 일반 파일이면 이전 세대를 덮어쓰며 `debug.log.1`로 이름을 변경합니다(1세대 유지). 여러 프로세스(GUI, 데몬, CLI)가 하나의 `dataDir`을 공유할 수 있으므로 크기 확인과 로테이션을 포함한 각 쓰기는 `<dataDir>/debug.log.lock`에 대한 별도 OS 락을 보유한 상태에서 실행됩니다. 이 파일은 `L0`(§2.6)과 별개이며 짧은 제한 대기(약 250 ms)로 획득되므로 동시 작성자가 줄을 잃거나 이중 로테이션하지 않으며 로그 쓰기가 `L0`을 기다리지 않습니다. 해당 시간 내에 락을 얻지 못하면 해당 줄은 폐기됩니다.
4. **심볼릭 링크 거부:** 심볼릭 링크인 `debug.log`는 쓰기를 억제합니다. 심볼릭 링크인 `debug.log.1`은 로테이션을 억제하되 `debug.log` 추가는 허용합니다.
5. **마스킹(Redaction)** (event, detail, correlation ID에 적용): 모든 유니코드 제어 문자(범주 `Cc`, CR·LF·U+007F·U+0085 포함), 줄/단락 구분자 U+2028·U+2029, 양방향 서식 제어 문자(U+200E, U+200F, U+061C, U+202A–U+202E, U+2066–U+2069)를 공백으로 치환하여 단일 이벤트가 여러 줄에 걸치거나 시각적으로 위조되지 않도록 합니다. URL 쿼리 파라미터 `token`, `access_token`, `api_key`, `auth`의 값과 `X-API-Key` 헤더 값은 `[REDACTED]`가 됩니다. PEM `-----BEGIN … PRIVATE KEY-----`부터 줄 끝까지 → `[REDACTED_KEY]`. `privateKeyPkcs8B64` / `private_key_pkcs8` / `private_key` 값 → `private_key=[REDACTED]`. `Authorization` 값 → `Authorization=[REDACTED]`. `Bearer <token>` → `Bearer [REDACTED]`. `event`와 `detail`은 독립적으로 정제되어 600 UTF-16 코드 단위를 초과하면 잘리고 `...`이 붙으므로, 전체 줄은 600자를 초과할 수 있습니다.
6. **500 ms**보다 빠르게 완료된 대량 Kubo 호출(`cat`, `pin/add`, `pin/ls`)은 기록하지 않습니다. 라우팅 이벤트의 채보 해시는 12자로 축약됩니다.
7. 로깅 실패는 무시되어야 하며(MUST) 로깅 대상 작업에 영향을 주어서는 안 됩니다(MUST NOT).
