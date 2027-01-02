<!-- Translation Source: docs/publishing.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# 게시 및 서명 가이드

## 1. 독립 설정 창(`--gui`)에서 게시하기

1. **External Tools → chick-pkg → Open settings**를 열거나(`chickpkg.Main --gui` 실행) 기본으로 접혀 있는 **Publish package** 섹션을 펼칩니다.
2. **1단계 — 원본 및 메타데이터(Source & Metadata):** 패키지 폴더를 선택하고 `id`, `name`, `version`, `authors`(쉼표가 포함된 이름도 손실 없이 왕복할 수 있도록 줄당 한 명의 제작자), `event`(비워 두면 생략), `preserve_stagefile`, `absorb_nested`를 검토/편집한 뒤 **Save chick-pkg.toml**을 클릭합니다(`source_sha256` 낙관적 동시성 제어와 TomlJ를 통해 임시 파일 교체로 `chick-pkg.toml`을 저장하며 기존 `#` 주석, 빈 줄, 알 수 없는 키/테이블을 보존함). 저장되지 않은 메타데이터 변경이 있으면 저장 전까지 **Publish**가 차단됩니다.
3. **2단계 — 서명 및 배포 (2계층 키):**
   - **+ New publisher key**로 오프라인 **Publisher key (local signing)**를 선택하거나 생성합니다(`<dataDir>/keys/`). **Manage keys...**를 클릭해 **Key Management** 대화 상자를 열 수 있습니다(표시 이름, 역할, Kubo 동기화, 생성일, 마지막 사용일 표시; **Rename...**, **Delete...**, **Export recovery code...**, **Import recovery code...** 지원). `publisher` 키는 Kubo 가져오기에서 제외됩니다. 내보낸 복구 코드를 안전하게 보관하세요.
   - **Keep seeding / Expose in MFS**를 토글합니다(활성화 = 업로드된 루트를 Kubo에 핀하고 CID 가드와 함께 `/chick-pkg/pub/<id>` 연결; 비활성화 = 핀/MFS 유지 없이 업로드).
   - 선택적으로 **Also publish to IPNS**를 체크하면 **Pack IPNS key (online pointer)** 행(**+ New pack IPNS key**, **Import to Kubo**)이 표시되며, 미바인딩 `package` 키 또는 현재 패키지 `id`에 이미 바인딩된 키만 필터링됩니다. 오프라인 `publisher` 키가 해당 팩 IPNS 키에 위임(`delegated_ipns`)을 서명하며 팩 IPNS 키만 Kubo로 가져옵니다(Kubo 엔드포인트가 비루프백, 미검증 또는 변경/대기 PeerID인 경우 탐색된 엔드포인트와 PeerID 스냅샷을 보여 주며 명시적 확인을 요청). CID 전용 게시에는 `publisher` 키만 있으면 됩니다.
4. **3단계 — 실시간 진행률 및 게시 결과:** 게시 진행 중(`Signing → Uploading → MFS → IPNS`)에는 **Publish package** 섹션 상단(1단계 바로 위)의 스크롤 가능한 멀티 작업 `PublishBanner`가 세션 내 각 게시 시도를 개별 진행 막대와 상태별 작업 버튼(**Cancel**, **Retry IPNS only**, **Copy CID**, **Add to subscriptions**, **Retry**, 닫기 `×`)으로 추적합니다. CID, 핀, MFS는 IPNS 게시 **전에** `state.json`에 저장되므로 IPNS가 실패하거나 취소되어도 업로드된 CID가 보존되며 **Retry IPNS only**(오래된 CID 롤백 거부)로 재업로드 없이 완료할 수 있습니다.

---

## 2. 명령줄(`--cli`)에서 게시하기

`tools/chick-pkg/`에서 실행합니다(`<dir>`을 패키지 폴더로 치환):

