<!-- Translation Source: docs/architecture-uml.md | Version: 0.1.0 | Base Commit: 0f97dbd -->
# chick-pkg 아키텍처 및 UML 설계 레퍼런스

이 문서는 beatoraja 0.9.0의 프로세스 격리 외부 도구 모델(호스트 Java 클래스 계약 없음, 별도 `--stdio` RPC 데몬 및 `--gui` JavaFX 17 설정 창) 아래에서의 `chick-pkg` 모듈형 아키텍처, PeerID 스코프 상태 모델(`state.json` v2), 공유 CID 핀 및 MFS 소유권 가드(`PinOwnership`), 로컬 4단계 WAL(`WalUpdater`), 그리고 3평면 직교 대조(reconciliation) 엔진을 설명합니다.

---

## 1. 모듈 맵 및 강제된 계층 경계

`chick-pkg`는 Java 17 독립 플러그인(두 개의 런타임 JAR만 번들 — Apache-2.0 `gson-2.15.0`과 셰이드된 BSD-3-Clause ANTLR 4 런타임이 포함된 Apache-2.0 `tomlj-2.2.0` — 전이 런타임 JAR 0개, `bms/player/beatoraja/` 클래스 참조 0개; `verifyJarExcludesHostApi`, `verifyDistZip`, `verifyArchitectureBoundaries`로 강제)이며 **6개의 응집된 모듈 + 도메인 무의존 리프 유틸리티(32개 Java 파일)** 로 구성됩니다.

