# chick-pkg Architecture & UML Design Reference

This document describes the modular architecture of `chick-pkg` under beatoraja 0.9.0's process-isolated external tool model (zero host Java class contracts, separate `--stdio` RPC daemon and `--gui` JavaFX 17 settings window), its PeerID-scoped state model (`state.json` v2), its shared-CID pin & MFS ownership guards (`PinOwnership`), its local 4-stage WAL (`WalUpdater`), and its 3-plane orthogonal reconciliation engine.

---

## 1. Module Map & Enforced Layer Boundaries

`chick-pkg` is a Java 17 standalone plugin (bundling only two runtime JARs — `gson-2.15.0` under Apache-2.0 and `tomlj-2.2.0` under Apache-2.0 with a shaded BSD-3-Clause ANTLR 4 runtime — with zero transitive runtime JARs, and zero `bms/player/beatoraja/` class references, enforced by `verifyJarExcludesHostApi`, `verifyDistZip`, and `verifyArchitectureBoundaries`) organized into **6 cohesive modules + zero-domain Leaf utilities (32 Java files)**:

| Layer / Module | Package / Classes | Responsibility | Enforced Boundary |
| --- | --- | --- | --- |
| **Leaf Utilities (0 domain deps)** | `chickpkg.util` (`AtomicFiles`, `DebugLog`), `chickpkg.json.JsonCodec`, `chickpkg.toml.TomlCodec`, `chickpkg.ipfs.PathSafety` | Forced temporary writes and per-file replacement (atomic where supported) & NTFS backoff retries, the lock hierarchy `L1 (IPNS or WAL) -> L0 (DATA)` (`locks/ipns-<id>.lock` or `locks/wal.lock` acquired before `chick-pkg.lock`, never both `L1` locks at once, 25 ms / 2 s backoff, `IllegalStateException` on `L0` → `L1`), opt-in 2 MiB rotating redacted `debug.log` (`[<mode>:<pid> <job=…|dl=…>]`, separate `debug.log.lock` for multi-process rotation, Unicode line-separator and query-token redaction), encapsulated Gson (`Strictness.STRICT`) & TomlJ (lossless layout/comment-preserving) codecs, containment & filename guards. | `util`, `json`, `toml` cannot import any other `chickpkg.*` package; `com.google.gson.*` is confined to `chickpkg.json` and `org.tomlj.*` to `chickpkg.toml` (`verifyArchitectureBoundaries`). |
| **M1. Standalone GUI (`--gui`)** | `chickpkg.ui` (`ChickPkgGui`, `PublishBanner`, `PackageTreeRow`, `PanelText`) | Dependency-free JavaFX 17 Modena 4-card window (`tool.json` `"gui"`): Connection & Storage, Subscriptions/CIDs `TreeView`, Policy, collapsed Publish (with scrollable multi-job `PublishBanner` above Step 1, `absorb_nested`, newline authors, unsaved-form guard, 2-tier **Publisher key** + conditional **Pack IPNS key** selectors, **Manage keys...** dialog with Rename/Delete/Recovery export & import (listing uses sidecars for paired keys and reads single-file legacy records), endpoint+PeerID export snapshot), and 2-row footer (wrapping variable-height status row + priority `Debug log`/`Close` row). | Runs in its own JVM process; zero Kubo RPC on open; single serialized daemon worker; cannot import `chickpkg.rpc`. |
| **M2. Protocol & CLI Entrypoint** | `chickpkg.Main`, `chickpkg.rpc.StdioDaemon` | Entrypoint for `--stdio` persistent NDJSON JSON-RPC 2.0 daemon (`download`, `library/added`, control RPCs), `--gui` standalone window, and `--cli` one-shot JSON scripting commands (including 2-tier key lifecycle commands `key-gen`, `key-list`, `key-rename`, `key-delete`, `key-export-recovery`, `key-import-recovery`, `key-import-kubo`, and operator commands `remove [--keep-pins]`, `mfs-detach`, `journal-quarantine`, `diag-export`). `StdioDaemon` serializes the WAL-lock transfer writers (`download`, `pack.syncNow`) on a dedicated download worker, runs maintenance jobs (`pack.reconcile`, `ipfs.pinControl` `pin`/`unpin`) on a separate maintenance worker, and read-only controls on a 2-thread pool. | `stdout` strictly NDJSON/JSON; logs strictly on `stderr` (or opt-in `debug.log`). `chickpkg.rpc` cannot import `javafx.*` or `chickpkg.ui`. |
| **M3. Metadata & Classifier** | `chickpkg.pkg` (`ChickPkgToml`, `ChickPkgIndex`, `BgaClassifier`, `GlobMatcher`, `ThreeWayDiff`) | `./chick-pkg.toml` fail-closed typed TOML 1.0.0 parsing (unknown keys rejected outside `[etc.*]`, single `<year>-<month>-<day>[-<tag>]` version grammar), OS-independent `GlobMatcher` (`/` separator, case-insensitive, `\` escapes, `**` segments) shared by `[ignore].patterns`, `[bga].include`/`exclude` and `[preserve].paths`, leaf chart reverse-tracing for BGA ownership at any depth, video BGA detection with author overrides for non-video files, 2-tier ignores, reserved-metadata-path guards (`PathSafety.isReservedMetadataPath` rejects every case variant of root `chick-pkg.toml` and `chick-pkg-index.json` and of the retired names `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json` and `chick-pkg.manifest.json` as payload) and data-directory overlap guards, the derived package index `chick-pkg-index.json` (`ChickPkgIndex`, `schemaVersion: 1`; `files[]`, `toml` descriptor, `charts[]` matched 1:1 with the chart files, and the embedded `signature`), 3-way SHA-256 diff planning with an optional stat-cache hint. | Pure classification, index parsing and diff planning with no Kubo RPC mutations. |
| **M4. Identity & Trust** | `chickpkg.crypto` (`ChickPkgKeyStore`, `PackageSigner`, `PublisherKeyCodec`, `PublisherProfileMeta`, `PublisherSigner`, `PublisherIdentityStore`, `KeySyncBackend`) | 2-tier TUF-lite portable keystore (`<dataDir>/keys/<keyId>.meta.json` public metadata checked against the secret at load + `<keyId>.json` secret record with best-effort POSIX `0600` / Windows owner-only ACL hardening; offline `publisher` keys never exported to Kubo; optional online `package` keys bound 1:1 via `bound_package_id` and never signing packages; `chickpkg-key-v1:` PBKDF2-HMAC-SHA256 + AES-256-GCM recovery codes; reserved `KeySyncBackend` slot), `k51...` CIDv1 derivation, the `signature` object embedded in `chick-pkg-index.json` (`chick-pkg-sig-v4` payload with unconditional frames over `files_digest` and `charts_digest`; `files_digest` excludes `chick-pkg-index.json`; signature reuse, monotonic `signed_at`, post-sign self-verification), `AuthoringState` (`DRAFT`/`INDEXED`/`SIGNED`/`DIRTY`/`INVALID`), 2-layer delegated IPNS + TOFU verification, rollback & subpackage chain verification. | Clean public/secret boundary (`PublisherProfileMeta` / `PublisherSigner` / `PublisherIdentityStore`); uses `util.AtomicFiles` directly; forbidden from importing `ChickPkgConfig` (`verifyArchitectureBoundaries`). |
| **M5. Domain Core (State, WAL, Pin/MFS, Sync, Download, Publish)** | `chickpkg.pkg` (`ChickPkgConfig`, `PackageService`, `PackageIndexStore`, `ChartDownloadService`, `WalUpdater`, `PinOwnership`, `PackagePublisher`) | `config.toml` (`[ui] locale`, `[[subscriptions]]` `source_kind` = `snapshot`\|`subscription`, `mode` = `full_install`\|`index_only`) & `state.json` v2 (per-PeerID Kubo tracking, `OwnerKey`, `resolvedPins`, `installRoot`, `keyExportPendingPeerId`, `.v1.bak`, fail-closed `schemaVersion`, indexed-sync `PackageRecord` fields `installedScope`, `resolvedCid`, `resolvedAtEpochMs`, `stale`, `pendingIndexCid`, and 2-tier `PublishedRecord` fields `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, `ipnsId`), local 4-stage WAL + idempotent `ROLLED_BACK` recovery + `PARTIAL_APPLY` for song-unit installs + the `append` journal kind for legacy diffs (`WalUpdater`), remote Kubo pin/MFS guard (`PinOwnership`), indexed subscription sync (`RESOLVING` then `STAGING`), 2-layer `ipns://k51...` verification, offline fallback, `verifyOffline`, `reconcile` (Kubo key drift checks `package` keys only; `IPNS_PENDING` only when `!ipnsPublished && !ipnsId.isBlank()`) and explicit `convertSubscriptionSource` (`PackageService`), per-subscription artifacts `<dataDir>/indexes/<id>.json` (with the embedded signature) and the volatile stat cache `cache/<id>.json` (`PackageIndexStore`), the four-step on-demand `download`, lock-free read-only `chart.resolve` and append diffs (`ChartDownloadService`), and 2-tier signing/streaming upload/delegated IPNS publishing (`PackagePublisher`). Package, publication and peer records keep unknown fields across rewrites; file entries carry only explicit fields such as `sourceCid`. | Clean separation of local file WAL (`WalUpdater`) vs remote Kubo pins/MFS (`PinOwnership`) vs on-demand downloads (`ChartDownloadService`) vs per-subscription artifacts (`PackageIndexStore`). Verified indexes are never written inside `<ipfsRoot>/<name>/`. |
| **M6. IPFS / Kubo Transport** | `chickpkg.ipfs` (`KuboClient`, `MultipartDirectoryStream`, `PathSafety`) | POST-only Kubo HTTP RPC v0 client (loopback discovery, single-stream 256 KiB buffered `MultipartDirectoryStream` that records a per-file SHA-256 and size while uploading with `pin=false`, 64-arg batched `findMissingPins` and `pinType` (explicit pins only, `type=recursive` then `type=direct`), `pinAddResolved`, `filesStat`/`filesRmIfMatches`/`mfsLinkPathChecked`, `tryPeerId`, `namePublish` (verifies the returned `Name`/`Value`; a lost response is `RemoteOutcomeUnknownException`), idle watchdog, bulk log noise suppression). | `chickpkg.ipfs` may import only `chickpkg.json` and `chickpkg.util` (never higher layers). |

