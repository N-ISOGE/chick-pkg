# Spec 03 — Host Protocol, Launch Modes & Legacy IPFS Interoperability

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-03` |
| Status | Draft / Implemented in v0.1.0 |
| Schema/Protocol Versions | Host protocol `1` · `tool.json` `manifestVersion` `1` · capabilities `song.download` `[1]`, `library.notify` `[1]`, `chart.resolve` `[1]` |
| Reference Implementation | `tool.json`, `chickpkg.Main`, `chickpkg.rpc.StdioDaemon`, `chickpkg.pkg.ChartDownloadService`, `chickpkg.pkg.ChickPkgConfig`, `chickpkg.json.JsonCodec` |

Conformance language, classes, and versioning rules are defined in the [suite index](./README.md). This spec defines the contract between a **Host** (a rhythm-game launcher or orchestrator) and a **Tool** (`chick-pkg` or a compatible reimplementation). Persistent state, the transaction journal, and Kubo transport are defined in [Spec 04](./04-sync-wal-and-state-spec.md); package and signature formats in [Spec 01](./01-package-format-spec.md) and [Spec 02](./02-signing-and-trust-spec.md).

---

## 1. Process-Isolated External Tool Architecture

### 1.1 Isolation Principles

1. The Tool MUST run as a separate OS process. The Host MUST NOT load Tool classes into its own runtime, and the Tool MUST NOT depend on any Host class, interface, or package. The reference distribution enforces zero `bms/player/beatoraja/` entries in every bundled JAR.
2. All Host ↔ Tool interaction MUST occur through (a) process launch per `tool.json`, (b) the `--stdio` protocol (§2), and (c) absolute file paths the Tool returns. No additional HTTP server, socket, or IPC channel is defined.
3. The `tool.json` manifest MUST declare only the `"rpc"` and `"gui"` launch blocks. It MUST NOT declare an in-process `"panel"` or any Host-class contract.

### 1.2 `tool.json` Manifest

The reference manifest is normative for field names and values:

```json
{
  "manifestVersion": 1,
  "id": "chick-pkg",
  "name": "chick-pkg",
  "version": "0.1.0",
  "lifecycle": "persistent",
  "capabilities": {
    "song.download": [1],
    "library.notify": [1],
    "chart.resolve": [1]
  },
  "rpc": {
    "protocol": [1],
    "command": {
      "windows": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--stdio"],
      "macos":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--stdio"],
      "linux":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--stdio"]
    }
  },
  "gui": {
    "windows": ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
    "macos":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"],
    "linux":   ["${java}", "-cp", "lib/*", "chickpkg.Main", "--gui"]
  }
}
```

| Field | Requirement |
| --- | --- |
| `capabilities["song.download"]` | Lists supported versions of the `download` method (§2.5). |
| `capabilities["library.notify"]` | Lists supported versions of the `library/added` notification (§2.8). |
| `capabilities["chart.resolve"]` | Lists supported versions of the read-only `chart.resolve` method (§2.10). The capability is declared in `tool.json` only. The `initialize` params and result carry no capability list for it, so a Host discovers it from the manifest. |
| `lifecycle: "persistent"` | The Host SHOULD keep one `--stdio` process alive for the session rather than spawning per request. |
| `rpc.command.<os>` / `gui.<os>` | argv arrays. The Host MUST substitute `${java}` with the path of its own Java runtime executable and MUST pass the remaining elements verbatim (no shell interpretation). |

### 1.3 Distribution Layout and Classpath

```text
tools/chick-pkg/
├── tool.json
├── lib/
│   ├── chick-pkg.jar        (Main-Class: chickpkg.Main; Class-Path: gson-2.15.0.jar tomlj-2.2.0.jar)
│   ├── gson-2.15.0.jar
│   └── tomlj-2.2.0.jar
└── licenses/THIRD_PARTY_NOTICES.md
```

1. The Host MUST launch the Tool with the working directory set to the directory containing `tool.json`, so that the relative classpath wildcard `lib/*` resolves.
2. The `lib/` directory MUST contain exactly the three JARs above; the reference build rejects any other `.jar` in the distribution and verifies the two third-party JARs by pinned SHA-256 (see [suite index §5](./README.md#5-external-dependency--codec-isolation)).
3. The `Class-Path` manifest attribute makes `java -jar lib/chick-pkg.jar …` equivalent to the `-cp lib/*` form.

### 1.4 Directory Resolution

The Tool resolves two directories at startup.

**Data directory (`dataDir`)** — holds `config.toml`, `state.json`, `tx.journal`, `keys/`, `indexes/`, `signatures/`, `cache/`, `chick-pkg.lock`, `locks/`, `pending-added.jsonl`, `debug.log`, and `debug.log.lock`. Precedence, first match wins:

1. `--data-dir <dir>` command-line option.
2. `CHICK_PKG_HOME` environment variable (non-blank).
3. `chickpkg.home` Java system property (non-blank).
4. `<cwd>/data` when `<cwd>` is a **tool bundle directory**: its final path segment is exactly `chick-pkg`, its parent's final segment is exactly `tools`, and a grandparent exists.
5. `<user.home>/.chick-pkg`.

All results are made absolute and normalized. `--gui`, `--stdio`, and `--cli` launched from the same bundle therefore share one `dataDir`, serialized by `chick-pkg.lock` (Spec 04 §2.6).

**Game base directory (`gameBaseDir`)** — `--game-dir <dir>` if given; otherwise `<cwd>/../..` when `<cwd>` is a tool bundle directory; otherwise `<cwd>`.

**Placement root (`ipfsRoot`)** — `policy.ipfs_root` from `config.toml` (default `"ipfs"`). An absolute value is used as-is; a relative value is resolved against `gameBaseDir`.

### 1.5 Launch Mode Selection

`chickpkg.Main` accepts exactly one mode. If several are given, precedence is `--stdio` > `--gui` > `--cli <command>`. With no mode, usage text is written to stderr and the process exits with status `2`.

Immediately at startup, before argument parsing, the Tool MUST redirect its language-level standard output (e.g. `System.out`) to stderr and retain a private handle to the real stdout. Only protocol frames (§2) or the single CLI result object (§5) may ever be written to the real stdout. Startup failures in `--stdio` mode MUST leave stdout empty, report the error on stderr and exit nonzero.

---

## 2. `--stdio` Wire Specification (Protocol v1)

### 2.1 Framing

1. **Transport:** the Tool's stdin (Host → Tool) and stdout (Tool → Host), UTF-8 without BOM.
2. **Framing:** newline-delimited JSON (NDJSON). Each frame is one complete JSON-RPC 2.0 object serialized on a single line and terminated by exactly one `\n` (U+000A). Serialized frames contain no raw newline characters.
3. **JSON profile:** strict RFC 8259 as defined in [suite index §5](./README.md#5-external-dependency--codec-isolation): duplicate keys rejected, nesting depth ≤ 64, no trailing content, non-finite numbers rejected. HTML escaping is disabled on output.
4. **Output frame cap:** every Tool → Host line, including its terminating `\n`, MUST be at most **1 MiB (1,048,576 bytes)** of UTF-8. The Tool MUST NOT emit a larger line and MUST degrade oversized results as specified in §2.5.5, §2.7, and §2.9. If the resulting envelope still exceeds the cap (for example, because the request `id` itself is oversized), the Tool logs the refusal to stderr and emits no response; see item 7.
5. **Diagnostics:** all logs, warnings, and stack traces MUST go to stderr (and optionally the diagnostic log, Spec 04 §5.4). The Host SHOULD drain stderr continuously to avoid pipe back-pressure.
6. **Input handling:** blank lines are ignored. A line that is not a valid JSON object is logged to stderr and discarded; the Tool does **not** emit `-32700`/`-32600` responses, so Hosts MUST NOT depend on receiving them. An object without a string `method` is ignored. The `jsonrpc` member is not validated on input; Hosts MUST nevertheless send `"jsonrpc": "2.0"`.
7. **Output encoding of `id`:** the Tool echoes `id` exactly as parsed. Integer ids round-trip as integers and string ids as strings; Hosts SHOULD use one id type consistently because cancellation matches ids by type and value (§2.6). Hosts MUST use ids small enough for every response envelope to fit within the 1 MiB frame cap; the Tool emits no response for a request whose envelope cannot fit even after the degradation steps of §2.5.5 and §3.2.
8. **Output failure:** if writing to stdout fails, the Tool MUST stop reading further requests and begin shutdown.

### 2.2 Concurrency Model

| Lane | Methods | Execution |
| --- | --- | --- |
| Reader | all | Parses and dispatches lines in order. Never blocks on network work, except `shutdown` (§2.7). |
| Download worker (single thread, FIFO) | `download` and the async job `pack.syncNow` | Exactly one at a time. Both hold `L0` across their transfer and pin steps, so the Tool serializes them in arrival order instead of letting them collide on `L0`. |
| Maintenance worker (single thread, FIFO) | async control jobs: `pack.reconcile`, `ipfs.pinControl` `pin` and `unpin` | Exactly one job at a time, independent of the download worker. The reconcile audit runs outside `L0`. Ownership changes can hold `L0` during Kubo calls, so a download can still wait or time out on the shared lock. |
| Control pool (2 threads) | `ipfs.healthCheck`, `chart.resolve`, `ipfs.pinControl` `list` | Answered within the 9-second control deadline (§2.9.4); the deadline does not guarantee that the underlying operation is cancelled. `chart.resolve` never queues behind a running download (§2.10). |

The Tool advertises `maxConcurrent: 1` in `initialize`, which counts `download` requests. Hosts MAY pipeline several `download` requests; they are processed sequentially in arrival order on the download worker, together with any `pack.syncNow` job. Maintenance jobs run on their own worker (FIFO, one at a time), so the Tool never serializes them with downloads in its own queues. Both kinds of work still write the same persistent state, and cross-process mutation (GUI, CLI, daemon) is serialized by the data lock `L0`. Every writer waits for `L0` with a bounded backoff (25 ms polls up to 2,000 ms) before it fails (Spec 04 §2.6). `download` and `pack.syncNow` hold `L0` across their transfer; maintenance jobs, the GUI and the CLI hold it only for short sections. `download` reports a lock that stays busy as `-32004` (§2.5.2 step 1); within one daemon this happens only when another process (GUI or CLI) holds `L0`. Long network operations (reconcile audits, publication upload and `name/publish`) run outside `L0`, and a publication serializes only against other publications of the same IPNS ID (`L1`, Spec 04 §2.6).

### 2.3 Method Summary

| Method | Kind | Direction | Section |
| --- | --- | --- | --- |
| `initialize` | request | Host → Tool | §2.4 |
| `download` | request | Host → Tool | §2.5 |
| `chart.resolve` | request | Host → Tool | §2.10 |
| `download/progress` | notification | Tool → Host | §2.5.4 |
| `$/cancelRequest` | notification | Host → Tool | §2.6 |
| `shutdown` | request | Host → Tool | §2.7 |
| `library/added` | notification | Tool → Host | §2.8 |
| `ipfs.healthCheck`, `pack.syncNow`, `pack.reconcile`, `ipfs.pinControl` | request | Host → Tool | §2.9 |
| `chickpkg/jobStatus` | notification | Tool → Host | §2.9.3 |

Any other method: requests receive `-32601` `Method not found: <method>`; notifications are ignored.

### 2.4 `initialize`

The Host MUST send `initialize` as the first request.

**Params**

| Field | Type | Req. | Semantics |
| --- | --- | --- | --- |
| `protocolVersion` | integer | SHOULD | Hosts MUST send integer `1`. The reference daemon treats an absent or non-integral value as unspecified (§2.4 behavior 1). |
| `bmsRoots` | string[] | SHOULD | Song-library root directories the Host scans. Non-string and blank entries are ignored. Relative entries are resolved against the Tool's working directory. |
| `capabilities.libraryAdded` | boolean | MAY | `true` opts in to `library/added` (§2.8). Any other value or absence disables it for the session. |

**Behavior**

1. Hosts MUST send integer `1`. The reference daemon treats an absent or non-integral `protocolVersion` (string, fraction) as unspecified. For a parsed signed 64-bit integer it compares the low 32 bits against `1`; any other result is answered `-32602` `Unsupported protocolVersion: <n>`, after which the Host SHOULD disable the Tool for the session without restart loops. Consequently `4294967297` is also accepted by the reference daemon; Hosts MUST NOT rely on this. The exact-integer version gate of the [suite index §4.2](./README.md#42-fail-closed-version-gates) does not apply to this handshake.
2. The Tool computes `ipfsRootCovered`: `true` iff some normalized absolute `bmsRoots` entry equals `ipfsRoot` or is a path-component ancestor of it (component-wise prefix, not string prefix). If not covered, the Tool MUST log a warning to stderr; downloads still proceed, but the Host will not index returned paths unless it scans `ipfsRoot`.
3. An `IOException` during configuration inspection MUST NOT fail `initialize`; it is logged to stderr and `ipfsRoot`/`ipfsRootCovered` are omitted from the result. Unchecked failures (for example, invalid path construction or malformed legacy JSON) are not covered by this handler.

**Result**

```json
{"maxConcurrent": 1, "recoveryPending": false, "ipfsRoot": "/abs/game/ipfs", "ipfsRootCovered": true}
```

**Pending recovery.** `handleInitialize` reports `recoveryPending` from the presence of `tx.journal` without executing WAL recovery. While true, the Tool MUST defer the outbox drain. Otherwise the following delivery rule applies.

**Post-response outbox flush.** After sending the result, if `libraryAdded` was negotiated, the Tool MUST attempt to drain the pending outbox (`<dataDir>/pending-added.jsonl`) and emit its paths as `library/added` (§2.8). A lock or I/O failure may defer delivery.

### 2.5 `download` (`song.download` v1)

Requests that the Tool make a chart identified by hash available on disk.

#### 2.5.1 Params

| Field | Type | Req. | Semantics |
| --- | --- | --- | --- |
| `sha256` | string (hex) | one of | Requested chart SHA-256. Case-insensitive. |
| `md5` | string (hex) | one of | Requested chart MD5 (legacy lookup key only). Case-insensitive. |
| `hints.ipfs` | string | MAY | Package source: CID, `ipfs://<cid>`, `/ipfs/<cid>`, `ipns://<name>`, `/ipns/<name>`, `k51…`/`k2k4…` IPNS key, `_dnslink.<domain>`, or bare `<domain>` (DNSLink). Normalization rules are given in §2.5.2 step 5.1. |
| `hints.appendIpfs` | string | MAY | Diff payload source (same address forms). |
| `hints.parentMd5` | string[] | MAY | MD5s of base charts identifying the folder an `appendIpfs` diff extends. Non-string and blank entries are ignored. Order is significant (first local match wins). |
| `hints.url` | string | MAY | HTTP fallback location; echoed as `error.data.fallbackUrl` (§3.2). Never fetched by the Tool. |

At least one of `sha256` / `md5` MUST be non-blank; otherwise the Tool MUST respond `-32602` `sha256 or md5 is required`. A `download` without `id` is ignored.

**Hash matching.** A file matches iff it is a regular file of at most **16 MiB** and: if `sha256` is non-blank, its SHA-256 equals `sha256` (case-insensitive) — `md5` is then not consulted; otherwise its MD5 equals `md5`. The hash is computed over the file bytes at request time. An index entry, a recorded hash or a cached stat alone never satisfies a request.

**Chart paths.** A file is a chart iff its name ends (case-insensitively) with `.bms`, `.bme`, `.bml`, `.pms`, or `.bmson`.

#### 2.5.2 Resolution Algorithm

```mermaid
flowchart TD
    A[download request] --> B{sha256 or md5 present?}
    B -- no --> E1[-32602]
    B -- yes --> C[Acquire data lock<br/>25 ms polls up to 2 s<br/>offline WAL recovery]
    C -- still held --> E5[-32004 data lock busy]
    C --> D{Local chartHashIndex hit<br/>and fresh hash verified?}
    D -- yes --> R1[result files: hit path<br/>zero Kubo RPC]
    D -- no --> X{Stored subscription index<br/>lists the chart?}
    X -- yes --> Y[Open Kubo<br/>lazy song-unit install<br/>StagingVerifier + PARTIAL_APPLY]
    Y --> R3[result files: song charts<br/>no library/added]
    X -- no --> F{hints.ipfs or hints.appendIpfs?}
    F -- no --> E2[-32001 zero Kubo RPC]
    F -- yes --> G[Open Kubo, WAL recovery]
    G --> H{hints.ipfs?}
    H -- yes --> I[Resolve, verify signature,<br/>3-way diff, WAL apply<br/>verify staged hash only without append]
    H -- no --> J
    I --> J{hints.appendIpfs?}
    J -- no --> M
    J -- yes --> K[Locate base folder<br/>package dir or parentMd5]
    K -- none --> E3[-32002]
    K --> L[Stage diff, verify hash,<br/>commit with .orig backups]
    L --> M{Any committed chart matches?}
    M -- no --> E4[-32001]
    M -- yes --> R2[result files]
```

1. **Lock and recover.** The Tool MUST acquire the data lock, reject a symlinked or reparse-point `ipfsRoot`, create it if absent, and run journal recovery without contacting Kubo (Spec 04 §2). `download` waits for a held lock with the bounded backoff of Spec 04 §2.6 item 2. It polls every **25 ms** for up to **2,000 ms** and checks cancellation before each attempt. Only the "operation already in progress" refusal of Spec 04 §2.6 is retried, and any other I/O failure ends the wait at once. If the lock is still held at the deadline, the Tool MUST respond `-32004` `Data lock busy: another chick-pkg write still holds it after 2000 ms` with `fallbackUrl` (§3.2). A cancellation during the wait is answered `-32800`. CLI and GUI writes use the same backoff and report the lock-busy error of Spec 04 §2.6, and `chart.resolve` never takes the lock (§2.10).
2. **Local index first.** For each package record, look up `chartHashIndex["sha256:" + lower(sha256)]`; consult `chartHashIndex["md5:" + lower(md5)]` only if the SHA-256 lookup returned no relative path. If the selected file exists under `<ipfsRoot>/<record.name>/` and re-verifies (§2.5.1), respond immediately with that path. If the selected path fails re-verification, continue with the next record; MD5 is not retried after a stale SHA-256 index hit, and a non-blank `sha256` always controls verification. No Kubo RPC is made. The hash is re-verified against the file bytes (§2.5.1, at most 16 MiB) on every request.
3. **Stored subscription indexes.** If the local index misses, the Tool MUST look for the requested hash in the verified generations stored by subscription sync (`<dataDir>/indexes/<id>.json`, Spec 04 §3.6) before it considers any hint.
   1. *Candidates.* Read every stored generation. A generation of a disabled subscription, and an unreadable or invalid generation, is skipped and never resolves a chart. Order the rest deterministically: signed generations first, then the order of the subscription in `config.toml`, then the package ID (string order).
   2. *Eligibility.* A generation qualifies only when a package record with a nonblank name exists for its ID, its root CID is a valid CID, a nonblank recorded `resolvedCid` equals that root CID, and, when the record has a `trustedIpnsId`, the generation is signed by exactly that signer.
   3. *Match.* The first `charts[]` entry of the first qualifying generation whose `sha256` equals the requested `sha256` is the match. Only when `sha256` is blank is `md5` compared with the chart's `md5`. `md5` is never a fallback when `sha256` is present, and `org_md5` parent hints never select a download.
   4. *Lazy song-unit install.* The Tool MUST fetch only the files of the matched chart's song unit: every indexed file directly in the chart's directory or below it, or every root-level file for a chart at the package root, excluding reserved metadata paths. It plans the 3-way diff of Spec 04 §1 against the recorded files of that unit, opens Kubo, and applies the plan with **PARTIAL_APPLY** (Spec 04 §2.2) from the stored root CID. Under `policy.seeding = installed_only` the apply adds direct pins for the installed song and never links MFS; under `none` it adds nothing, and under `full_pack` it skips seeding with a warning (Spec 04 §2.2).
   5. *Verification.* A `StagingVerifier` MUST confirm that the staged (or already present) chart matches the requested hash before any commit. Otherwise the Tool MUST respond `-32001` `Indexed song did not contain requested chart hash` and leave no trace (§3.3). After the commit it re-verifies the installed chart and responds `-32001` `Installed song did not contain requested chart hash` on a mismatch.
   6. *Result.* The matched chart path is returned first, followed by the other charts the apply added or updated, in `download.result.files` only. The Tool MUST NOT append those paths to `pending-added.jsonl` and MUST NOT emit `library/added` for them (§2.8).
   7. *Failure.* On any failure the Tool attempts journal recovery before rethrowing, and the error maps through §3.2.
4. **Fast not-found.** If neither `hints.ipfs` nor `hints.appendIpfs` is non-blank, respond `-32001` `No IPFS hint or subscribed package match for requested chart`. No Kubo RPC is made, and the Tool MUST NOT even open a Kubo connection.
5. **Package hint (`hints.ipfs`).** This is the legacy path (§4).
   1. Resolve the address; non-CID forms go through `name/resolve` (Spec 04 §4). Addresses are trimmed. `ipfs://` and `ipns://` are recognized case-insensitively and any suffix beginning with `/`, `?`, or `#` is stripped. Embedded `/ipfs/` and `/ipns/` path components are recognized. A leading `_dnslink.` is stripped before name resolution. A `name/resolve` response is accepted when its `Path` parses as a CID.
   2. The on-demand package id and folder name MUST be `cid-` + the first 16 characters of the resolved CID. Remote metadata (`chick-pkg.toml` `name`, manifest `name`) MUST NOT select the folder, preventing a remote package from hijacking an existing folder.
   3. The record's `origin` is `ON_DEMAND` unless an existing record already carries an origin.
   4. For `ipns://<package-k51>`, the Tool MUST apply the same two checks as `syncOne` (Spec 02 §5.2). Require `chick-pkg-sig.json` and match the non-empty canonical lowercase base36 `delegated_ipns` to the package pointer. Verify the v3 signature under a distinct offline `publisher` and enforce the record’s publisher pin or TOFU on first contact. A missing signature also fails for any previously trusted signer.
   5. Read metadata in this order: `chick-pkg-index.json` (Spec 01 §6), else `chick-pkg.toml` (Spec 01), else `chick-pkg.json`, else a plain legacy tree (§4). A signed package MUST have one of the three manifests; signatures are verified per Spec 02.
   6. Compute the 3-way plan and apply it through the WAL (Spec 04 §1–§2). When `hints.appendIpfs` is absent, the apply MUST run with the staging verifier of §3.3.
6. **Diff hint (`hints.appendIpfs`).** Processed after step 5 per §4.3.
7. **Final match.** Collect charts as follows: a local index hit returns only the matched path; a base-package download collects charts from the package tree; an append-only request collects only the charts committed from the diff; a combined request unions the base and diff chart lists. Deduplicate, and prioritize matching paths before the 10,000-entry cap of §2.5.3. If none match, respond `-32001` `Downloaded IPFS content did not contain requested chart hash`.
8. **Recovery on failure.** On-demand downloads run journal recovery offline before the local lookup and again after opening Kubo when a remote hint is needed. When an on-demand WAL apply throws an error, the Client immediately attempts `updater.recoverIfNeeded()` and attaches any recovery failure as a suppressed exception on the original error before rethrowing (`tx.journal` remains for the next recovery only if that immediate recovery fails or the process terminates before it runs); staging-verifier failures also explicitly attempt cleanup (Spec 04 §2.3).

#### 2.5.3 Result

```json
{"files": ["/abs/game/ipfs/cid-bafybeigdyrzt5sf/song/hyper.bms", "..."]}
```

1. `files` MUST be absolute normalized paths. Matching charts MUST come first, followed by the other charts collected per §2.5.2 step 7, deduplicated, capped at **10,000** entries.
2. Returned paths remain owned by the Tool under `ipfsRoot`. The Host MAY read and index them; it MUST NOT move, rename, or delete them. The Host SHOULD independently re-verify the chart hash before updating its song database. For the indexed route of §2.5.2 step 3 the list holds the matched chart first and then the other charts of the same song unit that the apply added or updated. Those paths are delivered here and only here (§2.8 item 5).

#### 2.5.4 `download/progress`

```json
{"jsonrpc":"2.0","method":"download/progress","params":{"id":7,"receivedBytes":1048576,"message":"Downloading from IPFS"}}
```

`params.id` echoes the request id. `receivedBytes` is the byte count of the current transfer (cumulative across files during a package apply; per file while staging an append diff). Notifications for one request MUST be spaced at least **100 ms** apart; none is guaranteed.

#### 2.5.5 Oversized Results

If the full `files` result would exceed the frame cap, the Tool MUST retry with only the matching charts; if that still exceeds the cap, it MUST respond `-32004` `Download response exceeded 1 MiB protocol frame limit` (with `fallbackUrl` per §3.2). If that error envelope also exceeds the cap, §2.1 item 7 applies.

### 2.6 `$/cancelRequest`

```json
{"jsonrpc":"2.0","method":"$/cancelRequest","params":{"id":7}}
```

1. Notification; never answered.
2. The Tool looks up `params.id` among in-flight `download` request ids (same JSON type and value), then, if `params.id` is a string, among async control `jobId`s (§2.9.2).
3. A `download` whose cancellation is observed as a cancellation exception MUST be answered `-32800` `Download cancelled` without `fallbackUrl`. A job whose cancellation or interruption is observed emits `chickpkg/jobStatus` with `jobState: "CANCELLED"`.
4. Cancellation is cooperative and checked only at selected boundaries: work already committed by the WAL remains committed; a cancellation observed before `COMMITTED` leads to rollback (Spec 04 §2). A cancellation arriving after the last applicable checkpoint may still permit commitment and a success response. Cancelling an unknown or completed id is a no-op. Queued tasks that are interrupted or discarded during a forced shutdown are not guaranteed a terminal response.

### 2.7 `shutdown` (Two-Phase)

`shutdown` is processed on the reader lane. The Tool MUST stop accepting new lines and then:

| Phase | Budget | Action |
| --- | --- | --- |
| 1. Graceful drain | 250 ms | Stop accepting worker tasks; wait for the download worker and the maintenance worker to become idle (one shared budget). |
| 2. Cancel downloads | 1,750 ms | Cancel all in-flight `download` tokens; wait again. |
| 3. Cancel jobs | 1,500 ms | Cancel all async job tokens, interrupt both workers; wait again. |

Each wait is entered only if a worker is still busy; the three conditional waits share a single unified shutdown budget of **5,000 ms** (`SHUTDOWN_BUDGET_MS`) with the control pool. The Tool responds `{}` (if the request had an `id`), drains remaining control requests within the remaining shutdown budget (sending a single timeout error for any unanswered control request when the budget expires), and forces executor shutdown before exiting. The Host SHOULD allow at least 5 s before forcibly terminating the process.

**stdin EOF** (without `shutdown`): the Tool MUST stop reading, cancel in-flight downloads and jobs, and drain active control requests and workers within the same shared **5,000 ms** shutdown budget before exiting. Inbound lines exceeding **1 MiB** are discarded through the next newline without emitting a response (logged via `DebugLog`). Interrupted transactions are recovered by the WAL on the next recovery operation.

### 2.8 `library/added` (`library.notify` v1)

```json
{"jsonrpc":"2.0","method":"library/added","params":{"files":["/abs/path/a.bms","/abs/path/b.bme"]}}
```

1. Emitted only when the Host set `capabilities.libraryAdded: true`.
2. **Outbox.** Subscription syncs performed by any mode (`--cli sync`, GUI, `pack.syncNow`) append the accumulated newly added or updated chart paths, one absolute path per line, to `<dataDir>/pending-added.jsonl` under the data lock, after the entire selected sync loop completes successfully. Despite its extension the outbox is plain newline-delimited text. A lock or I/O failure may defer delivery.
3. **Delivery.** The outbox is drained (read and deleted under the data lock) only by a successful `initialize` that negotiated `libraryAdded` and reported `recoveryPending: false`, including a later `initialize` within the same process. Paths added by `pack.syncNow` during a session are therefore delivered at a subsequent successful `initialize`, which may be the next session's. Delivery is at-most-once.
4. **Chunking.** Paths are split across as many notifications as needed so that each line holds at most **10,000** paths and at most **1 MiB** including `\n`. A single path whose own frame would exceed 1 MiB is dropped.
5. `download` results, including the charts that a lazy song-unit install (§2.5.2 step 3) adds, are delivered in the `download` response, not via `library/added`. Such an install MUST NOT append anything to `pending-added.jsonl`.

### 2.9 Control Extensions

#### 2.9.1 Methods

| Method | Params | Mode | Result |
| --- | --- | --- | --- |
| `ipfs.healthCheck` | — | sync | `{"healthy": bool, "version": str, "endpoint": str, "nodeState": "ONLINE"\|"DEGRADED"\|"OFFLINE"}` |
| `pack.syncNow` | `id` or `subscriptionId` (optional) | async | job result `{"packages": n, "warnings": [≤20 strings]}` |
| `pack.reconcile` | `id`/`subscriptionId` (optional), `verifyHashes` (boolean, optional) | async | job result = `ReconcileReport` (Spec 04 §5) |
| `ipfs.pinControl` | `action: "list"`, optional `cid` | sync | Merged `Keys` object from explicit `pin/ls?type=direct` and `pin/ls?type=recursive` calls (`recursive` wins on key overlap; indirect pins are omitted and `type=all` is never used) plus `seedingStates` (`recursive` → `PINNED_FULL`, `direct` → `PINNED_INSTALLED`) and, if `cid` given, `seedingState` (default `UNPINNED`) |
| `ipfs.pinControl` | `action: "unpin"`, `id`/`subscriptionId`, optional `scope` | async | job result (rule 5) `{"ok", "id", "seedingState": "UNPINNED"\|"SHARED"\|"DRIFT_MFS"\|"UNKNOWN", "pinsRemoved", "mfsRemoved", "mfsDriftBlocked", "verified", "ownershipReleased", "peerKnown", "warning"}` |
| `ipfs.pinControl` | `action: "pin"`, `cid` | async | job result `{"ok": true, "cid", "seedingState": "PINNED_FULL"}` |
| `ipfs.pinControl` | `action: "unpin"`, `cid` (no `id`) | async | job result (rule 5) `{"ok", "cid", "seedingState": "UNPINNED"\|"PINNED_FULL"\|"PINNED_INSTALLED"\|"UNKNOWN", "verified", "pinKind"}` |

Rules:

1. The selected target is `id` when it is a string, otherwise `subscriptionId`. For `pack.syncNow`/`pack.reconcile`, the Tool MUST respond `-32602` `Invalid subscription id` when a target key is explicitly supplied and the selected value is null or blank. Omitting both keys targets all enabled subscriptions (sync) or all records (reconcile).
2. `scope` applies only to ID-based unpin and is ignored elsewhere. It is case-insensitive: `both` (default when absent or `null`), `subscription_only`/`subscription`, `published_only`/`published`. Any other value, or a non-string, MUST yield `-32602`. Scoped unpin semantics are defined in Spec 04 §4.6.
3. For `ipfs.pinControl`: `list` uses an optional string `cid` without CID validation. `unpin` uses a non-blank selected ID (rule 1) in preference to any `cid`, and that ID enables `scope` parsing; otherwise a valid raw `cid` may be used. `pin` requires a valid `cid`. A `cid` used for `pin` or raw `unpin` MUST match the CID grammar of Spec 04 §4.1. Anything else MUST yield `-32602` `Expected list, pin or unpin with a valid target`.
4. Raw `cid` unpin MUST be refused when ownership protection applies (Spec 04 §4.5); because it runs as a job (rule 5), the refusal ends the job `FAILED` with an explanatory message. With a known PeerID the check covers that peer's ownership records, all `legacyUnattributed` records, and all publication CIDs; with an unknown PeerID it additionally checks package mirrors and every peer. Ownership recorded solely against another known peer does not block raw unpin on the current peer. It waits at most 2 s for the data lock. A raw `pin` is not recorded as owned by any package.
5. **Unpin is an asynchronous job.** `ipfs.pinControl` `unpin` (by ID or by raw `cid`) is accepted at once (§2.9.2) and runs on the maintenance worker (§2.2), because it takes the data lock and talks to Kubo and must not be abandoned by the 9-second control deadline of §2.9.4. It ends with `chickpkg/jobStatus` `SUCCEEDED` or `FAILED` (§2.9.3). The result reports what actually happened and MUST NOT claim `UNPINNED` unless the pins were released:
   - *By ID.* `ok` is `false` and `seedingState` is `UNKNOWN` for an unknown target or an unavailable PeerID. `seedingState` is one of `UNPINNED`, `SHARED` (a released CID is still claimed by another record), `DRIFT_MFS` (a foreign MFS entry was kept) or `UNKNOWN` (Spec 04 §4.6). `peerKnown`, `ownershipReleased` and `verified` carry the three facts defined there, and `warning` is a string that is empty when there is nothing to report. A job that finished its inspection with `ok: false` still ends `SUCCEEDED`, so a Host MUST read `ok` and `seedingState`, not only the job state.
   - *By raw `cid`.* After removing the pin the Tool inspects it again via explicit `type=recursive` then `type=direct` probes (never `type=all`, so indirect-only CIDs report `ABSENT`). `seedingState` is `UNPINNED` when it is absent, `PINNED_FULL` or `PINNED_INSTALLED` when a recursive or direct pin remains, and `UNKNOWN` otherwise. `ok` is `true` only when the pin is absent, `pinKind` is the inspected kind (`ABSENT`, `RECURSIVE`, `DIRECT`, defensive `INDIRECT` if a node unexpectedly returns one, or `UNKNOWN`), and `verified` is `false` only when the kind could not be determined.

#### 2.9.2 Async Acceptance

Async methods MUST respond immediately:

```json
{"accepted": true, "jobId": "6f1c…", "jobState": "ACCEPTED"}
```

`jobId` is a UUID string, cancellable via `$/cancelRequest` (§2.6).

#### 2.9.3 `chickpkg/jobStatus`

```json
{"jsonrpc":"2.0","method":"chickpkg/jobStatus","params":{"jobId":"6f1c…","status":"completed","jobState":"SUCCEEDED","result":{"packages":1,"warnings":[]}}}
```

```mermaid
stateDiagram-v2
    [*] --> ACCEPTED: response
    ACCEPTED --> RUNNING: status "running"
    RUNNING --> SUCCEEDED: status "completed" + result
    RUNNING --> FAILED: status "failed" + error
    RUNNING --> CANCELLED: status "cancelled" + error
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

| `params` field | Semantics |
| --- | --- |
| `jobId` | From the acceptance response. |
| `status` | `running`, `completed`, `failed`, `cancelled`. |
| `jobState` | `RUNNING`, `SUCCEEDED`, `FAILED`, `CANCELLED` (`ACCEPTED` appears only in the acceptance response). |
| `result` | Present only on `SUCCEEDED`. |
| `error` | Present on `FAILED`/`CANCELLED`; sanitized message (§3.1). |
| `truncated` | `true` when `result` was dropped because the frame would exceed 1 MiB. |

A job is `CANCELLED` when it ended by cancellation or interruption; any other exception yields `FAILED`.

#### 2.9.4 Control Deadline Budget

Synchronous control calls MUST be answered within **9 seconds** of dispatch. On expiry the Tool MUST respond `-32003` `Control request timed out`; a late completion MUST NOT produce a second response. The daemon schedules the timeout response after nine seconds and suppresses subsequent responses using an atomic completion flag. It calls `Future.cancel(false)`, so a running operation is not guaranteed to stop after the timeout response. This is why only read-only operations (`ipfs.healthCheck`, `chart.resolve`, `ipfs.pinControl` `list`) are synchronous controls: every operation that mutates pins or state is an asynchronous job (§2.9.2). Kubo control requests within that budget use a 10-second HTTP timeout and a 3-second connect timeout (Spec 04 §4.1). A synchronous result exceeding the frame cap MUST be answered `-32004` `Control response too large`. Any other exception from a synchronous control call is answered `-32003`, except a policy refusal, which is answered `-32002`.

### 2.10 `chart.resolve` (`chart.resolve` v1)

A read-only lookup that tells the Host where a chart hash is available, without installing anything. A Host SHOULD call it before `download` to choose a source. It is advertised by `capabilities["chart.resolve"]` in `tool.json` (§1.2). A request without `id` is ignored.

#### 2.10.1 Params

| Field | Type | Req. | Semantics |
| --- | --- | --- | --- |
| `sha256` | string (hex) | one of | Requested chart SHA-256, exactly 64 hexadecimal digits. Case-insensitive, trimmed. |
| `md5` | string (hex) | one of | Requested chart MD5, exactly 32 hexadecimal digits. Case-insensitive, trimmed. |
| `includeParent` | boolean | MAY | Default `false`. `true` also reports diff charts that name the requested `md5` as a base chart. |

A blank string counts as absent. The Tool MUST respond `-32602` for each of the following. The messages are `sha256 and md5 must be strings`, `includeParent must be a boolean`, `sha256 must be 64 hex characters`, `md5 must be 32 hex characters` and `sha256 or md5 is required`. A malformed `md5` is rejected even when a valid `sha256` accompanies it. When `sha256` is present it alone selects direct matches. There is no `md5` fallback for direct matches (§2.5.1).

#### 2.10.2 Behavior

`chart.resolve` runs on the control pool (§2.2) under the 9-second control deadline (§2.9.4), so a running or queued `download` never delays it. The Tool MUST NOT take `chick-pkg.lock`, run journal recovery, contact Kubo or any network, or write any file, including the stat cache and `state.json`. The lookup proceeds as follows.

1. If `<dataDir>/tx.journal` exists, respond `stale_local` at once.
2. Read `config.toml`, `state.json` and the stored generations (Spec 04 §3.6) as one snapshot. A transient filesystem failure, for example a sharing violation while another process replaces a file, is retried twice at 15 ms intervals. If it still fails the result is `stale_local`. Any other read failure is answered `-32003`.
3. *Local candidates.* For each package record, locate the chart through `chartHashIndex` (`sha256:<hex>` when `sha256` is given, otherwise `md5:<hex>`). The file MUST exist under `<ipfsRoot>/<record.name>/` and its bytes MUST match the hash now (§2.5.1). Report it as a `direct` candidate.
4. *Index candidates.* Walk the stored generations in the order of §2.5.2 step 3.1. Each chart whose `sha256` matches (or whose `md5` matches when `sha256` is absent) is a `direct` candidate. When `includeParent` is `true` and `md5` is present, each chart whose `org_md5` contains `md5` is a `parent` candidate. Parent candidates follow all direct candidates.
5. Check `tx.journal` a second time. If it now exists, respond `stale_local`, because a writer started while the snapshot was read.
6. `status` is `local_hit` if any local candidate exists, otherwise `index_hit` if any candidate exists, otherwise `not_found`.

#### 2.10.3 Result

```json
{"status": "index_hit", "candidates": [{"packageId": "sample-pack", "relativePath": "song/hyper.bms", "kind": "direct", "rootCid": "bafy…", "signed": true, "stale": false}], "truncated": true}
```

| Member | Semantics |
| --- | --- |
| `status` | `local_hit`, `index_hit`, `not_found` or `stale_local`. `stale_local` always carries an empty `candidates` list. |
| `candidates[]` | At most **32** entries, in the order of §2.10.2. |
| `candidates[].packageId` | The subscription or package ID. |
| `candidates[].relativePath` | Chart path relative to the package root. It is never an absolute path. |
| `candidates[].kind` | `direct` or `parent`. |
| `candidates[].rootCid` | Omitted when blank. For a local candidate, the recorded `lastCid`. For an index candidate, the root CID of the stored generation. |
| `candidates[].signed` | `true` when the record carries a verified `signedFilesDigest`, or the stored generation is signed. |
| `candidates[].stale` | `true` when the record or generation was kept after a failed resolution (Spec 04 §1.8 step 2). |
| `truncated` | Present and `true` only when candidates were dropped by the cap of 32 or by the frame cap below. |

If the response frame would exceed 1 MiB (§2.1 item 4), the Tool MUST repeatedly halve the candidate list, mark the result `truncated`, and retry until the frame fits. A candidate is a pointer, not a file. The Host MUST call `download` to obtain absolute paths, and `download` re-verifies the hash (§2.5).

---

## 3. Error Contract and Zero-Trace Verification

### 3.1 Error Object

```json
{"jsonrpc":"2.0","id":7,"error":{"code":-32001,"message":"…","data":{"fallbackUrl":"https://example.org/song.zip"}}}
```

`message` MUST be sanitized: ASCII control characters (U+0000–U+001F and U+007F) replaced by spaces, trimmed, truncated to **200** characters; a missing message becomes `"Error"`. Messages are informative and MUST NOT be parsed.

### 3.2 Error Codes

| Code | Name | Raised for | `fallbackUrl` |
| --- | --- | --- | --- |
| `-32601` | Method not found | Unknown request method. | no |
| `-32602` | Invalid params | Unsupported `protocolVersion`; `download` without hashes; invalid `chart.resolve` params (§2.10.1); invalid subscription id; invalid `scope`; invalid `pinControl` target. | no |
| `-32001` | Not found | No local match, no stored index entry and no hint; downloaded or staged content lacks the requested hash; an indexed song lacks the requested hash. | download only |
| `-32002` | Policy refused | `appendIpfs` without a resolvable base folder; refusing to overwrite a base-folder file when `.orig` backups are disabled or the target is not a regular file. | download only |
| `-32003` | Kubo / network | Transport-level Kubo failure (socket, DNS, HTTP timeout, protocol, TLS, stalled stream, Kubo HTTP error); control deadline expiry; any other synchronous control failure. | download only |
| `-32004` | Placement / validation | Any other `download` failure: path safety, manifest or signature validation, size limits, data-lock contention (after the 2,000 ms backoff of §2.5.2 step 1), filesystem errors, internal errors, oversized responses. | download only |
| `-32800` | Cancelled | Request cancelled via `$/cancelRequest` or shutdown. | **never** |

1. **Fallback chaining.** For `download` errors `-32001`…`-32004`, the Tool MUST include `error.data.fallbackUrl` iff `hints.url` begins with `http://` or `https://` (case-sensitive). Hosts and orchestrators SHOULD treat such errors as "continue the fallback chain" and `-32800` as "stop the chain". If an error frame with `data` would exceed the frame cap, the Tool MUST resend it without `data`; if the envelope still exceeds the cap (for example, because of an oversized request id), §2.1 item 7 applies and no response is emitted.
2. **Additive stability.** Codes and their meanings MUST NOT change within protocol v1. New conditions MUST map onto an existing code or a newly reserved code; Hosts MUST treat unknown negative codes as non-retryable failures.
3. `-32700` and `-32600` are never emitted (§2.1).
4. The `-32003`/`-32004` split for `download` is a retry hint derived from the failure cause chain (exception type, then message keywords). Hosts MUST NOT depend on it for anything stronger than retry policy.

### 3.3 Pre-Commit Zero-Trace Hash Verification

For a standalone `hints.ipfs` download, the Tool MUST verify that the requested chart hash is satisfiable **before** committing anything. The `StagingVerifier` runs after every planned file is fetched into `<ipfsRoot>/.staging-<name>/payload/` and before stage `BACKUP_OLD` (Spec 04 §2.2):

1. Candidates are all chart files in the staged payload plus existing chart files in the target folder whose relative paths (case-insensitive) are neither downloaded nor deleted by the plan.
2. If any candidate matches (§2.5.1), the apply proceeds.
3. Otherwise the Tool MUST delete the staging tree and `tx.journal` and respond `-32001`. The target folder, `state.json`, Kubo pins, and MFS MUST be left exactly as before the request ("zero trace").

The lazy song-unit install of §2.5.2 step 3 gives the same guarantee with a narrower check. Its `StagingVerifier` accepts only the indexed chart path, either staged or already in the package folder, and requires that file's hash to match. A mismatch ends in `-32001` with zero trace.

For `hints.appendIpfs`, the staged diff payload MUST be verified (§4.3 step 4) before the base folder is touched, with the same zero-trace guarantee for the diff.

*Implementation note:* when a single request carries **both** `hints.ipfs` and `hints.appendIpfs`, the package apply runs without the staging verifier (the requested chart may live in the diff), so the package may be committed even if the request ultimately fails with `-32001`.

---

## 4. Legacy Difficulty-Table IPFS Interoperability

Historic difficulty tables carry per-chart fields that Hosts map onto `download` hints: `ipfs` → `hints.ipfs`, `ipfs_diff` → `hints.appendIpfs`, `org_md5` → `hints.parentMd5`, and an HTTP mirror → `hints.url`. A conforming Tool MUST resolve them as follows.

### 4.1 Node Policy

1. All IPFS access MUST go through the configured Kubo RPC endpoint (Spec 04 §4). Public-gateway RPC MUST NOT be used.
2. `policy.gateway_fallback` is reserved and currently has no effect. HTTP fallback is delegated to the Host through `error.data.fallbackUrl`; the Tool never fetches `hints.url`.

### 4.2 Plain Legacy Trees (`hints.ipfs` without manifest)

1. Enumerated with `ls` using `resolve-type=true`. An entry whose type is still unspecified is treated as a directory iff listing it returns links.
2. Each relative path is normalized and validated (Spec 01 path rules), the tree is rejected on case-insensitive collisions, and the entry count limit applies.
3. Files are classified `CHART` (chart extension, §2.5.1) or `OTHER`. No video-BGA classification is applied to manifest-less trees. Non-CP932-encodable paths produce a warning, not a failure.
4. Sizes and SHA-256 are recorded from the actual streamed bytes; when no size is known, `files/stat` supplies an expected size for truncation detection. A failed stat leaves the expected size unspecified.
5. Unsigned plain trees are accepted only when no delegated package pointer or pinned signer requires a signature (§2.5.2 step 5.4).

### 4.3 Append Diffs (`hints.appendIpfs`)

1. **Base folder.** The package folder from `hints.ipfs` in the same request; otherwise the parent directory of the first locally indexed chart (in `hints.parentMd5` order) whose MD5 matches. If none exists, the Tool MUST respond `-32002` `Diff package requires base song folder (org_md5 not found locally)`. Symlinked or reparse-point base folders MUST be rejected.
2. **Staging.** Payload is staged under `<ipfsRoot>/.staging-diff-<first 16 chars of CID>/`, which is deleted on entry and on every exit path.
3. **Single-file payload** (`ls` returns no links): streamed with a **16 MiB** cap and named `<first 20 chars of CID><ext>`. The extension MUST be `.bmson` iff, after skipping an optional UTF-8 BOM (`EF BB BF`) and ASCII whitespace (space, tab, CR, LF) within the first 64 bytes, the first byte is `{`; otherwise `.bms`. As for directory payloads (item 4), the staged chart MUST match the requested hash, else `-32001` with zero trace.
4. **Directory payload:** every file is staged under the per-file and cumulative package limits with case-collision rejection. Entries use `files/stat` size verification when `files/stat` supplies a nonnegative size; a failed stat leaves the expected size unspecified. Then at least one staged **chart** MUST match the requested hash, else `-32001` with zero trace.
5. **Commit.** For each staged file, the target is resolved with containment checks inside the base folder:
   - Absent target: created (with any missing parent directories).
   - Existing target: if `policy.preserve_orig` is `false` or the target is not a regular file, the whole commit MUST be refused with `-32002` before any move. Otherwise the existing file is moved to the first free name among `<file>.orig`, `<file>.orig.1` … `<file>.orig.999`.
   - A backup name that collides with another staged target or a directory being created MUST abort the commit.
   - On any commit failure, the Tool attempts to undo completed moves and created directories in reverse order; undo failures are attached as suppressed exceptions and do not replace the original failure.
6. **Indexing.** Committed charts inside a recorded package folder are added to that package's `chartHashIndex` as `sha256:<hex>` and `md5:<hex>` entries, and `state.json` is saved.

*Implementation note:* append commits are guarded by an in-process undo log, not by `tx.journal`; a process crash mid-commit can leave a partially placed diff with its `.orig` backups.

### 4.4 Seeding of On-Demand Content

On-demand packages follow `policy.seeding` (Spec 04 §4.4): `none` pins nothing; `installed_only` pins installed files and the root without MFS; `full_pack` pins the root and links `/chick-pkg/ondemand/<id>`. Append diffs are not pinned.

---

## 5. `--cli` One-Shot Mode and `--gui` Mode

### 5.1 Invocation

```text
java -cp "lib/*" chickpkg.Main --cli <command> [options] [--data-dir <dir>] [--game-dir <dir>]
java -cp "lib/*" chickpkg.Main --gui [--locale <tag>] [--data-dir <dir>] [--game-dir <dir>]
```

| Option | Type | Used by |
| --- | --- | --- |
| `--id <id>` | value | `inspect`, `sync`, `reconcile`, `unpin`, `remove`, `mfs-detach`, `publish-ipns-only`, `verify-offline`, `key-rename`, `key-delete`, `key-export-recovery`, `key-import-kubo` (fallback when `--name` is omitted) |
| `--address <address>` | value | `inspect` (IPNS, DNSLink or CID, a nonblank value takes precedence over `--id`) |
| `--dir <path>` | value | `scan-local`, `meta-get`, `meta-save`, `sign`, `verify-sig`, `publish` |
| `--name <name>` | value | `key-gen` (display name), `key-rename` (new display name), `key-import-kubo` (package key ID or name) |
| `--key <name>` | value | `sign` (offline publisher key), `publish` (offline publisher key), `publish-ipns-only` (legacy fallback for `--ipns-key`) |
| `--ipns-key <key>` | value | `sign` (optional Tier 2 package key to embed `delegated_ipns`), `publish` (required with `--ipns`), `publish-ipns-only` (Tier 2 package key) |
| `--cid <cid>` | value | `publish-ipns-only` |
| `--scope <scope>` | value | `key-gen` (`publisher`\|`package`), `unpin` (`both`\|`subscription_only`\|`published_only`; also `subscription` and `published`, case-insensitive after trimming; a blank scope defaults to `both`) |
| `--bind-package <id>` | value | `key-gen` (optional 1:1 package binding for `package`-scope keys) |
| `--passphrase-env <env>` | value | `key-export-recovery`, `key-import-recovery` (environment variable name matching `[A-Za-z_][A-Za-z0-9_]{0,127}` whose value is ≥ 8 characters) |
| `--code <code>` | value | `key-import-recovery` (`chickpkg-key-v1:...` encrypted recovery string) |
| `--trusted <key\|k51…>` | value | `verify-sig` |
| `--sha256 <64 hex>`, `--md5 <32 hex>` | value | `lookup` |
| `--mode <mode>` | value | `verify-offline` (`full`\|`non_bga`\|`installed_only`, case-insensitive after trimming; default `full`) |
| `--lifetime <dur>` | value | `publish`, `publish-ipns-only` (IPNS record lifetime, default `8760h`) |
| `--confirm-peer <peerId>` | value | `key-import-kubo`, `publish`, `publish-ipns-only`, `peer-ack` |
| `--ipns`, `--no-seeding`, `--no-mfs`, `--allow-republish-change`, `--verify-hashes`, `--include-parent` | flag | `publish` (`--no-seeding` and `--no-mfs` are equivalent), `reconcile`, `lookup` |
| `--keep-pins`, `--allow-offline` | flag | `remove` |
| `--published` | flag | `mfs-detach` |
| `--locale <tag>` | value | `--gui` only (GUI language override; rejected with exit `1` on `--stdio` and `--cli`) |

At the parser level, a value option whose next argument is missing or begins with `--`, or any unrecognized option, MUST print `{"ok":false,"error":"…"}` to stdout and exit `2`. An unknown command, an inapplicable option or a missing command-specific required option reports the same error object and exits `1`. For `publish`, `--ipns-key`, `--lifetime` and `--confirm-peer` require `--ipns`.

### 5.2 Output Contract

1. Every `--cli` invocation that gets past argument parsing MUST write **exactly one** JSON object followed by `\n` to stdout, and nothing else. Progress and diagnostics go to stderr.
2. Success: `{"ok": true, …}`, exit `0`.
3. Failure: `{"ok": false, "error": "<message>"}`, exit `1`.
4. `verify-sig` reports an invalid signature as a normal object with `"ok": false, "valid": false` and exits `1`. Its `authoring_state` is `SIGNED` for a valid signature, `DIRTY` when a valid signature no longer covers the current files or subpackage declarations, `INVALID` for any signature that is corrupt, unparsable, untrusted or inconsistent, and `INDEXED` when no signature file exists (Spec 02 §5.1).
5. A `publish` that committed a CID but then failed a later step (an IPNS error) is a **partial** failure. It writes `{"ok": false, "partial": true, "reason": "<reason>", "partialResult": {…}, "error": "<message>"}` and exits `1`. `reason` is `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` or `FAILED` (Spec 02 §6.5). `partialResult` has the same keys as a successful publish result and contains the committed `cid`, with `ipnsPublished` equal to `false`. A host MUST treat such a result as a stored CID that still lacks an IPNS update and MAY retry with `publish-ipns-only`. A failure before the CID is committed carries no `partial` member.
6. `verify-offline` reports every verification outcome as a normal object. `ok` is `true` only for status `PASS`, and any other status (`DRIFT`, `INCOMPLETE`, `FAIL`) exits `1` with `ok` equal to `false`. An invalid `--mode` or a missing `--id` is an ordinary failure (item 3).
7. Exit `2` is reserved for parser-level usage errors (§5.1, §1.5).
8. All CLI results and errors, including argument parsing failures, MUST use UTF-8 followed by a single LF.

### 5.3 Commands

`status` and `config-get` make zero Kubo RPCs. Their seeding and pin fields describe the last saved peer. A missing record for that peer displays `UNPINNED` and an empty CID. These fields cannot establish current node identity.

| Command | stdin | Result keys (besides `ok`) |
| --- | --- | --- |
| `version-check` | — | `version`, `commit`, `endpoint` |
| `inspect --address "<ipns://...\|bafy...>"` or `inspect --id <subscription>` | — | `address`, `sourceKind`, `resolvedCid`, `signed`, `signatureValid`, `signatureError`, `publisherIpnsId`, `delegatedIpns`, `packageId`, `packageName`, `version`, `fileCount`, `chartCount`, `charts[]` (first 200 paths), `warnings[]`. Requests fresh IPNS resolution (`nocache=true`) and reads via Kubo without saving trust, files or pins. Invalid signatures and missing required signatures set `ok=false` and exit 1. |
| `recover` | — | `recovered` is true if the pending journal was processed under the data lock, false if none existed. Requires no Kubo connection. |
| `status` | — | `activePeerId` (last saved peer), `subscriptions[]` with `id`, `name`, `address`, `lifecycle`, `seedingState`, `trustedIpnsId`, `keyScope`, `lastCid`, `pinnedCid`, `lastSyncEpochMs` |
| `sync [--id]` | — | `results[]`: `id`, `name`, `resolvedCid`, `upToDate`, `downloadedFiles`, `deletedFiles`, `origBackups`, `addedCharts[]`, `warnings[]` |
| `reconcile [--id] [--verify-hashes]` | — | `ReconcileReport` fields (Spec 04 §5) |
| `peer-ack [--confirm-peer]` | — | `peerId` |
| `unpin --id [--scope]` | — | `id`, `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, `warning`, `verified`, `ownershipReleased`, `peerKnown`, `seedingState` (Spec 04 §4.6). `UNKNOWN` returns `ok=false` and exits 1. Inspect `mfsDriftBlocked` separately. |
| `remove --id [--keep-pins] [--allow-offline]` | — | `id`, `releasePins`, `deletedDir`, `filesDeleted`, `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, `kuboOfflineSkipped`, `warning` (an unknown subscription sets `ok=false` and exits 1) |
| `mfs-detach --id [--published]` | — | `id`, `published`, `detached` |
| `journal-quarantine` | — | `quarantinedPath` |
| `config-get` | — | `last_active_peer_id`, `kubo`, `policy`, `subscriptions[]` (§5.4) |
| `config-set` | JSON | — |
| `scan-local --dir` | — | `id`, `name`, `version`, `ignored_count`, `song_dirs`, `excluded_nested`, `excludedNestedPackages`, `authoring_state`, `warnings`, `files[]` (`path`, `category`, `sha256`, `fileSize`, `preserve`) |
| `meta-get --dir` | — | `exists`, `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile`, `absorb_nested`, `source_sha256` (from `chick-pkg.toml`, or suggested defaults when `exists` is `false`, in which case `source_sha256` is `""`) |
| `meta-save --dir` | JSON | `path` |
| `key-gen --name [--scope] [--bind-package]` | — | public profile metadata: `key_id`, `display_name`, `name`, `kubo_key_name`, `key_algo`, `key_format`, `key_scope`, `public_key`, `ipns_id`, `created_at_epoch_ms`, `last_used_at_epoch_ms`, `sync_state`, optional `bound_package_id` |
| `key-list` | — | `keys[]` (public profile metadata from `<keyId>.meta.json`; legacy detection parses unpaired JSON including any secret fields, returning public fields only) |
| `key-rename --id --name` | — | `key` (updated public profile metadata; changes `display_name` while keeping `key_id` and `kubo_key_name` immutable) |
| `key-delete --id` | — | `id` (deleted `key_id`; removes both `<keyId>.meta.json` and `<keyId>.json`) |
| `key-export-recovery --id --passphrase-env` | — | `recoveryCode` (`chickpkg-key-v1:...` PBKDF2-HMAC-SHA256 + AES-256-GCM encrypted backup) |
| `key-import-recovery --code --passphrase-env` | — | `key` (imported public profile metadata; never overwrites an existing key) |
| `key-import-kubo --name [--confirm-peer]` | — | `already_present` + public profile metadata (`package` keys only; offline `publisher` keys are rejected) |
| `sign --dir --key [--ipns-key]` | — | signature envelope fields (including optional `delegated_ipns` when `--ipns-key` is supplied), `authoring_state: "SIGNED"` |
| `verify-sig --dir [--trusted]` | — | `valid`, `reason`, `ipns_id`, `key_scope`, `authoring_state` (`SIGNED`, `DIRTY`, `INVALID` or `INDEXED`) |
| `publish --dir --key [--ipns --ipns-key] [--no-seeding\|--no-mfs] [--allow-republish-change] [--lifetime] [--confirm-peer]` | — | publish result: `id`, `name`, `version`, `cid`, `ipnsId` (delegated package `k51…` or `""`), `ipnsPublished`, `fileCount`, `totalBytes`, `keyName`, optional `keyId`, `signerIpnsId`, `ipnsKeyId`, `ipnsKeyName`, `mfsPath`, and an optional nonempty `warnings` (Spec 04 §4.4 and Spec 02 §6.3). A partial failure uses the structured error object of §5.2 item 5. |
| `publish-ipns-only --id --cid --ipns-key [--lifetime] [--confirm-peer]` | — | `id`, `cid`, `ipnsId`, `ipnsPublished` (always `true` on success) |
| `lookup [--sha256] [--md5] [--include-parent]` | — | `status`, `candidates[]`, optional `truncated` (§2.10.3) |
| `verify-offline --id [--mode]` | — | `id`, `mode` (lowercase), `status` (`PASS`, `DRIFT`, `INCOMPLETE` or `FAIL`), `detail`, `driftFiles[]`, `missingFiles[]`, `tamperedFiles[]` (Spec 02 §5.2.2) |

`lookup` runs the same lock-free, Kubo-free and write-free lookup as `chart.resolve` (§2.10) and returns its result keys. `--sha256` and `--md5` are validated exactly like the RPC params, and at least one is required. A malformed or missing hash is an ordinary failure. The 32-candidate cap applies, but the 1 MiB frame reduction does not. `verify-offline` takes the data lock with the bounded backoff of Spec 04 §2.6 and never contacts Kubo.

**Operator maintenance commands.** These three commands change local state and take the data lock with the bounded backoff of Spec 04 §2.6.

- `remove` removes a subscription (Spec 04 §2.7). `--keep-pins` sets `releasePins` to `false`: the subscription, its record and its files are removed but Kubo is not contacted, and the pins and MFS links stay on the node as orphans that `unpin --id` can still release (Spec 04 §4.6). Without it, pins and MFS links are released first. `--allow-offline` lets removal continue, with a warning, when Kubo is unreachable while pins are being released.
- `mfs-detach` clears the local MFS tracking (`mfsPath`, `mfsCid`) of a package, or of a publication with `--published`, on the current peer, without any change to the remote MFS entry (Spec 04 §4.6). It is the operator's *Detach* choice for a `DRIFT_MFS` entry.
- `journal-quarantine` moves a `tx.journal` that fails validation to `tx.journal.corrupt-<epochMs>` and reports the new path in `quarantinedPath`. It refuses a valid journal (Spec 04 §2.3).

`meta-save` stdin MUST be an object with nonblank string fields `id`, `name`, and `version`, an array of strings `authors`, a boolean `preserve_stagefile`, and optionally a string `event` and a boolean `absorb_nested`. A blank or omitted `event` removes the `event` key from the file. An omitted `absorb_nested` leaves the existing value unchanged, and a wrong-typed `event`, `preserve_stagefile` or `absorb_nested` fails with `Expected string event and boolean preserve_stagefile / absorb_nested`. The optional string `source_sha256` is the value returned earlier by `meta-get`. `meta-save` MUST honor a supplied `source_sha256` independently of `absorb_nested`. The save fails with `Metadata changed since it was loaded` if the file's current hash differs. Authors are an array and are written verbatim, so a name containing a comma is preserved.

`key-gen` defaults `--scope` to `publisher`; `--bind-package <id>` is valid only with `--scope package`. Display names allow spaces and Unicode (1–80 chars, no control characters); `self` (any case) is rejected. `key-import-kubo` accepts only Tier 2 `package` keys (`Publisher keys are offline-only and cannot be imported to Kubo`). `sign` and `publish` require an offline `publisher` key for `--key` (`Package signing requires an offline publisher key`), perform a full key-pair consistency check, and optionally embed `delegated_ipns` from a Tier 2 `package` key (`--ipns-key`). `publish --ipns` MUST fail before signing unless `--ipns-key` names a `package` key (`IPNS publishing requires a package key (--ipns-key)` / `IPNS publishing requires a package key`), binding the package key to the package ID on first use (Spec 02 §6.4). A `publisher` key publishes the CID alone without `--ipns`. `--cli sign --ipns-key` MUST enforce `bindPackageId` against the manifest ID, including the reverse uniqueness check. The envelope MUST omit `delegated_ipns` for CID-only signing. If present, the value MUST be a non-empty canonical lowercase base36 Ed25519 k51 distinct from the publisher.

For the same publisher and directory, first promotion from CID-only to IPNS requires no override. A changed publisher, established delegation or directory requires `--allow-republish-change` (Spec 02 §6.6). Compare actual `signerIpnsId` and `ipnsId` even when the local key IDs or names match. `publish-ipns-only` requires `--ipns-key` (accepting `--key` as a legacy fallback) naming a `package` key bound to `--id` whose `ipnsId` and key ID/name match the stored publication (`Refusing stale IPNS publish`, `Refusing IPNS publish with mismatched key`).

### 5.4 `config-get` / `config-set`

`config-get` emits the effective configuration in the same shape `config-set` consumes:

```json
{"ok":true,
 "kubo":{"rpc_url":"","auth_token_env":"CHICK_PKG_KUBO_TOKEN"},
 "policy":{"gateway_fallback":false,"debug_log":false,"seeding":"none","include_bga":true,"preserve_orig":true,"ipfs_root":"ipfs"},
 "subscriptions":[{"id":"sample-pack","name":"Sample Pack","source":"_dnslink.pack.example.org","enabled":true,
                   "source_kind":"subscription","mode":"full_install",
                   "lifecycle":"INSTALLED","seeding_state":"UNPINNED","last_cid":"bafy…","pinned_cid":""}]}
```

`rpc_url` is `""` when the endpoint is auto-discovered. `auth_token_env` defaults to `""` (no environment-based authentication); `CHICK_PKG_KUBO_TOKEN` above is an example configuration. When a non-blank variable name is configured, opening Kubo fails if the variable's value is absent or blank.

`config-set` reads one JSON object from stdin and MUST:

1. Require all three keys `kubo`, `policy`, `subscriptions`, else fail `Missing configuration sections`. Other top-level keys are ignored.
2. Validate with exact types (strings and booleans; no coercion) and Spec 04 §3.5 rules. Status-only subscription keys (`lifecycle`, `seeding_state`, `last_cid`, `pinned_cid`) and unknown keys are ignored, so `config-get` output round-trips.
3. Under the data lock, **merge** only the managed sections into the existing `config.toml`:
   - `[kubo]` and `[policy]`: each managed key is written only if its value changed; unknown keys and comments in these tables are kept. A non-table value at `kubo`/`policy` is replaced by a table.
   - `[ui]`: the `config-get` JSON shape omits `[ui]`, so when stdin omits `ui.locale`, `config-set` (`ChickPkgConfig.replace`) MUST preserve the stored `[ui] locale` from `config.toml` instead of resetting it to `"auto"`. When `ui.locale` is explicitly supplied, it is validated as a string and written only if its value changed.
   - `[[subscriptions]]`: rows are matched by `id`; rows with unrequested ids are removed, surviving rows are updated key-by-key in place, new rows are appended, and row order follows the request. An empty list removes the array.
   - All other tables, keys, comments, blank lines, and ordering are preserved; the line separator is CRLF iff the existing file contains CRLF, else LF.
4. Re-parse the generated document and refuse to write unless it parses and decodes to exactly the requested configuration.
5. Follow `saveLocked` (Spec 04 §3.5). A pending `tx.journal` blocks `ipfs_root` changes. Persist subscription lifecycles from the raw state snapshot.

A `config.toml` with TOML syntax errors MUST be refused without being rewritten.

### 5.5 `--gui` Zero-RPC-On-Open Contract

The `"gui"` command launches a standalone window process sharing the same `dataDir` resolution (§1.4).

1. Opening the window performs local-only inspection: configuration, legacy configuration fallback, endpoint discovery files, `state.json`, the journal overlay, the keystore, and installed-directory checks. It MUST NOT issue any Kubo RPC or network request. The node badge starts as `UNCHECKED`. If a journal is pending, display a recovery banner and defer recovery to an explicit action.
2. Kubo is contacted only on explicit user actions (check node, sync, unpin, publish, key export, and subscription removal, which contacts Kubo to release ownership unless the user chose to keep the pins in the confirmation dialog). Changing `rpc_url`, `seeding`, or `include_bga` resets the badge to `UNCHECKED`.
3. Policy edits are saved immediately. The Kubo RPC URL and token environment-variable name are persisted only after an explicit check reaches the configured node, so an unreachable or invalid endpoint never overwrites a working configuration.
4. The GUI process holds no protocol channel to the Host; closing it MUST NOT affect a running `--stdio` process other than through shared, lock-serialized files.
5. **Locale resolution (`LocaleResolver`).** The GUI selects its display language from the first source naming a supported primary language subtag (`ko`, `ja`, or `en`, with `_` or `-` separators; `"auto"` and unsupported tags fall through):
   1. `--gui --locale <tag>` command-line option;
   2. `CHICK_PKG_LOCALE` environment variable, then `-Dchickpkg.locale` JVM system property;
   3. `config.toml` `[ui] locale` (Spec 04 §3.5; `"auto"` falls through);
   4. Read-only `locale` or `language` string field in `<gameRoot>/config_sys.json`, then `<gameRoot>/config_player.json` (regular non-symlink files ≤ 4 MiB; missing, unreadable, or malformed files are ignored);
   5. JVM default locale (`Locale.getDefault()`), else English (`en`).