```sh
# 1. 메타데이터를 JSON으로 검사하거나 생성 (JSON 파일은 패키지 폴더 외부에 둘 것)
java -cp "lib/*" chickpkg.Main --cli meta-get --dir "<dir>"
java -cp "lib/*" chickpkg.Main --cli meta-save --dir "<dir>" < metadata.json

# 2. 드라이런 분류 (게시 전 필수 점검)
java -cp "lib/*" chickpkg.Main --cli scan-local --dir "<dir>"

# 3. 오프라인 publisher 키로 서명 및 Kubo 업로드 (기본적으로 핀 + /chick-pkg/pub/<id> 연결)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher

# 선택: 시딩/MFS 없이 업로드(--no-seeding 또는 --no-mfs), 또는 별도 Tier 2 package 키로 위임 및 IPNS 게시
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher --no-seeding
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-publisher --ipns --ipns-key my-pack-ipns --lifetime 8760h --confirm-peer "<peerId>"

# 선택: 이미 업로드·기록된 CID의 IPNS 마무리 (재업로드 없음)
java -cp "lib/*" chickpkg.Main --cli publish-ipns-only --id "<id>" --cid "<cid>" --ipns-key my-pack-ipns --lifetime 8760h --confirm-peer "<peerId>"

# 선택: 이미 게시된 id를 다른 키나 폴더로 재게시 (이 플래그 없이는 거부됨)
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key other-publisher --allow-republish-change
```

