# Spec 04 — Synchronization, Crash-Recovery WAL, Persistent State & Kubo Ownership

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-04` |
| Status | Draft / Implemented in v0.1.0 |
| Schema/Protocol Versions | `state.json` `schemaVersion` `2` (reads `1`, `2`) · `tx.journal` `schemaVersion` `3` (reads `2`, `3`) · `chick-pkg-index.json` `schemaVersion` `1` (read, [Spec 01](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson)) · `<dataDir>/indexes/<id>.json`, `signatures/<id>.json`, `cache/<id>.json` (unversioned, section 3.6) · `config.toml` (TOML v1.0, unversioned) · `pending-added.jsonl` (unversioned) · Kubo HTTP RPC `/api/v0` |
| Reference Implementation | `chickpkg.pkg.{ThreeWayDiff, WalUpdater, PinOwnership, ChickPkgConfig, PackageService, ChickPkgIndex, PackageIndexStore}`, `chickpkg.ipfs.{KuboClient, MultipartDirectoryStream}`, `chickpkg.toml.TomlCodec`, `chickpkg.util.{AtomicFiles, DebugLog}` |

Conformance language, classes, and versioning rules are defined in the [suite index](./README.md). This spec applies to **Clients**. Package metadata and manifests are defined in [Spec 01](./01-package-format-spec.md), signatures in [Spec 02](./02-signing-and-trust-spec.md), and the host-facing surface in [Spec 03](./03-host-protocol-spec.md).

**Terminology.**
`dataDir`, `gameBaseDir`, and `ipfsRoot` are resolved per Spec 03 §1.4. A package is installed in `packageDir = <ipfsRoot>/<record.name>`. **H1** is the previously recorded file index, **H2** the target manifest, and **L** the SHA-256 of the local regular file (symlinks are not followed). Hashes compare case-insensitively.

---

## 1. Three-Way OSTree-Style Diff

### 1.1 File States

Each file in a package record carries one of:

| State | Meaning |
| --- | --- |
| `MANAGED` | Installed content equals the recorded hash; the Client may update or delete it. |
| `MODIFIED_BY_USER` | The local file was kept despite differing from the target (user edit or pre-existing file). |
| `EXCLUDED_BY_POLICY` | A BGA file absent or removed because `include_bga = false`. Restored when the policy is re-enabled. |
| `USER_DELETED` | A BGA file the user deleted. MUST stay absent across later syncs. |
| `UNTRACKED` | Not in the index. Files removed upstream but kept locally, and files never listed by the manifest, are untracked. Normal WAL reconstruction does not generate `UNTRACKED` entries. The state reader accepts the enum value, and the serializer writes it when present. |

Legacy records with state `INSTALLED` or a blank state MUST be read as `MANAGED`.

### 1.2 Inputs

`compute(H1, H2, packageDir, includeBga, preserveOrig)` where each H2 entry has `path`, `category` (`CHART`, `BGA`, …; Spec 01), `sha256` (MAY be blank for legacy trees), `fileSize`, and `preserve`. An H1 entry is looked up by exact path, then case-insensitively.

### 1.3 Decision Matrix — Files Present in H2

Rules are evaluated top to bottom; the first match wins. "Old" is the H1 entry (or none).

| # | Condition | Action | Recorded state |
| --- | --- | --- | --- |
| B1 | BGA, L absent, old is BGA and old.state ≠ `EXCLUDED_BY_POLICY` | `SKIP_DELETED_BGA` | `USER_DELETED` |
| B2 | BGA, `includeBga`, L present, old exists with blank sha256, and H2 sha256 blank or ≠ L | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| B3 | BGA, `!includeBga`, L absent | `SKIP_EXCLUDED_BGA` | `EXCLUDED_BY_POLICY` |
| B4 | BGA, `!includeBga`, old is BGA, old.state = `MANAGED`, L = old.sha256 | `DELETE_MANAGED` | `EXCLUDED_BY_POLICY` |
| B5 | BGA, `!includeBga`, otherwise | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| U0 | L present, H2 sha256 known, L = H2 | none (already current) | `MANAGED` |
| N1 | No old, L absent | `DOWNLOAD_NEW` | `MANAGED` |
| N2 | No old, L present, `preserve` | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| N3 | No old, L present, `preserveOrig` | `BACKUP_ORIG_AND_UPDATE` | `MANAGED` |
| N4 | No old, L present | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| E1 | L present, H1 and H2 sha256 known, **H1 = H2** (upstream unchanged, L differs) | `KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT` | `MODIFIED_BY_USER` |
| U1 | L absent, or L = H1 | `DOWNLOAD_UPDATE` | `MANAGED` |
| C1 | L ≠ H1 (user edit) and `preserve` | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |
| C2 | L ≠ H1 and `preserveOrig` | `BACKUP_ORIG_AND_UPDATE` | `MANAGED` |
| C3 | L ≠ H1 | `SKIP_PRESERVED_CONFLICT` | `MODIFIED_BY_USER` |

Normative consequences:

1. **User edits under an unchanged upstream are never touched (E1).** No backup, no download.
2. **Only BGA deletions are sticky.** A deleted non-BGA tracked file is restored by U1 on the next sync.
3. **BGA toggle.** Turning `include_bga` off deletes only pristine managed BGA (B4) and keeps edited BGA (B5). Turning it back on restores `EXCLUDED_BY_POLICY` files (they fall through B1 to U1), while `USER_DELETED` files stay absent (B1).
4. **`preserve = true`** (Spec 01) takes precedence over `.orig` backups in conflict rows N2 and C1: the local file is kept and a warning is emitted. A pristine tracked file matching H1 remains eligible for U1 and is still updated. E1 retains a local edit without emitting a preservation warning.
5. `preserve_orig = false` turns every would-be backup into a skip (N4, C3).

### 1.4 Decision Matrix — Files Absent from H2

For each H1 path not present in H2:

| # | Condition | Action |
| --- | --- | --- |
| R0 | H2 contains the same path case-insensitively (case-only rename) | none — MUST NOT delete; the physical file is shared on case-insensitive filesystems |
| R1 | Local file absent or not a regular file | none |
| R2 | H1 sha256 known and L = H1 | `DELETE_MANAGED` |
| R3 | Otherwise | `KEEP_MODIFIED_ON_REMOVAL` (file becomes `UNTRACKED`; warning) |

If any chart is deleted by R2, the plan MUST include a warning that the Host's song database needs a rescan.

### 1.5 Plan Outputs

- `downloads` = `DOWNLOAD_NEW` ∪ `DOWNLOAD_UPDATE` ∪ `BACKUP_ORIG_AND_UPDATE`; `deletions` = `DELETE_MANAGED`.
- `estimatedDownloadBytes` = Σ max(0, `fileSize`) over downloads (overflow-checked). If it exceeds the package download limit (Spec 01), the apply MUST be refused before any journal is written.

### 1.6 `.orig` Backups and Reservation

A backup of `<file>` uses the first free name among `<file>.orig`, `<file>.orig.1`, …, `<file>.orig.999`; if none is free the apply fails. A name is free iff nothing exists there (symlinks count) **and** its package-relative path, compared case-insensitively, is not reserved. Before backups are taken, every planned download path is reserved, and each chosen backup name is added to the reservation set, so a backup can never take a path that a planned download or an earlier backup will occupy.

### 1.7 Recorded Hashes After Apply

For each H2 entry: downloaded files record the SHA-256 and size of the bytes actually streamed; others record the H2 values. An H1 hash and size are carried forward only for a non-downloaded entry with an exact matching relative-path key, an unchanged target CID, a blank H2 hash, and a non-blank H1 hash. `chartHashIndex` is rebuilt from manifest `charts[]` (`sha256:<hex>` / `md5:<hex>` → relative path); with no manifest charts, chart-extension paths with non-blank hashes are indexed by SHA-256, and an MD5 entry is added only when the local file is a regular file and MD5 computation succeeds.

### 1.8 Subscription Sync Procedure

1. Under the data lock: open Kubo, run journal recovery, load state, refresh subscription lifecycles.
2. For each enabled subscription (optionally a single `id`), check the configured `source_kind` against the address (`Source kind does not match address`) and against the recorded address (`Source kind changed; use explicit source conversion`, Spec 02 §5.2.1). Resolve the source: a `snapshot` is the literal CID, and a `subscription` goes through `name/resolve` (Spec 03 §2.5.2 step 5.1). **Offline fallback.** If name resolution fails, or listing the root or reading the indexed generation fails with a transport-level failure, and the record has a recorded generation, the Client MUST NOT fail. It keeps the recorded CID (`resolvedCid`, or `lastCid` for a record that predates `resolvedCid` and has no `installedScope`), marks the stored generation and the record `stale` (`PackageRecord.stale = true`, `stale: true` in `indexes/<id>.json`), saves `state.json`, reports `upToDate: true` and adds the warning `Resolution failed; keeping cached CID <cid>: <reason>`. A cancellation is never converted this way. A signature, schema, size or policy failure is not a connectivity failure and propagates. A record with no recorded generation propagates the original error.
3. List the root once (`ls`, types unresolved) and collect the reserved names `chick-pkg.toml`, `chick-pkg-index.json` and `chick-pkg-sig.json`. A reserved name that is a directory, repeated or spelled differently MUST be refused (`Reserved metadata path`). The root is **indexed** when it contains `chick-pkg-index.json`.
4. *Trust gate.* A `k51…` IPNS source becomes the trusted signer. A root MUST carry `chick-pkg-sig.json` when a trusted signer is recorded or selected, or when it is indexed and the kind is `subscription` (`Missing signature for trusted package`). A `snapshot` whose CID differs from the recorded one first has its trust record cleared (Spec 02 §5.2.1). A `mode = index_only` subscription MUST refuse a root that is not indexed (`Index-only sync requires chick-pkg-index.json`). An indexed root also requires that the index and signature artifact paths of §3.6 are regular files or absent (`Invalid generation path`).
5. *RESOLVING.* For an indexed root the Client reads exactly three small documents: `chick-pkg-index.json`, `chick-pkg.toml` when present, and `chick-pkg-sig.json` when present (16 MiB cap each). It checks the entry and size limits, binds the TOML to the index and verifies the signature with the digest rebuilt from the index (Spec 01 §6.3, Spec 02 §5.2). No payload file is read, hashed or transferred in this phase. A root without an index is read as before: an unsigned manifest MAY be synthesized from H1 instead of re-read only when the CID is unchanged, the recorded `files` are nonempty, and either the record's `includeBga` or its `tracksExclusions` is true. Otherwise the TOML tree, JSON manifest or plain tree is read (Spec 01 §1).
6. Record `resolvedCid`, set `resolvedAtEpochMs` to the current time and clear `stale`.
7. *`index_only`.* For `mode = index_only` the Client stops after step 6. It records `pendingIndexCid = resolvedCid`, sets the lifecycle to `UNINSTALLED` when nothing was ever installed (blank `lastCid`), `INSTALLED` when `resolvedCid` equals `lastCid` with recorded files, and `UPDATE_AVAILABLE` otherwise. It saves the verified generation (section 3.6) and `state.json` and reports zero downloaded and deleted files. No file, pin or MFS entry changes. `upToDate` is true when `resolvedCid` equals the previously recorded `resolvedCid`.
8. *`full_install`, STAGING and apply.* Plan (§1), then apply (§2). For an indexed root the plan MAY use the stat cache (§1.9) when the CID is unchanged and the recorded `installRoot` equals the current `ipfsRoot`. The record's `installedScope` becomes `FULL` when `include_bga` is true and `NON_BGA` otherwise, and `pendingIndexCid` is cleared. In `STAGING` the Client fetches only the planned downloads, each file once. The TOML bytes already read in RESOLVING are written into staging and verified against the indexed size and SHA-256 instead of being transferred again, so no byte is read twice from Kubo. If the apply throws, subscription sync attempts immediate recovery before surfacing the error. (On-demand downloads recover offline before lookup and again after opening Kubo when a remote hint is needed; an on-demand apply failure may leave the journal for the next recovery, see §2.3.)
9. After a successful apply of an indexed root the Client saves the verified generation and a fresh stat cache (section 3.6). After a successful apply of a root that is not indexed and has a different CID than the recorded generation, it deletes the stored generation artifacts.
10. After the entire selected sync loop completes successfully, the accumulated newly added or updated chart paths are appended to the library outbox (Spec 03 §2.8). A lock or I/O failure may defer delivery.

Changing `mode` from `full_install` to `index_only` (for example through `config-set`) deletes nothing. Installed files, pins and the recorded `lastCid` stay as they are, and later syncs only refresh the stored generation and `pendingIndexCid`. Changing `mode` back to `full_install` lets the next sync plan the difference between the installed files and the generation as in step 8.

### 1.9 Stat-Cache Hint

`compute` accepts an optional map of cached file statistics (section 3.6). A hint MAY only skip an unchanged file. It MUST NOT authorize an overwrite, a backup or a deletion. A path is skipped, with no hashing, only when **all** of the following hold: a cache entry exists for the exact path; the local file exists as a regular file; the old record entry is `MANAGED`; the file is not BGA, or `include_bga` is true; the cached SHA-256 equals both the recorded SHA-256 and the H2 SHA-256; the cached size equals the H2 `fileSize` and the current file size; and the current last-modified time in milliseconds equals the cached `mtimeMs`. Otherwise the file takes the full decision of §1.3 with a freshly computed SHA-256. Self-verification, staging verification and every destructive deletion MUST ignore the cache (Spec 02 §5.2.2, §2.2).

---

## 2. Four-Stage Crash-Recovery WAL

### 2.1 Journal Document (`<dataDir>/tx.journal`, v3)

```json
{
  "schemaVersion": 3,
  "stage": "BACKUP_OLD",
  "pending": "RECOVERY_PENDING",
  "ipfsRoot": "/abs/game/ipfs",
  "packageId": "sample-pack",
  "packageName": "Sample Pack",
  "targetCid": "bafy…",
  "backups": ["song/a.bms"],
  "createdTargets": ["song/new.ogg"],
  "prevRecord": { "id": "sample-pack", "…": "…" }
}
```

| Field | Semantics |
| --- | --- |
| `schemaVersion` | Exact integer. Writers MUST write `3`; readers MUST accept `2` and `3` only. |
| `stage` | `STAGING`, `BACKUP_OLD`, `MOVED_NEW`, `COMMITTED`, `ROLLED_BACK`. |
| `pending` | `CLEANUP_PENDING` when `stage = COMMITTED`, else `RECOVERY_PENDING`. Persisted so the outstanding obligation is known even if later writes fail. |
| `ipfsRoot` | Absolute placement root at write time. |
| `packageId` | State-record key used during recovery and lifecycle overlay. |
| `packageName` | Folder name; re-validated on recovery. |
| `targetCid` | Target content CID retained in the rollback-completion journal. |
| `backups` | Package-relative paths copied to the rollback area. |
| `createdTargets` | Package-relative paths of downloads whose targets did not exist before the move. |
| `prevRecord` | Snapshot of the previous package record, or `null` if there was none. |

Entries in `backups` and `createdTargets` MUST be package-relative. `ipfsRoot` is absolute and is checked against the trusted current root. Recovery MUST reconstruct every absolute path from the **current** trusted `ipfsRoot` and the validated `packageName`, never from absolute paths in the journal: `packageDir = <ipfsRoot>/<packageName>`, `stagingDir = <ipfsRoot>/.staging-<packageName>`, with `payload/` and `rollback/` subdirectories.

### 2.2 Apply Stages

```mermaid
stateDiagram-v2
    [*] --> STAGING: journal written, staging wiped
    STAGING --> STAGING: fetch + verify into payload/
    STAGING --> [*]: StagingVerifier fails (staging and journal deleted)
    STAGING --> BACKUP_OLD: rollback copies and .orig copies taken
    BACKUP_OLD --> MOVED_NEW: journal written BEFORE any move
    MOVED_NEW --> COMMITTED: files moved, deletions done, pins reconciled, state saved
    COMMITTED --> [*]: staging deleted, INSTALLED, journal deleted
    STAGING --> ROLLED_BACK: recovery
    BACKUP_OLD --> ROLLED_BACK: recovery
    MOVED_NEW --> ROLLED_BACK: recovery
    ROLLED_BACK --> [*]: staging deleted, journal deleted