| 계층 / 모듈 | 패키지 / 클래스 | 책임 | 강제된 경계 |
| --- | --- | --- | --- |
| **리프 유틸리티 (도메인 의존성 0)** | `chickpkg.util` (`AtomicFiles`, `DebugLog`), `chickpkg.json.JsonCodec`, `chickpkg.toml.TomlCodec`, `chickpkg.ipfs.PathSafety` | 강제 임시 쓰기 및 파일별 교체(지원 시 원자적) & NTFS 백오프 재시도, 2계층 잠금 계층(`L0` `chick-pkg.lock` 전에 획득하는 IPNS-ID별 `L1` 잠금 `locks/ipns-<id>.lock`, 25 ms / 2 s 백오프, `L0` → `L1` 시 즉시 실패), 옵트인 2 MiB 로테이션 마스킹 `debug.log`(`[<mode>:<pid> <job=…|dl=…>]`, 다중 프로세스 로테이션용 별도 `debug.log.lock`, 유니코드 줄 구분자 및 쿼리 토큰 마스킹), 캡슐화된 Gson(`Strictness.STRICT`) 및 TomlJ(무손실 레이아웃/주석 보존) 코덱, 경로 포함 및 파일명 가드. | `util`, `json`, `toml`은 다른 어떤 `chickpkg.*` 패키지도 import할 수 없음; `com.google.gson.*`은 `chickpkg.json`에, `org.tomlj.*`은 `chickpkg.toml`에 격리(`verifyArchitectureBoundaries`). |
| **M1. 독립 GUI (`--gui`)** | `chickpkg.ui` (`ChickPkgGui`, `PublishBanner`, `PackageTreeRow`, `PanelText`) | 외부 의존성 없는 JavaFX 17 Modena 4-카드 창(`tool.json` `"gui"`): 연결 및 저장소, 구독/CID `TreeView`, 정책, 접힘 게시(1단계 위 스크롤 가능 멀티 작업 `PublishBanner`, `absorb_nested`, 줄바꿈 제작자, 미저장 폼 가드, 2계층 **Publisher key** + 조건부 **Pack IPNS key** 선택기, 이름 변경/삭제/복구 내보내기·가져오기를 지원하는 **Manage keys...** 대화 상자(쌍을 이룬 키 목록은 사이드카 사용, 레거시 단일 파일 읽기), 엔드포인트+PeerID 내보내기 스냅샷), 2행 푸터(가변 높이 상태 줄 + 우선순위 `Debug log`/`Close` 줄). | 자체 JVM 프로세스로 실행; 창 열기 시 Kubo RPC 0회; 단일 직렬화 데몬 워커; `chickpkg.rpc` import 불가. |
| **M2. 프로토콜 및 CLI 진입점** | `chickpkg.Main`, `chickpkg.rpc.StdioDaemon` | `--stdio` 영구 NDJSON JSON-RPC 2.0 데몬(`download`, `library/added`, 제어 RPC), `--gui` 독립 창, `--cli` 단발성 JSON 스크립팅 명령(2계층 키 수명 주기 명령 `key-gen`, `key-list`, `key-rename`, `key-delete`, `key-export-recovery`, `key-import-recovery`, `key-import-kubo` 및 운영자 명령 `remove [--keep-pins]`, `mfs-detach`, `journal-quarantine` 포함) 진입점. `StdioDaemon`은 `L0` 전송 쓰기 작업(`download`, `pack.syncNow`)을 전용 다운로드 워커에서 직렬화하고, 유지 보수 작업(`pack.reconcile`, `ipfs.pinControl` `pin`/`unpin`)은 별도 유지 보수 워커에서, 읽기 전용 제어는 2-스레드 풀에서 실행. | `stdout`은 엄격히 NDJSON/JSON; 로그는 엄격히 `stderr`(또는 옵트인 `debug.log`). `chickpkg.rpc`는 `javafx.*` 또는 `chickpkg.ui` import 불가. |
| **M3. 메타데이터 및 분류기** | `chickpkg.pkg` (`ChickPkgToml`, `ChickPkgManifest`, `ChickPkgIndex`, `BgaClassifier`, `GlobMatcher`, `ThreeWayDiff`) | `./chick-pkg.toml` fail-closed 타입 파싱(단일 `<year>-<month>-<day>[-<tag>]` 버전 문법), `[ignore].patterns`·`[bga].include`/`exclude`·`[preserve].paths`가 공유하는 OS 독립 `GlobMatcher`(`/` 구분자, 대소문자 비구분, `\` 이스케이프, `**` 세그먼트), 임의 깊이에서의 BGA 소유권을 위한 리프 차트 역추적, 비동영상 파일에 대한 제작자 재정의를 포함한 동영상 BGA 감지, 2단계 제외, 예약 메타데이터 경로 가드(`PathSafety.isReservedMetadataPath`가 루트 `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`의 모든 대소문자 변형을 페이로드로 거부) 및 데이터 디렉터리 겹침 가드, 파생 패키지 인덱스 `chick-pkg-index.json`(`ChickPkgIndex`, `schemaVersion: 1`; `files[]`, `toml` 디스크립터, `files[]`와 교차 검증되는 `charts[]`), 선택적 stat-cache 힌트를 사용하는 3-way SHA-256 diff 계획. | Kubo RPC 변경 없는 순수 분류, 인덱스 파싱 및 diff 계획. |
| **M4. 신원 및 신뢰** | `chickpkg.crypto` (`ChickPkgKeyStore`, `PackageSigner`, `PublisherProfileMeta`, `PublisherSigner`, `PublisherIdentityStore`, `KeySyncBackend`) | 2계층 TUF-lite 이식 가능 키스토어(`<dataDir>/keys/<keyId>.meta.json` 공개 메타데이터를 로드 시 비밀 파일과 대조 + 최선 노력 POSIX `0600` / Windows 소유자 전용 ACL 강화가 적용된 `<keyId>.json` 비밀 레코드; 오프라인 `publisher` 키는 Kubo로 절대 내보내지 않음; `bound_package_id`로 1:1 바인딩되며 패키지에 서명 불가한 선택적 온라인 `package` 키; `chickpkg-key-v1:` PBKDF2-HMAC-SHA256 + AES-256-GCM 복구 코드; 예약 `KeySyncBackend` 슬롯), `k51...` CIDv1 파생, `chick-pkg-sig.json`(`SIG_SCHEMA = 1`, 무조건 `delegated_ipns`를 포함하는 `chick-pkg-sig-v3` 페이로드; 파일 다이제스트는 `chick-pkg-index.json`과 `chick-pkg-sig.json` 제외; 서명 재사용, 단조 `signed_at`, 서명 후 자체 검증), `AuthoringState`(`DRAFT`/`INDEXED`/`SIGNED`/`DIRTY`/`INVALID`), 2계층 위임 IPNS + TOFU 검증, 롤백 및 서브패키지 체인 검증. | 깔끔한 공개/비밀 경계(`PublisherProfileMeta` / `PublisherSigner` / `PublisherIdentityStore`); `util.AtomicFiles` 직접 사용; `ChickPkgConfig` import 금지(`verifyArchitectureBoundaries`). |
| **M5. 도메인 코어 (상태, WAL, 핀/MFS, 동기화, 다운로드, 게시)** | `chickpkg.pkg` (`ChickPkgConfig`, `PackageService`, `PackageIndexStore`, `ChartDownloadService`, `WalUpdater`, `PinOwnership`, `PackagePublisher`) | `config.toml`(`[[subscriptions]]` `source_kind` = `snapshot`\|`subscription`, `mode` = `full_install`\|`index_only`) & `state.json` v2(PeerID별 Kubo 추적, `OwnerKey`, `resolvedPins`, `installRoot`, `keyExportPendingPeerId`, `.v1.bak`, fail-closed `schemaVersion`, 인덱스 동기화 `PackageRecord` 필드 `installedScope`, `resolvedCid`, `resolvedAtEpochMs`, `stale`, `pendingIndexCid`, 2계층 `PublishedRecord` 필드 `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, `ipnsId`), 로컬 4단계 WAL + 멱등 `ROLLED_BACK` 복구 + 곡 단위 설치용 `PARTIAL_APPLY`(`WalUpdater`), 원격 Kubo 핀/MFS 가드(`PinOwnership`), 인덱스 구독 동기화(`RESOLVING` 후 `STAGING`), 2계층 `ipns://k51...` 검증, 오프라인 폴백, `verifyOffline`, `reconcile`(Kubo 키 드리프트는 `package` 키만 검사; `IPNS_PENDING`은 `!ipnsPublished && !ipnsId.isBlank()`일 때만) 및 명시적 `convertSubscriptionSource`(`PackageService`), 구독별 아티팩트 `<dataDir>/indexes/<id>.json`, `signatures/<id>.json` 및 휘발성 stat 캐시 `cache/<id>.json`(`PackageIndexStore`), 4단계 온디맨드 `download`, 무잠금 읽기 전용 `chart.resolve` 및 append diff(`ChartDownloadService`), 2계층 서명/스트리밍 업로드/위임 IPNS 게시(`PackagePublisher`). `state.json` 레코드는 재작성 시 알 수 없는 중첩 필드를 보존. | 로컬 파일 WAL(`WalUpdater`) vs 원격 Kubo 핀/MFS(`PinOwnership`) vs 온디맨드 다운로드(`ChartDownloadService`) vs 구독별 아티팩트(`PackageIndexStore`)의 깔끔한 분리. 서명과 인덱스는 `<ipfsRoot>/<name>/` 내부에 절대 기록되지 않음. |
| **M6. IPFS / Kubo 전송** | `chickpkg.ipfs` (`KuboClient`, `MultipartDirectoryStream`, `PathSafety`) | POST 전용 Kubo HTTP RPC v0 클라이언트(루프백 자동 탐색, `pin=false`로 업로드하면서 파일별 SHA-256과 크기를 기록하는 단일 스트림 256 KiB 버퍼 `MultipartDirectoryStream`, 64-인자 배치 `findMissingPins`, `pinType`, `pinAddResolved`, `filesStat`/`filesRmIfMatches`/`mfsLinkPathChecked`, `tryPeerId`, `namePublish`(반환된 `Name`/`Value` 검증; 응답 유실은 `RemoteOutcomeUnknownException`), 유휴 워치독, 대량 로그 노이즈 억제). | `chickpkg.ipfs`는 `chickpkg.json`과 `chickpkg.util`만 import 가능(상위 계층 절대 불가). |

