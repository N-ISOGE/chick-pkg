# Host Protocol v1, Standalone GUI, State Model, and CLI

`chick-pkg` follows beatoraja 0.9.0's strictly process-isolated external tool architecture (zero host Java class contracts, zero host modifications):
1. **External Song Downloader Protocol v1 (`--stdio`):** persistent NDJSON JSON-RPC 2.0 daemon (`tool.json` capabilities: `{"song.download": [1], "library.notify": [1], "chart.resolve": [1]}`; the capability list lives in `tool.json` only, `initialize` does not repeat it).
2. **Standalone Settings & Publish Window (`tool.json` `"gui"`):** separate JavaFX 17 process (`chickpkg.Main --gui`) spawned by the launcher's **Open settings** button.
3. **One-Shot Scripting CLI (`--cli`):** headless single-line JSON commands for automation.

---

## 1. Host Protocol v1 (`--stdio`)

- **Transport:** UTF-8 (no BOM) NDJSON over stdin/stdout (1 MiB output frame cap). `stdout` carries strictly JSON-RPC 2.0 frames; diagnostic logs go to `stderr` (and optionally `<dataDir>/debug.log` when `debug_log = true`).
- **`initialize`:**
  - Validates `protocolVersion == 1` (an error disables the downloader without restart loops).
  - Checks `params.capabilities.libraryAdded == true` before emitting `library/added` (draining any pending charts on `initialize`).
  - Checks `params.bmsRoots` coverage (exact match or parent directory containing the configured `ipfs/` directory), logs a warning to `stderr` if uncovered, and returns `{"maxConcurrent": 1, "ipfsRoot": "...", "ipfsRootCovered": true|false}`.
- **Control Request Budget:** Synchronous control calls (`runControl`) enforce a 9-second deadline; long work (`pack.syncNow`, `pack.reconcile`, `ipfs.pinControl` `pin`) is accepted immediately (`{"accepted": true, "jobId": "...", "jobState": "ACCEPTED"}`) and reported via `chickpkg/jobStatus` notifications (capped at 1 MiB with `truncated: true` if oversized).
- **`download`:**
  - Uses `sha256` / `md5` and optional `hints` (`ipfs`, `appendIpfs`, `parentMd5`, `url`).
  - **Four-step resolution order** (the first step that yields the chart wins):
    1. **Local `chartHashIndex`:** an installed chart found through the recorded index is re-hashed now (regular file, at most 16 MiB) and returned with zero Kubo RPCs.
    2. **Stored subscription indexes (`resolveChartSource`):** the verified generations in `<dataDir>/indexes/*.json` are searched in a fixed order (signed generations first, then the `config.toml` subscription order, then package ID; disabled subscriptions are skipped). A match installs only that chart's song folder lazily with the WAL **`PARTIAL_APPLY`** (a `StagingVerifier` proves the requested hash before anything is committed; files outside the song, pins and the recorded policy are left alone). The paths come back in `download.result.files` only; nothing is written to `pending-added.jsonl` and no `library/added` is sent for them.
    3. **Legacy hints:** `hints.ipfs` / `hints.appendIpfs` as before.
    4. **Not found:** `-32001` (plus `error.data.fallbackUrl` when `hints.url` is an `http(s)` URL), with zero Kubo RPCs when no hint exists.
  - Verifies signatures on signed packages, and verifies the requested chart hash in staging before committing folder, state, pin, or MFS (standalone `hints.ipfs` and the indexed song install).
  - **Write-lock backoff (`download` only):** if another write holds `chick-pkg.lock`, `download` polls every 25 ms for up to 2,000 ms (checking cancellation), then fails with `-32004` and `fallbackUrl`. CLI and GUI writes still fail immediately when the lock is held.
  - Emits `download/progress` notifications throttled to at least 100 ms.
  - Error codes act as chain-control signals: `-32001` (not found), `-32002` (policy/limit refused), `-32003` (Kubo/network error), and `-32004` (placement/validation error) include `error.data.fallbackUrl` when `hints.url` starts with `http://` or `https://` so the host or orchestrator can continue fallback chains; `-32800` (cancelled) omits `fallbackUrl` to stop the chain immediately.