```

0. **Preconditions.** Recover any existing journal; check cancellation; validate `record.name` as a package name; reject a symlinked or reparse-point `ipfsRoot`; enforce the planned-size limit (§1.5); snapshot the existing record as `prevRecord`.
1. **`STAGING`.** Write the journal, then wipe and recreate `payload/` and `rollback/`. Fetch each planned download into `payload/<path>` with:
   - a cap of min(per-file limit, remaining package budget);
   - the expected size from H2, or from `files/stat` when H2 has neither size nor hash;
   - the expected SHA-256 from H2 when known.
   A mismatch MUST fail the apply. Then run the `StagingVerifier` (Spec 03 §3.3); on failure the Client MUST delete the staging tree **and the journal** and rethrow, leaving no trace. Finally compute `createdTargets`.
2. **`BACKUP_OLD`.** For every `DOWNLOAD_UPDATE`, `BACKUP_ORIG_AND_UPDATE`, or `DELETE_MANAGED` whose target is an existing regular file:
   - for `DELETE_MANAGED` and `DOWNLOAD_UPDATE`, re-hash the target and abort (`Local file changed during staging`) unless it still equals the recorded hash;
   - copy the target to `rollback/<path>`;
   - for `BACKUP_ORIG_AND_UPDATE`, also copy it to its reserved `.orig` slot (§1.6). These user-facing `.orig` copies are not journaled.
   Then write the journal at `BACKUP_OLD` with `backups` and `createdTargets`.
3. **`MOVED_NEW`.** Write the journal at `MOVED_NEW` **before** the first move. Move each payload file to its target, delete each `DELETE_MANAGED` target, rebuild the record (`lifecycle = RECOVERY_PENDING`, `lastCid`, `includeBga`, `tracksExclusions = true`, `lastSyncEpochMs`, `files`, `chartHashIndex`), reconcile Kubo pins and MFS (§4.4), set `installRoot = ipfsRoot`, and save `state.json`.
4. **`COMMITTED`.** Write the journal at `COMMITTED`, save the record as `CLEANUP_PENDING`, delete the staging tree, save the record as `INSTALLED`, then delete the journal.

**`PARTIAL_APPLY`.** A subset of a generation, such as one song unit installed by `download` (Spec 03 §2.5.2 step 3), uses the same stages with a subset manifest and differs only in the commit rebuild of step 3. The stat cache of the package is invalidated first.

- Out-of-scope recorded files and their `chartHashIndex` entries stay as they were. Only the subset's entries are added or updated. The record's `files` is not cleared.
- `lastCid` is set to the target CID only when it was blank. `includeBga` and `tracksExclusions` keep their values and the recorded policy is untouched.
- `installedScope` becomes `PARTIAL` unless it is already `FULL` or `NON_BGA`.
- Pins and MFS are not reconciled, so existing pins and the recorded seeding state stay as they are.
- The `StagingVerifier` of Spec 03 §3.3 still runs before `BACKUP_OLD`, and recovery (§2.3) is identical.

A later full `sync` of the same package computes the plan against the recorded files and installs whatever is missing, so a partial install never blocks a full one.

Cancellation is cooperative and is checked at selected boundaries (file operations and stage transitions up to `COMMITTED`). A cancellation arriving after the last applicable checkpoint may still permit commitment and success.

### 2.3 Recovery

Recovery MUST run before every sync and at the start of every apply. On-demand downloads recover offline before lookup and again after opening Kubo when a remote hint is needed. Subscription sync attempts immediate recovery after an apply failure; an on-demand apply failure may leave the journal for the next recovery. Staging-verifier failures explicitly attempt cleanup (§2.2 step 1).

1. No journal file → nothing to do.
2. Parse strictly (suite index §5). `schemaVersion` MUST be **present** and an exact integer in **{2, 3}**; otherwise refuse with an error and perform **no filesystem mutation**.
3. If the journal has `ipfsRoot` and it differs from the current `ipfsRoot`, refuse (`Restore previous ipfs_root before journal recovery`).
4. `stage` and `packageName` MUST be present and valid; `packageName` MUST pass package-name validation and containment checks.
5. **`COMMITTED`:** delete the staging tree, set the record (if any) to `INSTALLED`, save, delete the journal.
6. **`ROLLED_BACK`:** delete the staging tree, delete the journal.
7. **`STAGING`, `BACKUP_OLD`, `MOVED_NEW`:**
   1. Before any file mutation, validate the entries of `backups` and `createdTargets` when those fields decode as arrays: each `backups` entry must be a string resolving inside `packageDir` and `rollback/`, and the rollback copy must exist as a regular file; each `createdTargets` entry must be a string resolving inside `packageDir`. Missing or non-array values are treated as empty.
   2. Delete every `createdTargets` path.
   3. **Copy** (not move) each rollback file back to its target, creating parent directories, so a retried recovery still has its source.
   4. After restoring files, process `prevRecord` only for a non-blank `packageId`: `null` removes the record; an object replaces it, **except** that `pinnedCid` and `directPins` keep their current values, because Kubo pin ownership changes independently of the local transaction. A present non-object `prevRecord` is treated as `null` and removes the record. Record deserialization can fail after file restoration. Save `state.json`.
   5. Write the journal at `ROLLED_BACK` (empty lists, `prevRecord: null`) **before** deleting rollback data, so a crash during cleanup is idempotent.
   6. Delete the staging tree, then the journal.
8. If any step fails, the journal MUST be retained so recovery can be retried.

Rollback restores journaled backup targets and removes journaled newly created download targets, and restores the record. User-facing `.orig` copies and newly created package directories are not journaled for removal and may remain after rollback. Pins, MFS links, and `kuboPeers` are left intact; the next sync or reconcile resolves them.

**Lifecycle overlay.** Whenever `state.json` is loaded and a journal exists, the journal's `packageId` record MUST be presented as `CLEANUP_PENDING` (stage `COMMITTED` or `ROLLED_BACK`) or `RECOVERY_PENDING` (other stages), creating a placeholder record if needed. This read path also rejects an unknown `stage` and a present `schemaVersion` outside {2, 3}. The overlay MUST NOT be persisted by read-only operations (§5.1).

### 2.4 Junction-Safe Tree Deletion

`deleteTree(dir)` MUST refuse when `dir` or any directory reached during the walk is a symbolic link or a reparse point (NTFS junction or mount point). It MUST NOT follow links. A symbolic-link file encountered as a leaf is unlinked, never followed. Each file and directory deletion uses the backoff of §2.5.

### 2.5 Durable Writes and Filesystem Backoff

1. **Atomic durable write** (used for `state.json`, `config.toml`, `tx.journal`, the per-subscription artifacts of §3.6, and the publisher's `chick-pkg-index.json` and `chick-pkg-sig.json`): write to the sibling `<name>.tmp.<uuid>` created exclusively, `fsync` the data, rename over the target atomically (falling back to a replacing non-atomic move only where atomic move is unsupported), and always remove the temporary file.
2. **NTFS backoff:** operations routed through the backoff helpers (sharing violations, transient locks from scanners or indexers) retry a `FileSystemException` after **50, 100, 200, 400, 800 ms** (6 attempts total); the last error is then raised. Direct append moves (Spec 03 §4.3) and the v1 backup copy do not use these helpers.

### 2.6 Data Lock

1. Every persistent-state read-modify-write section in every launch mode (GUI, CLI, daemon) MUST hold an exclusive OS file lock on `<dataDir>/chick-pkg.lock`. The lock serializes those sections only: publication performs signing, upload, and IPNS network operations outside them and acquires the lock separately when recording their results.
2. Acquisition is **non-blocking**: if the lock is held by another process or by another operation in the same process, the operation MUST fail immediately (`Another chick-pkg operation is already in progress in this JVM` or `Another chick-pkg operation is already in progress (<lockFile>)`). The lock is not re-entrant. There are two exceptions. Raw-CID unpin polls every 25 ms for up to 2 s. A `download` request polls every 25 ms for up to 2,000 ms, checking cancellation between polls, and then fails with `Data lock busy: another chick-pkg write still holds it after 2000 ms` (Spec 03 §2.5.2 step 1). CLI and GUI writes keep the immediate failure. `chart.resolve` and `--cli lookup` never take the lock (Spec 03 §2.10), and `verify-offline` takes it non-blocking.

### 2.7 Removal Guards

Removing a subscription (`removeSubscription`) MUST:

1. Refuse while `tx.journal` exists.
2. Delete the folder only when an existing record has a non-blank `lastCid` or nonempty `files` and a non-blank name. A non-blank `installRoot` MUST match the current `ipfsRoot`; otherwise skip deleting the folder (with a warning). The caller's expected-directory guard applies only when supplied: a differing resolved folder is skipped (with a warning).
3. Resolve the folder only via contained-child validation: validated package name, no escape from `ipfsRoot`, no symlink or junction, real-path containment.
4. Skip deleting the folder when it equals, contains, or is contained by any `published.<id>.localDir`, so a subscription can never delete a publisher's source tree. The overlap compares real paths, falling back to normalized absolute paths when resolution fails. Skipping package deletion also skips staging-directory deletion.
5. Release pins and MFS for the record's owner key before deleting files (§4.6). Kubo is contacted only when recorded Kubo state exists. If Kubo is then unreachable, fail with a dedicated offline error unless the caller explicitly allows offline removal, in which case continue with a warning.
6. Delete the folder and its `.staging-<name>` directory (unless skipped per item 4) with `deleteTree`, delete the subscription's index, signature and stat-cache artifacts (§3.6), remove the record (and empty per-peer records unless an MFS removal was blocked), remove the subscription from `config.toml`, then save `state.json` and `config.toml`.

---

## 3. Persistent State and Configuration

### 3.1 `state.json` v2 Document

```json
{
  "schemaVersion": 2,
  "lastActivePeerId": "12D3KooW…",
  "keyExportPendingPeerId": "12D3KooW…",
  "lastReconciledEpochMs": 0,
  "packages": { "<id>": { "…": "PackageRecord" } },
  "published": { "<id>": { "…": "PublishedRecord" } },
  "kuboPeers": { "<peerId>": { "packages": { "<id>": "PeerPinRecord" }, "published": { "<id>": "PeerPinRecord" } } },
  "legacyUnattributed": { "<id>": { "pinnedCid": "", "directPins": [] } }
}
```

Written pretty-printed (2-space indent, LF, trailing newline) via §2.5. `keyExportPendingPeerId` is omitted when blank.

**`PackageRecord`** (`packages.<id>`): `id`; `origin` (`SUBSCRIPTION` | `ON_DEMAND`; default `ON_DEMAND` iff `id` starts with `cid-`); `name`; `installRoot` (omitted when blank); `address`; `lifecycle`; `trustedIpnsId`; `signedAtEpochMs`; `authenticatedPackageId`; `signedFilesDigest` (omitted when blank; the `files_digest` of the last verified signature, used to detect two different releases at one `signedAtEpochMs`, Spec 02 §5.2); `keyScope`; `lastCid`; `installedScope`, `resolvedCid`, `resolvedAtEpochMs`, `stale` and `pendingIndexCid` (the additive indexed-sync fields below); `directPins`; `pinnedCid`; `includeBga`; `tracksExclusions`; `lastSyncEpochMs`; `files` (`<relPath>` → `{sha256, fileSize, category, preserve, state}`); `chartHashIndex` (`sha256:<hex>` / `md5:<hex>` → relPath). The record-level `pinnedCid`/`directPins` are a compatibility mirror; per-peer records are authoritative.

The following **additive** `PackageRecord` fields do not change `schemaVersion`. A writer omits each when it has its default value, and a reader MUST treat a missing field as the default. A record written before they existed loads with the defaults.

| Field | Type | Default | Semantics |
| --- | --- | --- | --- |
| `installedScope` | string | omitted (`""`) | What the last apply installed: `FULL` (all files, `include_bga = true`), `NON_BGA` (`include_bga = false`) or `PARTIAL` (a song-unit subset, §2.2). A reader MUST ignore any other value. |
| `resolvedCid` | string | omitted (`""`) | Root CID of the most recently resolved and verified generation. It can be newer than `lastCid` under `index_only` or after a failed update. |
| `resolvedAtEpochMs` | integer | omitted (`0`) | Time of that resolution. A negative value is read as `0`. |
| `stale` | boolean | omitted (`false`) | `true` while the recorded generation was kept after a failed resolution (§1.8 step 2). The next successful resolution clears it. |
| `pendingIndexCid` | string | omitted (`""`) | Set to the resolved CID by an `index_only` sync. It marks a stored generation that is newer than the installed files. A full apply clears it. |

**`PublishedRecord`** (`published.<id>`): `id`, `name`, `version`, `localDir`, `cid`, `ipnsId`, `ipnsPublished`, `keyName`, `publishedAtEpochMs`, and three additive fields that a reader MUST treat as optional and that a writer omits when blank or zero: `publishedFilesDigest` (the `files_digest` of the signature that was uploaded), `signedAtEpochMs` (that signature's `signed_at_epoch_ms`, omitted when `0`) and `cidProfile` (an identifier of how the CID was built, currently `kubo-v0-rawleaves-cidv1-1m`: CIDv1, raw leaves, 1 MiB chunker). The digest and timestamp feed the republication guard and the monotonic `signed_at` rule (Spec 02 §6.5, §6.6). A record written before these fields existed loads with empty or zero values.

**`PeerPinRecord`**: `pinnedCid` (root pin), `directPins` (pinned IPFS paths; under `installed_only` this contains the root CID itself followed by every eligible `<cid>/<path>`, §4.4), `resolvedPins` (pinned path → resolved leaf CID; omitted when empty; MAY include the root-to-root mapping), `mfsPath`, `mfsCid`.

**`LegacyPinRecord`**: `pinnedCid`, `directPins`.

**`PackageLifecycle`**: `UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`. Reported lifecycle: a persisted `RECOVERY_PENDING`/`CLEANUP_PENDING` wins; a disabled subscription is `DISABLED`; no record is `UNINSTALLED`; an installed record whose subscription source is a literal CID different from `lastCid` is `UPDATE_AVAILABLE`.

### 3.2 Loading and Validation

1. An absent file is an empty v2 state.
2. Parse strictly. Validate `schemaVersion` on the **JSON tree** before deserialization (suite index §4.2): if present it MUST be an exact integer in **{1, 2}**; absent means `1`. Anything else MUST fail closed without writing.
3. A version-1 (explicit or implicit) document containing any of the six v2-only top-level keys — `lastActivePeerId`, `keyExportPendingPeerId`, `lastReconciledEpochMs`, `published`, `kuboPeers`, `legacyUnattributed` — MUST be rejected (explicit v1: `schemaVersion 1 cannot contain v2 fields`; unversioned: `missing schemaVersion with v2 fields`).
4. `packages`, `published`, `kuboPeers` (and each peer's `packages`/`published`), and `legacyUnattributed` MUST each be an object of objects when present and non-null; otherwise reject as corrupt. An unknown `lifecycle` or file `state` enum value MUST be rejected as corrupt.
5. **Unknown top-level keys** (anything other than `schemaVersion`, `packages`, and the six v2 keys) MUST be preserved by key and decoded value on every rewrite. JSON formatting and numeric lexical representations are not preserved: integer tokens fitting the signed 64-bit range are retained exactly, while other numeric tokens are converted to finite doubles and may lose precision. Unknown keys **inside** records are not preserved.

### 3.3 v1 → v2 Migration

1. Loading a v1 document migrates it in memory only; read-only operations MUST NOT write it.
2. Every v1 package record that carries `pinnedCid` or `directPins` MUST be quarantined into `legacyUnattributed.<id>`. Quarantined pins are never attributed to a peer, never released automatically, and still protect their CIDs from raw unpin (§4.5).
3. On the first save of a document loaded as v1, if `state.json.v1.bak` does not exist, the original file MUST be copied there first. An existing backup MUST NOT be overwritten. The document is then written as v2.

### 3.4 Pin Ownership Keys

`OwnerKey(kind, id)` with `kind` ∈ {`SUBSCRIPTION`, `ON_DEMAND`, `PUBLISHED`}. `SUBSCRIPTION` and `ON_DEMAND` share the `packages` namespace; `PUBLISHED` uses `published`. A subscription and a publication with the same `id` are distinct owners.

Ownership queries, each excluding the querying owner:

- **`isCidPinnedByOther(peer, owner, cid)`** — with a known peer: any other record of that peer whose `pinnedCid` equals `cid`, whose `directPins` contains it, or whose `resolvedPins` values contain it. With an unknown peer: the same test across record-level pins, `published.*.cid`, and all peers.
- **`isCidPinnedByAny(peer, cid)`** — the above without exclusion. With a known PeerID it checks that peer's ownership records, all `legacyUnattributed` records, and all `published.*.cid`; with an unknown PeerID it additionally checks package mirrors and every peer. Ownership recorded solely against another known peer does not block a raw unpin on the current peer.
- **`isMfsPathUsedByOther(peer, owner, path)`** — any other record of that peer with the same `mfsPath`.

`resolvedPins` makes shared leaf CIDs safe when a mapping is available: when two packages install byte-identical files, unpinning one package MUST NOT unpin a leaf CID still referenced by another. Cross-path shared-leaf protection depends on an available `resolvedPins` mapping (see §4.4 item 3).

**Peer scoping.** With a known PeerID, pins are read and written only under `kuboPeers.<peerId>`. With an unknown PeerID, a transient record is derived from the record-level mirror only when `kuboPeers` is empty and the package is not quarantined; it is not persisted under any peer.

### 3.5 `config.toml`

```toml
[kubo]
rpc_url = ""                             # blank = auto-detect loopback node
auth_token_env = ""                      # environment variable NAME (e.g. "CHICK_PKG_KUBO_TOKEN"); blank = no environment-based authentication; the secret is never stored

