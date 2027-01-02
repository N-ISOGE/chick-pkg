# 플레이어 빠른 시작 (Player Quick Guide)

> **요약:** 순정 `beatoraja` 0.9.0+ 본체 수정 없이, Kubo(IPFS)를 통해 BMS 패키지를 구독·지연 설치·BGA 토글·오프라인 검증하는 핵심 절차입니다.

## 1. 설치 및 초기 연결 (3단계)

1. `chick-pkg-0.1.0.zip`을 `<beatoraja>/tools/` 폴더에 압축 해제 → `tools/chick-pkg/tool.json`과 `tools/chick-pkg/lib/chick-pkg.jar` 확인. *(ZIP 내부 최상위 폴더가 `chick-pkg/`이므로 `tools/` 안에 바로 풀면 됩니다.)*
2. **IPFS Desktop** 또는 **Kubo v0.42+** 실행 (로컬 RPC `127.0.0.1:5001` 자동 감지).
3. `beatoraja` 런처 → **External Tools** → Song Downloader를 `chick-pkg`로 선택 → BMS 루트에 `ipfs/`(또는 상위 폴더) 포함 확인 → **Open settings** 클릭.

> 창을 열 때는 Kubo에 자동 접속하지 않습니다(`UNCHECKED`). 연결 상태를 보려면 **Kubo 확인**을 누르세요.

## 2. 구독 추가: `index_only` vs `full_install`

GUI **추가** 막대의 모드 기본값은 **`index_only`** 입니다. 구독해도 핀은 0개이고 곡 파일을 디스크에 내려받지 않습니다. 모든 파일을 미리 설치하려면 추가하기 전에 모드를 `full_install`로 바꾸세요. 패키지 메타데이터가 없는 레거시 곡 디렉터리는 `index_only`로 동기화할 수 없으므로 `full_install`을 선택하세요.

이미 추가한 구독의 모드를 바꾸려면 설정 창을 닫고 `tools/chick-pkg/data/config.toml`에서 해당 `[[subscriptions]]` 항목의 `mode`를 `"index_only"` 또는 `"full_install"`로 고친 뒤, 창을 다시 열어 동기화하세요. 이 파일에서 `mode`를 생략한 예전 항목은 호환성을 위해 `full_install`로 읽습니다. GUI 기본값과는 별개입니다.

| 모드 | 동작 | 추천 상황 |
|---|---|---|
| **`index_only`** (GUI 기본) | 서명이 내장된 인덱스를 확인하고 저장. 이 동기화 단계에서는 핀·MFS 추가 없음 | 디스크를 아끼고 플레이할 곡만 인게임에서 필요할 때 내려받고 싶을 때 |
| **`full_install`** | 패키지 전체를 `ipfs/<팩이름>/`에 동기화할 때 설치 | 이벤트 팩을 통째로 소장·플레이할 때 |

- **주소 종류**:
  - `bafy...` (`snapshot`, 고정 CID): 해당 버전 고정.
  - `ipns://k51...` / `example.org` (`subscription`, IPNS/DNSLink): 제작자 서명 + 최초 서명자(TOFU) 자동 고정, 롤백 차단.
- **`stale` 표시**: IPNS/DNSLink 주소 조회에 실패했을 때만 나타나며, 마지막으로 확인한 버전을 계속 사용합니다. 고정 CID 구독이나 단순 오프라인 상태에는 표시되지 않습니다. 구독 트리에서 마지막으로 동기화에 성공한 시각(`resolvedAtEpochMs`)을 함께 확인하세요. 다음 동기화에 성공하면 사라집니다.

### 설치 전 확인

`ipns://<package-k51>`은 온라인 `package` 키가 가리키는 주소입니다. 2계층 위임 덕분에 오프라인 **발행자(`publisher`) 키**를 고정해 둔 기존 구독자는 온라인 키가 유출돼도 위조 업데이트를 거부합니다. 다만 업데이트가 끊길 수 있습니다. 첫 구독은 처음 검증한 발행자를 신뢰하는 TOFU 방식이라 이미 주소가 탈취됐다면 다른 발행자를 고정할 수 있습니다. `trusted_publisher` 사전 지정은 v0.1.x로 미뤄졌습니다.

