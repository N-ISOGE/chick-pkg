# 릴리스 컷라인 및 로드맵 (`v0.1.0` / `v0.1.x` / `v0.2+`)

> **언어:** [English](release-cutline.md) · 한국어 (현재 문서)

이 문서는 `chick-pkg`의 단일 권위 릴리스 컷라인 문서입니다. `v0.1.0` 태그 전 반드시 확정해야 하는 필수 범위(Track A), `v0.1.x`(Track B) 및 `v0.2+ (Stage 2)`(Track C)로 이연하는 기준, 그리고 열린 PR 백로그(`#54`–`#68` 및 후속 PR)의 트리아지 규칙을 정의합니다.

규범적(RFC-2119) 스키마 및 프로토콜 명세는 [Open Specifications (`specs/`)](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/README.md)를 기준으로 합니다.

---

## 1. 우선순위 원칙

모든 마일스톤 판정에서 **기능·와이어 포맷·신뢰·파일 스키마 계약 확정(Track A)**을 **비기능 개선**(성능 튜닝, `L0` 락 세분화, RPC 지연 최적화, 추가 UX 개선 등 Track B) 및 **Stage 2 런타임 구현**(Track C)보다 최우선으로 배치합니다.

- 공개 `v0.1.0` 태그 전에 순수 2파일 루트(`chick-pkg.toml` + `chick-pkg-index.json`), 서명 와이어 포맷, Stage 2 호환 `schemaVersion = 1` 스키마를 먼저 잠가 사후 호환성 파괴(breaking change)를 방지합니다.
- 비기능 최적화와 Stage 2 런타임 구현은 `v0.1.0` 기능 동결을 지연시키거나 불안정하게 해서는 안 됩니다.

---

## 2. Track A — `v0.1.0` MVP 필수 기능·2파일 계약 확정 (태그 전 필수)

Track A의 모든 항목은 `v0.1.0` 태그 전에 완료·검증되어야 합니다.

### 2.1 기능·와이어 포맷·스키마 동결 (Pillar 1 & 2)

| 영역 | `v0.1.0` 동결 요구사항 |
| --- | --- |
| **순수 2파일 패키지 루트** | 표준 패키지 루트는 `chick-pkg.toml`(`schema = 1`)과 `chick-pkg-index.json`(`schemaVersion = 1`) 2개 파일로만 구성하며, 서명은 별도 루트 파일이 아닌 인덱스 내부에 내장합니다. |
| **내장 `chick-pkg-sig-v4`** | 정규 서명 페이로드를 `chick-pkg-sig-v4`로 확정합니다. `files_digest`와 `charts_digest`를 모두 포함하고 중복 `key_format` 필드를 제거하며, 선택적 `expires_at_epoch_ms` 슬롯을 예약하고 `verifySubpackageChain`을 2계층 키 분리 모델에 정렬합니다. |
| **레거시 패키지 메타데이터 폴백 제거** | `v0.1.0` 패키지 계약에서 레거시 패키지 메타데이터 폴백(`chick-pkg.json` 명시 매니페스트 및 무서명 평면 트리 패키지 메타데이터 폴백)을 전면 제거합니다. 단, **`state.json` v2의 `legacyUnattributed` v1 Kubo 핀 격리는 그대로 유지**합니다(자동 귀속·자동 해제 금지). |
| **제한 정책 폐지 및 스트리밍 위임** | 고정 `Limits.DEFAULT` 다운로드·추출 용량 상한을 폐지하고 페이로드 스트리밍 전송은 Kubo에 위임합니다. 원격 메타데이터 읽기 상한인 **16 MiB**(`chick-pkg.toml`, `chick-pkg-index.json`)만 유지합니다. |
| **TOML 확장 네임스페이스** | 엄격한 TOML v1.0 파싱 아래에서 `[x.*]`를 구조화된 확장 네임스페이스로 예약합니다. |

### 2.2 Stage 2 연동용 2파일 스키마 선확정

`v0.2+`에서 스키마 버전 파괴 없이 런타임만 추가할 수 있도록, 다음 Stage 2 스키마를 Track A 단계에서 [Spec 01](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/01-package-format-spec.md) 및 [Spec 04](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/04-sync-wal-and-state-spec.md)에 `schemaVersion = 1` 호환으로 선확정합니다(단, 런타임 실행 엔진은 Track C로 유지):