```mermaid
flowchart TB
    HOST["beatoraja 0.9.0 Host (Unmodified)<br/>ToolRegistry · ExternalToolManager · ExternalToolsView · SongDownloadService"]
    M1["M1. Standalone GUI (--gui)<br/>ChickPkgGui · PublishBanner · PackageTreeRow · PanelText"]
    M2["M2. Protocol & CLI (--stdio / --cli)<br/>Main · StdioDaemon"]
    M5["M5. Domain Core (pkg)<br/>PackageService · ChartDownloadService · PackagePublisher<br/>PackageIndexStore · WalUpdater · PinOwnership · ChickPkgConfig"]
    M3["M3. Metadata & Diff (pkg)<br/>ChickPkgToml · ChickPkgManifest · ChickPkgIndex · BgaClassifier · ThreeWayDiff"]
    M4["M4. Identity & Trust (crypto)<br/>ChickPkgKeyStore · PackageSigner<br/>PublisherIdentityStore · PublisherProfileMeta · PublisherSigner · KeySyncBackend"]
    M6["M6. IPFS Transport (ipfs)<br/>KuboClient · MultipartDirectoryStream · PathSafety"]
    LEAF["Zero-Domain Leaves<br/>util.AtomicFiles · util.DebugLog · json.JsonCodec · toml.TomlCodec"]

    HOST -->|"spawns subprocess (tool.json gui)"| M1
    HOST <-->|"spawns subprocess (--stdio NDJSON)"| M2
    M1 --> M5
    M1 --> M4
    M2 --> M5
    M5 --> M3
    M5 --> M4
    M5 --> M6
    M4 --> M3
    M4 --> LEAF
    M6 --> LEAF
    M3 --> LEAF
```

---

## 2. 컴포넌트 및 배포 아키텍처

```mermaid
flowchart LR
    subgraph Host["beatoraja 0.9.0 Host (Zero Plugin Coupling, Zero Host Edits)"]
        TR["ToolRegistry (tools/*/tool.json)"]
        ETM["ExternalToolManager (launchGui / start)"]
        ETV["ExternalToolsView (Open settings / Test)"]
        SDS["SongDownloadService (Protocol v1 JSON-RPC Client)"]
        SDB["SQLiteSongDatabaseAccessor (songdata.db)"]
    end

    subgraph GuiProc["Subprocess 1: chickpkg.Main --gui (JavaFX 17 Modena)"]
        UI["ChickPkgGui + PublishBanner (4 Cards + DebugLog/Close Footer)"]
    end

    subgraph RpcProc["Subprocess 2: chickpkg.Main --stdio (Headless NDJSON)"]
        STDIO["StdioDaemon (Protocol v1: download worker + maintenance worker + control pool)"]
    end

    subgraph Core["Shared Core inside chick-pkg.jar (Java 17 + Gson 2.15.0 + TomlJ 2.2.0, no other runtime deps)"]
        SVC["PackageService (Indexed Sync, verifyOffline, Source Conversion, Snapshot Reconcile, UnpinScope, Remove/releasePins, MFS Detach, Journal Quarantine, Key Gate)"]
        CDS["ChartDownloadService (4-step download, chart.resolve, StagingVerifier, appendIpfs)"]
        IDX["PackageIndexStore + ChickPkgIndex (indexes/, signatures/, cache/)"]
        PUB["PackagePublisher (Meta, Sign, Upload, MFS, IPNS, publishIpnsOnly)"]
        PIN["PinOwnership (Shared-CID Pins, CID-Guarded MFS)"]
        WAL["WalUpdater (4-Stage Local WAL v3, PARTIAL_APPLY, ROLLED_BACK, Junction-Safe deleteTree)"]
        CRYPTO["ChickPkgKeyStore + PublisherIdentityStore + PackageSigner (2-Tier Ed25519)"]
        KUBO_C["KuboClient + MultipartDirectoryStream (POST /api/v0/*)"]
        UTIL["AtomicFiles + DebugLog"]
    end

    subgraph Storage["Local Filesystem (Shared Data Dir + L1 locks/ipns-id.lock → L0 chick-pkg.lock)"]
        DATA["tools/chick-pkg/data/ (config.toml, state.json v2, tx.journal v3, keys/<keyId>.meta.json + .json, indexes/<id>.json, signatures/<id>.json, cache/<id>.json, locks/, debug.log, debug.log.lock)"]
        GAME["<gameRoot>/ipfs/<pack>/ (Songs, Charts, Stagefiles, Optional Video BGA)"]
    end

    subgraph IPFS["IPFS Network (Kubo v0.42+ / v0.43+)"]
        LOCAL["Local Kubo RPC (127.0.0.1 via $IPFS_PATH/api or ~/.ipfs/api)"]
        REMOTE["Remote Kubo RPC (LAN HTTP / Authenticated HTTPS)"]
        SWARM["P2P Bitswap Swarm"]
    end

    TR --> ETV
    ETV -->|"Open settings"| ETM
    ETM -->|"ProcessBuilder (cwd=tools/chick-pkg)"| UI
    TR --> SDS
    SDS <-->|"NDJSON (download, library/added)"| STDIO
    SDS -->|"re-verifies chart hash"| SDB

    UI --> SVC
    UI --> PUB
    UI --> CRYPTO
    STDIO --> SVC
    STDIO --> CDS
    SVC --> CDS
    SVC --> IDX
    CDS --> IDX
    IDX --> DATA
    SVC --> WAL
    SVC --> PIN
    PUB --> PIN
    WAL --> PIN
    WAL --> GAME
    CDS --> WAL
    SVC --> KUBO_C
    PUB --> KUBO_C
    PIN --> KUBO_C
    SVC --> DATA
    PUB --> DATA
    CRYPTO --> UTIL
    UTIL --> DATA

    KUBO_C -->|"blank rpc_url (loopback auto-detect)"| LOCAL
    KUBO_C -->|"explicit rpc_url (key-import: loopback or HTTPS+Bearer)"| REMOTE
    LOCAL <--> SWARM
    REMOTE <--> SWARM
```

---

## 3. 핵심 도메인 클래스 다이어그램

