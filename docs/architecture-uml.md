# chick-pkg Architecture & UML Design Reference

This document describes the modular architecture of `chick-pkg` under beatoraja 0.9.0's process-isolated external tool model (zero host Java class contracts, separate `--stdio` RPC daemon and `--gui` JavaFX 17 settings window), its PeerID-scoped state model (`state.json` v2), its shared-CID pin & MFS ownership guards (`PinOwnership`), its local 4-stage WAL (`WalUpdater`), and its 3-plane orthogonal reconciliation engine.

---

## 1. Module Map & Enforced Layer Boundaries

`chick-pkg` is a Java 17 standalone plugin (bundling only two runtime JARs — `gson-2.15.0` under Apache-2.0 and `tomlj-2.2.0` under Apache-2.0 with a shaded BSD-3-Clause ANTLR 4 runtime — with zero transitive runtime JARs, and zero `bms/player/beatoraja/` class references, enforced by `verifyJarExcludesHostApi`, `verifyDistZip`, and `verifyArchitectureBoundaries`) organized into **6 cohesive modules + zero-domain Leaf utilities (26 Java files)**:

| Layer / Module | Package / Classes | Responsibility | Enforced Boundary |
| --- | --- | --- | --- |
| **Leaf Utilities (0 domain deps)** | `chickpkg.util` (`AtomicFiles`, `DebugLog`), `chickpkg.json.JsonCodec`, `chickpkg.toml.TomlCodec`, `chickpkg.ipfs.PathSafety` | Atomic durable writes & NTFS backoff retries, `chick-pkg.lock`, opt-in 2 MiB rotating redacted `debug.log` (`[<mode>:<pid>]`), encapsulated Gson (`Strictness.STRICT`) & TomlJ (lossless layout/comment-preserving) codecs, containment & filename guards. | `util`, `json`, `toml` cannot import any other `chickpkg.*` package; `com.google.gson.*` is confined to `chickpkg.json` and `org.tomlj.*` to `chickpkg.toml` (`verifyArchitectureBoundaries`). |
| **M1. Standalone GUI (`--gui`)** | `chickpkg.ui` (`ChickPkgGui`, `PublishBanner`, `PackageTreeRow`, `PanelText`) | Dependency-free JavaFX 17 Modena 4-card window (`tool.json` `"gui"`): Connection & Storage, Subscriptions/CIDs `TreeView`, Policy, collapsed Publish (with scrollable multi-job `PublishBanner` above Step 1, `absorb_nested`, newline authors, unsaved-form guard, key-scope dialog, endpoint+PeerID export snapshot), and 2-row footer (wrapping variable-height status row + priority `Debug log`/`Close` row). | Runs in its own JVM process; zero Kubo RPC on open; single serialized daemon worker; cannot import `chickpkg.rpc`. |
| **M2. Protocol & CLI Entrypoint** | `chickpkg.Main`, `chickpkg.rpc.StdioDaemon` | Entrypoint for `--stdio` persistent NDJSON JSON-RPC 2.0 daemon (`download`, `library/added`, control RPCs), `--gui` standalone window, and `--cli` one-shot JSON scripting commands. | `stdout` strictly NDJSON/JSON; logs strictly on `stderr` (or opt-in `debug.log`). `chickpkg.rpc` cannot import `javafx.*` or `chickpkg.ui`. |
| **M3. Metadata & Classifier** | `chickpkg.pkg` (`ChickPkgToml`, `ChickPkgManifest`, `BgaClassifier`, `GlobMatcher`, `ThreeWayDiff`) | `./chick-pkg.toml` fail-closed typed parsing (single `<year>-<month>-<day>[-<tag>]` version grammar), OS-independent `GlobMatcher` (`/` separator, case-insensitive, `\` escapes, `**` segments) shared by `[ignore].patterns`, `[bga].include`/`exclude` and `[preserve].paths`, leaf chart reverse-tracing for BGA ownership at any depth, video-only BGA classification, 2-tier ignores, reserved-metadata-path and data-directory overlap guards, 3-way SHA-256 diff planning. | Pure classification and diff planning with no Kubo RPC mutations. |
| **M4. Identity & Trust** | `chickpkg.crypto` (`ChickPkgKeyStore`, `PackageSigner`) | Plugin-owned Ed25519 keystore (`<dataDir>/keys/`, key-pair consistency check, reserved `self` name, `package`-key `bound_package_id`), `k51...` CIDv1 derivation, `chick-pkg.sig.json` (`SIG_SCHEMA = 1`, v2 length-prefixed payload, signature reuse, monotonic `signed_at`, post-sign self-verification), `AuthoringState` (`DRAFT`/`INDEXED`/`SIGNED`/`DIRTY`/`INVALID`), rollback & subpackage chain verification. | Uses `util.AtomicFiles` directly; forbidden from importing `ChickPkgConfig` (`verifyArchitectureBoundaries`). |
| **M5. Domain Core (State, WAL, Pin/MFS, Sync, Download, Publish)** | `chickpkg.pkg` (`ChickPkgConfig`, `PackageService`, `ChartDownloadService`, `WalUpdater`, `PinOwnership`, `PackagePublisher`) | `config.toml` & `state.json` v2 (per-PeerID Kubo tracking, `OwnerKey`, `resolvedPins`, `installRoot`, `keyExportPendingPeerId`, `.v1.bak`, fail-closed `schemaVersion`), local 4-stage WAL + idempotent `ROLLED_BACK` recovery (`WalUpdater`), remote Kubo pin/MFS guard (`PinOwnership`), subscription sync/reconcile/remove (`PackageService`), on-demand chart download & append diffs (`ChartDownloadService`), and signing/streaming upload/IPNS publishing (`PackagePublisher`). | Clean separation of local file WAL (`WalUpdater`) vs remote Kubo pins/MFS (`PinOwnership`) vs on-demand downloads (`ChartDownloadService`). |
| **M6. IPFS / Kubo Transport** | `chickpkg.ipfs` (`KuboClient`, `MultipartDirectoryStream`, `PathSafety`) | POST-only Kubo HTTP RPC v0 client (loopback discovery, single-stream 256 KiB buffered `MultipartDirectoryStream` that records a per-file SHA-256 and size while uploading with `pin=false`, 64-arg batched `findMissingPins`, `pinType`, `pinAddResolved`, `filesStat`/`filesRmIfMatches`/`mfsLinkPathChecked`, `tryPeerId`, `namePublish` (verifies the returned `Name`/`Value`; a lost response is `RemoteOutcomeUnknownException`), idle watchdog, bulk log noise suppression). | `chickpkg.ipfs` may import only `chickpkg.json` and `chickpkg.util` (never higher layers). |

```mermaid
flowchart TB
    HOST["beatoraja 0.9.0 Host (Unmodified)<br/>ToolRegistry · ExternalToolManager · ExternalToolsView · SongDownloadService"]
    M1["M1. Standalone GUI (--gui)<br/>ChickPkgGui · PublishBanner · PackageTreeRow · PanelText"]
    M2["M2. Protocol & CLI (--stdio / --cli)<br/>Main · StdioDaemon"]
    M5["M5. Domain Core (pkg)<br/>PackageService · ChartDownloadService · PackagePublisher<br/>WalUpdater · PinOwnership · ChickPkgConfig"]
    M3["M3. Metadata & Diff (pkg)<br/>ChickPkgToml · ChickPkgManifest · BgaClassifier · ThreeWayDiff"]
    M4["M4. Identity & Trust (crypto)<br/>ChickPkgKeyStore · PackageSigner"]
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
        STDIO["StdioDaemon (Protocol v1 download + Async Control RPC)"]
    end

    subgraph Core["Shared Core inside chick-pkg.jar (Java 17 + Gson 2.15.0 + TomlJ 2.2.0, no other runtime deps)"]
        SVC["PackageService (Sync, Reconcile, UnpinScope, Remove, Key Gate)"]
        CDS["ChartDownloadService (On-Demand download, StagingVerifier, appendIpfs)"]
        PUB["PackagePublisher (Meta, Sign, Upload, MFS, IPNS, publishIpnsOnly)"]
        PIN["PinOwnership (Shared-CID Pins, CID-Guarded MFS)"]
        WAL["WalUpdater (4-Stage Local WAL v3, ROLLED_BACK, Junction-Safe deleteTree)"]
        CRYPTO["ChickPkgKeyStore + PackageSigner (Ed25519)"]
        KUBO_C["KuboClient + MultipartDirectoryStream (POST /api/v0/*)"]
        UTIL["AtomicFiles + DebugLog"]
    end

    subgraph Storage["Local Filesystem (Shared Data Dir + chick-pkg.lock)"]
        DATA["tools/chick-pkg/data/ (config.toml, state.json v2, tx.journal v3, keys/, debug.log)"]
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
    SVC --> CDS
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
        +removeSubscription(id, allowOffline, expectedDir) RemoveResult
        +unpinRawCid(cid) void
        +acknowledgePeer(expectedPeerId) String
        +importKeyToKubo(key, approval) boolean
        +downloadByRequest(...) DownloadOutcome
    }

    class ChartDownloadService {
        ~downloadByRequest(...) DownloadOutcome
        -resolveChartSource(...) ChartSource
        -stageAndCommitAppendIpfs(...) List~Path~
    }

    class PackagePublisher {
        +readMetadata(dir) Map
        +writeMetadataToml(...) Path
        +publish(..., approval, cancel, log, progress, allowRepublishOverwrite) PublishResult
        +publishIpnsOnly(..., approval, cancel, log) String
    }

    class PackageSigner {
        +signLocalPackage(dir, dataDir, key, minPreviousSignedAt) SignedEnvelope
        +canReuseExistingSignature(dir, scan, key) SignedEnvelope
        +verifyLocalPackage(dir, trusted) VerificationResult
        +verifyEnvelope(env, id, version, scope, digest, subs, trusted) VerificationResult
        +evaluateAuthoringState(dir) AuthoringState
    }

    class ChickPkgKeyStore {
        +generateKey(dataDir, name, scope) KeyRecord
        +loadKey(dataDir, name) KeyRecord
        +verifyKeyPair(key) void
        +bindPackageId(dataDir, keyName, packageId) KeyRecord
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
    PackageService --> ChickPkgConfig
    PackageService --> State
    PackageService --> WalUpdater
    PackageService --> PinOwnership
    PackageService --> KuboClient
    ChartDownloadService --> WalUpdater
    PackagePublisher --> PinOwnership
    PackagePublisher --> KuboClient
    PackagePublisher --> PackageSigner
    PackagePublisher --> BgaClassifier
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
    Gui->>Worker: load config.toml, state.json v2, keys/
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

    Author->>Gui: Click "Publish" (Keep seeding/MFS, optional IPNS)
    opt publishIpns == true
        Gui->>Gui: probeForKeyExport() + confirmKeyExport() if remote / changed / pending / unknown peer
    end
    Gui->>Pub: publish(..., approval, token, progress)
    Pub->>KS: loadKey(keyName) + verifyKeyPair (IPNS needs a package-scope key)
    Pub->>Signer: scanLocalPackage + canReuseExistingSignature, else signLocalPackage(dir, dataDir, key, lastSignedAt)
    Note over Signer: signed_at = max(now, prev + 1); package key bound to id; post-sign self-verification
    Pub->>Kubo: POST /api/v0/add (256 KiB single-stream MultipartDirectoryStream, pin=false)
    Kubo-->>Pub: root CID + streamed per-file SHA-256 and sizes (UploadProgress updates PublishBanner every >=180ms)
    Pub->>Pub: compare streamed hashes with the signed index and sig.json bytes (abort before any commit)
    Note over Pub,Pin: data lock: republish guard, then pin/add + release old pin + MFS link + state.json commit
    Pub->>Pin: replacePins + safeMfsLink(/chick-pkg/pub/<id>) [files/stat + filesRmIfMatches guard]
    Pub->>Pub: Persist state.json v2 (published.<id> with publishedFilesDigest, signedAtEpochMs, cidProfile; ipnsPublished=false) BEFORE IPNS
    opt publishIpns == true
        Pub->>Kubo: key/list -> (if absent: verifyKeyExportTarget + key/import) -> name/publish (serialized per IPNS ID)
        Kubo-->>Pub: Name (must equal ipns_id) and Value (must equal /ipfs/cid)
        alt IPNS succeeds
            Pub->>Pub: Update state.json (ipnsPublished=true, clear keyExportPendingPeerId)
            Pub-->>Gui: PublishResult (ipnsPublished=true)
        else IPNS fails or cancelled
            Pub-->>Gui: PartialPublishException (reason CANCELLED / REMOTE_OUTCOME_UNKNOWN / FAILED; preserves uploaded CID & MFS)
            Gui-->>Author: PublishBanner shows "Retry IPNS only" -> PackagePublisher.publishIpnsOnly()
        end
    end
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
    end
```

### 5.1b Publisher Two-Axis State (Authoring × Publication)

The local authoring state (derived from the files and `chick-pkg.sig.json`) and the publication state (derived from the saved `PublishedRecord`) are independent. A package can be `DIRTY` locally while its last upload is `PUBLISHED_IPNS`. Files excluded by ignore rules never cause `DIRTY`.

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

`PartialPublishException.reason()` maps the failure to `PublishOutcomeReason` `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` (IPNS request sent, response lost) or `FAILED`.

### 5.2 Package Lifecycle & 4-Stage Local WAL (`tx.journal` v3)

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

- **WAL Crash Idempotency:** During recovery of `STAGING` / `BACKUP_OLD` / `MOVED_NEW`, `WalUpdater.recoverIfNeeded()` validates all backup and created paths first, restores files and previous `PackageRecord`, persists durable `Stage.ROLLED_BACK` to `tx.journal`, and only then deletes `.staging-<name>` and `tx.journal`. A crash mid-cleanup resumes cleanly as `ROLLED_BACK`.
- **Junction Safety:** `WalUpdater.deleteTree` uses `Files.walkFileTree` (`NOFOLLOW_LINKS`) and calls `PathSafety.rejectSymlinkOrReparsePoint` on every visited directory so nested NTFS junctions cannot delete files outside the package folder.

### 5.3 File 3-Way Tracking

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

See also: [Overview & Setup](README.md), [Host Protocol v1, Settings, State & CLI](protocol.md), [Package Format](package-format.md), [Publishing Guide](publishing.md), [Legacy Table IPFS Rules](legacy-table-ipfs.md).
