<!-- Translation Source: specs/02-signing-and-trust-spec.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# 서명 및 신뢰 (Signing and Trust)

| 필드 | 값 |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-02` |
| 상태 | Draft / v0.1.0 구현 완료 |
| 스키마 버전 | `chick-pkg-sig.json` `schema = 1` (`SIG_SCHEMA = 1`) · 서명 페이로드 v3 (`chick-pkg-sig-v3`) · 생성 키 레코드 `schema = 2` (`1`, `2` 읽기 지원) |
| 참조 구현 | chick-pkg v0.1.0 (Java 17), [ChickPkgKeyStore](../../src/main/java/chickpkg/crypto/ChickPkgKeyStore.java), [PublisherIdentityStore](../../src/main/java/chickpkg/crypto/PublisherIdentityStore.java), [PublisherProfileMeta](../../src/main/java/chickpkg/crypto/PublisherProfileMeta.java), [PublisherSigner](../../src/main/java/chickpkg/crypto/PublisherSigner.java), [KeySyncBackend](../../src/main/java/chickpkg/crypto/KeySyncBackend.java), [PackageSigner](../../src/main/java/chickpkg/crypto/PackageSigner.java), [ChickPkgIndex](../../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PackageIndexStore](../../src/main/java/chickpkg/pkg/PackageIndexStore.java), [PackagePublisher](../../src/main/java/chickpkg/pkg/PackagePublisher.java), [PackageService](../../src/main/java/chickpkg/pkg/PackageService.java), [ChartDownloadService](../../src/main/java/chickpkg/pkg/ChartDownloadService.java), [KuboClient](../../src/main/java/chickpkg/ipfs/KuboClient.java) |

## 1. 범위 및 위협 모델

대문자 키워드 `MUST`, `MUST NOT`, `SHOULD`, `SHOULD NOT`, `MAY`는 [명세 색인](./README.md)에 정의된 RFC 2119 의미를 가집니다. 이 명세는 Producer가 서명하는 바이트, Client가 검증하는 증거, 그리고 개인 키를 Kubo로 전송하기 위한 조건을 정의합니다.

유효한 서명은 패키지 ID, 버전, 키 디스크립터, 서명자 신원, 선택적 위임 패키지 IPNS 신원(`delegated_ipns`), 파일 인덱스 다이제스트, 타임스탬프 및 서브패키지 선언을 오프라인 Ed25519 발행자 키에 바인딩합니다. [패키지 포맷](./01-package-format-spec.md)이 인덱스를 정의합니다. TOML 바이트는 하나의 파일로 다이제스트에 포함됩니다. 파생 `chick-pkg-index.json`([패키지 포맷 6절](./01-package-format-spec.md#6-파생-패키지-인덱스--chick-pkg-indexjson))의 경우, 서명은 재구성된 다이제스트를 통해 `toml`과 `files` 디스크립터를 인증하며 그 디스크립터와 교차 검증되는 `charts` 조회 테이블은 직접 포괄하지 않습니다. 명시적 JSON 인덱스의 경우 서명은 아래 선택된 필드를 포괄하며 JSON 직렬화, 표시 이름, `subscription`, `charts` 또는 미등재 파일을 독립적으로 인증하지는 않습니다.

Client는 서명 유효성과 서명자에 대한 신뢰를 반드시(`MUST`) 구분해야 합니다. 외부 키 없이 받는 첫 서명은 최초 사용 시 신뢰(TOFU)를 수립할 뿐 누가 그 키를 통제하는지 입증하지는 못합니다. 연속성은 해당 로컬 상태의 유지에 달려 있습니다. 서명은 기밀성, 가용성, 실제 시각 정확성 또는 IPNS 게시 여부에 대한 증명을 제공하지 않습니다.

**최초 접촉 및 후속 업데이트.** 고정된 오프라인 `publisher` 키를 유지하는 모든 기존 구독자는 온라인 `package` 키가 탈취되더라도 위조 업데이트를 거부합니다. 다만 그 보유자가 이름을 리디렉션하거나 가용성을 방해할 수는 있습니다. `ipns://<package-k51>`과의 최초 접촉 시 대체 발행자가 동일한 포인터로 위임하는 새 릴리스에 서명할 수 있으며, 발행자 TOFU는 첫 유효 서명자를 수락합니다. 구성 가능한 `trusted_publisher` 고정은 v0.1.x로 연기되었습니다.

- **공식 출처 교차 확인.** 이벤트 페이지와 제작자의 저장소 또는 SNS 계정 등 독립된 공식 채널에서 `ipns://` 주소 또는 CID와 발행자 k51을 모두 대조하세요.
- **설치 전 검사.** IPNS의 경우 지원되는 곳에서 `--cli inspect`로 미리 보거나 먼저 `index_only` 구독으로 동기화하세요. 곡을 다운로드하기 전에 서명자(`ipns_id`)와 `delegated_ipns`를 공식 출처와 비교하고 차트 목록을 검토하세요. 인덱스 동기화 자체도 TOFU를 기록할 수 있습니다. 불일치가 있으면 중단하세요.

서명되지 않은 레거시 평면 트리에는 **검증된 패키지 서명자가 없습니다**. 신뢰 앵커 없이 수락된 미서명 TOML 또는 JSON에도 동일하게 적용됩니다. 파일 해시와 요청 차트 일치만으로는 절대(`MUST NOT`) 발행자 인증으로 취급되어서는 안 됩니다. Client는 서명 검증 실패 후 미서명 처리로 폴백해서는 안 됩니다(`MUST NOT`).

## 2. 암호화 신원

### 2.1 생성, 저장 및 2계층 키 분리

Producer는 Ed25519 키 쌍을 생성해야(`MUST`) 합니다. 참조 구현은 생성된 X.509 공개 키 인코딩의 마지막 32바이트를 원시 공개 키 `P`로 취합니다. 검증 시에는 `P` 앞에 16진수 `30 2a 30 05 06 03 2b 65 70 03 21 00`을 붙여 X.509 인코딩을 구성합니다. 공개 키와 서명은 줄바꿈 없고 출력 패딩이 포함된 표준 기본 Base64를 사용합니다.

`chick-pkg`는 장기 서명 권한이 로컬 머신을 떠나지 않도록 **2계층 TUF-lite 키 분리**를 강제합니다.

- **Tier 1 — 오프라인 `publisher` 키 (서명 권한):** `<dataDir>/keys/` 아래에 100% 로컬로 저장됩니다. 임의 개수의 패키지에 대해 `chick-pkg-sig.json`에 서명하고 선택적으로 Tier 2 키를 승인하는 `delegated_ipns` 선언에 서명합니다. `publisher` 키는 절대(`MUST NEVER`) PEM으로 내보내거나 Kubo로 가져올 수 없으며(`Publisher keys are offline-only and cannot be imported to Kubo`), 그 `sync_state`는 항상 `LOCAL_ONLY`입니다.
- **Tier 2 — 온라인 `package` 키 (선택적 IPNS 포인터):** `bound_package_id`를 통해 단일 패키지 ID에 1:1 바인딩됩니다. 가변 IPNS 포인터를 게시하기 위한 Kubo `/api/v0/key/import` 및 `/api/v0/name/publish` 전용입니다. `package` 키는 절대(`MUST NEVER`) `chick-pkg-sig.json`에 서명할 수 없습니다(`Package signing requires an offline publisher key`). Kubo 노드가 침해되어도 기껏해야 온라인 IPNS 포인터만 노출되며 오프라인 서명 키는 노출되지 않습니다.

각 프로필은 불변 ASCII 식별자(`key_id` 및 Kubo 안전 `kubo_key_name`, 대소문자 무관 `self`와 `.meta` 접미사를 제외한 `[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}` 일치)와 가변 사용자 표시명 `display_name`(trimming 후 1~80자, 공백·유니코드 허용, ISO 제어 문자 및 U+2028/U+2029 금지, `self` 금지)을 분리합니다. 요청된 `display_name`이 이미 허용 식별자이고 미사용 상태이면 `key_id`는 `display_name`과 같으며, 그렇지 않으면 참조 구현이 `<slug>-<8hex>`를 할당합니다. 생성, 이름 변경 및 복구 가져오기는 대소문자를 무시하고 다른 프로필의 표시명 또는 키 ID와 일치하는 표시명을 거부해야(`MUST`) 합니다.

참조 구현은 `<dataDir>/keys/` 아래의 저장소를 키당 두 개의 UTF-8 JSON 파일로 분리합니다.

- **`<keyId>.meta.json` (공개 메타데이터):** `private_key_pkcs8`을 반드시(`MUST`) 생략해야 합니다. 목록 조회는 쌍을 이룬 키에 대해 사이드카만 읽습니다. 레거시 레코드 감지는 개인 자료가 포함될 수 있는 단일 JSON을 파싱해야 합니다. 목록 조회는 `PrivateKey` 객체를 생성하거나 프로브 서명을 수행하지 않습니다.
- **`<keyId>.json` (비밀 레코드):** 공개 필드와 `private_key_pkcs8`을 포함합니다. 사이드카가 없는 schema-2 비밀 파일은 로드 시 실패해야(`MUST`) 하며 레거시 키로 나타나서는 안 됩니다(`MUST NOT`). 폴백은 schema 1 또는 스키마 누락만 허용합니다.

`<dataDir>/keys/`와 모든 항목에 패키지 경로 포함 검사 및 심볼릭 링크/reparse-point 검사를 적용합니다. 생성은 데이터 잠금(`L0`)을 보유해야(`MUST`) 하며 기존 키나 중복 `display_name`(대소문자 비구분)을 덮어써서는 안 됩니다(`MUST NOT`). 참조 구현은 배타적으로 생성된 새 임시 파일에 쓰고, 최선 노력 소유자 전용 권한(파일에 POSIX `0600`, `<dataDir>/keys/`에 `0700`; Windows에서는 디렉터리에 `FILE_INHERIT`/`DIRECTORY_INHERIT`가 포함된 `AclFileAttributeView` 소유자 전용 ACL 폴백)을 요청한 뒤, 데이터를 디스크에 강제 플러시하고 덮어쓰기 없이 이동합니다. 생성은 비밀 파일을 먼저 쓰고 사이드카 쓰기 실패 시 가능하면 비밀 파일을 삭제합니다. 삭제는 비밀 파일을 먼저 제거합니다. 두 이동 또는 삭제는 하나의 파일시스템 트랜잭션을 이루지 않습니다.