```mermaid
classDiagram
    class Main {
        +main(args) void
        -runCli(...) void
        -inferGameBaseDir() Path
    }

    class ChickPkgGui {
        -ExecutorService worker
        -CancellationToken running
        -PublishBanner publishBanner
        +launch(dataDir, gameRoot)$ void
        +createWindowRoot(dataDir, gameRoot, locale) Parent
        +dispose() void
        -checkKubo() void
        -syncNow() void
        -runPublish(...) void
        -retryIpnsOnly() void
    }

    class PublishBanner {
        +node() Node
        +busyManagedButtons() List~Control~
        +showProgress(text, value) void
        +markCancelling(text) void
        +showOutcome(text, retryIpns, hasCid, retry) void
        +hide() void
    }

    class StdioDaemon {
        -PackageService service
        -ExecutorService downloadWorker
        -ExecutorService maintenanceWorker
        +run() void
        -handleInitialize(id, params) void
        -handleDownload(id, params) void
        -handleControl(id, method, params) void
        -handleShutdown(id) void
    }

    class PackageService {
        -Path dataDir
        -Path gameBaseDir
        +openKubo(cfg) KuboClient
        +syncSubscriptions(id, cancel, progress) List~SyncSummary~
        +reconcile(overrideCfg, id, verifyHashes, cancel) ReconcileReport
        +unpinTarget(id, scope) UnpinResult
        +removeSubscription(id, allowOffline, expectedDir, releasePins) RemoveResult
        +detachMfsDrift(id, published) void
        +quarantineCorruptJournal(dataDir)$ Path
        +unpinRawCid(cid) void
        +acknowledgePeer(expectedPeerId) String
        +importKeyToKubo(key, approval) boolean
        +downloadByRequest(...) DownloadOutcome
        +verifyOffline(id, mode) OfflineVerifyResult
        +convertSubscriptionSource(id, source, kind, mode, confirm) void
    }

    class ChartDownloadService {
        ~downloadByRequest(...) DownloadOutcome
        +readOnly(dataDir, gameBaseDir)$ ChartDownloadService
        +resolveReadOnly(sha256, md5, includeParent) Resolution
        -resolveChartSource(...) IndexMatch
        -installSong(...) DownloadOutcome
        -stageAndCommitAppendIpfs(...) List~Path~
    }

    class ChickPkgIndex {
        +int schemaVersion
        +String id
        +String version
        +List~ChartEntry~ charts
        +List~FileEntry~ files
        +parse(json)$ ChickPkgIndex
        +fromScan(scan, dir)$ ChickPkgIndex
        +toManifestFiles() Map
    }

    class PackageIndexStore {
        +saveVerifiedGeneration(dataDir, stored, rawSig)$ void
        +loadIndex(dataDir, id)$ Optional~StoredIndex~
        +loadSignature(dataDir, id)$ Optional~String~
        +markStale(dataDir, id)$ void
        +deletePackageArtifacts(dataDir, id)$ void
        +loadStatCache(...)$ Map~String,CachedStat~
        +saveStatCache(dataDir, id, cache)$ void
        +invalidateStatCache(dataDir, id)$ void
    }

    class PackagePublisher {
        +readMetadata(dir) Map
        +writeMetadataToml(...) Path
        +publish(..., approval, cancel, log, progress, allowRepublishOverwrite) PublishResult
        +publishIpnsOnly(..., approval, cancel, log) String
    }

    class PackageSigner {
        +signLocalPackage(dir, dataDir, key, minPreviousSignedAt, delegatedIpns) SignedEnvelope
        +canReuseExistingSignature(dir, scan, key, delegatedIpns) SignedEnvelope
        +verifyLocalPackage(dir, trusted, expectedDelegatedIpns) VerificationResult
        +verifyEnvelope(env, id, version, scope, digest, subs, trusted, expectedDelegatedIpns) VerificationResult
        +evaluateAuthoringState(dir) AuthoringState
    }

    class PublisherIdentityStore {
        <<interface>>
        +listProfiles() List~PublisherProfileMeta~
        +createProfile(displayName, scope, boundPackageId) PublisherProfileMeta
        +renameProfile(keyId, newDisplayName) PublisherProfileMeta
        +deleteProfile(keyId) void
        +openSigner(keyId) PublisherSigner
        +bindPackageId(keyId, packageId) PublisherProfileMeta
        +exportPackageKeyPkcs8Pem(keyId) String
    }

    class PublisherProfileMeta {
        +String keyId
        +String displayName
        +String kuboKeyName
        +KeyScope keyScope
        +String ipnsId
        +String boundPackageId
        +SyncState syncState
    }

    class PublisherSigner {
        <<interface>>
        +meta() PublisherProfileMeta
        +sign(canonicalPayload) byte[]
    }

    class KeySyncBackend {
        <<interface>>
        +pullVaultBlob() Optional~VaultBlob~
        +pushVaultBlob(blob, expectedEtag) String
    }

    class ChickPkgKeyStore {
        +generateKey(dataDir, displayName, scope, boundPackageId) KeyRecord
        +listProfiles(dataDir) List~PublisherProfileMeta~
        +loadProfileMeta(dataDir, keyRef) PublisherProfileMeta
        +loadKey(dataDir, keyRef) KeyRecord
        +renameProfile(dataDir, keyRef, newDisplayName) PublisherProfileMeta
        +deleteProfile(dataDir, keyRef) void
        +exportRecoveryCode(dataDir, keyRef, passphrase) String
        +importRecoveryCode(dataDir, code, passphrase) PublisherProfileMeta
        +verifyKeyPair(key) void
        +bindPackageId(dataDir, keyRef, packageId) KeyRecord
        +toPkcs8Pem(rec) String
    }

    class BgaClassifier {
        +scanLocalPackage(root, dataDir) ClassifiedPackage
        ~classify(meta, paths, ...) ClassifiedPackage
    }

    class GlobMatcher {
        ~compile(field, patterns) List~GlobMatcher~
        ~matches(path) boolean
    }

    class PinOwnership {
        ~safeMfsLink(kubo, path, expectedPrev, newCid) boolean
        ~safeMfsRemove(kubo, path, expectedCid) boolean
        ~packagePins(state, peerId, record) PeerPinRecord
        ~replacePins(kubo, state, peerId, owner, pins, root, direct, ...) void
        ~removeLink(kubo, state, peerId, owner, pins) boolean
        ~reconcilePins(kubo, state, record, root, direct, cancel, warnings) void
    }

    class WalUpdater {
        +recoverIfNeeded() boolean
        +apply(state, rec, cid, manifest, plan, seeding, includeBga, cancel, progress, verifier) ApplyResult
        ~applyPartial(state, rec, cid, subset, plan, includeBga, cancel, progress, verifier) ApplyResult
        +nextOrigPath(pkgDir, target, reserved) Path
        +deleteTree(dir) void
    }

    class ChickPkgConfig {
        +String kuboEndpoint
        +String authTokenEnv
        +Seeding seeding
        +boolean debugLog
        +List~Subscription~ subscriptions
        +load(dataDir) ChickPkgConfig
        +update(dataDir, edit) ChickPkgConfig
    }

    class State {
        +int loadedSchemaVersion
        +String lastActivePeerId
        +String keyExportPendingPeerId
        +Map~String,PackageRecord~ packages
        +Map~String,PublishedRecord~ published
        +Map~String,PeerKuboState~ kuboPeers
        +Map~String,LegacyPinRecord~ legacyUnattributed
        +isCidPinnedByOther(peerId, excludeOwner, cid) boolean
        +isMfsPathUsedByOther(peerId, excludeOwner, mfsPath) boolean
    }

    class PackageRecord {
        +String installedScope
        +String resolvedCid
        +long resolvedAtEpochMs
        +boolean stale
        +String pendingIndexCid
        -Map~String,Object~ extraFields
    }

    class AtomicFiles {
        +acquireDataLock(dataDir, maxWaitMs, cancelled)$ Closeable
        +acquireIpnsLock(dataDir, ipnsId, cancelled)$ Closeable
        +acquireLock(file, maxWaitMs, stepMs, cancelled)$ Closeable
    }

    class KuboClient {
        +version() VersionInfo
        +tryPeerId() Optional~String~
        +healthCheck() Map~String,Object~
        +resolveName(name) String
        +listDir(cid, resolveType) List~LsLink~
        +catToFile(...) CatResult
        +addDirectory(..., uploadProgress) String
        +addDirectoryMeasured(..., pin, ..., uploadProgress) DirectoryUpload
        +namePublish(cid, keyName, lifetime, cancel) String
        +findMissingPins(targets, recursiveOnly, cancel) Set~String~
        +pinType(cidOrPath) PinKind
        +pinAddResolved(cidOrPath, recursive, cancel) List~String~
        +filesStat(path) Optional~String~
        +filesRmIfMatches(path, expectedCid) boolean
        +mfsLinkPathChecked(path, cid, existing) String
    }

    Main --> ChickPkgGui : --gui
    Main --> StdioDaemon : --stdio
    Main --> PackageService : --cli
    ChickPkgGui --> PublishBanner
    ChickPkgGui --> PackageService
    ChickPkgGui --> PackagePublisher
    StdioDaemon --> PackageService
    PackageService --> ChartDownloadService
    PackageService --> PackageIndexStore
    ChartDownloadService --> PackageIndexStore
    PackageIndexStore --> ChickPkgIndex
    StdioDaemon --> ChartDownloadService
    PackagePublisher --> ChickPkgIndex
    PackageService --> ChickPkgConfig
    PackageService --> State
    State --> PackageRecord
    PackageService --> WalUpdater
    PackageService --> PinOwnership
    PackageService --> KuboClient
    ChartDownloadService --> WalUpdater
    PackagePublisher --> PinOwnership
    PackagePublisher --> AtomicFiles
    PackageService --> AtomicFiles
    PackagePublisher --> KuboClient
    PackagePublisher --> PackageSigner
    PackagePublisher --> BgaClassifier
    PublisherIdentityStore <|.. ChickPkgKeyStore
    PublisherIdentityStore ..> PublisherProfileMeta
    PublisherIdentityStore ..> PublisherSigner
    PackageSigner --> ChickPkgKeyStore
    PackageSigner --> BgaClassifier
    BgaClassifier --> GlobMatcher
    WalUpdater --> PinOwnership
    WalUpdater --> KuboClient
    PinOwnership --> KuboClient
```

