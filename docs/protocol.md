# Host Protocol v1, Standalone GUI, State Model, and CLI

`chick-pkg` follows beatoraja 0.9.0's strictly process-isolated external tool architecture (zero host Java class contracts, zero host modifications):
1. **External Song Downloader Protocol v1 (`--stdio`):** persistent NDJSON JSON-RPC 2.0 daemon (`tool.json` capabilities: `{"song.download": [1], "library.notify": [1], "chart.resolve": [1]}`; the capability list lives in `tool.json` only, `initialize` does not repeat it).
2. **Standalone Settings & Publish Window (`tool.json` `"gui"`):** separate JavaFX 17 process (`chickpkg.Main --gui`) spawned by the launcher's **Open settings** button.
3. **One-Shot Scripting CLI (`--cli`):** headless single-line JSON commands for automation.

---

## 1. Host Protocol v1 (`--stdio`)

- **Transport:** UTF-8 (no BOM) NDJSON over stdin/stdout (1 MiB output frame cap). `stdout` carries strictly JSON-RPC 2.0 frames; diagnostic logs go to `stderr` (and optionally `<dataDir>/debug.log` when `debug_log = true`).
- **`params` guard:** whenever `params` is present it must be a JSON object. An array, a scalar or an explicit `null` is answered with `-32602` for every method, before the method runs.
- **`initialize`:**
  - Requires `protocolVersion` to be exactly the integer `1`; an absent, non-integer or overflowing value is rejected (an error disables the downloader without restart loops).
  - Returns `recoveryPending` without replaying the WAL. Drains pending charts for `library/added` only when `params.capabilities.libraryAdded == true` and no journal is pending.
  - Checks `params.bmsRoots` coverage (exact match or parent directory containing the configured `ipfs/` directory), logs a warning to `stderr` if uncovered, and returns `{"maxConcurrent": 1, "recoveryPending": true|false, "ipfsRoot": "...", "ipfsRootCovered": true|false}`.
- **Worker split:** the download worker serializes the two jobs that hold the WAL lock (`locks/wal.lock`) across a transfer: `download` and `pack.syncNow`. They run one at a time in arrival order, so a sync and an in-game `download` queue behind each other instead of failing on that lock with `-32004`. Maintenance jobs (`pack.reconcile`, `ipfs.pinControl` `pin` and `unpin`) run on a separate maintenance worker, one at a time. The reconcile audit releases `L0` during network checks. Both workers share `L0` for short writes, and unpin may hold it during Kubo calls, so the commit of a download can still wait or time out. The read-only controls (`ipfs.healthCheck`, `chart.resolve`, `ipfs.pinControl` `list`) run on a 2-thread control pool.
- **Control Request Budget:** Synchronous control calls (`runControl`) enforce a 9-second deadline; every operation that changes pins or state (`pack.syncNow`, `pack.reconcile`, `ipfs.pinControl` `pin` and `unpin`) is accepted immediately (`{"accepted": true, "jobId": "...", "jobState": "ACCEPTED"}`) and reported via `chickpkg/jobStatus` notifications (capped at 1 MiB with `truncated: true` if oversized).
- **`download`:**
  - Uses `sha256` / `md5` and optional `hints` (`ipfs`, `appendIpfs`, `parentMd5`, `url`).
  - **Four-step resolution order** (the first step that yields the chart wins):
    1. **Local `chartHashIndex`:** an installed chart found through the recorded index is re-hashed now (regular file, at most 16 MiB) and returned with zero Kubo RPCs.
    2. **Stored subscription indexes (`resolveChartSource`):** the verified generations in `<dataDir>/indexes/*.json` are searched in a fixed order (signed generations first, then the `config.toml` subscription order, then package ID; disabled subscriptions are skipped). A match installs only that chart's song folder lazily with the WAL **`PARTIAL_APPLY`** (a `StagingVerifier` proves the requested hash before anything is committed; files outside the song and the recorded policy are left alone. Under `installed_only`, file and intermediate directory pins accumulate across generations without MFS changes). The paths come back in `download.result.files` only; nothing is written to `pending-added.jsonl` and no `library/added` is sent for them.
    3. **Legacy hints:** `hints.ipfs` / `hints.appendIpfs` as before.
    4. **Not found:** `-32001` (plus `error.data.fallbackUrl` when `hints.url` is an `http(s)` URL), with zero Kubo RPCs when no hint exists.
  - Verifies the embedded signature of packages, refuses packages in the retired signature format v3 with republish guidance, and verifies the requested chart hash in staging before committing folder, state, pin, or MFS (standalone `hints.ipfs` and the indexed song install).
  - **Write-lock backoff:** if another write holds `chick-pkg.lock` (the data lock `L0`), every writer polls every 25 ms for up to 2,000 ms (checking cancellation). The WAL lock uses the same backoff. `download` then fails with `-32004` and `fallbackUrl`; CLI and GUI writes report a lock-busy error. `L0` is never held during a network transfer: name resolution, the metadata fetch, the staging download and its verification, a reconcile audit, an upload and an IPNS `name/publish` all run outside it.
  - **Lock hierarchy (`L1 (IPNS or WAL) -> L0 (DATA)`):** locks are taken in this direction only, and all lock files are shared by every process and never deleted.
    - *IPNS* (`<dataDir>/locks/ipns-<id>.lock`): publishing to an IPNS name takes it first. Two publications of the same name are serialized; different names run in parallel.
    - *WAL* (`<dataDir>/locks/wal.lock`): a sync, `download` or append takes it first and keeps it across the transfer.
    - *DATA* (`<dataDir>/chick-pkg.lock`): taken last, for short commits. An install commits in one section: `STAGING` journal write → `BACKUP_OLD` → `MOVED_NEW` → pins and MFS → `state.json` → `COMMITTED`. It first re-checks that the configuration and the record did not change during the transfer.
    - Acquiring the IPNS or WAL lock while holding `L0` fails immediately with `IllegalStateException`. The IPNS and WAL locks are never nested.
  - Emits `download/progress` notifications at least 100 ms apart. They carry `receivedBytes`, plus `totalBytes` only when the exact total is known. `message` is omitted during a normal transfer so that stock beatoraja shows its own byte progress; a special notice may send one of at most 200 characters.
  - Error codes act as chain-control signals: `-32001` (not found), `-32002` (policy/limit refused), `-32003` (Kubo/network error), and `-32004` (placement/validation error) include `error.data.fallbackUrl` when `hints.url` starts with `http://` or `https://` so the host or orchestrator can continue fallback chains; `-32800` (cancelled) omits `fallbackUrl` to stop the chain immediately.
