<!-- Translation Source: specs/01-package-format-spec.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# 패키지 포맷 (Package Format)

| 필드 | 값 |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-01` |
| 상태 | Draft / v0.1.0 구현 완료 |
| 스키마 버전 | `chick-pkg.toml` `schema = 1` · `chick-pkg.json` `schemaVersion = 1` · `chick-pkg-index.json` `schemaVersion = 1` |
| 참조 구현 | chick-pkg v0.1.0 (Java 17), [package code](../../src/main/java/chickpkg/pkg/), [ChickPkgIndex](../../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PathSafety](../../src/main/java/chickpkg/ipfs/PathSafety.java), [TomlCodec](../../src/main/java/chickpkg/toml/TomlCodec.java), [JsonCodec](../../src/main/java/chickpkg/json/JsonCodec.java) |

## 1. 범위 및 용어

대문자 키워드 `MUST`, `MUST NOT`, `SHOULD`, `SHOULD NOT`, `MAY`는 [명세 색인](./README.md)에 정의된 RFC 2119 의미를 가집니다. **Producer**는 디렉터리 트리를 제공합니다. **Client**는 **패키지 루트(package root)** 기준 정규화 경로를 키로 하는 **페이로드 파일(payload files)** 의 인덱스를 파생하거나 읽습니다. **곡 디렉터리(song directory)** 는 보존된 차트 파일을 최소 하나 직접 포함합니다. **서브패키지(subpackage)** 는 상위 트리 내에 별도의 신원과 경계를 가집니다.

원격 루트를 읽을 때 Client는 다음 순서에서 처음 해당하는 표현을 선택해야(`MUST`) 합니다.

1. 디렉터리가 아닌 `chick-pkg-index.json`은 파생 패키지 인덱스를 제공합니다(6절). 이 경우 Client는 트리를 순회하는 대신 여기서 파일 목록을 읽습니다.
2. 그렇지 않고 디렉터리가 아닌 `chick-pkg.toml`이 있으면 분류 대상 트리를 정의합니다(2절, 4–5절).
3. 그렇지 않고 디렉터리가 아닌 `chick-pkg.json`이 있으면 명시적 인덱스를 제공합니다(3절).
4. 그렇지 않으면 서명되지 않고 신뢰되지 않은 루트를 레거시 평면 트리로 읽을 수 있습니다(`MAY`). 그 파일 집합은 비어 있지 않아야(`MUST`) 합니다. Client는 차트 확장자에 따라 `CHART`, 그 외에는 `OTHER`를 부여하며 `preserve = false`, 버전 `legacy`, 그리고 로컬에서 공급된 ID와 이름을 사용합니다.

표현을 선택할 때 루트 메타데이터 이름은 대소문자를 구분합니다. `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`의 다른 모든 대소문자 철자는 예약 경로이며 거부됩니다(5.1절). 선택된 표현에서 실패가 발생하면 처리를 중단해야(`MUST`) 합니다. 서명에는 매니페스트가 필요하며 신뢰 소스에는 서명이 필요합니다([서명 및 신뢰](./02-signing-and-trust-spec.md) 참고). 표준 게시기는 분류된 TOML 트리와 파생 `chick-pkg-index.json`(6절) 및 `chick-pkg-sig.json`을 업로드합니다. 명시적 `chick-pkg.json` 매니페스트는 생성하지 않습니다.

이 명세 전반에서 정규식은 별도 명시가 없는 한 전체 입력과 일치합니다. Trimming은 Java `String.trim()`, 빈 값 검사는 `String.isBlank()`, 소문자 변환은 `Locale.ROOT`를 사용합니다. Java 문자열의 길이는 UTF-16 코드 단위로 셉니다.

## 2. 제작자 메타데이터 — `chick-pkg.toml`

### 2.1 파싱 및 필드

Producer는 유효한 UTF-8로 TOML v1.0을 출력해야(`MUST`) 합니다. 참조 구현에서 로컬 읽기는 잘못된 UTF-8에서 실패합니다. 원격 읽기에서는 `KuboClient.catString`이 파싱 전에 잘못된 바이트 시퀀스를 U+FFFD로 치환합니다.

리더는 null 입력과 중복 정의를 포함한 모든 구문 오류를 거부해야(`MUST`) 합니다. 참조 구현은 TomlJ를 사용하며 `hasErrors()`가 참이면 전체 결과를 거부하고 부분 파싱을 절대 사용하지 않습니다.

타입 지정 읽기는 **fail-closed**입니다. 잘못된 TOML 타입으로 존재하는 키는 반드시(`MUST`) 오류로 거부되어야 하며 누락으로 취급되거나 기본값으로 대체되어서는 안 됩니다(`MUST NOT`). 오직 누락된 키만 기본값을 선택합니다. 문자열 리스트는 모든 요소가 문자열인 배열입니다. 배열이 아닌 값이나 문자열이 아닌 요소를 포함하는 배열은 오류입니다. 테이블 값 키(`[bga]`, `[preserve]`, `[sabun]`, `[ignore]`)의 값이 테이블이 아니면 오류입니다. 알 수 없는 루트 키와 `[bga]`, `[preserve]`, `[sabun]` 내부의 알 수 없는 키는 분류에 영향을 주지 않습니다. `[ignore]` 내부의 알 수 없는 키는 거부됩니다(아래 참고).

| 루트 키 | 타입 | 요구 사항 또는 기본값 |
| --- | --- | --- |
| `schema` | integer | 필수. 전체 정수 폭에서 정확히 `1`이어야(`MUST`) 함. |
| `id` | string | 필수. trimming 없이 `[a-z0-9][a-z0-9-]{0,63}`과 일치해야(`MUST`) 함. |
| `name` | string | 누락 또는 공백 시 `id` 선택. 패키지 이름(4절)으로 검증. |
| `version` | string | 기본값 `""`. trimming 안 함. 빈 문자열 허용 또는 아래 버전 문법 필수. |
| `authors` | string list | 루트 키 전용. 기본값 `[]`. |
| `event` | string | 루트 키 전용. 기본값 `""`. |
| `preserve_stagefile` | boolean | 기본값 `true`. 자동 BGA 감지 중 정확한 프레젠테이션 참조를 보호. |
| `absorb_nested` | boolean | 기본값 `false`. 미선언 중첩 루트 제어(5.1절). |
| `key_scope` | string | 누락 시 선택한 서명 키의 스코프를 상속. 존재할 경우 trimming이나 대소문자 변환 없이 정확히 문자열 `publisher` 또는 `package`여야(`MUST`) 함. 공백이나 다른 철자는 상속되지 않고 거부됨. |

레거시 `[meta]` 테이블은 더 이상 읽지 않습니다. `[meta]` 아래에만 `authors`나 `event`를 제공하는 루트 문서는 `[]`와 `""`를 산출합니다. 메타데이터 편집기는 파일을 재작성할 때 이러한 레거시 항목을 제거합니다(2.3절).

버전 문법은 단일 형식만 존재합니다. 레거시 압축 `YYYYMMDD` 형식은 허용되지 않습니다. 정확한 패턴은 다음과 같습니다.

```regex
\d+-(\d{1,2})-(\d{1,2})(?:-[A-Za-z0-9._-]+)?
```

숫자는 ASCII입니다. Producer는 `<year>-<month>-<day>-<tag>`를 사용하거나 태그와 하이픈을 생략해야(`SHOULD`) 합니다(예: `2026-1-5-r1` 또는 `2026-12-28`). 월과 일은 0-패딩이 필수 조건이 아니며 각각 1~2자리입니다. 패턴 일치 후 리더는 월 그룹이 `1..12`이고 일 그룹이 `1..31`임을 요구해야(`MUST`) 합니다. 특정 월의 일수나 연도는 검사하지 않습니다. `2026-13-1`이나 `2026-1-0`처럼 범위를 벗어난 값은 거부됩니다. 버전은 TOML 문자열로 인코딩되도록 반드시(`MUST`) 따옴표로 묶어야 합니다. 메타데이터 편집기는 비어 있지 않은 버전을 요구합니다(2.3절).

| 테이블 | 키 | 문자열 리스트 의미 (기본값 `[]`) |
| --- | --- | --- |
| `[bga]` | `include`, `exclude` | 자동 분류 후 BGA 선택 강제 또는 해제. 각 요소는 glob(5.1.1절). |
| `[preserve]` | `paths` | 일치하는 경로에 파일별 `preserve` 플래그 설정. 각 요소는 glob. |
| `[sabun]` | `org_md5` | 서술적 베이스 차트 참조. TOML 리더는 해시를 검증하거나 오버레이 병합을 유발하지 않음. |
| `[ignore]` | `patterns` | 추가 제외 패턴. 각 요소는 glob. `patterns`가 유일하게 지원되는 키임. 이전의 `paths`를 포함해 `[ignore]` 내 다른 모든 키는 반드시(`MUST`) `Only [ignore].patterns is supported`로 거부되어야 함. 키 간 폴백 없음. |

### 2.2 구성 — `[[subpackages]]`

각 배열 멤버는 테이블이어야(`MUST`) 합니다. `subpackages`가 없으면 참조 없음으로 처리합니다. 존재하지만 테이블 배열이 아닌 값은 오류입니다. 아래 각 필드는 존재할 때 문자열이어야(`MUST`) 합니다(잘못된 타입은 오류). 각 값을 trimming한 뒤 다음 규칙을 적용합니다.

| 키 | 규칙 |
| --- | --- |
| `id` | 필수. trimming 후 루트 ID 정규식 적용. ID는 고유해야(`MUST`) 함. |
| `path` | `path`가 누락된 경우에만 trimming된 자식 ID 사용. 비문자열 값과 명시적 공백 문자열 거부. 4절에 따라 정규화. 정규화된 경로는 소문자 변환 후 고유해야(`MUST`) 함. |
| `cid` | 기본값 `""`. 비어 있지 않은 값은 정확한 스냅샷을 고정하며 아래 CID 패턴과 일치해야(`MUST`) 함. |
| `ipns` | 기본값 `""`. 비어 있지 않은 값은 리터럴 `k51`로 시작해야(`MUST`) 함. |
| `public_key` | 기본값 `""`. 비어 있지 않은 값은 Java 기본 Base64로 정확히 32바이트로 디코딩되어야(`MUST`) 함. |

```regex
Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,100}
```

trimming 후 `ipns`와 `public_key`는 U+0020 미만 문자나 Java `Character.isWhitespace` 문자를 포함해서는 안 됩니다(`MUST NOT`). CID 검사는 어휘적 검사입니다. TOML 파싱은 IPNS 접두사만 검사하며 키 파생과 비교는 체인 검증으로 미룹니다.

검증 가능한 자식을 선언하는 Producer는 고정 `cid` 또는 동적 `ipns`, `public_key`, 혹은 두 동적 필드 모두를 제공해야(`MUST`) 합니다. 파서는 고정 필드와 동적 필드가 혼재된 경우를 거부해야(`MUST`) 합니다. 셋 다 비어 있으면 파서는 **미해결(unresolved)** 경계를 유지합니다. 해당 자식의 체인 검증은 실패해야(`MUST`) 하며, Producer는 미해결 참조를 하나라도 포함한 패키지 게시를 거부해야(`MUST`) 합니다(`Cannot publish unresolved subpackages`). 두 동적 필드가 모두 제공된 경우 검증 시 동일한 키를 식별해야(`MUST`) 합니다.

### 2.3 무손실 편집

메타데이터 편집기는 비어 있지 않은 `id`, `name`, `version`을 요구해야(`MUST`) 합니다. 편집 전에 기존 문서를 파싱해야(`MUST`) 하며 정수 `1` 외의 기존 `schema`를 거부해야 합니다. 누락된 `schema`는 보충할 수 있습니다(`MAY`). 루트에서 `schema`, `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile` 및 호출자가 값을 제공한 경우의 `absorb_nested`만 업데이트해야(`MUST`) 하며, 레거시 `meta.authors`와 `meta.event` 항목을 제거합니다. 생략된 `absorb_nested`는 기존 키를 그대로 둡니다. `event`가 null이거나 공백이면 편집기는 `event = ""`를 쓰는 대신 루트 `event` 키를 제거해야(`MUST`) 합니다. 요소나 첨부된 주석이 남아 있지 않을 때만 빈 상위 테이블을 제거할 수 있습니다(`MAY`).

메타데이터 리더(`meta-get`, `PackagePublisher.readMetadata`)는 `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile`, `absorb_nested` 및 파일의 UTF-8 텍스트 SHA-256인 `source_sha256`을 보고합니다. `chick-pkg.toml`이 없는 폴더의 경우 `exists = false`, 제안 기본값(`absorb_nested = false`, `event = ""`, `version`은 패딩 없는 오늘 로컬 날짜 `<year>-<month>-<day>` 뒤에 `-r1`을 붙인 값) 및 빈 `source_sha256`을 보고합니다. 편집기는 이전 `source_sha256`을 기대 해시로 다시 전달할 수 있습니다(`MAY`). 이때 현재 파일의 해시가 다르면 저장은 반드시(`MUST`) `Metadata changed since it was loaded`로 실패해야 합니다. 편집기는 또한 원자적 쓰기 직전에 해시를 재검사해야(`MUST`) 하며 불일치 시 `Metadata changed while saving`으로 실패해야 합니다.

편집기는 무관한 키, 테이블, 순서, 주석 및 빈 줄을 보존해야(`MUST`) 합니다. TomlJ는 `Keep.LAYOUT`을 사용하고 변경되지 않은 값을 건너뛰며, 원본에 CRLF가 포함되면 CRLF를, 그렇지 않으면 LF를 출력합니다. 이는 편집된 값의 철자 변경과 혼합 줄바꿈 정규화를 허용합니다. 교체 전에 편집기는 직렬화 결과를 재파싱하여 요청된 메타데이터와 파싱된 값을 비교해야(`MUST`) 합니다. 불일치는 거부해야(`MUST`) 하며 성공 시 원자적으로 쓰고 저장된 파일을 재파싱합니다. 색인된 TOML의 모든 바이트 변경은 그 해시에 영향을 줍니다.

## 3. 명시적 매니페스트 — `chick-pkg.json`

### 3.1 JSON 프로필 및 루트

Producer는 유효한 UTF-8로 단일 JSON 객체를 출력해야(`MUST`) 합니다. 2.1절과 마찬가지로 로컬 읽기는 잘못된 UTF-8에서 실패하며, 원격 읽기에서는 `KuboClient.catString`이 잘못된 바이트 시퀀스를 U+FFFD로 치환합니다.

리더는 디코딩된 텍스트에 [엄격 JSON 프로필](./README.md)을 적용해야(`MUST`) 하며 단일 객체를 요구합니다. 모든 깊이에서 중복 멤버 이름, 후행 콘텐츠, 비유한 숫자 변환 및 설정된 한도 64를 초과하는 중첩을 거부합니다. 정수 필드는 부호 있는 64비트 범위 내에서 `-?(?:0|[1-9][0-9]*)`와 일치하는 토큰을 요구합니다. 축소(narrowing) 전에 전체 값을 비교합니다. 리더는 스키마 값으로 `1.0`, `1e0`, `"1"`, `4294967297`을 거부해야(`MUST`) 합니다. 선택적 타입 필드는 아래에 별도 명시가 없는 한 타입 불일치 시 폴백 값을 사용합니다.

| 멤버 | 타입 | 규칙 |
| --- | --- | --- |
| `schemaVersion` | integer | 필수, 정확히 `1`. |
| `id`, `name` | strings | 최소 하나는 공백이 아니어야(`MUST`) 함. 누락 또는 공백 `name`은 `id` 사용. 누락 또는 공백 `id`는 해석된 이름 사용. 둘 다 패키지 이름(4절)으로 검증. TOML 슬러그 정규식은 적용되지 않음. |
| `version` | string | 기본값 `"0.0.0"`. TOML 버전 검사나 trimming 없음. |
| `subscription` | string | 기본값 `""`. |
| `files` | array of objects | 필수, 비어 있을 수 있음(`MAY`). 결과 인덱스의 키는 정규화된 파일 경로. |
| `charts` | array of objects | 선택, 기본값 빈 목록. |

### 3.2 파일 및 차트

모든 해시 문자열은 먼저 trimming 및 소문자 변환합니다. 빈 문자열은 누락으로 간주합니다. 비어 있지 않은 MD5는 `[0-9a-f]{32}`와 일치해야(`MUST`) 하고 비어 있지 않은 SHA-256은 `[0-9a-f]{64}`와 일치해야(`MUST`) 합니다. 다른 유효한 해시가 함께 있더라도 잘못된 형식의 공급 해시는 거부합니다.

각 `files` 멤버는 다음 필드를 가진 객체여야(`MUST`) 합니다.

| 멤버 | 타입 | 규칙 |
| --- | --- | --- |
| `path` | string | 필수 정규화 상대 경로(4절). 중복 및 대소문자 충돌 거부. 예약 메타데이터 경로(5.1절)는 `Reserved metadata path in payload`로 거부. |
| `fileSize` | integer | 필수 바이트 수, 0 이상이며 3.3절 한도 적용. |
| `sha256` | string | 필수 파일 바이트의 SHA-256. |
| `category` | string | `chart`, `audio`, `bga` 또는 `other` 출력. 입력 시 trimming 및 소문자 변환. 앞의 셋을 `CHART`, `AUDIO`, `BGA`로 매핑. 그 외 또는 누락 값은 `OTHER`. |
| `preserve` | boolean | 리터럴 `true`만 보존 활성화. 기본값 `false`. |

들어오는 파일과 충돌할 때 `preserve = true`는 내용이 다른 미추적 파일이나 사용자 편집을 제자리에 유지합니다. 변경되지 않은 관리 사본은 여전히 업데이트될 수 있습니다. 이 플래그는 BGA 선택 및 `preserve_stagefile`과 독립적입니다([동기화, WAL 및 상태](./04-sync-wal-and-state-spec.md) 참고).

각 `charts` 멤버는 안전한 `path`와 `md5`, `sha256` 문자열 중 최소 하나를 가진 객체여야(`MUST`) 합니다. 선택적 `org_sha256`은 SHA-256 문자열입니다. 선택적 `org_md5`는 다음과 같이 정규화됩니다.

- 누락 또는 null이면 `[]`. 단일 문자열이면 정규화 후 단일 요소 리스트(비어 있으면 `[]`).
- 배열이면 문자열 요소를 순서대로 정규화하며 빈 문자열과 비문자열 요소를 제거. 중복은 유지.
- 그 외 외부 타입은 거부.

정규화된 `org_md5`가 비어 있지 않거나 정규화 후 `org_sha256`이 존재하면 해당 차트는 차분(diff) 차트입니다. 차분 전용 매니페스트는 최소 하나의 차트를 포함해야(`MUST`) 하며 모든 차트가 차분 차트여야(`MUST`) 합니다. 파서는 차트 경로 고유성, 확장자 검사 또는 `files` 소속 여부를 강제하지 않습니다. 명시적 파일 인덱스가 설치를 제어합니다.

### 3.3 한도 (Limits)

아래 참조 기본값은 상한 포함(inclusive)입니다. Client는 지정된 단계에서 초과를 거부해야(`MUST`) 합니다. 구성 가능한 한도는 독립적으로 적용됩니다. 1 GiB는 2³⁰ 바이트이고 1 MiB는 2²⁰ 바이트입니다.

| 기본값 | 범위 |
| --- | --- |
| 100,000 항목 | `files` 길이 또는 원격 트리 순회로 수집된 파일 수. 별도의 `charts` 개수 검사는 없음. |
| 4 GiB | 단일 색인 파일, 서명된 원격 파일 해시 또는 스테이징 파일 다운로드. |
| 16 GiB | 검사 덧셈(checked addition)으로 계산한 선언 `fileSize` 합계. |
| 8 GiB | 계획 및 누적 패키지 다운로드. 매니페스트 파서 단독으로는 이 예산을 강제하지 않음. |
| 16 MiB | Kubo를 통한 개별 원격 TOML, JSON 매니페스트 또는 서명 읽기. |
| 64 MiB | 원격 TOML 분류를 위한 개별 차트 읽기(단일 파일 한도 및 잔여 차트 읽기 예산도 함께 적용). |
| 16 MiB | 온디맨드 차트 해시 대조 및 단일 파일 레거시 append 다운로드. 더 큰 차트는 온디맨드 해시 요청을 충족할 수 없음. |

원격 차트 읽기는 하나의 다운로드 예산을 공유합니다. 서명된 TOML 검증은 추출 예산과 다운로드 예산 중 더 작은 값 아래에서 모든 분류된 파일을 별도로 해싱합니다. 스테이징 전송은 자체 다운로드 예산을 가집니다. 이 한도들은 로컬 스캔 크기 상한을 부과하지 않습니다.

## 4. 경로 안전성 및 이식성

Producer는 `/` 구분자를 사용하는 루트 기준 UTF-8 상대 경로를 사용해야(`MUST`) 합니다. 리더는 비-ASCII 파일명을 포함해 철자와 대소문자를 보존해야(`MUST`) 합니다. 유니코드 정규화, 음역 또는 파일명 복구는 적용되지 않습니다.

1. null 또는 공백 경로를 거부합니다. 모든 `\`를 `/`로 변환합니다. 선행 `/`(UNC 형식 포함) 및 `^[A-Za-z]:.*`와 일치하는 드라이브 접두사를 거부합니다.
2. 빈 세그먼트를 유지하면서 `/`로 분할합니다. 빈 세그먼트, `.` 및 `..` 세그먼트(반복되거나 끝에 붙은 구분자 포함)를 거부합니다.
3. 마침표 또는 ASCII 공백으로 끝나는 세그먼트를 거부합니다. U+0000~U+001F 및 `< > : " | ? *` 중 하나라도 포함된 세그먼트를 거부합니다. 콜론 금지에는 Windows 대체 데이터 스트림(ADS)이 포함됩니다.
4. `(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\..*)?`와 일치하는 세그먼트(확장자가 붙은 장치 이름 포함)를 거부합니다. 허용된 세그먼트를 `/`로 다시 결합합니다.
5. 전체 정규화 경로를 소문자로 변환했을 때 충돌하는 파일 경로를 거부합니다. Client는 보존된 파일 경로를 CP932(MS932)로 인코딩할 수 없을 때 경고해야(`SHOULD`) 합니다. 이 검사는 파일을 거부해서는 안 됩니다(`MUST NOT`). 인코더를 사용할 수 없으면 경고를 출력하지 않습니다.