---

## 4. 주요 런타임 시퀀스

### 4.1 독립 GUI 실행, 무통신 열기, 일시 프로브 및 정상 종료

```mermaid
sequenceDiagram
    actor User
    participant Host as beatoraja Launcher
    participant Gui as ChickPkgGui (--gui process)
    participant Worker as GUI Worker (1 Daemon Thread)
    participant Svc as PackageService
    participant Kubo as Kubo RPC

    User->>Host: External Tools -> Open settings
    Host->>Gui: ProcessBuilder(${java}, -cp, lib/*, chickpkg.Main, --gui) [cwd=tools/chick-pkg]
    Gui->>Worker: read config, state and key profiles (legacy detection reads unpaired JSON)
    Note over Gui,Worker: Pending journal shows a recovery banner. Opening does not run recovery.
    Note over Gui,Kubo: Zero Kubo RPC on open (badge = UNCHECKED)
    User->>Gui: Edit RPC URL and click "Check Kubo"
    Gui->>Worker: reconcile(transientCfg) — does NOT save unverified URL yet
    Worker->>Svc: reconcile(transientCfg, null, false, token)
    Svc->>Kubo: POST /api/v0/version, /diag/healthy, /id, /key/list, batched /pin/ls, /files/stat
    Kubo-->>Svc: Actual node/pin/MFS/key state
    alt Reachable (ONLINE or DEGRADED with version)
        Worker->>Svc: savePending(edit) + acknowledgePeer(peerId)
        Note over Svc: Persists keyExportPendingPeerId in state.json if PeerID changed
    else KUBO_OFFLINE
        Note over Gui: Existing saved config.toml remains untouched
    end
    Worker-->>Gui: Platform.runLater -> update badge & TreeView
    User->>Gui: Click "Close" or WM_CLOSE
    Gui->>Gui: confirmClose() (warns if busy or unapplied RPC edit)
    Gui->>Worker: onHidden -> dispose() -> cancel token + shutdownNow + await 1500ms (Platform.setImplicitExit)
```

### 4.2 게시, 단일 스트림 업로드, IPNS 전 MFS 커밋 및 부분 IPNS 복구