[policy]
gateway_fallback = false                 # reserved, no effect
debug_log = false
seeding = "none"                         # none | installed_only | full_pack
include_bga = true
preserve_orig = true
ipfs_root = "ipfs"

[[subscriptions]]
id = "sample-pack"
name = "Sample Pack"
source = "_dnslink.pack.example.org"
enabled = true
source_kind = "subscription"             # snapshot | subscription (default inferred from source: a literal CID is snapshot)
mode = "full_install"                    # full_install | index_only
```

**Validation** (fail closed, exact TOML types, defaults shown above):

1. The document MUST parse as TOML v1.0. Any parse error refuses loading **and** rewriting.
2. `kubo`, `policy` MUST be tables and `subscriptions` an array of tables when present. Each known key MUST have the documented type.
3. `rpc_url`, when non-blank, MUST be an `http`/`https` URL with a host and no user-info. A blank value selects auto-discovery and enforces a loopback-only node (§4.1).
4. `auth_token_env` defaults to `""` (no environment-based authentication); `CHICK_PKG_KUBO_TOKEN` is only an example name. When non-blank, it MUST match `[A-Za-z_][A-Za-z0-9_]{0,127}`, and opening Kubo fails if the named variable's value is absent or blank. The error MUST NOT echo the value, which may be a mistakenly pasted secret.
5. `seeding` MUST be one of `none`, `installed_only`, `full_pack`.
6. Each subscription MUST have a non-blank `id` and `source`. `id` values MUST be unique and `name` values (default: `id`) MUST be unique case-insensitively and valid package names (Spec 01). `enabled` defaults to `true`. `source_kind` MUST be `snapshot` or `subscription`, and `mode` MUST be `full_install` or `index_only`. Any other value, or a non-string, fails with `Invalid source_kind or mode for <id>`. A missing `source_kind` is inferred from `source` (a literal CID is `snapshot`, every other address is `subscription`), and a missing `mode` is `full_install`. Subscription `id` values are unique case-insensitively. `config-get` always emits both fields, and `config-set` writes them with the other managed keys (Spec 03 §5.4).

**Layout-preserving writes.** All writes go through the managed-section merge of Spec 03 §5.4, serialized with TomlJ `Keep.LAYOUT` semantics: comments, blank lines, key order, unknown keys and tables, and the file's line-separator style (CRLF iff the existing file contains CRLF) MUST be preserved. The output MUST be re-parsed and decoded to verify equality with the requested configuration before an atomic durable write.

*Legacy:* when `config.toml` is absent, a pre-TOML `config.json` is read (never written) as a fallback.

### 3.6 Per-subscription artifacts

For each subscription that resolved an indexed root, the Client keeps three artifacts under `<dataDir>`. `<id>` MUST be a valid package name equal to the subscription ID, and each directory MUST be a contained child of `<dataDir>` that is not a link. A symlink or non-regular artifact path is refused. None of the three is ever placed inside `<ipfsRoot>/<name>/`, so the installed folder holds payload files only.

| Artifact | Contents | Written by |
| --- | --- | --- |
| `indexes/<id>.json` | The verified generation record: `id`, `rootCid`, `resolvedAtEpochMs`, `signed`, `stale`, `signerIpnsId`, `signedAtEpochMs`, `signedFilesDigest` and `index` (the parsed `chick-pkg-index.json`, [Spec 01 §6](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson), including `toml`). Readers MUST reject a record that lacks any of these members or whose `id` differs from the file name. | Sync, after verification. `markStale` rewrites only `stale`. |
| `signatures/<id>.json` | The raw `chick-pkg-sig.json` text of the same generation, byte for byte. Absent for an unsigned generation (`signed: false`). | Sync, with the index. |
| `cache/<id>.json` | The volatile stat cache: `rootCid`, `signedFilesDigest`, `ipfsRoot` and `entries` (`<relPath>` → `{size, mtimeMs, sha256}`). | Sync, after a successful indexed apply. |

**Generation swap.** A writer MUST invalidate the stat cache first, then write `signatures/<id>.json` (or delete it for an unsigned generation), and then write `indexes/<id>.json` last, each with the atomic durable write of §2.5. If the index write fails the previous signature MUST be restored. A crash between the two replacements leaves a pair whose `signedFilesDigest` and signature `files_digest` differ. That pair is detectable and is reported as `INCOMPLETE` by `verify-offline` (Spec 02 §5.2.2). A signed generation MUST be written with a signature and an unsigned generation without one (`Incomplete generation`). Writers and readers of a generation share the data lock, except that `chart.resolve` reads without it and tolerates a torn pair by re-checking `tx.journal` (Spec 03 §2.10).

**Stat cache.** The cache is an acceleration hint for `ThreeWayDiff` (§1.9) and nothing else. It is loaded only when its `rootCid`, `signedFilesDigest` and `ipfsRoot` equal the values of the current sync and all of its entries are well formed. Any malformed or mismatched cache is treated as empty without an error, and saving it never fails an operation. The cache MUST NOT be consulted by self-verification, staging verification or a destructive deletion. A Client MUST invalidate (delete) it when any of the following happens: the generation is swapped or deleted, a WAL apply starts or journal recovery processes the package, the package is removed or reset by a source conversion, or `ipfs_root` changes (a cache whose `ipfsRoot` differs is ignored and replaced). The saved entries cover only `MANAGED` files that exist with their recorded size.

Removing a subscription and a reset conversion (Spec 02 §5.2.1) delete all three artifacts. Offline fallback (§1.8 step 2) rewrites only the `stale` flag of the index.

---

## 4. Kubo HTTP RPC Transport and Pin/MFS Ownership

### 4.1 Transport

1. Every call MUST be an HTTP `POST` to `<endpoint>/api/v0/<command>`. An endpoint path prefix is preserved; query arguments are URL-encoded. Redirects MUST NOT be followed.
2. When a token is configured it is sent as `Authorization: Bearer <token>`. A Client MUST refuse to send a bearer token over plain `http` to a non-loopback host.
3. **Endpoint discovery** when `rpc_url` is blank, first usable wins:
   1. `$IPFS_PATH/api`;
   2. `<user.home>/.ipfs/api`;
   3. `/api`, only if neither file above yielded an endpoint;
   4. `http://127.0.0.1:5001`.

   An `api` file MUST contain a multiaddr `/ip4|ip6|dns4|dns6|dns/<host>/tcp/<port>[/http]` or `127.0.0.1:<port>`. Entries whose host is not a loopback literal (or `localhost` for DNS forms) MUST be ignored. Auto-discovered endpoints are restricted to loopback.
