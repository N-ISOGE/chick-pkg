# Host Protocol v1, Standalone GUI, State Model, and CLI

`chick-pkg` follows beatoraja 0.9.0's strictly process-isolated external tool architecture (zero host Java class contracts, zero host modifications):
1. **External Song Downloader Protocol v1 (`--stdio`):** persistent NDJSON JSON-RPC 2.0 daemon (`capabilities: {"song.download": [1], "library.notify": [1]}`).
2. **Standalone Settings & Publish Window (`tool.json` `"gui"`):** separate JavaFX 17 process (`chickpkg.Main --gui`) spawned by the launcher's **Open settings** button.
3. **One-Shot Scripting CLI (`--cli`):** headless single-line JSON commands for automation.

---

## 1. Host Protocol v1 (`--stdio`)

- **Transport:** UTF-8 (no BOM) NDJSON over stdin/stdout (max 1 MiB per line). `stdout` carries strictly JSON-RPC 2.0 frames; all diagnostic logs go to `stderr`.
- **`initialize`:**
  - Validates `protocolVersion == 1` (an error disables the downloader without restart loops).
  - Checks `params.capabilities.libraryAdded == true` before emitting `library/added`.
  - Checks `params.bmsRoots` coverage (exact match or parent directory containing the configured `ipfs/` directory), logs a warning to `stderr` if uncovered, and returns `{"maxConcurrent": 1, "ipfsRoot": "...", "ipfsRootCovered": true|false}`.
- **Control Request Budget:** Non-`download` requests answer within **10 seconds**; long work is accepted immediately and reported asynchronously.
- **`download`:**
  - Uses `sha256` / `md5` and optional `hints` (`ipfs`, `appendIpfs`, `parentMd5`, `url`).
  - Fast-fails with `-32001` (0 Kubo RPCs) when no local chart or IPFS source matches, and verifies the requested chart hash in staging before committing any folder, state, pin, or MFS entry.
  - Emits `download/progress` notifications throttled to at least 100 ms.
  - Error codes act as chain-control signals: `-32001` (not found), `-32002` (policy/limit refused), `-32003` (Kubo/network error), and `-32004` (placement/validation error) include `error.data.fallbackUrl` when `hints.url` is present so the host or orchestrator can continue fallback chains; `-32800` (cancelled) omits `fallbackUrl` to stop the chain immediately.
- **`$/cancelRequest`:** Aborts active Kubo HTTP streams, cleans staging, and responds with `-32800`.
- **`library/added`:** Emitted only when negotiated, split into chunks of at most 10,000 paths and at most 1 MiB UTF-8 JSON bytes per line.
- **`shutdown` & `stdin` EOF:** Cancels active work, returns `{}`, and exits within **5 seconds** (or immediately on `stdin` EOF).

### Control RPC Extensions (`--stdio`)

| Method | Params | Behavior |
| --- | --- | --- |
| `ipfs.healthCheck` | none | Synchronous. Calls Kubo `POST /api/v0/version` and `POST /api/v0/diag/healthy`. |
| `pack.syncNow` | optional `id` or `subscriptionId` | Asynchronous: returns `{"accepted": true, "jobId": "..."}`, then emits `chickpkg/jobStatus` notifications. |
| `pack.reconcile` | optional `id`/`subscriptionId`, optional `verifyHashes` (`boolean`) | Runs 3-plane reconciliation (local files, Kubo node/PeerID, targeted pins, MFS `files/stat`, keystore keys) and returns a `ReconcileReport`. |
| `ipfs.pinControl` | `action`: `list` / `pin` / `unpin`; `id` or `cid` | `list` and `unpin` are synchronous; `pin` runs asynchronously like `pack.syncNow`. |

### Consumer-Ready Multi-Plugin Contract (DIP Minimal Boundary)

External tools or orchestrators that depend on `chick-pkg` (e.g., search/download chains) rely on four minimal boundaries:
- **Discovery & transport:** Discover via `tools/*/tool.json` (`capabilities["song.download"]` + `rpc.command`) and invoke over `--stdio` JSON-RPC 2.0 (never direct Java class imports, never an extra HTTP/IPC daemon, and never hardcoded plugin names).
- **Pure lookup seam:** `PackageService.resolveChartSource(sha256, md5, hints)` remains a side-effect-free resolution seam so future read-only lookup wrappers (`chart.resolve` / `--cli lookup`) can be added without modifying download semantics.
- **Additive machine-readable output:** `stdout` stays strict NDJSON/JSON and existing keys and error codes (`-32001`, `-32002`, `-32003`, `-32004`, `-32800`) evolve additive-only (never breaking existing key names or types).
- **File ownership & process lock:** Absolute paths returned in `result.files` remain owned by `chick-pkg` under `ipfs/` — callers may read and index them in the song database, but must never move or delete them. Cross-process mutations are guarded by `chick-pkg.lock` (`FileChannel.tryLock()`).

---

## 2. Standalone Launcher GUI (`tool.json` `"gui"`)