```mermaid
flowchart TB
    HOST["beatoraja 0.9.0 Host (Unmodified)<br/>ToolRegistry · ExternalToolManager · ExternalToolsView · SongDownloadService"]
    M1["M1. Standalone GUI (--gui)<br/>ChickPkgGui · PublishBanner · PackageTreeRow · PanelText"]
    M2["M2. Protocol & CLI (--stdio / --cli)<br/>Main · StdioDaemon"]
    M5["M5. Domain Core (pkg)<br/>PackageService · ChartDownloadService · PackagePublisher<br/>PackageIndexStore · WalUpdater · PinOwnership · ChickPkgConfig"]
    M3["M3. Metadata & Diff (pkg)<br/>ChickPkgToml · ChickPkgIndex · BgaClassifier · ThreeWayDiff"]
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

## 2. Component & Deployment Architecture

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
        IDX["PackageIndexStore + ChickPkgIndex (indexes/, cache/)"]
        PUB["PackagePublisher (Meta, Sign, Upload, MFS, IPNS, publishIpnsOnly)"]
        PIN["PinOwnership (Shared-CID Pins, CID-Guarded MFS)"]
        WAL["WalUpdater (4-Stage Local WAL v3, PARTIAL_APPLY, ROLLED_BACK, Junction-Safe deleteTree)"]
        CRYPTO["ChickPkgKeyStore + PublisherIdentityStore + PackageSigner (2-Tier Ed25519)"]
        KUBO_C["KuboClient + MultipartDirectoryStream (POST /api/v0/*)"]
        UTIL["AtomicFiles + DebugLog"]
    end

    subgraph Storage["Local Filesystem (Shared Data Dir + L1 locks/ipns-id.lock or locks/wal.lock → L0 chick-pkg.lock)"]
        DATA["tools/chick-pkg/data/ (config.toml, state.json v2, tx.journal v3, keys/<keyId>.meta.json + .json, indexes/<id>.json, cache/<id>.json, locks/, debug.log, debug.log.lock)"]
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

## 3. Core Domain Class Diagram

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
        +String packageKind
        +FileEntry toml
        +List~ChartEntry~ charts
        +List~FileEntry~ files
        +Signature signature
        +parse(json)$ ChickPkgIndex
        +fromScan(scan, dir)$ ChickPkgIndex
        +files() Map
    }

    class PackageIndexStore {
        +saveVerifiedGeneration(dataDir, stored)$ void
        +loadIndex(dataDir, id)$ Optional~StoredIndex~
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
        +verifyEnvelope(env, id, version, packageKind, scope, filesDigest, chartsDigest, sabun, subs, trusted, expectedDelegatedIpns) VerificationResult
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
        +apply(state, rec, cid, files, plan, seeding, includeBga, cancel, progress, verifier) ApplyResult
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

## 4. Key Runtime Sequences

### 4.1 Standalone GUI Launch, Zero-RPC Open, Transient Probe & Clean Exit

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

### 4.2 Publishing, Single-Stream Upload, MFS-Before-IPNS & Partial IPNS Recovery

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
        Pub->>KS: loadKey(ipnsKey) + verifyKeyPair + checkBinding (read-only, package-scope key, 1:1 bound_package_id)
    end
    Pub->>Signer: scanLocalPackage + canReuseExistingSignature(delegatedIpns), else signLocalPackage(..., delegatedIpns)
    Note over Signer: chick-pkg-sig-v4 over files_digest and charts_digest, signed_at = max(now, prev + 1)
    Signer->>Signer: write chick-pkg-index.json once with the embedded signature, re-read and self-verify
    opt publishIpns == true
        Pub->>KS: bindPackageId (short L0 section, only after self-verification)
    end
    Pub->>Kubo: id (PeerID pre-check when seeding is kept, detects an unavailable peer before upload; no lock held)
    Pub->>Kubo: POST /api/v0/add (256 KiB single-stream MultipartDirectoryStream incl. chick-pkg-index.json, pin=false, explicit unixfs-v1-2025 parameters)
    Kubo-->>Pub: root CID + streamed per-file SHA-256 and sizes (UploadProgress updates PublishBanner every >=180ms)
    Pub->>Pub: compare streamed hashes with the scanned files and the exact chick-pkg-index.json bytes (abort before any commit)
    Note over Pub,Pin: Phase 1 commit, one L0 section (2 s backoff, not held during the upload): republish guard, then pin/add + release old pin + MFS link + state.json commit
    Pub->>Pin: replacePins + safeMfsLink(/chick-pkg/pub/<id>) [files/stat + filesRmIfMatches guard, and after a failed replacement files/stat decides whether the old link is restored]
    Pub->>Pub: Persist state.json v2 (published.<id> with keyId, signerIpnsId, ipnsKeyId, ipnsKeyName, ipnsId, publishedFilesDigest, signedAtEpochMs, cidProfile, lastSignerIpnsId, lastPublishedIpnsId; ipnsPublished=false) BEFORE IPNS, then report CID_COMMITTED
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

### 4.3 Indexed Subscription Sync (RESOLVING, then STAGING)

```mermaid
sequenceDiagram
    participant Svc as PackageService
    participant Kubo as Kubo RPC
    participant Store as PackageIndexStore
    participant Diff as ThreeWayDiff
    participant Wal as WalUpdater

    Note over Svc: take L1 locks/wal.lock for the whole sync, then a short L0 section recovers the journal and loads a snapshot
    Note over Svc: source_kind (snapshot or subscription) must match the address
    Svc->>Kubo: name/resolve (subscription) or literal CID (snapshot)
    alt name/resolve (IPNS or DNSLink) fails and a recorded generation exists
        Svc->>Store: markStale(id)
        Svc-->>Svc: keep recorded CID, record.stale = true, resolvedAtEpochMs unchanged, upToDate = true + warning
    else root or metadata unreachable after resolution and a recorded generation exists
        Svc-->>Svc: keep recorded CID, stale unchanged, upToDate = true + warning
    else reachable
        Note over Svc,Kubo: RESOLVING reads only 2 small files
        Svc->>Kubo: cat chick-pkg-index.json, chick-pkg.toml (16 MiB cap each)
        Svc->>Svc: ChickPkgIndex.parse, bind TOML, rebuild files_digest and charts_digest, verify the embedded Ed25519 signature and trust rules
        alt mode = index_only
            Svc->>Store: saveVerifiedGeneration (one atomic index write)
            Svc->>Svc: pendingIndexCid = resolvedCid, no installed file, pin or MFS change
        else mode = full_install
            Svc->>Store: loadStatCache (only if same CID, digest and ipfs_root)
            Svc->>Diff: compute(H1, H2, dir, includeBga, preserveOrig, hints)
            Note over Svc,Wal: STAGING download and StagingVerifier run outside L0, changed files once, TOML reused from RESOLVING
            Svc->>Wal: apply(...), installedScope = FULL or NON_BGA
            Note over Wal: one L0 section: re-check, STAGING journal, BACKUP_OLD, MOVED_NEW, reconcilePins, state.save, COMMITTED
            Wal-->>Svc: COMMITTED (stat cache invalidated at start)
            Svc->>Store: saveVerifiedGeneration + saveStatCache
        end
    end