4. **Private-key export** (`key/import`) MUST target a loopback endpoint, or an `https` endpoint with a bearer token. It also requires peer confirmation when the endpoint is remote, the PeerID is unknown, or the PeerID differs from `lastActivePeerId` or equals `keyExportPendingPeerId` (Spec 02).
5. **Timeouts:** connect 3 s; control calls 10 s; `name/resolve`, `ls`, and `pin/add` 30 s; `name/publish` 5 min; `add` 24 h. Streaming responses (`cat`, `add`) use an **idle watchdog of 30 s** between received chunks (polled at a 500 ms default interval), read through a 64 KiB buffer, and response headers must arrive within the call timeout plus 1 s. Streaming HTTP error bodies retain at most 512 bytes.
6. **Stream integrity:** a non-empty `X-Stream-Error` header, a `Content-Length` mismatch, an expected-size mismatch, an expected-SHA-256 mismatch, or a byte cap overrun MUST fail the transfer and delete the partial file. Completed files are `fsync`ed.
7. **CID grammar:** `Qm[1-9A-HJ-NP-Za-km-z]{44}` (CIDv0) or `b[a-z2-7]{50,100}` (base32 CIDv1).
8. **Peer identity:** `id` returning HTTP 404, 405, or 501 means "PeerID unknown"; any other failure is an error.
9. **Health:** `ONLINE` iff `version` succeeds and `diag/healthy` returns 200 with a body that is not `false` (the trimmed diagnostic body is compared case-insensitively with `false`) and, if the body starts with `{`, `Healthy`/`healthy` is not `false`; JSON health flags are inspected only for such bodies. HTTP exceptions and `IllegalArgumentException` produce `DEGRADED`. Other `IOException` failures produce `OFFLINE`, including a missing `Version` and malformed JSON from `version`.

