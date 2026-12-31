<!-- Translation Source: docs/package-format.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# 패키지 포맷 (`chick-pkg.toml`)

`chick-pkg` 패키지는 두 경계로 정의되는 **폴더**입니다.
- **상위 경계(Upper boundary):** `./chick-pkg.toml`이 위치한 폴더가 패키지 루트입니다.
- **리프 경계(Leaf boundary):** 임의의 중첩 깊이에 있는 차트 파일(`.bms`, `.bme`, `.bml`, `.pms`, `.bmson`)이 차트 노드를 정의합니다.

제작자는 약 7줄의 메타데이터를 한 번만 작성하면 되며, 차트 탐색, 선택적 제작자 재정의가 포함된 동영상 BGA 감지, 제외 필터링 및 해시 인덱싱은 자동으로 수행됩니다.

---

## 1. 제작자 메타데이터 (`./chick-pkg.toml`)

```toml
schema = 1
id = "sample-pack"            # 소문자 [a-z0-9][a-z0-9-]{0,63}
name = "Sample Pack"          # 표시 이름 (구독 폴더 이름은 구독별로 설정; 온디맨드는 cid-<prefix> 사용)
version = "2026-12-28-r1"     # <year>-<month>-<day>[-<tag>], 0-패딩 강제 없음 (예: 2026-1-5-r1); 월 1-12, 일 1-31; 구형 YYYYMMDD 형식은 더 이상 허용되지 않음
authors = ["Author / Team"]
event = "Sample Event"        # 선택 항목; 비워 두면 파일에서 생략됨
preserve_stagefile = true     # #STAGEFILE / #BANNER / #BACKBMP를 일반 파일로 유지
```

모든 필드는 엄격하게 타입을 검사합니다. 잘못된 TOML 타입의 값(예: `authors = "me"`, `preserve_stagefile = "yes"`, `[ignore] patterns = "private/**"`)은 기본값으로 조용히 대체되지 않고 오류로 처리됩니다. 루트의 `authors`와 `event` 키만 읽으며, 레거시 `[meta]` 테이블은 무시되고 메타데이터를 저장할 때 제거됩니다.

### 선택적 섹션 (예외용)

```toml
absorb_nested = false             # true = 자체 chick-pkg.toml을 가진 하위 폴더를 흡수
key_scope = "publisher"           # 서명 시 선택 사항. package 키는 IPNS 포인터만 유지할 수 있음.

[bga]
include = ["bonus/movie/*.png"]   # 추가 파일을 강제로 BGA로 취급
exclude = ["song01/title.mp4"]    # 강제로 일반 파일로 유지

[ignore]
patterns = ["work/**", "**/*.psd"]   # 패키징/인덱싱 시 추가 제외 패턴 ("patterns"가 유일한 키)

[preserve]
paths = ["song01/custom.bms"]     # 로컬에서 수정된 사본을 절대 덮어쓰지 않음

[sabun]
org_md5 = ["fedcba9876543210fedcba9876543210"]   # 차분 팩이 참조하는 베이스 차트

[[subpackages]]
id = "extra-pack"
path = "extra"                    # 기본값은 id
cid = "bafy..."                   # 고정 스냅샷 (상위 서명에 포함됨)

[[subpackages]]
id = "live-pack"
ipns = "k51..."                   # 동적 추적 (또는 public_key = "...")
```

`publisher` 키만 패키지에 서명할 수 있습니다. 파서는 `key_scope = "package"`를 인식하지만 서명 시 거부됩니다. IPNS 포인터를 위임하려면 별도의 `package` 키와 함께 `--ipns-key`를 사용하세요.

각 `[[subpackages]]` 항목은 고유한 `id`와 `path`가 필요하며 `cid` 또는 `ipns`/`public_key` 중 하나만 설정해야 합니다(둘 다 설정 불가). 셋 중 아무것도 설정하지 않은 항목은 *미해결(unresolved)* 상태이며 파싱은 되지만 이를 포함한 패키지 게시는 거부됩니다.

### Glob 규칙

`[ignore].patterns`, `[bga].include`, `[bga].exclude`, `[preserve].paths`는 모두 동일한 이식 가능한 glob 방언을 사용하므로 Windows, Linux, macOS에서 인덱스(및 서명 다이제스트)가 동일하게 생성됩니다.

