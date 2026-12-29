# chick-pkg Architecture & UML Design Reference

This document describes the standalone architecture of `chick-pkg` under beatoraja 0.9.0's process-isolated external tool model (zero host Java class contracts, separate `--stdio` RPC daemon and `--gui` JavaFX 17 settings window), its PeerID-scoped state model (`state.json` v2), its seeding-scoped MFS ownership guards, and its 3-plane orthogonal reconciliation engine.

---

## 1. Module Map & Ownership Boundaries

`chick-pkg` is a pure-Java 17 standalone plugin (zero external runtime dependencies, zero `bms/player/beatoraja/` class references) structured into **6 cohesive modules**:

| Module | Package / Classes | Responsibility | Boundary / Contract |
| --- | --- | --- | --- |
| **M1. Standalone Settings & Publish GUI** | `chickpkg.ui` (`ChickPkgGui`, `PackageTreeRow`, `PanelText`) | Dependency-free JavaFX 17 Modena 4-card window (`--gui`, launched by beatoraja's `Open settings` via `tool.json` `"gui"`): Connection & Storage, Subscriptions/CIDs `TreeView`, Policy, collapsed Publish, plus status/Save/Close footer. | Runs in its own JVM process (`${java} -cp lib/* chickpkg.Main --gui`); zero Kubo RPC on open; single serialized daemon worker; `data:text/css;base64` stylesheet. |
| **M2. Protocol & CLI Entrypoint** | `chickpkg.Main`, `chickpkg.rpc.StdioDaemon`, `chickpkg.json.MiniJson` | Entrypoint for `--stdio` persistent NDJSON JSON-RPC 2.0 daemon (`song.download`, `library/added`, control RPC), `--gui` standalone window, and `--cli` one-shot JSON scripting commands. | Strict JSON-RPC 2.0 on stdout (`--stdio`), single-line JSON on stdout (`--cli`), logs strictly on stderr. Headless `--stdio`/`--cli` never load JavaFX classes. |
| **M3. Metadata & Classifier** | `chickpkg.toml.MiniToml`, `chickpkg.pkg.ChickPkgToml`, `ChickPkgManifest`, `BgaClassifier` | `./chick-pkg.toml` parsing, leaf chart reverse-tracing at any depth, video-only BGA classification, 2-tier ignore rules, nested package boundaries, CP932 fallback warnings. | `BgaClassifier.scanLocalPackage(...)`, `ChickPkgToml.parse(...)`, `ChickPkgManifest.parse(...)`. |
| **M4. Identity & Trust** | `chickpkg.crypto.ChickPkgKeyStore`, `chickpkg.crypto.PackageSigner` | Plugin-owned Ed25519 keystore (`~/.chick-pkg/keys/`), `k51...` CIDv1 derivation, `chick-pkg.sig.json` v2 length-prefixed signing, rollback & subpackage chain verification. | Explicit `key_algo` / `key_format`, TOFU + IPNS + package ID + monotonic `signed_at_epoch_ms` enforcement. |
| **M5. State, Diff, WAL, Reconcile & Publish** | `chickpkg.pkg.ChickPkgConfig`, `PackageService`, `PackagePublisher`, `ThreeWayDiff`, `WalUpdater` | `config.toml` & `state.json` v2 (per-PeerID Kubo tracking, `.v1.bak`, fail-closed `schemaVersion > 2`), `tx.journal` v3 4-stage atomic WAL, 3-plane Reconcile, `UnpinScope`, package publishing. | `PackageService` (consumer/reconcile) & `PackagePublisher` (authoring/publish). |
| **M6. IPFS / Kubo Transport & Path Safety** | `chickpkg.ipfs.KuboClient`, `chickpkg.ipfs.PathSafety` | POST-only Kubo HTTP RPC v0 client (loopback discovery, streaming `addDirectory`, targeted `isPinned`, `filesStat`/`filesRm`/`mfsLinkPath`, `tryPeerId`, `namePublish`, idle watchdog) and containment/filename guards. | Loopback-only or HTTPS+Bearer for private key import; bidirectional `files/stat` CID verification for `/chick-pkg/*`. |

```mermaid
flowchart TB
    HOST["beatoraja 0.9.0 Host (Unmodified)<br/>ToolRegistry · ExternalToolManager · ExternalToolsView · SongDownloadService"]
    M1["M1. Standalone GUI (--gui)<br/>ChickPkgGui · PackageTreeRow · PanelText"]
    M2["M2. Protocol & CLI (--stdio / --cli)<br/>Main · StdioDaemon · MiniJson"]
    M3["M3. Metadata & Classifier<br/>MiniToml · ChickPkgToml · BgaClassifier · Manifest"]
    M4["M4. Identity & Trust<br/>ChickPkgKeyStore · PackageSigner"]
    M5["M5. State / WAL / Reconcile / Publish<br/>ChickPkgConfig · PackageService · PackagePublisher · ThreeWayDiff · WalUpdater"]
    M6["M6. Kubo Transport & Path Safety<br/>KuboClient · PathSafety"]

    HOST -->|"spawns subprocess (tool.json gui)"| M1
    HOST <-->|"spawns subprocess (--stdio NDJSON)"| M2
    M1 -->|"direct in-process calls"| M5
    M1 --> M4
    M2 --> M5
    M5 --> M3
    M5 --> M4
    M5 --> M6
    M4 --> M3
    M3 --> M6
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
        UI["ChickPkgGui (4 Cards + ScrollPane + Save/Close Footer)"]
    end

    subgraph RpcProc["Subprocess 2: chickpkg.Main --stdio (Headless NDJSON)"]
        STDIO["StdioDaemon (Protocol v1 + Async Control RPC)"]
    end

    subgraph Core["Shared Core inside chick-pkg.jar (Pure Java 17, 0 External Deps)"]
        SVC["PackageService (Sync, Reconcile, UnpinScope, On-Demand)"]
        PUB["PackagePublisher (Meta, Sign, Upload, MFS, IPNS)"]
        BGA["BgaClassifier + ChickPkgToml + MiniToml"]
        CRYPTO["ChickPkgKeyStore + PackageSigner (Ed25519)"]
        DIFF["ThreeWayDiff (3-Way SHA-256)"]
        WAL["WalUpdater (4-Stage Atomic WAL v3)"]
        KUBO_C["KuboClient (POST /api/v0/* + Targeted Pin + MFS + Watchdog)"]
    end

    subgraph Storage["Local Filesystem (Shared CHICK_PKG_HOME + FileLock)"]
        DATA["~/.chick-pkg/ (config.toml, state.json v2, tx.journal v3, keys/)"]
        GAME["<gameRoot>/ipfs/<pack>/ (Songs, Charts, Stagefiles, Optional Video BGA)"]
    end

    subgraph IPFS["IPFS Network (Kubo v0.42+ / v0.43+)"]
        LOCAL["Local Kubo RPC (127.0.0.1 via ~/.ipfs/api)"]
        REMOTE["Remote Kubo RPC (LAN HTTP / Authenticated HTTPS)"]
        SWARM["P2P Bitswap Swarm"]
    end

    TR --> ETV
    ETV -->|"Open settings"| ETM
    ETM -->|"ProcessBuilder (cwd=tools/chick-pkg)"| UI
    TR --> SDS
    SDS <-->|"NDJSON (song.download, library/added)"| STDIO
    SDS -->|"re-verifies chart hash"| SDB

    UI --> SVC
    UI --> PUB
    UI --> CRYPTO
    STDIO --> SVC
    SVC --> BGA
    SVC --> CRYPTO
    SVC --> DIFF
    SVC --> WAL
    SVC --> KUBO_C
    PUB --> BGA
    PUB --> CRYPTO
    PUB --> KUBO_C
    WAL --> GAME
    SVC --> DATA
    PUB --> DATA
    CRYPTO --> DATA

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
        +launch(dataDir, gameRoot)$ void
        +createWindowRoot(dataDir, gameRoot, locale) Parent
        +commit() void
        +dispose() void
        -reloadLocal(initial) void
        -checkKubo() void
        -confirmClose(owner) boolean
    }

    class StdioDaemon {
        -PackageService service
        +run() void
        -handleInitialize() void
        -handleDownload() void
        -handleControl() void
    }

    class PackageService {
        -Path dataDir
        -Path gameBaseDir
        +openKubo(cfg) KuboClient
        +syncSubscriptions(id, cancel, progress) List~SyncSummary~
        +reconcile(id, verifyHashes, cancel) ReconcileReport
        +unpinTarget(id, scope) UnpinResult
        +downloadByRequest(sha256, md5, ipfs, appendIpfs, parentMd5) DownloadOutcome
    }

    class PackagePublisher {
        +writeMetadataToml(...) Path
        +publish(dataDir, gameDir, dir, key, keepSeedingAndMfs, ipns, lifetime, cancel, log) PublishResult
    }

    class ChickPkgConfig {
        +String kuboEndpoint
        +String kuboAuthTokenEnv
        +Seeding seeding
        +List~Subscription~ subscriptions
        +load(dataDir) ChickPkgConfig
        +save(dataDir) void
    }

    class StateV2 {
        +int schemaVersion = 2
        +Map~String,PackageRecord~ packages
        +Map~String,PublishedRecord~ published
        +Map~String,PeerState~ kuboPeers
        +Map~String,LegacyPin~ legacyUnattributed
        +isCidPinnedByOther(peerId, excludeId, cid) boolean
        +isMfsPathUsedByOther(peerId, excludeId, mfsPath) boolean
    }

    class KuboClient {
        +version() VersionInfo
        +tryPeerId() Optional~String~
        +healthCheck() HealthInfo
        +resolveName(name) String
        +listDirectory(cid) List~LsLink~
        +catToFile(...) CatResult
        +isPinned(cid, recursive) boolean
        +pinAdd(cid) void
        +pinAddFile(cid, recursive) void
        +pinRemove(cid) void
        +filesStat(path) Optional~String~
        +filesRm(path) void
        +mfsLinkPath(path, cid) void
        +keyImportPkcs8Pem(name, pem) String
        +keyList() Map
    }

    class WalUpdater {
        +recoverIfNeeded() boolean
        +apply(state, rec, cid, manifest, plan, seeding, includeBga) ApplyResult
        +safeMfsLink(kubo, path, expectedCid, targetCid) boolean
        +safeMfsRemove(kubo, path, expectedCid) boolean
    }

    Main --> ChickPkgGui : --gui
    Main --> StdioDaemon : --stdio
    Main --> PackageService : --cli
    ChickPkgGui --> PackageService
    ChickPkgGui --> PackagePublisher
    StdioDaemon --> PackageService
    PackageService --> ChickPkgConfig
    PackageService --> StateV2
    PackageService --> WalUpdater
    PackageService --> KuboClient
    PackagePublisher --> KuboClient
    PackagePublisher --> WalUpdater
    WalUpdater --> KuboClient
```

---

## 4. Key Runtime Sequences

### 4.1 Standalone GUI Launch, Zero-RPC Open, Reconcile & Clean Exit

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
    User->>Gui: Click "Check Kubo"
    Gui->>Worker: persist pending edits -> reconcile(id=null)
    Worker->>Svc: reconcile()
    Svc->>Kubo: POST /api/v0/version, /id, /key/list, targeted /pin/ls, /files/stat
    Kubo-->>Svc: Actual node/pin/MFS/key state
    Svc-->>Worker: ReconcileReport (Local x Node x EnumSet<DriftKind>)
    Worker-->>Gui: Platform.runLater -> update badge & TreeView
    User->>Gui: Click "Save" / "Close"
    Gui->>Gui: commit() -> ChickPkgConfig.update (no Kubo RPC)
    Gui->>Worker: dispose() -> cancel token + shutdownNow + await 1500ms -> Platform.exit()
```

### 4.2 Publishing, Key-Transfer Gate & Bidirectional MFS Guard

```mermaid
sequenceDiagram
    actor Author
    participant Gui as ChickPkgGui / CLI
    participant KS as ChickPkgKeyStore (~/.chick-pkg/keys/)
    participant Signer as PackageSigner
    participant Pub as PackagePublisher
    participant Kubo as Kubo Node

    Author->>Gui: Publish (optional Keep seeding / MFS, optional IPNS)
    Gui->>KS: loadKey(keyName)
    Gui->>Signer: signLocalPackage(dir, key) -> chick-pkg.sig.json
    Gui->>Pub: publish(keepSeedingAndMfs, publishIpns)
    Pub->>Kubo: POST /api/v0/add (cid-v1, raw-leaves, 1 MiB, pin=keepSeedingAndMfs)
    Kubo-->>Pub: root CID
    opt keepSeedingAndMfs == true
        Pub->>Kubo: POST /api/v0/files/stat?arg=/chick-pkg/pub/<id>
        alt Absent or matches state.kuboPeers[peerId].published[id].mfsCid
            Pub->>Kubo: files/rm (if exists) + files/cp /ipfs/<cid> /chick-pkg/pub/<id>
        else External CID mismatch
            Pub-->>Gui: Refuse overwrite + report DRIFT_MFS
        end
    end
    opt publishIpns == true
        Note over Gui,Kubo: Confirm + re-verify before sending private key to remote / changed / unverified PeerID
        Pub->>Kubo: POST /api/v0/key/import (loopback or HTTPS+Bearer only)
        Pub->>Kubo: POST /api/v0/name/publish?arg=/ipfs/<cid>&key=<name>&lifetime=<ttl>
    end
    Pub-->>Gui: Persist state.json v2 (published + kuboPeers[peerId].published)
```

---

## 5. State Models & Orthogonal 3-Plane Reconcile

### 5.1 Orthogonal Reconciliation Planes

```mermaid
flowchart LR
    subgraph Local["Local Plane (state.json SoT)"]
        L1["PackageLifecycle<br/>UNINSTALLED..INSTALLED / RECOVERY_PENDING"]
        L2["Local File Check<br/>OK / DRIFT (missing or hash mismatch)"]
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

### 5.2 Package Lifecycle & File 3-Way Tracking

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
    APPLYING --> CLEANUP_PENDING : COMMITTED, staging locked
    APPLYING --> RECOVERY_PENDING : interrupted < COMMITTED
    CLEANUP_PENDING --> INSTALLED : next run cleanup ok
    RECOVERY_PENDING --> INSTALLED : next run rollback ok
    INSTALLED --> DISABLED : disabled
    DISABLED --> INSTALLED : re-enabled
```

```mermaid
stateDiagram-v2
    [*] --> MANAGED : matches manifest SHA-256
    [*] --> EXCLUDED_BY_POLICY : video BGA skipped (include_bga=false)
    [*] --> UNTRACKED : local file absent from manifest

    MANAGED --> MODIFIED_BY_USER : local SHA-256 differs
    MANAGED --> EXCLUDED_BY_POLICY : BGA toggled OFF (unmodified removed)
    MANAGED --> USER_DELETED : deleted by user

    EXCLUDED_BY_POLICY --> MANAGED : BGA toggled ON (re-downloaded)
    MODIFIED_BY_USER --> MODIFIED_BY_USER : kept / backed up as .orig
    USER_DELETED --> USER_DELETED : never auto-restored
    UNTRACKED --> UNTRACKED : never touched
```

---

## 6. WAL v3 4-Stage Atomic Commit & Recovery

`tx.journal` (`schemaVersion: 3`) records local package state transitions so crash recovery restores only local SoT fields (`packages.<id>`) while preserving `kuboPeers{}` across nodes:

```mermaid
flowchart TD
    START["Acquire chick-pkg.lock"] --> S1["1. STAGING (same volume as ipfs/: /api/v0/cat + size/SHA-256 + force)"]
    S1 --> S2["2. BACKUP_OLD (copy targets -> rollback/ + .orig; write tx.journal v3)"]
    S2 --> S3["3. MOVED_NEW (NTFS backoff move payload -> ipfs/<pack>/ + delete removed)"]
    S3 --> S3P["reconcilePins (per-PeerID) + safeMfsLink/Remove + atomic state.json v2 + pending-added.jsonl"]
    S3P --> S4["4. COMMITTED (write tx.journal COMMITTED -> delete staging/ & journal)"]
    S4 --> OK["Package.INSTALLED"]

    S3 -. "Crash / NTFS lock exhausted (< COMMITTED)" .-> REC["Next run: restore rollback/, remove new targets, restore local record (kuboPeers intact)"]
    S4 -. "Cleanup locked (>= COMMITTED)" .-> CLN["Remain CLEANUP_PENDING; retry cleanup on next run"]
```

See also: [Overview & Setup](README.md), [Protocol & CLI](protocol.md), [Package Format](package-format.md), [Publishing Guide](publishing.md), [Legacy Table IPFS Rules](legacy-table-ipfs.md).