| Command | Parameters used |
| --- | --- |
| `version`, `diag/healthy`, `id`, `key/list` | — |
| `name/resolve` | `arg=/ipns/<name>` (a leading `_dnslink.` is stripped first; the response `Path` MUST parse as a CID, Spec 03 §2.5.2 step 5.1) |
| `name/publish` | `arg=/ipfs/<cid>`, `key`, `lifetime` |
| `ls` | `arg`, `size=false`, `resolve-type=false` (top level) or `true` (tree walk) |
| `cat` | `arg=<cid>` or `arg=<cid>/<path>` |
| `files/stat` | `arg=<mfs path>` or `/ipfs/<cid>/<path>` |
| `files/mkdir` | `arg`, `parents=true` |
| `files/cp` | `arg=/ipfs/<cid>`, `arg=<mfs path>` |
| `files/rm` | `arg`, `recursive=true` |
| `pin/add` | `arg`, `recursive=<bool>` |
| `pin/rm` | `arg`, `recursive=<bool>` |
| `pin/ls` | `type=recursive\|all`, zero or more `arg` (an explicit pin listing uses `type=all` with no `arg`) |
| `add` | `wrap-with-directory=true`, `cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`, `pin=<bool>` |
| `key/import` | `arg=<name>`, `format=pem-pkcs8-cleartext` (multipart) |
| `key/rm` | `arg` |