1. **공식 출처 두 곳 이상에서 대조하세요.** 이벤트 페이지와 제작자의 공식 저장소·SNS에서 `ipns://` 주소 또는 CID와 발행자 k51을 각각 확인하세요.
2. **곡을 받기 전에 서명과 곡 목록을 확인하세요.** 게임 루트에서 아래 명령의 주소를 실제 IPNS 주소, DNSLink 도메인 또는 CID로 바꾸세요. 등록된 구독은 `--address` 대신 `--id "<구독ID>"`로 조회할 수 있습니다. 조회에는 Kubo가 필요하며 발행자를 고정하거나 파일을 설치하지 않습니다.

   ```bash
   java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli inspect --address "ipns://k51..." --data-dir "tools/chick-pkg/data"
   ```

   IPNS라면 `signatureValid`가 참인지, `publisherIpnsId`가 공식 발행자 k51과, `delegatedIpns`가 주소의 k51과 일치하는지 확인하세요. 불일치하면 동기화를 중단하세요. `index_only` 동기화도 발행자를 고정할 수 있습니다.

> **"지원하지 않는 서명 형식 v3" 안내(`v3 unsupported; republish with v4`)가 나오면** 제작자가 서명 형식 v4(`v0.1.0` 이상)로 다시 게시해야 합니다. `inspect`, `sync`, GUI 모두 같은 안내를 표시합니다. 이미 설치한 파일과 구독은 그대로 유지되며, 같은 발행자 키로 다시 게시되면 다음 동기화에서 이어서 업데이트됩니다.

## 3. 시딩 & BGA 정책 선택

| 정책 | Kubo 핀 | Kubo MFS | 디스크 사용량 |
|---|---|---|---|
| **`none` (기본)** | 없음 | 없음 | 최소 (`ipfs/` 파일만) |
| **`installed_only`** | 전체 설치 시 설치 파일과 루트(비재귀), `PARTIAL`은 곡 파일 핀만 누적 | 없음 | 설치 파일만 |
| **`full_pack`** | 전체 설치 시 루트 핀. `PARTIAL`은 경고 후 시딩 생략 | `/chick-pkg/sub/<id>` | 제외된 BGA 포함 전체 |

- **BGA 포함 끄기** 시 수정하지 않은 관리 대상 BGA를 삭제합니다. 기본 분류는 동영상이지만 제작자가 `[bga].include`로 지정한 이미지 등도 제외될 수 있습니다. 사용자가 수정한 파일은 보존합니다.
- **오프라인 검증**은 아래처럼 게임 루트에서 실행하세요. `<구독ID>`를 실제 ID로 바꾸세요. `tools/chick-pkg/`에서 실행하면 기본값이 그 안의 `data/`입니다. 게임 루트에서는 환경 변수나 시스템 속성 지정이 없으면 `~/.chick-pkg/`를 사용하므로 `--data-dir`로 GUI와 같은 폴더를 지정하세요.
  ```bash
  java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli verify-offline --data-dir "tools/chick-pkg/data" --id "<구독ID>"
  ```
- **복구 대기 중**이면 같은 게임 루트와 데이터 폴더에서 아래 명령을 실행하세요. Kubo 연결 없이 미완료 작업을 복구합니다. 대기 중인 작업이 없으면 `recovered`는 `false`입니다.

  ```bash
  java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli recover --data-dir "tools/chick-pkg/data"
  ```

- **핀 해제 vs 구독 제거**:
  - **핀 해제 (`Unpin`)**: 로컬 곡 파일은 그대로 두고 Kubo 시딩만 중단.
  - **제거 (`Remove`)**: 로컬 설치 폴더와 구독을 삭제. 확인 창의 **Kubo 핀·MFS도 함께 해제** 체크를 끄면(`--keep-pins`) 로컬만 지우고 시딩은 유지할 수 있습니다.

> 상세 규격은 [프로토콜·설정·CLI](../protocol.md)와 [패키지 포맷](../package-format.md)을 참고하세요.