- `publish`는 먼저 파생 패키지 인덱스 `chick-pkg-index.json`을 패키지 폴더에 작성([파생 인덱스](package-format.md#파생-인덱스-chick-pkg-indexjson) 참고)한 뒤 서명하고, 분류된 파일들과 `chick-pkg-index.json`, `chick-pkg-sig.json`을 `cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`, `wrap-with-directory=true`, **`pin=false`** 옵션으로 단일 256 KiB 버퍼 멀티파트 스트림을 통해 Kubo `/api/v0/add`로 스트리밍합니다. 업로드가 검증되기 전에는 아무것도 핀하지 않으므로 실패하거나 취소된 업로드가 고아 핀을 남기지 않습니다.
- 스트리밍 도중 송신자는 모든 파일의 해시(SHA-256)와 바이트 수를 계산해 서명된 인덱스, `chick-pkg-sig.json` 텍스트, 생성된 `chick-pkg-index.json` 텍스트(해시 및 바이트 수)와 비교합니다. 서명과 업로드 사이에 파일·서명·인덱스가 변경되었다면 아무것도 기록하기 전에 게시를 중단합니다(`Package changed while uploading: <path>` / `Signature changed while uploading` / `Index changed while uploading`). 16 MiB를 초과하는 인덱스는 거부됩니다(`Package index exceeds size limit`). 이 검증을 통과한 뒤에만 하나의 짧은 데이터 잠금 구간에서 핀, 이전 핀 해제, MFS 링크 및 `state.json` 레코드가 함께 커밋되며 단계 실패 시 롤백합니다. 기존 MFS 링크 교체가 도중에 실패하면 롤백은 실제 MFS 경로를 재확인해 경로가 비어 있거나 이번 시도의 CID가 들어 있을 때만 이전 링크를 복원하며 다른 CID는 절대 덮어쓰지 않습니다. 시딩을 유지할 때는 업로드 시작 전에 Kubo PeerID를 확인하므로 긴 업로드 끝에서 그 이유로 실패하지 않습니다.
- 업로드 중에는 패키지 폴더를 변경하지 마세요. stdout은 `cid`, `ipnsId`(위임 패키지 `k51...`, CID 전용이면 `""`), `ipnsPublished`, `keyName`, 선택적 `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, `mfsPath`, 선택적 `warnings`를 포함한 단일 JSON 결과를 반환하며 진행 로그는 stderr로 출력됩니다.
- **부분 결과(Partial results).** 업로드 후 IPNS가 실패하면 CID/핀/MFS는 이미 `state.json`에 영속화된 상태입니다. CLI는 `{"ok":false,"partial":true,"reason":"…","partialResult":{…},"error":"…"}`와 함께 종료 코드 `1`로 종료합니다. `partialResult`는 커밋된 `cid`를 담고 `reason`은 `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN`(요청은 나갔으나 응답이 유실되어 이름이 이미 갱신되었을 수 있음) 또는 `FAILED`입니다. `publish-ipns-only --ipns-key <packageKey>`로 마무리할 수 있으며, 기록된 게시물과 더 이상 일치하지 않는 CID·키·키 바인딩은 거부됩니다.
- `Keep seeding / Expose in MFS`가 활성화된 경우(`--no-seeding` / `--no-mfs`가 없는 CLI 기본값) `chick-pkg`는 해당 PeerID에 이전에 기록된 `mfsCid`와 `/api/v0/files/stat`를 대조(교체 전 재검증)한 뒤 `/chick-pkg/pub/<id>`를 연결합니다. 다른 CID가 해당 경로를 점유하고 있으면 덮어쓰기가 거부되고 `DRIFT_MFS`가 보고됩니다.
- **변경 없는 재게시.** 패키지, `id`, `version`, 스코프, `delegated_ipns`, 서브패키지가 변경되지 않았고 기존 `chick-pkg-sig.json`이 동일한 오프라인 `publisher` 키로 여전히 검증되면 그대로 재사용되어 서명과 CID가 동일하게 유지됩니다. 그렇지 않으면 `signed_at = max(now, previous + 1)`로 새 서명을 생성하므로 시계가 뒤로 갔더라도 클라이언트가 롤백으로 취급하는 릴리스를 만들지 않습니다.
- **재게시 가드.** 발행자와 폴더가 동일하다면 CID 전용 릴리스에 처음으로 IPNS를 추가할 때 재정의 플래그가 필요하지 않습니다. 폴더, 발행자(`signerIpnsId`) 또는 기존 위임(`ipnsId`)을 변경하려면 `--allow-republish-change`가 필요합니다. 키 이름이 같더라도 실제 k51 값을 확인합니다. 업로드 도중 동시 게시가 더 최신 서명을 커밋한 경우에도 현재 게시가 중단됩니다.
- **2단계 게시.** 1단계는 오프라인 `publisher` 키로 서명하고 업로드한 뒤 CID, 핀, MFS 링크를 커밋합니다(`ipnsPublished = false`). 2단계는 위임된 Tier 2 `package` 키로 IPNS에 게시합니다. 동일한 패키지 IPNS 이름에 대한 게시는 IPNS-ID별 잠금(`L1`, 짧은 데이터 잠금 `L0` 전에 획득)으로 프로세스 간 직렬화되며 서로 다른 이름은 병렬 실행됩니다. IPNS 호출 자체(최대 5분)는 데이터 잠금 **밖에서** 실행되므로 대기 중에도 sync, download, `reconcile`이 차단되지 않습니다. Kubo의 응답은 기대한 패키지 IPNS ID(`Name`)와 존재 시 게시된 `/ipfs/<cid>`(`Value`)를 보고해야 하며, 그렇지 않으면 게시가 실패합니다.
- **대기 중 및 오래된 IPNS.** IPNS에 도달하지 못한 커밋된 IPNS 위임 CID(`!ipnsId.isBlank()`)는 `ipnsPublished = false`를 유지하며 `publish-ipns-only`(또는 **Retry IPNS only**)가 성공할 때까지 `reconcile`이 이를 `IPNS_PENDING`으로 보고합니다. CID 전용 게시물(`ipnsId = ""`)은 절대 `IPNS_PENDING`을 발생시키지 않습니다. 이전 IPNS 게시가 진행 중인 상태에서 더 새로운 CID를 게시하면 이전 게시는 새 릴리스를 게시 완료로 표시하지 않으며 `IPNS_STALE` 경고를 내고 새 릴리스를 대기 상태로 둡니다.
- 미해결 `[[subpackages]]` 항목(`cid`, `ipns`, `public_key` 없음)이 남아 있는 패키지는 게시할 수 없습니다.

---

## 3. 서명 키 및 2계층 TUF-Lite 위임

Ed25519 키는 패키지 폴더 외부의 이식 가능한 플러그인 키스토어(`<dataDir>/keys/`)에 저장되므로 Kubo를 삭제하거나 재설치해도 게시자 신원이 유지됩니다. `chick-pkg`는 패키지 서명과 Kubo 이름 게시를 분리하기 위해 **2계층 TUF-lite 키 분리**를 강제합니다.

```mermaid
flowchart LR
    subgraph Local["Local Machine (<dataDir>/keys/ — owner-only permissions)"]
        PUB["Tier 1: Offline publisher key<br/>NEVER imported to Kubo"]
        PKG["Tier 2: Optional package IPNS key<br/>bound_package_id (1:1) · NEVER signs"]
    end

    subgraph Release["Signed Release (chick-pkg-sig.json, v3)"]
        SIG["Signed by publisher key<br/>ipns_id = publisher k51<br/>delegated_ipns = package k51 (optional)"]
    end

    subgraph Kubo["Kubo Node (Local or Remote HTTPS)"]
        IPNS["/api/v0/key/import + /api/v0/name/publish<br/>ipns://<package-k51> -> /ipfs/<cid>"]
    end

    subgraph Consumer["Subscriber Verification (2 Layers)"]
        V1["Layer 1: delegated_ipns == package k51<br/>AND ipns_id != package k51"]
        V2["Layer 2: Valid Ed25519 v3 sig<br/>key_scope == publisher · TOFU pin on ipns_id"]
    end

    PUB -->|"signs chick-pkg-sig-v3"| SIG
    PKG -.->|"delegated_ipns k51"| SIG
    PKG -->|"key-import-kubo (loopback / HTTPS+Bearer)"| IPNS
    IPNS --> V1
    SIG --> V1
    V1 --> V2
```

- **Tier 1 — 오프라인 `publisher` 키:** 원하는 수의 패키지에 대해 `chick-pkg-sig.json`(`chick-pkg-sig-v3`)을 서명하며 선택적으로 `delegated_ipns`를 통해 Tier 2 키에 위임합니다. 엄격히 **오프라인 전용**이므로 `publisher` 키를 Kubo로 내보내거나 가져오려 하면 거부되며(`Publisher keys are offline-only and cannot be imported to Kubo`), `reconcile`은 Kubo에 `publisher` 키가 존재할 것을 기대하지 않습니다.
- **Tier 2 — 온라인 `package` 키 (선택):** `bound_package_id`를 통해 단일 패키지 ID에 1:1로 바인딩됩니다(생성 시 `--bind-package` 또는 최초 위임 시; 다른 `id`는 `Key already bound to <id>`로 거부). 오직 Kubo IPNS 가져오기/게시 전용이며 **패키지에 서명할 수 없습니다**(`Package signing requires an offline publisher key`).
- **분리된 메타데이터 및 강화된 저장:** 각 키는 두 파일로 저장됩니다. `<keyId>.meta.json`(공개 메타데이터 전용: `key_id`, 가변 유니코드 `display_name`, Kubo 안전 `kubo_key_name`, `key_scope`, `public_key`, `ipns_id`, `created_at_epoch_ms`, `last_used_at_epoch_ms`, `sync_state`, 선택적 `bound_package_id`)과 `<keyId>.json`(`private_key_pkcs8` 추가). 쌍을 이룬 키 목록 조회는 사이드카만 읽으며, 레거시 감지는 개인 키가 포함될 수 있는 단일 JSON을 파싱합니다. 사이드카 없는 Schema-2 비밀 파일은 목록에서 건너뛰고 로드 시 거부됩니다. 파일은 `L0` 아래에서 최선 노력 소유자 전용 권한(`keys/`에 POSIX `0600` / `0700`, 또는 NTFS에서 Windows `AclFileAttributeView` 소유자 전용 ACL)으로 별도 작성됩니다.
- **암호화 민첩성 및 키 무결성:** 키스토어 레코드와 `chick-pkg-sig.json`은 서명 페이로드 내부에 `key_algo = "ed25519"`와 `key_format = "pem-pkcs8-cleartext"`를 기록합니다. 키 로드 및 PEM 내보내기는 키 ID, 스코프, 바인딩, 알고리즘, 형식, 공개 키 및 IPNS ID에 대해 사이드카와 비밀 파일을 대조합니다. 개인 키는 프로브 서명 검사를 통과해야 하며, `chick-pkg-sig.json` 작성 후 서명기는 작성된 파일을 자체 검증합니다.
- **예약 이름:** `self`(대소문자 무관)는 Kubo에 의해 예약되어 있으며 `key_id`, `kubo_key_name`, `display_name`으로 거부됩니다.
- **암호화 복구 코드 (`chickpkg-key-v1:`):** 안전한 오프라인 백업이나 기기 이전을 위해 **Manage keys... → Export recovery code...** 또는 `--cli key-export-recovery`로 모든 키를 1줄 암호화 문자열(`PBKDF2WithHmacSHA256` 210,000회 반복 + `AES-256-GCM`, 암호 문구 ≥ 8자)로 내보낼 수 있습니다. 가져오기(`key-import-recovery`)는 디코딩 전에 16 KiB 한도를 검사하고 v1 전송 형식과 schema-2 디스크립터를 검증하며 키 쌍을 확인하고 기존 키를 절대 덮어쓰지 않습니다.
- **개인 키 전송 보호 (`package` 키 전용):** `--cli key-import-kubo`(및 IPNS 게시 자동 가져오기)는 Tier 2 `package` 키만 허용하며 즉석에서 PKCS#8 PEM을 생성해 `kubo_key_name` 아래 `/api/v0/key/import?format=pem-pkcs8-cleartext`로 전송합니다. Kubo가 이미 동일한 `k51...` 키를 보유하고 있으면 **멱등**으로 동작하고, 다른 키와 이름이 충돌하면 실패하며, 원격/변경 피어에서는 `--confirm-peer <peerId>`가 필수이고 **평문 원격 HTTP에서는 엄격히 거부**됩니다(루프백 또는 `https://` + `auth_token_env`만 허용).

| 명령 | 용도 |
| --- | --- |
| `--cli key-gen --name <displayName> [--scope publisher\|package] [--bind-package <id>]` | `<dataDir>/keys/`에 새 Ed25519 키 쌍(`<keyId>.meta.json` + `<keyId>.json`)을 생성합니다. |
| `--cli key-list` | `.meta.json` 또는 레거시 단일 파일 레코드에서 공개 키 프로필(`key_id`, `display_name`, `kubo_key_name`, `key_scope`, `public_key`, `ipns_id`, `sync_state`, `bound_package_id`)을 공개 필드만 반환하며 나열합니다. |
| `--cli key-rename --id <keyIdOrName> --name <newDisplayName>` | `key_id`와 `kubo_key_name`을 불변으로 유지하면서 사람이 읽을 수 있는 `display_name`을 변경합니다. |
| `--cli key-delete --id <keyIdOrName>` | `<dataDir>/keys/`에서 `<keyId>.meta.json`과 `<keyId>.json`을 모두 삭제합니다. |
| `--cli key-export-recovery --id <keyIdOrName> --passphrase-env <ENV>` | `<ENV>`의 암호 문구(≥ 8자)를 사용하여 키를 1줄 `chickpkg-key-v1:` 복구 코드로 암호화합니다. |
| `--cli key-import-recovery --code <code> --passphrase-env <ENV>` | `chickpkg-key-v1:` 복구 코드를 복호화·검증하고 기존 키를 덮어쓰지 않고 가져옵니다. |
| `--cli key-import-kubo --name <packageKeyOrId> [--confirm-peer <peerId>]` | Tier 2 `package` 키를 `kubo_key_name` 아래 Kubo로 가져옵니다(루프백 또는 HTTPS+Bearer 전용; 오프라인 `publisher` 키 거부). |
| `--cli sign --dir <path> --key <publisherKey> [--ipns-key <packageKey>]` | `publisher` 키로 패키지에 오프라인 서명하고(`--ipns-key`는 `package` 키를 매니페스트 ID에 바인딩하고 정규 소문자 k51을 `delegated_ipns`로 삽입) `chick-pkg-sig.json`을 작성합니다. `authoring_state: "SIGNED"`를 보고합니다. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | 현재 파일, `id`, `version`, `key_scope`(`publisher`), `delegated_ipns`, 서브패키지에 대해 `chick-pkg-sig.json`을 로컬 검증합니다. `authoring_state`로 `SIGNED`, `DIRTY`, `INVALID` 또는 `INDEXED`를 보고합니다. |

### 제작 상태 vs 게시 상태

두 상태는 독립적으로 추적되므로 마지막 업로드가 라이브 상태로 유지되는 동안 패키지를 로컬에서 수정할 수 있습니다.

| 축 | 값 |
| --- | --- |
| 로컬 제작 (`authoring_state`) | `DRAFT`(`chick-pkg.toml` 없음) → `INDEXED`(서명 없음) → `SIGNED` → 색인 파일이나 메타데이터 변경 후 `DIRTY`, 또는 서명 손상 시 `INVALID`. 재서명하면 `DIRTY`와 `INVALID`가 `SIGNED`로 복귀합니다. 제외 규칙으로 제외된 파일은 절대 `DIRTY`를 유발하지 않습니다. |
| 게시 (`PublishState`) | `UNPUBLISHED` → `UPLOADING` → `CID_COMMITTED` → `PUBLISHED_CID`(CID 전용), `PARTIAL_CID_ONLY`(IPNS 실패 또는 취소) 또는 `PUBLISHED_IPNS`. `PARTIAL_CID_ONLY`는 `publish-ipns-only`를 통해 `PUBLISHED_IPNS`가 됩니다. |

저장된 게시 레코드는 `cid`, `keyId`, `keyName`, `signerIpnsId`, 선택적 `ipnsKeyId`, `ipnsKeyName`, `ipnsId` 외에도 `publishedFilesDigest`, 업로드된 서명의 `signedAtEpochMs`, 그리고 `cidProfile` 마커를 보관합니다.

키를 안전하게 백업하세요(암호화된 `chickpkg-key-v1:` 복구 코드 또는 `<dataDir>/keys/` 오프라인 백업): 비밀 파일 `<keyId>.json`은 Base64 인코딩 평문 PKCS#8 DER(`private_key_pkcs8`)을 저장하며 `publisher` 키를 분실하면 구독자의 업데이트 연속성이 끊어집니다.

### 롤백, 다운그레이드 및 서브패키지 체인 보호
- `chick-pkg-sig.json`(`SIG_SCHEMA = 1`, `chick-pkg-sig-v3` 길이 접두 페이로드)은 `signed_at_epoch_ms`, 패키지 `id`, `key_scope`(`publisher`), `ipns_id`, 선택적 `delegated_ipns`, 파일 다이제스트 및 모든 `[[subpackages]]` 선언을 포괄합니다. 파일 다이제스트는 `chick-pkg.toml`과 모든 페이로드 파일을 포괄하지만 `chick-pkg-index.json`이나 `chick-pkg-sig.json` 자체는 절대 포함하지 않습니다.
- **`ipns://<package-k51>` 구독에 대한 2계층 검증:** 1계층은 `envelope.delegated_ipns == <package-k51>` 및 `envelope.ipns_id != <package-k51>`을 검증하고, 2계층은 `chick-pkg-sig-v3`에 대한 오프라인 `publisher` Ed25519 서명을 검증하고 최초 동기화 시 TOFU로 `rec.trustedIpnsId = envelope.ipns_id`를 고정하여 이후 서명자 교체를 거부합니다. 동일한 2계층 검사가 `--cli verify-offline` 중에도 실행됩니다.

**설치 전 확인할 사항.** 2계층 위임은 온라인 `package` 키가 유출되더라도 오프라인 `publisher` 키를 고정해 둔 모든 기존 구독자를 위조 릴리스로부터 보호합니다. 공격자가 여전히 포인터를 리디렉션하거나 업데이트를 방해할 수는 있습니다. `ipns://<package-k51>`과의 첫 접촉에서는 발행자 TOFU가 공격자의 첫 유효 서명을 수락할 수 있습니다. `trusted_publisher` 사전 고정은 v0.1.x로 연기되었습니다.

1. **공식 출처 교차 확인.** 이벤트 페이지와 제작자의 공식 저장소 또는 SNS 계정 양쪽에서 전체 `ipns://` 주소 또는 CID와 발행자 k51을 게시하고 대조하세요.
2. **설치 전 검사.** IPNS의 경우 지원되는 곳에서 `--cli inspect`를 사용하거나 먼저 `index_only` 구독으로 동기화하세요. `ipns_id`를 공식 발행자 k51과, `delegated_ipns`를 주소와 비교한 뒤 차트 목록을 검토하세요. 인덱스 동기화는 이미 첫 서명자를 고정할 수 있습니다. 불일치하면 곡을 다운로드하기 전에 중단하세요.

**업데이트 검사**

- 클라이언트는 이전에 서명된 패키지의 미서명 다운그레이드, 패키지 `id` 교체, `signed_at_epoch_ms`가 과거로 이동하는 릴리스, 그리고 설치된 것과 정확히 동일한 `signed_at_epoch_ms`로 서명된 다른 릴리스를 거부합니다(구독 동기화 및 `chick-pkg-sig.json`이 포함된 온디맨드 패키지에 적용). 동일한 검사가 서명된 `version`과 `key_scope`에도 적용됩니다. 새 서명은 마지막으로 알려진 타임스탬프를 전진시키므로 서명 머신의 시계를 정확하게 유지하세요.
- **스냅샷 vs 구독 신뢰:** `config.toml`의 각 구독은 `source_kind`를 가집니다. **`snapshot`**(리터럴 CID)은 자기 인증적이므로 서명이 선택 사항이며 다른 CID는 별개의 스냅샷이므로 스냅샷 간 롤백이나 서명자 이력이 이어지지 않습니다. **`subscription`**(IPNS, `k51...` 키 또는 DNSLink)은 가변 이름을 따르므로 인덱스 릴리스는 **반드시** 서명되어야 하며, 첫 유효 서명이 서명자를 고정(TOFU)하고 위의 롤백·동일 타임스탬프·패키지 ID 검사가 모든 업데이트에 적용됩니다. 주소와 맞지 않거나 설치 시 기록된 종류와 다른 `source_kind`는 거부됩니다(`Source kind does not match address` / `Source kind changed; use explicit source conversion`). 명시적 서비스 작업 `convertSubscriptionSource`가 소스·종류·모드를 변경합니다. 종류나 서명자를 변경하면 저장된 신뢰가 초기화(저장된 인덱스·서명·stat 캐시 삭제 및 고정 서명자 해제, 설치 파일과 핀은 유지)되며 명시적 확인이 필요합니다(`Source kind or signer change requires confirmation`). DNSLink나 CID는 `k51...` 키와 동일한 서명자로 취급되지 않습니다.
- **오프라인 자체 검증:** `--cli verify-offline --id <id> [--mode full|non_bga|installed_only]`는 Kubo와 네트워크 없이 2단계로 설치된 패키지를 저장된 인덱스 및 서명과 대조 재검사합니다. 1단계에서는 저장된 세대(인덱스, 서명, 서명자 및 기록된 신뢰)가 일치해야 합니다. 2단계에서는 설치된 모든 파일을 읽어 해싱합니다(stat 캐시는 절대 사용 안 함). `full`은 모든 색인 파일을, `non_bga`는 BGA 파일을 건너뛰고, `installed_only`는 설치됨(`MANAGED`)으로 기록된 파일만 검사하며 인덱스에 없는 설치 파일을 보고합니다. 결과 `status`: `PASS`(모두 일치, 종료 코드 `0`), `DRIFT`(사용자가 수정하거나 삭제하여 `MODIFIED_BY_USER` / `USER_DELETED`로 기록된 파일), `INCOMPLETE`(누락 파일, 서로 다른 세대의 인덱스/서명 쌍, 대기 중 트랜잭션 또는 변경된 `ipfs_root`), `FAIL`(변조 파일, 잘못된 서명, 고정 서명자와 불일치하는 저장 세대). `PASS` 외에는 모두 종료 코드 `1`로 종료합니다. `driftFiles`, `missingFiles`, `tamperedFiles` 목록이 영향받은 경로를 명시합니다.
- **서브패키지:** 고정 `cid` 자식은 상위 서명으로 고정되며 동적 `ipns` / `public_key` 자식 체인 검증은 `PackageSigner.verifySubpackageChain`으로 제공됩니다(Stage 1 라이브러리/로컬 검증; 자동 재귀 원격 동기화는 Stage 2 예정).

---

## 4. 수동 IPFS 업로드 프로필 (`unixfs-v1-2025`)

`--cli publish` 대신 수동으로 `ipfs add`를 실행할 경우, 변경되지 않은 파일이 리비전 간 동일한 CID를 유지하도록 IPIP-0499 `unixfs-v1-2025` 프로필(CIDv1, 1 MiB 고정 청크, raw leaves, balanced width 1024, HAMT > 256 KiB)을 사용하세요.

```bash
ipfs add -r --profile=unixfs-v1-2025 "<dir>"
```

결정적 CID 재사용을 깨뜨리는 가변 청커(`rabin`, `buzhash`)는 피하세요. 1 GiB 초과 팩에 대한 Singularity `balanced-packed` 레이아웃은 표준 `unixfs-v1-2025`와 다른 CID를 생성할 수 있습니다.

---

## 5. 주소 지정 및 업데이트 (CID 우선)

1. **CID (기본, 자기 서술적):** 루트 CID는 `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`과 모든 팩 파일을 포함하므로 단독으로 항상 충분합니다.
2. **DNSLink (큐레이션 팩에 권장):** 60초 TTL로 `_dnslink.<domain>` TXT(`dnslink=/ipfs/<cid>`)를 게시하고, 가능하면 CI 관리 존으로 `CNAME` 위임합니다.
3. **IPNS (`k51...`, 선택):** Kubo의 기본 IPNS 레코드 수명은 48시간입니다. 긴 수명(예: `--lifetime 8760h` 또는 `6480h`)으로 게시하고 주기적으로 재게시하거나 Delegated Routing V1을 사용하세요. 클라이언트는 해석 실패 시 마지막 정상 CID를 유지합니다.

### 기존 릴리스 업데이트하기
1. 곡 파일을 편집하고 `version`(`<year>-<month>-<day>-<tag>`, 예: `2026-1-5-r1` 또는 `2026-12-28-r1`)을 올립니다.
2. `--cli scan-local`을 다시 실행한 뒤 런처 패널이나 `--cli publish`(또는 `--cli sign` + `ipfs add -r --profile=unixfs-v1-2025`)로 게시합니다.
3. 새 CID를 공유하거나 DNSLink/IPNS를 업데이트합니다. 클라이언트는 3-way SHA-256 diff로 변경되지 않은 파일을 재사용하고, 들어오는 경로와 충돌하지 않는 한 `UNTRACKED` 파일을 보존하며, `preserve_orig = true`일 때 충돌하는 사용자 수정 파일을 비충돌 `.orig` 사본으로 백업합니다.

함께 보기: [개요 및 설정](README.md), [패키지 포맷](package-format.md), [프로토콜 및 CLI](protocol.md), [아키텍처 및 UML](architecture-uml.md).