### 4.2 Single-Stream Directory Upload

Publishing uploads a whole directory as one `multipart/form-data` request body produced by a single streaming source (`MultipartDirectoryStream`):

1. Boundary `chickpkg-<uuid>`. Each part: `--<boundary>\r\nContent-Disposition: form-data; name="file"; filename="<path>"\r\nContent-Type: application/octet-stream\r\n\r\n<bytes>\r\n`, terminated by `--<boundary>--\r\n`.
2. `<path>` is the package-relative path, URL-encoded with `/` kept literal, space as `%20`, `*` as `%2A`, and `~` literal.
3. Exactly one file is open at a time. Each path is re-validated as a contained, non-symlink regular file when opened. The stream is wrapped in a **256 KiB** buffer so small files are coalesced into large reads, while Kubo chunks content into **1 MiB** blocks (`chunker=size-1048576`).
4. Cancellation closes the stream and the open file immediately.
5. The NDJSON `add` response is parsed line by line (each line ≤ 1 MiB). The root CID is the `Hash` of the entry whose `Name` is empty.
6. While streaming, the source feeds every byte of each file into a SHA-256 context and counts it. When a file's last byte has been read it records the digest and the length under that part's `<path>`. These per-file digests and sizes are returned to the caller together with the root CID. The upload is complete only after the closing boundary has been queued, so a stream that ended early yields `Incomplete directory upload` and no result. A publisher compares the recorded values with the scanned index and with the signature text before committing anything (Spec 02 §6.3).

