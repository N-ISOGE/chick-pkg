# 운영자·시더 복구 치트시트 (Operator & Seeder Cheat Sheet)

> **요약:** Kubo 노드 전환, 드리프트 진단, 핀/MFS 보존, 손상 저널 격리, 진단 로그 수집 시 바로 꺼내 쓰는 1페이지 운영 치트시트입니다.

## 1. 운영 전제 (반드시 기억할 3가지)

1. **Kubo 1대당 `data/` 1개**: Kubo 핀 테이블은 참조 카운트(refcount)가 없으므로 동일 Kubo에 여러 `chick-pkg` 데이터 디렉터리를 공유하지 마세요.
2. **공유 핀 보호** — `legacyUnattributed`에 격리된 핀은 자동으로 귀속하거나 해제하지 않고 경고만 표시합니다. 안전하게 해제할 수 없는 핀은 소유 기록을 남기고 경고로 알립니다. Kubo는 외부 프로그램이나 사용자가 같은 CID를 핀했는지 구분하지 못합니다. 외부에서도 쓰는 핀을 유지하려면 구독 삭제 시 `--keep-pins`를 사용하거나 GUI에서 핀 유지 체크박스를 선택하세요.
3. **워커와 잠금**. `pack.reconcile`과 `ipfs.pinControl unpin`은 별도 워커에서 실행됩니다. `download`는 `pack.syncNow`와 같은 큐를 사용합니다. 동기화와 다운로드는 전송 내내 `locks/wal.lock`을 잡고, 데이터 잠금 `chick-pkg.lock`(`L0`)은 짧은 커밋 동안만 잡습니다. 다른 프로세스가 전송 중이거나 `L0`이 2초 넘게 잡혀 있으면 실패할 수 있으니 잠시 뒤 다시 시도하세요. `locks/` 안의 파일은 지우지 마세요.

## 2. 드리프트 상태별 즉시 대처 표

| 상태 / 드리프트 | 의미 | 안전한 대처 방법 |
|---|---|---|
| **`DRIFT_PIN`** | Kubo에 기대한 명시적 핀(recursive/direct)이 없음 | GUI 드리프트 복구 바 **다시 핀 고정 (`Re-pin`)** (로컬 파일이 정상이면 재다운로드 없이 누락 핀만 복구, 파일이 없으면 동기화로 위임) 또는 `full_pack` / `installed_only` 상태에서 재동기화(`sync`) |
| **`DRIFT_MFS`** | `/chick-pkg/...` MFS 경로가 외부에서 변경됨 | 대처는 두 가지뿐입니다. **유지(Keep, 기본값)**: 그대로 두고 표시만 합니다. **분리(Detach)**: 원격 MFS를 건드리지 않고 로컬 추적만 끊으려면 GUI **MFS 분리 (`Detach MFS`)** 또는 `--cli mfs-detach --id <id> [--published]` |
| **`IPNS_PENDING`** | CID는 커밋됐으나 IPNS 게시가 미완료 | GUI 배너·드리프트 복구 바 **IPNS만 재시도** 또는 `--cli publish-ipns-only --id <id> --cid <cid> --ipns-key <팩키>` |
| **`DRIFT_KEY` / `KEY_MISMATCH`** | Kubo에 팩 IPNS 키가 없거나 ID 불일치 | `DRIFT_KEY`는 GUI 드리프트 복구 바 **팩 키 가져오기**(`package` 전용, 오프라인 `publisher` 키 제외), `KEY_MISMATCH`는 **키 관리**에서 원격 키를 덮어쓰지 않고 상태 확인 |
| **`PEER_CHANGED`** | 연결된 Kubo PeerID가 바뀜 | GUI 연결 카드의 **새 피어 승인 (`Accept new peer`)** 또는 `--cli peer-ack`로 노드 전환 승인. 활성 노드는 하나만 추적하며, 전환하면 `keyExportPendingPeerId`가 설정되어 키 반출 전에 다시 확인합니다 |
| **`RECHECK`** | `reconcile` 도중 다른 작업이 상태를 변경함 | `reconcile` 한 번 더 실행 |
| **`RECOVERY_PENDING` + 정상 저널** | 로컬 설치가 중단됨 | 저장 폴더를 그대로 두고 GUI 복구 배너에서 복구한 뒤 `reconcile`로 원격 핀·MFS 확인 |
| **`RECOVERY_PENDING` + 손상 저널** | `tx.journal`이 깨져 동기화/로드 차단 | `--cli journal-quarantine`으로 `tx.journal.corrupt-*` 격리 후 재동기화 *(정상 저널은 격리 거부)* |

