<!-- Translation Source: docs/guides/README.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# chick-pkg Quick Guides (사람용 압축 가이드)

> 역할별로 처음 할 일과 문제가 생겼을 때 확인할 항목을 정리했습니다. CLI 예시는 게임 루트에서 실행하며 기본 플러그인 데이터 폴더를 명시합니다.

## 역할별 바로가기

| 대상 | 가이드 | 핵심 내용 |
|---|---|---|
| **플레이어 (Player)** | [플레이어 빠른 시작](quickstart-player.md) | 설치, Kubo 연결, 공식 주소·발행자 대조와 설치 전 미리보기, 구독(`full_install` vs `index_only`), BGA/시딩 선택, 제거·오프라인 검증 |
| **패키지 제작자 (Author)** | [제작자 게시 가이드](quickstart-author.md) | `chick-pkg.toml` 작성, 1단계 로컬 발행자 키 + `키 관리...`/복구 코드, CID 게시 vs 2단계 IPNS 위임 |
| **운영자·시더 (Operator)** | [운영자·시더 복구 치트시트](quickstart-operator.md) | 드리프트(`DRIFT_PIN`/`DRIFT_MFS`/`IPNS_PENDING`) 대처 표, `--keep-pins`·`mfs-detach`·`journal-quarantine`, `debug.log` |

## 문서 계층 구조

1. **압축 가이드 (`docs/ko/guides/`)** — 지금 보고 계신 폴더. 일상 조작과 문제 해결을 1페이지 단위로 요약.
2. **상세 기술 레퍼런스 (`docs/ko/*.md`)** — [개요](../README.md), [아키텍처·UML](../architecture-uml.md), [프로토콜·설정·CLI](../protocol.md), [패키지 포맷](../package-format.md), [게시·서명 상세](../publishing.md), [레거시 난이도표 IPFS](../legacy-table-ipfs.md).
3. **공식 구현 명세 (`specs/ko/*.md`)** — 제3자 구현체·감사용 RFC-2119 정본 ([GitHub `specs/ko/`](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/ko), [영문 원문 `specs/`](https://github.com/N-ISOGE/chick-pkg/tree/main/specs)).