### 4.3 Batched Pin Verification

`findMissingPins(targets, recursiveOnly)`:

1. A single target is checked with one `pin/ls?arg=<t>&type=<type>`.
2. Otherwise targets are sent in chunks of at most **64** `arg`s and at most **6,000** characters of the complete encoded `/api/v0/pin/ls?type=…` path and query (always at least one `arg`), with `type=recursive` (recursive-only) or `type=all`.
3. A 200 response with non-empty `Keys` marks the whole chunk present. A 200 with empty `Keys`, a 500 whose body contains `not pinned`, or a 400 triggers a per-target fallback for that chunk only. Any other status is an error.
4. Reconciliation MUST NOT issue an unfiltered `pin/ls`. Only the explicit `ipfs.pinControl` `list` action (Spec 03 §2.9) does.

**`PinKind`** (from `pin/ls?type=all&arg=<t>`): `RECURSIVE` if any entry is recursive; else `DIRECT`; else `INDIRECT`; else `UNKNOWN` when entries exist with unrecognized types; `ABSENT` when there are none or Kubo answers `not pinned`.

### 4.4 Seeding Policies and Pin Replacement

`policy.seeding` drives the desired pins for every subscription and on-demand apply:

| Policy | Root pin | Direct pins | MFS link |
| --- | --- | --- | --- |
| `none` (default) | none | none | removed (CID-guarded) |
| `installed_only` | `<cid>` with `recursive=false` | the root CID itself, followed by `<cid>/<path>` with `recursive=true` for every `MANAGED` file not kept as a user edit | removed. Linking the root would protect policy-excluded BGA from GC. |
| `full_pack` | `<cid>` with `recursive=true` | none | `/chick-pkg/sub/<id>` (subscription) or `/chick-pkg/ondemand/<id>` (on-demand). A warning is emitted when `include_bga = false`. |

Publications use `OwnerKind.PUBLISHED`. The upload always uses `pin=false`, so a failed or cancelled upload leaves nothing pinned. After the upload is verified (Spec 02 §6.3), the publisher takes the data lock and, in that one critical section, adds the recursive root pin, releases the previous root pin of the same publication, creates or updates the MFS link and saves `state.json`. A step that fails is rolled back (previous pin and link restored, a pin newly created by the attempt removed) and the failure propagates. The publication record is saved before IPNS publication. When seeding is kept (the default) the PeerID MUST be known, or the publish fails with `Cannot identify Kubo peer for pin ownership`. The uploaded root is pinned recursively and linked at `/chick-pkg/pub/<id>`. Disabling seeding and MFS for a publish (`--no-mfs`) skips both the pin and the link and releases any previous pin and link of that publication. Cleanup and MFS-drift conditions produce warnings while publication continues.

**`replacePins(owner, record, root, direct)`** MUST:

1. Compute obsolete = previous `directPins` ∪ {previous `pinnedCid`}.
2. **Downgrade** (`full_pack` → `installed_only` on the same root): if the root is not shared with another owner and its current kind is `RECURSIVE` or `UNKNOWN`, remove the recursive pin first.
3. Pin the root (recursive iff `direct` is empty) and each direct path (`recursive=true`), recording the first valid CID returned for each direct path in `resolvedPins`. If no CID is returned, retain that path's previous mapping when available. An HTTP 500 `already pinned` reply counts as success but supplies no resolved CID for that path. Under `installed_only`, `direct` contains the root CID itself: pin the root once with `recursive=false` and skip it in the subsequent recursive path loop (`resolvedPins` MAY include the root-to-root mapping). Cross-path shared-leaf protection depends on an available `resolvedPins` mapping.
4. For each obsolete path not in the new set: skip it if it, or its previously resolved leaf CID, is still active in the new set or pinned by another owner (§3.4). Otherwise remove it **according to its actual `PinKind`**: `RECURSIVE` → `recursive=true`; `DIRECT` → `recursive=false`; `UNKNOWN` → `recursive=true` unless it is the previous root of an `installed_only` record; `ABSENT`/`INDIRECT` → nothing.
5. Store the new `pinnedCid`, `directPins`, and `resolvedPins`. The caller mirrors them on the package record and sets `lastActivePeerId` only if it was blank.

### 4.5 MFS CID Guard

All Client-owned MFS entries live under `/chick-pkg/{sub,pub,ondemand}/<id>`. An MFS path MUST be absolute and contain no `\`, no `//`, no characters below U+0020, and no `.`/`..` segments (this check does not cover every Unicode control character). A trailing `/` is trimmed, and `/` itself is never linked or removed. An entry is "missing" on HTTP 404, or on HTTP 500 whose body contains `does not exist` or `not found`.

**Link** (`safeMfsLink(path, expectedPrev, newCid)`):

1. If another owner on this peer uses `path`, refuse.
2. `files/stat` the path. If it exists with a CID that is neither `newCid` nor the CID this owner recorded (`expectedPrev`), refuse: record `mfsPath` with an empty `mfsCid` and emit a `DRIFT_MFS` warning. Foreign content is never overwritten.
3. Otherwise (`mfsLinkPathChecked`): if it already equals `newCid`, do nothing. Else `files/mkdir parents=true` the parent, remove an existing entry only via `filesRmIfMatches` against the CID just observed (a concurrent change aborts with `DRIFT_MFS`), then `files/cp /ipfs/<newCid> <path>`.

**Remove** (`safeMfsRemove(path, expectedCid)`):