`tool.json` uses the standard beatoraja 0.9.0 `"gui"` manifest block so **Open settings** works identically on stock beatoraja 0.9.0 and forks alike:

```json
"gui": {
  "windows": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
  "macos": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
  "linux": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"]
}
```

- **Process isolation:** `ExternalToolManager.launchGui()` starts `chickpkg.Main --gui` in `tools/chick-pkg/` using the launcher's Java runtime (`${java}`). `Main.inferGameBaseDir()` resolves `<gameRoot>` (`../../`) automatically, and both `--gui` and `--stdio` share `tools/chick-pkg/data/` by default (`--data-dir` > `CHICK_PKG_HOME` > `tools/chick-pkg/data/` > `~/.chick-pkg/`) under `chick-pkg.lock`. Back up `data/keys/` before deleting `tools/chick-pkg/`.
- **Zero host coupling:** `chick-pkg.jar` contains zero `bms/player/beatoraja/` classes (`verifyJarExcludesHostApi`), and the host JVM never loads plugin JARs into its class loader.
- **Zero RPC on open:** Opening the window reads only local `config.toml`, `state.json`, and `keys/` (`UNCHECKED` badge). Policy and save-folder edits auto-save immediately to `config.toml`; **Kubo RPC** and **Token env** are saved when **Check Kubo** succeeds so invalid or unreachable URLs never overwrite the working configuration.

---

## 3. Configuration (`config.toml`) & Kubo RPC Policy

Stored atomically in `tools/chick-pkg/data/config.toml` when launched from `tools/chick-pkg/` (priority: `--data-dir` → `CHICK_PKG_HOME` → `tools/chick-pkg/data/` → `~/.chick-pkg/`):

```toml
[kubo]
rpc_url = ""                             # blank = auto-detect local loopback; or explicit LAN/remote RPC URL
auth_token_env = "CHICK_PKG_KUBO_TOKEN"  # env var NAME only; secret value is never saved

[policy]
gateway_fallback = false                 # reserved (currently unused; HTTP fallback delegates to host via error.data.fallbackUrl)
debug_log = false                        # opt-in diagnostic log (<dataDir>/debug.log, 2 MiB rotation, secrets redacted)
seeding = "none"                         # none | installed_only | full_pack
include_bga = true
preserve_orig = true                     # back up user-edited files as <file>.orig
ipfs_root = "ipfs"

[[subscriptions]]
id = "sample-pack"
name = "Sample Pack"
source = "_dnslink.pack.example.org"     # CID, DNSLink, or IPNS name
enabled = true
```

### Kubo RPC Endpoint & Security Rules
- **Blank `rpc_url`:** auto-discovers loopback Kubo from `$IPFS_PATH/api`, then `~/.ipfs/api`, then `http://127.0.0.1:5001` (accepting multiaddr `/ip4/127.0.0.1/tcp/<port>` or `127.0.0.1:<port>`; non-loopback `api` entries are ignored).
- **Explicit `rpc_url`:** any `http`/`https` URL with a host. URLs with embedded credentials (`user:pass@`) are rejected.
- **Bearer tokens & private keys:** If `auth_token_env` is set for a non-loopback endpoint, `rpc_url` must use `https://`. `key-import-kubo` (and IPNS publish key import) is allowed only to loopback or `https://` + bearer token — never plain remote HTTP — and the GUI asks for explicit confirmation + pre-send re-verification when the target is remote, unverified, or has a changed PeerID.
- **POST-only RPC & streaming watchdog:** Every Kubo v0 endpoint is called via `POST`. `/api/v0/ls` always passes `size=false&resolve-type=true`. `/api/v0/cat` streams with an idle watchdog, byte cap, trailer inspection, and SHA-256 verification.

---

## 4. Seeding, MFS Ownership & `state.json` v2

### Seeding & ID-Scoped MFS
- **`none` (default):** no extra Kubo pins and no MFS entries.
- **`installed_only`:** pins installed files with `recursive=true` (preserving multi-chunk files > 1 MiB) and directory nodes with `recursive=false`. **Does not create an MFS link**, because linking the package root in MFS would GC-protect excluded video BGA files.
- **`full_pack`:** recursively pins the package root and links `/chick-pkg/sub/<id>` (or `/chick-pkg/ondemand/<id>`).
- **Published packs (`Keep seeding / Expose in MFS`):** recursively pins the uploaded root and links `/chick-pkg/pub/<id>`.
- **Bidirectional CID guard:** Both MFS overwrite (`safeMfsLink`) and MFS removal (`safeMfsRemove`) call `/api/v0/files/stat` first and compare the actual CID with the `mfsCid` recorded in `state.json` v2 for that `peerId`. On mismatch (for example external user modification), MFS removal/overwrite is blocked and `DRIFT_MFS` is reported.