```

### 4.4 `download` Resolution Order and Read-Only `chart.resolve`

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
    Note over Cds: no lock, no WAL recovery, no network, no writes
    Cds->>Store: read indexes/*.json (tx.journal checked before and after)
    Cds-->>Host: status local_hit / index_hit / not_found / stale_local, at most 32 candidates

    Host->>Daemon: download {sha256 or md5, hints}
    Daemon->>Cds: downloadByRequest (download worker, independent of the maintenance worker)
    Cds->>Cds: acquire locks/wal.lock, then short L0 sections (25 ms polls up to 2,000 ms, else -32004 + fallbackUrl)
    Cds->>Cds: 1. local chartHashIndex, fresh hash verify (at most 16 MiB)
    Cds->>Cds: 2. resolveChartSource over indexes (signed, then config order, then ID)
    alt a stored index lists the chart
        Cds->>Kubo: fetch only the chart's song unit (outside L0)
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

### 4.5 Operator Jobs, Worker Lanes & Snapshot Reconcile

```mermaid
sequenceDiagram
    participant Host as Host
    participant Daemon as StdioDaemon
    participant MW as Maintenance worker
    participant DW as Download worker
    participant Svc as PackageService
    participant Kubo as Kubo RPC

    Note over Host,Kubo: pack.syncNow holds locks/wal.lock (not L0) across its transfer, so it runs on DW in arrival order with download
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
    Note over Host,Kubo: unpin uses the maintenance queue too. Its Kubo ownership changes can hold L0 and delay the commit of a download.