```mermaid
sequenceDiagram
    actor Author
    participant Gui as ChickPkgGui + PublishBanner
    participant Pub as PackagePublisher
    participant KS as ChickPkgKeyStore (<dataDir>/keys/)
    participant Signer as PackageSigner
    participant Pin as PinOwnership
    participant Kubo as Kubo Node

    Author->>Gui: Click "Publish" (Publisher key + Keep seeding/MFS + optional Pack IPNS key)
    opt publishIpns == true
        Gui->>Gui: probeForKeyExport() + confirmKeyExport() if remote / changed / pending / unknown peer
    end
    Gui->>Pub: publish(publisherKeyId, ipnsKeyId, ..., approval, token, progress)
    Pub->>KS: loadKey(publisherKey) + verifyKeyPair (offline publisher key only)
    opt publishIpns == true
        Pub->>KS: loadKey(ipnsKey) + verifyKeyPair (package-scope key only, 1:1 bound_package_id)
    end
    Pub->>Signer: scanLocalPackage + canReuseExistingSignature(delegatedIpns), else signLocalPackage(..., delegatedIpns)
    Note over Signer: chick-pkg-sig-v3 with delegated_ipns; signed_at = max(now, prev + 1); post-sign self-verification
    Pub->>Kubo: id (PeerID pre-check when seeding is kept, detects an unavailable peer before upload; no lock held)
    Pub->>Kubo: POST /api/v0/add (256 KiB single-stream MultipartDirectoryStream incl. chick-pkg-index.json + chick-pkg-sig.json, pin=false)
    Kubo-->>Pub: root CID + streamed per-file SHA-256 and sizes (UploadProgress updates PublishBanner every >=180ms)
    Pub->>Pub: write chick-pkg-index.json (derived from the scan) before signing
    Pub->>Pub: compare streamed hashes with the signed index, chick-pkg-index.json bytes and chick-pkg-sig.json bytes (abort before any commit)
    Note over Pub,Pin: Phase 1 commit, one L0 section (2 s backoff, not held during the upload): republish guard, then pin/add + release old pin + MFS link + state.json commit
    Pub->>Pin: replacePins + safeMfsLink(/chick-pkg/pub/<id>) [files/stat + filesRmIfMatches guard, and after a failed replacement files/stat decides whether the old link is restored]
    Pub->>Pub: Persist state.json v2 (published.<id> with keyId, signerIpnsId, ipnsKeyId, ipnsKeyName, ipnsId, publishedFilesDigest, signedAtEpochMs, cidProfile; ipnsPublished=false) BEFORE IPNS, then report CID_COMMITTED
    opt publishIpns == true
        Note over Pub,Kubo: Phase 2: take L1 (per package IPNS ID, cancellable), re-check the current CID in a short L0 section, then work OUTSIDE L0
        Pub->>Kubo: key/list -> (if absent: verifyKeyExportTarget + key/import package key ONLY) -> name/publish (up to 5 min)
        Kubo-->>Pub: Name (must equal package ipns_id) and Value (must equal /ipfs/cid)
        alt IPNS succeeds
            Pub->>Pub: short L0 section: ipnsPublished=true only if the stored CID is still this CID (else IPNS_STALE warning and the newer record stays pending), then clear keyExportPendingPeerId
            Pub-->>Gui: PublishResult (ipnsPublished=true)
        else IPNS fails or cancelled
            Pub-->>Gui: PartialPublishException (reason CANCELLED / REMOTE_OUTCOME_UNKNOWN / FAILED; preserves uploaded CID & MFS)
            Gui-->>Author: PublishBanner shows "Retry IPNS only" -> PackagePublisher.publishIpnsOnly(ipnsKeyId)
        end
    end
```

### 4.3 인덱스 구독 동기화 (`RESOLVING` 후 `STAGING`)

```mermaid
sequenceDiagram
    participant Svc as PackageService
    participant Kubo as Kubo RPC
    participant Store as PackageIndexStore
    participant Diff as ThreeWayDiff
    participant Wal as WalUpdater

    Note over Svc: source_kind (snapshot or subscription) must match the address
    Svc->>Kubo: name/resolve (subscription) or literal CID (snapshot)
    alt resolution or root listing unreachable and a recorded generation exists
        Svc->>Store: markStale(id)
        Svc-->>Svc: keep recorded CID, record.stale = true, upToDate = true + warning
    else reachable
        Note over Svc,Kubo: RESOLVING reads only 3 small files
        Svc->>Kubo: cat chick-pkg-index.json, chick-pkg.toml, chick-pkg-sig.json (16 MiB cap each)
        Svc->>Svc: ChickPkgIndex.parse, bind TOML, rebuild files_digest, verify Ed25519 signature and trust rules
        alt mode = index_only
            Svc->>Store: saveVerifiedGeneration (signature first, index last)
            Svc->>Svc: pendingIndexCid = resolvedCid, no installed file, pin or MFS change
        else mode = full_install
            Svc->>Store: loadStatCache (only if same CID, digest and ipfs_root)
            Svc->>Diff: compute(H1, H2, dir, includeBga, preserveOrig, hints)
            Note over Svc,Wal: STAGING fetches only changed files once, TOML reused from RESOLVING
            Svc->>Wal: apply(...), installedScope = FULL or NON_BGA
            Wal-->>Svc: COMMITTED (stat cache invalidated at start)
            Svc->>Store: saveVerifiedGeneration + saveStatCache
        end
    end
```

### 4.4 `download` 해석 순서 및 읽기 전용 `chart.resolve`

```mermaid
sequenceDiagram
    participant Host as Host
    participant Daemon as StdioDaemon
    participant Cds as ChartDownloadService
    participant Store as PackageIndexStore
    participant Wal as WalUpdater
    participant Kubo as Kubo RPC

    Host->>Daemon: chart.resolve {sha256 or md5, includeParent?}
    Daemon->>Cds: resolveReadOnly (control pool, 9 s deadline)
    Note over Cds: no chick-pkg.lock, no WAL recovery, no network, no writes
    Cds->>Store: read indexes/*.json (tx.journal checked before and after)
    Cds-->>Host: status local_hit / index_hit / not_found / stale_local, at most 32 candidates

    Host->>Daemon: download {sha256 or md5, hints}
    Daemon->>Cds: downloadByRequest (download worker, independent of the maintenance worker)
    Cds->>Cds: acquire data lock (25 ms polls up to 2,000 ms, else -32004 + fallbackUrl)
    Cds->>Cds: 1. local chartHashIndex, fresh hash verify (at most 16 MiB)
    Cds->>Cds: 2. resolveChartSource over indexes (signed, then config order, then ID)
    alt a stored index lists the chart
        Cds->>Kubo: fetch only the chart's song unit
        Cds->>Wal: applyPartial + StagingVerifier (requested hash must match)
        opt seeding = installed_only
            Wal->>Kubo: add song file pins, retain earlier generations (no MFS)
        end
        Wal-->>Cds: PARTIAL_APPLY committed (no library/added)
    else no stored index entry
        Cds->>Cds: 3. legacy hints.ipfs / hints.appendIpfs
        Cds-->>Host: 4. -32001 + fallbackUrl when nothing matches
    end
    Cds-->>Host: result.files (absolute paths)
```