1. **`[[subpackages]]` 선언(의도) vs 잠금 스냅샷:**
   - `chick-pkg.toml`은 제작자 의도(`id`, `path`, 그리고 고정 `cid` 또는 동적 `ipns`/`public_key`)를 선언합니다.
   - `chick-pkg-index.json`은 이에 대응하는 해석·잠금된 서브패키지 스냅샷 구조를 정의합니다.
   - 자동 재귀 원격 동기화 런타임 구현은 Track C(`v0.2+`)로 유지합니다.
2. **`[sabun]` 베이스 패키지 바인딩 및 오버레이 규칙 스키마:**
   - `chick-pkg.toml`의 `[sabun]` 테이블(`org_md5` 및 베이스 패키지 바인딩·오버레이 규칙 필드)과 `chick-pkg-index.json`의 차트 `org_md5` 힌트를 `schemaVersion = 1`에 동결합니다.
   - 자동 오버레이 병합 및 충돌 해결 런타임 구현은 Track C(`v0.2+`)로 유지합니다.

### 2.3 릴리스 기능·무결성 및 배포 게이트

- **`verifyDistZip` 계약 강화 (PR `#56` 범위):** 배포 ZIP 10/10 계약 항목(정확한 JAR 집합, 고정 SHA-256 해시, 모든 JAR 내 호스트 `beatoraja` 클래스 0건, `tool.json` 매니페스트 및 `"lib/*"` 클래스패스, 번들 문서, 라이선스 고지, 재현 가능한 아카이브 불변식)을 100% 검증합니다.
- **v1 → v2 업그레이드·고아 핀·부분 `sourceCid` 정리 (PR `#60` 범위):** `legacyUnattributed` 격리를 약화시키지 않으면서 v1→v2 상태 마이그레이션, 고아 핀 처리, 부분 설치 `sourceCid` 정리를 완료합니다.
- **문서 및 번들 검증:** `verifyBundleDocs` 깨진 링크 0건을 유지하고 릴리스 핵심 문서의 영·한 동기화를 보장합니다.

### 2.4 검증 게이트 및 7대 동결 불변식

`v0.1.0` 태그 전 아래 명령이 경고 없이 100% 통과해야 합니다:

```bash
./gradlew --no-daemon check distZip --warning-mode all
```

동시에 다음 **7대 동결 아키텍처 불변식**을 100% 준수해야 합니다:

1. **독립 Java 17 + JavaFX 17 Modena** — Swing 회귀 금지; `--stdio` 및 `--cli`는 JavaFX를 로드하지 않습니다.
2. **호스트 `beatoraja` 클래스 비계약** — 프로세스 격리 외부 도구(`tool.json` + NDJSON JSON-RPC 2.0); `verifyJarExcludesHostApi` 통과.
3. **고정된 무전이 런타임 의존성** — `chick-pkg.jar`, `gson-2.15.0.jar`, `tomlj-2.2.0.jar` 정확히 3개만 포함(`verifyDistZip` SHA-256 검증).
4. **2계층 TUF-lite 키 분리** — 오프라인 `publisher` 키는 `<dataDir>/keys/` 외부나 Kubo로 절대 내보내지 않으며, 선택적 2계층 `package` IPNS 포인터 키만 루프백 또는 HTTPS+Bearer + 피어 변경 확인 게이트를 거쳐 Kubo에 등록합니다.
5. **락 계층 및 읽기 전용 기동** — 엄격한 `L1 -> L0` 락 순서, GUI 창 열기 시 Kubo RPC 0회, 읽기 전용 기동(`initialize` 및 GUI 시작 시 무조건적 WAL 자동 재생 금지).
6. **`legacyUnattributed` v1 핀 격리 및 MFS CID 가드** — v1 마이그레이션 핀은 격리·보호 상태를 유지하며, 모든 MFS 쓰기·삭제는 `files/stat`로 실제 CID를 확인합니다.
7. **엄격한 Fail-Closed 코덱 및 패키지 경계** — RFC 8259 엄격 JSON(`JsonCodec`), TOML v1.0 엄격 파싱(`TomlCodec` `Keep.LAYOUT`), 비순환 내부 패키지 DAG(`verifyArchitectureBoundaries`).

---