```

---

## 5. State Models & Orthogonal 3-Plane Reconcile

### 5.1 Orthogonal Reconciliation Planes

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

### 5.1b Publisher Two-Axis State (Authoring × Publication)

The local authoring state (derived from the files and the signature embedded in `chick-pkg-index.json`) and the publication state (derived from the saved `PublishedRecord`) are independent. A package can be `DIRTY` locally while its last upload is `PUBLISHED_IPNS`. Files excluded by ignore rules never cause `DIRTY`.

```mermaid
stateDiagram-v2
    state "Axis 1: local AuthoringState (digests vs embedded signature)" as Local {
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

`PartialPublishException.reason()` maps the failure to `PublishOutcomeReason` `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` (IPNS request sent, response lost) or `FAILED`.

### 5.2 Package Lifecycle & 4-Stage Local WAL (`tx.journal` v3)

```mermaid
stateDiagram-v2
    [*] --> UNINSTALLED
    UNINSTALLED --> SYNCING : sync requested
    INSTALLED --> UPDATE_AVAILABLE : remote CID changed
    UPDATE_AVAILABLE --> SYNCING : sync requested
    SYNCING --> APPLYING : index & signature verified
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

- **WAL Crash Idempotency:** During recovery of `STAGING` / `BACKUP_OLD` / `MOVED_NEW`, `WalUpdater.recoverIfNeeded()` validates all backup and created paths first, restores files and previous `PackageRecord`, persists durable `Stage.ROLLED_BACK` to `tx.journal`, and only then deletes `.staging-<name>` and `tx.journal`. A crash mid-cleanup resumes cleanly as `ROLLED_BACK`. Kubo pin and MFS calls precede `COMMITTED`. Local recovery cannot reverse remote effects. `reconcile` reports drift without repairing it.
- **Journal validation & quarantine:** state load and `recoverIfNeeded()` share one validator (`schemaVersion` present and `2` or `3`, known `kind` and `stage`, valid `packageName`, correct types, contained paths) and fail closed. `PackageService.quarantineCorruptJournal` (`--cli journal-quarantine`) is the only way out: under `L0` it renames a journal that fails validation to `tx.journal.corrupt-<epochMs>` and refuses a valid one.
- **Locking:** the transaction holds `locks/wal.lock` from start to end. The staging download and the `StagingVerifier` run before any journal exists and outside `L0`. `L0` is held once, from the `STAGING` journal write to `COMMITTED` and cleanup.
- **Journal kinds:** `apply` covers installs and updates, and `append` covers legacy diffs. Both pass `STAGING` → `BACKUP_OLD` → `MOVED_NEW` → `COMMITTED` or `ROLLED_BACK`. An append journals its `.orig` destinations, new files and new directories before it copies anything.
- **Junction Safety:** `WalUpdater.deleteTree` uses `Files.walkFileTree` (`NOFOLLOW_LINKS`) and calls `PathSafety.rejectSymlinkOrReparsePoint` on every visited directory so nested NTFS junctions cannot delete files outside the package folder.

### 5.3 File 3-Way Tracking

```mermaid
stateDiagram-v2
    [*] --> MANAGED : matches index SHA-256
    [*] --> EXCLUDED_BY_POLICY : video BGA skipped (include_bga=false)
    [*] --> UNTRACKED : local file absent from index

    MANAGED --> MODIFIED_BY_USER : local SHA-256 differs
    MANAGED --> EXCLUDED_BY_POLICY : BGA toggled OFF (unmodified removed)
    MANAGED --> USER_DELETED : deleted by user

    EXCLUDED_BY_POLICY --> MANAGED : BGA toggled ON (re-downloaded)
    MODIFIED_BY_USER --> MANAGED : updated after non-colliding .orig backup (preserve_orig=true)
    USER_DELETED --> USER_DELETED : excluded BGA stays deleted
    UNTRACKED --> UNTRACKED : preserved unless colliding with incoming path
```

### 5.4 Subscription Modes, Source Kinds & Installed Scope

```mermaid
stateDiagram-v2
    [*] --> Resolved: RESOLVING (TOML + index with embedded signature verified, resolvedCid recorded)
    Resolved --> IndexOnly: mode = index_only (pendingIndexCid set, files untouched)
    Resolved --> Installing: mode = full_install (STAGING fetches changed files once)
    Installing --> Full: installedScope FULL (include_bga = true)
    Installing --> NonBga: installedScope NON_BGA (include_bga = false)
    [*] --> Partial: download song-unit PARTIAL_APPLY (installedScope PARTIAL)
    Partial --> Full: later full sync
    Partial --> NonBga: later full sync
    Full --> IndexOnly: mode switched, local files kept
    NonBga --> IndexOnly: mode switched, local files kept
    Full --> Stale: IPNS or DNSLink resolution failed (stale = true, CID kept)
    NonBga --> Stale: IPNS or DNSLink resolution failed
    IndexOnly --> Stale: IPNS or DNSLink resolution failed
    Stale --> Resolved: next successful sync clears stale
```

- **Source kind:** `snapshot` (literal CID, signature optional, no trust history between CIDs) and `subscription` (IPNS or DNSLink, releases must be signed, TOFU and rollback rules apply) are never converted implicitly. `convertSubscriptionSource` requires confirmation for a `snapshot` trust reset (`Snapshot source change requires confirmation`, clearing pinned trust) or a `subscription`-to-`subscription` pointer change (`Package pointer change requires confirmation; the trusted publisher will be retained`, retaining pinned publisher trust), and deletes the stored index and stat cache while keeping installed files and pins.
- **Seeding by scope (`index_only` × `PARTIAL`):** an `index_only` sync creates 0 pins and 0 MFS links under every `seeding` value, and `full_install` → `index_only` keeps existing pins and MFS until an explicit unpin or removal. A `PARTIAL` song install under `installed_only` adds direct `<cid>/<path>` pins that accumulate across generations (0 MFS); under `none` it adds none; under `full_pack` it skips seeding with a warning. `lifecycleOf` does not report `UPDATE_AVAILABLE` for a `PARTIAL` record while the source CID equals its `resolvedCid`, and `ReconcileReport` exposes `installedScope` (`NONE`, `PARTIAL`, `FULL`).
- **Offline self-verification (`verifyOffline`, `--cli verify-offline`):** stage 1 checks the stored index, its embedded signature, both digests, the signer and the recorded trust (a missing signature is `INCOMPLETE`); stage 2 hashes the installed files in `FULL`, `NON_BGA` or `INSTALLED_ONLY` scope without the stat cache and ends in `PASS`, `DRIFT`, `INCOMPLETE` or `FAIL`.

See also: [Overview & Setup](README.md), [Host Protocol v1, Settings, State & CLI](protocol.md), [Package Format](package-format.md), [Publishing Guide](publishing.md), [Legacy Table IPFS Rules](legacy-table-ipfs.md), [Release Cutline](release-cutline.md).