> **팁 (식별자 복사):** GUI 트리에서 Source, Root CID, Pin, MFS, Local, PeerID, CID, IPNS 상세 행을 선택하고 도구 모음 **복사**, 우클릭 메뉴, 또는 `Ctrl+C`로 접두어 없는 순수 값을 바로 복사할 수 있습니다.

## 3. 자주 쓰는 운영자 CLI 명령

게임 루트에서 `<id>`와 `--data-dir`를 실제 대상에 맞춰 필요한 명령만 실행하세요. `reconcile`은 차이를 보고하며 설치 파일·핀·MFS·키 프로필·패키지 기록을 바꾸지 않습니다.

```bash
# 정상 저널이 남았다면 오프라인 복구 후 reconcile로 원격 상태 확인
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli recover --data-dir "tools/chick-pkg/data"

# 3평면 대조 (로컬 파일 · Kubo 핀/MFS · 드리프트)
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli reconcile --data-dir "tools/chick-pkg/data"

# 구독 삭제하되 Kubo 핀·MFS는 유지 (나중에 ID로 별도 해제 가능)
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli remove --data-dir "tools/chick-pkg/data" --id "<id>" --keep-pins
# 나중에 보관한 핀까지 해제할 때만 실행
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli unpin --data-dir "tools/chick-pkg/data" --id "<id>" --scope subscription_only

# 오프라인 상태에서 구독 강제 삭제
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli remove --data-dir "tools/chick-pkg/data" --id "<id>" --allow-offline

# DRIFT_MFS 로컬 추적만 안전 분리 (원격 MFS 무변경)
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli mfs-detach --data-dir "tools/chick-pkg/data" --id "<id>"            # 구독용
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli mfs-detach --data-dir "tools/chick-pkg/data" --id "<id>" --published # 게시물용

# 깨진 tx.journal 안전 격리
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli journal-quarantine --data-dir "tools/chick-pkg/data"

# 마스킹된 진단 보고서 내보내기 (--out 생략 시 stdout JSON)
java -cp "tools/chick-pkg/lib/*" chickpkg.Main --cli diag-export --data-dir "tools/chick-pkg/data" --out "chick-pkg-diag.json"
```

> **`installed_only`의 한계:** 설치한 파일만 핀하고 패키지 루트를 재귀 핀하지 않으므로, Kubo GC(`repo/gc`)가 중간 UnixFS/HAMT 디렉터리 노드와 설치하지 않은 파일을 지울 수 있습니다. 설치한 파일의 핀은 유지됩니다. 전체 트리를 계속 시딩하려면 `full_pack`을 사용하세요.

## 4. 진단 로그 (`debug.log`)

- 기본 OFF(디스크 I/O 0). GUI 하단 **디버그 로그** 토글 또는 `config.toml` `[policy] debug_log = true`로 활성화.
- `<dataDir>/debug.log`에 2 MiB 자동 로테이션(`debug.log.1`)으로 기록되며, 개인키·Bearer 토큰·쿼리 토큰·`X-API-Key`는 자동 마스킹되고 `[<mode>:<pid> job=...]` 상관 ID가 붙습니다.

### 진단 내보내기 (`diag-export`)

문제를 문의할 때는 `debug.log` 원본 대신 `--cli diag-export [--out <path>]` 결과를 첨부하세요. 로컬 읽기 전용이라 상태를 바꾸지 않고 아무것도 업로드하지 않습니다. `--out`은 데이터 디렉터리 밖의 새 파일만 받습니다.

- **포함:** 버전·OS·정책(`seeding`, `include_bga`, `preserve_orig`, `debug_log`), `reconcile` 요약(`nodeState`, 축약한 PeerID·CID, `installedScope`, 드리프트), `tx.journal` 존재 여부와 단계, 다시 마스킹한 `debug.log` 끝부분(최대 200줄, 64 KiB).
- **제외:** 개인키와 키 저장소 파일, `config.toml`·`state.json`·`tx.journal` 원문, 인증 헤더, Bearer 토큰, 환경 변수 값, URL 쿼리 토큰, 원격 HTTP·Kubo 응답 본문.
- 로그에는 로컬 경로나 팩 이름이 남을 수 있으니 공개하기 전에 한 번 확인하세요.

> 상세 락 계층(`L1 (IPNS or WAL) -> L0 (DATA)`), WAL 4단계, 상태 스키마는 [프로토콜·CLI 레퍼런스](../protocol.md)와 [Spec 04](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/04-sync-wal-and-state-spec.md)를 참고하세요.