1. If another owner on this peer uses `path`, keep the entry and clear only this owner's reference.
2. Absent → success. Present with a CID ≠ `expectedCid` → blocked (`DRIFT_MFS`, `mfsDriftBlocked: true`; the entry and this owner's reference are retained).
3. Otherwise `filesRmIfMatches`: re-`stat` **immediately** before `files/rm recursive=true` and refuse on mismatch. A chunked-transfer trailer protocol error on `files/rm` counts as success only if a follow-up `stat` shows the entry gone.

**Raw CID unpin** MUST be refused with a policy error when `isCidPinnedByAny` holds (peer-dependent as defined in §3.4). Otherwise it removes the pin by kind (`RECURSIVE` → recursive; `DIRECT`/`UNKNOWN` → non-recursive).

### 4.6 Scoped Unpin

`unpinTarget(id, scope)` with `scope` ∈ {`BOTH`, `SUBSCRIPTION_ONLY`, `PUBLISHED_ONLY`}:

1. Under the data lock, select the package owner (unless `PUBLISHED_ONLY`) and the published owner of the current peer (unless `SUBSCRIPTION_ONLY`). If no selected package or publication record exists, return `Unknown target` as a warning.
2. For each owner: release all pins (§4.4 with empty desired set), then remove its MFS link (§4.5). An MFS failure becomes a warning.
3. If the PeerID is unknown and per-peer records exist, retain them with the warning `Peer unavailable, scoped records retained`.
4. Report `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, and `warning` (prefixed `DRIFT_MFS: foreign entry retained.` when blocked). `pinsRemoved` indicates that a selected ownership record previously contained pins. `mfsRemoved` indicates successful release of an MFS reference, including an already-absent or shared entry. Neither flag guarantees physical deletion on Kubo.

---

## 5. Three-Plane Reconciliation and Diagnostic Logging

### 5.1 Planes

Reconciliation is **read-only with respect to files, pins, and MFS**. It reports three orthogonal planes that never mask one another:

| Plane | Values |
| --- | --- |
| Local | `lifecycle` (§3.1); `localStatus` ∈ {`OK`, `DRIFT`, `MISSING`, `CLEANUP_PENDING`, `RECOVERY_PENDING`}; boolean `localDrift = (localStatus ≠ OK)` |
| Node | `NodeReconcileState` ∈ {`UNCHECKED`, `CHECKING`, `ONLINE`, `DEGRADED`, `KUBO_OFFLINE`}. `UNCHECKED`/`CHECKING` are UI-only and never returned by a reconcile. |
| Drift | Set of `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`, reported as an array in enum order |

### 5.2 Algorithm

1. Acquire the data lock; load config and state (with the journal overlay).
2. Health check → `ONLINE` / `DEGRADED` / `KUBO_OFFLINE`. When reachable: read the PeerID and `key/list` (either failing degrades the node). For every local keystore key, a missing Kubo key is `DRIFT_KEY` and a different key `Id` is `KEY_MISMATCH` (top-level `keyDrifts`/`keyDetails`).
3. `peerChanged` = current and previous `lastActivePeerId` are both known and differ. The peer plane audited is the current peer when reachable, else the last active peer.
4. **Per package** (optionally one `id`):
   - Local: records in `RECOVERY_PENDING`/`CLEANUP_PENDING` report that value. Otherwise every `MANAGED` file must exist as a regular file with the recorded size and, with `verifyHashes`, the recorded SHA-256, else `DRIFT` with a detail line.
   - Node (when reachable): add `PEER_CHANGED` if applicable. Check the recorded pins with §4.3: recursive-only for the root under `full_pack` and for all direct paths, any type for the root under `installed_only`. Missing pins → `DRIFT_PIN`. If `mfsPath` is set, `files/stat` must equal `mfsCid`, else `DRIFT_MFS`.
   - Pin and MFS inspection exceptions mark the node audit incomplete and degrade node health; they are never reported as drift. Local managed-file inspection exceptions instead produce `localStatus: DRIFT`, `localDrift: true`, and a `Cannot inspect …` detail.
   - `seedingState` is derived from the audited peer record: direct pins → `PINNED_INSTALLED`, root only → `PINNED_FULL`, else `UNPINNED`.
5. **Per publication:** `localStatus` is `OK` if `localDir` is an existing directory, else `MISSING`. Node checks as above, plus a key check of `keyName` against `ipnsId`.
6. **Persist** (only for the configured endpoint; a transient probe with an override configuration persists nothing): set `lastReconciledEpochMs`, and set `lastActivePeerId` **only if it is blank**. If a journal exists, the save MUST start from the on-disk snapshot so journal lifecycle overlays are not persisted.

**`lastActivePeerId` stability.** Ordinary reconcile, sync, publication ownership recording, and unpin initialize `lastActivePeerId` only when it is blank and MUST NOT overwrite a non-blank value. Explicit acknowledgement (`peer-ack`) and successful confirmed key import may replace it. Acknowledgement requires a reachable PeerID (optionally equal to a confirmed value), and if the previous `lastActivePeerId` differs it arms `keyExportPendingPeerId` before updating `lastActivePeerId`. Automatic key import updates `lastActivePeerId` after successful IPNS publication. `keyExportPendingPeerId` is cleared only when it equals the confirmed PeerID; existing-key reuse and unknown-peer approval do not clear it.

### 5.3 Report Shape

`ReconcileReport`: `nodeState`, `kuboVersion`, `endpoint`, `peerId`, `previousPeerId`, `peerChanged`, `checkedAtEpochMs`, `hasLegacyUnattributed`, `packages[]`, `published[]`, `keyDrifts[]`, `keyDetails[]`.

- `packages[]`: `id`, `name`, `origin`, `lifecycle`, `localStatus`, `localDrift`, `seedingState`, `lastCid`, `pinnedCid`, `mfsPath`, `mfsCid`, `actualMfsCid`, `drifts[]`, `details[]`.
- `published[]`: `id`, `name`, `version`, `localDir`, `localStatus`, `localDrift`, `cid`, `pinnedCid`, `mfsPath`, `actualMfsCid`, `keyName`, `ipnsId`, `drifts[]`, `details[]`.

### 5.4 Opt-In Diagnostic Log

1. Enabled only by `policy.debug_log = true`. Logging is initialized at process startup; the GUI also reconfigures logging when local settings are applied or the debug checkbox changes. If the configuration cannot be loaded, logging stays disabled. When disabled, the logger MUST perform **zero filesystem I/O**.
2. File: `<dataDir>/debug.log`, UTF-8, append-only. Line format: `<ISO-8601 UTC instant> [<mode>:<pid>] <event> <detail>\n`, where `<mode>` ∈ {`stdio`, `gui`, `cli`}.
3. **Rotation:** before a write, if `debug.log` is a regular file of at least **2 MiB**, it is renamed to `debug.log.1`, replacing any previous generation (one generation kept).
4. **Symlink refusal:** a symlinked `debug.log` suppresses writing. A symlinked `debug.log.1` suppresses rotation while allowing append to `debug.log`.
5. **Redaction** (applied to event and detail): CR, LF, and ASCII control characters (U+0000–U+001F and U+007F) become spaces; other Unicode control characters are not covered. PEM `-----BEGIN … PRIVATE KEY-----` through end of line → `[REDACTED_KEY]`. `privateKeyPkcs8B64` / `private_key_pkcs8` / `private_key` values → `private_key=[REDACTED]`. `Authorization` values → `Authorization=[REDACTED]`. `Bearer <token>` → `Bearer [REDACTED]`. Event and detail are sanitized and truncated independently to 600 UTF-16 code units plus `...` when exceeded; the complete line may therefore exceed 600 characters.
6. Successful bulk Kubo calls (`cat`, `pin/add`, `pin/ls`) faster than **500 ms** are not logged. Chart hashes in routing events are shortened to 12 characters.
7. Logging failures MUST be swallowed and MUST NOT affect the operation being logged.