- **`$/cancelRequest`:** Cancels an active download (by request `id`, responding with `-32800`) or an async control job (by `jobId`, emitting a `CANCELLED` `chickpkg/jobStatus`).
- **`library/added`:** Emitted only when negotiated, split into chunks of at most 10,000 paths and at most 1 MiB UTF-8 JSON bytes per line.
- **`shutdown` & `stdin` EOF:** Drains briefly (250 ms), cancels active downloads and async jobs, returns `{}`, and shuts down executors cleanly.

### Control RPC Extensions (`--stdio`)

| Method | Params | Behavior |
| --- | --- | --- |
| `ipfs.healthCheck` | none | Synchronous. Calls Kubo `POST /api/v0/version` and `POST /api/v0/diag/healthy`. |
| `pack.syncNow` | optional `id` or `subscriptionId` | Asynchronous (download worker, serialized with `download`): returns `{"accepted": true, "jobId": "...", "jobState": "ACCEPTED"}`, then emits `chickpkg/jobStatus`. |
| `pack.reconcile` | optional `id`/`subscriptionId`, optional `verifyHashes` (`boolean`) | Asynchronous (maintenance worker): runs 3-plane reconciliation without holding the data lock during the Kubo audit and emits the `ReconcileReport` in `chickpkg/jobStatus.result`. |
| `chart.resolve` | `sha256` and/or `md5` (hex), optional `includeParent` (boolean, default `false`) | Synchronous, read-only lookup on the control pool (9-second deadline; never queued behind a download). See [`chart.resolve`](#chartresolve-read-only-lookup) below. |
| `ipfs.pinControl` | `action`: `list` / `pin` / `unpin`; `id`/`subscriptionId` or `cid`, optional `scope` | `list` is a synchronous read-only call that merges only `pin/ls?type=recursive` and `pin/ls?type=direct`. It never sends the `type` values `all` or `indirect`, and never reports an unverified `INDIRECT` pin. `pin` (requires `cid`) and `unpin` (by `id` or by `cid`) are asynchronous jobs (`ACCEPTED`, then `chickpkg/jobStatus` `SUCCEEDED` or `FAILED`). The `unpin` result is honest: `ok`, `seedingState` (`UNPINNED`, `SHARED`, `DRIFT_MFS` or `UNKNOWN`), `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, `verified`, `ownershipReleased`, `peerKnown` and `warning`. An unknown target or an unavailable peer is reported as `ok: false` / `UNKNOWN`, never as `UNPINNED`. A raw-`cid` unpin re-inspects the pin and reports `seedingState`, `verified` and `pinKind`. |

### `chart.resolve` (Read-Only Lookup)

Tells a caller where a chart is available without installing anything. Request params: `sha256` (64 hex) and/or `md5` (32 hex), plus optional `includeParent: false`. A non-string hash, a non-boolean `includeParent`, a malformed hash (even a malformed `md5` next to a valid `sha256`) or neither hash returns `-32602`. When `sha256` is given it alone selects direct matches; there is no `md5` fallback, and a lookup with only `sha256` never consults `org_md5`. With `includeParent: true`, a `sha256` query also returns diffs whose `charts[].org_sha256` lists that hash (`.bmson` and BMS diffs) as `kind: "parent"`; `direct` matches still come first.

It takes **no** lock (neither `chick-pkg.lock` nor `locks/wal.lock`), runs **no** WAL recovery, makes **no** network or Kubo call and **writes nothing**. If `tx.journal` exists (checked before and again after the read) or a transient filesystem error persists after two 15 ms retries, the answer is `stale_local` with no candidates, because the data may be mid-write.

```json
{"status": "index_hit", "candidates": [{"packageId": "sample-pack", "relativePath": "song/hyper.bms", "kind": "direct", "rootCid": "bafy...", "signed": true, "stale": false}]}
```

- `status`: `local_hit` (an installed chart still matches the hash), `index_hit` (only a stored generation lists it), `not_found` or `stale_local`.
- `candidates[]`: at most **32** (`truncated: true` when more existed), each `packageId`, `relativePath`, `kind` (`direct`, or `parent` when `includeParent` is `true` and the candidate chart lists the requested `sha256` in its `org_sha256` or the requested `md5` in its `org_md5`; a direct match is never repeated as a parent), optional `rootCid`, `signed` and `stale`. Local candidates come first, then index candidates, then parents. If the response frame would exceed 1 MiB, the list is halved (and marked `truncated`) until it fits.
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
- **Zero RPC on open:** Opening the window checks local configuration, state and profiles (`UNCHECKED`). Paired profiles use `keys/*.meta.json`. Legacy detection reads unpaired JSON files, which can contain private keys. A pending journal displays a recovery banner and locks the save folder; it is never replayed automatically. An `index_only` subscription shows its `resolvedCid`, and the subscription tree shows the last successful sync time (`resolvedAtEpochMs`) alongside any `stale` marker. Policy edits auto-save immediately and **Save folder** auto-saves on Enter/focus-loss/Browse; **Kubo RPC** and **Token env** are saved when **Check Kubo** verifies a reachable node so invalid or unreachable URLs never overwrite the working configuration.
- **Add bar default:** the mode selector of the subscription Add bar defaults to **`index_only`**: subscribing creates 0 pins and downloads 0 payload files to disk. Switch it to `full_install` to install all files upfront, or for a plain legacy song directory without package metadata, which `index_only` refuses.

---

## 3. Configuration (`config.toml`) & Kubo RPC Policy

Stored by temporary-file replacement (atomic where supported) in `tools/chick-pkg/data/config.toml` when launched from `tools/chick-pkg/` (priority: `--data-dir` → `CHICK_PKG_HOME` → `-Dchickpkg.home` → `tools/chick-pkg/data/` → `~/.chick-pkg/`):

```toml
[kubo]
rpc_url = ""                             # blank = auto-detect local loopback; or explicit LAN/remote RPC URL
auth_token_env = ""                      # default empty. Set an environment variable name only, e.g. CHICK_PKG_KUBO_TOKEN

[policy]
gateway_fallback = false                 # reserved (currently unused; HTTP fallback delegates to host via error.data.fallbackUrl)
debug_log = false                        # opt-in diagnostic log (<dataDir>/debug.log, 2 MiB rotation, secrets redacted)
seeding = "none"                         # none | installed_only | full_pack
include_bga = true
preserve_orig = true                     # back up user-edited files as <file>.orig
ipfs_root = "ipfs"

[ui]
locale = "auto"                          # auto | ko | ja | en

[[subscriptions]]
id = "sample-pack"
name = "Sample Pack"
source = "_dnslink.pack.example.org"     # CID, DNSLink, or IPNS name
enabled = true
source_kind = "subscription"             # snapshot (fixed CID) | subscription (IPNS / DNSLink); default inferred from `source`
mode = "full_install"                    # full_install | index_only (store the index only; keep local files untouched); an omitted key is read as full_install
```

- `source_kind` must match the address (`snapshot` needs a CID, `subscription` needs IPNS or DNSLink) and is not changed implicitly after install; use the explicit source conversion (see the [Publishing Guide](publishing.md#3-signing-keys--2-tier-tuf-lite-delegation)).
- **`mode` defaults:** the GUI Add bar preselects `index_only` and always writes `mode`. Only an entry that omits `mode` (for example one written by an older version) falls back to `full_install`.
- **Language:** the first supported value wins: `--locale`, then `CHICK_PKG_LOCALE` or `-Dchickpkg.locale`, then `[ui] locale`, then the host's `config_sys.json` / `config_player.json`, then the JVM locale, else `en`. An invalid or unreadable value falls through to the next step, and the file is left as it is.
- An `index_only` sync reads only `chick-pkg-index.json` and `chick-pkg.toml`, verifies them and stores the generation (`pendingIndexCid` in `state.json`). It downloads and deletes no payload files and, under every `seeding` value (including `full_pack`), creates no Kubo pin and no MFS link. Switching an installed subscription from `full_install` to `index_only` keeps every local file, pin and MFS link until you explicitly unpin or remove it. A subsequent on-demand download follows the partial-install rules below.

### Kubo RPC Endpoint & Security Rules
- **Blank `rpc_url`:** auto-discovers loopback Kubo from `$IPFS_PATH/api`, then `~/.ipfs/api` (or `/api` if none found), then `http://127.0.0.1:5001` (accepting IPv4/IPv6/localhost multiaddr or `127.0.0.1:<port>`; non-loopback `api` entries are ignored).
- **Explicit `rpc_url`:** any `http`/`https` URL with a host. URLs with embedded credentials (`user:pass@`) are rejected.
- **Bearer tokens & private keys:** A non-empty `auth_token_env` must match `[A-Za-z_][A-Za-z0-9_]{0,127}` (raw secret values are rejected without echoing the input). If `auth_token_env` is set for a non-loopback endpoint, `rpc_url` must use `https://`. Only offline Tier 1 `publisher` keys sign packages. Kubo import refuses them (`Publisher keys are offline-only and cannot be imported to Kubo`). `key-import-kubo` (and IPNS publish key import) applies exclusively to Tier 2 `package` keys and is allowed only to loopback or `https://` + bearer token — never plain remote HTTP — and requires explicit confirmation + pre-send re-verification (`--confirm-peer` in CLI; persistent `keyExportPendingPeerId` gate in GUI/service) when the target is remote, unverified, or has a changed PeerID.
- **POST-only RPC & streaming watchdog:** Every Kubo v0 endpoint is called via `POST`. `/api/v0/ls` passes `size=false` (`resolve-type=false` for top-level metadata detection, `resolve-type=true` for recursive tree traversal). `/api/v0/cat` streams with an idle watchdog, byte cap, and SHA-256/size verification when index or `files/stat` metadata is available.

---

## 4. Seeding, MFS Ownership & `state.json` v2

### Indexed Sync, Per-Subscription Artifacts & Stat Cache
- **Zero double transfer:** a root with `chick-pkg-index.json` is first *resolved* by reading only the TOML and the index with its embedded signature (nothing else is downloaded or hashed), then *staged* by fetching only the files that changed, each once. The TOML bytes read while resolving are reused in staging, not fetched again.
- **Artifacts under `<dataDir>` (never inside `<ipfsRoot>/<name>/`):** `indexes/<id>.json` (the verified index with its embedded signature, plus resolution metadata) and `cache/<id>.json` (volatile stat cache). A new generation replaces the index in one atomic write, so an interrupted swap never leaves a mixed pair. The former `signatures/` directory is retired; an older build's files there are ignored.
- **Stat cache:** `cache/<id>.json` only lets the 3-way diff skip hashing a managed file whose size and modification time still match its recorded hash. It is bypassed by self-verification, staging verification and every destructive delete, and it is invalidated on an index swap, WAL apply or recovery, subscription removal or conversion, and an `ipfs_root` change.
- **Offline resilience:** if IPNS or DNSLink resolution fails, the recorded CID is kept, the generation and record are marked `stale`, and the sync reports `upToDate: true` with a warning. **Only** this failure sets `stale`. If the root cannot be read after the source was resolved, or for a fixed-CID snapshot, the recorded CID is kept with the same warning but `stale` does not change. Being offline without a failed resolution does not set it either. `resolvedAtEpochMs` keeps the time of the last successful sync, and the GUI subscription tree shows it alongside `stale`. A later successful sync clears `stale`.
- **Partial installs:** a lazily installed song (`download` step 2) records `installedScope: "PARTIAL"` and leaves other files and the recorded policy untouched. Under `seeding = installed_only` it adds recursive file and direct intermediate directory pins, leaving the root unpinned for the installed song and accumulates them across generations (never an MFS link); under `none` it adds no pin; under `full_pack` it skips seeding with a warning. A later full sync completes the rest, and a `PARTIAL` record never sticks in `UPDATE_AVAILABLE` for the generation it was installed from.

### Seeding & ID-Scoped MFS
- **`none` (default):** no extra Kubo pins and no MFS entries.
- **`installed_only`:** pins installed files with `recursive=true` (preserving multi-chunk files > 1 MiB and tracking resolved file and directory CIDs in `resolvedPins` so shared files across packages are not unpinned) and pins intermediate directories and the full installation’s package root with `recursive=false`. **Does not create an MFS link**, because linking the package root in MFS would GC-protect excluded video BGA files.
  - *HAMT/GC limitation:* the package root is never pinned recursively, so Kubo garbage collection (`repo/gc`) can remove intermediate UnixFS/HAMT directory nodes and files that you did not install. Installed files stay pinned. Traversing the directory later, or fetching an unpinned sibling file again, needs the network; the stored `chick-pkg-index.json` still supplies paths and hashes. Use `full_pack` to keep the whole tree.
- **`full_pack`:** recursively pins the package root and links `/chick-pkg/sub/<id>` (or `/chick-pkg/ondemand/<id>`).
- **Published packs (`Keep seeding / Expose in MFS`):** recursively pins the uploaded root and links `/chick-pkg/pub/<id>`.
- **Safe downgrade:** switching `full_pack` to `installed_only` adds the per-file pins first and removes the recursive root pin afterwards, so charts are never left unpinned in between. If Kubo reports that the root `is pinned recursively` (for example a pin shared with another package), the Client keeps that pin and warns instead of failing.
- **Kubo pins are not reference-counted:** Kubo has one pin table per node and cannot say who pinned a CID, so `chick-pkg` never guesses an "external" owner. Pins migrated from `state.json` v1 (`legacyUnattributed`) are always protected from automatic release, and you choose explicitly whether removing a subscription should also release its pins (see [Operator Recovery & Diagnostics](#operator-recovery--diagnostics)). Run exactly one `chick-pkg` data directory per Kubo instance.
- **Bidirectional CID guard:** Both MFS overwrite (`PinOwnership.safeMfsLink`) and MFS removal (`PinOwnership.safeMfsRemove`) check `/api/v0/files/stat` first and re-verify immediately before removal (`KuboClient.filesRmIfMatches`) against the `mfsCid` recorded in `state.json` v2 for that `peerId`. On mismatch, MFS modification is blocked and `DRIFT_MFS` is reported.

### Hybrid SoT & `state.json` v2 (`schemaVersion: 2`)
- **Local SoT (`packages.<id>`, `published.<id>`):** installed files (each with an optional `sourceCid`, the root CID of the generation that installed it; records without one fall back to `lastCid`), `installRoot`, 3-way baselines, WAL lifecycle, signature/rollback trust (`authenticatedPackageId`, `signedAtEpochMs`, `signedFilesDigest`), the additive indexed-sync fields `installedScope` (`FULL` / `NON_BGA` / `PARTIAL`), `resolvedCid`, `resolvedAtEpochMs`, `stale` (the recorded generation was kept after a failed IPNS or DNSLink resolution) and `pendingIndexCid` (a stored index newer than the installed files), all omitted when empty, and published local metadata (including the additive 2-tier key fields `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, delegated `ipnsId` or `""` for CID-only, plus `publishedFilesDigest`, `signedAtEpochMs`, `cidProfile` (`unixfs-v1-2025`), `lastSignerIpnsId` and `lastPublishedIpnsId`). Owned solely by `state.json`.
- **Per-PeerID Kubo Tracking (`kuboPeers.<peerId>.{packages, published}`):** `{ pinnedCid, directPins, resolvedPins, mfsPath, mfsCid }` isolated per Kubo PeerID so switching nodes never conflates pins across daemons.
- **Safe Migration & Guardrails:**
  - Read-only loads migrate v1 snapshots in memory without writing disk.
  - Legacy v1 flat pins are quarantined under `legacyUnattributed` (never attributed to a peer or released automatically). When an old pin cannot be released safely, its ownership record is kept and a retention warning is reported.
  - First v2 write backs up the prior file to `state.json.v1.bak` (when not already present).
  - One active node is tracked in `lastActivePeerId`. Acknowledging a different peer arms `keyExportPendingPeerId`, which blocks private-key export to that node until you confirm it.
  - Strict integer `schemaVersion` validation (`1` or `2` only; unknown/corrupt schemas fail closed without overwriting disk).
  - Forward compatibility: unknown keys inside `packages.<id>`, `published.<id>` and `kuboPeers.<peerId>.*.<id>` records (not only at the document root) are preserved on every load/save, so a newer build's additive fields survive an older build's rewrite. A file entry (`packages.<id>.files.<path>`) has no `extraFields` map. It carries only explicit optional fields, starting with `sourceCid`, and any other key is dropped on a rewrite.
  - `tx.journal` v3 persists `ROLLED_BACK` before removing rollback backups (crash-idempotent rollback cleanup) and leaves `kuboPeers{}` intact. State load and recovery validate the journal with one shared rule (`schemaVersion` present and `2` or `3`, known `kind` and `stage`, a valid `packageName`, correct types and contained paths); a journal that fails it blocks every sync until `--cli journal-quarantine` moves it aside. Pin and MFS operations can precede the local commit. `reconcile` reports remote drift without repairing it.
  - `tx.journal` v3 has two kinds: `apply` (the default when `kind` is absent) for installs and updates, and `append` for legacy diffs (`hints.appendIpfs`). Both require `packageName` and go through `BACKUP_OLD`. An append records its `createdTargets`, `createdDirs` and `.orig` destinations (`origBackups`) **before** it copies anything, and every new target is checked again immediately before the move, so a crash can be rolled back without touching your other files.
  - `PackageService.UnpinScope` (`SUBSCRIPTION_ONLY`, `PUBLISHED_ONLY`, `BOTH`) prevents unpinning a subscription from unpinning a published pack that shares the same ID (GUI passes the specific scope; CLI/RPC default to `BOTH` unless `--scope` / `scope` is set).
  - New subscription IDs may not start with `cid-` (reserved for on-demand packages), contain path separators or be a Windows device name (`CON`, `NUL`, `PRN`, `AUX`, `COM0`–`COM9`, `LPT0`–`LPT9`, any case). An on-demand download whose `cid-<16>` ID already belongs to a subscription, or to a different CID, is refused instead of overwriting the existing record or folder.

### Operator Recovery & Diagnostics

- **Remove a subscription with or without its pins:** `--cli remove --id <id> [--keep-pins] [--allow-offline]` (and the GUI **Remove** confirmation checkbox) removes the subscription and its installed folder. By default it first releases the subscription's Kubo pins and MFS link; `--keep-pins` (checkbox cleared) leaves the pins and MFS on the node, does not contact Kubo, and keeps the per-node pin record as an orphan. `--allow-offline` continues with a warning when Kubo is unreachable.
- **Release leftover pins later:** `--cli unpin --id <id>` (or `ipfs.pinControl` `unpin`) also finds the orphan record that a kept or offline removal left behind, subject to live peer verification, CID resolution and shared ownership checks.
- **`DRIFT_MFS` Keep or Detach:** a foreign entry at a tracked MFS path is kept and flagged by default. `--cli mfs-detach --id <id> [--published]` instead clears only the local MFS tracking (`mfsPath`, `mfsCid`) without touching the remote entry. These are the only two remedies; a forced overwrite does not exist.
- **Corrupt `tx.journal`:** `--cli journal-quarantine` moves a journal that fails validation to `tx.journal.corrupt-<epochMs>` so sync and reconcile can proceed; it refuses a valid journal and never deletes anything.
- **Diagnostic log (`debug_log = true`):** concurrent GUI, daemon and CLI processes share `debug.log` safely (a separate `debug.log.lock` guards the 2 MiB rotation), control and Unicode line-separator characters (`U+2028`, `U+2029`, `U+0085`, bidi controls) are replaced, URL query tokens (`token`, `access_token`, `api_key`, `auth`) and `X-API-Key` values are masked, and lines carry `job=<id>` (async job) or `dl=<n>` (download) so one request's lines can be followed.
- **Diagnostic export:** `--cli diag-export [--out <path>]` prints a sanitized JSON report to stdout, or writes it to a new file outside the data directory. It changes nothing, takes no lock and uploads nothing.
  - *Included:* version, OS, the policy values `seeding`, `include_bga`, `preserve_orig` and `debug_log`; a reconcile summary (`nodeState`, shortened PeerID and CIDs, `installedScope`, drifts); whether `tx.journal` exists and its stage; and the last part of `debug.log` (at most 200 lines and 64 KiB), passed through `DebugLog.sanitize` again.
  - *Never included:* private keys or keystore files, raw `config.toml`, `state.json` or `tx.journal`, auth headers, bearer tokens, environment variable values, URL query tokens, and remote HTTP or Kubo response bodies.

For the normative rules see the [Sync, WAL & State specification](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/04-sync-wal-and-state-spec.md).

---

## 5. State Model & 3-Plane Reconciliation

### 3-Plane Orthogonal Reconcile (`--cli reconcile` / `pack.reconcile`)
Reconcile queries explicit pins with batched multi-arg `pin/ls?type=recursive&arg=...`, followed by `pin/ls?type=direct&arg=...` for the targets that are still missing (64 targets / 6,000-char query chunks with per-target fallback on failed chunks), and targeted `files/stat`. No caller, including `ipfs.pinControl` `list`, ever requests indirect pins, which would make Kubo walk every pinned DAG. A CID that is absent from both answers has no explicit pin:
- **Local plane:** `PackageLifecycle` (`UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`) + `localStatus` (`OK`, `DRIFT`, `MISSING`, `CLEANUP_PENDING`, `RECOVERY_PENDING`) and boolean `localDrift`.
- **Node plane (`NodeReconcileState`):** `UNCHECKED`, `CHECKING`, `ONLINE`, `DEGRADED`, `KUBO_OFFLINE`. Changing `rpc_url`, `seeding`, or `include_bga` resets the GUI badge to `UNCHECKED`.
- **Drift plane (`EnumSet<DriftKind>`, non-masking):** `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY` (checked only for Tier 2 `package` keys via `kuboKeyName` — never for offline `publisher` keys; auditing the configured endpoint also persists `SYNCED_KUBO`/`DRIFT` to `<keyId>.meta.json` outside `L0` while preserving `PENDING_SYNC`, `LOCAL_ONLY`, and `lastUsedAtEpochMs`), `KEY_MISMATCH`, `PEER_CHANGED`, plus `IPNS_PENDING` (a publication with a delegated `ipnsId` whose current CID is not yet published to IPNS: `!ipnsPublished && !ipnsId.isBlank()`) and `RECHECK` (the entry changed while the audit ran; reconcile again).
- **Snapshot-based and lock-free audit:** reconcile loads a short `state.json` snapshot, audits Kubo without holding the data lock, then briefly re-takes the lock and merges only `lastReconciledEpochMs` and a blank `lastActivePeerId`. It never changes installed files, pins, MFS, key material or package records (only non-critical `sync_state` metadata on configured-endpoint audits). If the pin state changed meanwhile, the entry reports `RECHECK` instead of a false drift. Each package entry also reports `installedScope` (`NONE`, `PARTIAL` or `FULL`), so an `index_only` record, a lazily installed song and a full install are distinguishable.

### File 3-Way Tracking & Authoring / Runtime States
- **File (client 3-way SHA-256):** `MANAGED`, `MODIFIED_BY_USER`, `EXCLUDED_BY_POLICY`, `USER_DELETED`, `UNTRACKED` (packaging-ignored files never enter the index).
- **Authoring (publisher, local axis):** `DRAFT` → `INDEXED` → `SIGNED`, then `DIRTY` (a valid signature no longer covers the current files or subpackages) or `INVALID` (corrupt, unsupported, untrusted or mismatching signature). Re-signing returns both to `SIGNED`.
- **Publication (remote axis, independent of authoring):** `UNPUBLISHED` → `UPLOADING` → `CID_COMMITTED` → `PUBLISHED_CID` / `PARTIAL_CID_ONLY` / `PUBLISHED_IPNS`; a failed publish reports `PublishOutcomeReason` `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` or `FAILED`. A package can be `DIRTY` locally while `PUBLISHED_IPNS` remotely.
- **Runtime:** Job (`ACCEPTED` → `RUNNING` → `SUCCEEDED` / `FAILED` / `CANCELLED`), Kubo (`ONLINE` / `DEGRADED` / `OFFLINE`), Seeding (`UNPINNED` / `PINNED_INSTALLED` / `PINNED_FULL`).

---

## 6. CLI Reference (`--cli`)

Every `--cli` command accepts `--data-dir <dir>`, `--game-dir <dir>` and `--locale <locale>`. `--help` (also after a command) prints `{"ok":true,"usage":"..."}` and exits `0`. A command prints exactly one JSON object to stdout (`{"ok": true, ...}` or `{"ok": false, ...}` with non-zero exit code; `verify-sig` returns `valid`, `reason` and `authoring_state`). A `publish` that already stored its CID but failed a later step (IPNS) returns `{"ok": false, "partial": true, "reason": "CANCELLED|REMOTE_OUTCOME_UNKNOWN|FAILED", "partialResult": {...}, "error": "..."}` with the committed `cid` in `partialResult`. Separate launch modes: `--gui` (standalone JavaFX window) and `--stdio` (persistent JSON-RPC daemon).

| Command | Purpose |
| --- | --- |
| `--cli version-check` | Checks Kubo `POST /api/v0/version`. |
| `--cli status` | Reads subscriptions and the last saved peer’s pins offline, with zero Kubo RPCs. `activePeerId` identifies that saved peer. Each subscription includes `mode`, `sourceKind` and `resolvedCid`. |
| `--cli recover` | Recovers a pending `tx.journal` (`apply` or `append`) offline, waiting up to 2,000 ms for the data lock `L0`. |
| `--cli inspect --address <address> \| --id <subscription>` | Reads remote metadata and shows `resolvedCid` without changing trust, files or pins. IPNS resolution uses `nocache=true`. A package in signature format v3 returns the distinct `v3 unsupported; republish with v4` message, the same one that `sync` and the GUI show. |
| `--cli reconcile [--id <id>] [--verify-hashes]` | Runs 3-plane reconciliation against the configured Kubo node and local files. |
| `--cli peer-ack [--confirm-peer <peerId>]` | Explicitly acknowledges the current Kubo PeerID as `lastActivePeerId` (arms `keyExportPendingPeerId` on peer change). |
| `--cli sync [--id <id>]` | Resolves CID/DNSLink/IPNS, verifies signature, and applies 3-way WAL v3 update. |
| `--cli unpin --id <id> [--scope both\|subscription_only\|published_only]` | Removes pins and CID-verified MFS entry for the target package within the requested scope, including an orphan pin record left by a kept-pins removal. Exits 1 on failure. Reports `seedingState`, `verified`, `ownershipReleased` and `peerKnown`. |
| `--cli remove --id <id> [--keep-pins] [--allow-offline]` | Removes a subscription and its installed folder. Releases Kubo pins and MFS first unless `--keep-pins`; `--allow-offline` tolerates an unreachable Kubo. |
| `--cli mfs-detach --id <id> [--published]` | Clears the local MFS tracking of a `DRIFT_MFS` package (or publication) without changing the remote MFS entry. |
| `--cli journal-quarantine` | Moves a corrupt `tx.journal` to `tx.journal.corrupt-<epochMs>`; refuses a valid journal. |
| `--cli diag-export [--out <path>]` | Prints a sanitized, read-only diagnostic report as JSON, or writes it to a new file with `--out`. No changes, no upload. |
| `--cli config-get` / `--cli config-set` | Exports or replaces `config.toml` via JSON stdin (`kubo`, `policy`, optional `ui` with `locale`, `subscriptions`); `config-set` updates only these managed sections and, via TomlJ, preserves existing on-disk comments, blank lines, and unknown keys/tables in `config.toml`. While a journal is pending, `ipfs_root` changes are rejected. State refresh uses the raw snapshot. |
| `--cli scan-local --dir <path>` | Dry-runs local package classification (`chick-pkg.toml`, leaf charts, video BGA and non-video overrides, ignores) and reports `authoring_state`, skipped nested packages (`excluded_nested`, `excludedNestedPackages`) and warnings about decomposed (NFD) file names. Fails if the data directory and package folder overlap. |
| `--cli meta-get --dir <path>` / `--cli meta-save --dir <path>` | Reads (or suggests) and replaces `chick-pkg.toml` metadata via JSON stdin. `meta-get` also returns `absorb_nested` and `source_sha256`. `meta-save` takes `id`, `name`, `version`, `authors` (array), `preserve_stagefile`, optional `event` (blank = key removed), optional `absorb_nested` and optional `source_sha256` (the value from `meta-get`; the save fails if the file changed since). |
| `--cli key-gen --name <displayName> [--scope publisher\|package] [--bind-package <id>]` | Generates an Ed25519 key pair (`<keyId>.meta.json` + `<keyId>.json`) in `<dataDir>/keys/` (default scope `publisher`; `--bind-package` valid for `package` keys; `self` is reserved). |
| `--cli key-list` | Lists public keystore profiles from `.meta.json` (`key_id`, `display_name`, `kubo_key_name`, `key_algo`, `key_format`, `key_scope`, `public_key`, `ipns_id`, `sync_state`, optional `bound_package_id`) or legacy single-file records, excluding secret fields from output. |
| `--cli key-rename --id <keyIdOrName> --name <newDisplayName>` | Renames a key's human-readable `display_name` while keeping `key_id` and `kubo_key_name` immutable. |
| `--cli key-delete --id <keyIdOrName>` | Deletes both `<keyId>.meta.json` and `<keyId>.json` from `<dataDir>/keys/`. |
| `--cli key-export-recovery --id <keyIdOrName> --passphrase-env <ENV>` | Encrypts a key into a 1-line `chickpkg-key-v1:` recovery code (`PBKDF2WithHmacSHA256` + `AES-256-GCM`; passphrase from `<ENV>` ≥ 8 chars). |
| `--cli key-import-recovery --code <code> --passphrase-env <ENV>` | Decrypts, verifies, and imports a `chickpkg-key-v1:` recovery code without overwriting existing keys. |
| `--cli key-import-kubo --name <packageKeyOrId> [--confirm-peer <peerId>]` | Imports a Tier 2 `package` key into Kubo under `kubo_key_name` (idempotent; loopback or HTTPS+Bearer only; `--confirm-peer` required for remote/changed peers; refuses offline `publisher` keys). |
| `--cli sign --dir <path> --key <publisherKey> [--ipns-key <packageKey>]` | Signs a local package offline with a `publisher` key (`--ipns-key` supplies the `package` key's canonical lowercase k51 as `delegated_ipns` and binds that key after the self-check) and writes `chick-pkg-index.json` with the embedded `chick-pkg-sig-v4` signature; reports `authoring_state: "SIGNED"`. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | Verifies the embedded signature locally (`id`, `version`, `package_kind`, `key_scope`, `delegated_ipns`, `files_digest`, `charts_digest`, base binding, `subpackages`). `authoring_state` is `SIGNED`, `DIRTY`, `INVALID` or `INDEXED`; any non-`SIGNED` result exits `1`. |
| `--cli publish --dir <path> --key <publisherKey> [--ipns --ipns-key <packageKey>] [--no-seeding\|--no-mfs] [--allow-republish-change] [--lifetime 8760h] [--confirm-peer <peerId>]` | Signs with the offline `publisher` key (or reuses a still-valid signature), uploads to Kubo with `pin=false` and the explicit `unixfs-v1-2025` import parameters, verifies streamed per-file SHA-256 against the signed index, then pins & links `/chick-pkg/pub/<id>` unless `--no-seeding`/`--no-mfs`, and optionally publishes IPNS via the delegated Tier 2 `package` key (`--ipns --ipns-key`). `--allow-republish-change` permits changing the recorded key(s) or folder of an already published `id`. First CID-only to IPNS promotion with the same publisher and folder needs no override. |
| `--cli lookup [--sha256 <64 hex>] [--md5 <32 hex>] [--include-parent]` | Read-only chart lookup, identical to the `chart.resolve` RPC (no lock, no Kubo, no writes). Prints `status`, `candidates[]` and optional `truncated`. At least one hash is required. |
| `--cli verify-offline --id <id> [--mode full\|non_bga\|installed_only]` | Offline two-stage self-verification of an installed package against its stored index and the signature embedded in it (default `full`), including `delegated_ipns` verification for `ipns://k51...` subscriptions. Prints `status` (`PASS`, `DRIFT`, `INCOMPLETE`, `FAIL`), `detail`, `driftFiles`, `missingFiles` and `tamperedFiles`; `ok` is `true` only for `PASS`, and any other status exits `1`. See the [Publishing Guide](publishing.md#3-signing-keys--2-tier-tuf-lite-delegation). |
| `--cli publish-ipns-only --id <id> --cid <cid> --ipns-key <packageKey> [--lifetime 8760h] [--confirm-peer <peerId>]` | Publishes an already uploaded and recorded CID to IPNS using the bound Tier 2 `package` key without re-uploading (`--key` accepted as legacy fallback). Refuses a CID, key or key binding that does not match the stored publication. |

See also: [Overview & Setup](README.md), [Architecture & UML](architecture-uml.md), [Package Format](package-format.md), [Publishing Guide](publishing.md), [Legacy Table Rules](legacy-table-ipfs.md), [Release Cutline](release-cutline.md).
