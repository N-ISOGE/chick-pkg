# 패키지 제작자 게시 가이드 (Author Quick Guide)

> **요약:** `chick-pkg`는 **2계층 키 분리**를 사용합니다. 서명용 **발행자 키**는 Kubo로 전송하지 않고, IPNS를 쓸 때만 별도 **팩 IPNS 키**를 Kubo에 등록합니다.

## 1. 2계층 키 구조 한눈에 보기

| 계층 | 역할 | 저장 위치 | Kubo 전송 |
|---|---|---|---|
| **1단계: 발행자 키 (`publisher`)** *(필수)* | `chick-pkg-sig.json` Ed25519 서명 (여러 팩 공용 가능) | `tools/chick-pkg/data/keys/` (로컬 전용) | **절대 불가 (원천 차단)** |
| **2단계: 팩 IPNS 키 (`package`)** *(선택)* | 팩별 `ipns://k51...` 주소 전용, 패키지 서명 불가 (`bound_package_id` 1:1 귀속) | 로컬 + 승인 시 Kubo 가져오기 | IPNS 게시 또는 명시적 가져오기 |

- 키 표시명은 공백·한글 포함 자유 입력이 가능합니다(예: `My Event Team`, `내 이벤트 팩`). 다른 키의 ID나 표시명과 대소문자만 다른 이름은 사용할 수 없습니다.
- **[키 관리...]** 창에서 이름 변경, 삭제, 암호화 1줄 복구 코드(`chickpkg-key-v1:...`) 내보내기/불러오기를 할 수 있습니다. **`tools/chick-pkg/`를 삭제하기 전에 반드시 `data/keys/`나 복구 코드를 백업하세요.**

## 2. GUI 3단계 게시 절차 (`▼ 패키지 게시`)

1. **1단계 — 폴더 및 메타데이터 (`chick-pkg.toml`)**:
   - 패키지 폴더 선택 → `ID` (`[a-z0-9-]`), `이름`, `버전` (`2026-12-29-r1` 형식), 제작자/이벤트 입력 → **저장**.
   - 필요하면 CLI 드라이런으로 BGA·제외 파일을 사전 점검:
     ```bash
     java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli scan-local --data-dir "tools/chick-pkg/data" --dir "my-pack"
     ```
2. **2단계 — 서명 및 게시**:
   - **발행자 키 (로컬 서명)** 선택(없으면 `[+ 새 발행자 키]`로 생성).
   - **CID 전용 게시(권장 기본)**: `IPNS에도 게시`를 끈 채 **[게시]** 클릭 → `chick-pkg-index.json` + `chick-pkg-sig.json` 생성 후 업로드·CID 확정.
   - **IPNS 함께 게시(선택)**: `IPNS에도 게시` 체크 → 아래에 나타나는 **팩 IPNS 키** 선택/생성 → 필요 시 **[Kubo로 가져오기]**(원격 노드는 HTTPS+Bearer 및 PeerID 확인 필수) → **[게시]**.
3. **3단계 — 결과 확인 및 복구**:
   - 상단 진행 배너에서 실시간 파일/바이트 진행과 취소 지원.
   - CID·핀·MFS는 IPNS 발행 **전에** 저장되므로, IPNS만 실패해도 재업로드 없이 **[IPNS만 재시도]** 로 마무리할 수 있습니다.
   - 처음 CID 전용으로 올렸다가 나중에 같은 발행자 키로 IPNS를 추가하는 승격은 별도 플래그 없이 바로 허용됩니다.

## 3. CLI 핵심 명령 요약

게임 루트에서 실행하세요. 예시 폴더와 패키지 ID는 `my-pack`입니다. 마지막 명령의 `<CID>`는 게시 결과로 바꾸세요. 별도 데이터 폴더를 사용한다면 `--data-dir`도 맞추세요.

```bash
# 1) 오프라인 발행자 키 / 팩 IPNS 키 생성
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli key-gen --data-dir "tools/chick-pkg/data" --name "My Team" --scope publisher
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli key-gen --data-dir "tools/chick-pkg/data" --name "my-pack-ipns" --scope package --bind-package my-pack

# 2) CID 전용 게시 / IPNS 포함 게시
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli publish --data-dir "tools/chick-pkg/data" --dir "my-pack" --key "My Team"
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli publish --data-dir "tools/chick-pkg/data" --dir "my-pack" --key "My Team" --ipns --ipns-key "my-pack-ipns"

# 3) IPNS만 재시도 (팩 IPNS 키 전용)
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli publish-ipns-only --data-dir "tools/chick-pkg/data" --id my-pack --cid "<CID>" --ipns-key "my-pack-ipns"
```

## 4. CID 프로필 및 IPFS Desktop v0.49.0+ 참고 사항

- `chick-pkg`는 기존 팩 CID의 결정론적 호환성을 유지하기 위해 업로드(`/api/v0/add`) 시 `kubo-v0-rawleaves-cidv1-1m` 레거시 UnixFS 매개변수(`cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`, `hash=sha2-256`, `trickle=false`, `max-file-links=174`, `max-directory-links=0`, `max-hamt-fanout=256`)를 요청마다 명시적으로 고정합니다. 따라서 IPFS Desktop v0.49.0 이상에서 IPIP-499(`unixfs-v1-2025`) CID 프로필을 켜 둔 상태라도 174 MiB를 넘는 파일이나 일반 디렉터리의 CID가 바뀌지 않습니다.
- 다만 노드 전용 Kubo 설정인 `Import.UnixFSHAMTDirectorySizeEstimation`(IPIP-499)과 `Import.UnixFSPBNodeFieldOrder`(IPIP-550, Kubo v0.43.1+)는 `/api/v0/add` 요청별로 덮어쓸 수 없습니다. HAMT 디렉터리 등에서 기존 노드와 완전히 동일한 CID가 필요하다면 해당 노드 설정을 레거시 기본값으로 유지하세요.

> 상세 서명 형식(`chick-pkg-sig-v3`)·서브패키지·원격 보안 게이트는 [게시·서명 상세 가이드](../publishing.md)와 [Spec 02](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/02-signing-and-trust-spec.md)를 참고하세요.