리더는 검증 전에 **패키지 이름(package name)** 의 앞뒤 공백을 제거(trim)해야(`MUST`) 합니다. 정리된 이름은 1~128 UTF-16 코드 단위여야(`MUST`) 하고 세그먼트 규칙을 통과해야 하며 `.`로 시작해서는 안 됩니다. 또한 두 구분자와 Java `\p{Cntrl}` 문자도 금지합니다. 128단위 한도는 패키지 이름에 적용됩니다. `PathSafety`는 일반 상대 경로에 대해 숫자 길이 또는 깊이 상한을 두지 않습니다.

파일시스템 작업은 반드시(`MUST`) 신뢰 기준 디렉터리 엄격 하위로 경로를 해석해야 합니다. 링크를 따라가지 않고 기준 디렉터리와 존재하는 각 구성 요소를 검사합니다. 심볼릭 링크 및 `isOther()`로 보고되는 항목(reparse point로 노출되는 junction 포함)을 거부합니다. 정규화 포함 여부를 확인하고 가장 깊은 기존 구성 요소의 실제 경로(`real path`)가 실제 기준 디렉터리 안에 머무르는지 검증합니다. 기존 패키지 디렉터리의 경우 그 실제 경로는 신뢰 디렉터리의 엄격한 하위(strict descendant)여야(`MUST`) 합니다.

