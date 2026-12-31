<!-- Translation Source: specs/README.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# chick-pkg 공개 명세 모음 (Open Specification Suite)

| 필드 | 값 |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-00` (Suite Index) |
| 상태 | Draft / v0.1.0 구현 완료 |
| 스키마/프로토콜 버전 | Host protocol `1` · `state.json` `schemaVersion` `2` (`1` 읽기 지원) · `tx.journal` `schemaVersion` `3` (`2` 읽기 지원) · `tool.json` `manifestVersion` `1` · `chick-pkg-index.json` `schemaVersion` `1` · `chick-pkg-sig.json` `schema` `1` |
| 참조 구현 | `chick-pkg` 0.1.0 (Java 17, `src/main/java/chickpkg/`) |

## 1. 목적

`chick-pkg`는 로컬 Kubo 노드를 통해 IPFS 상에서 BMS 차트 패키지를 배포하고 프로세스 격리 외부 도구로서 리듬 게임 호스트와 연동합니다. 이 명세 모음은 제3자가 Java 소스를 읽지 않고도 상호운용할 수 있도록 참조 구현의 동작을 규범적이고 구현 독립적인 계약으로 정의합니다.

- **패키지 제작자(Package producers)** 는 모든 준수 클라이언트가 동일하게 설치할 수 있는 패키지를 빌드, 서명 및 게시할 수 있습니다.
- **난이도표 관리자(Difficulty-table maintainers)** 는 레거시 IPFS 힌트를 계속 발행하면서 준수 클라이언트가 이를 어떻게 해석, 검증 및 배치하는지 정확히 알 수 있습니다.
- **호스트 통합자(Host integrators)** 는 어떤 `chick-pkg` 클래스도 링크하지 않고 안정적인 NDJSON JSON-RPC 2.0 계약을 통해 도구를 구동할 수 있습니다.
- **대체 IPFS 클라이언트 및 도구 작성자** 는 동기화기, 충돌 복구 저널, 영속 상태 및 Kubo 핀/MFS 소유권 모델을 재구현하면서도 참조 구현과 상태 호환성을 유지할 수 있습니다.

명세와 참조 구현이 일치하지 않는 경우 그 불일치는 둘 중 하나의 결함이며 보고되어야(`SHOULD`) 합니다. 해결되기 전까지는 최신 태그된 참조 구현의 동작이 권위를 가집니다.

## 2. 명세 색인

| ID | 문서 | 범위 |
| --- | --- | --- |
| 01 | [패키지 포맷](./01-package-format-spec.md) | `chick-pkg.toml` 메타데이터, 파생 `chick-pkg-index.json` 인덱스, `chick-pkg.json` 매니페스트, 파일 카테고리, 리프 차트 추적, BGA 분류, 예약 메타데이터 이름, 경로 규칙, 한도. |
| 02 | [서명 및 신뢰](./02-signing-and-trust-spec.md) | Ed25519 키와 스코프, `chick-pkg-sig.json` 봉투, 파일 다이제스트, IPNS 신원 바인딩, 롤백 및 서명자 변경 거부, 스냅샷 vs 구독 신뢰, 오프라인 자체 검증. |
| 03 | [호스트 프로토콜](./03-host-protocol-spec.md) | `tool.json`(`song.download`, `library.notify`, `chart.resolve`), 프로세스 격리, `--stdio` NDJSON JSON-RPC 2.0, 4단계 `download` 순서, 읽기 전용 `chart.resolve`, 오류 코드, 레거시 난이도표 IPFS 힌트, `--cli`(`lookup`, `verify-offline` 포함), `--gui`. |
| 04 | [동기화, WAL 및 상태](./04-sync-wal-and-state-spec.md) | 3-way diff, 인덱스 동기화(`full_install` / `index_only`), 4단계 `tx.journal` 및 `PARTIAL_APPLY`, `state.json` v2, `config.toml`(`source_kind`, `mode`), 구독별 인덱스·서명·stat-cache 아티팩트, Kubo RPC 전송, 핀/MFS 소유권, 대조(reconciliation), 진단 로깅. |

관련 비규범 문서:

- [프로젝트 README](../../README.md) — 개요, 설치 및 빌드.
- [문서 색인 (한국어)](../../docs/ko/README.md) — 가이드, 아키텍처 및 UML ([영문 원문](../../docs/README.md)).
- [영문 원문 명세 색인](../README.md) — 본 명세 모음의 영문 정본.

## 3. 준수 언어 (Conformance Language)

이 명세 모음의 키워드 `MUST`, `MUST NOT`, `REQUIRED`, `SHALL`, `SHALL NOT`, `SHOULD`, `SHOULD NOT`, `RECOMMENDED`, `MAY`, `OPTIONAL`은 모두 대문자로 표기된 경우에 한하여 [RFC 2119](https://www.rfc-editor.org/rfc/rfc2119) 및 [RFC 8174](https://www.rfc-editor.org/rfc/rfc8174)에 기술된 대로 해석됩니다.

### 3.1 준수 클래스

| 클래스 | 정의 | 적용 명세 |
| --- | --- | --- |
| **Producer** | 패키지 디렉터리, 메타데이터, 매니페스트 및 서명을 생성합니다. | 01, 02 |
| **Client** | 패키지를 해석, 검증, 설치, 업데이트 및 제거하며 로컬 상태를 소유합니다. | 01, 02, 04 |
| **Tool** | 호스트 프로토콜(`--stdio`)과 실행 모드(`--cli`, `--gui`)를 노출하는 Client입니다. | 03 (+ Client) |
| **Host** | Tool을 실행하고 호스트 프로토콜로 통신합니다. | 03 |

컴포넌트는 해당 클래스에 나열된 명세의 모든 `MUST`/`MUST NOT` 요구 사항을 충족하면 그 클래스를 준수합니다. `SHOULD` 요구 사항은 문서화된 사유가 있을 때만 벗어날 수 있습니다(`MAY`). *informative* 또는 *Implementation note*로 표시된 절은 비규범적입니다.

### 3.2 준수 수준

- **Level 1 — 상호운용(Interoperable):** 적용 명세의 모든 `MUST` 요구 사항 충족.
- **Level 2 — 권장(Recommended):** Level 1 + 모든 `SHOULD` 요구 사항 충족.
- **Level 3 — 참조 동등(Reference-equivalent):** Level 2 + 명세에 명시된 모든 상수, 타임아웃 및 한도(바이트 상한, 재시도 일정, 배치 크기, 데드라인) 충족.

## 4. 버저닝 정책

### 4.1 버전 식별자

아래 표는 주요 버전 관리 아티팩트를 나열합니다. 모든 형식이 버전을 가지는 것은 아닙니다(`config.toml`과 대기 차트 아웃박스 `pending-added.jsonl`은 버전 필드가 없음). 버전 검증은 형식별로 다릅니다. 참조 키스토어는 로드 시 해당 필드를 검증하지 않고 `schema: 1`을 기록합니다.

| 아티팩트 | 필드 | 현재 값 | 읽기 시 허용 값 |
| --- | --- | --- | --- |
| Host protocol | `initialize.params.protocolVersion` | `1` | Host는 반드시(`MUST`) 정수 `1`을 전송해야 함; 참조 데몬은 누락되거나 비정수인 값을 미지정으로 취급하고 파싱된 부호 있는 64비트 정수의 하위 32비트를 `1`과 비교함([Spec 03 §2.4](./03-host-protocol-spec.md#24-initialize) 참고) |
| `tool.json` | `manifestVersion`, `rpc.protocol` | `1`, `[1]` | — (Tool이 작성하고 Host가 읽음) |
| `tool.json` | `capabilities["song.download"]`, `capabilities["library.notify"]`, `capabilities["chart.resolve"]` | `[1]`, `[1]`, `[1]` | — (Host는 `initialize`가 아니라 매니페스트에서 이를 읽음) |
| `chick-pkg-index.json` | `schemaVersion` | `1` | `1`만 허용 (정확한 정수, [Spec 01 §6](./01-package-format-spec.md#6-파생-패키지-인덱스--chick-pkg-indexjson)) |
| `chick-pkg-sig.json` | `schema` | `1` | `1`만 허용 ([Spec 02 §3](./02-signing-and-trust-spec.md#3-서명-봉투--chick-pkg-sigjson)) |
| `state.json` | `schemaVersion` | `2` | `1`, `2` (누락 시 `1`로 취급) |
| `tx.journal` | `schemaVersion` | `3` | `2`, `3` (복구를 위해 반드시(`MUST`) 존재해야 함) |

### 4.2 Fail-Closed 버전 게이트

1. 영속 문서의 버전 필드(`state.json` `schemaVersion`, `tx.journal` `schemaVersion`)는 모든 도메인 역직렬화 전에 파싱된 JSON 트리에서 **정확한 JSON 정수**(어휘 형식 `-?(0|[1-9][0-9]*)`, 부호 있는 64비트 정수 범위 내)로 검증되어야(`MUST`) 합니다. 문자열(`"2"`), 소수(`2.0`), 지수(`2e0`), 불리언, `null` 및 오버플로 값은 반드시(`MUST`) 거부되어야 합니다. 이 정확한 정수 게이트는 `initialize.protocolVersion` 핸드셰이크에는 적용되지 않으며, 더 느슨한 참조 동작은 [Spec 03 §2.4](./03-host-protocol-spec.md#24-initialize)에 기술되어 있습니다.
2. 알 수 없는 **미래** 버전을 만난 리더는 반드시(`MUST`) 해당 아티팩트를 거부해야 하며, 이를 수정·마이그레이션·덮어쓰기·삭제하거나 그 내용에 기반한 어떤 파일시스템 변경도 수행해서는 안 됩니다(`MUST NOT`).
3. 리더는 이전 버전을 수락하고 메모리에서 마이그레이션할 수 있습니다(`MAY`). 마이그레이션을 영속화할 때는 소유 명세에 지정된 대로 이전 파일을 보존해야(`MUST`) 합니다(예: `state.json.v1.bak`).

### 4.3 가산적 진화 (Additive Evolution)

1. 메이저 버전 내의 변경은 반드시(`MUST`) 가산적(additive)이어야 합니다: 새로운 선택적 키, 출력 전용 위치의 새로운 enum 값, 새로운 RPC 메서드. 기존 키 이름, 값 타입 및 오류 코드 의미는 변경되어서는 안 됩니다(`MUST NOT`).
2. 리더는 인바운드 JSON-RPC `params`의 알 수 없는 키를 무시해야(`MUST`) 하며, 영속 문서를 재작성할 때 알 수 없는 최상위 키를 보존해야(`MUST`) 합니다(`state.json` 최상위 키; `config.toml` 주석, 레이아웃 및 알 수 없는 키/테이블). `state.json`의 경우 알 수 없는 최상위 키는 키와 디코딩된 값으로 보존되며 JSON 포맷팅과 숫자 어휘 표현은 보존되지 않습니다. 부호 있는 64비트 범위에 들어가는 정수 토큰은 정확히 유지되며, 그 외 숫자 토큰은 유한 double로 변환되어 정밀도가 손실될 수 있습니다.
3. 알 수 없는 JSON-RPC 메서드는 반드시(`MUST`) `-32601`(요청)을 반환하거나 무시(알림)되어야 하며 Tool을 종료해서는 안 됩니다(`MUST NOT`).

## 5. 외부 의존성 및 코덱 격리

참조 구현은 다음을 보장하며, 대체 구현도 동등한 속성을 제공해야(`SHOULD`) 합니다.

1. **호스트 클래스 계약 0.** Tool의 배포 가능 JAR에는 호스트 애플리케이션 클래스(`bms/player/beatoraja/` 항목, 멀티 릴리스 `META-INF/versions/*/` 경로 포함)가 전혀 없으며, Host는 Tool 코드를 자신의 클래스 로더에 절대 로드하지 않습니다. 모든 연동은 프로세스 경계를 통해 이루어집니다(Spec 03 참고).
2. **고정된 런타임 라이브러리.** 런타임 클래스패스는 정확히 세 개의 JAR(`chick-pkg.jar`, `gson-2.15.0.jar`, `tomlj-2.2.0.jar`)로 구성됩니다. 두 개의 서드파티 JAR은 빌드 시 고정된 SHA-256 다이제스트로 검증됩니다.
   - `gson-2.15.0.jar` — `96d3dd843dc2911de01cdabcd50064cb9e860353102a0a78c96fd833d396fc7d`
   - `tomlj-2.2.0.jar` — `e1fc98734f3b4285b4f87d1f1f473300c83791f2fb406feb86bca67e371896e7`
3. **코덱 캡슐화.** 모든 JSON 파싱 및 직렬화는 단일 엄격 코덱(`chickpkg.json.JsonCodec`)을 통과하고 모든 TOML은 단일 코덱(`chickpkg.toml.TomlCodec`)을 통과합니다. 다른 어떤 모듈도 코덱 라이브러리 타입을 참조하지 않으며 이는 빌드 타임 경계 검사로 강제됩니다. 따라서 코덱 라이브러리를 교체해도 이 명세 모음에 정의된 어떤 와이어 또는 디스크 형식도 변경되지 않습니다.
4. **엄격 JSON 프로필.** 이 명세 모음에 정의된 모든 JSON 문서는 중복 객체 키 거부, 최대 중첩 깊이 64, 비유한 숫자 거부, 후행 콘텐츠 거부, 부호 있는 64비트 정수 범위 내 정수 토큰의 정확한 보존(그 외 숫자 토큰은 유한 double로 디코딩)이 적용된 엄격 모드의 RFC 8259 JSON입니다. 직렬화는 HTML 이스케이핑을 비활성화(`<`, `>`, `&`, `=`, `'`를 리터럴로 출력)하고 `null` 값을 명시적으로 직렬화합니다.
5. **엄격 TOML 프로필.** TOML 문서는 TOML v1.0으로 파싱됩니다. 모든 파싱 오류는 파일을 재작성하지 않고 fail-closed 거부를 유발해야(`MUST`) 합니다.