### Hybrid SoT & `state.json` v2 (`schemaVersion: 2`)
- **Local SoT (`packages.<id>`, `published.<id>`):** installed files, 3-way baselines, WAL lifecycle, signature/rollback trust (`authenticatedPackageId`, `signed_at_epoch_ms`), and published local metadata. Owned solely by `state.json`.
- **Per-PeerID Kubo Tracking (`kuboPeers.<peerId>.{packages, published}`):** `{ pinnedCid, directPins, mfsPath, mfsCid }` isolated per Kubo PeerID so switching nodes never conflates pins across daemons.
- **Safe Migration & Guardrails:**
  - Read-only loads migrate v1 snapshots in memory without writing disk.
  - Legacy v1 flat pins are quarantined under `legacyUnattributed` (never blindly attributed or deleted) until reconciled.
  - First v2 write backs up the prior file to `state.json.v1.bak`.
  - Unknown future versions (`schemaVersion > 2`) fail closed.
  - `tx.journal` v3 restores only local package SoT on crash recovery, leaving `kuboPeers{}` intact.
  - `PackageService.UnpinScope` (`SUBSCRIPTION_ONLY`, `PUBLISHED_ONLY`, `BOTH`) prevents unpinning a subscription from unpinning a published pack that shares the same ID (and vice versa).

---

## 5. State Model & 3-Plane Reconciliation

### 3-Plane Orthogonal Reconcile (`--cli reconcile` / `pack.reconcile`)
Reconcile uses targeted `pin/ls?arg=<cid>&type=recursive|direct` and `files/stat` (never full-repo `pin/ls?type=all`):
- **Local plane:** `PackageLifecycle` (`UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`) + `localDrift` (`OK` / `DRIFT`).
- **Node plane:** `UNCHECKED`, `CHECKING`, `SYNCED` / `ONLINE`, `LOCAL_ONLY`, `PEER_CHANGED`, `KUBO_OFFLINE`. Changing `rpc_url`, `seeding`, or `include_bga` immediately resets the UI to `UNCHECKED`.
- **Drift plane (`EnumSet<DriftKind>`, non-masking):** `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`.

### File 3-Way Tracking & Authoring / Runtime States
- **File (client 3-way SHA-256):** `MANAGED`, `MODIFIED_BY_USER`, `EXCLUDED_BY_POLICY`, `USER_DELETED`, `UNTRACKED` (packaging-ignored files never enter the index).
- **Authoring (publisher):** `DRAFT` → `INDEXED` → `PUBLISHED` → `DIRTY`.
- **Runtime:** Job (`ACCEPTED` → `RUNNING` → `SUCCEEDED` / `FAILED` / `CANCELLED`), Kubo (`ONLINE` / `DEGRADED` / `OFFLINE`), Seeding (`UNPINNED` / `PINNED_INSTALLED` / `PINNED_FULL`).

---

## 6. CLI Reference (`--cli`)

Every command accepts `--data-dir <dir>` and `--game-dir <dir>` and prints exactly one JSON object to stdout (`{"ok": true, ...}` or `{"ok": false, "error": "..."}` with non-zero exit code):

| Command | Purpose |
| --- | --- |
| `--gui` | Launches the standalone JavaFX 17 settings & publishing window. |
| `--cli version-check` | Checks Kubo `POST /api/v0/version`. |
| `--cli status` | Prints subscription status and last resolved CIDs. |
| `--cli reconcile [--id <id>] [--verify-hashes]` | Runs 3-plane reconciliation against the configured Kubo node and local files. |
| `--cli sync [--id <id>]` | Resolves CID/DNSLink/IPNS, verifies signature, and applies 3-way WAL v3 update. |
| `--cli unpin --id <id>` | Removes pins and CID-verified MFS entry for the target package. |
| `--cli config-get` / `--cli config-set` | Exports or atomically writes `config.toml` as JSON (`last_cid`/`pinned_cid` are read-only). |
| `--cli scan-local --dir <path>` | Dry-runs local package classification (`chick-pkg.toml`, leaf charts, video BGA, ignores). |
| `--cli meta-get --dir <path>` / `--cli meta-save --dir <path>` | Reads (or suggests) and atomically writes `chick-pkg.toml` metadata via JSON. |
| `--cli key-gen --name <name> [--scope publisher\|package]` | Generates an Ed25519 key in `~/.chick-pkg/keys/`. |
| `--cli key-list` | Lists keystore entries (`key_algo`, `key_format`, `key_scope`, public key, `ipns_id`). |
| `--cli key-import-kubo --name <name>` | Imports a keystore key into Kubo (idempotent; loopback or HTTPS+Bearer only). |
| `--cli sign --dir <path> --key <name>` | Signs a local package and writes `chick-pkg.sig.json`. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | Verifies `chick-pkg.sig.json` locally. |
| `--cli publish --dir <path> --key <name> [--no-mfs] [--ipns] [--lifetime 8760h]` | Signs, uploads to Kubo (`unixfs-v1-2025` parameters), optionally pins & links `/chick-pkg/pub/<id>`, and optionally publishes IPNS. |

See also: [Overview & Setup](README.md), [Architecture & UML](architecture-uml.md), [Package Format](package-format.md), [Publishing Guide](publishing.md), [Legacy Table Rules](legacy-table-ipfs.md).