- **`$/cancelRequest`:** Cancels an active download (by request `id`, responding with `-32800`) or an async control job (by `jobId`, emitting a `CANCELLED` `chickpkg/jobStatus`).
- **`library/added`:** Emitted only when negotiated, split into chunks of at most 10,000 paths and at most 1 MiB UTF-8 JSON bytes per line.
- **`shutdown` & `stdin` EOF:** Drains briefly (250 ms), cancels active downloads and async jobs, returns `{}`, and shuts down executors cleanly.

### Control RPC Extensions (`--stdio`)

| Method | Params | Behavior |
| --- | --- | --- |
| `ipfs.healthCheck` | none | Synchronous. Calls Kubo `POST /api/v0/version` and `POST /api/v0/diag/healthy`. |
| `pack.syncNow` | optional `id` or `subscriptionId` | Asynchronous: returns `{"accepted": true, "jobId": "...", "jobState": "ACCEPTED"}`, then emits `chickpkg/jobStatus`. |
| `pack.reconcile` | optional `id`/`subscriptionId`, optional `verifyHashes` (`boolean`) | Asynchronous: runs 3-plane reconciliation and emits the `ReconcileReport` in `chickpkg/jobStatus.result`. |
| `chart.resolve` | `sha256` and/or `md5` (hex), optional `includeParent` (boolean, default `false`) | Synchronous, read-only lookup on the control pool (9-second deadline; never queued behind a download). See [`chart.resolve`](#chartresolve-read-only-lookup) below. |
| `ipfs.pinControl` | `action`: `list` / `pin` / `unpin`; `id`/`subscriptionId` or `cid`, optional `scope` | `list` and `unpin` are synchronous; `pin` (requires `cid`) runs asynchronously via `chickpkg/jobStatus`. |

### `chart.resolve` (Read-Only Lookup)

Tells a caller where a chart is available without installing anything. Request params: `sha256` (64 hex) and/or `md5` (32 hex), plus optional `includeParent: false`. A non-string hash, a non-boolean `includeParent`, a malformed hash (even a malformed `md5` next to a valid `sha256`) or neither hash returns `-32602`. When `sha256` is given it alone selects direct matches; there is no `md5` fallback.

It takes **no** `chick-pkg.lock`, runs **no** WAL recovery, makes **no** network or Kubo call and **writes nothing**. If `tx.journal` exists (checked before and again after the read) or a transient filesystem error persists after two 15 ms retries, the answer is `stale_local` with no candidates, because the data may be mid-write.

```json
{"status": "index_hit", "candidates": [{"packageId": "sample-pack", "relativePath": "song/hyper.bms", "kind": "direct", "rootCid": "bafy...", "signed": true, "stale": false}]}
```

- `status`: `local_hit` (an installed chart still matches the hash), `index_hit` (only a stored generation lists it), `not_found` or `stale_local`.
- `candidates[]`: at most **32** (`truncated: true` when more existed), each `packageId`, `relativePath`, `kind` (`direct`, or `parent` when `includeParent` is `true` and the candidate chart lists the requested `md5` in its `org_md5`), optional `rootCid`, `signed` and `stale`. Local candidates come first, then index candidates, then parents. If the response frame would exceed 1 MiB, the list is halved (and marked `truncated`) until it fits.
- A candidate is a pointer. Call `download` to get absolute paths (it re-verifies the hash). The same lookup is available offline from the shell as `--cli lookup`.

### Consumer-Ready Multi-Plugin Contract (DIP Minimal Boundary)

External tools or orchestrators that depend on `chick-pkg` (e.g., search/download chains) rely on four minimal boundaries:
- **Discovery & transport:** Discover via `tools/*/tool.json` (`capabilities["song.download"]`, `capabilities["chart.resolve"]` + `rpc.command`) and invoke over `--stdio` JSON-RPC 2.0 (never direct Java class imports, never an extra HTTP/IPC daemon, and never hardcoded plugin names).
- **Pure lookup seam:** `chart.resolve` (RPC) and `--cli lookup` (shell) expose the side-effect-free lookup (`ChartDownloadService.resolveReadOnly`, a separate read-only path that never takes the lock, never touches Kubo and never writes), so a caller can plan a download without changing download semantics.
- **Additive machine-readable output:** `stdout` stays strict NDJSON/JSON and existing keys and error codes (`-32001`, `-32002`, `-32003`, `-32004`, `-32800`) evolve additive-only (never breaking existing key names or types).
- **File ownership & process lock:** Absolute paths returned in `result.files` remain owned by `chick-pkg` under `ipfs/` — callers may read and index them in the song database, but must never move or delete them. Cross-process state mutations are guarded by `chick-pkg.lock` (`AtomicFiles.acquireDataLock`).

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

- **Process isolation:** `ExternalToolManager.launchGui()` starts `chickpkg.Main --gui` in `tools/chick-pkg/` using the launcher's Java runtime (`${java}`). `Main.inferGameBaseDir()` resolves `<gameRoot>` (`../../`) automatically, and both `--gui` and `--stdio` share `tools/chick-pkg/data/` by default (`--data-dir` > `CHICK_PKG_HOME` > `-Dchickpkg.home` > `tools/chick-pkg/data/` > `~/.chick-pkg/`) under `chick-pkg.lock`. Back up `data/keys/` before deleting `tools/chick-pkg/`.
- **Zero host coupling:** `chick-pkg.jar` contains zero `bms/player/beatoraja/` classes (`verifyJarExcludesHostApi`), and the host JVM never loads plugin JARs into its class loader.
- **Zero RPC on open:** Opening the window reads only local `config.toml`, `state.json`, and `keys/` (`UNCHECKED` badge). Policy edits auto-save immediately and **Save folder** auto-saves on Enter/focus-loss/Browse; **Kubo RPC** and **Token env** are saved when **Check Kubo** verifies a reachable node so invalid or unreachable URLs never overwrite the working configuration.

---

## 3. Configuration (`config.toml`) & Kubo RPC Policy

Stored atomically in `tools/chick-pkg/data/config.toml` when launched from `tools/chick-pkg/` (priority: `--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` → `~/.chick-pkg/`):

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
source_kind = "subscription"             # snapshot (fixed CID) | subscription (IPNS / DNSLink); default inferred from `source`
mode = "full_install"                    # full_install | index_only (resolve and store the index only; keep local files untouched)
```

- `source_kind` must match the address (`snapshot` needs a CID, `subscription` needs IPNS or DNSLink) and is not changed implicitly after install; use the explicit source conversion (see the [Publishing Guide](publishing.md#3-signing-keys--security-boundaries)).
- `index_only` reads only `chick-pkg-index.json`, `chick-pkg.toml` and `chick-pkg-sig.json`, verifies them and stores the generation (`pendingIndexCid` in `state.json`). It downloads and deletes no payload files. Switching an installed subscription from `full_install` to `index_only` keeps every local file.

### Kubo RPC Endpoint & Security Rules
- **Blank `rpc_url`:** auto-discovers loopback Kubo from `$IPFS_PATH/api`, then `~/.ipfs/api` (or `/api` if none found), then `http://127.0.0.1:5001` (accepting IPv4/IPv6/localhost multiaddr or `127.0.0.1:<port>`; non-loopback `api` entries are ignored).
- **Explicit `rpc_url`:** any `http`/`https` URL with a host. URLs with embedded credentials (`user:pass@`) are rejected.
- **Bearer tokens & private keys:** `auth_token_env` must match `[A-Za-z_][A-Za-z0-9_]{0,127}` (raw secret values are rejected without echoing the input). If `auth_token_env` is set for a non-loopback endpoint, `rpc_url` must use `https://`. `key-import-kubo` (and IPNS publish key import) is allowed only to loopback or `https://` + bearer token — never plain remote HTTP — and requires explicit confirmation + pre-send re-verification (`--confirm-peer` in CLI; persistent `keyExportPendingPeerId` gate in GUI/service) when the target is remote, unverified, or has a changed PeerID.
- **POST-only RPC & streaming watchdog:** Every Kubo v0 endpoint is called via `POST`. `/api/v0/ls` passes `size=false` (`resolve-type=false` for top-level manifest detection, `resolve-type=true` for recursive tree traversal). `/api/v0/cat` streams with an idle watchdog, byte cap, and SHA-256/size verification when manifest or `files/stat` metadata is available.

---

## 4. Seeding, MFS Ownership & `state.json` v2

### Indexed Sync, Per-Subscription Artifacts & Stat Cache
- **Zero double transfer:** a root with `chick-pkg-index.json` is first *resolved* by reading only the index, the TOML and the signature (nothing else is downloaded or hashed), then *staged* by fetching only the files that changed, each once. The TOML bytes read while resolving are reused in staging, not fetched again.
- **Artifacts under `<dataDir>` (never inside `<ipfsRoot>/<name>/`):** `indexes/<id>.json` (verified index plus resolution metadata), `signatures/<id>.json` (the raw `chick-pkg-sig.json` text) and `cache/<id>.json` (volatile stat cache). The index is written last, so an interrupted swap leaves a detectable mismatched pair (`verify-offline` reports `INCOMPLETE`).
- **Stat cache:** `cache/<id>.json` only lets the 3-way diff skip hashing a managed file whose size and modification time still match its recorded hash. It is bypassed by self-verification, staging verification and every destructive delete, and it is invalidated on an index swap, WAL apply or recovery, subscription removal or conversion, and an `ipfs_root` change.
- **Offline resilience:** if resolution fails (Kubo or name resolution unreachable) the recorded CID is kept, the generation and record are marked `stale`, and the sync reports `upToDate: true` with a warning. A later successful sync clears `stale`.
- **Partial installs:** a lazily installed song (`download` step 2) records `installedScope: "PARTIAL"` and leaves pins, other files and the recorded policy untouched. A later full sync completes the rest.

### Seeding & ID-Scoped MFS
- **`none` (default):** no extra Kubo pins and no MFS entries.
- **`installed_only`:** pins installed files with `recursive=true` (preserving multi-chunk files > 1 MiB and tracking resolved leaf CIDs in `resolvedPins` so shared files across packages are not unpinned) and the package root with `recursive=false`. **Does not create an MFS link**, because linking the package root in MFS would GC-protect excluded video BGA files.
- **`full_pack`:** recursively pins the package root and links `/chick-pkg/sub/<id>` (or `/chick-pkg/ondemand/<id>`).
- **Published packs (`Keep seeding / Expose in MFS`):** recursively pins the uploaded root and links `/chick-pkg/pub/<id>`.
- **Bidirectional CID guard:** Both MFS overwrite (`PinOwnership.safeMfsLink`) and MFS removal (`PinOwnership.safeMfsRemove`) check `/api/v0/files/stat` first and re-verify immediately before removal (`KuboClient.filesRmIfMatches`) against the `mfsCid` recorded in `state.json` v2 for that `peerId`. On mismatch, MFS modification is blocked and `DRIFT_MFS` is reported.

### Hybrid SoT & `state.json` v2 (`schemaVersion: 2`)
- **Local SoT (`packages.<id>`, `published.<id>`):** installed files, `installRoot`, 3-way baselines, WAL lifecycle, signature/rollback trust (`authenticatedPackageId`, `signedAtEpochMs`, `signedFilesDigest`), the additive indexed-sync fields `installedScope` (`FULL` / `NON_BGA` / `PARTIAL`), `resolvedCid`, `resolvedAtEpochMs`, `stale` (the recorded generation was kept after a failed resolution) and `pendingIndexCid` (a stored index newer than the installed files), all omitted when empty, and published local metadata (including the additive `publishedFilesDigest`, `signedAtEpochMs` and `cidProfile` of each publication). Owned solely by `state.json`.
- **Per-PeerID Kubo Tracking (`kuboPeers.<peerId>.{packages, published}`):** `{ pinnedCid, directPins, resolvedPins, mfsPath, mfsCid }` isolated per Kubo PeerID so switching nodes never conflates pins across daemons.
- **Safe Migration & Guardrails:**
  - Read-only loads migrate v1 snapshots in memory without writing disk.
  - Legacy v1 flat pins are quarantined under `legacyUnattributed` (never blindly attributed or deleted).
  - First v2 write backs up the prior file to `state.json.v1.bak` (when not already present).
  - Strict integer `schemaVersion` validation (`1` or `2` only; unknown/corrupt schemas fail closed without overwriting disk).
  - `tx.journal` v3 persists `ROLLED_BACK` before removing rollback backups (crash-idempotent rollback cleanup) and leaves `kuboPeers{}` intact.
  - `PackageService.UnpinScope` (`SUBSCRIPTION_ONLY`, `PUBLISHED_ONLY`, `BOTH`) prevents unpinning a subscription from unpinning a published pack that shares the same ID (GUI passes the specific scope; CLI/RPC default to `BOTH` unless `--scope` / `scope` is set).

---

## 5. State Model & 3-Plane Reconciliation

### 3-Plane Orthogonal Reconcile (`--cli reconcile` / `pack.reconcile`)
Reconcile uses batched multi-arg `pin/ls?type=recursive|all&arg=...` (64 targets / 6,000-char query chunks with per-target fallback on failed chunks; never unfiltered `pin/ls?type=all`) and targeted `files/stat`:
- **Local plane:** `PackageLifecycle` (`UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`) + `localStatus` (`OK`, `DRIFT`, `MISSING`, `CLEANUP_PENDING`, `RECOVERY_PENDING`) and boolean `localDrift`.
- **Node plane (`NodeReconcileState`):** `UNCHECKED`, `CHECKING`, `ONLINE`, `DEGRADED`, `KUBO_OFFLINE`. Changing `rpc_url`, `seeding`, or `include_bga` resets the GUI badge to `UNCHECKED`.
- **Drift plane (`EnumSet<DriftKind>`, non-masking):** `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`.

### File 3-Way Tracking & Authoring / Runtime States
- **File (client 3-way SHA-256):** `MANAGED`, `MODIFIED_BY_USER`, `EXCLUDED_BY_POLICY`, `USER_DELETED`, `UNTRACKED` (packaging-ignored files never enter the index).
- **Authoring (publisher, local axis):** `DRAFT` → `INDEXED` → `SIGNED`, then `DIRTY` (a valid signature no longer covers the current files or subpackages) or `INVALID` (corrupt, unsupported, untrusted or mismatching signature). Re-signing returns both to `SIGNED`.
- **Publication (remote axis, independent of authoring):** `UNPUBLISHED` → `UPLOADING` → `CID_COMMITTED` → `PUBLISHED_CID` / `PARTIAL_CID_ONLY` / `PUBLISHED_IPNS`; a failed publish reports `PublishOutcomeReason` `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` or `FAILED`. A package can be `DIRTY` locally while `PUBLISHED_IPNS` remotely.
- **Runtime:** Job (`ACCEPTED` → `RUNNING` → `SUCCEEDED` / `FAILED` / `CANCELLED`), Kubo (`ONLINE` / `DEGRADED` / `OFFLINE`), Seeding (`UNPINNED` / `PINNED_INSTALLED` / `PINNED_FULL`).

---

## 6. CLI Reference (`--cli`)

Every `--cli` command accepts `--data-dir <dir>` and `--game-dir <dir>` and prints exactly one JSON object to stdout (`{"ok": true, ...}` or `{"ok": false, ...}` with non-zero exit code; `verify-sig` returns `valid`, `reason` and `authoring_state`). A `publish` that already stored its CID but failed a later step (IPNS) returns `{"ok": false, "partial": true, "reason": "CANCELLED|REMOTE_OUTCOME_UNKNOWN|FAILED", "partialResult": {...}, "error": "..."}` with the committed `cid` in `partialResult`. Separate launch modes: `--gui` (standalone JavaFX window) and `--stdio` (persistent JSON-RPC daemon).

| Command | Purpose |
| --- | --- |
| `--cli version-check` | Checks Kubo `POST /api/v0/version`. |
| `--cli status` | Prints subscription status and last resolved CIDs. |
| `--cli reconcile [--id <id>] [--verify-hashes]` | Runs 3-plane reconciliation against the configured Kubo node and local files. |
| `--cli peer-ack [--confirm-peer <peerId>]` | Explicitly acknowledges the current Kubo PeerID as `lastActivePeerId` (arms `keyExportPendingPeerId` on peer change). |
| `--cli sync [--id <id>]` | Resolves CID/DNSLink/IPNS, verifies signature, and applies 3-way WAL v3 update. |
| `--cli unpin --id <id> [--scope both\|subscription_only\|published_only]` | Removes pins and CID-verified MFS entry for the target package within the requested scope. |
| `--cli config-get` / `--cli config-set` | Exports or atomically writes `config.toml` via JSON stdin (`kubo`, `policy`, `subscriptions`); `config-set` updates only these managed sections and, via TomlJ, preserves existing on-disk comments, blank lines, and unknown keys/tables in `config.toml`. |
| `--cli scan-local --dir <path>` | Dry-runs local package classification (`chick-pkg.toml`, leaf charts, video BGA, ignores) and reports `authoring_state`. Fails if the data directory and package folder overlap. |
| `--cli meta-get --dir <path>` / `--cli meta-save --dir <path>` | Reads (or suggests) and atomically writes `chick-pkg.toml` metadata via JSON stdin. `meta-get` also returns `absorb_nested` and `source_sha256`. `meta-save` takes `id`, `name`, `version`, `authors` (array), `preserve_stagefile`, optional `event` (blank = key removed), optional `absorb_nested` and optional `source_sha256` (the value from `meta-get`; the save fails if the file changed since). |
| `--cli key-gen --name <name> [--scope publisher\|package]` | Generates an Ed25519 key in `<dataDir>/keys/` (default scope `publisher`; the name `self` is reserved). |
| `--cli key-list` | Lists keystore entries (`key_algo`, `key_format`, `key_scope`, public key, `ipns_id`). |
| `--cli key-import-kubo --name <name> [--confirm-peer <peerId>]` | Imports a keystore key into Kubo (idempotent; loopback or HTTPS+Bearer only; `--confirm-peer` required for remote/changed peers). |
| `--cli sign --dir <path> --key <name>` | Signs a local package and writes `chick-pkg-sig.json`; reports `authoring_state: "SIGNED"`. A `package` key is bound to the package `id` on first use. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | Verifies `chick-pkg-sig.json` locally (`id`, `version`, `key_scope`, `files_digest`, `subpackages`). `authoring_state` is `SIGNED`, `DIRTY`, `INVALID` or `INDEXED`; any non-`SIGNED` result exits `1`. |
| `--cli publish --dir <path> --key <name> [--no-mfs] [--ipns] [--allow-republish-change] [--lifetime 8760h] [--confirm-peer <peerId>]` | Signs (or reuses a still-valid signature), uploads to Kubo with `pin=false` (`cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`), verifies the streamed per-file SHA-256 against the signed index, then pins & links `/chick-pkg/pub/<id>` unless `--no-mfs` (disables both pin and MFS), and optionally publishes IPNS. `--ipns` requires a `package` key. `--allow-republish-change` permits changing the recorded key or folder of an already published `id`. |
| `--cli lookup [--sha256 <64 hex>] [--md5 <32 hex>] [--include-parent]` | Read-only chart lookup, identical to the `chart.resolve` RPC (no lock, no Kubo, no writes). Prints `status`, `candidates[]` and optional `truncated`. At least one hash is required. |
| `--cli verify-offline --id <id> [--mode full\|non_bga\|installed_only]` | Offline two-stage self-verification of an installed package against its stored index and signature (default `full`). Prints `status` (`PASS`, `DRIFT`, `INCOMPLETE`, `FAIL`), `detail`, `driftFiles`, `missingFiles` and `tamperedFiles`; `ok` is `true` only for `PASS`, and any other status exits `1`. See the [Publishing Guide](publishing.md#3-signing-keys--security-boundaries). |
| `--cli publish-ipns-only --id <id> --cid <cid> --key <name> [--lifetime 8760h] [--confirm-peer <peerId>]` | Publishes an already uploaded and recorded CID to IPNS without re-uploading. Refuses a CID, key or key binding that does not match the stored publication. |

See also: [Overview & Setup](README.md), [Architecture & UML](architecture-uml.md), [Package Format](package-format.md), [Publishing Guide](publishing.md), [Legacy Table Rules](legacy-table-ipfs.md).