## 5. TOML 파일 인덱스 파생

### 5.1 경계 및 2단계 제외

**패키지 포함 경계.** 로컬 Producer는 일반 파일 `chick-pkg.toml`을 포함하는 디렉터리에서 시작해야(`MUST`) 합니다. 패키지는 옆에 차트 파일이 있는지 여부와 관계없이 그 루트 아래 임의 깊이의 모든 일반 파일을 포함합니다. 여기에는 차트, 오디오, 정적 이미지, 동영상, 루트 `README` 및 기타 제작자 번들 부가 파일이 포함됩니다. 루트 `chick-pkg.toml` 역시 색인된 파일입니다. 유일한 제외 대상은 아래의 내장 및 제작자 제외, 중첩 패키지 루트와 선언된 서브패키지 디렉터리(아래), 그리고 루트의 파생 인덱스 및 서명 파일입니다. 빈 디렉터리는 파일을 담지 않으므로 보존되지 않습니다. 5.2절의 곡 디렉터리는 자동 BGA 분류를 위해 어느 디렉터리가 파일을 *소유*하는지만 결정하며 포함 필터가 아닙니다.

**예약 루트 메타데이터 이름.** 첫 번째 정규화 세그먼트가 대소문자를 무시하고 `chick-pkg.toml`, `chick-pkg-index.json` 또는 `chick-pkg-sig.json`과 같은 경로는 *예약 메타데이터 경로*(`PathSafety.isReservedMetadataPath`)입니다. 이 술어는 이 세 루트 이름의 모든 대소문자 변형을 페이로드로 거부합니다. 동일한 술어가 TOML 스캔, JSON 매니페스트, 파생 인덱스 및 원격 트리에 적용됩니다. 패키지 루트에서는 정확한 소문자 일반 파일 `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`만 적법합니다. 대소문자 무시로 예약 이름과 일치하지만 디렉터리, 비일반 파일 또는 다른 철자(예: `CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json`, `Chick-Pkg.toml`)인 로컬 루트 항목은 반드시(`MUST`) `Non-canonical reserved metadata path`로 스캔을 실패시켜야 합니다. 이러한 항목을 포함하는 원격 루트 목록은 반드시(`MUST`) `Reserved metadata path`로 거부되어야 합니다. 원격 트리 순회나 JSON `files[].path`가 예약 경로를 일반 페이로드로 산출하면 반드시(`MUST`) `Reserved metadata path in payload`로 거부되어야 합니다. 첫 세그먼트가 예약 이름인 파생 인덱스 `files[].path`는 반드시(`MUST`) `Reserved or non-normalized index path`로 거부되어야 합니다(6.2절). TOML 트리 루트의 정확한 소문자 `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json` 파일은 페이로드가 아닌 메타데이터로 처리됩니다. 구독 Client는 설치된 패키지 디렉터리 내부에 `chick-pkg-index.json`이나 `chick-pkg-sig.json`을 작성해서는 안 되며(`MUST NOT`) 자신의 데이터 디렉터리에 보관합니다([동기화, WAL 및 상태](./04-sync-wal-and-state-spec.md#36-구독별-아티팩트)).

**데이터 디렉터리 격리.** 플러그인 데이터 디렉터리가 주어진 로컬 스캔은 두 디렉터리 중 하나가 다른 하나의 내부에 있을 때 반드시(`MUST`) `Package and data directories must not overlap`으로 실패해야 합니다. 이 검사는 어휘적 절대 경로와 실제 경로 모두를 비교합니다(아직 생성되지 않은 데이터 디렉터리의 가장 가까운 기존 조상을 먼저 해석). 따라서 양방향입니다: 데이터 디렉터리는 패키지 디렉터리의 하위여서는 안 되며(`MUST NOT`), 패키지 디렉터리도 데이터 디렉터리의 하위여서는 안 됩니다(`MUST NOT`). 서명, 게시 및 `scan-local`이 데이터 디렉터리를 제공합니다. 데이터 디렉터리 없이 수행하는 스캔은 이 검사만 건너뜁니다.

로컬 순회는 항목을 건너뛰기 전에 마주치는 모든 항목의 링크 여부를 검사합니다. 로컬 및 원격 TOML 순회 모두 `absorb_nested = true`이더라도 선언된 서브패키지 디렉터리를 대소문자 무시 상대 경로 기준으로 제외해야(`MUST`) 합니다. 일반 `chick-pkg.toml`을 포함하는 미선언 하위 디렉터리는 기본적으로 별도 루트입니다. 흡수가 활성화된 경우 상위 규칙 아래에서 그 내용을 순회하고 자체 TOML만 생략합니다. 두 순회 모두 중첩 `chick-pkg.toml` 파일을 대소문자 무시로 감지하고 제외합니다.

곡 탐색 전에 다음 제외를 적용합니다.

1. **내장 제외(Built-in).** 대소문자를 무시하고 점 디렉터리와 이름이 `.DS_Store`, `Thumbs.db`, `desktop.ini`이거나 `._`, `.beatoraja-`로 시작하는 파일을 건너뜁니다. 두 순회 모두 정확한 루트 파일 `chick-pkg-index.json`과 `chick-pkg-sig.json`을 생략합니다. 루트 아래에 그 이름을 가진 파일은 일반 페이로드이며, 루트에서 대소문자만 다른 철자는 스캔을 실패시킵니다(위 참고). 그 외 점 파일은 대상이 됩니다.
2. **제작자 제외(Author).** 정확한 루트 경로 `chick-pkg.toml`을 제외하고 `[ignore].patterns` glob 중 하나와 일치하는 경로를 제외합니다. 이후의 포함 또는 보존 규칙이 제외된 경로를 복원해서는 안 됩니다(`MUST NOT`).

원격 TOML 순회는 하강 전에 점 디렉터리와 선언된 서브패키지를 건너뜁니다. 흡수된 자식의 서명과 인덱스는 일반 페이로드이며 자체 TOML만 생략됩니다. 보존된 각 항목에 대해 예약 이름과 중복을 검사하기 전에 상대 경로를 정규화합니다. 삽입 전에 중복 정규화 경로를 거부하고 경로 구분자가 포함된 링크 이름을 거부합니다.

내장 제외 후 원격 순회는 분류기가 제외 경로를 필터링하기 전에 경로를 정규화하고 항목 수를 제한하며 대소문자 충돌을 검사합니다. 분류기는 필터링 후 충돌을 다시 검사합니다. Producer는 보존된 파일과 정규 루트 인덱스 및 서명만 게시해야(`SHOULD`) 합니다.

#### 5.1.1 Glob 방언

`[ignore].patterns`, `[bga].include`, `[bga].exclude`, `[preserve].paths`는 하나의 이식 가능한 glob 방언(`GlobMatcher`)을 공유합니다. 호스트 파일시스템이나 Java NIO `glob:` 매칭을 사용하지 않으므로 Windows, Linux, macOS에서 패키지가 동일한 인덱스와 `files_digest`를 산출합니다. 패턴은 항상 `/` 구분자를 사용하는 **전체** 정규화 루트 상대 경로와 대조됩니다.

- **대소문자.** 매칭 전에 패턴과 경로를 `Locale.ROOT`로 소문자 변환합니다. 매칭은 항상 대소문자를 구분하지 않습니다.
- **구분자.** `/`가 유일한 구분자입니다. 백슬래시는 절대 구분자가 아니라 이스케이프 문자입니다.
- **`*`** 는 `/`를 제외한 0개 이상의 문자 시퀀스와 일치합니다. **`?`** 는 `/`를 제외한 정확히 1문자와 일치합니다.
- **`**`** 는 전체 경로 세그먼트를 이룰 때(패턴 시작 또는 `/` 뒤이며, `/` 앞 또는 패턴 끝)만 디렉터리 경계를 넘습니다. 세그먼트 `**/`는 0개 이상의 완전한 선행 디렉터리와 일치하므로 `**/x`는 루트 파일 `x`와 `a/b/x` 모두와 일치합니다. 후행 `**`는 중첩 경로를 포함해 접두사 아래의 모든 항목과 일치합니다. `a**b`나 `**.psd`처럼 전체 세그먼트가 아닌 `**`는 두 개의 `*`처럼 동작하며 `/`를 넘지 않습니다.
- **후행 `/`.** `/`로 끝나는 패턴은 그 뒤에 `**`가 붙은 것으로 취급됩니다. 따라서 `Extras/`는 `extras` 디렉터리 아래의 모든 경로와 일치하지만 `extras`라는 파일과는 일치하지 않습니다.
- **문자 클래스.** `[abc]`, `[a-z]` 같은 범위, `[!b]`처럼 선행 `!`를 이용한 부정은 `/`를 제외한 정확히 1문자와 일치합니다. 클래스 내부에서 백슬래시는 다음 문자를 이스케이프합니다. 닫는 `]`가 없으면 오류입니다.
- **이스케이프.** `\` 뒤에 오는 모든 문자는 해당 문자를 리터럴로 일치시킵니다. `[SP]`라는 폴더는 `\[SP\]`, 리터럴 별표는 `\*`를 사용합니다. 끝에 홀로 남은 `\`는 오류입니다.
- **오류.** 빈 패턴, 닫히지 않은 클래스 또는 끝에 매달린 이스케이프는 반드시(`MUST`) `Invalid glob in <field> '<pattern>': <reason>` 형식의 `IOException`으로 스캔을 실패시켜야 합니다(여기서 `<field>`는 `[ignore].patterns`, `[bga].include`, `[bga].exclude` 또는 `[preserve].paths`). 공백 패턴은 건너뛰지 않습니다. 패턴은 trimming되지 않으므로 앞뒤 공백이 패턴의 일부입니다.

`*`는 절대 `/`를 넘지 않으므로 `*.psd`는 패키지 루트의 파일만 일치합니다. 모든 깊이에는 `**/*.psd`를 사용하세요. 매칭은 코드 포인트에 대한 선형 시간 동적 계획법이며 백트래킹하지 않습니다.

### 5.2 리프 곡 디렉터리 역추적

확장자 대소문자를 무시하고 `.bms`, `.bme`, `.bml`, `.pms` 또는 `.bmson` 파일을 직접 포함하는 모든 디렉터리를 탐색합니다. 해당하는 경우 패키지 루트도 포함합니다. 한 디렉터리와 그 중첩 디렉터리가 모두 해당할 수 있습니다(`MAY`).

보존된 각 파일에 대해, 그 파일이 속한 디렉터리에서 루트에서 멈추며 첫 번째 곡 디렉터리를 만날 때까지 위로 올라갑니다. 그 가장 가까운 디렉터리가 파일을 소유합니다. 소유자가 없으면 파일은 자동 BGA 역할을 가지지 않습니다. 각 소유자에 대해 직접 포함된 모든 차트의 참조를 합치고 자신이 소유한 파일만 고려합니다. 조상의 참조가 더 깊은 곡 디렉터리가 소유한 파일을 분류해서는 안 됩니다(`MUST NOT`).

### 5.3 차트 참조

차트 바이트를 엄격한 UTF-8로 디코딩하고 디코딩 실패 시 MS932로 폴백합니다. 맨 앞의 U+FEFF 하나를 제거합니다. 각 참조를 trimming하고 `\`를 `/`로 바꾸며 반복되는 선행 `./`를 제거하여 정규화합니다. 빈 참조, 선행 슬래시 및 빈/`.`/`..` 세그먼트는 버립니다. 곡 디렉터리 기준 소문자 상대 경로를 비교합니다.

- **BMS 계열.** CR, CRLF, LF 줄바꿈을 모두 허용합니다. 앞뒤 공백을 제거합니다. `#`으로 시작하는 줄은 첫 번째 Java 공백 문자에서 분할하고 값의 선행 공백을 제거합니다. 구분자가 없는 줄은 무시합니다. `#RANDOM`을 포함한 모든 분기에서 대소문자를 무시하고 지시어를 일치시킵니다. `#BMPxx`(정확히 두 개의 ASCII 영숫자)와 `#VIDEOFILE`은 BGA 참조를 제공합니다. `#STAGEFILE`, `#BANNER`, `#BACKBMP`는 보호 참조를 제공합니다.
- **BMSON.** 참조 구현에서 [BgaClassifier.java](../../src/main/java/chickpkg/pkg/BgaClassifier.java)는 각 `.bmson` 파일을 `JsonCodec.parseObject`로 파싱합니다. 중복 키, 후행 콘텐츠, 64단계 초과 중첩, 비유한 숫자 또는 비객체 루트는 `IllegalArgumentException`을 발생시킵니다. 헤더 추출은 선택 사항입니다. 디코딩이나 파싱 실패는 헤더 참조를 기여하지 않고 Level 0 확장자 분류를 그대로 유지합니다. JSON 파싱은 엄격 모드를 유지합니다. 파싱 성공 시 `bga.bga_header[].name` 문자열을 BGA 참조로 읽고, `info.eyecatch_image`, `info.title_image`, `info.banner_image`, `info.back_image`를 보호 참조로 읽습니다.

각 BGA 참조에 대해 정확한 상대 경로와 그 어간(stem)을 모두 기록합니다. 마지막 구성 요소에서 마지막 확장자만 제거하여 어간을 얻습니다. 보호 참조는 정확한 경로만 사용합니다.

### 5.4 동영상 선택 및 우선순위

자동 분류기는 대소문자를 무시하고 `.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v`, `.avi`만 고려해야(`MUST`) 합니다. 정적 이미지(`.jpg`, `.jpeg`, `.gif`, `.bmp`, `.png`, `.tga`)는 자동으로 선정되지 않습니다.

1. `preserve_stagefile = true`이면 자동 선택 중 정확히 일치하는 보호 동영상을 건너뜁니다.
2. 곡 디렉터리에 직접 있는 그 외 모든 동영상은 참조되지 않았더라도 선택합니다. 더 깊은 소유 동영상은 정확한 경로 또는 어간이 일치할 때만 선택합니다. 따라서 `fx/open.bmp`는 `fx/open.webm`과 `fx/open.mpg`를 선택할 수 있습니다.
3. `[bga].include`를 적용한 뒤 `[bga].exclude`를 적용합니다. 포함 규칙은 보호 파일이나 비동영상도 선택할 수 있습니다. 둘 다 일치하면 제외가 우선합니다.
4. 차트 확장자로 `CHART`를 먼저 할당하고, 선택된 파일에 `BGA`, `.wav`, `.ogg`, `.flac`, `.mp3`, `.opus`에 `AUDIO`, 그 외에는 `OTHER`를 할당합니다. 이와 독립적으로 `[preserve].paths`에 따라 `preserve`를 설정합니다. 로컬 스캔은 루트 TOML을 포함해 보존된 모든 파일의 바이트 길이와 SHA-256을 기록합니다.

## 6. 파생 패키지 인덱스 — `chick-pkg-index.json`

### 6.1 역할

Producer는 정규화된 스캔 경로와 두 인덱스 배열(`charts`와 `files`)을 경로에 대한 Java `String.compareTo`(UTF-16 코드 단위 순서)로 정렬합니다. JSON 인코딩은 UTF-8입니다. 디렉터리 순회 순서, 로케일 및 플랫폼 대소문자 규칙은 순서를 결정하지 않습니다.

파생 인덱스는 5절의 파일 인덱스와 차트 조회 테이블의 기계 생성 JSON 인코딩 사본입니다. Producer는 이를 패키지 루트의 서명 옆에 출력합니다. 이를 통해 Client는 원격 트리를 순회하거나 해싱하지 않고 인덱스, TOML, 서명만 읽어 한 세대의 모든 경로, 크기, SHA-256, 카테고리, `preserve` 플래그 및 차트 해시를 파악할 수 있습니다. 이는 페이로드가 아닌 메타데이터(5.1절)이며 자신이 서술하는 인덱스나 `files_digest`([서명 및 신뢰](./02-signing-and-trust-spec.md#41-files_digest))에 나타나서는 안 됩니다(`MUST NOT`). 그 진정성은 간접적입니다. Client는 `toml`과 `files` 멤버로부터 서명된 파일 인덱스를 재구성하므로(6.3절) `path`, `fileSize`, `sha256`, `category`, `preserve` 값 중 어느 하나라도 변경되면 서명이 무효화됩니다. `charts`의 `md5`와 `org_md5` 멤버는 조회 힌트이며 독립적으로 서명되지 않습니다.

Producer는 UTF-8 JSON을 출력해야(`MUST`) 하며 리더는 `schemaVersion`에 [엄격 JSON 프로필](./README.md#5-외부-의존성-및-코덱-격리)과 [정확한 정수 게이트](./README.md#42-fail-closed-버전-게이트)를 적용해야(`MUST`) 합니다. 원격 읽기는 16 MiB로 제한됩니다(3.3절). 참조 구현은 인덱스를 들여쓰기하여 직렬화하며 `ChickPkgIndex`가 참조 구현입니다.

### 6.2 스키마

| 멤버 | 타입 | 규칙 |
| --- | --- | --- |
| `schemaVersion` | integer | 필수, 정확히 `1`. 그렇지 않으면 `Unsupported package index schema`로 거부. |
| `id` | string | 필수 및 공백 불가. TOML이 존재할 때 TOML `id`와 같아야(`MUST`) 함(6.3절). |
| `version` | string | 필수 문자열, 비어 있을 수 있음(`MAY`). 비어 있지 않은 값은 월 `0?[1-9]\|1[0-2]`, 일 `0?[1-9]\|[12]\d\|3[01]`인 2.1절 버전 문법과 일치해야(`MUST`) 함. 위반 시 `Invalid package index id or version`으로 실패. |
| `charts` | array of objects | 선택, 기본값 빈 배열. 각 차트는 아래에 정의됨. |
| `files` | array of objects | 필수, 비어 있을 수 있음(`MAY`). 루트 `chick-pkg.toml`을 **제외한** 모든 보존 페이로드 파일을 나열. |
| `toml` | object | 루트 `chick-pkg.toml`의 선택적 파일 디스크립터. 존재 시 `files_digest`에 참여. |

각 `files[]` 멤버와 `toml` 멤버는 아래 다섯 멤버를 모두 가진 객체입니다. 기본값은 없습니다.

| 멤버 | 타입 | 규칙 |
| --- | --- | --- |
| `path` | string | 정규화 상대 경로(4절), 정규화 전후 동일해야 함. 중복 및 대소문자 충돌(소문자 경로) 거부. `files[]`의 경우 첫 경로 세그먼트는 예약 메타데이터 이름이어서는 안 됨(`MUST NOT`, 5.1절). `toml`의 경우 경로는 정확히 `chick-pkg.toml`이어야(`MUST`) 함. 위반 시 `Reserved or non-normalized index path`로 실패. |
| `fileSize` | integer | 필수 바이트 수, 0 이상. |
| `sha256` | string | 필수, 64자리 16진수. 리더가 소문자로 변환. |
| `category` | string | 필수, `chart`, `audio`, `bga` 또는 `other`(입력 대소문자 무시, 출력 소문자). 그 외 값은 `Invalid category for <path>`로 실패. `toml` 디스크립터는 `chart`여서는 안 됨(`MUST NOT`). |
| `preserve` | boolean | 필수 리터럴 `true` 또는 `false`. |

각 `charts[]` 멤버는 다음 멤버를 가진 객체입니다. 차트 경로는 고유해야(`MUST`) 하며 그렇지 않으면 `Invalid or duplicate chart path`로 거부합니다.

| 멤버 | 타입 | 규칙 |
| --- | --- | --- |
| `path` | string | 필수. `files[]` 항목을 지명해야(`MUST`) 함(6.3절). |
| `md5` | string | 필수, 32자리 16진수, 리더가 소문자 변환. 차트 바이트의 MD5. 레거시 조회 키로만 사용. |
| `sha256` | string | 필수, 64자리 16진수, 리더가 소문자 변환. |
| `org_md5` | array of strings | 선택, 기본값 `[]`. 각 요소는 베이스 차트의 32자리 MD5(부모 힌트), 리더가 소문자 변환. Producer는 목록이 비어 있으면 멤버를 생략. 배열이 아닌 값이나 잘못된 요소는 `Invalid index list: org_md5` 또는 `Invalid index hash`로 문서를 거부. |

문서 어느 곳에서든 잘못된 형식의 해시 텍스트는 `Invalid index hash`로 실패합니다.

### 6.3 교차 검증 및 파생

1. **파일 대비 차트 검증.** 모든 `charts[]` 항목에 대해 리더는 동일한 `path`를 가진 `files[]` 항목을 찾아야(`MUST`) 하며, 그 카테고리가 `chart`이고 `sha256`이 차트의 `sha256`과 같음을 요구해야 합니다. 그렇지 않으면 반드시(`MUST`) `Chart disagrees with indexed file: <path>`로 전체 인덱스를 거부해야 합니다. `charts[]` 목록은 파생 조회 테이블이며 파일을 추가하지 않고 서명 다이제스트를 변경해서는 안 됩니다(`MUST NOT`).
2. **서명 다이제스트 재구성.** Client는 `toml` 디스크립터(존재 시)와 모든 `files[]` 멤버로부터 [서명 및 신뢰 4.1절](./02-signing-and-trust-spec.md#41-files_digest)의 정렬 순서와 인코딩으로 `files_digest`용 파일 인덱스를 구성합니다. 인덱스 파일 자체는 그 집합의 멤버가 아닙니다.
3. **TOML 바인딩.** 루트에 `chick-pkg.toml`이 있으면 Client는 이를 읽고(16 MiB 상한) 2절에 따라 파싱하며 `id`와 `version`이 인덱스 값과 일치함을 요구해야(`MUST`) 합니다(`Index and TOML id or version mismatch`). `toml`이 존재할 때 TOML 바이트는 디스크립터의 크기 및 SHA-256과 일치해야(`MUST`) 합니다(`Indexed TOML digest mismatch`). 루트 TOML 없는 `toml` 디스크립터는 거부됩니다(`Missing indexed TOML`). 따라서 서명이 TOML을 포괄하는 세대는 반드시(`MUST`) `toml` 디스크립터를 포함해야 합니다.
4. **한도.** `files`와 `toml`의 합계 개수는 항목 한도(100,000)를 초과해서는 안 되고(`MUST NOT`), 각 `fileSize`는 단일 파일 한도를 초과해서는 안 되며(`MUST NOT`), 합계는 참조 구현의 잔여 예산 산술로 검사하여 추출 한도(3.3절)를 초과해서는 안 됩니다(`MUST NOT`) (`Index exceeds entry limit`, `Indexed file exceeds extraction limits`). Client는 CP932로 인코딩할 수 없는 경로에 대해 경고할 수 있습니다(`MAY`, 4절).
5. **Producer 파생.** Producer는 서명하는 것과 동일한 스캔에서 인덱스를 파생합니다. `charts[]`는 보존된 각 `CHART` 파일당 하나의 항목을 담으며, `md5`는 파일 바이트에서 계산하고 `sha256`은 스캔에서 가져오며 `org_md5`는 비어 있지 않을 때 정규화된 `[sabun].org_md5` 목록으로 설정합니다. `toml` 멤버는 루트 `chick-pkg.toml` 디스크립터를, `files[]`는 정책 제외 BGA를 포함한 그 외 모든 보존 파일을 담습니다. Producer는 서명 전에 인덱스 텍스트를 작성해야(`MUST`) 하며 정확히 그 바이트를 업로드해야(`MUST`) 합니다(서명 및 신뢰 6.3절). 인덱스는 세대의 JSON 크기를 16 MiB로 제한합니다(`Package index exceeds size limit`).
6. **힌트는 증명이 아님.** Client는 요청된 모든 차트 해시를 자신이 스테이징하거나 설치한 바이트에 대해 검증해야(`MUST`) 합니다([호스트 프로토콜](./03-host-protocol-spec.md#25-download-songdownload-v1)). `charts[].md5` 또는 `org_md5`에서의 일치만으로 요청을 충족해서는 안 됩니다(`MUST NOT`).

## 7. 준수 및 테스트 벡터

다음 입력들은 각각 독립적으로 파싱되어야(`MUST`) 합니다. `extra`에 대한 TOML 항목은 미해결 경계를 생성합니다. `name = "demo"`, 상속된 서명 스코프, `authors = ["Team"]` 및 자식 경로 `extra`를 기대합니다. 해당 자식의 검증은 실패해야(`MUST`) 하며 이 패키지의 게시는 거부되어야(`MUST`) 합니다.

```toml
schema = 1
id = "demo"
version = "2026-1-5-r1"
authors = ["Team"]
[[subpackages]]
id = "extra"
```

```json
{
  "schemaVersion": 1,
  "id": "demo",
  "files": [
    {"path":"s/a.bms","fileSize":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","category":"chart"}
  ],
  "charts": [
    {"path":"s/a.bms","md5":"900150983cd24fb0d6963f7d28e17f72","org_md5":" D41D8CD98F00B204E9800998ECF8427E "}
  ]
}
```

JSON 벡터의 경우 파일 바이트는 줄바꿈 없는 ASCII `abc`입니다. `name = "demo"`, `preserve = false`, `org_md5`는 `["d41d8cd98f00b204e9800998ecf8427e"]`를 기대합니다. 이 매니페스트는 차분 전용(diff-only)입니다.

| 독립 입력 또는 변경 | 기대 결과 |
| --- | --- |
| TOML version `"2026-1-5"`, `"2026-01-05-r1"` 또는 `"2026-12-28-r1"` | 모두 허용. |
| TOML version `"20260105"`, `"20260105-r1"`, `"2026-13-1"`, `"2026-1-0"` 또는 `" 2026-1-5"` | 모두 거부. |
| TOML ID `"Demo"`, version `"1.0.0"` 또는 중복 `schema` | 모두 거부. |
| `[ignore]`에 `patterns = "private/**"`(배열이 아닌 문자열), `patterns = ["a", 1]`, 또는 `paths` 등 `patterns` 외의 키 | 모두 거부. |
| `key_scope = ""`, `"Package"`, `" package"` 또는 `1` | 모두 거부. 정확한 문자열 `publisher`와 `package`만 허용. |
| Glob `**/X` 대 `x` 및 `a/b/x`; `Extras/` 대 `EXTRAS/sub/notes`; `**/\[sp\]/*.TMP` 대 `a/[SP]/z.tmp`; `**/[!b]1.pNg` 대 `a/[SP]/A1.PNG` | 모두 일치. |
| Glob `*.psd` 대 `art/a.psd`; 패턴으로 `[` 또는 `a\` | 첫 번째는 불일치. 나머지 둘은 `Invalid glob`으로 스캔 실패. |
| `CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json` 또는 `Chick-Pkg.toml`이라는 루트 항목, 또는 대소문자 무관 `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`의 JSON `files[].path` | 모두 거부. |
| `charts[0].sha256`이 동일 `path`의 `files[]` 항목 `sha256`과 다르거나, 차트 `path`가 `files[]`에 없거나 `chart` 카테고리가 아닌 파생 인덱스 | `Chart disagrees with indexed file`로 거부. |
| 비어 있지 않은 `cid`와 `ipns`를 모두 가진 자식 | 어느 식별자도 검사하기 전에 거부. |
| JSON `{"schemaVersion":1,"id":"x","files":[],"files":[]}` | 중복 키 거부. |
| 기본 한도에서 JSON `fileSize`가 `4294967297` | 4 GiB 초과 파일 거부. |
| 하나의 파일 인덱스에 `a\clip.mp4`와 `A/CLIP.mp4` | 정규화 후 충돌 거부. |
| `../x`, `a//x`, `x:stream`, `aux.txt` 또는 `a/b.` | 모두 거부. |
| 트리에 `s/a.bms`, `s/fx/v.avi`, `s/fx/v.bmp`, `s/free.mp4`, `s/title.mp4`가 있고 차트에 `#BMP01 fx/v.bmp`, CR, `#BANNER title.mp4`가 순서대로 포함 | 기본값에서 `s/fx/v.avi`와 `s/free.mp4`는 BGA. `s/fx/v.bmp`와 `s/title.mp4`는 OTHER. |

바이트 수준 예시는 [서명 벡터](./02-signing-and-trust-spec.md)를, 제작 안내는 [패키지 포맷 가이드](../../docs/ko/package-format.md)를 참고하세요.