### 4.5 운영자 작업, 워커 레인 및 스냅샷 대조

```mermaid
sequenceDiagram
    participant Host as Host
    participant Daemon as StdioDaemon
    participant MW as Maintenance worker
    participant DW as Download worker
    participant Svc as PackageService
    participant Kubo as Kubo RPC

    Note over Host,Kubo: pack.syncNow holds L0 across its transfer, so it runs on DW in arrival order with download
    Host->>Daemon: pack.reconcile
    Daemon-->>Host: accepted, jobId, jobState ACCEPTED
    Daemon->>MW: job (one at a time, FIFO)
    MW->>Svc: reconcile(...)
    Svc->>Svc: short L0 section loads a state.json snapshot, then releases L0
    Svc->>Kubo: version, id, key/list, batched pin/ls, files/stat (no lock held)
    Host->>Daemon: download {sha256 or md5, hints}
    Daemon->>DW: queue downloadByRequest (separate FIFO, shared L0)
    DW-->>Host: result.files
    Svc->>Svc: short L0 section (2 s backoff) merges lastReconciledEpochMs and a blank lastActivePeerId
    Svc->>Svc: entries changed since the snapshot get the RECHECK drift, IPNS_PENDING marks unpublished CIDs
    MW-->>Host: chickpkg/jobStatus SUCCEEDED with the ReconcileReport
    Note over Host,Kubo: unpin uses the maintenance queue too. Its Kubo ownership changes can hold L0 and delay downloads.
```

---

## 5. 상태 모델 및 직교 3평면 대조

### 5.1 직교 대조 평면

```mermaid
flowchart LR
    subgraph Local["Local Plane (state.json SoT)"]
        L1["PackageLifecycle<br/>UNINSTALLED..INSTALLED / CLEANUP_PENDING / RECOVERY_PENDING"]
        L2["Local File Check<br/>OK / DRIFT (size check; SHA-256 when verifyHashes=true)"]
    end

    subgraph Node["Kubo Node Plane (NodeReconcileState)"]
        N0["UNCHECKED (on open / config change)"] --> N1["CHECKING"]
        N1 --> N2["ONLINE"]
        N1 --> N3["DEGRADED (partial probe failure)"]
        N1 --> N4["KUBO_OFFLINE"]
    end

    subgraph Drift["Drift Plane (Non-Masking EnumSet)"]
        D1["DRIFT_PIN"]
        D2["DRIFT_MFS"]
        D3["DRIFT_KEY"]
        D4["KEY_MISMATCH"]
        D5["PEER_CHANGED"]
        D6["IPNS_PENDING (delegated IPNS CID not yet published: !ipnsPublished && !ipnsId.isBlank())"]
        D7["RECHECK (entry changed during the lock-free audit)"]
    end
```

### 5.1b 발행자 2축 상태 (제작 × 게시)

로컬 제작 상태(파일 및 `chick-pkg-sig.json`에서 파생)와 게시 상태(저장된 `PublishedRecord`에서 파생)는 서로 독립적입니다. 마지막 업로드가 `PUBLISHED_IPNS` 상태인 동안 로컬에서는 패키지가 `DIRTY` 상태일 수 있습니다. 제외 규칙으로 제외된 파일은 절대 `DIRTY`를 유발하지 않습니다.

```mermaid
stateDiagram-v2
    state "Axis 1: local AuthoringState (files_digest vs signature)" as Local {
        [*] --> DRAFT : no chick-pkg.toml
        DRAFT --> INDEXED : chick-pkg.toml created
        INDEXED --> SIGNED : sign
        SIGNED --> DIRTY : indexed file / metadata changed
        SIGNED --> INVALID : signature corrupt, key or scope mismatch
        DIRTY --> SIGNED : re-sign
        INVALID --> SIGNED : re-sign
    }
    state "Axis 2: PublishState (PublishedRecord)" as Remote {
        [*] --> UNPUBLISHED
        UNPUBLISHED --> UPLOADING : publish()
        UPLOADING --> CID_COMMITTED : verified upload, pin + MFS + state.json commit
        CID_COMMITTED --> PUBLISHED_CID : IPNS not requested
        CID_COMMITTED --> PUBLISHED_IPNS : IPNS ok
        CID_COMMITTED --> PARTIAL_CID_ONLY : IPNS failed / cancelled / outcome unknown
        PARTIAL_CID_ONLY --> PUBLISHED_IPNS : publishIpnsOnly()
    }
```

`PartialPublishException.reason()`은 실패를 `PublishOutcomeReason` `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN`(IPNS 요청은 전송되었으나 응답 유실) 또는 `FAILED`로 매핑합니다.

### 5.2 패키지 수명 주기 및 4단계 로컬 WAL (`tx.journal` v3)

```mermaid
stateDiagram-v2
    [*] --> UNINSTALLED
    UNINSTALLED --> SYNCING : sync requested
    INSTALLED --> UPDATE_AVAILABLE : remote CID changed
    UPDATE_AVAILABLE --> SYNCING : sync requested
    SYNCING --> APPLYING : manifest & signature verified
    SYNCING --> INSTALLED : download/verify failed (local intact)
    SYNCING --> UNINSTALLED : initial sync failed
    APPLYING --> INSTALLED : WAL COMMITTED + cleanup ok
    APPLYING --> CLEANUP_PENDING : COMMITTED or ROLLED_BACK, cleanup pending
    APPLYING --> RECOVERY_PENDING : interrupted < COMMITTED
    CLEANUP_PENDING --> INSTALLED : next run cleanup ok
    RECOVERY_PENDING --> INSTALLED : rollback restores previous record (or removes initial record)
    INSTALLED --> DISABLED : disabled
    DISABLED --> INSTALLED : re-enabled
```

