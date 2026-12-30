# 운영자·시더 복구 치트시트 (Operator & Seeder Cheat Sheet)

> **요약:** Kubo 노드 전환, 드리프트 진단, 핀/MFS 보존, 손상 저널 격리, 진단 로그 수집 시 바로 꺼내 쓰는 1페이지 운영 치트시트입니다.

## 1. 운영 전제 (반드시 기억할 3가지)

1. **Kubo 1대당 `data/` 1개**: Kubo 핀 테이블은 참조 카운트(refcount)가 없으므로 동일 Kubo에 여러 `chick-pkg` 데이터 디렉터리를 공유하지 마세요.
2. **공유 핀 보호** — `legacyUnattributed`에 격리된 핀은 자동 해제하지 않습니다. Kubo는 외부 프로그램이나 사용자가 같은 CID를 핀했는지 구분하지 못합니다. 외부에서도 쓰는 핀을 유지하려면 구독 삭제 시 `--keep-pins`를 사용하거나 GUI에서 핀 유지 체크박스를 선택하세요.
3. **워커와 잠금**. `pack.reconcile`과 `ipfs.pinControl unpin`은 별도 워커에서 실행됩니다. `download`는 `pack.syncNow`와 같은 큐를 사용하며 다른 워커의 쓰기 잠금을 기다리다 실패할 수도 있습니다.

## 2. 드리프트 상태별 즉시 대처 표

| 상태 / 드리프트 | 의미 | 안전한 대처 방법 |
|---|---|---|
| **`DRIFT_PIN`** | Kubo에 기대한 핀이 없음 | GUI 드리프트 복구 바 **다시 핀 고정 (`Re-pin`)** (로컬 파일이 정상이면 재다운로드 없이 누락 핀만 복구, 파일이 없으면 동기화로 위임) 또는 재동기화(`sync`) |
| **`DRIFT_MFS`** | `/chick-pkg/...` MFS 경로가 외부에서 변경됨 | 원격 MFS를 건드리지 않고 로컬 추적만 끊으려면 GUI **MFS 분리 (`Detach MFS`)** 또는 `--cli mfs-detach --id <id> [--published]` |
| **`IPNS_PENDING`** | CID는 커밋됐으나 IPNS 게시가 미완료 | GUI 배너·드리프트 복구 바 **IPNS만 재시도** 또는 `--cli publish-ipns-only --id <id> --cid <cid> --ipns-key <팩키>` |
| **`DRIFT_KEY` / `KEY_MISMATCH`** | Kubo에 팩 IPNS 키가 없거나 ID 불일치 | `DRIFT_KEY`는 GUI 드리프트 복구 바 **팩 키 가져오기**(`package` 전용, 오프라인 `publisher` 키 제외), `KEY_MISMATCH`는 **키 관리**에서 원격 키를 덮어쓰지 않고 상태 확인 |
| **`PEER_CHANGED`** | 연결된 Kubo PeerID가 바뀜 | GUI 연결 카드의 **새 피어 승인 (`Accept new peer`)** 또는 `--cli peer-ack`로 노드 전환 승인 (원격 키 반출 게이트는 재확인 유지) |
| **`RECHECK`** | `reconcile` 도중 다른 작업이 상태를 변경함 | `reconcile` 한 번 더 실행 |
| **`RECOVERY_PENDING` + 정상 저널** | 로컬 설치가 중단됨 | 저장 폴더를 그대로 두고 GUI 복구 배너에서 복구한 뒤 `reconcile`로 원격 핀·MFS 확인 |
| **`RECOVERY_PENDING` + 손상 저널** | `tx.journal`이 깨져 동기화/로드 차단 | `--cli journal-quarantine`으로 `tx.journal.corrupt-*` 격리 후 재동기화 *(정상 저널은 격리 거부)* |

> **팁 (식별자 복사):** GUI 트리에서 Source, Root CID, Pin, MFS, Local, PeerID, CID, IPNS 상세 행을 선택하고 도구 모음 **복사**, 우클릭 메뉴, 또는 `Ctrl+C`로 접두어 없는 순수 값을 바로 복사할 수 있습니다.

## 3. 자주 쓰는 운영자 CLI 명령

게임 루트에서 `<id>`와 `--data-dir`를 실제 대상에 맞춰 필요한 명령만 실행하세요. `reconcile`은 차이를 보고하며 원격 핀과 MFS를 자동으로 복구하지 않습니다.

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
```

## 4. 진단 로그 (`debug.log`)

- 기본 OFF(디스크 I/O 0). GUI 하단 **디버그 로그** 토글 또는 `config.toml` `[policy] debug_log = true`로 활성화.
- `<dataDir>/debug.log`에 2 MiB 자동 로테이션(`debug.log.1`)으로 기록되며, 개인키·Bearer 토큰·쿼리 토큰·`X-API-Key`는 자동 마스킹되고 `[<mode>:<pid> job=...]` 상관 ID가 붙습니다.

> 상세 락 계층(`L1`→`L0`), WAL 4단계, 상태 스키마는 [프로토콜·CLI 레퍼런스](../protocol.md)와 [Spec 04](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/04-sync-wal-and-state-spec.md)를 참고하세요.
