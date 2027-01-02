# 릴리스 컷라인 및 로드맵 (`v0.1.0` / `v0.1.x` / `v0.2+`)

> **언어:** [English](release-cutline.md) · 한국어 (현재 문서)

이 문서는 `chick-pkg`의 릴리스 범위를 정하는 유일한 기준 문서입니다. `v0.1.0` 태그 전에 **반드시** 들어가야 하는 항목, `v0.1.x`와 `v0.2+ (Stage 2)`로 미루는 항목, 열린 PR의 분류 규칙을 정의합니다.

규범 스키마와 프로토콜 계약은 [Open Specifications (`specs/`)](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/README.md)에 있습니다. 이 문서와 명세가 다르면 명세가 우선합니다.

---

## 1. 우선순위 원칙

모든 마일스톤 결정에서 **기능·와이어 포맷·신뢰·파일 스키마 동결(Track A)** 이 **비기능 개선**(Track B)과 **Stage 2 런타임**(Track C)보다 우선합니다.

- 2-file 패키지 구조, 서명 계약, Stage 2 스키마를 태그 *전에* 고정하여 태그 이후에 와이어 포맷을 깨는 변경이 필요 없게 합니다.
- 비기능 개선과 Stage 2 런타임이 `v0.1.0` 동결을 늦추거나 불안정하게 해서는 안 됩니다.

---

## 2. Track A — `v0.1.0` 계약 동결 (태그 전 필수)

Track A의 모든 항목은 `v0.1.0` 태그 전에 완료하고 검증해야 합니다.

### 2.1 패키지·서명·스키마 동결

