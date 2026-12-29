# 플레이어 빠른 시작 (Player Quick Guide)

> **요약:** 순정 `beatoraja` 0.9.0+ 본체 수정 없이, Kubo(IPFS)를 통해 BMS 패키지를 구독·지연 설치·BGA 토글·오프라인 검증하는 핵심 절차입니다.

## 1. 설치 및 초기 연결 (3단계)

1. `chick-pkg-0.1.0.zip`을 `<beatoraja>/tools/` 폴더에 압축 해제 → `tools/chick-pkg/tool.json`과 `tools/chick-pkg/lib/chick-pkg.jar` 확인. *(ZIP 내부 최상위 폴더가 `chick-pkg/`이므로 `tools/` 안에 바로 풀면 됩니다.)*
2. **IPFS Desktop** 또는 **Kubo v0.42+** 실행 (로컬 RPC `127.0.0.1:5001` 자동 감지).
3. `beatoraja` 런처 → **External Tools** → Song Downloader를 `chick-pkg`로 선택 → BMS 루트에 `ipfs/`(또는 상위 폴더) 포함 확인 → **Open settings** 클릭.

> 창을 열 때는 Kubo에 자동 접속하지 않습니다(`UNCHECKED`). 연결 상태를 보려면 **Kubo 확인**을 누르세요.

## 2. 구독 추가: `full_install` vs `index_only`

| 모드 | 동작 | 추천 상황 |
|---|---|---|
| **`full_install`** | 패키지 전체를 `ipfs/<팩이름>/`에 즉시 내려받고 동기화 | 이벤트 팩을 통째로 소장·플레이할 때 |
| **`index_only`** | 경량 인덱스(`chick-pkg-index.json`)와 서명만 저장, 핀/MFS 0건 | 디스크를 아끼고 플레이할 곡만 인게임에서 필요할 때 내려받고 싶을 때 |

- **주소 종류**:
  - `bafy...` (`snapshot`, 고정 CID): 해당 버전 고정.
  - `ipns://k51...` / `example.org` (`subscription`, IPNS/DNSLink): 제작자 서명 + 최초 서명자(TOFU) 자동 고정, 롤백 차단.

## 3. 시딩 & BGA 정책 선택

| 정책 | Kubo 핀 | Kubo MFS | 디스크 사용량 |
|---|---|---|---|
| **`none` (기본)** | 없음 | 없음 | 최소 (`ipfs/` 파일만) |
| **`installed_only`** | 설치한 파일만 핀 (`PARTIAL` 곡도 누적) | 없음 | 설치 파일만 |
| **`full_pack`** | 패키지 전체 루트 핀 | `/chick-pkg/sub/<id>` | 제외된 BGA 포함 전체 |

- **BGA 포함 끄기**: 수정하지 않은 동영상 BGA(`.mp4`/`.wmv`/`.webm` 등)만 삭제하고 정지 이미지(`#STAGEFILE`/`#BANNER`)와 사용자 수정 파일(`.orig`)은 보존합니다.
- **오프라인 검증**: 네트워크 없이 설치 무결성을 재확인할 때:
  ```bash
  java -cp tools/chick-pkg/lib/* chickpkg.Main --cli verify-offline --id <구독ID>
  ```
- **핀 해제 vs 구독 제거**:
  - **핀 해제 (`Unpin`)**: 로컬 곡 파일은 그대로 두고 Kubo 시딩만 중단.
  - **제거 (`Remove`)**: 로컬 설치 폴더와 구독을 삭제. 확인 창의 **Kubo 핀·MFS도 함께 해제** 체크를 끄면(`--keep-pins`) 로컬만 지우고 시딩은 유지할 수 있습니다.

> 상세 규격은 [프로토콜·설정·CLI](../protocol.md)와 [패키지 포맷](../package-format.md)을 참고하세요.
