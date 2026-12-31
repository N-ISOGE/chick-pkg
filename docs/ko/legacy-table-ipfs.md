<!-- Translation Source: docs/legacy-table-ipfs.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# 레거시 난이도표 IPFS 규칙

beatoraja 0.9.0 이전에는 내장 `MusicDownloadProcessor`가 공식 명세 없이 난이도표의 `ipfs`, `ipfs_diff`, `org_md5` 필드를 읽었습니다.
- 하드코딩된 허용 목록에 있는 난이도표 도메인만 허용되었습니다.
- 다운로드는 더 이상 RPC 엔드포인트를 노출하지 않는 공용 게이트웨이(`https://gateway.ipfs.io/`)에서 `/api/v0/get`을 `tar.gz`로 요청했습니다.
- Tar 항목은 경로 탐색(path-traversal) 검사 없이 `ipfs/[Artist]Title`에 압축 해제되었으며 충돌하는 폴더를 덮어썼습니다.
- 단일 파일 `ipfs_diff` 페이로드는 `<CID>.bms`로 기록되어 `.bmson` 차분을 손상시켰습니다.

## `chick-pkg`의 레거시 다운로드 힌트 처리 방식

beatoraja가 `hints.ipfs`, `hints.appendIpfs`, `hints.parentMd5`를 포함한 프로토콜 v1 `download` 요청을 보낼 때의 동작입니다.

1. **로컬 인덱스 우선:** `chick-pkg`는 요청된 `sha256` 또는 `md5`로 모든 로컬 인덱스 패키지(`state.packages`)를 먼저 확인합니다. 로컬 일치가 없으면 레거시 힌트를 사용하기 전에 조건을 만족하는 저장된 구독 인덱스가 곡을 제공할 수 있습니다. 이 부분 설치는 `installed_only`에서 누적 파일 핀을 추가하며, `full_pack` 시딩은 경고와 함께 건너뛰고 MFS는 건드리지 않습니다.
2. **패키지 또는 평면 트리 해석:**
   - `hints.ipfs`가 `chick-pkg.toml`(또는 `chick-pkg-index.json`)을 포함한 디렉터리로 해석되면 일반 패키지로 처리됩니다(리프 차트 추적, 비동영상 파일을 포함한 제작자 재정의가 적용된 동영상 BGA 감지, `chick-pkg-sig.json`이 존재하는 경우 Ed25519 서명 검증; [패키지 포맷](package-format.md) 참고).
   - 그렇지 않으면 `chick-pkg.json`이 존재할 때 이를 사용합니다(`chick-pkg-sig.json`이 있으면 서명 검증 포함).
   - `ipns://<package-k51>` 베이스 힌트의 경우, 해당 정확한 `package` 포인터에 위임하는 별도의 오프라인 `publisher` 서명이 필수입니다. `package` 키는 릴리스에 서명할 수 없습니다.
   - 서명이 필요하지 않은 경우 평면 레거시 트리(매니페스트 없음, 미서명)는 `POST /api/v0/ls?arg=<cid>&size=false&resolve-type=true`로 목록을 조회하고, 엄격한 경로 검증, 선택적 `files/stat` 크기 확인, 향후 3-way 업데이트를 위한 SHA-256 기록과 함께 `POST /api/v0/cat`으로 가져옵니다(평면 레거시 트리는 자동 동영상 BGA 분류 없이 파일을 `CHART`/`OTHER`로 분류함).
3. **안전한 차분 배치 (`hints.appendIpfs`):** `hints.ipfs` 없이 단독으로 요청된 경우 `hints.parentMd5`와 일치하는 기존 로컬 베이스 폴더가 필요합니다(없으면 `-32002`로 거부). 단일 파일 차분 페이로드는 선택적 UTF-8 BOM을 건너뛰어 검사함으로써 `.bmson` 대 `.bms` 확장자를 보존하며, 커밋된 차트는 `chartHashIndex`에 색인됩니다.
4. **노드, 시딩 및 MFS 정책:** 요청은 구성된 Kubo RPC 노드만 사용합니다(`gateway_fallback = false` 기본값). 전체 베이스 패키지 가져오기는 `seeding = "none"`일 때 핀하지 않습니다. `seeding = "installed_only"`에서는 설치된 파일과 루트를 핀합니다(MFS 없음). `seeding = "full_pack"`에서는 루트를 핀하고 CID 보호 MFS로 `/chick-pkg/ondemand/<id>` 아래에 연결합니다([프로토콜 및 CLI](protocol.md) 참고).
5. **파일 상태 및 호스트 재검증:** 가져온 파일은 `MANAGED`로 추적됩니다(**Include BGA**가 꺼져 있으면 매니페스트가 비동영상 BGA도 제외할 수 있음). `chick-pkg`는 단독 `hints.ipfs` / `hints.appendIpfs` 다운로드를 커밋하기 전에 스테이징에서 요청된 차트 해시를 검증하고 `ipfs/` 아래의 절대 경로를 반환합니다. beatoraja는 `songdata.db`를 업데이트하기 전에 독립적으로 차트 해시를 재검증합니다.

함께 보기: [개요 및 설정](README.md), [프로토콜 및 CLI](protocol.md), [패키지 포맷](package-format.md).