| 생성 멤버 (`schema = 2`) | 값 |
| --- | --- |
| `schema` | 정수 `2` (리더는 레거시 `schema = 1` 단일 파일 레코드도 허용). |
| `key_id`, `display_name` | 불변 슬러그 식별자와 사람이 읽을 수 있는 표시 이름. |
| `name`, `kubo_key_name` | 검증된 Kubo 안전 키 이름(생성 시 `key_id`와 동일; 호환성을 위해 `name`도 출력). |
| `key_algo`, `key_format` | `"ed25519"` 및 `"pem-pkcs8-cleartext"`. |
| `key_scope` | 기본값 `"publisher"`, 또는 `"package"`. |
| `public_key`, `ipns_id` | `P`의 Base64 및 2.2절의 신원. |
| `created_at_epoch_ms`, `last_used_at_epoch_ms` | Unix 에폭 밀리초 단위의 생성 시각 및 최근 사용 시각(최초 사용 전 `0`). |
| `sync_state` | `"LOCAL_ONLY"`(`publisher` 키는 항상 이 값), `"PENDING_SYNC"`, `"SYNCED_KUBO"`, 또는 `"DRIFT"`(`package` 키용). |
| `bound_package_id` | 선택. `package` 키에만 존재(생성 시 사전 바인딩 또는 최초 위임 시 바인딩, 6.4절). `[a-z0-9][a-z0-9-]{0,63}` 일치. |
| `private_key_pkcs8` | 비밀 파일(`<keyId>.json`) **전용**. 비암호화 PKCS#8 DER의 Base64. `.meta.json`, 공개 맵, CLI/RPC 목록, 서명 봉투에는 절대(`MUST NEVER`) 나타나서는 안 됨. |

로드 시(`loadKey`) 참조 구현은 `key_id`, `kubo_key_name` 또는 `display_name`을 해석(모호한 참조 거부)하고, 공개 메타데이터와 비밀 레코드를 읽으며 비밀 레코드를 권위로 삼아 `key_id`, `key_scope`, `bound_package_id`, `key_algo`, `key_format`, `public_key`, `ipns_id`의 불일치를 반드시(`MUST`) 거부해야 합니다. `key_algo`의 폴백으로 레거시 `algorithm`을 허용하고 미지원 알고리즘은 거부하며 `public_key`, `private_key_pkcs8`, `ipns_id`를 필수로 요구합니다. 로드는 **키 쌍 일관성 검사**(`verifyKeyPair`)를 수행하여 형식이 `pem-pkcs8-cleartext`이고, 디코딩된 공개 키에서 재계산한 `k51...` CIDv1(2.2절)이 저장된 `ipns_id`와 정확히 일치하며, 개인 키가 고정 프로브 메시지에 생성한 서명이 저장된 공개 키로 검증되지 않으면 항목을 거부합니다. 동일한 검사가 매 서명 생성 전, `package` 개인 키를 Kubo로 내보내기 전, 키를 패키지에 바인딩할 때, 그리고 복구 가져오기를 영속화하기 전에 반드시(`MUST`) 실행되어야 합니다.

로더는 `key_scope`를 요구합니다. 누락, 공백 또는 미인식 값은 `Invalid keystore key_scope`로 거부됩니다. Schema 2는 정확한 와이어 값 `publisher` 또는 `package`를 요구하며 레거시 레코드만 대소문자 및 공백 정규화를 허용합니다. 존재하는 `bound_package_id`는 문자열이어야(`MUST`) 하고 패키지 ID 정규식과 일치해야(`MUST`) 하며 `package` 키에서만 허용됩니다. 그 외는 `Invalid bound_package_id`로 거부됩니다. 서명은 개인 DER을 디코딩하여 Ed25519 PKCS#8 키 팩토리를 사용합니다.

`publisher` 키는 임의 개수의 패키지에 서명합니다. `package` 키는 정확히 하나의 패키지의 IPNS 포인터 역할을 합니다. 생성 시 사전 바인딩하거나 최초 위임 시 바인딩할 수 있으며(6.4절), 이후 다른 `id`와 함께 사용하려 하면 반드시(`MUST`) `Key already bound to <id>`로 실패해야 합니다. `publisher` 외의 명시적 TOML `key_scope`는 서명 시 반드시(`MUST`) `Package signing requires an offline publisher key`로 실패해야 합니다.

**암호화 복구 코드 (`chickpkg-key-v1:`).** 오프라인 백업 및 기기 간 이전을 위해 Producer는 로컬 프로필을 `chickpkg-key-v1:` 접두사 뒤에 `salt (16 B) || iv (12 B) || ciphertext+tag`의 패딩 없는 URL-safe Base64가 이어지는 1줄 암호화 복구 문자열로 내보낼 수 있습니다(`MAY`). 평문은 프로필의 공개 필드, `schema = 2`, `private_key_pkcs8`을 포함하는 압축 UTF-8 JSON 객체입니다. 키는 최소 8자 이상의 사용자 암호 문구(`Recovery passphrase must be at least 8 characters`)로부터 `PBKDF2WithHmacSHA256`(210,000회 반복, 256비트 키)으로 파생되고 `AES/GCM/NoPadding`(128비트 인증 태그)으로 암호화됩니다. 복구 코드 가져오기는 복호화된 키 쌍을 검증하고, 기존 키를 덮어쓰지 않고 중복 `ipns_id` 또는 `display_name` 항목을 거부하며, `L0` 아래에서 `<keyId>.json` / `<keyId>.meta.json` 쌍을 작성합니다. 가져오기는 Base64 디코딩 전에 16 KiB 초과 입력을 거부해야(`MUST`) 하며 v1 접두사와 정확한 schema-2 디스크립터(`ed25519`, `pem-pkcs8-cleartext`)를 요구합니다. 파생된 AES 바이트와 평문 버퍼는 `finally` 블록에서 지웁니다.

### 2.2 IPNS 신원

정확히 32바이트의 원시 공개 키 `P`에 대해 다음 바이트열을 연결합니다. 숫자 상수는 16진수입니다.

```text
protobuf = 08 01 12 20 || P
multihash = 00 24 || protobuf
cid = 01 72 || multihash
```

protobuf는 필드 1(Ed25519 타입 1)과 필드 2(32 데이터 바이트)를 인코딩합니다. identity multihash는 36바이트 protobuf 전체를 내장합니다. CID 버전 1과 `libp2p-key` multicodec은 40바이트를 산출합니다. 이 바이트들을 부호 없는 빅엔디안 정수로 해석하고 패딩 없는 소문자 base 36으로 출력한 뒤 앞에 리터럴 `k`를 붙입니다. 결과 `k51...` 문자열은 봉투의 `ipns_id`와 정확히 일치해야(`MUST`) 합니다.

신뢰 키를 해석할 때는 null 또는 공백 입력을 거부하고 trimming한 뒤 선행 `ipns://`, 그다음 선행 `/ipns/`가 있으면 제거합니다. `k51` 접두사의 경우 `k` 뒤 부분을 base-36 정수로 디코딩합니다. 참조 구현은 정확히 62자의 소문자 ASCII(`k51[0-9a-z]{59}`)를 요구하고 패딩이나 대소문자 혼용 형식을 거부하며 정확히 40바이트와 위의 8바이트 접두사를 요구한 뒤 마지막 32바이트를 반환합니다. 그렇지 않으면 입력을 기본 Base64로 디코딩하고 정확히 32바이트를 요구합니다. 신뢰 키는 바이트 단위로 비교합니다.

### 2.3 PEM 내보내기 (`package` 키 전용)

PEM 내보내기는 전적으로 Tier 2 `package` 키에만 제한됩니다. Tier 1 `publisher` 키를 내보내려 시도하면 반드시(`MUST`) `Publisher keys are offline-only and cannot be imported to Kubo`로 실패해야 합니다. `package` 키를 Kubo로 가져오기 위해 `private_key_pkcs8`을 DER로 디코딩하고 PEM 레이블 `PRIVATE KEY`를 사용합니다. ASCII 줄 `-----BEGIN PRIVATE KEY-----`, 64자 단위로 줄바꿈된 Base64 본문, 그리고 `-----END PRIVATE KEY-----` 줄을 출력합니다. 마지막 줄을 포함한 모든 줄은 LF 하나로 끝냅니다. 내보내기 결과는 평문입니다. PEM을 생성하기 직전에 2.1절의 키 쌍 일관성 검사가 반드시(`MUST`) 통과해야 합니다. 전달 규칙은 6절을 따릅니다.

## 3. 서명 봉투 — `chick-pkg-sig.json`