## 3. Track B — `v0.1.x` 비기능·운영 개선 (기능 확정 이후 이연)

아래 항목은 `v0.1.0` 기능 및 와이어 포맷 태그 확정 **이후**로 명시적으로 이연합니다:

- **`L0` 락 세분화 및 동시성·처리량 개선:** 동기화·다운로드 전송 중 `L0` 점유 시간 축소 및 세분화(비기능).
- **IPNS `resolveName` `nocache` 및 게시·조회 지연 최적화:** IPNS 해석 캐시 정책 및 게시/조회 지연 개선(비기능).
- **`KeySyncBackend` (`drive.appdata` PKCE):** 오프라인 암호화 경계를 유지하기 위해 `chickpkg.crypto` 외부 모듈에 배치하는 외부 키 백업 백엔드.
- **JavaFX GUI 인라인 drift 복구 UX 및 추가 로컬라이제이션 개선:** `DRIFT_*` 상태 인라인 복구 동작 및 UI/번역 다듬기.
- **퍼블리셔 키 교체(rotation) 체인 및 선택적 `expires_at` 경고 활성화:** 다세대 발행자 키 교체 검증과 `chick-pkg-sig-v4`의 `expires_at_epoch_ms` 슬롯 기반 경고 활성화.

---

## 4. Track C — `v0.2+ (Stage 2)` 런타임 구현 (이연, 스키마는 Track A 선확정)

아래 런타임 기능은 `v0.2+`로 이연하며, 2파일 스키마 계약은 Track A에서 `schemaVersion = 1`로 선확정합니다:

- **`[[subpackages]]` 자동 재귀 원격 동기화 런타임 구현:** 선언된 하위 패키지의 재귀 취득, 신뢰 체인 평가, 연동 설치 실행.
- **`[sabun]` 오버레이 병합·충돌 해결 런타임 구현:** 베이스 패키지 위에 차분/사분 패키지를 자동 중첩하고 충돌 정책을 적용하는 엔진.
- **로컬 콘텐츠 주소 지정 저장소(CAS) 및 하드링크 중복 제거:** `ipfs/` 하위의 공유 로컬 오브젝트 저장소 및 패키지 간 하드링크 중복 제거.

---

## 5. 열린 PR 백로그(`#54`–`#68`) 트리아지 규칙

열린 PR 백로그(`#54`–`#68`)의 범위 확산과 병합 충돌을 방지하기 위해 다음 규칙을 적용합니다:

1. **`v0.1.0` 태그 전 Track A PR만 선별·병합:** Track A 산출물(순수 2파일 루트, `chick-pkg-sig-v4`, Stage 2 스키마 선확정, 레거시 메타데이터 폴백 제거, Kubo 스트리밍 제한 정리, `verifyDistZip` 10/10 게이트, v1→v2 업그레이드·고아 핀·부분 `sourceCid` 정리, 문서·명세 동기화)에 해당하는 PR만 선별·리베이스하여 `v0.1.0` 태그 전에 병합합니다.
2. **Track B·C PR은 마일스톤 라벨로 이연:** `L0` 락 최적화, RPC/IPNS 지연 튜닝, GUI 인라인 drift UX, `KeySyncBackend`, Stage 2 런타임 PR은 `v0.1.x`(Track B) 또는 `v0.2+`(Track C) 마일스톤 라벨을 부여하여 `v0.1.0` 태그 이후로 이연합니다.
3. **종결된 정책 결정 유지:** 이미 기각된 방향(Swing 회귀, 관대한 JSON 폴백, 기동 시 무조건적 WAL 자동 복구, `legacyUnattributed` 자동 해제, Stage 2 재귀 동기화 조기 도입)은 재개하지 않습니다.

---

## 6. 관련 문서

- [문서 개요 (`docs/README.md`)](README.md)
- [패키지 포맷 레퍼런스 (`docs/package-format.md`)](package-format.md)
- [게시 및 서명 가이드 (`docs/publishing.md`)](publishing.md)
- [호스트 프로토콜·상태·CLI (`docs/protocol.md`)](protocol.md)
- [규범적 오픈 명세 (`specs/README.md`)](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/README.md)
- [Spec 01 — 패키지 포맷](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/01-package-format-spec.md)
- [Spec 04 — 동기화·WAL·상태](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/04-sync-wal-and-state-spec.md)