| 규칙 | 동작 |
| --- | --- |
| 구분자 | 항상 `/`이며 패키지 루트 기준 전체 상대 경로와 대조합니다. 백슬래시(`\`)는 구분자가 아니라 이스케이프 문자입니다. |
| 대소문자 | 항상 대소문자를 구분하지 않습니다(`**/Readme.TXT`는 `docs/readme.txt`와 일치). |
| `*`, `?` | **단일 경로 세그먼트 내**(`/ ` 제외)에서 임의 문자열 또는 정확히 1문자와 일치합니다. 따라서 `*.psd`는 루트 파일만 일치하며 모든 깊이에 대해서는 `**/*.psd`를 사용하세요. |
| `**` | 전체 세그먼트(`**/x`, `a/**/x`, 끝의 `a/**`)로서 디렉터리 경계를 넘습니다. `**/x`는 `x`와 `a/b/x` 모두와 일치합니다. |
| 후행 `/` | `Extras/`는 `Extras` 폴더 아래의 모든 항목을 의미합니다(`Extras/**`와 동일). |
| `[abc]`, `[a-z]`, `[!b]` | 1문자(`/` 제외), 선택적 범위 또는 부정 지정. |
| `\` 이스케이프 | 다음 문자를 리터럴로 일치시킵니다. 예: `**/\[SP\]/*.png`는 문자 그대로 `[SP]`라는 이름의 폴더와 일치합니다. |
| 오류 | 빈 패턴, 닫히지 않은 `[`, 후행 `\`는 `Invalid glob in <section> '<pattern>'` 오류로 스캔을 중단합니다. |

`[ignore]`는 `patterns`만 허용합니다. `[ignore]`에 남아 있는 `paths = [...]` 키는 무시되지 않고 거부됩니다. 루트 `chick-pkg.toml` 자체는 절대 제외할 수 없습니다.

---

## 2. 폴더 경계, 원본 파일명 및 제외 규칙

```text
my-pack/
  chick-pkg.toml
  day1/
    artist-a - song/       <- 차트 노드 (차트 포함)
      song_7key.bms
      bga.mp4
      nested-extra/        <- 중첩 차트 노드 (단독 플레이 불가해도 유지)
        extra.bme
  docs/readme.txt          <- 비차트 폴더: 일반 파일
```

| 상황 | 규칙 |
| --- | --- |
| 패키지 루트 | `chick-pkg.toml`을 포함하는 폴더. |
| 패키징 대상 | 아래 제외 규칙을 뺀 루트 하위 임의 깊이의 **모든 일반 파일**(차트, 오디오, 이미지, 동영상, 루트 `README`, 기타 부가 파일). 빈 폴더는 유지되지 않습니다. 파일 옆에 차트가 없어도 포함됩니다. |
| 차트 노드 | 임의 중첩 깊이에 차트 파일을 포함하는 모든 폴더(중첩 리프 폴더 유지). 차트 노드는 자동 BGA 감지를 위해 어느 폴더가 파일을 *소유*하는지만 결정하며 포함 필터가 아닙니다. |
| 여러 곡에 걸친 동일 파일명 (`bga.mp4`) | `#BMPxx`, `#VIDEOFILE`, `#STAGEFILE`은 참조하는 차트의 폴더를 기준으로 엄격하게 상대 해석됩니다. |
| 제작자 번들 부가 파일 (`.bms_`, `.xxx`, `readme.txt`) | 일반 파일로 보존됩니다. |
| 중첩 `chick-pkg.toml` | 기본적으로 독립 패키지로 제외됩니다. 흡수하려면 `absorb_nested = true`를 설정하세요. |
| 차분 팩 (`[sabun]`) | 별도 오버레이 병합 엔진 없이 일반 패키지로 취급되며 `org_md5`는 서술적 메타데이터입니다. |

### 경로 안전성 및 원본 파일명
파일명은 제작된 그대로 보존됩니다(차트가 참조하는 유효한 특수 문자 및 인코딩 깨짐(mojibake) 파일명 포함; BMS 헤더는 UTF-8 우선, CP932 폴백으로 파싱). 안전하지 않은 경로만 거부됩니다.
- `..` 상위 경로 탐색, 절대 경로, 심볼릭 링크
- Windows 예약 이름(`CON`, `PRN`, `AUX`, `NUL`, `COM0-9`, `LPT0-9`)
- 금지 문자(`< > : " / \ | ? *`, 제어 문자) 또는 끝의 마침표/공백
- 대소문자 비구분(NTFS) 경로 충돌
- 예약 메타데이터 이름: `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`은 **대소문자와 무관하게**(`CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json`, `Chick-Pkg.toml` 등) 일반 파일로 거부됩니다. 정확한 소문자 파일만 패키지 루트에 놓일 수 있으며 페이로드가 아닌 메타데이터로 취급됩니다. 동일한 규칙이 `chick-pkg.json` 파일 목록, 파생 `chick-pkg-index.json` 파일 목록 및 IPFS에서 읽은 패키지에도 적용됩니다.
- 플러그인 데이터 디렉터리(`--data-dir`)는 패키지 폴더 내부에 있을 수 없으며, 패키지 폴더도 데이터 디렉터리 내부에 있을 수 없습니다. 어느 쪽이든 겹치면 `Package and data directories must not overlap` 오류로 스캔을 중단합니다.

### 2단계 제외(2-Tier Ignore)
기본 내장 제외는 패키징 시 점 디렉터리(`.git/` 등), 루트 `chick-pkg-index.json`과 `chick-pkg-sig.json`(둘 다 게시 시 생성), 그리고 OS/런타임 불필요 파일(`.beatoraja-*`, `.DS_Store`, `Thumbs.db`, `desktop.ini`, `._*`)을 항상 건너뜁니다. `[ignore].patterns`로 확장할 수 있습니다([Glob 규칙](#glob-규칙) 참고). 제외된 파일은 인덱스에 들어가지 않습니다. 게시 전에 항상 `--cli scan-local --dir <path>`로 검증하세요.

---

## 3. BGA 분류 (3계층)

| 계층 | 소유자 | 규칙 |
| --- | --- | --- |
| Level 0 (자동) | 플러그인 / 패커 | **동영상** 확장자(`.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v`, `.avi`)만 BGA로 간주합니다. 한 곡 폴더 내 동일 어간(stem)의 다중 포맷 동영상(예: `BGA.mp4` + `BGA.mpg`)은 함께 묶입니다. 정적 `#BMPxx` 이미지와 `#STAGEFILE` / `#BANNER` / `#BACKBMP`(`#RANDOM` 분기 내부 포함)는 일반 파일로 유지됩니다. |
| Level 1 (예외) | 제작자 | `[bga].include`는 PNG 같은 비동영상 파일도 BGA로 지정할 수 있습니다. 둘 다 일치하면 `[bga].exclude`가 우선합니다. 차트 파일은 차트 카테고리를 유지합니다. |
| Level 2 (인덱스) | 기계 생성 | 파일별 역할(`bga`, `chart`, `audio`, `other`) 및 SHA-256(수동 편집 금지). |

---

## 4. 클라이언트 해석 순서, `chick-pkg.json` 및 안전 한도

클라이언트는 패키지 루트 CID를 다음 순서로 검사합니다.
1. **`chick-pkg-index.json`** (표준 게시기가 작성하는 파생 패키지 인덱스, `schemaVersion: 1`; [파생 인덱스 (`chick-pkg-index.json`)](#파생-인덱스-chick-pkg-indexjson) 참고)
2. **`chick-pkg.toml`** (표준 제작자 메타데이터; 표준 게시기는 `chick-pkg.toml` + `chick-pkg-index.json` + `chick-pkg-sig.json`을 작성)
3. **`chick-pkg.json`** (선택적 명시 인덱스, `schemaVersion: 1`, 외부/사전 색인 팩 지원)
4. **평면 트리(Plain tree)** (레거시 난이도표 폴백; [레거시 난이도표 IPFS 규칙](legacy-table-ipfs.md) 참고)

```json
{
  "schemaVersion": 1,
  "id": "sample-pack",
  "name": "Sample Pack",
  "version": "2026-12-28-r1",
  "charts": [
    {
      "path": "song01/another.bms",
      "md5": "0123456789abcdef0123456789abcdef",
      "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
      "org_md5": ["fedcba9876543210fedcba9876543210"]
    }
  ],
  "files": [
    { "path": "song01/another.bms", "fileSize": 48120, "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", "category": "chart", "preserve": false },
    { "path": "song01/bga.mp4", "fileSize": 12451840, "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "category": "bga", "preserve": false }
  ]
}
```

### 파생 인덱스 (`chick-pkg-index.json`)

`--cli publish`(및 GUI)는 서명에 사용한 것과 동일한 스캔 결과로부터 `chick-pkg-index.json`을 생성하고 `chick-pkg-sig.json` 옆에 업로드합니다. 수동으로 작성하지 않습니다. 이를 통해 구독자는 전체 트리를 순회하는 대신 작은 파일 3개(인덱스, TOML, 서명)만 읽어 릴리스의 모든 파일, 크기, SHA-256 및 차트 해시를 파악할 수 있습니다.

```json
{
  "schemaVersion": 1,
  "id": "sample-pack",
  "version": "2026-12-28-r1",
  "charts": [
    {
      "path": "song01/another.bms",
      "md5": "0123456789abcdef0123456789abcdef",
      "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
      "org_md5": ["fedcba9876543210fedcba9876543210"]
    }
  ],
  "files": [
    { "path": "song01/another.bms", "fileSize": 48120, "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", "category": "chart", "preserve": false }
  ],
  "toml": { "path": "chick-pkg.toml", "fileSize": 123, "sha256": "0c9a9dcba4408f8027f8643656a2e440b17987512e61263caa9c1c44611c6826", "category": "other", "preserve": false }
}
```

| 멤버 | 규칙 |
| --- | --- |
| `schemaVersion` | 정확히 `1`. |
| `id`, `version` | `chick-pkg.toml`의 `id` 및 `version`과 일치해야 합니다. `version`은 비어 있을 수 있으며, 비어 있지 않으면 동일한 `<year>-<month>-<day>[-<tag>]` 형식을 따릅니다. |
| `files[]` | 루트 TOML을 **제외한** 모든 보존 페이로드 파일. 다섯 필드(`path`, `fileSize`, `sha256`, `category`, `preserve`)가 모두 필수입니다. 예약 메타데이터 이름은 거부됩니다. |
| `toml` | 루트 `chick-pkg.toml` 디스크립터(동일한 다섯 필드, `path`는 정확히 `chick-pkg.toml`, `category`는 `chart` 불가). 서명 다이제스트에 포함됩니다. |
| `charts[]` | 차트당 하나의 조회 항목: `path`, `md5`, `sha256` 및 선택적 `org_md5`(` [sabun].org_md5`에서 온 베이스 차트 MD5 힌트). 모든 차트는 `category`가 `chart`이고 **동일한 `sha256`**을 가진 `files[]` 항목과 일치해야 하며, 그렇지 않으면 전체 인덱스가 거부됩니다(`Chart disagrees with indexed file`). |

인덱스 자체와 `chick-pkg-sig.json`은 `files_digest`에서 제외되므로 이를 추가하거나 재생성해도 서명이 무효화되지 않습니다. 차트의 `md5`와 `org_md5`는 조회 힌트일 뿐이며 다운로드는 항상 실제 바이트에 대해 요청된 해시를 재검증합니다. 구독자는 검증된 인덱스와 서명을 `<dataDir>/indexes/<id>.json`과 `<dataDir>/signatures/<id>.json`에 보관하며(`ipfs/<name>/` 내부에는 절대 저장하지 않음), 변경되지 않은 관리 파일의 재해싱만 건너뛰기 위한 휘발성 stat 캐시를 `<dataDir>/cache/<id>.json`에 보관합니다. 규범 규칙은 저장소 전용 [패키지 포맷 명세 (한국어)](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/ko/01-package-format-spec.md)([영문 원문](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson))에 있습니다(번들 문서에는 포함되지 않음).

### 기본 리소스 한도
- 최대 패키지 다운로드 크기: **8 GiB**
- 최대 총 추출 크기: **16 GiB**
- 최대 단일 파일 크기: **4 GiB**
- 최대 파일 항목 수: **100,000**

업데이트는 3-way SHA-256 차분(`MANAGED`, `MODIFIED_BY_USER` → `.orig` 백업/보존, `USER_DELETED`, `UNTRACKED`)과 동일 볼륨 기반 4단계 로컬 복구 저널(`tx.journal` v3: `STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED`)을 사용합니다. 파일 이동은 개별적으로 이루어집니다. 복구는 로컬 상태를 복원하며 원격 핀 및 MFS 변경에는 운영자 조치가 필요할 수 있습니다.

함께 보기: [개요 및 설정](README.md), [게시 및 서명 가이드](publishing.md), [프로토콜 및 CLI](protocol.md), [아키텍처 및 UML](architecture-uml.md).