Producer는 서명 봉투를 패키지 루트에 정확한 소문자 이름 `chick-pkg-sig.json`으로 유효한 UTF-8 JSON 객체로 작성해야(`MUST`) 합니다. 구독 Client는 검증된 사본을 `<dataDir>/signatures/<id>.json`에 보관하며 설치된 패키지 디렉터리 내부에 두어서는 안 됩니다(`MUST NOT`, [동기화, WAL 및 상태](./04-sync-wal-and-state-spec.md#36-구독별-아티팩트)). 참조 구현에서 로컬 읽기는 잘못된 UTF-8에서 실패하며 원격 읽기에서는 `KuboClient.catString`이 잘못된 바이트 시퀀스를 U+FFFD로 치환합니다. 원격 봉투 읽기는 16 MiB로 제한됩니다.

모든 깊이에서의 중복 키 거부 및 전체 폭 스키마 비교를 포함하여 [엄격 JSON 및 정수 규칙](./01-package-format-spec.md#31-json-프로필-및-루트)을 적용합니다. 리더는 **fail-closed**입니다. 누락되었거나 잘못된 타입의 멤버는 기본값이 아니라 오류입니다. 필수 텍스트 값은 공백이 아닌 문자열이어야(`MUST`) 하며 trimming이나 대소문자 변환 없이 보존됩니다.

| 멤버 | 타입 | 요구 사항 또는 읽기 동작 |
| --- | --- | --- |
| `schema` | integer | 필수, 정확히 `1`. 페이로드 버전은 별도임. |
| `id` | string | 필수 텍스트. 검증 시 기대 패키지 ID와 일치해야 함. |
| `version` | string | 필수 문자열 멤버, 비어 있을 수 있음(`MAY`). 누락 또는 비문자열 값은 `Invalid signed version`으로 거부. 정확히 보존. |
| `key_algo` | string | 필수 텍스트, 정확히 `ed25519`. 검증은 다른 값을 거부해야(`MUST`) 함. trimming 및 대소문자 변환 없음. |
| `key_format` | string | 필수 텍스트, 정확히 `pem-pkcs8-cleartext`. 검증은 다른 값을 거부해야(`MUST`) 함. |
| `key_scope` | string | 필수 텍스트, `publisher` 또는 `package`로 파싱(다른 철자는 `Invalid signed key_scope`로 거부). 2계층 키 분리 하에서 검증은 `publisher`를 요구하고 `package`를 `Package signing requires an offline publisher key`로 거부해야(`MUST`) 함. |
| `public_key` | string | 필수 텍스트. 32바이트 원시 Ed25519 키의 기본 Base64. |
| `ipns_id` | string | 필수 텍스트. 2.2절에서 파생된 신원(오프라인 발행자의 `k51...` 신원). |
| `delegated_ipns` | string | 선택. CID 전용 릴리스에서는 생략. 존재 시 비어 있지 않은 정규 소문자 base36 Ed25519 `k51...` libp2p-key CIDv1(2.2절, 공백 및 선행 0 없음)이어야(`MUST`) 하며 `ipns_id`와 같아서는 안 됨(`MUST NOT`, `Delegated IPNS must not equal publisher signer key`). 이 릴리스를 승인된 Tier 2 패키지 IPNS 포인터에 바인딩. |
| `files_digest` | string | 필수 텍스트. Producer는 4.1절의 64자리 소문자 16진수를 출력. 검증은 계산된 다이제스트와 대소문자 무시 비교. |
| `subpackages` | array | 필수, 비어 있을 수 있음(`MAY`). 아래 자식 객체 출력. 누락 또는 비배열 값은 `Invalid signed subpackages`로 거부. |
| `signed_at_epoch_ms` | integer | Unix 에폭 밀리초 단위의 서명 시각. 양의 정수여야(`MUST`) 함. 누락, 비정수, 0 또는 음수는 `Invalid signature timestamp`로 거부. |
| `signature` | string | 필수 텍스트. 64바이트 Ed25519 서명의 기본 Base64. |

리더는 파싱 시점에 TOML ID 정규식이나 다이제스트 구문을 검증하지 않습니다. 서명 페이로드를 재구성할 때 검증기는 Base64와 다이제스트 철자를 포함해 원본 텍스트를 보존해야(`MUST`) 합니다.

출력되는 각 자식 객체는 `id`, `path` 및 파생 `mode`를 포함합니다. `cid`, `ipns`, `public_key`는 비어 있지 않을 때만 포함합니다. `mode`는 공백이 아닌 CID가 있으면 `pinned`, 핀 없이 공백이 아닌 동적 선택자가 있으면 `dynamic`, 그 외에는 `unresolved`입니다. 리더는 모든 배열 항목이 공백이 아닌 문자열 `id`와 `path`를 가진 객체임을 요구합니다. 비객체 항목, `id` 또는 `path` 누락, 또는 비문자열 `cid`/`ipns`/`public_key`를 거부합니다. 누락된 `cid`, `ipns`, `public_key`는 빈 문자열입니다. 리더는 `mode`를 무시하고 이 다섯 문자열을 다시 trimming하거나 정규화하지 않습니다. 검증기는 선택자로부터 모드를 파생해야(`MUST`) 합니다. 알 수 없는 봉투 멤버는 서명 바이트에 기여하지 않습니다.

## 4. 규범 바이트 인코딩

### 4.1 `files_digest`

클라이언트 측 BGA 제외를 적용하기 전의 [정규화 파일 인덱스](./01-package-format-spec.md)를 사용합니다. 각 항목의 키는 정규화 상대 경로입니다. 키를 Java `String.compareTo` 오름차순(부호 없는 UTF-16 코드 단위 사전순, 대소문자 구분)으로 정렬합니다. 로케일, 대소문자 폴딩 이름 또는 인코딩된 UTF-8 바이트로 정렬하지 마세요.

단일 SHA-256 컨텍스트를 초기화합니다. 정렬된 각 키에 대해 **전체 키**가 대소문자를 무시하고 `chick-pkg-sig.json` 또는 `chick-pkg-index.json`과 같으면 건너뜁니다. 파생 인덱스와 서명은 메타데이터이며 다이제스트의 일부가 아닙니다. 공백을 추가하지 않고 해당 항목에 대해 다음 레코드를 추가합니다. 여기서 `||`는 연결, `NUL`은 바이트 `00`, `LF`는 바이트 `0a`입니다.

```text
UTF8(path) || NUL || ASCII(decimal(fileSize)) || NUL ||
ASCII(lowercase(sha256)) || NUL || ASCII(category) || NUL ||
ASCII(preserve) || LF
```

`fileSize`는 `0` 자체를 제외하고 선행 0이 없는 10진 바이트 수입니다. `sha256`은 파일 바이트의 16진수 SHA-256입니다. `category`는 정확히 `chart`, `audio`, `bga` 또는 `other`입니다. `preserve`는 `true` 또는 `false`입니다. 마지막 LF를 포함합니다. 한 번 최종화하고 32바이트 다이제스트를 소문자 16진수로 인코딩합니다. 빈 집합은 빈 바이트열을 해싱합니다.

### 4.2 정규 서명 페이로드 v3 (`chick-pkg-sig-v3`)

서명기는 봉투에 나타나는 값을 그대로 서명해야(`MUST`) 합니다. 3절이 `ed25519`와 `pem-pkcs8-cleartext`만 허용하므로 프레이밍 전에 정규화 단계가 없습니다.

`chick-pkg-sig-v3`의 ASCII 바이트 뒤에 LF 하나로 시작합니다. 아래 각 필드에 대해 정확히 다음을 출력합니다.

```text
ASCII(name) || "=" || ASCII(decimal(length(UTF8(value)))) || ":" || UTF8(value) || LF
```

따옴표는 리터럴 ASCII 구분자를 나타냅니다. null은 빈 문자열로 매핑합니다. 값의 바이트 수만 셉니다. 패딩이나 `+` 부호 없는 10진 정수를 사용합니다. 프레이밍 도중 값을 이스케이프, 따옴표 처리, trimming 또는 변환하지 마세요. 빈 버전은 `version=0:` 뒤에 LF가 오는 줄을 생성하며, IPNS 위임이 없는 CID 전용 릴리스는 `delegated_ipns=0:` 뒤에 LF가 오는 줄을 생성합니다.

별도 표시가 없는 한 동일 이름의 파싱된 필드에서 각 값을 취하여 다음 이름들을 **순서대로** 출력합니다.

```text
id
version
key_algo
key_format
key_scope
public_key
ipns_id
delegated_ipns
files_digest
signed_at
sub_count
```

`key_scope`는 와이어 문자열(`publisher`)을 사용합니다. `delegated_ipns`는 `ipns_id`와 `files_digest` 사이에 무조건 출력됩니다(JSON 봉투에서 생략 시 `delegated_ipns=0:`, 존재 시 정확한 위임 패키지 `k51...` 문자열). `signed_at`은 10진 부호 있는 64비트 `signed_at_epoch_ms`입니다. `sub_count`는 미해결 항목을 포함한 파싱된 참조 개수의 10진수입니다. 4.1절과 동일한 문자열 순서로 참조를 `id` 기준 안정 정렬(stable-sort)합니다. **각** 자식에 대해 빈 선택자를 포함하여 다섯 프레임을 모두 순서대로 추가합니다.

```text
sub.id
sub.path
sub.cid
sub.ipns
sub.public_key
```

`sub.` 접두사를 제외한 해당 자식 멤버를 값으로 사용합니다. 마지막 프레임은 LF로 끝납니다. `schema`, `mode`, `signature` 및 JSON 레이아웃은 프레임에 기여하지 않습니다. 이 정확한 바이트를 Ed25519로 직접 서명합니다(페이로드를 사전 해싱하지 말 것). 서명을 Base64 인코딩하여 `signature`에 넣습니다.

## 5. 검증 및 신뢰 연속성

### 5.1 봉투 검사 및 로컬 상태

검증은 미지원 알고리즘, `publisher`가 아닌 `key_scope`(`Package signing requires an offline publisher key`), 잘못된 Base64, 잘못된 키 또는 서명 길이, 파생 신원 불일치, 잘못된 `delegated_ipns` 또는 자기 위임(`Delegated IPNS must not equal publisher signer key`), 기대 `delegated_ipns` 불일치(`Delegated IPNS mismatch`), 공백이 아닌 신뢰 키와의 불일치, 또는 4.2절(`chick-pkg-sig-v3`)에 대한 유효하지 않은 Ed25519 서명을 반드시(`MUST`) 거부해야 합니다. 잘못된 형식의 입력은 무효 결과를 반환하는 대신 오류를 발생시킬 수 있습니다(`MAY`). 어느 쪽도 수락을 허용하지 않습니다.

공급된 각 기대값에 대해 `verifyEnvelope`은 패키지 ID 정확 일치, 서명된 `version` 정확 일치, 서명된 `key_scope` 정확 일치, 기대 `delegated_ipns` 정확 일치(및 `ipns_id`와 다름), 대소문자 무시 재계산 파일 다이제스트 일치, 그리고 완전한 자식 목록 일치를 반드시(`MUST`) 검사해야 합니다. 길이가 같은 자식 목록은 ID 기준 안정 정렬 후 다섯 자식 필드 모두의 정확 일치를 비교합니다. null 기대값은 해당 비교를 생략합니다. **로컬 검증과 원격 검증은 통합되어 있습니다.** 둘 다 TOML에서 파생된 `id`, `version`, 명시적 `key_scope`, `files_digest`, `subpackages`와 `ipns://<package-k51>` 구독 검증 시의 `expectedDelegatedIpns`를 제공합니다. 버전과 스코프 기대값은 TOML이 이를 선언할 때 적용됩니다. `key_scope`를 생략한 TOML은 필수 `publisher` 서명자 요구 사항 외의 스코프 기대값을 제공하지 않습니다. 불일치는 `Signed version mismatch`, `Signed key_scope mismatch`, `Delegated IPNS mismatch` 또는 `Package id mismatch`로 보고됩니다. JSON 매니페스트 패키지는 매니페스트 ID와 버전을 제공하며 스코프나 자식 목록은 제공하지 않습니다.

로컬 제작 상태는 2축 수명 주기 모델의 첫 번째 축입니다(6.5절).

| `AuthoringState` | `evaluateAuthoringState`에서의 의미 |
| --- | --- |
| `DRAFT` | 일반 루트 TOML 파일 없음. |
| `INDEXED` | 일반 서명 파일 없이 루트 TOML만 존재. 이것이 미서명 상태임(`UNSIGNED` enum 값은 없음). |
| `SIGNED` | 외부 신뢰 앵커 없이 로컬 검증 성공. 오프라인 서명도 이 상태를 보고함. |
| `DIRTY` | 서명 자체는 유효하지만 색인된 파일이나 서브패키지 선언이 서명 당시와 다름(`Package files modified after signing (DIRTY)` 또는 `Subpackage references modified after signing (DIRTY)`). 재서명하면 `SIGNED`로 복귀. |
| `INVALID` | 작성된 서명을 신뢰할 수 없음: 손상/파싱 불가, 미지원 알고리즘/형식, 잘못된 키 또는 검증 실패 서명, 패키지 ID/서명 버전/서명 스코프 불일치, 또는 공급된 신뢰 키와 불일치. 재서명하면 `SIGNED`로 복귀. |

`DIRTY`와 `INVALID`는 별개입니다. `DIRTY`는 진정한 서명이 더 이상 현재 파일을 포괄하지 않음을 의미하고 `INVALID`는 서명 레코드를 사용할 수 없음을 의미합니다. 키 쌍 또는 신뢰 실패는 절대 `DIRTY`를 보고하지 않습니다. 존재 검사는 링크 비추적(no-follow) 의미를 사용합니다. `verifyLocalPackage`는 먼저 스캔하고 서명이 없으면 `INDEXED`와 함께 무효를 반환합니다. 스캔의 파싱 및 I/O 실패는 평가기에서 전파될 수 있습니다. 읽거나 파싱할 수 없는 서명 파일은 실패 메시지를 사유로 하여 `INVALID`를 산출합니다. `verify-sig` CLI는 포착된 모든 검증 오류를 `INVALID`로 보고합니다. `SIGNED`만으로는 업로드 성공을 입증하지 못합니다.

### 5.2 구독 및 TOFU

Client는 후보 레코드를 설치된 상태와 별개로 평가해야(`MUST`) 합니다.

1. **`ipns://<package-k51>`에 대한 2계층 신뢰 선택.** 파싱된 IPNS 대상의 종류가 `ipns`이고 `k51`로 시작할 때, 해당 `k51...`을 오프라인 발행자 서명자가 아니라 **위임된 패키지 IPNS 포인터**(`expectedDelegatedIpns`)로 취급합니다.
   - **1계층 (위임 일치):** `envelope.delegated_ipns`는 `<package-k51>`과 같아야(`MUST`) 하며 `envelope.ipns_id`는 `<package-k51>`과 달라야(`MUST NOT`) 합니다(자기 위임 및 다른 IPNS 포인터용으로 서명된 서명 재전송 거부).
   - **2계층 (발행자 서명 및 TOFU):** `envelope.key_scope`는 `publisher`여야(`MUST`) 하고, `chick-pkg-sig-v3`에 대한 Ed25519 서명이 `envelope.public_key` / `envelope.ipns_id` 아래에서 검증되어야(`MUST`) 하며, `trustedSigner`는 레코드의 `trustedIpnsId`에서 가져옵니다. 최초 유효 동기화(`trustedIpnsId` 공백) 시 TOFU가 `rec.trustedIpnsId = envelope.ipns_id`를 고정하며, 이후 모든 동기화는 `ipns_id`가 `rec.trustedIpnsId`와 다른 서명자를 반드시(`MUST`) 거부해야 합니다(`Signer key changed from previously trusted IPNS ID`).
   DNSLink는 `expectedDelegatedIpns`를 제공하지 않으며 발행자 연속성을 위해 `rec.trustedIpnsId`를 사용합니다. 리터럴 CID는 아래 스냅샷 규칙을 따릅니다.
2. 루트 목록을 검사합니다. 동기화, 검사 및 온디맨드 다운로드는 `resolve-type=false`를 요청하고 정규 소문자 메타데이터 파일만 수락합니다. 예약 대소문자 변형과 디렉터리는 거부합니다. 타입이 명시되지 않은 메타데이터의 경우 UnixFS `files/stat`로 후보를 검증하고 타입이 여전히 모호하면 실패합니다. 자식 링크만으로는 다중 블록 파일과 디렉터리를 구분할 수 없습니다. 공백이 아닌 신뢰 앵커는 CID가 변경되지 않았더라도 서명을 요구합니다. 서명된 루트는 캐시 적중 시에도 반드시(`MUST`) 검증되어야 합니다. 인덱스, TOML 또는 명시적 JSON 매니페스트가 없는 서명 루트는 실패해야(`MUST`) 합니다.
3. 파생 인덱스의 경우 `chick-pkg-index.json`, `chick-pkg.toml`, 서명만 읽고 `toml`과 `files` 디스크립터에서 파일 인덱스를 재구성하며 TOML에서 파싱한 자식 목록을 제공합니다(패키지 포맷 6.2절 및 6.3절). 설치 파일은 나중에 가져와 스테이징 중 동일한 디스크립터로 검증하므로 검증이 페이로드 바이트를 두 번 전송하지 않습니다. 인덱스 없는 TOML의 경우 원격 트리를 분류하고 정책 제외 BGA를 포함한 **모든 보존 파일**을 스트리밍·해싱하여 실제 바이트 수와 SHA-256 값을 사용하며 TOML 자식 목록을 제공합니다. JSON의 경우 정규화된 선언 파일 항목과 빈 자식 목록을 사용합니다. 서명 여부와 무관하게 예약 메타데이터 경로(대소문자 무관 `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`)를 페이로드로 나열하는 매니페스트와 비정규 철자 또는 디렉터리로 예약 이름을 포함한 원격 루트는 거부합니다([패키지 포맷](./01-package-format-spec.md#51-경계-및-2단계-제외)). 스테이징 중 다운로드한 파일의 기대 크기와 SHA-256 값을 검증합니다. JSON 서명 검증 단독으로는 등재된 모든 파일을 가져오지 않습니다.
4. 5.1절과 같이 매니페스트 ID, 버전, 명시적 TOML `key_scope`(선언 시), 계산된 다이제스트, 자식 목록 및 선택된 키에 대해 봉투를 검증합니다. 빈 앵커에서는 첫 유효 서명이 후보 고정을 수립합니다. 봉투 버전은 매니페스트 버전과 정확히 같아야(`MUST`) 합니다. `chick-pkg.json`이 `version`을 생략하면 매니페스트 기본값이 `"0.0.0"`이므로 봉투도 `version`을 `"0.0.0"`으로 지정해야(`MUST`) 합니다.
5. `authenticatedPackageId`가 공백이 아니면 서명된 ID가 이와 같아야(`MUST`) 합니다. 로컬 구독 ID는 레코드 키이며 서명된 ID와 같을 필요는 없습니다. 이전 `signedAtEpochMs`가 **양수**이면 그보다 엄격하게 작은 `signed_at_epoch_ms`를 롤백으로 거부합니다. 이전 값과 **같으면** 기록된 `lastCid`와 동일한 루트 CID이거나 `files_digest`가 기록된 `signedFilesDigest`와 같을 때만 후보를 수락합니다. 그렇지 않으면 Client는 반드시(`MUST`) `Signed package equivocation rejected: different digest at the same signed_at`로 거부해야 합니다. 시계 신선도 검사나 버전 순서 비교는 요구되지 않습니다.
6. 검증된 `trustedIpnsId`, `keyScope`, `signedAtEpochMs`, `signedFilesDigest`, `authenticatedPackageId`를 후보에 기록하고 [동기화, WAL 및 상태](./04-sync-wal-and-state-spec.md)를 통해 커밋합니다. 검증 실패는 설치된 신뢰 레코드를 전진시켜서는 안 됩니다(`MUST NOT`).

이 정책은 동일 유지 레코드 내에서 미서명 다운그레이드, 서명자 변경, 인증 ID 교체, 타임스탬프 역행 및 동일 서명 밀리초를 주장하는 서로 다른 두 릴리스를 거부합니다. 준수하는 Producer는 재게시하는 패키지에 대해 비증가 `signed_at`을 절대 출력하지 않으므로(6.5절) 정당한 업데이트는 항상 엄격하게 더 늦은 타임스탬프를 가집니다.

### 5.2.1 스냅샷 및 구독 신뢰

구독 레코드는 `snapshot` 또는 `subscription`의 `source_kind`를 가집니다([동기화, WAL 및 상태 3.5절](./04-sync-wal-and-state-spec.md#35-configtoml)). 종류는 구성된 주소와 일치해야(`MUST`) 합니다. `snapshot`은 리터럴 CID를, `subscription`은 IPNS 이름, `k51…` 키 또는 DNSLink를 요구합니다. 그렇지 않으면 Client는 반드시(`MUST`) `Source kind does not match address`로 동기화를 실패시켜야 합니다. 두 종류는 별도의 신뢰 모델을 가집니다.

| 종류 | 콘텐츠 신원 | 서명 | 신뢰 이력 |
| --- | --- | --- | --- |
| `snapshot` | CID 자체. 고정 CID는 정확히 하나의 트리를 지명함. | 없을 수 있음(`MAY`). 존재하는 서명은 5.1절대로 검증되어야(`MUST`) 함. | 스냅샷 간에는 이어지지 않음. 해석된 CID가 기록된 CID와 다르면 새 트리를 검증하기 전에 기록된 서명자, 인증 ID, `signed_at`, 다이제스트, 스코프를 지우므로 다른 스냅샷이 이전 스냅샷의 롤백이나 equivocation으로 판정되지 않음. |
| `subscription` | 릴리스마다 새 CID로 해석되는 가변 이름. | 인덱스 세대는 반드시(`MUST`) 서명되어야 함(아니면 `Missing signature for trusted package`). 공백이 아닌 신뢰 앵커는 모든 레이아웃에 서명을 요구. | 5.2절 전체 적용: 해당 시 패키지 포인터 위임, 발행자 TOFU, 롤백, equivocation 및 패키지 ID 연속성. |

Client는 저장된 레코드를 한 종류에서 다른 종류로 암묵적으로 변환해서는 안 됩니다(`MUST NOT`). 기록된 주소에서 추론된 종류와 다른 설정 종류로 동기화하면 `Source kind changed; use explicit source conversion`으로 실패합니다. 위임 주소는 고정된 발행자와 구별됩니다. 포인터가 동일하게 유지되더라도 서명 신원이 변경되면 발행자 검사에서 실패합니다.

명시적 변환(`PackageService.convertSubscriptionSource(id, newSource, newKind, newMode, confirmSignerChange)` — GUI 구독 교체 흐름에서 호출되며 RPC 메서드나 CLI 명령으로는 노출되지 않음)은 다음 규칙을 반드시(`MUST`) 준수해야 합니다.

1. 데이터 잠금을 보유해야(`MUST`) 하고, `tx.journal`이 존재하면 거부해야(`MUST`) 하며(`Recover the pending transaction before converting a subscription`), 새 주소와 맞지 않는 종류나 null 종류/모드를 거부해야(`MUST`) 합니다(`Invalid source kind or mode`).
2. `snapshot`이 관여할 때(`snapshot`으로/에서의 전환 또는 `snapshot` CID 변경) 변환은 **신뢰 초기화(trust reset)** 이며 호출자가 `confirmSignerChange = true`를 전달하지 않으면 `Snapshot source change requires confirmation`으로 실패해야(`MUST`) 합니다. 이전과 새 종류가 모두 `subscription`이고 포인터가 다른 구독 주소로 바뀌면 `confirmSignerChange = true`가 없는 한 `Package pointer change requires confirmation; the trusted publisher will be retained`로 실패해야(`MUST`) 하며, 이전 포인터의 캐시된 세대 아티팩트를 지우면서 고정된 발행자 신뢰(`trustedIpnsId`, `authenticatedPackageId`, `signedAtEpochMs`, `signedFilesDigest`, `keyScope`)는 유지합니다.
3. `snapshot` 신뢰 초기화는 구독 행을 재작성하고 [Spec 04 3.6절](./04-sync-wal-and-state-spec.md#36-구독별-아티팩트)의 세 가지 구독별 아티팩트를 삭제하며, 기록된 서명자·인증 ID·`signed_at`·다이제스트·위임·소스 종류·스코프와 `resolvedCid`·`resolvedAtEpochMs`·`pendingIndexCid`·`stale`을 지웁니다. `subscription`-대-`subscription` 포인터 변경은 구독 행을 재작성하고 세 가지 구독별 아티팩트를 삭제하며 기록된 `address`와 `sourceKind`를 업데이트하고 `delegatedIpns`·`resolvedCid`·`resolvedAtEpochMs`·`pendingIndexCid`·`stale`을 지우되, 다음 동기화가 여전히 동일한 발행자 신원을 강제하도록 고정 발행자를 유지합니다. 어느 쪽도 설치된 파일, 핀 또는 기록된 `lastCid`를 삭제하지 않습니다.
4. 모드만 변경하는 경우 신뢰 레코드를 유지합니다. 동일한 패키지 포인터의 동등한 철자는 새 서명 신원을 수립하지 않습니다.

### 5.2.2 오프라인 자체 검증

`verifyOffline(id, mode)`는 Kubo에 접속하거나 쓰기를 수행하지 않고 저장된 세대에 대해 설치된 패키지를 검증합니다. [동기화, WAL 및 상태 2.6절](./04-sync-wal-and-state-spec.md#26-데이터-락-l1--l0)의 유한 백오프로 데이터 잠금을 획득하며 이후에도 다른 작업이 잠금을 보유 중이면 실패합니다. 모드는 `FULL`(모든 색인 파일), `NON_BGA`(`bga` 카테고리 파일 건너뜀), `INSTALLED_ONLY`(기록된 `MANAGED` 파일만 고려)입니다. 결과 상태는 `PASS`, `DRIFT`, `INCOMPLETE`, `FAIL` 중 하나이며 `detail`과 `driftFiles`, `missingFiles`, `tamperedFiles` 목록과 함께 보고됩니다. 검증은 두 단계로 이루어집니다.

**1단계: 저장된 세대.** Client는 `<dataDir>/indexes/<id>.json`과 `<dataDir>/signatures/<id>.json`을 읽고 다음을 순서대로 평가해야(`MUST`) 합니다.

1. 인덱스 누락, 미서명 세대 또는 서명 파일 누락은 `INCOMPLETE`(`Missing signed generation`)를 보고합니다.
2. 저장된 `signedFilesDigest`가 저장된 서명의 `files_digest`와 다르면 세대 쌍 불일치이며 `INCOMPLETE`(`Index/signature generation mismatch`)를 보고합니다. 이는 중단된 세대 교체가 남기는 상태입니다([Spec 04 3.6절](./04-sync-wal-and-state-spec.md#36-구독별-아티팩트)).
3. 봉투는 인덱스 `id`와 `version`, 인덱스에서 재계산한 다이제스트, 저장된 패키지 레코드의 신뢰 발행자 IPNS ID(`rec.trustedIpnsId`; 봉투 메타데이터 검증 시에만 `stored.signerIpnsId`로 폴백), 그리고 저장된 세대의 기록된 위임(`rec.delegatedIpns`, 또는 구형 IPNS 레코드에서 `rec.delegatedIpns`가 비어 있을 때 레거시 `rec.address`)에 대해 검증되어야(`MUST`) 하며 — 현재 가변 `config.toml` 구독에서 기대 위임을 재계산해서는 절대 안 됩니다. 실패 시 검증 사유와 함께 `FAIL`을 보고하며 파싱 불가 메타데이터는 `FAIL`(`Invalid signed metadata: …`)을 보고합니다.
4. 저장된 `signedAtEpochMs` 또는 서명자가 봉투와 다르면 `INCOMPLETE`(`Signer metadata mismatch`)를 보고합니다. 패키지 레코드가 없거나 공백이 아닌 `resolvedCid`가 저장된 루트 CID와 다르면 `INCOMPLETE`(`Missing matching package state`)를 보고합니다.
5. 레코드의 신뢰 IPNS ID, 인증 패키지 ID 또는 서명 다이제스트가 봉투와 다르거나 `signedAtEpochMs`가 봉투의 값보다 크면 `FAIL`(`Generation disagrees with trusted state`)을 보고합니다.

**2단계: 설치된 바이트.** Client는 stat 캐시를 참조해서는 안 됩니다(`MUST NOT`). 범위 내의 각 파일을 읽고 해싱해야(`MUST`) 합니다.

1. 기록된 `installRoot`가 현재 배치 루트와 다르면 `INCOMPLETE`(`Installation root changed`)를 보고합니다. `RECOVERY_PENDING` 또는 `CLEANUP_PENDING` 상태의 레코드는 `INCOMPLETE`(`Pending transaction`)를 보고합니다.
2. 범위 내의 각 색인 파일에 대해 `MANAGED`로 기록되지 않은 파일은 `INSTALLED_ONLY` 모드에서 건너뛰고, `MODIFIED_BY_USER` 또는 `USER_DELETED`로 기록된 경우 *drift* 항목, 그 외에는 *missing* 항목입니다. 기록 해시가 비어 있거나 인덱스 전용 업데이트(`pendingIndexCid`)가 대기 중인 상태에서 기록 해시가 인덱스와 다른 `MANAGED` 파일은 *missing*입니다. 존재하지 않는 파일은 *missing*입니다. 일반 파일이 아니거나 SHA-256 또는 크기가 인덱스와 다른 파일은 *tampered*입니다.
3. `INSTALLED_ONLY` 모드에서 인덱스에 없는 모든 기록 `MANAGED` 경로는 *missing*입니다.
4. 변조된 파일이 하나라도 있으면 `FAIL`, 아니면 누락 파일이 있으면 `INCOMPLETE`, 아니면 드리프트 파일이 있으면 `DRIFT`, 아니면 검사된 파일이 하나도 없으면 `INCOMPLETE`, 그 외에는 `PASS`입니다.

### 5.3 서브패키지 체인

`verifySubpackageChain`은 이미 검증된 상위를 전제로 합니다. 요청된 자식 ID를 가진 첫 번째 서명 참조를 찾습니다. 미선언 자식은 실패해야(`MUST`) 합니다.

- **Pinned:** null이 아닌 실제 자식 CID가 서명된 `cid` 문자열과 같음을 요구합니다. 이 검사는 상위 서명에 의존하며 자식 봉투나 다이제스트를 요구하지 않습니다.
- **Dynamic:** 서명된 자식 봉투와 실제 자식 인덱스에서 독립적으로 계산된 공백 아닌 다이제스트를 요구합니다. `public_key`와 `ipns`가 모두 있으면 둘 다 해석하여 원시 키가 동일함을 요구합니다. `public_key`가 비어 있지 않으면 이를, 아니면 `ipns`를 사용합니다. 해당 신뢰 키, 요청 자식 ID 및 실제 다이제스트로 자식 봉투를 검증합니다.
- **Unresolved:** `DRAFT`로 실패합니다. 이 선언은 자식 신뢰를 수립하지 않습니다.

동적 헬퍼는 자식 참조를 명시적 서명자 제약으로 취급하며 위임 패키지 포인터의 구독 해석을 구현하지 않습니다. 동적 헬퍼는 기대 자식 서브패키지 목록을 전달하지 않으며 별도의 버전 비교, 타임스탬프 연속성 검사 또는 재귀 가져오기를 수행하지 않습니다. Client는 하나의 성공 링크로부터 하위 자손의 검증을 추론해서는 안 됩니다(`MUST NOT`). v0.1.0에서 이 헬퍼는 라이브러리 연산입니다. 원격 동기화는 상위의 선언을 확인하고 선언된 자식 트리를 제외하되 자동으로 동기화하지는 않습니다.

### 5.4 온디맨드 요청

가져온 베이스 패키지에 대해 Client는 패키지를 적용하기 전에 동일한 신뢰 선택, 필수 서명 검사, 매니페스트 검증 및 롤백 규칙을 사용해야(`MUST`) 합니다. `ipns://<package-k51>`에 대해서는 `syncOne`(5.2절)의 두 계층을 모두 적용합니다. 포인터와 같은 `delegated_ipns`를 가진 서명 v3 페이로드를 요구한 뒤, 동일한 `delegatedIpns` 포인터에 대해 고정된 이전 레코드(해당 IPNS 포인터의 CID 업데이트 전반에 걸쳐 발행자 TOFU, 롤백 하한, 패키지 ID 연속성 유지)에 대해 별도의 오프라인 발행자를 검증하거나 최초 사용 시 발행자 TOFU를 적용합니다. 베이스 및 append 요청은 구독 동기화(5.2절 항목 2)와 동일한 메타데이터 프로브를 사용합니다. `chick-pkg-index.json`을 가진 루트는 인덱스 세대로 읽습니다(5.2절 항목 3). 로컬 레코드와 폴더 이름은 `cid-` 뒤에 해석된 CID의 앞 16자(더 짧으면 전체 CID)를 붙이며 `delegatedIpns`와 `sourceKind`를 영속화합니다.

기존 로컬 차트 일치는 원격 가져오기 없이 요청을 충족할 수 있습니다. 요청 차트 대조는 SHA-256이 제공되면 SHA-256을, 아니면 MD5를 사용합니다. append 없는 베이스 요청은 커밋 전에 스테이징 또는 잔존 로컬 차트 중 일치가 존재해야(`MUST`) 합니다. 별도 append 경로(`appendIpfsHint`)의 경우, 가져온 append 루트에 `chick-pkg-sig.json`이 있으면 Client는 스테이징 전에 서명 봉투(및 `files_digest` / 파일별 디스크립터 크기·SHA-256)를 검증해야(`MUST`) 합니다. 모든 경우에 append는 관리 패키지 메타데이터(`chick-pkg.toml`, `chick-pkg-sig.json`, `chick-pkg-index.json`, `chick-pkg.json`) 또는 이미 관리 중인 파일의 덮어쓰기를 거부해야(`MUST`) 하며 `preserveOrig`가 활성화된 경우 기존 파일을 보존해야(`MUST`) 합니다([호스트 프로토콜](./03-host-protocol-spec.md) 참고).

## 6. 개인 키 내보내기 및 게시

오직 Tier 2 `package` 키만 Kubo 개인 키 내보내기 및 IPNS 이름 게시 대상이 됩니다. Tier 1 `publisher` 키는 절대(`MUST NEVER`) `<dataDir>/keys/`를 떠나서는 안 됩니다(`Publisher keys are offline-only and cannot be imported to Kubo`).

### 6.1 전송 및 대상 승인

Kubo **PeerID**는 수신 노드를 식별하며 오프라인 발행자의 **서명자 IPNS ID** 및 온라인 패키지 키의 **위임 IPNS ID** 모두와 별개입니다. Producer는 각 단계에서 두 신원을 모두 확인해야(`MUST`) 합니다. 다음 규칙은 직접 `package` 키 가져오기(`key-import-kubo`) 및 IPNS 게시용 자동 `package` 키 가져오기에 적용됩니다.

1. 호스트가 있고 URI 자격 증명이 없는 HTTP 또는 HTTPS 엔드포인트를 사용합니다. 자동 로컬 전용 구성은 비루프백 엔드포인트를 거부합니다. 루프백은 대소문자 비구분 `localhost` 또는 참조 구현이 루프백으로 인식하는 숫자 IP 리터럴을 의미하며, 다른 호스트 이름은 로컬 주소로 해석되더라도 해당하지 않습니다.
2. 비루프백 개인 키 전송에는 **HTTPS와 비어 있지 않은 Bearer 토큰**이 필수입니다. TOML 설정 `[kubo].auth_token_env`는 토큰을 담은 환경 변수 이름을 지정합니다. 원격 평문 HTTP로 Bearer 토큰을 절대 전송하지 마세요. 가져오기 전송 계층은 명시적 승인이 있더라도 이 제한을 강제해야(`MUST`) 합니다. 참조 HTTP 클라이언트는 리디렉션을 따르지 않습니다.
3. 패키지 키의 Kubo 안전 `kuboKeyName`으로 Kubo의 키 목록을 조회합니다. 기존 ID가 로컬 패키지 키의 `ipns_id`와 일치하면 개인 자료를 내보내지 않고 해당 키를 재사용합니다. 같은 이름 아래 다른 ID가 있으면 게시나 가져오기를 중단해야(`MUST`) 합니다.
4. 키가 없으면 전송 직전에 현재 상태와 함께 **활성 Kubo 클라이언트**에서 `verifyKeyExportTarget`을 호출하여 `/api/v0/id`를 다시 프로브합니다. HTTP 404, 405, 501은 알 수 없는 피어로 처리합니다. 잘못된 형식의 성공 응답이나 기타 요청 실패는 승인으로 전환되어서는 안 됩니다(`MUST NOT`).
5. 아래 결정 표를 적용합니다. 불일치 시 새로운 확인이 필요합니다. 이전 표시나 캐시된 프로브만으로는 전송을 승인해서는 안 됩니다(`MUST NOT`).

| `KeyExportApproval(endpoint, peerId, allowUnknownPeer)` | 필수 결정 |
| --- | --- |
| 승인 없음 | 알려진 현재 피어가 있는 루프백이며, 다른 공백 아닌 `lastActivePeerId`가 없고 일치하는 `keyExportPendingPeerId`가 없을 때만 허용. 그 외에는 명시적 승인 필수. |
| 공백 아닌 `endpoint`가 있는 승인 | 먼저 구성된 `kuboEndpoint`와 정확히 일치함을 요구한 뒤 아래 해당 피어 규칙 적용. |
| 공백 아닌 `peerId`가 있는 승인 | 방금 프로브한 PeerID와 정확히 일치함을 요구. 알 수 없거나 변경된 피어 거부. |
| 공백 `peerId`가 있는 승인 | `allowUnknownPeer = true`이고 현재 피어가 여전히 알 수 없는 상태임을 요구. 새로 알려진 피어는 새로운 확인 필수. |

GUI는 승인을 프로브된 엔드포인트와 피어 상태에 바인딩합니다. CLI `--confirm-peer`는 엔드포인트 바인딩 없고 `allowUnknownPeer = false`인 trimming된 알려진 PeerID를 제공하며 알 수 없는 피어를 승인할 수 없습니다. 이전 기록 ID가 없는 루프백 피어라도 그 신원을 확인할 수 없으면 여전히 확인이 필요합니다.

### 6.2 영속 게이트 및 가져오기 결과

`acknowledgePeer`는 알려진 PeerID를 요구하고 공급된 공백 아닌 기대값과 일치해야(`MUST`) 합니다. 다른 공백 아닌 `lastActivePeerId`를 교체할 때 새 ID를 `lastActivePeerId`뿐 아니라 `keyExportPendingPeerId`에도 저장합니다. 대기 ID는 재시작 후에도 `state.json`에 유지됩니다. 노드 변경 승인만으로는 내보내기 게이트를 해제해서는 안 됩니다(`MUST NOT`).

승인 후 2.3절의 `package` 키 PEM을 파일명 `key.pem`의 멀티파트 필드 `file`로 `arg`에 키의 `kuboKeyName`, `format=pem-pkcs8-cleartext`를 지정하여 `/api/v0/key/import`로 전송합니다. HTTP 200과 패키지 키의 `ipns_id`와 정확히 일치하는 공백 아닌 JSON `Id`를 요구합니다. 오류는 개인 자료가 포함될 수 있는 응답 본문을 에코해서는 안 됩니다(`MUST NOT`).

직접 가져오기의 경우 알려진 확인 피어에서 성공한 뒤 이를 `lastActivePeerId`로 저장하고 해당 피어와 같을 때만 `keyExportPendingPeerId`를 지웁니다. 자동 가져오기의 경우 동일한 업데이트가 성공적인 이름 게시 후에 발생합니다. 두 경우 모두 참조 구현은 `<keyId>.meta.json`에 `sync_state = SYNCED_KUBO`를 기록하고 `last_used_at_epoch_ms`를 업데이트합니다. 알 수 없는 피어 승인과 기존 키 재사용은 대기 ID를 지우지 않습니다.

### 6.3 업로드 일관성 및 부분 성공

게시기는 어느 방향으로든 겹치는 패키지 디렉터리와 데이터 디렉터리를 거부해야(`MUST`, [패키지 포맷 5.1절](./01-package-format-spec.md#51-경계-및-2단계-제외)) 하며 미해결 서브패키지가 있는 패키지도 거부해야(`MUST`) 합니다. IPNS 게시의 경우 스캔 및 게시 이력을 확인한 뒤, 새 인덱스나 서명을 작성하기 전에 패키지 키를 바인딩합니다. 이후 실패는 성공한 바인딩을 되돌리지 않습니다. 게시기는 여전히 유효한 기존 서명을 재사용하거나(6.5절) 재스캔하여 봉투를 작성하는 서명을 수행합니다. 서명 전에 게시기는 스캔으로부터 `chick-pkg-index.json`을 파생([패키지 포맷 6.3절](./01-package-format-spec.md#63-교차-검증-및-파생))하여 패키지 루트에 원자적으로 작성하며, JSON이 16 MiB를 초과하는 인덱스는 거부합니다(`Package index exceeds size limit`). `chick-pkg-sig.json`을 다시 읽어 방금 선택한 서명으로 파싱되고 `files_digest`가 스캔 다이제스트와 일치하지 않으면 반드시(`MUST`) `Package changed while signing`으로 실패해야 합니다.

업로드는 정렬된 분류 경로들과 `chick-pkg-index.json`, `chick-pkg-sig.json`을 `pin=false`인 단일 스트리밍 멀티파트 요청으로 전송합니다. 업로드 자체로는 아무것도 핀하지 않습니다. 스트리밍 중 송신자는 실제로 전송하는 모든 파일의 SHA-256과 바이트 수를 계산합니다(`MultipartDirectoryStream`). Kubo가 루트 CID를 반환한 후 게시기는 두 번째 디스크 스캔이 아니라 전송된 값으로부터 다음을 반드시(`MUST`) 검증해야 합니다.

1. CID가 유효한 CID이고 스트림이 모든 파일을 완료했음(아니면 `Incomplete directory upload`).
2. 모든 색인 파일에 대해 전송된 SHA-256과 크기가 스캔 값과 같음(아니면 `Package changed while uploading: <path>`).
3. `chick-pkg-sig.json`의 전송된 SHA-256이 업로드 전에 읽은 서명 텍스트의 SHA-256과 같음(아니면 `Signature changed while uploading`).
4. `chick-pkg-index.json`의 전송된 SHA-256과 바이트 수가 서명 전에 생성된 인덱스 텍스트와 같음(아니면 `Index changed while uploading`).

이는 서명과 업로드 사이의 TOCTOU(time-of-check/time-of-use) 간극을 닫아 서명된 다이제스트, 전송된 바이트, 반환된 CID가 동일한 스냅샷을 기술하도록 보장합니다. 불일치가 발생하면 어떤 핀, MFS 링크 또는 상태 레코드도 작성되기 전에 작업을 중단해야(`MUST`) 합니다. 이 검사는 반환된 CID를 별도로 다시 다운로드하여 검증하지는 않습니다.

검증 후 게시기는 데이터 잠금을 획득하고 그 안에서 상태를 다시 읽어 재게시 가드(6.6절)를 적용합니다. 그런 다음 하나의 임계 구역으로 새 루트의 재귀 `pin/add`, 이전 루트 핀 해제, MFS 링크 및 `state.json` 레코드를 커밋합니다. 어느 단계든 실패하면 보상 처리됩니다. 이전 핀과 링크를 복원하고 실패한 시도가 새로 만든 핀만 제거하며 이전에 존재했거나 다른 소유자가 보유한 핀은 건드리지 않습니다. 따라서 실패하거나 취소된 업로드는 미참조 핀을 남기지 않습니다. 시딩 및 MFS 비활성화(`--no-mfs`)는 핀과 링크를 건너뛰되 CID는 여전히 기록합니다.

CID와 게시 레코드는 선택적 IPNS 게시 **전에** 커밋됩니다. 업로드 후 IPNS 오류는 `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN`(요청이 전송되었으나 응답이 유실되어 이름이 업데이트되었을 수도 아닐 수도 있음) 또는 `FAILED`(6.5절) 중 하나의 사유를 가진 부분 결과를 남깁니다. `publishIpnsOnly`를 통한 재시도는 CID를 검증해야(`MUST`) 하고, 해당 패키지 ID의 저장 게시 레코드가 정확히 그 CID와 일치하는 `ipnsId` 및 `ipnsKeyId`/`ipnsKeyName`을 가지며 해당 패키지 ID에 바인딩된 Tier 2 `package` 키임을 요구해야 합니다. 오래된 CID나 불일치 키는 `Refusing stale IPNS publish for <id>` 또는 `Refusing IPNS publish with mismatched key`로 거부됩니다. 재시도는 동일한 내보내기 경계를 사용합니다.

**잠금 순서 및 대기 IPNS.** IPNS 게시는 모든 데이터 잠금(`L0`) 구간 전에 IPNS-ID별 잠금 `L1`(위임 패키지 키의 `ipns_id`를 키로 함)을 획득하며 `name/publish`는 `L0` 밖에서 실행됩니다. 동일 IPNS ID의 두 게시는 직렬화되고 서로 다른 ID는 병렬 진행됩니다([동기화, WAL 및 상태 2.6절](./04-sync-wal-and-state-spec.md#26-데이터-락-l1--l0) 및 [4.4절](./04-sync-wal-and-state-spec.md#44-시딩-정책-및-핀-교체)). 위임 `ipnsId`가 있으나(`!ipnsId.isBlank()`) 아직 IPNS에 게시되지 않은 커밋 CID 게시물은 일시적 `name/publish` 실패나 응답 유실 후를 포함해 `ipnsPublished = false`를 유지하며, reconcile이 이를 `IPNS_PENDING`으로 보고합니다([5.1절](./04-sync-wal-and-state-spec.md#51-평면planes)). CID 전용 게시물(`ipnsId = ""`)은 절대 `IPNS_PENDING`으로 보고되지 않습니다. Client는 저장된 게시물이 방금 게시한 CID 및 위임 IPNS 키를 여전히 가지고 있을 때만 `ipnsPublished = true`를 기록합니다. 그사이 더 새로운 CID가 커밋되었다면 이전 시도는 새 레코드를 대기 상태로 두고 `IPNS_STALE` 경고를 발행합니다.

### 6.4 키 스코프 및 2계층 위임 자격

두 키 계층은 엄격하게 서로소(disjoint)인 책임을 가집니다.

| 키 계층 (`key_scope`) | `chick-pkg-sig.json` 서명 | Kubo 내보내기/가져오기 | 직접 패키지 IPNS 게시 |
| --- | --- | --- | --- |
| Tier 1 `publisher` (오프라인) | 임의 개수의 패키지에 **허용** (CID 전용 또는 `delegated_ipns`로 Tier 2 `package` 키에 위임). | **거부** (`Publisher keys are offline-only and cannot be imported to Kubo`). | **거부** (`IPNS publishing requires a package key`). |
| Tier 2 `package` (온라인) | **거부** (`Package signing requires an offline publisher key`). | **허용** (6.1절 전송 및 피어 게이트 적용). | 바인딩된 단일 패키지에 한해 **허용** (`--ipns --ipns-key <pkg>` 또는 `publish-ipns-only --ipns-key <pkg>`). |

`package` 키는 생성 시(`--bind-package <id>`) 또는 최초 위임 시 패키지 ID에 바인딩할 수 있습니다. `--cli sign --ipns-key`와 IPNS 게시 모두 매니페스트 ID에 대해 `bindPackageId`를 강제해야(`MUST`) 합니다. 해당 ID에 이미 바인딩된 다른 패키지 키가 있으면 생성이나 복구 가져오기를 포함해 바인딩을 막아야(`MUST`) 합니다. 바인딩은 데이터 잠금(`L0`)을 보유하고 키 쌍을 다시 로드·재검증하며 스코프 `package`를 요구하고 `bound_package_id`와 함께 `<keyId>.json`과 `<keyId>.meta.json`을 별도 교체로 재작성합니다. 이미 다른 ID가 기록되어 있으면 `Key already bound to <id>`로, 다시 로드한 키의 IPNS ID가 다르면 `Keystore key changed`로 반드시(`MUST`) 실패해야 합니다. 바인딩된 ID는 공개 키 레코드에 `bound_package_id`로 나타나며 비밀이 아닙니다.

### 6.5 서명 재사용, 단조 시각 및 수명 주기 상태

**재사용.** 게시는 변경되지 않은 패키지에 재서명해서는 안 됩니다(`MUST NOT`). 기존 `chick-pkg-sig.json`이 파싱되고, 선택된 오프라인 `publisher` 키로 만들어졌으며(동일한 `public_key`, `ipns_id`, `key_algo`, `key_format`, `key_scope = publisher`, 그리고 일치하는 `delegated_ipns` — CID 전용은 빈 값, IPNS 위임 게시는 선택한 `package` 키의 `ipns_id`), 현재 스캔에 대해 `SIGNED`로 검증될 때(동일한 `id`, `version`, 스코프, `delegated_ipns`, `files_digest`, `subpackages`, [5.1절](#51-봉투-검사-및-로컬-상태))만 재사용할 수 있습니다(`MAY`). 재사용은 `signed_at`과 결과 CID를 안정적으로 유지합니다. CID 전용과 IPNS 위임 게시 간 전환이나 위임 `package` 키 변경은 `delegated_ipns`를 변경하므로 새 서명을 생성합니다. 재사용할 `signed_at`이 마지막 기록 게시물의 `signedAtEpochMs`보다 이전이거나 같으면서 다이제스트가 기록된 `publishedFilesDigest`와 다르면 게시기는 대신 재서명합니다.

**단조 `signed_at`.** 새 서명을 생성할 때 `signed_at_epoch_ms`는 반드시(`MUST`) `max(now, previous + 1)`이어야 합니다. 여기서 `now`는 밀리초 단위 현재 벽시계 시각이고 `previous`는 마지막 기록 게시물의 `signedAtEpochMs`와 읽을 수 있는 기존 서명 파일 타임스탬프 중 큰 값입니다(읽을 수 없는 파일은 무시되고 재서명으로 복구됨). `previous`가 64비트 최대값이면 서명기는 `Signature timestamp overflow`로 실패해야(`MUST`) 합니다. 따라서 시계가 뒤로 가더라도 정당한 업데이트가 롤백처럼 보이지 않으며 한 패키지의 두 서명이 동일한 타임스탬프를 공유하지 않습니다.

**자체 검증.** 봉투를 작성한 후 서명기는 선택된 키의 IPNS ID에 대해 패키지를 재검증하고, 작성된 파일을 다시 파싱하여 자신이 생성한 봉투와 같음을 요구해야(`MUST`) 합니다. 그렇지 않으면 `Signature self-verification failed`로 실패합니다.

**2축 상태 모델.** 로컬 제작과 원격 게시는 독립적입니다. 패키지는 마지막 업로드가 `PUBLISHED_IPNS`인 동안 로컬에서 `DIRTY`일 수 있습니다.

| 축 | 값 | 정의 기준 |
| --- | --- | --- |
| 로컬 제작 (`AuthoringState`) | `DRAFT`, `INDEXED`, `SIGNED`, `DIRTY`, `INVALID` | `chick-pkg-sig.json` 대비 현재 파일(5.1절). 제외 규칙으로 제외된 파일은 절대 `DIRTY`를 유발하지 않음. |
| 게시 (`PublishState`) | `UNPUBLISHED`, `UPLOADING`, `CID_COMMITTED`, `PUBLISHED_CID`, `PARTIAL_CID_ONLY`, `PUBLISHED_IPNS` | 기록된 게시물과 IPNS 결과. |

게시 전이는 업로드 시작 시 `UNPUBLISHED → UPLOADING`, 핀·MFS 링크·상태 레코드 커밋 후 `UPLOADING → CID_COMMITTED`(6.3절), 이후 IPNS 미요청 시 `CID_COMMITTED → PUBLISHED_CID`, 성공 시 `→ PUBLISHED_IPNS`, 실패 시 `→ PARTIAL_CID_ONLY`입니다. `PARTIAL_CID_ONLY → PUBLISHED_IPNS`는 `publishIpnsOnly` 성공에 따릅니다. 커밋 전에 실패하거나 취소된 업로드는 이전 게시 상태를 변경하지 않습니다.

부분 실패는 `PublishOutcomeReason`을 동반합니다. `OK`는 성공 값, `CANCELLED`는 작업 취소, `REMOTE_OUTCOME_UNKNOWN`은 IPNS 요청을 보냈으나 사용 가능한 응답이 도착하지 않아 원격 이름이 변경되었을 수도 아닐 수도 있음을 의미하고, `FAILED`는 거부된 응답 등 그 외 모든 오류를 포괄합니다. 연결 거부와 취소는 unknown으로 보고되지 않습니다. 부분 결과에는 여전히 커밋된 CID가 담깁니다.

### 6.6 재게시 가드 및 IPNS 게시

**변경 보호.** 동일한 발행자와 폴더이며 이전에 위임된 키가 없는 최초의 CID 전용 → IPNS 승격에는 `--allow-republish-change`가 필요하지 않습니다. 기존 게시물의 폴더, 발행자 또는 확립된 위임을 변경하려면 해당 플래그가 필요합니다(`Changing publication key or folder requires --allow-republish-change`). 로컬 키 식별자뿐 아니라 실제 발행자 `signerIpnsId`와 위임 `ipnsId`를 저장된 신원과 비교합니다. 이름이나 키 ID를 재사용해도 변경된 k51을 숨겨서는 안 됩니다(`MUST NOT`). 이 플래그는 1:1 바인딩 규칙을 면제하지 않습니다. 가드는 서명 전과 데이터 잠금 하에서 다시 평가됩니다. 잠금을 보유한 동안 게시기는 동일 패키지 ID의 다른 게시물이 그사이 더 늦은 `signedAtEpochMs`를 기록했거나 동일한 시각에 다른 다이제스트를 기록한 경우 `A newer publication was committed during upload`로 거부해야(`MUST`) 합니다.

**게시 레코드.** 레코드는 CID와 위임 `ipnsId`(CID 전용 릴리스는 빈 문자열) 외에도 발행자의 `keyId`, `keyName`(표시 이름), `signerIpnsId`, 위임 패키지 키의 `ipnsKeyId`와 `ipnsKeyName`, 그리고 `publishedFilesDigest`, `signedAtEpochMs`, `cidProfile`(`kubo-v0-rawleaves-cidv1-1m`)을 저장합니다. 이들은 가산 필드입니다([상태](./04-sync-wal-and-state-spec.md)).

**IPNS 게시.** 위임 패키지 IPNS 이름으로의 게시는 프로세스 간에 패키지 IPNS ID별(`L1`)로 직렬화되어야(`MUST`) 하며 레코드 업데이트 시 `L0` 하에서 수행됩니다. 게시기는 먼저 Kubo의 키 목록을 조회합니다. `ipnsKey.kuboKeyName()` 이름에 다른 ID가 있으면 게시를 중단해야(`MUST`) 합니다(`Kubo already has a different key named '<kuboKeyName>'`). 없는 `package` 키는 6.1절에 따라 가져옵니다. 그런 다음 수명 옵션(기본 `8760h`)과 함께 `/ipfs/<cid>`를 게시합니다. 응답 도착 전에 실패한 요청은 `REMOTE_OUTCOME_UNKNOWN`(6.5절)으로 보고됩니다. 응답은 공백 아닌 `Name`을 포함해야(`MUST`, `Missing published IPNS name`) 하며 그 이름은 패키지 키의 `ipns_id`와 같아야(`MUST`, `Published IPNS name does not match signing key`) 합니다. `Value`를 포함한 응답은 정확히 `/ipfs/<cid>`를 보고해야(`MUST`, `Published IPNS value does not match requested CID`) 합니다. 그래야만 레코드가 `ipnsPublished`로 표시됩니다.

## 7. 상호운용성 테스트 벡터

오프라인 `publisher` 서명자로 결정적 RFC 8032 테스트 벡터 1 Ed25519 키 쌍을 사용합니다(32바이트 시드 `9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60`, 32바이트 원시 공개 키 `d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a`, Base64 `11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=`, 파생 `ipns_id` `k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq`).

정확히 두 개의 색인 파일을 사용하며 둘 다 `other`, `preserve = false`입니다. 파일 `a.txt`는 줄바꿈 없는 ASCII `abc`입니다. 파일 `chick-pkg.toml`은 BOM과 빈 줄 없이 각각 LF로 끝나는 다음 6개 UTF-8 줄로 구성됩니다. 상위 서명을 계산하기 위해 자식 디렉터리가 존재할 필요는 없습니다.

```toml
schema = 1
id = "demo"
[[subpackages]]
id = "art"
path = "絵"
public_key = "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="
```

| 파일 | 바이트 | SHA-256 |
| --- | ---: | --- |
| `a.txt` | 3 | `ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad` |
| `chick-pkg.toml` | 123 | `a99fe9b1c67f28ccff0590dc09453facea120d3b54829b73cfbc89868b606c93` |

봉투는 `chick-pkg-sig.json`으로 저장됩니다. 파일명은 서명 페이로드의 입력이 아니므로(4.2절) 아래의 **500바이트** CID 전용 `chick-pkg-sig-v3` 페이로드, 그 SHA-256 및 서명은 파일명과 무관합니다. 다음 CID 전용 봉투(`delegated_ipns` 생략 → 페이로드에서 `delegated_ipns=0:`)는 해당 인덱스와 TOML 자식 목록에 대해 검증되어야(`MUST`) 하며, 이와 일치하는 패키지의 로컬 검증은 `valid = true`, `reason = OK`, `authoring_state = SIGNED`(폐기된 `PUBLISHED`가 아님)를 보고합니다. TOML이 `version`도 `key_scope`도 선언하지 않으므로 서명된 빈 버전은 빈 파싱 버전과 일치하며 필수 `publisher` 스코프가 성립합니다. Markdown 체크아웃에서 벡터를 추출할 때 주변 문서가 CRLF를 사용하더라도 TOML과 페이로드에는 LF를 사용하세요.

```json
{
  "schema": 1,
  "id": "demo",
  "version": "",
  "key_algo": "ed25519",
  "key_format": "pem-pkcs8-cleartext",
  "key_scope": "publisher",
  "public_key": "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
  "ipns_id": "k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq",
  "files_digest": "a58c51c0e9e21db99a12c4ea76456328ae34ee886aaef28070561bdf91fba0d3",
  "subpackages": [
    {"id":"art","path":"絵","mode":"dynamic","public_key":"11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo="}
  ],
  "signed_at_epoch_ms": 1700000000000,
  "signature": "o6MniwZ3UIFqy4Q+EzbQAcMMkrdj/2vJ0ADTcyKQY0ls3tBQDqpDeEZmnirb0XGRXH8djfcR4qdazE/jlSX7Ag=="
}
```

정규 CID 전용 `chick-pkg-sig-v3` 페이로드는 마지막 줄 뒤의 LF를 포함하여 **500바이트**입니다. 진단용 SHA-256은 `db96e9c7ba868538b80c9624434e316b42dfc3c4bef9c7e18c10fc0cf8cbfe02`입니다. 다음 페이로드 자체에 대해 서명을 검증합니다.

```text
chick-pkg-sig-v3
id=4:demo
version=0:
key_algo=7:ed25519
key_format=19:pem-pkcs8-cleartext
key_scope=9:publisher
public_key=44:11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=
ipns_id=62:k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq
delegated_ipns=0:
files_digest=64:a58c51c0e9e21db99a12c4ea76456328ae34ee886aaef28070561bdf91fba0d3
signed_at=13:1700000000000
sub_count=1:1
sub.id=3:art
sub.path=3:絵
sub.cid=0:
sub.ipns=0:
sub.public_key=44:11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=
```

**위임 IPNS 변형.** `delegated_ipns=0:`을 별도의 Tier 2 패키지 IPNS 키(RFC 8032 테스트 벡터 2 공개 키 `3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c`, 파생 `delegated_ipns` `k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw`)로 교체하면 **563바이트** 페이로드(`delegated_ipns=62:k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw`), SHA-256 `13b0af2cc2d1f6791525f795ad768004fa427b38db4531de35b262a7f39b98f4`, Ed25519 서명 `Qf7GFcMzscCjzAbc9ZuUVHXunK+ZfNf9TN7ShHZP3V/ZKWdDoJmjhPXnuhWGTHn9oXqT452/Ta+DmTjCMrB8Aw==`이 생성됩니다. `expectedDelegatedIpns = k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw`로의 검증은 성공해야(`MUST`) 하며, `expectedDelegatedIpns = ipns_id`(`k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq`)를 전달하면 `Delegated IPNS must not equal publisher signer key`로 실패해야(`MUST`) 합니다.

**부정 검사.** `sub.path=3:絵`를 `sub.path=1:絵`로 바꾸면 서명 검증이 실패해야(`MUST`) 합니다. `a.txt`만 `abc` 뒤에 LF가 붙은 값으로 바꾸면 현재 다이제스트 검사가 실패해야(`MUST`, `authoring_state = DIRTY`) 합니다. 설치된 타임스탬프가 `1700000000001`이면 원본 서명이 여전히 유효하더라도 원격 롤백 거부가 발생해야(`MUST`) 합니다.

함께 보기: [게시 및 서명 가이드](../../docs/ko/publishing.md).