| 영역 | `v0.1.0` 동결 요구사항 |
| --- | --- |
| **순수 2-file 패키지 루트** | 루트의 메타데이터 파일은 `chick-pkg.toml`(`schema = 1`)과 `chick-pkg-index.json`(`schemaVersion = 1`) 두 개뿐입니다. 서명은 인덱스 안에 내장합니다. |
| **내장 `chick-pkg-sig-v4`** | 정규 페이로드는 `files_digest`와 `charts_digest`, 패키지 종류, `[sabun]` 베이스 바인딩, 모든 서브패키지 참조를 포함합니다. 모든 프레임은 조건 없이 항상 들어갑니다. 서명은 IPNS와 DNSLink에서 필수이고 고정 CID에서는 선택입니다. |
| **`key_format` 유지** | `key_format`은 서명되는 멤버로 그대로 남습니다. 개인키의 로컬 저장 형식과 분리된 불투명 와이어 토큰(`pem-pkcs8-cleartext`)입니다. |
| **Fail-closed 진화** | 버전은 SemVer를 고려해 처리합니다. 지원하지 않는 버전이나 알 수 없는 필드는 거부하며 조용히 무시하지 않습니다. `chick-pkg-sig-v4`에는 추측성 슬롯이 없습니다. `ext.*`, `expires_at`, `rotation_*` 모두 없습니다. |
| **폐기된 메타데이터 이름** | `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, `chick-pkg.manifest.json`은 페이로드로도 원격 루트 메타데이터로도 거부합니다. |
| **깨끗한 v3 → v4 전환** | 변환도 폴백도 없습니다. v3 패키지에 `inspect`나 `sync`를 실행하면 영어·일본어·한국어 재게시 안내와 함께 중단합니다. 설치된 파일, 구독, 고정된 발행자는 유지되며, 같은 키로 재게시하면 일반 업데이트로 이어집니다. |
| **레거시 난이도표** | 패키지 메타데이터가 없는 평면 곡 디렉터리는 계속 지원합니다. [레거시 난이도표 IPFS 규칙](legacy-table-ipfs.md)을 참고하세요. |
| **TOML 확장 네임스페이스** | `[etc.<namespace>]`가 유일한 개방 네임스페이스입니다. 그 밖의 알 수 없는 키는 정확한 키 경로를 표시하고 거부합니다. 파싱은 엄격한 TOML 1.0.0입니다. |
| **유니코드 정책** | 원본 UTF-8 와이어 경로를 보존하며 NFC로 다시 쓰지 않습니다. NFC와 소문자 변환 후 충돌하는 경로는 거부합니다. 분해된(NFD) 결합 문자는 `scan-local` 경고를 냅니다. |
| **제한** | 고정 `Limits.DEFAULT` 다운로드·추출 상한을 제거합니다. **16 MiB** 메타데이터 상한, 스트림 길이와 SHA-256 검증, 오버플로·디스크 공간 가드는 유지합니다. |
| **CID 프로필** | `/api/v0/add`에 정확히 9개의 파라미터를 명시적으로 전달하고 `cidProfile = "unixfs-v1-2025"`로 기록합니다: `wrap-with-directory=true`, `cid-version=1`, `hash=sha2-256`, `raw-leaves=true`, `chunker=size-1048576`, `trickle=false`, `max-file-links=1024`, `max-directory-links=0`, `max-hamt-fanout=256`. 이는 업스트림 IPIP-0499 및 Kubo 0.43.1 `ipfs config profile apply unixfs-v1-2025`와 일치하며, 향후 파라미터를 변경하려면 별도의 `cidProfile`이 필요합니다. |

### 2.2 런타임 없이 스키마만 동결하는 Stage 2 항목

다음 스키마를 [Spec 01](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md)과 [Spec 02](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/02-signing-and-trust-spec.md)에 동결하여 `v0.2+`가 새 스키마 버전 없이 동작을 추가할 수 있게 합니다.

1. **`[[subpackages]]`:** `id`, `path`, `required`와 고정 `cid` 또는 동적 쌍 `publisher_key` + `ipns` 중 하나. 선택 항목 `publisher_key_format`은 `libp2p-key-cidv1`(기본값), `ed25519-raw-b64`, `multikey` 중 하나입니다. 쌍의 두 키는 서로 다른 키여야 합니다. 인덱스는 같은 참조를 해석된 형태로 담고 부모 서명이 이를 보호합니다.
2. **`[sabun]`:** `org_md5`, `org_sha256`, 베이스 바인딩(`base_id`와 함께 `base_cid` 또는 `base_ipns` + `base_publisher_key`, 선택 항목 `base_publisher_key_format`은 같은 세 형식), `overlay_mode`(`add_only` 또는 `override`). 빈 테이블은 거부합니다.
3. **`package_kind`:** `pack`, `sabun`, `collection`.

`v0.1.0`은 이 필드들을 파싱하고 검증하고 서명합니다. 하위 패키지를 설치하거나 오버레이를 병합하지는 않습니다.

### 2.3 저장소·호스트·CLI 동결

| 영역 | `v0.1.0` 동결 요구사항 |
| --- | --- |
| **`state.json` v2** | 파일별 `sourceCid`, `lastSignerIpnsId`와 `lastPublishedIpnsId`, 패키지·게시물·피어 레코드의 알 수 없는 키 보존(파일 항목은 명시적 추가 필드만 가지며 `extraFields` 맵이 없음), 핀을 안전하게 해제할 수 없을 때 경고와 함께 소유 기록 유지. **`legacyUnattributed` v1 핀 격리를 유지**하며 자동으로 귀속하거나 해제하지 않습니다. |
| **`tx.journal` v3** | 종류는 `apply`와 `append`입니다. 둘 다 `packageName`이 필수이고 둘 다 `BACKUP_OLD`를 거칩니다. |
| **락 계층** | `L1 (IPNS or WAL) -> L0 (DATA)`. 영구 락 `<dataDir>/locks/wal.lock`이 동기화나 다운로드 전체를 감싸므로 네트워크 전송은 `L0`(`chick-pkg.lock`) 밖에서 실행되고, `L0`은 짧은 커밋 동안만 잡습니다. `L0`을 잡은 채 `L1` 락을 얻으려 하면 `IllegalStateException`이 발생하며, IPNS 락과 WAL 락은 절대 중첩하지 않습니다. |
| **저장된 세대** | `indexes/<id>.json`이 내장 서명을 담습니다. 로컬 `signatures/` 디렉터리는 폐기합니다. |
| **Kubo 핀 조회** | `ipfs.pinControl` `list`를 포함한 모든 호출자가 명시적 핀만 `type=recursive`, `type=direct` 순서로 조회합니다. `installed_only`의 HAMT/GC 한계를 문서화합니다. |
| **운영자 가드레일** | `legacyUnattributed`는 경고만 합니다. `DRIFT_MFS`의 대처는 유지(Keep)와 분리(Detach, `mfs-detach`) 두 가지뿐입니다. 활성 노드는 하나만 추적하며, 피어가 바뀌면 `keyExportPendingPeerId`를 설정합니다. |
| **Reconcile** | 파일, 핀, MFS, 키 프로필, 레코드에 대해 읽기 전용입니다. 동시 변경은 `RECHECK`로 보고합니다. |
| **호스트 프로토콜 1** | `params`는 객체여야 하고, `protocolVersion`은 정확히 비교하며, `download/progress`는 일반 전송 중 `message`를 보내지 않고, `chart.resolve`는 `org_sha256` 부모를 찾습니다. |
| **CLI** | `--help`는 JSON을 반환하고, `status`와 `inspect`는 `resolvedCid`를 보고하며, `config-get` / `config-set`은 `[ui] locale`을 그대로 왕복합니다. |
| **진단 내보내기** | `--cli diag-export [--out <path>]`는 로컬 읽기 전용이며 변경도 업로드도 하지 않습니다. 버전·OS·정책, reconcile 요약, `tx.journal`의 존재 여부와 단계, 다시 마스킹한 제한된 길이의 `debug.log` 끝부분을 담습니다. 키, `config.toml`·`state.json`·`tx.journal` 원문, 인증 헤더, 토큰, 환경 변수 값, 원격 응답 본문은 절대 담지 않습니다. |

### 2.4 릴리스 무결성 및 배포 게이트

- **`verifyDistZip`:** ZIP 루트는 **`chick-pkg/`** 이며 `<beatoraja>/tools/`에 바로 풉니다. 이 게이트는 고정 SHA-256을 가진 정확히 3개의 JAR, 호스트 클래스 0개(`META-INF/versions/*` 포함), 파싱된 `tool.json`, 번들 문서와 라이선스, 재현성을 검사합니다.
- **상태 마이그레이션:** `legacyUnattributed` 격리를 약화하지 않고 v1 → v2 마이그레이션, 고아 핀, `sourceCid` 폴백을 완료합니다.
- **문서:** `verifyBundleDocs`가 깨진 링크 0개로 통과하고, 이 문서의 영어판과 한국어판은 내용이 같아야 합니다.

### 2.5 검증 게이트와 동결 불변식

`v0.1.0` 태그 전에 저장소는 아래 명령을 경고 없이 통과해야 합니다.

```bash
./gradlew --no-daemon check distZip --warning-mode all
```

또한 **7가지 동결 아키텍처 불변식**을 모두 지켜야 합니다.

1. **독립 Java 17 + JavaFX 17 Modena.** Swing으로 돌아가지 않습니다. `--stdio`와 `--cli`는 JavaFX를 로드하지 않으며, 프레젠테이션 모델은 `javafx.*`를 임포트하지 않습니다.
2. **호스트 클래스 계약 없음.** 도구는 별도 프로세스(`tool.json` + NDJSON JSON-RPC 2.0)이며 `verifyJarExcludesHostApi`를 통과합니다.
3. **고정된 런타임 의존성.** 정확히 `chick-pkg.jar`, `gson-2.15.0.jar`, `tomlj-2.2.0.jar`입니다.
4. **2계층 키 분리.** 오프라인 `publisher` 키는 Kubo로 내보내지 않습니다. 선택 사항인 `package` IPNS 키만 루프백 또는 HTTPS + Bearer와 피어 확인 게이트를 거쳐 가져올 수 있습니다. 발행자 키의 내보내기 형식은 암호화된 복구 코드뿐입니다.
5. **락 계층과 읽기 전용 기동.** `<dataDir>/locks/wal.lock`을 포함한 엄격한 `L1 (IPNS or WAL) -> L0 (DATA)` 순서, GUI를 열 때 Kubo RPC 0회, `initialize`와 GUI 열기에서 WAL 자동 재생 없음.
6. **핀 격리와 MFS CID 가드.** `legacyUnattributed` 핀은 보호 상태를 유지하고, 모든 MFS 쓰기와 삭제는 `files/stat`으로 실제 CID를 확인합니다.
7. **엄격한 fail-closed 코덱과 패키지 경계.** RFC 8259 JSON, 레이아웃을 보존하는 TOML 1.0.0, 순환 없는 내부 패키지 그래프(`verifyArchitectureBoundaries`).

---

## 3. Track B — `v0.1.x` 개선 (`v0.1.0` 이후)

이 트랙의 어떤 항목도 동결된 와이어 포맷을 바꾸지 않습니다.

### 3.1 신뢰 및 키 운영

- **독립 신뢰 문서 4종.** 키 교체, 폐기, 위임 기록, 신원 진술을 서로 **직교하는, 따로 서명된 문서** 4종으로 추가합니다. 각 문서는 `package_id`에 묶이고 우선순위는 결정론적입니다. `chick-pkg-sig-v4`를 확장하지 않습니다.
- **활성 패키지 키 1개와 폐기 이력.** 패키지의 활성 온라인 `package` IPNS 키는 한 번에 최대 하나입니다. 교체된 키는 폐기 이력으로 남겨 옛 포인터를 식별하고 거부할 수 있게 합니다. 교체 절차는 5.3절에서 정의합니다.
- **오프라인 발행자 키 복구.** 암호화된 `chickpkg-key-v1:` 복구 코드나 오프라인 백업에서 오프라인 `publisher` 키를 복구하는 절차를 안내합니다. 평문 키는 로컬 컴퓨터를 벗어나지 않습니다.
- **클라우드 키 백업 (`KeySyncBackend`, OAuth).** 암호화된 키 백업을 위한 선택적 백엔드이며 `chickpkg.crypto` 밖에 구현합니다. 단계의 우선순위는 **1A → 1B-P → 1B-S**로 고정되어 있고, 앞 단계가 끝나기 전에 다음 단계를 시작하지 않습니다. 각 단계의 범위는 구현을 시작하기 전에 명세합니다.
  1. **1A — 선택적 암호문구를 지원하는 암호화 보관함.** 키를 로컬에서 암호화하고 암호화된 보관함만 클라우드에 저장합니다.
  2. **1B-P — 호스팅 IPNS.** 호스팅 서비스가 IPNS 포인터를 발행합니다.
  3. **1B-S — 호스팅 서명.** 보류합니다. 설계나 구현에 앞서 별도의 위협 모델이 필요합니다.

### 3.2 비기능 개선

- **동시성 세분화:** 서로 다른 패키지의 전송을 병렬로 실행할 수 있게 하는 패키지별 락. 동결된 방향 `L1 (IPNS or WAL) -> L0 (DATA)`는 바뀌지 않습니다.
- **IPNS 지연:** 해석 캐시, 게시와 조회 지연 조정.
- **GUI 구독 동작:** **검사(Inspect)** 와 **오프라인 검증(Offline Verify)** 버튼. `v0.1.0`에서는 두 기능을 `--cli inspect`와 `--cli verify-offline`으로 사용할 수 있습니다.
- **GUI:** `DRIFT_*` 상태의 인라인 복구 동작(`DRIFT_MFS`는 유지와 분리만)과 추가적인 UI·번역 다듬기.

---

## 4. Track C — `v0.2+ (Stage 2)` 런타임

### 4.1 패키지 런타임 및 저장소

`[[subpackages]]`와 `[sabun]` 스키마는 Track A에서 이미 동결되었습니다.

- **`[[subpackages]]` 런타임:** 선언된 하위 패키지의 재귀 취득, 신뢰 체인 평가, 동기화된 설치.
- **`[sabun]` 오버레이 런타임:** `overlay_mode`에 따라 차분 패키지를 베이스 위에 겹치고 충돌을 해결.
- **로컬 콘텐츠 주소 지정 저장소:** 공유 로컬 오브젝트 저장소와 패키지 간 하드링크 중복 제거.
- **관리 파일 정리 동작:** 구독과 인덱스 상태를 유지한 채 해당 구독의 관리 대상 로컬 파일을 제거합니다.
- **Kubo 사전 버퍼링 옵션:** 콘텐츠가 필요해지기 전에 Kubo로 미리 가져오는 선택 설정입니다.

### 4.2 신뢰 및 안전

이 항목들은 `chick-pkg-sig-v4`를 확장하지 않습니다.

- **신뢰/차단(Trust/Block) 번들 만료와 동결 방어:** 신뢰 번들과 차단 번들에 만료를 두어 업데이트를 숨기는 공격(freeze attack)을 감지할 수 있게 합니다.
- **`compromised` 신뢰 상태:** 신규 동기화를 차단하되 로컬에 이미 설치된 파일은 경고 배지와 함께 보존합니다(5.2절 참조).
- **VirusTotal(VT) 조회:** 기본 동작은 경고 후 확인 요청입니다.

---

## 5. Post-v0.1.0 설계 부록 (비규범)

아래 두 건의 `v0.1.0` 이후 설계 검토 결과(5.1, 5.2)와 확정된 `v0.1.x` 교체 절차(5.3)를 로드맵 연속성을 위해 기록합니다. 세 항목 모두 `v0.1.0`의 와이어 포맷, 서명 페이로드(`chick-pkg-sig-v4`), 저장소 스키마, 호스트 프로토콜 계약에 **어떠한 변경도 주지 않습니다(`v0.1.0` 와이어 영향 0)**.

### 5.1 오프라인 `publisher` 키 침해·분실 복구

- **킬스위치 전용(`chick-pkg-revocation-v1`):** 예정된 폐기 문서는 `package_id`에 묶이는 직교·독립 서명 킬스위치로만 동작합니다(폐기 문서에 교체 키를 넣지 않으며 `chick-pkg-sig-v4`는 변경하지 않습니다).
- **단계적 복구 경로:**
  1. **`v0.1.x` — Model 1(Fail-closed + 명시적 재고정 UX):** 폐기나 키 분실 시 클라이언트는 설치된 파일을 보존한 채 fail-closed로 중단하고, 대역 외(out-of-band) 검증을 거쳐 새 오프라인 발행자 키로 명시적으로 재고정하도록 안내합니다.
  2. **`v0.2+` — Model 2(`recovery_pubkeys[]` 정족수) / Model 3(커뮤니티 증명):** 사전 등록된 오프라인 복구 키 정족수나 독립 커뮤니티 증명을 통한 선택적 복구 경로를 `chick-pkg-sig-v4` 변경 없이 도입합니다.

### 5.2 외부 신뢰/차단(Trust/Block) 증명 수명주기

- **만료 및 읽기 전용 유예:** 외부 신뢰/차단 증명 번들에는 만료 시각이 포함되며, 만료 시 상태는 `UNKNOWN`으로 강등됩니다. 기존 `Trust` 항목에는 **7일간의 읽기 전용 유예 기간**을 두되 묵시적 신뢰 연장은 차단합니다.
- **`reason = "compromised"` 처리:** 해당 발행자·패키지의 신규 동기화를 차단하되, 로컬에 이미 설치된 파일은 보존하고 경고 배지를 표시합니다.
- **동결·롤백 방어 봉투:** 독립 증명 번들은 동결(freeze) 및 롤백 공격을 감지하기 위해 명시적 `schema`, `issuer_pubkey`, 엄격히 단조 증가 `seq`, 상한 `max_ttl`을 요구합니다.
- **로컬 재정의 자동 무효화:** 검증된 번들이 `reason = "compromised"`를 보고하거나 더 높은 `seq`로 갱신되면 사용자가 설정한 로컬 재정의(override)는 자동으로 무효화됩니다.

### 5.3 `package` 키 교체: 4단계 절차 (`v0.1.x`)

이 절차는 패키지 하나의 온라인 `package` IPNS 키를 교체합니다. 오프라인 `publisher` 키는 바뀌지 않으므로 구독자가 고정한 발행자도 그대로입니다. `publisher` 키 자체의 분실이나 침해는 5.1절에서 다룹니다.

**키 계층.** `publisher (1) -> package id (N) -> active package key (<= 1) + revoked history`. 발행자 키 하나가 여러 패키지 ID에 서명합니다. 패키지 ID마다 활성 `package` 키는 최대 하나입니다. 교체된 키는 로컬 `KeyLifecycleStore`에 폐기 이력으로 남으며 다시 활성화하지 않습니다.

1. **바인딩되지 않은 키 생성.** `bound_package_id`가 없는 새 `package` 키를 만듭니다. 기존 키는 계속 활성 상태입니다.
2. **오프라인에서 폐기 문서 서명.** 오프라인 `publisher` 키가 독립 문서 `chick-pkg-revoke-v1`에 서명합니다. 이 문서는 폐기할 포인터를 명시하고 `package_id`, `reason = "rotated"`, `replacement_ipns`(새 키의 `k51...`)를 담습니다. 기존 `package` 키로는 서명하지 않습니다.
3. **로컬에서 원자적으로 교체.** 한 번의 로컬 커밋으로 기존 키를 폐기 이력으로 옮기고 새 키를 패키지 ID에 바인딩합니다. 도중에 중단되어도 기존 키와 새 키 중 정확히 하나만 활성 상태입니다.
4. **재서명, 재게시, 배포.** `publisher` 키와 새 `delegated_ipns`로 패키지에 다시 서명하고 새 포인터로 게시한 뒤, 폐기 문서를 새 주소와 함께 배포합니다.

`replacement_ipns`는 새 온라인 포인터만 가리킵니다. 새 서명 키를 도입하지 않으므로 5.1절의 킬스위치 규칙과 충돌하지 않습니다. 클라이언트는 해당 `package_id`에 이미 고정된 발행자로 문서가 검증될 때만 이 포인터를 따르며, 새 포인터의 릴리스도 일반적인 서명·위임·롤백 검사를 모두 통과해야 합니다.

### 5.4 키 수명주기·폐기·증명 문서 종류 구분표 (비규범 요약)

아래 네 직교 독립 문서는 대상 키·서명 주체·실패 모드가 서로 다르며, `v0.1.0` 이후 문서 3종은 모두 `chick-pkg-sig-v4`를 변경하지 않습니다:

| 문서 종류 | 단계 | 역할 | 대상 키 | 서명 주체 | `replacement_ipns` | 소비자 동작 |
|---|---|---|---|---|---|---|
| `chick-pkg-sig-v4` | `v0.1.0` (동결) | 패키지 릴리스 서명 (`chick-pkg-index.json` 내장) | 콘텐츠 다이제스트(`files_digest`, `charts_digest`) + `delegated_ipns` | 오프라인 `publisher` 키 | 없음 (`delegated_ipns`는 현재 활성 포인터) | 온라인·오프라인(`verifyOffline`) 무결성·위임·롤백 검증 |
| `chick-pkg-revocation-v1` | Post-`v0.1.0` (§5.1) | 오프라인 `publisher` 루트 키 침해·분실 킬스위치 | 오프라인 `publisher` 키 자체 | 오프라인 `publisher` 키 *(또는 `v0.2+` 복구 정족수)* | **금지** (루트 신뢰 상실로 자동 키 교체 불가) | Fail-closed(신규 동기화 차단, 설치 파일 보존) + 대역 외 검증 후 명시적 재고정 UX |
| `chick-pkg-revoke-v1` | `v0.1.x` (§5.3) | 온라인 `package` 포인터 키 계획 교체(Rotation) | 특정 `package_id`의 온라인 `package` IPNS 포인터 키 | 살아 있는 오프라인 `publisher` 키 *(구 `package` 키 서명 금지)* | **포함** (새 온라인 포인터 `k51...`만 지정) | 고정된 `publisher` 검증 통과 시에만 새 포인터 추적 + 일반 서명·위임·롤백 재검증 |
| 외부 Trust/Block 증명 번들 | `v0.1.x` / `v0.2+` (§5.2) | 제3자·커뮤니티 신뢰/차단/침해 판정 증명 | 발행자 또는 패키지 신뢰 상태 | 외부 `issuer_pubkey` | 없음 (`schema`, 단조 `seq`, `max_ttl`, 만료) | 만료 시 `UNKNOWN`(Trust 7일 읽기 유예), `reason="compromised"` 시 신규 동기화 차단·로컬 보존·경고 배지·로컬 재정의 자동 무효화 |

---

## 6. 열린 PR 분류

1. **`v0.1.0` 태그 전에는 Track A만 병합합니다.** 2장의 항목을 구현하는 PR만 골라 리베이스합니다.
2. **나머지는 라벨을 붙여 보류합니다.** Track B의 PR은 `v0.1.x`, Track C의 PR은 `v0.2+` 라벨을 붙입니다. 둘 다 `v0.1.0` 태그가 붙을 때까지 기다립니다.
3. **종결된 결정은 다시 열지 않습니다.** Swing 회귀, 관대한 JSON, 기동 시 WAL 자동 재생, `legacyUnattributed` 핀 자동 해제, v3 패키지의 읽기나 변환, 경로의 NFC 재작성, Stage 2 런타임 조기 도입을 재론하지 않습니다.

---

## 7. 관련 문서

- [문서 개요](README.md)
- [패키지 포맷 레퍼런스](package-format.md)
- [게시 및 서명 가이드](publishing.md)
- [호스트 프로토콜·상태·CLI](protocol.md)
- [규범 오픈 명세](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/README.md)
- [Spec 01 — 패키지 포맷](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md)
- [Spec 02 — 서명 및 신뢰](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/02-signing-and-trust-spec.md)
- [Spec 03 — 호스트 프로토콜](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/03-host-protocol-spec.md)
- [Spec 04 — 동기화·WAL·상태](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/04-sync-wal-and-state-spec.md)