- **WAL 충돌 멱등성:** `STAGING` / `BACKUP_OLD` / `MOVED_NEW` 복구 시 `WalUpdater.recoverIfNeeded()`는 먼저 모든 백업 및 생성 경로를 검증하고 파일과 이전 `PackageRecord`를 복원한 뒤, 내구성 있는 `Stage.ROLLED_BACK`을 `tx.journal`에 영속화하고 나서야 `.staging-<name>`과 `tx.journal`을 삭제합니다. 정리 도중 충돌이 발생해도 `ROLLED_BACK`으로 깔끔하게 재개됩니다. Kubo 핀 및 MFS 호출은 `COMMITTED`보다 선행합니다. 로컬 복구는 원격 효과를 되돌릴 수 없으며 `reconcile`은 드리프트를 복구하지 않고 보고합니다.
- **저널 검증 및 격리:** 상태 로드와 `recoverIfNeeded()`는 단일 검증기(`schemaVersion` 존재 및 `2` 또는 `3`, 알려진 `stage`)를 공유하며 fail-closed로 동작합니다. `PackageService.quarantineCorruptJournal`(`--cli journal-quarantine`)만이 탈출 경로입니다. `L0` 아래에서 검증에 실패한 저널을 `tx.journal.corrupt-<epochMs>`로 이름 변경하며 유효한 저널은 거부합니다.
- **Junction 안전성:** `WalUpdater.deleteTree`는 `Files.walkFileTree`(`NOFOLLOW_LINKS`)를 사용하고 방문하는 모든 디렉터리에서 `PathSafety.rejectSymlinkOrReparsePoint`를 호출하므로 중첩된 NTFS junction이 패키지 폴더 외부의 파일을 삭제할 수 없습니다.

### 5.3 파일 3-Way 추적

```mermaid
stateDiagram-v2
    [*] --> MANAGED : matches manifest SHA-256
    [*] --> EXCLUDED_BY_POLICY : video BGA skipped (include_bga=false)
    [*] --> UNTRACKED : local file absent from manifest

    MANAGED --> MODIFIED_BY_USER : local SHA-256 differs
    MANAGED --> EXCLUDED_BY_POLICY : BGA toggled OFF (unmodified removed)
    MANAGED --> USER_DELETED : deleted by user

    EXCLUDED_BY_POLICY --> MANAGED : BGA toggled ON (re-downloaded)
    MODIFIED_BY_USER --> MANAGED : updated after non-colliding .orig backup (preserve_orig=true)
    USER_DELETED --> USER_DELETED : excluded BGA stays deleted
    UNTRACKED --> UNTRACKED : preserved unless colliding with incoming path
```

### 5.4 구독 모드, 소스 종류 및 설치 범위

```mermaid
stateDiagram-v2
    [*] --> Resolved: RESOLVING (index + TOML + signature verified, resolvedCid recorded)
    Resolved --> IndexOnly: mode = index_only (pendingIndexCid set, files untouched)
    Resolved --> Installing: mode = full_install (STAGING fetches changed files once)
    Installing --> Full: installedScope FULL (include_bga = true)
    Installing --> NonBga: installedScope NON_BGA (include_bga = false)
    [*] --> Partial: download song-unit PARTIAL_APPLY (installedScope PARTIAL)
    Partial --> Full: later full sync
    Partial --> NonBga: later full sync
    Full --> IndexOnly: mode switched, local files kept
    NonBga --> IndexOnly: mode switched, local files kept
    Full --> Stale: resolution failed offline (stale = true, CID kept)
    NonBga --> Stale: resolution failed offline
    IndexOnly --> Stale: resolution failed offline
    Stale --> Resolved: next successful sync clears stale
```

- **소스 종류 (`source_kind`):** `snapshot`(리터럴 CID, 서명 선택, CID 간 신뢰 이력 없음)과 `subscription`(IPNS 또는 DNSLink, 인덱스 릴리스 서명 필수, TOFU 및 롤백 규칙 적용)은 암묵적으로 전환되지 않습니다. `convertSubscriptionSource`는 종류나 서명자 변경 시 확인을 요구한 뒤 설치된 파일과 핀은 유지하면서 저장된 인덱스·서명·stat 캐시를 삭제합니다.
- **범위별 시딩 (`index_only` × `PARTIAL`):** `index_only` 동기화는 모든 `seeding` 값에서 핀 0개, MFS 링크 0개를 생성하며 `full_install` → `index_only` 전환은 명시적 unpin 또는 제거 전까지 기존 핀과 MFS를 유지합니다. `installed_only`에서의 `PARTIAL` 곡 설치는 세대에 걸쳐 누적되는 직접 `<cid>/<path>` 핀을 추가하며(MFS 0개), `none`에서는 추가하지 않고, `full_pack`에서는 경고와 함께 시딩을 건너뜁니다. `lifecycleOf`는 소스 CID가 `resolvedCid`와 같을 때 `PARTIAL` 레코드에 `UPDATE_AVAILABLE`을 보고하지 않으며 `ReconcileReport`는 `installedScope`(`NONE`, `PARTIAL`, `FULL`)를 노출합니다.
- **오프라인 자체 검증 (`verifyOffline`, `--cli verify-offline`):** 1단계는 저장된 인덱스/서명 쌍, 서명자 및 기록된 신뢰를 검사합니다(세대 쌍 불일치는 `INCOMPLETE`). 2단계는 stat 캐시 없이 `FULL`, `NON_BGA` 또는 `INSTALLED_ONLY` 범위에서 설치된 파일을 해싱하여 `PASS`, `DRIFT`, `INCOMPLETE` 또는 `FAIL`로 종료합니다.

함께 보기: [개요 및 설정](README.md), [호스트 프로토콜 v1, 설정, 상태 및 CLI](protocol.md), [패키지 포맷](package-format.md), [게시 및 서명 가이드](publishing.md), [레거시 난이도표 IPFS 규칙](legacy-table-ipfs.md).
