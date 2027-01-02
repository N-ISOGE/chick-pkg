<!-- Translation Source: specs/03-host-protocol-spec.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# Spec 03 — 호스트 프로토콜, 실행 모드 및 레거시 IPFS 상호운용성

| 필드 | 값 |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-03` |
| 상태 | Draft / v0.1.0에 구현됨 |
| 스키마/프로토콜 버전 | 호스트 프로토콜 `1` · `tool.json` `manifestVersion` `1` · capabilities `song.download` `[1]`, `library.notify` `[1]`, `chart.resolve` `[1]` |
| 참조 구현 | `tool.json`, `chickpkg.Main`, `chickpkg.rpc.StdioDaemon`, `chickpkg.pkg.ChartDownloadService`, `chickpkg.pkg.ChickPkgConfig`, `chickpkg.json.JsonCodec` |

적합성 용어, 클래스, 버전 규칙은 [스펙 인덱스](./README.md)에 정의되어 있습니다. 이 스펙은 **호스트(Host)**(리듬 게임 런처 또는 오케스트레이터)와 **도구(Tool)**(`chick-pkg` 또는 호환 재구현) 사이의 계약을 정의합니다. 영구 상태, 트랜잭션 저널 및 Kubo 전송 계층은 [Spec 04](./04-sync-wal-and-state-spec.md)에, 패키지 및 서명 형식은 [Spec 01](./01-package-format-spec.md)과 [Spec 02](./02-signing-and-trust-spec.md)에 정의되어 있습니다.

---

## 1. 프로세스 격리 외부 도구 아키텍처

### 1.1 격리 원칙

1. Tool은 별도의 OS 프로세스로 실행되어야 합니다(MUST). Host는 Tool 클래스를 자신의 런타임에 로드해서는 안 되며(MUST NOT), Tool은 어떤 Host 클래스, 인터페이스, 패키지에도 의존해서는 안 됩니다(MUST NOT). 참조 배포본은 번들된 모든 JAR에서 `bms/player/beatoraja/` 항목이 0개임을 강제합니다.
2. 모든 Host ↔ Tool 상호작용은 (a) `tool.json`에 따른 프로세스 실행, (b) `--stdio` 프로토콜(§2), (c) Tool이 반환하는 절대 파일 경로를 통해서만 이루어져야 합니다(MUST). 별도의 HTTP 서버, 소켓 또는 IPC 채널은 정의되지 않습니다.
3. `tool.json` 매니페스트는 `"rpc"`와 `"gui"` 실행 블록만 선언해야 합니다(MUST). 인프로세스 `"panel"`이나 어떤 Host 클래스 계약도 선언해서는 안 됩니다(MUST NOT).

### 1.2 `tool.json` 매니페스트

참조 매니페스트는 필드 이름과 값에 대해 규범적(normative)입니다:

```json
{
  "manifestVersion": 1,
  "id": "chick-pkg",
  "name": "chick-pkg",
  "version": "0.1.0",
  "lifecycle": "persistent",
  "capabilities": {
    "song.download": [1],
    "library.notify": [1],
    "chart.resolve": [1]
  },
  "rpc": {
    "protocol": [1],
    "command": {
      "windows": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--stdio"],
      "macos":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--stdio"],
      "linux":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--stdio"]
    }
  },
  "gui": {
    "windows": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
    "macos":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
    "linux":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"]
  }
}
```

| 필드 | 요구사항 |
| --- | --- |
| `capabilities["song.download"]` | `download` 메서드(§2.5)의 지원 버전을 나열합니다. |
| `capabilities["library.notify"]` | `library/added` 알림(§2.8)의 지원 버전을 나열합니다. |
| `capabilities["chart.resolve"]` | 읽기 전용 `chart.resolve` 메서드(§2.10)의 지원 버전을 나열합니다. 이 capability는 `tool.json`에만 선언됩니다. `initialize` 파라미터와 결과에는 이에 대한 capability 목록이 포함되지 않으므로 Host는 매니페스트에서 이를 탐지합니다. |
| `lifecycle: "persistent"` | Host는 요청마다 새로 실행하기보다 세션 동안 하나의 `--stdio` 프로세스를 유지하는 것이 권장됩니다(SHOULD). |
| `rpc.command.<os>` / `gui.<os>` | argv 배열입니다. Host는 `${java}`를 자신의 Java 런타임 실행 파일 경로로 치환해야 하며(MUST), 나머지 요소는 셸 해석 없이 그대로 전달해야 합니다(MUST). |

### 1.3 배포 레이아웃 및 클래스패스

```text
tools/chick-pkg/
├── tool.json
├── lib/
│   ├── chick-pkg.jar        (Main-Class: chickpkg.Main; Class-Path: gson-2.15.0.jar tomlj-2.2.0.jar)
│   ├── gson-2.15.0.jar
│   └── tomlj-2.2.0.jar
└── licenses/THIRD_PARTY_NOTICES.md
```

1. Host는 상대 클래스패스 와일드카드 `lib/*`가 해석되도록 작업 디렉터리를 `tool.json`이 포함된 디렉터리로 설정하여 Tool을 실행해야 합니다(MUST).
2. `lib/` 디렉터리에는 위 세 개의 JAR만 정확히 포함되어야 합니다(MUST). 참조 빌드는 배포본 내 다른 `.jar` 파일을 거부하고, 두 서드파티 JAR을 고정된 SHA-256으로 검증합니다([스펙 인덱스 §5](./README.md#5-외부-의존성-및-코덱-격리) 참조).
3. `Class-Path` 매니페스트 속성 덕분에 `java -jar lib/chick-pkg.jar …`는 `-cp lib/*` 형식과 동등합니다.

### 1.4 디렉터리 해석

Tool은 시작 시 두 개의 디렉터리를 해석합니다.

**데이터 디렉터리(`dataDir`)** — `config.toml`, `state.json`, `tx.journal`, `keys/`, `indexes/`, `signatures/`, `cache/`, `chick-pkg.lock`, `locks/`, `pending-added.jsonl`, `debug.log`, `debug.log.lock`을 보관합니다. 우선순위(가장 먼저 일치하는 항목 적용):

1. `--data-dir <dir>` 명령줄 옵션.
2. `CHICK_PKG_HOME` 환경 변수(공백이 아닌 경우).
3. `chickpkg.home` Java 시스템 프로퍼티(공백이 아닌 경우).
4. `<cwd>`가 **도구 번들 디렉터리**(마지막 경로 세그먼트가 정확히 `chick-pkg`, 부모의 마지막 세그먼트가 정확히 `tools`, 그리고 조부모 디렉터리가 존재)인 경우 `<cwd>/data`.
5. `<user.home>/.chick-pkg`.

모든 결과는 절대 경로로 정규화됩니다. 따라서 동일한 번들에서 실행된 `--gui`, `--stdio`, `--cli`는 하나의 `dataDir`을 공유하며 `chick-pkg.lock`으로 직렬화됩니다(Spec 04 §2.6).

**게임 기준 디렉터리(`gameBaseDir`)** — `--game-dir <dir>`가 지정되면 해당 경로; 그렇지 않고 `<cwd>`가 도구 번들 디렉터리이면 `<cwd>/../..`; 그 외에는 `<cwd>`.

**배치 루트(`ipfsRoot`)** — `config.toml`의 `policy.ipfs_root`(기본값 `"ipfs"`). 절대 경로면 그대로 사용하고, 상대 경로면 `gameBaseDir` 기준으로 해석합니다.

### 1.5 실행 모드 선택

`chickpkg.Main`은 정확히 하나의 모드를 받습니다. 여러 모드가 주어지면 우선순위는 `--stdio` > `--gui` > `--cli <command>`입니다. 모드가 없으면 사용법 텍스트를 stderr에 출력하고 종료 코드 `2`로 종료합니다.

시작 직후, 인자 파싱 이전에 Tool은 언어 수준 표준 출력(예: `System.out`)을 stderr로 리다이렉트하고 실제 stdout에 대한 내부 핸들을 별도로 보관해야 합니다(MUST). 실제 stdout에는 오직 프로토콜 프레임(§2) 또는 단일 CLI 결과 객체(§5)만 기록될 수 있습니다. `--stdio` 모드의 시작 실패 시 stdout은 비워 둔 채 stderr에 오류를 보고하고 0이 아닌 코드로 종료해야 합니다(MUST).

---

## 2. `--stdio` 와이어 스펙 (프로토콜 v1)

### 2.1 프레이밍

1. **전송(Transport):** Tool의 stdin(Host → Tool) 및 stdout(Tool → Host), BOM 없는 UTF-8.
2. **프레이밍(Framing):** 개행 구분 JSON(NDJSON). 각 프레임은 한 줄로 직렬화된 완전한 JSON-RPC 2.0 객체 하나이며 정확히 하나의 `\n`(U+000A)으로 끝납니다. 직렬화된 프레임에는 원시 개행 문자가 포함되지 않습니다.
3. **JSON 프로파일:** [스펙 인덱스 §5](./README.md#5-외부-의존성-및-코덱-격리)에 정의된 엄격한 RFC 8259: 중복 키 거부, 중첩 깊이 ≤ 64, 후행 콘텐츠 금지, 비유한 숫자(non-finite numbers) 거부. 출력 시 HTML 이스케이프는 비활성화됩니다.
4. **출력 프레임 상한:** 모든 Tool → Host 라인은 종료 `\n`을 포함해 UTF-8 기준 최대 **1 MiB (1,048,576 바이트)** 여야 합니다(MUST). Tool은 이보다 큰 라인을 방출해서는 안 되며(MUST NOT), §2.5.5, §2.7, §2.9에 명시된 대로 초과 결과를 축소(degrade)해야 합니다(MUST). 축소 후에도 엔벨로프가 여전히 상한을 초과하는 경우(예: 요청 `id` 자체가 과도하게 큰 경우) Tool은 거부를 stderr에 기록하고 응답을 방출하지 않습니다(항목 7 참조).
5. **진단 출력:** 모든 로그, 경고, 스택 트레이스는 stderr(및 선택적으로 진단 로그, Spec 04 §5.4)로 출력되어야 합니다(MUST). Host는 파이프 백프레셔를 방지하기 위해 stderr를 지속적으로 비우는 것이 권장됩니다(SHOULD).
6. **입력 처리:** 빈 줄은 무시됩니다. 유효한 JSON 객체가 아닌 라인은 stderr에 기록되고 폐기됩니다. Tool은 `-32700`/`-32600` 응답을 방출하지 **않으므로**, Host는 이를 수신하는 데 의존해서는 안 됩니다(MUST NOT). 문자열 `method`가 없는 객체는 무시됩니다. 입력 시 `jsonrpc` 멤버는 검증하지 않지만, Host는 여전히 `"jsonrpc": "2.0"`을 전송해야 합니다(MUST).
7. **`id` 출력 인코딩:** Tool은 파싱된 `id`를 그대로 에코합니다. 정수 id는 정수로, 문자열 id는 문자열로 왕복(round-trip)합니다. 취소는 타입과 값으로 id를 일치시키므로(§2.6) Host는 하나의 id 타입을 일관되게 사용하는 것이 권장됩니다(SHOULD). Host는 모든 응답 엔벨로프가 1 MiB 프레임 상한 내에 들어가도록 충분히 작은 id를 사용해야 합니다(MUST). §2.5.5와 §3.2의 축소 단계 후에도 엔벨로프가 상한을 넘는 요청에 대해 Tool은 응답을 방출하지 않습니다.
8. **출력 실패:** stdout 쓰기가 실패하면 Tool은 추가 요청 읽기를 중단하고 종료 절차를 시작해야 합니다(MUST).

### 2.2 동시성 모델

| 레인(Lane) | 메서드 | 실행 방식 |
| --- | --- | --- |
| Reader | 전체 | 라인을 순서대로 파싱하고 디스패치합니다. `shutdown`(§2.7)을 제외하면 네트워크 작업으로 블로킹하지 않습니다. |
| Download worker (단일 스레드, FIFO) | `download` 및 비동기 작업 `pack.syncNow` | 한 번에 정확히 하나씩 실행됩니다. 둘 다 전송 및 핀 단계 전체에서 `L0`을 보유하므로, Tool은 `L0` 충돌 대신 도착 순서대로 직렬화합니다. |
| Maintenance worker (단일 스레드, FIFO) | 비동기 제어 작업: `pack.reconcile`, `ipfs.pinControl`의 `pin` 및 `unpin` | 다운로드 워커와 독립적으로 한 번에 하나의 작업을 실행합니다. reconcile 감사는 `L0` 밖에서 실행됩니다. 소유권 변경은 Kubo 호출 중 `L0`을 보유할 수 있으므로 다운로드가 공유 락에서 대기하거나 타임아웃될 수 있습니다. |
| Control pool (2개 스레드) | `ipfs.healthCheck`, `chart.resolve`, `ipfs.pinControl` `list` | 9초 제어 데드라인(§2.9.4) 내에 응답합니다. 데드라인 만료가 기저 작업의 취소를 보장하지는 않습니다. `chart.resolve`는 실행 중인 다운로드 뒤에 대기하지 않습니다(§2.10). |

Tool은 `initialize`에서 `maxConcurrent: 1`을 광고하며 이는 `download` 요청 수를 기준으로 합니다. Host는 여러 `download` 요청을 파이프라이닝할 수 있습니다(MAY). 이들은 `pack.syncNow` 작업과 함께 다운로드 워커에서 도착 순서대로 순차 처리됩니다. 유지보수 작업은 자체 워커(FIFO, 한 번에 하나)에서 실행되므로 Tool은 내부 큐에서 다운로드와 직렬화하지 않습니다. 두 종류의 작업 모두 동일한 영구 상태를 기록하며, 프로세스 간 변경(GUI, CLI, 데몬)은 데이터 락 `L0`으로 직렬화됩니다. 모든 작성자는 실패하기 전에 제한된 백오프(25 ms 폴링, 최대 2,000 ms)로 `L0`을 대기합니다(Spec 04 §2.6). `download`와 `pack.syncNow`는 전송 전체 구간 동안 `L0`을 보유하고, 유지보수 작업·GUI·CLI는 짧은 구간만 보유합니다. `download`는 락이 계속 사용 중일 때 `-32004`로 보고합니다(§2.5.2 단계 1). 단일 데몬 내부에서는 다른 프로세스(GUI 또는 CLI)가 `L0`을 보유한 경우에만 이 상황이 발생합니다. 장시간 네트워크 작업(reconcile 감사, 배포 업로드 및 `name/publish`)은 `L0` 밖에서 실행되며, 배포(publication)는 동일한 IPNS ID의 다른 배포에 대해서만 직렬화됩니다(`L1`, Spec 04 §2.6).

### 2.3 메서드 요약

| 메서드 | 종류 | 방향 | 섹션 |
| --- | --- | --- | --- |
| `initialize` | request | Host → Tool | §2.4 |
| `download` | request | Host → Tool | §2.5 |
| `chart.resolve` | request | Host → Tool | §2.10 |
| `download/progress` | notification | Tool → Host | §2.5.4 |
| `$/cancelRequest` | notification | Host → Tool | §2.6 |
| `shutdown` | request | Host → Tool | §2.7 |
| `library/added` | notification | Tool → Host | §2.8 |
| `ipfs.healthCheck`, `pack.syncNow`, `pack.reconcile`, `ipfs.pinControl` | request | Host → Tool | §2.9 |
| `chickpkg/jobStatus` | notification | Tool → Host | §2.9.3 |

그 외의 메서드: 요청에는 `-32601` `Method not found: <method>`로 응답하고, 알림은 무시합니다.

### 2.4 `initialize`

Host는 첫 번째 요청으로 `initialize`를 전송해야 합니다(MUST).

**파라미터(Params)**

| 필드 | 타입 | 필수 여부 | 의미 |
| --- | --- | --- | --- |
| `protocolVersion` | integer | SHOULD | Host는 정수 `1`을 전송해야 합니다(MUST). 참조 데몬은 누락되었거나 정수가 아닌 값을 미지정으로 취급합니다(§2.4 동작 1). |
| `bmsRoots` | string[] | SHOULD | Host가 스캔하는 곡 라이브러리 루트 디렉터리 목록. 문자열이 아니거나 공백인 항목은 무시됩니다. 상대 경로 항목은 Tool의 작업 디렉터리 기준으로 해석됩니다. |
| `capabilities.libraryAdded` | boolean | MAY | `true`면 `library/added`(§2.8)를 활성화합니다. 그 외의 값이거나 누락된 경우 해당 세션에서는 비활성화됩니다. |

**동작(Behavior)**

1. Host는 정수 `1`을 전송해야 합니다(MUST). 참조 데몬은 누락되거나 정수가 아닌 `protocolVersion`(문자열, 소수)을 미지정으로 취급합니다. 파싱된 부호 있는 64비트 정수의 경우 하위 32비트를 `1`과 비교하며, 그 외의 결과에는 `-32602` `Unsupported protocolVersion: <n>`으로 응답합니다. 이후 Host는 재시작 루프 없이 해당 세션에서 Tool을 비활성화하는 것이 권장됩니다(SHOULD). 결과적으로 `4294967297`도 참조 데몬에서 수락되지만 Host는 이에 의존해서는 안 됩니다(MUST NOT). [스펙 인덱스 §4.2](./README.md#42-fail-closed-버전-게이트)의 정확한 정수 버전 게이트는 이 핸드셰이크에는 적용되지 않습니다.
2. Tool은 `ipfsRootCovered`를 계산합니다: 정규화된 절대 `bmsRoots` 항목 중 하나가 `ipfsRoot`와 같거나 그 경로 구성요소 상위 디렉터리(문자열 접두사가 아닌 경로 구성요소 기준 접두사)인 경우에만 `true`입니다. 포함되지 않으면 Tool은 stderr에 경고를 기록해야 합니다(MUST). 다운로드는 계속 진행되지만 Host가 `ipfsRoot`를 스캔하지 않으면 반환된 경로가 인덱싱되지 않습니다.
3. 설정 검사 중 발생한 `IOException`은 `initialize`를 실패시켜서는 안 됩니다(MUST NOT). 이는 stderr에 기록되고 결과에서 `ipfsRoot`/`ipfsRootCovered`가 생략됩니다. 비검사(unchecked) 실패(예: 잘못된 경로 생성 또는 손상된 레거시 JSON)는 이 핸들러의 대상이 아닙니다.

**결과(Result)**

```json
{"maxConcurrent": 1, "recoveryPending": false, "ipfsRoot": "/abs/game/ipfs", "ipfsRootCovered": true}
```

**보류 중인 복구(Pending recovery).** `handleInitialize`는 WAL 복구를 실행하지 않고 `tx.journal`의 존재 여부로 `recoveryPending`을 보고합니다. `true`인 동안 Tool은 아웃박스 드레인을 지연해야 합니다(MUST). 그렇지 않으면 아래 전달 규칙이 적용됩니다.

**응답 후 아웃박스 플러시.** 결과를 전송한 뒤 `libraryAdded`가 협상된 경우, Tool은 대기 아웃박스(`<dataDir>/pending-added.jsonl`)를 드레인하여 그 경로들을 `library/added`(§2.8)로 방출하려고 시도해야 합니다(MUST). 락 또는 I/O 실패 시 전달이 지연될 수 있습니다.

### 2.5 `download` (`song.download` v1)

해시로 식별되는 채보를 디스크에서 사용할 수 있도록 준비할 것을 Tool에 요청합니다.

#### 2.5.1 파라미터(Params)

| 필드 | 타입 | 필수 여부 | 의미 |
| --- | --- | --- | --- |
| `sha256` | string (hex) | 둘 중 하나 | 요청된 채보 SHA-256. 대소문자 구분 없음. |
| `md5` | string (hex) | 둘 중 하나 | 요청된 채보 MD5(레거시 조회 키 전용). 대소문자 구분 없음. |
| `hints.ipfs` | string | MAY | 패키지 소스: CID, `ipfs://<cid>`, `/ipfs/<cid>`, `ipns://<name>`, `/ipns/<name>`, `k51…`/`k2k4…` IPNS 키, `_dnslink.<domain>`, 또는 순수 `<domain>`(DNSLink). 정규화 규칙은 §2.5.2 단계 5.1에 정의됩니다. |
| `hints.appendIpfs` | string | MAY | 차분(diff) 페이로드 소스(동일한 주소 형식). |
| `hints.parentMd5` | string[] | MAY | `appendIpfs` 차분이 확장하는 기준 폴더를 식별하기 위한 기준 채보 MD5 목록. 문자열이 아니거나 공백인 항목은 무시됩니다. 순서가 중요합니다(첫 번째 로컬 일치 항목 적용). |
| `hints.url` | string | MAY | HTTP 폴백 위치; `error.data.fallbackUrl`(§3.2)로 에코됩니다. Tool이 직접 가져오지 않습니다. |

`sha256` / `md5` 중 최소 하나는 공백이 아니어야 합니다(MUST). 그렇지 않으면 Tool은 `-32602` `sha256 or md5 is required`로 응답해야 합니다(MUST). `id`가 없는 `download`는 무시됩니다.

**해시 일치(Hash matching).** 파일은 최대 **16 MiB**의 일반 파일이고, `sha256`이 공백이 아니면 파일의 SHA-256이 `sha256`과 일치(대소문자 무시 — 이 경우 `md5`는 참조하지 않음)하거나, `sha256`이 비어 있을 때 파일의 MD5가 `md5`와 일치하는 경우에만 일치합니다. 해시는 요청 시점의 파일 바이트에 대해 계산됩니다. 인덱스 항목, 기록된 해시 또는 캐시된 stat만으로는 요청을 충족할 수 없습니다.

**채보 경로(Chart paths).** 파일 이름이 `.bms`, `.bme`, `.bml`, `.pms`, `.bmson`(대소문자 무시)으로 끝나면 채보 파일입니다.

#### 2.5.2 해석 알고리즘

```mermaid
flowchart TD
    A[download request] --> B{sha256 or md5 present?}
    B -- no --> E1[-32602]
    B -- yes --> C[Acquire data lock<br/>25 ms polls up to 2 s<br/>offline WAL recovery]
    C -- still held --> E5[-32004 data lock busy]
    C --> D{Local chartHashIndex hit<br/>and fresh hash verified?}
    D -- yes --> R1[result files: hit path<br/>zero Kubo RPC]
    D -- no --> X{Stored subscription index<br/>lists the chart?}
    X -- yes --> Y[Open Kubo<br/>lazy song-unit install<br/>StagingVerifier + PARTIAL_APPLY]
    Y --> R3[result files: song charts<br/>no library/added]
    X -- no --> F{hints.ipfs or hints.appendIpfs?}
    F -- no --> E2[-32001 zero Kubo RPC]
    F -- yes --> G[Open Kubo, WAL recovery]
    G --> H{hints.ipfs?}
    H -- yes --> I[Resolve, verify signature,<br/>3-way diff, WAL apply<br/>verify staged hash only without append]
    H -- no --> J
    I --> J{hints.appendIpfs?}
    J -- no --> M
    J -- yes --> K[Locate base folder<br/>package dir or parentMd5]
    K -- none --> E3[-32002]
    K --> L[Stage diff, verify hash,<br/>commit with .orig backups]
    L --> M{Any committed chart matches?}
    M -- no --> E4[-32001]
    M -- yes --> R2[result files]
```

1. **락 획득 및 복구.** Tool은 데이터 락을 획득하고, 심볼릭 링크 또는 리파스 포인트인 `ipfsRoot`를 거부하며, 없으면 생성하고, Kubo에 접속하지 않고 저널 복구를 실행해야 합니다(MUST)(Spec 04 §2). `download`는 Spec 04 §2.6 항목 2의 제한된 백오프로 보유 중인 락을 대기합니다. 최대 **2,000 ms** 동안 **25 ms**마다 폴링하며 매 시도 전에 취소 여부를 확인합니다. Spec 04 §2.6의 "operation already in progress" 거부만 재시도하며, 그 외의 I/O 실패는 즉시 대기를 종료합니다. 데드라인까지 락이 계속 보유 중이면 Tool은 `fallbackUrl`(§3.2)과 함께 `-32004` `Data lock busy: another chick-pkg write still holds it after 2000 ms`로 응답해야 합니다(MUST). 대기 중 취소되면 `-32800`으로 응답합니다. CLI와 GUI 쓰기도 동일한 백오프를 사용하고 Spec 04 §2.6의 락 사용 중 오류를 보고하며, `chart.resolve`는 락을 획득하지 않습니다(§2.10).
2. **로컬 인덱스 우선.** 각 패키지 레코드에 대해 `chartHashIndex["sha256:" + lower(sha256)]`를 조회하고, SHA-256 조회가 상대 경로를 반환하지 않은 경우에만 `chartHashIndex["md5:" + lower(md5)]`를 참조합니다. 선택된 파일이 `<ipfsRoot>/<record.name>/` 아래에 존재하고 재검증(§2.5.1)을 통과하면 즉시 해당 경로로 응답합니다. 선택된 경로가 재검증에 실패하면 다음 레코드로 계속 진행합니다. 오래된 SHA-256 인덱스 적중 이후에 MD5를 재시도하지 않으며, 공백이 아닌 `sha256`이 항상 검증을 지배합니다. Kubo RPC는 수행하지 않습니다. 해시는 매 요청마다 파일 바이트(§2.5.1, 최대 16 MiB)에 대해 재검증됩니다.
3. **저장된 구독 인덱스.** 로컬 인덱스에서 미스가 발생하면 Tool은 어떤 힌트보다 먼저 구독 동기화가 저장한 검증된 세대(`<dataDir>/indexes/<id>.json`, Spec 04 §3.6)에서 요청된 해시를 찾아야 합니다(MUST).
   1. *후보.* 저장된 모든 세대를 읽습니다. 비활성화된 구독의 세대와 읽을 수 없거나 유효하지 않은 세대는 건너뛰며 채보를 해석하지 않습니다. 나머지는 결정적으로 정렬합니다: 서명된 세대 우선, 그다음 `config.toml`의 구독 순서, 그다음 패키지 ID(문자열 순서).
   2. *자격 조건.* 세대는 해당 ID에 대해 공백이 아닌 이름을 가진 패키지 레코드가 존재하고, 루트 CID가 유효한 CID이며, 공백이 아닌 기록된 `resolvedCid`가 해당 루트 CID와 일치하고, 레코드에 `trustedIpnsId`가 있는 경우 세대가 정확히 그 서명자에 의해 서명된 경우에만 자격을 갖습니다.
   3. *일치.* 첫 번째 자격 세대의 `charts[]` 항목 중 `sha256`이 요청된 `sha256`과 일치하는 첫 항목이 일치 대상입니다. `sha256`이 비어 있을 때만 `md5`를 채보의 `md5`와 비교합니다. `sha256`이 있을 때 `md5`는 폴백으로 사용되지 않으며, `org_md5` 부모 힌트는 다운로드를 선택하지 않습니다.
   4. *지연 곡 단위 설치(Lazy song-unit install).* Tool은 일치한 채보의 곡 단위(song unit) 파일만 가져와야 합니다(MUST): 채보 디렉터리 직속 또는 하위의 모든 인덱싱된 파일, 또는 패키지 루트에 있는 채보의 경우 모든 루트 레벨 파일(예약 메타데이터 경로 제외). 해당 단위의 기록된 파일에 대해 Spec 04 §1의 3-way diff를 계획하고, Kubo를 연 뒤 저장된 루트 CID로부터 **PARTIAL_APPLY**(Spec 04 §2.2)로 계획을 적용합니다. `policy.seeding = installed_only`에서는 설치된 곡에 direct 핀을 추가하고 MFS는 링크하지 않으며, `none`에서는 아무것도 추가하지 않고, `full_pack`에서는 경고와 함께 시딩을 건너뜁니다(Spec 04 §2.2).
   5. *검증.* `StagingVerifier`는 커밋 전에 스테이징된(또는 이미 존재하는) 채보가 요청된 해시와 일치하는지 확인해야 합니다(MUST). 그렇지 않으면 Tool은 `-32001` `Indexed song did not contain requested chart hash`로 응답하고 흔적을 남기지 않아야 합니다(MUST)(§3.3). 커밋 후에는 설치된 채보를 재검증하고 불일치 시 `-32001` `Installed song did not contain requested chart hash`로 응답합니다.
   6. *결과.* 일치한 채보 경로를 첫 번째로, 이어서 적용으로 추가되거나 업데이트된 같은 곡의 다른 채보 경로를 `download.result.files`로만 반환합니다. Tool은 이 경로들을 `pending-added.jsonl`에 추가해서는 안 되며(MUST NOT), 이에 대해 `library/added`를 방출해서도 안 됩니다(MUST NOT)(§2.8).
   7. *실패.* 어떤 실패가 발생하든 Tool은 예외를 다시 던지기 전에 저널 복구를 시도하며, 오류는 §3.2를 통해 매핑됩니다.
4. **빠른 미발견(Fast not-found).** `hints.ipfs`와 `hints.appendIpfs`가 모두 비어 있으면 `-32001` `No IPFS hint or subscribed package match for requested chart`로 응답합니다. Kubo RPC는 수행하지 않으며, Tool은 Kubo 연결조차 열지 않아야 합니다(MUST NOT).
5. **패키지 힌트(`hints.ipfs`).** 레거시 경로(§4)입니다.
   1. 주소를 해석합니다. 비-CID 형식은 `name/resolve`(Spec 04 §4)를 거칩니다. 주소는 앞뒤 공백을 제거합니다. `ipfs://`와 `ipns://`는 대소문자를 구분하지 않고 인식하며 `/`, `?`, `#`로 시작하는 접미사는 제거합니다. 포함된 `/ipfs/` 및 `/ipns/` 경로 구성요소도 인식합니다. 선행 `_dnslink.`는 이름 해석 전에 제거합니다. `name/resolve` 응답은 `Path`가 CID로 파싱될 때 수락됩니다.
   2. 온디맨드 패키지 id와 폴더 이름은 `cid-` + 해석된 CID의 앞 16문자여야 합니다(MUST). 원격 메타데이터(`chick-pkg.toml`의 `name`, 매니페스트 `name`)가 폴더를 선택해서는 안 되며(MUST NOT), 이를 통해 원격 패키지가 기존 폴더를 탈취하는 것을 방지합니다.
   3. 기존 레코드에 이미 `origin`이 있지 않는 한 레코드의 `origin`은 `ON_DEMAND`입니다.
   4. `ipns://<package-k51>`의 경우 Tool은 `syncOne`(Spec 02 §5.2)과 동일한 두 가지 검사를 적용해야 합니다(MUST). `chick-pkg-sig.json`을 요구하고 비어 있지 않은 정규 소문자 base36 `delegated_ipns`를 패키지 포인터와 일치시킵니다. 별개의 오프라인 `publisher`로 v3 서명을 검증하고 레코드의 퍼블리셔 핀 또는 최초 접촉 시 TOFU를 적용합니다. 이전에 신뢰한 서명자가 있는 경우 서명 누락도 실패 처리됩니다.
   5. 메타데이터를 다음 순서로 읽습니다: `chick-pkg-index.json`(Spec 01 §6), 없으면 `chick-pkg.toml`(Spec 01), 없으면 `chick-pkg.json`, 없으면 일반 레거시 트리(§4). 서명된 패키지는 세 매니페스트 중 하나를 반드시 가져야 하며(MUST), 서명은 Spec 02에 따라 검증됩니다.
   6. 3-way 계획을 계산하고 WAL을 통해 적용합니다(Spec 04 §1–§2). `hints.appendIpfs`가 없는 경우 적용은 §3.3의 스테이징 검증기와 함께 실행되어야 합니다(MUST).
6. **차분 힌트(`hints.appendIpfs`).** 단계 5 이후 §4.3에 따라 처리됩니다.
7. **최종 일치.** 다음과 같이 채보를 수집합니다: 로컬 인덱스 적중은 일치한 경로만 반환, 기준 패키지 다운로드는 패키지 트리에서 채보 수집, append 전용 요청은 차분에서 커밋된 채보만 수집, 결합 요청은 기준과 차분 채보 목록의 합집합을 수집. 중복을 제거하고 §2.5.3의 10,000개 상한을 적용하기 전에 일치하는 경로를 우선 배치합니다. 일치하는 항목이 없으면 `-32001` `Downloaded IPFS content did not contain requested chart hash`로 응답합니다.
8. **실패 시 복구.** 온디맨드 다운로드는 로컬 조회 전에 오프라인으로 저널 복구를 실행하고, 원격 힌트가 필요해 Kubo를 연 뒤 한 번 더 실행합니다. 온디맨드 적용 실패는 다음 복구를 위해 저널을 남겨둘 수 있으며, 스테이징 검증기 실패는 명시적으로 정리를 시도합니다(Spec 04 §2.3).

#### 2.5.3 결과(Result)

```json
{"files": ["/abs/game/ipfs/cid-bafybeigdyrzt5sf/song/hyper.bms", "..."]}
```

1. `files`는 절대 정규화 경로여야 합니다(MUST). 일치하는 채보가 먼저 와야 하며(MUST), 그 뒤에 §2.5.2 단계 7에 따라 수집된 다른 채보가 중복 제거되어 최대 **10,000**개까지 포함됩니다.
2. 반환된 경로는 `ipfsRoot` 아래에서 Tool의 소유로 유지됩니다. Host는 이를 읽고 인덱싱할 수 있지만(MAY), 이동·이름 변경·삭제해서는 안 됩니다(MUST NOT). Host는 곡 데이터베이스를 업데이트하기 전에 채보 해시를 독립적으로 재검증하는 것이 권장됩니다(SHOULD). §2.5.2 단계 3의 인덱스 경로의 경우 목록에는 일치한 채보가 먼저 오고 그다음 적용으로 추가·업데이트된 같은 곡 단위의 다른 채보가 옵니다. 이 경로들은 오직 여기서만 전달됩니다(§2.8 항목 5).

#### 2.5.4 `download/progress`

```json
{"jsonrpc":"2.0","method":"download/progress","params":{"id":7,"receivedBytes":1048576,"message":"Downloading from IPFS"}}
```

`params.id`는 요청 id를 에코합니다. `receivedBytes`는 현재 전송의 바이트 수입니다(패키지 적용 중에는 파일 간 누적, append 차분 스테이징 중에는 파일별). 하나의 요청에 대한 알림 간격은 최소 **100 ms** 이상이어야 하며(MUST), 알림 전송 자체가 보장되지는 않습니다.

#### 2.5.5 크기 초과 결과

전체 `files` 결과가 프레임 상한을 초과하면 Tool은 일치하는 채보만으로 재시도해야 합니다(MUST). 그래도 상한을 초과하면 `-32004` `Download response exceeded 1 MiB protocol frame limit`(§3.2에 따라 `fallbackUrl` 포함)로 응답해야 합니다(MUST). 그 오류 엔벨로프도 상한을 초과하면 §2.1 항목 7이 적용됩니다.

### 2.6 `$/cancelRequest`

```json
{"jsonrpc":"2.0","method":"$/cancelRequest","params":{"id":7}}
```

1. 알림이므로 응답하지 않습니다.
2. Tool은 진행 중인 `download` 요청 id(동일한 JSON 타입과 값)에서 `params.id`를 찾고, `params.id`가 문자열이면 비동기 제어 `jobId`(§2.9.2)에서도 찾습니다.
3. 취소가 취소 예외로 관측된 `download`는 `fallbackUrl` 없이 `-32800` `Download cancelled`로 응답해야 합니다(MUST). 취소 또는 인터럽트가 관측된 작업은 `jobState: "CANCELLED"`로 `chickpkg/jobStatus`를 방출합니다.
4. 취소는 협력적(cooperative)이며 지정된 경계에서만 확인됩니다: WAL에 의해 이미 커밋된 작업은 커밋된 채로 유지되며, `COMMITTED` 이전에 관측된 취소는 롤백으로 이어집니다(Spec 04 §2). 마지막 적용 가능 체크포인트 이후에 도착한 취소는 여전히 커밋과 성공 응답을 허용할 수 있습니다. 알 수 없거나 이미 완료된 id를 취소하는 것은 no-op입니다. 강제 종료 중 인터럽트되거나 폐기된 대기 작업은 종료 응답이 보장되지 않습니다.

### 2.7 `shutdown` (2단계 종료)

`shutdown`은 리더 레인에서 처리됩니다. Tool은 새 라인 수락을 중단한 뒤 다음을 수행해야 합니다(MUST):

| 단계 | 예산 | 동작 |
| --- | --- | --- |
| 1. 정상 드레인(Graceful drain) | 250 ms | 워커 작업 수락 중단; 다운로드 워커와 유지보수 워커가 유휴 상태가 될 때까지 대기(공유 예산 1개). |
| 2. 다운로드 취소 | 1,750 ms | 진행 중인 모든 `download` 토큰 취소 후 다시 대기. |
| 3. 작업 취소 | 1,500 ms | 모든 비동기 작업 토큰 취소, 두 워커 인터럽트 후 다시 대기. |

각 대기는 워커가 여전히 사용 중일 때만 진입합니다. 세 개의 조건부 대기는 제어 풀과 함께 단일 통합 종료 예산 **5,000 ms**(`SHUTDOWN_BUDGET_MS`)를 공유합니다. Tool은 `{}`로 응답(요청에 `id`가 있는 경우)하고, 남은 종료 예산 내에서 잔여 제어 요청을 드레인하며(예산 만료 시 미응답 제어 요청에 단일 타임아웃 오류 전송), 종료 전에 실행기(executor)를 강제 종료합니다. Host는 프로세스를 강제 종료하기 전에 최소 5초를 허용하는 것이 권장됩니다(SHOULD).

**stdin EOF** (`shutdown` 없이 종료): Tool은 읽기를 중단하고, 진행 중인 다운로드와 작업을 취소하며, 동일한 공유 **5,000 ms** 종료 예산 내에서 활성 제어 요청과 워커를 드레인한 뒤 종료해야 합니다(MUST). **1 MiB**를 초과하는 수신 라인은 응답을 방출하지 않고 다음 개행까지 폐기합니다(`DebugLog`에 기록). 중단된 트랜잭션은 다음 복구 작업 시 WAL에 의해 복구됩니다.

### 2.8 `library/added` (`library.notify` v1)

```json
{"jsonrpc":"2.0","method":"library/added","params":{"files":["/abs/path/a.bms","/abs/path/b.bme"]}}
```

1. Host가 `capabilities.libraryAdded: true`를 설정한 경우에만 방출됩니다.
2. **아웃박스(Outbox).** 어떤 모드(`--cli sync`, GUI, `pack.syncNow`)에서 수행된 구독 동기화든 선택된 전체 동기화 루프가 성공적으로 완료된 후, 데이터 락 아래에서 누적된 신규 추가 또는 업데이트된 채보 경로를 한 줄에 절대 경로 하나씩 `<dataDir>/pending-added.jsonl`에 추가합니다. 확장자와 달리 아웃박스는 일반 개행 구분 텍스트입니다. 락 또는 I/O 실패 시 전달이 지연될 수 있습니다.
3. **전달(Delivery).** 아웃박스는 `libraryAdded`를 협상하고 `recoveryPending: false`를 보고한 성공적인 `initialize`(동일 프로세스 내 이후의 `initialize` 포함)에서만 드레인(데이터 락 아래에서 읽기 및 삭제)됩니다. 따라서 세션 중 `pack.syncNow`가 추가한 경로는 이후의 성공적인 `initialize`(다음 세션일 수 있음)에서 전달됩니다. 전달은 최대 1회(at-most-once)입니다.
4. **청킹(Chunking).** 각 라인이 최대 **10,000**개의 경로와 `\n` 포함 최대 **1 MiB**를 넘지 않도록 필요한 만큼 여러 알림으로 분할합니다. 단일 경로의 프레임 자체가 1 MiB를 초과하면 해당 경로는 폐기됩니다.
5. 지연 곡 단위 설치(§2.5.2 단계 3)가 추가하는 채보를 포함한 `download` 결과는 `library/added`가 아니라 `download` 응답으로 전달됩니다. 이러한 설치는 `pending-added.jsonl`에 아무것도 추가해서는 안 됩니다(MUST NOT).

### 2.9 제어 확장(Control Extensions)

#### 2.9.1 메서드

| 메서드 | 파라미터 | 모드 | 결과 |
| --- | --- | --- | --- |
| `ipfs.healthCheck` | — | sync | `{"healthy": bool, "version": str, "endpoint": str, "nodeState": "ONLINE"\|"DEGRADED"\|"OFFLINE"}` |
| `pack.syncNow` | `id` 또는 `subscriptionId` (선택) | async | 작업 결과 `{"packages": n, "warnings": [≤20 strings]}` |
| `pack.reconcile` | `id`/`subscriptionId` (선택), `verifyHashes` (boolean, 선택) | async | 작업 결과 = `ReconcileReport` (Spec 04 §5) |
| `ipfs.pinControl` | `action: "list"`, 선택 `cid` | sync | Kubo `pin/ls?type=all` 객체 + `seedingStates` (`recursive` → `PINNED_FULL`, `direct` → `PINNED_INSTALLED`), `cid` 지정 시 `seedingState` (기본 `UNPINNED`) |
| `ipfs.pinControl` | `action: "unpin"`, `id`/`subscriptionId`, 선택 `scope` | async | 작업 결과(규칙 5) `{"ok", "id", "seedingState": "UNPINNED"\|"SHARED"\|"DRIFT_MFS"\|"UNKNOWN", "pinsRemoved", "mfsRemoved", "mfsDriftBlocked", "verified", "ownershipReleased", "peerKnown", "warning"}` |
| `ipfs.pinControl` | `action: "pin"`, `cid` | async | 작업 결과 `{"ok": true, "cid", "seedingState": "PINNED_FULL"}` |
| `ipfs.pinControl` | `action: "unpin"`, `cid` (`id` 없음) | async | 작업 결과(규칙 5) `{"ok", "cid", "seedingState": "UNPINNED"\|"PINNED_FULL"\|"PINNED_INSTALLED"\|"UNKNOWN", "verified", "pinKind"}` |

규칙:

1. 선택 대상은 `id`가 문자열이면 `id`, 아니면 `subscriptionId`입니다. `pack.syncNow`/`pack.reconcile`의 경우 대상 키가 명시적으로 제공되었는데 선택된 값이 null이거나 공백이면 Tool은 `-32602` `Invalid subscription id`로 응답해야 합니다(MUST). 두 키를 모두 생략하면 활성화된 모든 구독(sync) 또는 모든 레코드(reconcile)를 대상으로 합니다.
2. `scope`는 ID 기반 unpin에만 적용되며 그 외에서는 무시됩니다. 대소문자를 구분하지 않습니다: `both`(생략 또는 `null`일 때 기본값), `subscription_only`/`subscription`, `published_only`/`published`. 그 외의 값이나 문자열이 아닌 값은 `-32602`를 반환해야 합니다(MUST). 범위 지정 unpin 의미론은 Spec 04 §4.6에 정의됩니다.
3. `ipfs.pinControl`: `list`는 CID 검증 없이 선택적 문자열 `cid`를 사용합니다. `unpin`은 `cid`보다 공백이 아닌 선택된 ID(규칙 1)를 우선 사용하며 해당 ID가 있을 때 `scope` 파싱이 활성화됩니다. 그렇지 않으면 유효한 원시 `cid`를 사용할 수 있습니다. `pin`은 유효한 `cid`가 필요합니다. `pin` 또는 원시 `unpin`에 사용되는 `cid`는 Spec 04 §4.1의 CID 문법과 일치해야 합니다(MUST). 그 외의 경우 `-32602` `Expected list, pin or unpin with a valid target`을 반환해야 합니다(MUST).
4. 원시 `cid` unpin은 소유권 보호가 적용되는 경우 거부되어야 합니다(MUST)(Spec 04 §4.5). 작업으로 실행되므로(규칙 5), 거부 시 설명 메시지와 함께 작업이 `FAILED`로 종료됩니다. PeerID가 알려진 경우 검사는 해당 피어의 소유권 레코드, 모든 `legacyUnattributed` 레코드 및 모든 배포 CID를 포괄합니다. PeerID를 알 수 없는 경우 패키지 미러와 모든 피어까지 추가로 검사합니다. 다른 알려진 피어에만 기록된 소유권은 현재 피어의 원시 unpin을 차단하지 않습니다. 데이터 락을 최대 2초 대기합니다. 원시 `pin`은 어떤 패키지의 소유로도 기록되지 않습니다.
5. **Unpin은 비동기 작업입니다.** `ipfs.pinControl` `unpin`(ID 기준 또는 원시 `cid` 기준)은 즉시 수락되며(§2.9.2), 데이터 락을 잡고 Kubo와 통신하므로 §2.9.4의 9초 제어 데드라인에 의해 중단되지 않도록 유지보수 워커(§2.2)에서 실행됩니다. 작업은 `chickpkg/jobStatus`의 `SUCCEEDED` 또는 `FAILED`(§2.9.3)로 종료됩니다. 결과는 실제로 일어난 일을 보고하며 핀이 실제로 해제되지 않았다면 `UNPINNED`라고 주장해서는 안 됩니다(MUST NOT):
   - *ID 기준.* 알 수 없는 대상이거나 PeerID를 사용할 수 없는 경우 `ok`는 `false`, `seedingState`는 `UNKNOWN`입니다. `seedingState`는 `UNPINNED`, `SHARED`(해제된 CID를 다른 레코드가 여전히 점유), `DRIFT_MFS`(외부 MFS 항목 유지), `UNKNOWN` 중 하나입니다(Spec 04 §4.6). `peerKnown`, `ownershipReleased`, `verified`는 해당 섹션에 정의된 세 가지 사실을 전달하며, `warning`은 보고할 내용이 없을 때 빈 문자열입니다. 검사를 마친 작업이 `ok: false`여도 작업 상태 자체는 `SUCCEEDED`로 종료되므로 Host는 작업 상태뿐만 아니라 `ok`와 `seedingState`를 반드시 읽어야 합니다(MUST).
   - *원시 `cid` 기준.* 핀을 제거한 후 Tool은 이를 다시 검사합니다. 핀이 없으면 `seedingState`는 `UNPINNED`, recursive 또는 direct 핀이 남아 있으면 `PINNED_FULL` 또는 `PINNED_INSTALLED`, 그 외에는 `UNKNOWN`입니다. `ok`는 핀이 없을 때만 `true`이며, `pinKind`는 검사된 종류(`ABSENT`, `RECURSIVE`, `DIRECT`, `INDIRECT` 또는 `UNKNOWN`), `verified`는 종류를 판별할 수 없을 때만 `false`입니다.

#### 2.9.2 비동기 수락(Async Acceptance)

비동기 메서드는 즉시 응답해야 합니다(MUST):

```json
{"accepted": true, "jobId": "6f1c…", "jobState": "ACCEPTED"}
```

`jobId`는 UUID 문자열이며 `$/cancelRequest`(§2.6)로 취소할 수 있습니다.

#### 2.9.3 `chickpkg/jobStatus`

```json
{"jsonrpc":"2.0","method":"chickpkg/jobStatus","params":{"jobId":"6f1c…","status":"completed","jobState":"SUCCEEDED","result":{"packages":1,"warnings":[]}}}
```

```mermaid
stateDiagram-v2
    [*] --> ACCEPTED: response
    ACCEPTED --> RUNNING: status "running"
    RUNNING --> SUCCEEDED: status "completed" + result
    RUNNING --> FAILED: status "failed" + error
    RUNNING --> CANCELLED: status "cancelled" + error
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

| `params` 필드 | 의미 |
| --- | --- |
| `jobId` | 수락 응답에서 받은 ID. |
| `status` | `running`, `completed`, `failed`, `cancelled`. |
| `jobState` | `RUNNING`, `SUCCEEDED`, `FAILED`, `CANCELLED` (`ACCEPTED`는 수락 응답에만 나타남). |
| `result` | `SUCCEEDED`일 때만 존재. |
| `error` | `FAILED`/`CANCELLED`일 때 존재; 정제된 메시지(§3.1). |
| `truncated` | 프레임이 1 MiB를 초과하여 `result`가 생략된 경우 `true`. |

취소 또는 인터럽트로 종료된 작업은 `CANCELLED`이며, 그 외의 예외는 `FAILED`가 됩니다.

#### 2.9.4 제어 데드라인 예산

동기 제어 호출은 디스패치 후 **9초** 이내에 응답되어야 합니다(MUST). 만료 시 Tool은 `-32003` `Control request timed out`으로 응답해야 하며(MUST), 늦게 완료되더라도 두 번째 응답을 생성해서는 안 됩니다(MUST NOT). 데몬은 9초 후 타임아웃 응답을 예약하고 원자적 완료 플래그로 후속 응답을 억제합니다. `Future.cancel(false)`를 호출하므로 타임아웃 응답 후에도 실행 중인 작업의 중단이 보장되지는 않습니다. 이 때문에 읽기 전용 작업(`ipfs.healthCheck`, `chart.resolve`, `ipfs.pinControl` `list`)만 동기 제어이며, 핀이나 상태를 변경하는 모든 작업은 비동기 작업(§2.9.2)입니다. 해당 예산 내의 Kubo 제어 요청은 10초 HTTP 타임아웃과 3초 연결 타임아웃을 사용합니다(Spec 04 §4.1). 프레임 상한을 초과하는 동기 결과는 `-32004` `Control response too large`로 응답해야 합니다(MUST). 동기 제어 호출의 기타 예외는 정책 거부(`-32002`)를 제외하고 `-32003`으로 응답합니다.

### 2.10 `chart.resolve` (`chart.resolve` v1)

아무것도 설치하지 않고 채보 해시를 어디에서 얻을 수 있는지 Host에 알려주는 읽기 전용 조회입니다. Host는 소스를 선택하기 위해 `download` 전에 이를 호출하는 것이 권장됩니다(SHOULD). `tool.json`(§1.2)의 `capabilities["chart.resolve"]`로 광고됩니다. `id`가 없는 요청은 무시됩니다.

#### 2.10.1 파라미터(Params)

| 필드 | 타입 | 필수 여부 | 의미 |
| --- | --- | --- | --- |
| `sha256` | string (hex) | 둘 중 하나 | 요청된 채보 SHA-256, 정확히 64자리 16진수. 대소문자 무시, 공백 제거. |
| `md5` | string (hex) | 둘 중 하나 | 요청된 채보 MD5, 정확히 32자리 16진수. 대소문자 무시, 공백 제거. |
| `includeParent` | boolean | MAY | 기본값 `false`. `true`면 요청된 `md5`를 기준 채보로 지목하는 차분 채보도 보고합니다. |

공백 문자열은 누락으로 취급합니다. Tool은 다음 각 경우에 `-32602`로 응답해야 합니다(MUST). 메시지는 `sha256 and md5 must be strings`, `includeParent must be a boolean`, `sha256 must be 64 hex characters`, `md5 must be 32 hex characters`, `sha256 or md5 is required`입니다. 유효한 `sha256`이 함께 제공되더라도 형식이 잘못된 `md5`는 거부됩니다. `sha256`이 있으면 직접 일치(direct match)는 `sha256`만으로 선택합니다. 직접 일치에 대한 `md5` 폴백은 없습니다(§2.5.1).

#### 2.10.2 동작(Behavior)

`chart.resolve`는 9초 제어 데드라인(§2.9.4) 아래에서 제어 풀(§2.2)에서 실행되므로 실행 중이거나 대기 중인 `download`로 인해 지연되지 않습니다. Tool은 `chick-pkg.lock`을 획득하거나, 저널 복구를 실행하거나, Kubo 또는 어떤 네트워크에도 접속하거나, stat 캐시와 `state.json`을 포함한 어떤 파일도 기록해서는 안 됩니다(MUST NOT). 조회 절차는 다음과 같습니다.

1. `<dataDir>/tx.journal`이 존재하면 즉시 `stale_local`로 응답합니다.
2. `config.toml`, `state.json`, 저장된 세대(Spec 04 §3.6)를 하나의 스냅샷으로 읽습니다. 다른 프로세스가 파일을 교체하는 동안 발생하는 공유 위반 같은 일시적 파일시스템 실패는 15 ms 간격으로 두 번 재시도합니다. 그래도 실패하면 결과는 `stale_local`입니다. 그 외의 읽기 실패는 `-32003`으로 응답합니다.
3. *로컬 후보.* 각 패키지 레코드에 대해 `chartHashIndex`(`sha256`이 주어지면 `sha256:<hex>`, 아니면 `md5:<hex>`)를 통해 채보를 찾습니다. 파일은 `<ipfsRoot>/<record.name>/` 아래에 존재해야 하며(MUST), 현재 바이트가 해시와 일치해야 합니다(MUST)(§2.5.1). 이를 `direct` 후보로 보고합니다.
4. *인덱스 후보.* §2.5.2 단계 3.1의 순서대로 저장된 세대를 순회합니다. `sha256`이 일치하는(또는 `sha256`이 없을 때 `md5`가 일치하는) 각 채보는 `direct` 후보입니다. `includeParent`가 `true`이고 `md5`가 존재하면 `org_md5`에 `md5`가 포함된 각 채보는 `parent` 후보입니다. `parent` 후보는 모든 `direct` 후보 뒤에 배치됩니다.
5. `tx.journal`을 두 번째로 확인합니다. 이제 존재한다면 스냅샷을 읽는 동안 작성자가 시작된 것이므로 `stale_local`로 응답합니다.
6. 로컬 후보가 하나라도 있으면 `status`는 `local_hit`, 그렇지 않고 후보가 하나라도 있으면 `index_hit`, 아니면 `not_found`입니다.

#### 2.10.3 결과(Result)

```json
{"status": "index_hit", "candidates": [{"packageId": "sample-pack", "relativePath": "song/hyper.bms", "kind": "direct", "rootCid": "bafy…", "signed": true, "stale": false}], "truncated": true}
```

| 멤버 | 의미 |
| --- | --- |
| `status` | `local_hit`, `index_hit`, `not_found` 또는 `stale_local`. `stale_local`은 항상 빈 `candidates` 목록을 갖습니다. |
| `candidates[]` | §2.10.2의 순서대로 최대 **32**개 항목. |
| `candidates[].packageId` | 구독 또는 패키지 ID. |
| `candidates[].relativePath` | 패키지 루트 기준 상대 채보 경로. 절대 경로가 아닙니다. |
| `candidates[].kind` | `direct` 또는 `parent`. |
| `candidates[].rootCid` | 공백이면 생략. 로컬 후보의 경우 기록된 `lastCid`, 인덱스 후보의 경우 저장된 세대의 루트 CID. |
| `candidates[].signed` | 레코드가 검증된 `signedFilesDigest`를 보유하거나 저장된 세대가 서명된 경우 `true`. |
| `candidates[].stale` | 해석 실패 후 레코드나 세대가 유지된 경우 `true`(Spec 04 §1.8 단계 2). |
| `truncated` | 32개 상한 또는 아래 프레임 상한으로 인해 후보가 생략된 경우에만 존재하며 `true`. |

응답 프레임이 1 MiB를 초과하면(§2.1 항목 4) Tool은 프레임이 맞을 때까지 후보 목록을 반복적으로 절반으로 줄이고 `truncated`를 표시하여 재시도해야 합니다(MUST). 후보는 파일 자체가 아니라 포인터입니다. Host는 절대 경로를 얻기 위해 `download`를 호출해야 하며(MUST), `download`는 해시를 재검증합니다(§2.5).

---

## 3. 오류 계약 및 무흔적(Zero-Trace) 검증

### 3.1 오류 객체

```json
{"jsonrpc":"2.0","id":7,"error":{"code":-32001,"message":"…","data":{"fallbackUrl":"https://example.org/song.zip"}}}
```

`message`는 정제되어야 합니다(MUST): ASCII 제어 문자(U+0000–U+001F 및 U+007F)를 공백으로 치환하고 앞뒤 공백을 제거한 뒤 **200**자로 자릅니다. 누락된 메시지는 `"Error"`가 됩니다. 메시지는 정보 제공용이며 파싱해서는 안 됩니다(MUST NOT).

### 3.2 오류 코드

| 코드 | 이름 | 발생 조건 | `fallbackUrl` |
| --- | --- | --- | --- |
| `-32601` | Method not found | 알 수 없는 요청 메서드. | 아니요 |
| `-32602` | Invalid params | 지원되지 않는 `protocolVersion`; 해시 없는 `download`; 잘못된 `chart.resolve` 파라미터(§2.10.1); 잘못된 구독 id; 잘못된 `scope`; 잘못된 `pinControl` 대상. | 아니요 |
| `-32001` | Not found | 로컬 일치 없음, 저장된 인덱스 항목 없음 및 힌트 없음; 다운로드 또는 스테이징된 콘텐츠에 요청 해시 없음; 인덱싱된 곡에 요청 해시 없음. | download 전용 |
| `-32002` | Policy refused | 해석 가능한 기준 폴더가 없는 `appendIpfs`; `.orig` 백업이 비활성화되었거나 대상이 일반 파일이 아닐 때 기준 폴더 파일 덮어쓰기 거부. | download 전용 |
| `-32003` | Kubo / network | 전송 계층 Kubo 실패(소켓, DNS, HTTP 타임아웃, 프로토콜, TLS, 정체된 스트림, Kubo HTTP 오류); 제어 데드라인 만료; 기타 동기 제어 실패. | download 전용 |
| `-32004` | Placement / validation | 그 외 모든 `download` 실패: 경로 안전성, 매니페스트 또는 서명 검증, 크기 제한, 데이터 락 경합(§2.5.2 단계 1의 2,000 ms 백오프 이후), 파일시스템 오류, 내부 오류, 크기 초과 응답. | download 전용 |
| `-32800` | Cancelled | `$/cancelRequest` 또는 종료에 의한 요청 취소. | **절대 불가** |

1. **폴백 체이닝.** `download` 오류 `-32001`…`-32004`의 경우, `hints.url`이 `http://` 또는 `https://`(대소문자 구분)로 시작할 때만 Tool은 `error.data.fallbackUrl`을 포함해야 합니다(MUST). Host와 오케스트레이터는 이러한 오류를 "폴백 체인 계속 진행"으로, `-32800`을 "체인 중단"으로 처리하는 것이 권장됩니다(SHOULD). `data`가 포함된 오류 프레임이 프레임 상한을 초과하면 Tool은 `data` 없이 재전송해야 합니다(MUST). 그래도 엔벨로프가 상한을 초과하면(예: 과도하게 큰 요청 id) §2.1 항목 7이 적용되어 응답을 방출하지 않습니다.
2. **가산적 안정성(Additive stability).** 코드와 그 의미는 프로토콜 v1 내에서 변경되어서는 안 됩니다(MUST NOT). 새로운 조건은 기존 코드나 새로 예약된 코드에 매핑되어야 하며(MUST), Host는 알 수 없는 음수 코드를 재시도 불가능한 실패로 취급해야 합니다(MUST).
3. `-32700`과 `-32600`은 절대 방출되지 않습니다(§2.1).
4. `download`에 대한 `-32003`/`-32004` 구분은 실패 원인 체인(예외 타입, 그다음 메시지 키워드)에서 도출된 재시도 힌트입니다. Host는 재시도 정책보다 강한 용도로 이 구분에 의존해서는 안 됩니다(MUST NOT).

### 3.3 커밋 전 무흔적(Zero-Trace) 해시 검증

단독 `hints.ipfs` 다운로드의 경우, Tool은 무언가를 커밋하기 **전에** 요청된 채보 해시를 충족할 수 있는지 검증해야 합니다(MUST). `StagingVerifier`는 계획된 모든 파일이 `<ipfsRoot>/.staging-<name>/payload/`로 가져와진 직후이자 `BACKUP_OLD` 단계(Spec 04 §2.2) 이전에 실행됩니다:

1. 후보는 스테이징된 페이로드의 모든 채보 파일과, 대상 폴더의 기존 채보 파일 중 상대 경로(대소문자 무시)가 계획에 의해 다운로드되거나 삭제되지 않는 파일들입니다.
2. 후보 중 하나라도 일치하면(§2.5.1) 적용을 계속 진행합니다.
3. 그렇지 않으면 Tool은 스테이징 트리와 `tx.journal`을 삭제하고 `-32001`로 응답해야 합니다(MUST). 대상 폴더, `state.json`, Kubo 핀, MFS는 요청 이전과 완전히 동일한 상태로 유지되어야 합니다(MUST)("무흔적(zero trace)").

§2.5.2 단계 3의 지연 곡 단위 설치도 더 좁은 범위의 검사로 동일한 보장을 제공합니다. 이 경우 `StagingVerifier`는 스테이징되었거나 이미 패키지 폴더에 있는 인덱싱된 채보 경로만 허용하며 그 파일의 해시 일치를 요구합니다. 불일치 시 무흔적으로 `-32001`로 종료됩니다.

`hints.appendIpfs`의 경우 스테이징된 차분 페이로드는 기준 폴더를 건드리기 전에 검증되어야 하며(MUST)(§4.3 단계 4), 차분에 대해서도 동일한 무흔적 보장이 적용됩니다.

*구현 참고:* 단일 요청에 `hints.ipfs`와 `hints.appendIpfs`가 **모두** 포함된 경우, 요청된 채보가 차분에 있을 수 있으므로 패키지 적용은 스테이징 검증기 없이 실행됩니다. 따라서 최종적으로 요청이 `-32001`로 실패하더라도 기준 패키지는 커밋될 수 있습니다.

---

## 4. 레거시 난이도표 IPFS 상호운용성

기존 난이도표는 Host가 `download` 힌트로 매핑하는 채보별 필드를 포함합니다: `ipfs` → `hints.ipfs`, `ipfs_diff` → `hints.appendIpfs`, `org_md5` → `hints.parentMd5`, HTTP 미러 → `hints.url`. 적합한 Tool은 이를 다음과 같이 해석해야 합니다(MUST).

### 4.1 노드 정책

1. 모든 IPFS 접근은 설정된 Kubo RPC 엔드포인트(Spec 04 §4)를 거쳐야 합니다(MUST). 공개 게이트웨이 RPC는 사용해서는 안 됩니다(MUST NOT).
2. `policy.gateway_fallback`은 예약 필드이며 현재 효과가 없습니다. HTTP 폴백은 `error.data.fallbackUrl`을 통해 Host에 위임되며, Tool은 `hints.url`을 직접 가져오지 않습니다.

### 4.2 일반 레거시 트리 (매니페스트 없는 `hints.ipfs`)

1. `resolve-type=true`로 `ls`를 호출하여 열거합니다. 타입이 여전히 미지정인 항목은 목록 조회 시 링크를 반환할 때만 디렉터리로 취급합니다.
2. 각 상대 경로는 정규화 및 검증되며(Spec 01 경로 규칙), 대소문자 무시 충돌 시 트리가 거부되고 항목 수 제한이 적용됩니다.
3. 파일은 `CHART`(채보 확장자, §2.5.1) 또는 `OTHER`로 분류됩니다. 매니페스트 없는 트리에는 동영상 BGA 분류가 적용되지 않습니다. CP932로 인코딩할 수 없는 경로는 실패가 아니라 경고를 생성합니다.
4. 크기와 SHA-256은 실제 스트리밍된 바이트에서 기록됩니다. 크기를 알 수 없을 때는 잘림(truncation) 감지를 위해 `files/stat`이 예상 크기를 제공합니다. stat 실패 시 예상 크기는 미지정으로 남습니다.
5. 서명되지 않은 일반 트리는 위임된 패키지 포인터나 고정된 서명자가 서명을 요구하지 않는 경우에만 수락됩니다(§2.5.2 단계 5.4).

### 4.3 Append 차분 (`hints.appendIpfs`)

1. **기준 폴더.** 같은 요청의 `hints.ipfs`에서 온 패키지 폴더; 그렇지 않으면 `hints.parentMd5` 순서대로 MD5가 일치하는 첫 번째 로컬 인덱싱 채보의 부모 디렉터리. 없으면 Tool은 `-32002` `Diff package requires base song folder (org_md5 not found locally)`로 응답해야 합니다(MUST). 심볼릭 링크 또는 리파스 포인트 기준 폴더는 거부해야 합니다(MUST).
2. **스테이징.** 페이로드는 `<ipfsRoot>/.staging-diff-<CID 앞 16문자>/` 아래에 스테이징되며, 진입 시 및 모든 종료 경로에서 삭제됩니다.
3. **단일 파일 페이로드** (`ls`가 링크를 반환하지 않음): **16 MiB** 상한으로 스트리밍되며 이름은 `<CID 앞 20문자><ext>`입니다. 처음 64바이트 내에서 선택적 UTF-8 BOM(`EF BB BF`)과 ASCII 공백(스페이스, 탭, CR, LF)을 건너뛴 첫 바이트가 `{`일 때만 확장자는 `.bmson`이어야 하며(MUST), 그 외에는 `.bms`입니다. 디렉터리 페이로드(항목 4)와 마찬가지로 스테이징된 채보가 요청 해시와 일치해야 하며(MUST), 그렇지 않으면 무흔적으로 `-32001`을 반환합니다.
4. **디렉터리 페이로드:** 모든 파일은 대소문자 충돌 거부와 함께 파일당 및 누적 패키지 제한 하에서 스테이징됩니다. 항목은 `files/stat`이 음이 아닌 크기를 제공할 때 `files/stat` 크기 검증을 사용하며, stat 실패 시 예상 크기는 미지정으로 남습니다. 그다음 스테이징된 **채보** 중 최소 하나가 요청 해시와 일치해야 하며(MUST), 그렇지 않으면 무흔적으로 `-32001`을 반환합니다.
5. **커밋.** 각 스테이징 파일에 대해 기준 폴더 내부 포함 검사를 거쳐 대상을 해석합니다:
   - 대상 부재: 생성(누락된 상위 디렉터리 포함).
   - 대상 존재: `policy.preserve_orig`가 `false`이거나 대상이 일반 파일이 아니면 이동 전에 전체 커밋을 `-32002`로 거부해야 합니다(MUST). 그렇지 않으면 기존 파일을 `<file>.orig`, `<file>.orig.1` … `<file>.orig.999` 중 첫 번째 빈 이름으로 이동합니다.
   - 백업 이름이 다른 스테이징 대상이나 생성 중인 디렉터리와 충돌하면 커밋을 중단해야 합니다(MUST).
   - 커밋 중 실패하면 Tool은 완료된 이동과 생성된 디렉터리를 역순으로 되돌리려 시도합니다. 되돌리기 실패는 억제된 예외(suppressed exception)로 첨부되며 원래 실패를 대체하지 않습니다.
6. **인덱싱.** 기록된 패키지 폴더 내부에 커밋된 채보는 해당 패키지의 `chartHashIndex`에 `sha256:<hex>` 및 `md5:<hex>` 항목으로 추가되고 `state.json`이 저장됩니다.

*구현 참고:* append 커밋은 `tx.journal`이 아니라 인프로세스 되돌리기 로그로 보호되므로, 커밋 도중 프로세스가 크래시하면 `.orig` 백업과 함께 부분적으로 배치된 차분이 남을 수 있습니다.

### 4.4 온디맨드 콘텐츠 시딩

온디맨드 패키지는 `policy.seeding`(Spec 04 §4.4)을 따릅니다: `none`은 아무것도 핀하지 않음, `installed_only`는 MFS 없이 설치된 파일과 루트를 핀, `full_pack`은 루트를 핀하고 `/chick-pkg/ondemand/<id>`를 링크합니다. Append 차분은 핀하지 않습니다.

---

## 5. `--cli` 단발성 모드 및 `--gui` 모드

### 5.1 호출

```text
java -cp "lib/*" chickpkg.Main --cli <command> [options] [--data-dir <dir>] [--game-dir <dir>]
```

| 옵션 | 타입 | 사용 명령 |
| --- | --- | --- |
| `--id <id>` | value | `inspect`, `sync`, `reconcile`, `unpin`, `remove`, `mfs-detach`, `publish-ipns-only`, `verify-offline`, `key-rename`, `key-delete`, `key-export-recovery`, `key-import-kubo` (`--name` 생략 시 폴백) |
| `--address <address>` | value | `inspect` (IPNS, DNSLink 또는 CID; 공백이 아닌 값은 `--id`보다 우선) |
| `--dir <path>` | value | `scan-local`, `meta-get`, `meta-save`, `sign`, `verify-sig`, `publish` |
| `--name <name>` | value | `key-gen` (표시 이름), `key-rename` (새 표시 이름), `key-import-kubo` (패키지 키 ID 또는 이름) |
| `--key <name>` | value | `sign` (오프라인 퍼블리셔 키), `publish` (오프라인 퍼블리셔 키), `publish-ipns-only` (`--ipns-key`의 레거시 폴백) |
| `--ipns-key <key>` | value | `sign` (`delegated_ipns` 삽입용 선택적 Tier 2 패키지 키), `publish` (`--ipns` 사용 시 필수), `publish-ipns-only` (Tier 2 패키지 키) |
| `--cid <cid>` | value | `publish-ipns-only` |
| `--scope <scope>` | value | `key-gen` (`publisher`\|`package`), `unpin` (`both`\|`subscription_only`\|`published_only`; `subscription`과 `published`도 허용, 공백 제거 후 대소문자 무시; 빈 scope는 `both`가 기본값) |
| `--bind-package <id>` | value | `key-gen` (`package` 스코프 키의 선택적 1:1 패키지 바인딩) |
| `--passphrase-env <env>` | value | `key-export-recovery`, `key-import-recovery` (`[A-Za-z_][A-Za-z0-9_]{0,127}`와 일치하고 값이 ≥ 8자인 환경 변수 이름) |
| `--code <code>` | value | `key-import-recovery` (`chickpkg-key-v1:...` 암호화된 복구 문자열) |
| `--trusted <key\|k51…>` | value | `verify-sig` |
| `--sha256 <64 hex>`, `--md5 <32 hex>` | value | `lookup` |
| `--mode <mode>` | value | `verify-offline` (`full`\|`non_bga`\|`installed_only`, 공백 제거 후 대소문자 무시; 기본값 `full`) |
| `--lifetime <dur>` | value | `publish`, `publish-ipns-only` (IPNS 레코드 수명, 기본값 `8760h`) |
| `--confirm-peer <peerId>` | value | `key-import-kubo`, `publish`, `publish-ipns-only`, `peer-ack` |
| `--ipns`, `--no-seeding`, `--no-mfs`, `--allow-republish-change`, `--verify-hashes`, `--include-parent` | flag | `publish` (`--no-seeding`과 `--no-mfs`는 동등), `reconcile`, `lookup` |
| `--keep-pins`, `--allow-offline` | flag | `remove` |
| `--published` | flag | `mfs-detach` |

파서 수준에서 다음 인자가 없거나 `--`로 시작하는 값 옵션, 또는 인식되지 않는 옵션은 stdout에 `{"ok":false,"error":"…"}`를 출력하고 종료 코드 `2`로 종료해야 합니다(MUST). 알 수 없는 명령, 적용할 수 없는 옵션, 또는 명령별 필수 옵션 누락은 동일한 오류 객체를 보고하고 종료 코드 `1`로 종료합니다. `publish`에서 `--ipns-key`, `--lifetime`, `--confirm-peer`는 `--ipns`가 필요합니다.

### 5.2 출력 계약

1. 인자 파싱을 통과한 모든 `--cli` 호출은 stdout에 **정확히 하나의** JSON 객체와 `\n`만 기록해야 하며(MUST), 그 외에는 아무것도 출력하지 않습니다. 진행 상황과 진단 로그는 stderr로 출력됩니다.
2. 성공: `{"ok": true, …}`, 종료 코드 `0`.
3. 실패: `{"ok": false, "error": "<message>"}`, 종료 코드 `1`.
4. `verify-sig`는 유효하지 않은 서명을 `"ok": false, "valid": false`인 일반 객체로 보고하고 종료 코드 `1`로 종료합니다. `authoring_state`는 유효한 서명이면 `SIGNED`, 유효한 서명이 더 이상 현재 파일이나 서브패키지 선언을 포괄하지 않으면 `DIRTY`, 손상·파싱 불가·비신뢰·불일치 서명이면 `INVALID`, 서명 파일이 없으면 `INDEXED`입니다(Spec 02 §5.1).
5. CID를 커밋한 뒤 후속 단계(IPNS 오류)에서 실패한 `publish`는 **부분(partial)** 실패입니다. `{"ok": false, "partial": true, "reason": "<reason>", "partialResult": {…}, "error": "<message>"}`를 출력하고 종료 코드 `1`로 종료합니다. `reason`은 `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN`, `FAILED` 중 하나입니다(Spec 02 §6.5). `partialResult`는 성공한 publish 결과와 동일한 키를 가지며 커밋된 `cid`와 `ipnsPublished: false`를 포함합니다. Host는 이 결과를 IPNS 업데이트만 남은 저장된 CID로 취급해야 하며(MUST), `publish-ipns-only`로 재시도할 수 있습니다(MAY). CID 커밋 이전의 실패에는 `partial` 멤버가 없습니다.
6. `verify-offline`은 모든 검증 결과를 일반 객체로 보고합니다. `ok`는 상태가 `PASS`일 때만 `true`이며, 그 외의 상태(`DRIFT`, `INCOMPLETE`, `FAIL`)는 `ok: false`와 함께 종료 코드 `1`로 종료합니다. 잘못된 `--mode`나 누락된 `--id`는 일반 실패(항목 3)입니다.
7. 종료 코드 `2`는 파서 수준 사용법 오류(§5.1, §1.5)에 예약되어 있습니다.
8. 인자 파싱 실패를 포함한 모든 CLI 결과와 오류는 UTF-8과 단일 LF를 사용해야 합니다(MUST).

### 5.3 명령 목록

`status`와 `config-get`은 Kubo RPC를 전혀 수행하지 않습니다. 이들의 시딩 및 핀 필드는 마지막으로 저장된 피어를 설명합니다. 해당 피어의 레코드가 없으면 `UNPINNED`와 빈 CID를 표시합니다. 이 필드들은 현재 노드 신원을 입증할 수 없습니다.

| 명령 | stdin | 결과 키 (`ok` 제외) |
| --- | --- | --- |
| `version-check` | — | `version`, `commit`, `endpoint` |
| `inspect --address "<ipns://...\|bafy...>"` 또는 `inspect --id <subscription>` | — | `address`, `sourceKind`, `resolvedCid`, `signed`, `signatureValid`, `signatureError`, `publisherIpnsId`, `delegatedIpns`, `packageId`, `packageName`, `version`, `fileCount`, `chartCount`, `charts[]` (최초 200개 경로), `warnings[]`. 신뢰·파일·핀을 저장하지 않고 Kubo를 통해 신선한 IPNS 해석(`nocache=true`) 및 읽기를 수행합니다. 유효하지 않은 서명과 필수 서명 누락은 `ok=false`와 종료 코드 1을 반환합니다. |
| `recover` | — | `recovered`: 데이터 락 아래에서 보류 중인 저널을 처리했으면 `true`, 없으면 `false`. Kubo 연결 불필요. |
| `status` | — | `activePeerId` (마지막 저장 피어), `subscriptions[]`: `id`, `name`, `address`, `lifecycle`, `seedingState`, `trustedIpnsId`, `keyScope`, `lastCid`, `pinnedCid`, `lastSyncEpochMs` |
| `sync [--id]` | — | `results[]`: `id`, `name`, `resolvedCid`, `upToDate`, `downloadedFiles`, `deletedFiles`, `origBackups`, `addedCharts[]`, `warnings[]` |
| `reconcile [--id] [--verify-hashes]` | — | `ReconcileReport` 필드 (Spec 04 §5) |
| `peer-ack [--confirm-peer]` | — | `peerId` |
| `unpin --id [--scope]` | — | `id`, `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, `warning`, `verified`, `ownershipReleased`, `peerKnown`, `seedingState` (Spec 04 §4.6). `UNKNOWN`은 `ok=false`와 종료 코드 1 반환. `mfsDriftBlocked`는 별도로 확인. |
| `remove --id [--keep-pins] [--allow-offline]` | — | `id`, `releasePins`, `deletedDir`, `filesDeleted`, `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, `kuboOfflineSkipped`, `warning` (알 수 없는 구독은 `ok=false`와 종료 코드 1) |
| `mfs-detach --id [--published]` | — | `id`, `published`, `detached` |
| `journal-quarantine` | — | `quarantinedPath` |
| `config-get` | — | `last_active_peer_id`, `kubo`, `policy`, `subscriptions[]` (§5.4) |
| `config-set` | JSON | — |
| `scan-local --dir` | — | `id`, `name`, `version`, `ignored_count`, `song_dirs`, `excluded_nested`, `excludedNestedPackages`, `authoring_state`, `warnings`, `files[]` (`path`, `category`, `sha256`, `fileSize`, `preserve`) |
| `meta-get --dir` | — | `exists`, `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile`, `absorb_nested`, `source_sha256` (`chick-pkg.toml`에서 읽거나, `exists`가 `false`이면 제안 기본값 반환 및 `source_sha256`은 `""`) |
| `meta-save --dir` | JSON | `path` |
| `key-gen --name [--scope] [--bind-package]` | — | 공개 프로필 메타데이터: `key_id`, `display_name`, `name`, `kubo_key_name`, `key_algo`, `key_format`, `key_scope`, `public_key`, `ipns_id`, `created_at_epoch_ms`, `last_used_at_epoch_ms`, `sync_state`, 선택적 `bound_package_id` |
| `key-list` | — | `keys[]` (`<keyId>.meta.json`의 공개 프로필 메타데이터; 레거시 감지는 비밀 필드를 포함한 미짝(unpaired) JSON을 파싱하되 공개 필드만 반환) |
| `key-rename --id --name` | — | `key` (업데이트된 공개 프로필 메타데이터; `key_id`와 `kubo_key_name`은 불변으로 유지하고 `display_name`만 변경) |
| `key-delete --id` | — | `id` (삭제된 `key_id`; `<keyId>.meta.json`과 `<keyId>.json` 모두 삭제) |
| `key-export-recovery --id --passphrase-env` | — | `recoveryCode` (`chickpkg-key-v1:...` PBKDF2-HMAC-SHA256 + AES-256-GCM 암호화 백업) |
| `key-import-recovery --code --passphrase-env` | — | `key` (가져온 공개 프로필 메타데이터; 기존 키를 절대 덮어쓰지 않음) |
| `key-import-kubo --name [--confirm-peer]` | — | `already_present` + 공개 프로필 메타데이터 (`package` 키 전용; 오프라인 `publisher` 키는 거부) |
| `sign --dir --key [--ipns-key]` | — | 서명 엔벨로프 필드 (`--ipns-key` 제공 시 선택적 `delegated_ipns` 포함), `authoring_state: "SIGNED"` |
| `verify-sig --dir [--trusted]` | — | `valid`, `reason`, `ipns_id`, `key_scope`, `authoring_state` (`SIGNED`, `DIRTY`, `INVALID` 또는 `INDEXED`) |
| `publish --dir --key [--ipns --ipns-key] [--no-seeding\|--no-mfs] [--allow-republish-change] [--lifetime] [--confirm-peer]` | — | 배포 결과: `id`, `name`, `version`, `cid`, `ipnsId` (위임된 패키지 `k51…` 또는 `""`), `ipnsPublished`, `fileCount`, `totalBytes`, `keyName`, 선택적 `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, `mfsPath`, 선택적 비어 있지 않은 `warnings` (Spec 04 §4.4 및 Spec 02 §6.3). 부분 실패는 §5.2 항목 5의 구조화된 오류 객체를 사용합니다. |
| `publish-ipns-only --id --cid --ipns-key [--lifetime] [--confirm-peer]` | — | `id`, `cid`, `ipnsId`, `ipnsPublished` (성공 시 항상 `true`) |
| `lookup [--sha256] [--md5] [--include-parent]` | — | `status`, `candidates[]`, 선택적 `truncated` (§2.10.3) |
| `verify-offline --id [--mode]` | — | `id`, `mode` (소문자), `status` (`PASS`, `DRIFT`, `INCOMPLETE` 또는 `FAIL`), `detail`, `driftFiles[]`, `missingFiles[]`, `tamperedFiles[]` (Spec 02 §5.2.2) |

`lookup`은 `chart.resolve`(§2.10)와 동일한 락 프리·Kubo 프리·쓰기 프리 조회를 실행하고 동일한 결과 키를 반환합니다. `--sha256`과 `--md5`는 RPC 파라미터와 동일하게 검증되며 최소 하나가 필요합니다. 잘못되거나 누락된 해시는 일반 실패입니다. 32개 후보 상한은 적용되지만 1 MiB 프레임 축소는 적용되지 않습니다. `verify-offline`은 Spec 04 §2.6의 제한된 백오프로 데이터 락을 획득하며 Kubo에 접속하지 않습니다.

**운영자 유지보수 명령.** 아래 세 명령은 로컬 상태를 변경하며 Spec 04 §2.6의 제한된 백오프로 데이터 락을 획득합니다.

- `remove`는 구독을 제거합니다(Spec 04 §2.7). `--keep-pins`는 `releasePins`를 `false`로 설정합니다: 구독, 레코드, 파일은 제거되지만 Kubo에 접속하지 않으며 핀과 MFS 링크는 `unpin --id`로 나중에 해제할 수 있는 고아 상태로 노드에 남습니다(Spec 04 §4.6). 이 플래그가 없으면 핀과 MFS 링크를 먼저 해제합니다. `--allow-offline`은 핀 해제 중 Kubo에 연결할 수 없을 때 경고와 함께 제거를 계속 진행하게 합니다.
- `mfs-detach`는 원격 MFS 항목을 변경하지 않고 현재 피어에서 패키지(또는 `--published` 지정 시 배포)의 로컬 MFS 추적(`mfsPath`, `mfsCid`)을 지웁니다(Spec 04 §4.6). `DRIFT_MFS` 항목에 대한 운영자의 *Detach* 선택입니다.
- `journal-quarantine`은 검증에 실패한 `tx.journal`을 `tx.journal.corrupt-<epochMs>`로 이동하고 새 경로를 `quarantinedPath`로 보고합니다. 유효한 저널은 거부합니다(Spec 04 §2.3).

`meta-save`의 stdin은 공백이 아닌 문자열 필드 `id`, `name`, `version`, 문자열 배열 `authors`, 불리언 `preserve_stagefile`, 그리고 선택적 문자열 `event`와 불리언 `absorb_nested`를 포함하는 객체여야 합니다(MUST). 비어 있거나 생략된 `event`는 파일에서 `event` 키를 제거합니다. 생략된 `absorb_nested`는 기존 값을 유지하며, 잘못된 타입의 `event`, `preserve_stagefile`, `absorb_nested`는 `Expected string event and boolean preserve_stagefile / absorb_nested` 오류로 실패합니다. 선택적 문자열 `source_sha256`은 앞서 `meta-get`이 반환한 값입니다. `meta-save`는 `absorb_nested`와 무관하게 제공된 `source_sha256`을 존중해야 합니다(MUST). 파일의 현재 해시가 다르면 `Metadata changed since it was loaded` 오류로 저장이 실패합니다. `authors`는 배열이며 그대로 기록되므로 쉼표가 포함된 이름도 보존됩니다.

`key-gen`은 `--scope`의 기본값이 `publisher`이며, `--bind-package <id>`는 `--scope package`와 함께만 유효합니다. 표시 이름은 공백과 유니코드를 허용합니다(1–80자, 제어 문자 불가). `self`(대소문자 무관)는 거부됩니다. `key-import-kubo`는 Tier 2 `package` 키만 수락합니다(`Publisher keys are offline-only and cannot be imported to Kubo`). `sign`과 `publish`는 `--key`에 오프라인 `publisher` 키를 요구하고(`Package signing requires an offline publisher key`), 전체 키 쌍 일관성 검사를 수행하며, 선택적으로 Tier 2 `package` 키(`--ipns-key`)의 `delegated_ipns`를 삽입합니다. `publish --ipns`는 `--ipns-key`가 `package` 키를 지정하지 않으면 서명 전에 실패해야 하며(MUST)(`IPNS publishing requires a package key (--ipns-key)` / `IPNS publishing requires a package key`), 최초 사용 시 패키지 키를 패키지 ID에 바인딩합니다(Spec 02 §6.4). `publisher` 키는 `--ipns` 없이 CID만 단독으로 배포합니다. `--cli sign --ipns-key`는 역방향 고유성 검사를 포함해 매니페스트 ID에 대해 `bindPackageId`를 강제해야 합니다(MUST). CID 전용 서명에서는 엔벨로프에서 `delegated_ipns`를 생략해야 합니다(MUST). 존재하는 경우 값은 퍼블리셔와 구별되는 비어 있지 않은 정규 소문자 base36 Ed25519 k51이어야 합니다(MUST).

동일한 퍼블리셔와 디렉터리의 경우 CID 전용에서 IPNS로의 최초 승격에는 오버라이드가 필요하지 않습니다. 퍼블리셔 변경, 기존 위임 변경 또는 디렉터리 변경에는 `--allow-republish-change`가 필요합니다(Spec 02 §6.6). 로컬 키 ID나 이름이 같더라도 실제 `signerIpnsId`와 `ipnsId`를 비교합니다. `publish-ipns-only`는 `--id`에 바인딩되고 `ipnsId` 및 키 ID/이름이 저장된 배포와 일치하는 `package` 키를 지정하는 `--ipns-key`(레거시 폴백으로 `--key` 허용)를 요구합니다(`Refusing stale IPNS publish`, `Refusing IPNS publish with mismatched key`).

### 5.4 `config-get` / `config-set`

`config-get`은 `config-set`이 소비하는 것과 동일한 형태로 유효 설정을 출력합니다:

```json
{"ok":true,
 "kubo":{"rpc_url":"","auth_token_env":"CHICK_PKG_KUBO_TOKEN"},
 "policy":{"gateway_fallback":false,"debug_log":false,"seeding":"none","include_bga":true,"preserve_orig":true,"ipfs_root":"ipfs"},
 "subscriptions":[{"id":"sample-pack","name":"Sample Pack","source":"_dnslink.pack.example.org","enabled":true,
                   "source_kind":"subscription","mode":"full_install",
                   "lifecycle":"INSTALLED","seeding_state":"UNPINNED","last_cid":"bafy…","pinned_cid":""}]}
```

엔드포인트가 자동 탐지되는 경우 `rpc_url`은 `""`입니다. `auth_token_env`의 기본값은 `""`(환경 변수 기반 인증 없음)이며, 위의 `CHICK_PKG_KUBO_TOKEN`은 설정 예시입니다. 공백이 아닌 변수 이름이 설정된 경우 해당 환경 변수의 값이 없거나 공백이면 Kubo 열기가 실패합니다.

`config-set`은 stdin에서 JSON 객체 하나를 읽고 다음을 수행해야 합니다(MUST):

1. `kubo`, `policy`, `subscriptions` 세 키를 모두 요구하며, 누락 시 `Missing configuration sections`로 실패합니다. 다른 최상위 키는 무시됩니다.
2. 정확한 타입(문자열과 불리언; 암묵적 변환 없음)과 Spec 04 §3.5 규칙으로 검증합니다. 상태 전용 구독 키(`lifecycle`, `seeding_state`, `last_cid`, `pinned_cid`)와 알 수 없는 키는 무시되므로 `config-get` 출력을 그대로 왕복(round-trip)시킬 수 있습니다.
3. 데이터 락 아래에서 관리되는 섹션만 기존 `config.toml`에 **병합(merge)**합니다:
   - `[kubo]`와 `[policy]`: 관리되는 각 키는 값이 변경된 경우에만 기록되며, 이 테이블 내의 알 수 없는 키와 주석은 유지됩니다. `kubo`/`policy` 위치의 비-테이블 값은 테이블로 교체됩니다.
   - `[[subscriptions]]`: 행은 `id`로 매칭됩니다. 요청되지 않은 id의 행은 제거되고, 유지되는 행은 제자리에서 키별로 업데이트되며, 새 행은 추가되고, 행 순서는 요청을 따릅니다. 빈 목록은 배열을 제거합니다.
   - 그 외 모든 테이블, 키, 주석, 빈 줄 및 순서는 보존됩니다. 줄바꿈 문자는 기존 파일에 CRLF가 포함되어 있으면 CRLF, 아니면 LF입니다.
4. 생성된 문서를 다시 파싱하여 요청된 설정과 정확히 동일하게 파싱 및 디코딩되지 않으면 쓰기를 거부합니다.
5. `saveLocked`(Spec 04 §3.5)를 따릅니다. 보류 중인 `tx.journal`은 `ipfs_root` 변경을 차단합니다. 원시 상태 스냅샷에서 구독 생명주기를 영속화합니다.

TOML 문법 오류가 있는 `config.toml`은 다시 쓰지 않고 거부해야 합니다(MUST).

### 5.5 `--gui` 열기 시 Zero-RPC 계약

`"gui"` 명령은 동일한 `dataDir` 해석(§1.4)을 공유하는 독립 창 프로세스를 실행합니다.

1. 창을 열 때는 로컬 전용 검사만 수행합니다: 설정, 레거시 설정 폴백, 엔드포인트 탐지 파일, `state.json`, 저널 오버레이, 키스토어, 설치 디렉터리 검사. 어떤 Kubo RPC나 네트워크 요청도 발생시켜서는 안 됩니다(MUST NOT). 노드 배지는 `UNCHECKED`로 시작합니다. 저널이 보류 중이면 복구 배너를 표시하고 복구를 명시적 동작으로 지연합니다.
2. Kubo는 명시적인 사용자 동작(노드 확인, 동기화, 언핀, 배포, 키 내보내기, 그리고 확인 대화상자에서 핀 유지를 선택하지 않은 구독 제거 — 소유권 해제를 위해 Kubo 접속) 시에만 연결합니다. `rpc_url`, `seeding`, 또는 `include_bga`를 변경하면 배지가 `UNCHECKED`로 재설정됩니다.
3. 정책 편집은 즉시 저장됩니다. Kubo RPC URL과 토큰 환경 변수 이름은 명시적인 확인이 설정된 노드에 도달한 후에만 저장되므로, 연결할 수 없거나 잘못된 엔드포인트가 정상 작동하던 설정을 덮어쓰지 않습니다.
4. GUI 프로세스는 Host와의 프로토콜 채널을 보유하지 않습니다. 창을 닫더라도 락으로 직렬화된 공유 파일 외에는 실행 중인 `--stdio` 프로세스에 영향을 주어서는 안 됩니다(MUST NOT).
