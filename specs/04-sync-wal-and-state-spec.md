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
4. *Trust gate.* An `ipns://k51…` (or `k51…`) subscription selects that `k51…` as `expectedDelegatedIpns` (Layer 1 delegation match: `envelope.delegated_ipns == <k51>` and `envelope.ipns_id != <k51>`), while `rec.trustedIpnsId` anchors the offline `publisher` signer via TOFU (Layer 2, Spec 02 §5.2). A root MUST carry `chick-pkg-sig.json` when an `ipns://k51…` address is configured, a trusted publisher signer is recorded, or it is indexed and the kind is `subscription` (`Missing signature for trusted package`). A `snapshot` whose CID differs from the recorded one first has its trust record cleared (Spec 02 §5.2.1). A `mode = index_only` subscription MUST refuse a root that is not indexed (`Index-only sync requires chick-pkg-index.json`). An indexed root also requires that the index and signature artifact paths of §3.6 are regular files or absent (`Invalid generation path`).
5. *RESOLVING.* For an indexed root the Client reads exactly three small documents: `chick-pkg-index.json`, `chick-pkg.toml` when present, and `chick-pkg-sig.json` when present (16 MiB cap each). It checks the entry and size limits, binds the TOML to the index and verifies the signature with the digest rebuilt from the index (Spec 01 §6.3, Spec 02 §5.2). No payload file is read, hashed or transferred in this phase. A root without an index is read as before: an unsigned manifest MAY be synthesized from H1 instead of re-read only when the CID is unchanged, the recorded `files` are nonempty, and either the record's `includeBga` or its `tracksExclusions` is true. Otherwise the TOML tree, JSON manifest or plain tree is read (Spec 01 §1).
6. Record `resolvedCid`, set `resolvedAtEpochMs` to the current time and clear `stale`.
7. *`index_only`.* For `mode = index_only` the Client stops after step 6. It records `pendingIndexCid = resolvedCid`, sets the lifecycle to `UNINSTALLED` when nothing was ever installed (blank `lastCid`), `INSTALLED` when `resolvedCid` equals `lastCid` with recorded files, and `UPDATE_AVAILABLE` otherwise. It saves the verified generation (section 3.6) and `state.json` and reports zero downloaded and deleted files. No file, pin or MFS entry changes, **for every `seeding` value**: a new `index_only` subscription creates 0 pins and 0 MFS links, and under `full_pack` it neither pins nor downloads the pack. `upToDate` is true when `resolvedCid` equals the previously recorded `resolvedCid`.
8. *`full_install`, STAGING and apply.* Plan (§1), then apply (§2). For an indexed root the plan MAY use the stat cache (§1.9) when the CID is unchanged and the recorded `installRoot` equals the current `ipfsRoot`. The record's `installedScope` becomes `FULL` when `include_bga` is true and `NON_BGA` otherwise, and `pendingIndexCid` is cleared. In `STAGING` the Client fetches only the planned downloads, each file once. The TOML bytes already read in RESOLVING are written into staging and verified against the indexed size and SHA-256 instead of being transferred again, so no byte is read twice from Kubo. If the apply throws, subscription sync attempts immediate recovery before surfacing the error. (On-demand downloads recover offline before lookup and again after opening Kubo when a remote hint is needed; an on-demand apply failure may leave the journal for the next recovery, see §2.3.)
9. After a successful apply of an indexed root the Client saves the verified generation and a fresh stat cache (section 3.6). After a successful apply of a root that is not indexed and has a different CID than the recorded generation, it deletes the stored generation artifacts.
10. After the entire selected sync loop completes successfully, the accumulated newly added or updated chart paths are appended to the library outbox (Spec 03 §2.8). A lock or I/O failure may defer delivery.

Changing `mode` from `full_install` to `index_only` (for example through `config-set`) deletes nothing. Installed files, existing pins and MFS links and the recorded `lastCid` stay as they are until an explicit unpin or removal (§4.6, §2.7), and later syncs only refresh the stored generation and `pendingIndexCid`. Changing `mode` back to `full_install` lets the next sync plan the difference between the installed files and the generation as in step 8.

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
  "stagingDirName": ".staging-Sample Pack-550e8400-e29b-41d4-a716-446655440000",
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
| `stagingDirName` | Optional (v3 additive). Exact `.staging-<safePkgName>-<uuid>` directory name used by optimistic lock-free staging; validated on recovery to start with `.staging-` and resolve as a contained direct child of `ipfsRoot`. When omitted, recovery falls back to `.staging-<packageName>`. |
| `targetCid` | Target content CID retained in the rollback-completion journal. |
| `backups` | Package-relative paths copied to the rollback area. |
| `createdTargets` | Package-relative paths of downloads whose targets did not exist before the move. |
| `prevRecord` | Snapshot of the previous package record, or `null` if there was none. |

Entries in `backups` and `createdTargets` MUST be package-relative. `ipfsRoot` is absolute and is checked against the trusted current root. Recovery MUST reconstruct every absolute path from the **current** trusted `ipfsRoot` and the validated `packageName` / optional `stagingDirName`, never from absolute paths in the journal: `packageDir = <ipfsRoot>/<packageName>`, `stagingDir = <ipfsRoot>/<stagingDirName>` (defaulting to `<ipfsRoot>/.staging-<packageName>` when `stagingDirName` is absent), with `payload/` and `rollback/` subdirectories.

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

0. **3-phase optimistic lock-free staging (sync & download).** Subscription sync (`PackageService.syncSubscriptions`) and chart downloads (`ChartDownloadService.downloadByRequest`: `installSong`, `hints.ipfs`, `appendIpfs`) split work into three phases:
   - **Phase 1 (short `L0`):** recover any pending journal, garbage-collect unleased orphan `.staging-*` directories when `tx.journal` is absent, and read a snapshot of `config.toml`, `state.json`, and trust anchors before releasing `L0`.
   - **Phase 2 (lock-free, no `tx.journal`):** perform Kubo resolution, signature/manifest verification, 3-way diff planning, and file transfer into a unique directory `<ipfsRoot>/.staging-<safePkgName>-<uuid>` guarded by a non-blocking OS `FileLock` on `.lease` (with `payload/` and `rollback/` subdirectories). Run `StagingVerifier` (Spec 03 §3.3) before committing. On any failure or cancellation, close `.lease` first (required on Windows NTFS) and delete the staging directory; `tx.journal` is never written during network transfer, so `chart.resolve` never reports `stale_local` while a transfer is in flight.
   - **Phase 3 (short `L0` optimistic commit):** re-acquire `L0`, recover if needed, and re-validate that `ipfsRoot`, subscription/policy settings, `PackageRecord` state, TOFU trust anchors, and planned local file hashes still match the Phase 1 snapshot. If any precondition changed (for example, a concurrent sync committed first or `ipfs_root` changed mid-transfer), abort fail-closed, close `.lease`, and delete the staging directory without writing `tx.journal` or mutating `packageDir`, `state.json`, or Kubo pins. Otherwise execute `BACKUP_OLD → MOVED_NEW → COMMITTED` writing `tx.journal` with `stagingDirName`, release `.lease` before deleting `stagingDir` at `COMMITTED`, and run orphan `.staging-*` GC.
   - **Orphan `.staging-*` GC:** runs under `L0` only when `tx.journal` is absent. For each non-symlink `.staging-*` directory under `ipfsRoot`, it performs a **non-blocking** probe (`waitMs = 0`) on `.lease`; if the probe succeeds, it closes the probe handle first and deletes the orphan tree. Actively `.lease`-locked staging directories are preserved, and `L0` MUST NEVER wait on `.lease`.
1. **Direct 1-shot `STAGING` (legacy/direct apply).** When `WalUpdater.apply` is invoked directly, write the journal at `STAGING`, wipe and recreate `payload/` and `rollback/`, fetch each planned download with:
   - a cap of min(per-file limit, remaining package budget);
   - the expected size from H2, or from `files/stat` when H2 has neither size nor hash;
   - the expected SHA-256 from H2 when known.
   A mismatch MUST fail the apply. Then run the `StagingVerifier` (Spec 03 §3.3); on failure the Client MUST delete the staging tree **and the journal** and rethrow, leaving no trace. Finally compute `createdTargets`.
2. **`BACKUP_OLD`.** For every `DOWNLOAD_UPDATE`, `BACKUP_ORIG_AND_UPDATE`, or `DELETE_MANAGED` whose target is an existing regular file:
   - for `DELETE_MANAGED` and `DOWNLOAD_UPDATE`, re-hash the target and abort (`Local file changed during staging`) unless it still equals the recorded hash;
   - copy the target to `rollback/<path>`;
   - for `BACKUP_ORIG_AND_UPDATE`, also copy it to its reserved `.orig` slot (§1.6). These user-facing `.orig` copies are not journaled.
   Then write the journal at `BACKUP_OLD` with `backups` and `createdTargets`.
3. **`MOVED_NEW`.** Write the journal at `MOVED_NEW` **before** the first move. Move each payload file to its target, delete each `DELETE_MANAGED` target, rebuild the record (`lifecycle = RECOVERY_PENDING`, `lastCid`, `includeBga`, `tracksExclusions = true`, `lastSyncEpochMs`, `files`, `chartHashIndex`), apply the configured Kubo pin and MFS changes (§4.4), set `installRoot = ipfsRoot`, and save `state.json`.
4. **`COMMITTED`.** Write the journal at `COMMITTED`, save the record as `CLEANUP_PENDING`, delete the staging tree, save the record as `INSTALLED`, then delete the journal.

**`PARTIAL_APPLY`.** A subset of a generation, such as one song unit installed by `download` (Spec 03 §2.5.2 step 3), uses the same stages with a subset manifest and differs only in the commit rebuild of step 3. The stat cache of the package is invalidated first.

- Out-of-scope recorded files and their `chartHashIndex` entries stay as they were. Only the subset's entries are added or updated. The record's `files` is not cleared.
- `lastCid` is set to the target CID only when it was blank. `includeBga` and `tracksExclusions` keep their values and the recorded policy is untouched.
- `installedScope` becomes `PARTIAL` unless it is already `FULL` or `NON_BGA` **for the same `lastCid` generation** (when the target CID differs from `lastCid`, `installedScope` drops to `PARTIAL`).
- MFS is never touched, and no existing pin is released or replaced. Pins follow `policy.seeding` (§4.4) and **accumulate across generations**: `none` adds no pin; `installed_only` direct-pins each intermediate directory (`recursive=false`) and adds a recursive pin `<targetCid>/<path>` for each `MANAGED` file of the installed song unit, without pinning the root, and merges it with the pins recorded for earlier generations, so a record can hold `<cid1>/<song1>` and `<cid2>/<song2>` pins at once; `full_pack` neither pins nor downloads the rest of the pack and adds the warning `Partial install skipped full_pack seeding and MFS`. Whole-pack seeding only follows a full `sync`.
- The `StagingVerifier` of Spec 03 §3.3 still runs before `BACKUP_OLD`, and recovery (§2.3) is identical.

A later full `sync` of the same package computes the plan against the recorded files and installs whatever is missing, so a partial install never blocks a full one.

Cancellation is cooperative and is checked at selected boundaries (file operations and stage transitions up to `COMMITTED`). A cancellation arriving after the last applicable checkpoint may still permit commitment and success.

### 2.3 Recovery

**Read-only startup.** Opening the GUI or handling `initialize` MUST NOT replay the journal. `handleInitialize` reports `recoveryPending` and defers the pending `library/added` drain while `tx.journal` exists. The GUI displays a recovery banner. Use `--cli recover` for explicit local recovery under `L0` without starting a transfer. A corrupt journal requires the separate quarantine procedure below.

Recovery MUST run before every sync and at the start of every apply. On-demand downloads recover offline before lookup and again after opening Kubo when a remote hint is needed. Subscription sync attempts immediate recovery after an apply failure; an on-demand apply failure may leave the journal for the next recovery. Staging-verifier failures explicitly attempt cleanup (§2.2 step 1).

1. No journal file → nothing to do.
2. Parse strictly (suite index §5) with the single journal validator shared with the state-load overlay below. `schemaVersion` MUST be **present** and an exact integer in **{2, 3}** (writers write `3`), `stage` MUST be a known stage, `packageName` MUST be a string that passes package-name validation (Spec 01), and optional `stagingDirName` (when present) MUST be a `.staging-`-prefixed single safe path segment resolving inside `ipfsRoot`. Otherwise refuse with an error (`Corrupt tx.journal: …`) and perform **no filesystem mutation**. A missing or unsupported `schemaVersion` is rejected on both paths.
3. If the journal has `ipfsRoot` and it differs from the current `ipfsRoot`, refuse (`Restore previous ipfs_root before journal recovery`).
4. Check containment of the package and staging directories under the configured `ipfsRoot` using the validated name.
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

Rollback restores journaled backup targets and removes journaled newly created download targets, and restores the record. User-facing `.orig` copies and newly created package directories are not journaled for removal and may remain after rollback.

**Remote effects before commit.** Pin and MFS calls run during `MOVED_NEW`, before saving the updated state and writing `COMMITTED`. A failure can leave only some remote changes applied, or leave the peer record out of step with Kubo. Local rollback preserves `kuboPeers` and cannot undo those remote calls. `reconcile` audits the recorded ownership and reports observable drift without modifying pins or MFS. Inspect the node for unrecorded effects. A subsequent sync can reapply policy, and foreign MFS entries require an operator decision.

**Lifecycle overlay.** When `State.load` reads `state.json` and a journal exists, the journal's `packageId` record MUST be presented as `CLEANUP_PENDING` (stage `COMMITTED` or `ROLLED_BACK`) or `RECOVERY_PENDING` (other stages), creating a placeholder record if needed. This read path applies the same validation as recovery step 2 (one shared parser) and fails closed on a journal that does not pass it. The overlay MUST NOT be persisted by read-only operations (§5.1).

**Corrupt-journal quarantine.** A journal that fails the validation above blocks every sync, recovery and overlay-aware state load, and nothing deletes it automatically. The operator command `--cli journal-quarantine` (Spec 03 §5.3) is the only recovery path. Under `L0` (§2.6) it re-reads `tx.journal` and MUST move it, by rename, to the first free name `tx.journal.corrupt-<epochMs>` **only if** reading it as UTF-8 text or the validation of step 2 fails. A missing, blank or unsafe `packageName` fails step 2. A root mismatch or containment failure does not establish corruption. The command MUST refuse a valid journal (`Refusing to quarantine valid tx.journal`) and a missing, non-regular or symlinked one, and an I/O error while reading it is not evidence of corruption and is raised unchanged. Quarantine changes no record, file, pin or staging tree; the next sync recomputes its plan.

### 2.4 Junction-Safe Tree Deletion

`deleteTree(dir)` MUST refuse when `dir` or any directory reached during the walk is a symbolic link or a reparse point (NTFS junction or mount point). It MUST NOT follow links. A symbolic-link file encountered as a leaf is unlinked, never followed. Each file and directory deletion uses the backoff of §2.5.

### 2.5 Durable Writes and Filesystem Backoff

1. **Atomic durable write** (used for `state.json`, `config.toml`, `tx.journal`, the per-subscription artifacts of §3.6, and the publisher's `chick-pkg-index.json` and `chick-pkg-sig.json`): write to the sibling `<name>.tmp.<uuid>` created exclusively, `fsync` the data, rename over the target atomically (falling back to a replacing non-atomic move only where atomic move is unsupported), and always remove the temporary file.
2. **NTFS backoff:** operations routed through the backoff helpers (sharing violations, transient locks from scanners or indexers) retry a `FileSystemException` after **50, 100, 200, 400, 800 ms** (6 attempts total); the last error is then raised. Direct append moves (Spec 03 §4.3) and the v1 backup copy do not use these helpers.

### 2.6 Data Locks (`L1` → `L0`)

Two OS file locks serialize persistent state. They are always acquired in the order **`L1` → `L0`**.

| Level | File | Protects |
| --- | --- | --- |
| `L1` (IPNS lock) | `<dataDir>/locks/ipns-<id>.lock` | One `name/publish` per IPNS ID across all processes. `<id>` is the IPNS ID when it matches `[A-Za-z0-9_-]{1,80}`, otherwise the lowercase hex SHA-256 of its UTF-8 bytes. Locks of different IDs never block one another. The lock file is permanent and MUST NOT be deleted. |
| `L0` (data lock) | `<dataDir>/chick-pkg.lock` | The short persistent-state read-modify-write sections of `state.json`, `config.toml` and `tx.journal`, including the pin and MFS ownership commits. |

1. Every persistent-state read-modify-write section in every launch mode (GUI, CLI, daemon) MUST hold an exclusive OS file lock on `L0`. The lock is not re-entrant.
2. **Backoff.** Acquiring `L0` polls every **25 ms** for up to **2,000 ms**, checking cancellation between polls, and then fails with `Another chick-pkg operation is already in progress in this JVM` or `Another chick-pkg operation is already in progress (<lockFile>)`. A holder in the same JVM counts as contention in the same way as another process. A `download` request reports the final failure as `Data lock busy: another chick-pkg write still holds it after 2000 ms` (Spec 03 §2.5.2 step 1). The library outbox append and drain (Spec 03 §2.8) do not wait and fail immediately. `chart.resolve` and `--cli lookup` never take `L0` (Spec 03 §2.10).
3. **Process coordination.** Reserve the canonical lock path inside the JVM before opening its channel. Release the OS lock and close the channel before freeing that reservation. A second descriptor closed by a contender can release the process’s POSIX lock.
4. **Short sections.** `L0` MUST NOT be held across long lock-free Kubo operations: the audit of `reconcile` (§5.2), the network resolution/verification/staging phases of `download` and `pack.syncNow` (§2.2), and the upload and `name/publish` of a publication (Spec 02 §6.3, §4.4 below). `download` and `pack.syncNow` hold `L0` only for their short snapshot and optimistic re-validation + WAL commit sections; their per-staging `.lease` OS lock is purely a liveness marker for orphan GC and MUST NEVER be waited on while holding `L0` (no new `L1` lock category is introduced). Outside those short commits, the only Kubo calls allowed inside `L0` are brief control checks (`/api/v0/id`, `pin/ls`) and the pin and MFS ownership commits (`pin/add`, `pin/rm`, `files/*`), each bounded by the timeouts of §4.1, so that ownership records and Kubo state change in one critical section. Unpin by ID is such a commit and runs as an asynchronous daemon job (Spec 03 §2.9), so that no control deadline can abandon a running holder.
5. **`L1` before `L0`.** A publication takes `L1` first and takes `L0` only for short commits while holding it. Waiting for `L1` is cancellable and polls every 250 ms without a deadline, so two processes that publish the same IPNS ID are serialized while different IDs proceed in parallel. A thread that holds `L0` and tries to acquire `L1` MUST fail immediately with `IllegalStateException` (`Lock hierarchy violation`) rather than wait, because the reverse order can deadlock.

### 2.7 Removal Guards

Removing a subscription (`removeSubscription`) MUST:

1. Refuse while `tx.journal` exists.
2. Delete the folder only when an existing record has a non-blank `lastCid` or nonempty `files` and a non-blank name. A non-blank `installRoot` MUST match the current `ipfsRoot`; otherwise skip deleting the folder (with a warning). The caller's expected-directory guard applies only when supplied: a differing resolved folder is skipped (with a warning).
3. Resolve the folder only via contained-child validation: validated package name, no escape from `ipfsRoot`, no symlink or junction, real-path containment.
4. Skip deleting the folder when it equals, contains, or is contained by any `published.<id>.localDir`, so a subscription can never delete a publisher's source tree. The overlap compares real paths, falling back to normalized absolute paths when resolution fails. Skipping package deletion also skips staging-directory deletion.
5. Release pins and MFS for the record's owner key before deleting files (§4.6), unless the caller passes `releasePins = false`. `releasePins` defaults to `true`; `--cli remove --keep-pins` and the GUI confirmation checkbox set it to `false`. With `false` the Client does not contact Kubo: Kubo pins and MFS links stay in place, and the per-peer records `kuboPeers.<peerId>.packages.<id>` are retained as orphans that keep protecting their CIDs (§3.4) and can still be released by ID (§4.6 item 1). With `true`, Kubo is contacted only when recorded Kubo state exists. If Kubo is then unreachable, fail with a dedicated offline error unless the caller explicitly allows offline removal (`--allow-offline`), in which case continue with a warning.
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

**`PublishedRecord`** (`published.<id>`): `id`, `name`, `version`, `localDir`, `cid`, `ipnsId` (the delegated Tier 2 package `k51…` when IPNS-delegated, or `""` for CID-only publications), `ipnsPublished`, `keyName` (the offline publisher key's display name), `publishedAtEpochMs`, and seven additive fields that a reader MUST treat as optional and that a writer omits when blank or zero: `keyId` (immutable publisher key ID; defaults on read to `keyName` for older records), `signerIpnsId` (the offline publisher's `k51…` identity), `ipnsKeyId` (the delegated Tier 2 package key's immutable ID), `ipnsKeyName` (the delegated package key's Kubo-safe `kuboKeyName`), `publishedFilesDigest` (the `files_digest` of the signature that was uploaded), `signedAtEpochMs` (that signature's `signed_at_epoch_ms`, omitted when `0`) and `cidProfile` (an identifier of how the CID was built, currently `kubo-v0-rawleaves-cidv1-1m`: CIDv1, raw leaves, 1 MiB chunker). The digest, timestamp, and key IDs feed the republication guard and the monotonic `signed_at` rule (Spec 02 §6.5, §6.6). A record written before these fields existed loads with empty or zero values. `ipnsPublished` is `false` while the record's current `cid` has not been published to IPNS. When `!ipnsPublished && !ipnsId.isBlank()`, this persistent marker is the only IPNS-pending state (§4.4), and a reachable reconcile reports it as `IPNS_PENDING` (§5.1); CID-only records (`ipnsId = ""`) are never `IPNS_PENDING`.

**`PeerPinRecord`**: `pinnedCid` (root pin), `directPins` (pinned IPFS paths; under `installed_only` this contains the root CID on full installs, intermediate directories and eligible file paths, §4.4), `resolvedPins` (pinned path → resolved directory or file CID; omitted when empty; MAY include the root-to-root mapping), `mfsPath`, `mfsCid`.

**`LegacyPinRecord`**: `pinnedCid`, `directPins`.

**`PackageLifecycle`**: `UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`. Reported lifecycle: a persisted `RECOVERY_PENDING`/`CLEANUP_PENDING` wins; a disabled subscription is `DISABLED`; no record is `UNINSTALLED`; an installed record whose subscription source is a literal CID different from `lastCid` is `UPDATE_AVAILABLE`. A record whose `installedScope` is `PARTIAL` is the exception: it is reported `INSTALLED`, not `UPDATE_AVAILABLE`, while the source CID equals its recorded `resolvedCid` (also when `lastCid` is blank), so a song unit installed from the current generation never leaves a record stuck in `UPDATE_AVAILABLE`.

### 3.2 Loading and Validation

1. An absent file is an empty v2 state.
2. Parse strictly. Validate `schemaVersion` on the **JSON tree** before deserialization (suite index §4.2): if present it MUST be an exact integer in **{1, 2}**; absent means `1`. Anything else MUST fail closed without writing.
3. A version-1 (explicit or implicit) document containing any of the six v2-only top-level keys — `lastActivePeerId`, `keyExportPendingPeerId`, `lastReconciledEpochMs`, `published`, `kuboPeers`, `legacyUnattributed` — MUST be rejected (explicit v1: `schemaVersion 1 cannot contain v2 fields`; unversioned: `missing schemaVersion with v2 fields`).
4. `packages`, `published`, `kuboPeers` (and each peer's `packages`/`published`), and `legacyUnattributed` MUST each be an object of objects when present and non-null; otherwise reject as corrupt. An unknown `lifecycle` or file `state` enum value MUST be rejected as corrupt.
5. **Unknown top-level keys** (anything other than `schemaVersion`, `packages`, and the six v2 keys) MUST be preserved by key and decoded value on every rewrite. JSON formatting and numeric lexical representations are not preserved: integer tokens fitting the signed 64-bit range are retained exactly, while other numeric tokens are converted to finite doubles and may lose precision. Unknown keys **inside** `PackageRecord`, `PublishedRecord` and `PeerPinRecord` objects (including those under `kuboPeers`) MUST be preserved in the same way on every load and save, so a newer writer's additive field (for example `"futureField": 1`) survives a rewrite by an older build. A known key always takes precedence over a preserved key of the same name. Unknown keys inside other objects (`legacyUnattributed` entries and `files` entries) are not preserved.

### 3.3 v1 → v2 Migration

1. Loading a v1 document migrates it in memory only; read-only operations MUST NOT write it.
2. Every v1 package record that carries `pinnedCid` or `directPins` MUST be quarantined into `legacyUnattributed.<id>`. Quarantined pins are never attributed to a peer, never released automatically, and still protect their CIDs from raw unpin (§4.5).
3. On the first save of a document loaded as v1, if `state.json.v1.bak` does not exist, the original file MUST be copied there first. An existing backup MUST NOT be overwritten. The document is then written as v2.

### 3.4 Pin Ownership Keys

`OwnerKey(kind, id)` with `kind` ∈ {`SUBSCRIPTION`, `ON_DEMAND`, `PUBLISHED`}. `SUBSCRIPTION` and `ON_DEMAND` share the `packages` namespace; `PUBLISHED` uses `published`. A subscription and a publication with the same `id` are distinct owners.

Ownership queries, each excluding the querying owner:

- **`isCidPinnedByOther(peer, owner, cid)`** — with a known peer: any other record of that peer whose `pinnedCid` equals `cid`, whose `directPins` contains it, or whose `resolvedPins` values contain it, **or any `legacyUnattributed` record that holds it**. With an unknown peer: the same test across record-level pins, `published.*.cid`, all peers, and all `legacyUnattributed` records. Both forms MUST return `true` for a CID held by a `legacyUnattributed` record, so no managed `replacePins` path can release a pin migrated from v1 (§3.3) without an explicit operator action.
- **`isCidPinnedByAny(peer, cid)`** — the above without exclusion. With a known PeerID it checks that peer's ownership records, all `legacyUnattributed` records, and all `published.*.cid`; with an unknown PeerID it additionally checks package mirrors and every peer. Ownership recorded solely against another known peer does not block a raw unpin on the current peer.
- **`isMfsPathUsedByOther(peer, owner, path)`** — any other record of that peer with the same path or a segment-boundary ancestor or descendant. Ignore trailing slashes. `/sub/a` and `/sub/ab` are disjoint.

`resolvedPins` protects file and directory CIDs shared through different paths. Before removal compare the actual CID against the new set, other owners on this peer and `legacyUnattributed` (§4.4). An unresolved path never authorizes removal.

**Peer scoping.** Only a live `id` response authorizes changes to `kuboPeers.<peerId>`, pin removal or MFS writes. The saved `lastActivePeerId` supports offline display and peer change detection. If the endpoint lacks `id`, retain all peer records. A full install with no peer history may add pins and quarantine them under `legacyUnattributed`. Partial installs skip seeding without a verified peer.

**Kubo pin model and operational boundary.**

1. Kubo keeps one pin table per node and does not reference-count it: a CID is pinned or it is not, and the table does not record who asked. The Client therefore cannot tell whether a pin was made by itself, by another tool or by the user, and it MUST NOT infer an "external" owner. Ownership exists only as the per-peer records of this section. A CID that no record claims is left alone, and a CID that a record claims (including `legacyUnattributed`) is never released while another record still claims it.
2. Whether a shared pin should disappear is therefore a choice of the operator, made when removing or unpinning (`releasePins`, §2.7; `unpin`, §4.6).
3. One Kubo instance MUST be managed by exactly one `dataDir`. Two data directories that manage the same Kubo instance can release each other's pins and MFS links, and the Client does not detect that situation.

**Identifier namespaces.** `SUBSCRIPTION` and `ON_DEMAND` owners share the `packages` namespace, and on-demand IDs are `cid-` followed by the first 16 characters of the CID (Spec 03 §2.5.2 step 5.2). To keep the two apart:

1. A new subscription `id` MUST NOT begin with `cid-` (any case) and MUST be a single safe path segment: no `/`, `\`, `..`, leading or trailing whitespace or control characters, and a valid package name (`Invalid or reserved subscription ID`). The rule applies to an `id` that is not yet in the configuration; an existing legacy ID is never renamed.
2. An on-demand download that finds a record under its `cid-<16>` ID MUST fail closed (`On-demand package ID collision`) unless that record has `origin = ON_DEMAND` and its recorded `lastCid`, when non-blank, equals the full resolved CID. It likewise fails when a configured subscription has the same ID (compared case-insensitively). It never overwrites the existing record or folder.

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
6. Each subscription MUST have a non-blank `id` and `source`. `id` values MUST be unique and `name` values (default: `id`) MUST be unique case-insensitively and valid package names (Spec 01). `enabled` defaults to `true`. `source_kind` MUST be `snapshot` or `subscription`, and `mode` MUST be `full_install` or `index_only`. Any other value, or a non-string, fails with `Invalid source_kind or mode for <id>`. A missing `source_kind` is inferred from `source` (a literal CID is `snapshot`, every other address is `subscription`), and a missing `mode` is `full_install`. Subscription `id` values are unique case-insensitively. `config-get` always emits both fields, and `config-set` writes them with the other managed keys (Spec 03 §5.4). Preserve legacy IDs on read, including historical trimming of stored lookup keys. Validate new IDs before trimming. An unsafe legacy ID allows local inspection, WAL recovery and explicit record removal. Skip unsafe artifact paths and remote changes.

**Layout-preserving writes.** All writes go through the managed-section merge of Spec 03 §5.4, serialized with TomlJ `Keep.LAYOUT` semantics: comments, blank lines, key order, unknown keys and tables, and the file's line-separator style (CRLF iff the existing file contains CRLF) MUST be preserved. The output MUST be re-parsed and decoded to verify equality with the requested configuration before an atomic durable write.

**Saving during recovery.** Under `L0`, `saveLocked` validates any active `tx.journal` before writing configuration and MUST reject a changed `ipfs_root` while the journal exists. Recover the transaction at its original root or quarantine a corrupt journal first. For an allowed edit, write `config.toml` and refresh subscription lifecycles from the raw `State.loadSnapshot` result. Never persist the journal view's synthetic records or `RECOVERY_PENDING` / `CLEANUP_PENDING` overlays. The configuration and state replacements are separate writes.

*Legacy:* when `config.toml` is absent, a pre-TOML `config.json` is read (never written) as a fallback.

### 3.6 Per-subscription artifacts

For each subscription that resolved an indexed root, the Client keeps three artifacts under `<dataDir>`. `<id>` MUST be a valid package name equal to the subscription ID, and each directory MUST be a contained child of `<dataDir>` that is not a link. A symlink or non-regular artifact path is refused. None of the three is ever placed inside `<ipfsRoot>/<name>/`, so the installed folder holds payload files only.

For an `ipns://<package-k51>` subscription, `verifyOffline` (Spec 02 §5.2.2) verifies the stored `signatures/<id>.json` against **both** the recorded offline publisher signer (`rec.trustedIpnsId` / `stored.signerIpnsId`) and the configured delegated package pointer (`envelope.delegated_ipns == <package-k51>`).

**Keystore layout (`<dataDir>/keys/`).** Local cryptographic profiles are stored as a two-file pair per key: `<keyId>.meta.json` (public profile metadata only — read by listings and reconcile without touching secrets) and `<keyId>.json` (secret record containing `private_key_pkcs8`, created with owner-only permissions per Spec 02 §2.1).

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
| `name/resolve` | `arg=/ipns/<name>`, `nocache=true` for manual inspection (a leading `_dnslink.` is stripped first; the response `Path` MUST parse as a CID, Spec 03 §2.5.2 step 5.1) |
| `name/publish` | `arg=/ipfs/<cid>`, `key`, `lifetime` |
| `ls` | `arg`, `size=false`, `resolve-type=false` (top level, including indexed sync, with targeted UnixFS `files/stat` for metadata of unknown type) or `true` (tree walk) |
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
| `installed_only` | `<cid>` with `recursive=false` | Pin each intermediate directory with `recursive=false` and each eligible `MANAGED` file with `recursive=true`. | Remove the link to avoid retaining excluded BGA. |
| `full_pack` | `<cid>` with `recursive=true` | none | `/chick-pkg/sub/<id>` (subscription) or `/chick-pkg/ondemand/<id>` (on-demand). A warning is emitted when `include_bga = false`. |

The table describes a full apply. An `index_only` subscription never applies it: it creates 0 pins and 0 MFS links under every policy (§1.8 step 7). A `PARTIAL_APPLY` follows §2.2: `installed_only` accumulates intermediate directory and file pins without pinning the root with 0 MFS links, `none` adds nothing, and `full_pack` is skipped with a warning.

A direct pin protects the addressed directory block only. It does not guarantee retention of internal UnixFS HAMT shards. After GC, partial installs may lose root-based path traversal. Stored CIDs allow verification and release without reloading the root. Recovery of unresolved paths may require a provider.

Publications use `OwnerKind.PUBLISHED`. The uploaded root is pinned recursively and linked at `/chick-pkg/pub/<id>`. Disabling seeding and MFS for a publish (`--no-mfs`) skips both the pin and the link and releases any previous pin and link of that publication. Cleanup and MFS-drift conditions produce warnings while publication continues. A publish runs in two phases (§2.6):

1. **Phase 1: upload and commit.** Signing, the upload with `pin=false` (so a failed or cancelled upload leaves nothing pinned) and its verification (Spec 02 §6.3) run without any lock. When seeding is kept (the default) the PeerID MUST be known, or the publish fails with `Cannot identify Kubo peer for pin ownership`; this is checked **before** the upload starts, so a long upload cannot fail at its end for that reason. The publisher then takes `L0` and, in that one short critical section, re-reads the state, applies the republication guard (Spec 02 §6.6), adds the recursive root pin, releases the previous root pin of the same publication, creates or updates the MFS link and saves `state.json` with `ipnsPublished = false`. A step that fails is rolled back (previous pin and link restored, a pin newly created by the attempt removed) and the failure propagates. The CID is reported as committed only after this section.
2. **Phase 2: IPNS.** Using the delegated Tier 2 `package` key (`ipnsKey.ipnsId()`, `ipnsKey.kuboKeyName()`), the publisher takes `L1` for the package IPNS ID, verifies in a short `L0` section that the stored publication still carries the CID and delegated IPNS key being published, and then performs the key check, any `package`-key import (offline `publisher` keys are never imported) and `name/publish` **outside `L0`**. It takes `L0` once more and records `ipnsPublished = true` only if the stored publication still carries that same CID and delegated key. If a newer CID was committed during `name/publish`, the older attempt MUST NOT mark the newer record as published: it leaves the record unchanged and emits the warning `IPNS_STALE`. A failure leaves `ipnsPublished = false`, the committed CID, pin and MFS link are kept, and `publishIpnsOnly` completes the publication later (Spec 02 §6.3).

**MFS replacement recovery.** If replacing an existing publication link fails after the old entry was already removed (for example `files/rm` succeeded and `files/cp` failed), the compensation MUST NOT rely on in-memory values. It queries the actual path with `files/stat` and restores the previous link only when the path is absent or holds the CID of this attempt. If the path holds any other CID, that entry is preserved and a warning reports that the previous link could not be restored.

**`replacePins(owner, record, root, direct)`** MUST:

1. Compute obsolete = previous `directPins` ∪ {previous `pinnedCid`}.
2. **Downgrade** (`full_pack` → `installed_only` on the same root): the new direct path pins (step 3) MUST be added **before** the recursive root pin is removed (`pin/add` before `pin/rm`), so no chart is ever left unprotected between the two calls. Only then, if the root is not shared with another owner and its current kind is `RECURSIVE` or `UNKNOWN`, remove the recursive pin and pin the root with `recursive=false`.
3. For `installed_only`, classify directory paths once from the parents of the desired entries. Pin directories directly and files recursively. Pin a full-install root once. If already pinned recursively, retain that coverage. Store actual CIDs from `pin/add` (`Pins[]`), a previous mapping for the same immutable path, or the single CID key of targeted `pin/ls` (`Keys`), including after a recursive conflict.
4. Process obsolete paths deepest first. Resolve the actual CID before `pin/rm`. Withhold removal and retain tracking with a warning for an unresolved CID or `UNKNOWN` pin kind. Skip an active or shared path or CID (§3.4). Remove by CID according to actual kind (`recursive=true` for `RECURSIVE`, `false` for `DIRECT`). `ABSENT` and `INDIRECT` require no removal.
5. Store the new `pinnedCid`, `directPins`, and `resolvedPins`. The caller mirrors them on the package record and sets `lastActivePeerId` only if it was blank.

### 4.5 MFS CID Guard

All Client-owned MFS entries live under `/chick-pkg/{sub,pub,ondemand}/<id>`. An MFS path MUST be absolute and contain no `\`, no `//`, no characters below U+0020, and no `.`/`..` segments (this check does not cover every Unicode control character). A trailing `/` is trimmed, and `/` itself is never linked or removed. An entry is "missing" on HTTP 404, or on HTTP 500 whose body contains `does not exist` or `not found`.

**Link** (`safeMfsLink(path, expectedPrev, newCid)`):

1. Refuse if another owner on this peer uses the same path, an ancestor or a descendant. Preserve any existing tracking.
2. `files/stat` the path. If it exists with a CID that is neither `newCid` nor the CID this owner recorded (`expectedPrev`), refuse: retain existing tracking or record a new `mfsPath` with an empty `mfsCid` and emit a `DRIFT_MFS` warning. Foreign content is never overwritten.
3. Otherwise (`mfsLinkPathChecked`): if it already equals `newCid`, do nothing. Else `files/mkdir parents=true` the parent, remove an existing entry only via `filesRmIfMatches` against the CID just observed (a concurrent change aborts with `DRIFT_MFS`), then `files/cp /ipfs/<newCid> <path>`.

**Remove** (`safeMfsRemove(path, expectedCid)`):

1. A different owner’s ancestor or descendant blocks removal. Warn with `DRIFT_MFS` and retain both `mfsPath` and `mfsCid`. If only the exact path is shared, keep the remote entry and release only the selected owner’s reference.
2. Absent → success. Present with a CID ≠ `expectedCid` → blocked (`DRIFT_MFS`, `mfsDriftBlocked: true`; the entry and this owner's reference are retained).
3. Otherwise `filesRmIfMatches`: re-`stat` **immediately** before `files/rm recursive=true` and refuse on mismatch. A chunked-transfer trailer protocol error on `files/rm` counts as success only if a follow-up `stat` shows the entry gone.

**Raw CID unpin** MUST be refused with a policy error when `isCidPinnedByAny` holds (peer-dependent as defined in §3.4). Otherwise it removes the pin by kind (`RECURSIVE` → recursive; `DIRECT`/`UNKNOWN` → non-recursive).

### 4.6 Scoped Unpin

`unpinTarget(id, scope)` with `scope` ∈ {`BOTH`, `SUBSCRIPTION_ONLY`, `PUBLISHED_ONLY`}:

1. Under `L0`, select the package owner (unless `PUBLISHED_ONLY`) and the published owner of the current peer (unless `SUBSCRIPTION_ONLY`). A subscription target is selected through its package record. When the package record no longer exists (for example after `removeSubscription` with `releasePins = false`, an offline removal, a blocked MFS removal or a peer switch), an **orphan** record `kuboPeers.<currentPeer>.packages.<id>` is selected instead, so a retained pin can always be released later. If neither a package record, an orphan nor a selected publication record exists, return `Unknown target` as a warning.
2. For each owner: release all pins (§4.4 with empty desired set), then remove its MFS link (§4.5). An MFS failure becomes a warning. A released orphan record that is empty afterwards is removed from `kuboPeers`.
3. If the PeerID is unknown and per-peer records exist, retain them with the warning `Peer unavailable, scoped records retained`.
4. Report `pinsRemoved`, `mfsRemoved`, `mfsDriftBlocked`, and `warning` (including `DRIFT_MFS` when blocked). `pinsRemoved` indicates that a selected ownership record had pins and no path release was withheld. `mfsRemoved` indicates successful release of an MFS reference, including an already-absent or shared entry. Neither flag guarantees physical deletion on Kubo.
5. The result MUST also state honestly what happened, in these additive fields: `peerKnown` (the PeerID was available), `ownershipReleased` (every selected owner record is empty afterwards), `verified` (`peerKnown`, `ownershipReleased` and no warning), and `seedingState` ∈ {`UNPINNED`, `SHARED` (a released CID is still claimed by another record), `DRIFT_MFS`, `UNKNOWN`}. An unknown target, an unavailable peer or an unreleased owner MUST yield `UNKNOWN` (or `DRIFT_MFS` when an MFS removal was blocked), never `UNPINNED`.

**MFS detach.** For a `DRIFT_MFS` entry the operator has two choices. *Keep* is the default: the foreign entry and the record are retained and flagged. *Detach* (`--cli mfs-detach --id <id> [--published]`, `detachMfsDrift`) clears only this peer's local tracking, `mfsPath` and `mfsCid` of the selected package (or publication) record. It MUST NOT call `files/rm` or change any remote MFS entry or pin, and it fails for a target the current peer does not track. A forced overwrite of foreign MFS content is not defined.

---

## 5. Three-Plane Reconciliation and Diagnostic Logging

### 5.1 Planes

Reconciliation is **read-only with respect to files, pins, and MFS**. It reports three orthogonal planes that never mask one another:

| Plane | Values |
| --- | --- |
| Local | `lifecycle` (§3.1); `localStatus` ∈ {`OK`, `DRIFT`, `MISSING`, `CLEANUP_PENDING`, `RECOVERY_PENDING`}; boolean `localDrift = (localStatus ≠ OK)` |
| Node | `NodeReconcileState` ∈ {`UNCHECKED`, `CHECKING`, `ONLINE`, `DEGRADED`, `KUBO_OFFLINE`}. `UNCHECKED`/`CHECKING` are UI-only and never returned by a reconcile. |
| Drift | Set of `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`, `RECHECK`, `IPNS_PENDING`, reported as an array in enum order |

`IPNS_PENDING` applies ONLY to a publication whose `ipnsPublished` is `false` **and** whose delegated `ipnsId` is non-blank (`!ipnsPublished && !ipnsId.isBlank()`, §4.4 phase 2), and is reported when the node is reachable. CID-only publications (`ipnsId = ""`) never raise `IPNS_PENDING`. `RECHECK` marks an entry whose record or publication changed while the audit ran without a lock (§5.2 step 6); its other planes describe the earlier snapshot, and the caller SHOULD reconcile again.

### 5.2 Algorithm

1. In a short `L0` section, load config and state (with the journal overlay) as a snapshot, then release `L0`. Steps 2 to 5 run on that snapshot **without holding any lock** (§2.6 item 3). The snapshot and merge still contend for `L0`.
2. Health check → `ONLINE` / `DEGRADED` / `KUBO_OFFLINE`. A reachable endpoint with a missing or failed `id` is `DEGRADED`. Report the peer as unverified and skip remote package, publication and key checks. Otherwise read `key/list` (failure degrades the node). Check public profiles for `package` keys only. Skip a never-imported key unless Kubo lists it, its sync state is `SYNCED_KUBO` or `DRIFT`, or publication history indicates prior use. For expected keys, a missing `kuboKeyName` gives `DRIFT_KEY` and a different `Id` gives `KEY_MISMATCH`. Never expect offline `publisher` keys in Kubo.
3. `peerChanged` = current and previous `lastActivePeerId` are both known and differ. The peer plane audited is the current peer when reachable, else the last active peer.
4. **Per package** (optionally one `id`):
   - Local: records in `RECOVERY_PENDING`/`CLEANUP_PENDING` report that value. Otherwise every `MANAGED` file must exist as a regular file with the recorded size and, with `verifyHashes`, the recorded SHA-256, else `DRIFT` with a detail line.
   - For a verified peer, add `PEER_CHANGED` if applicable. Check stored resolved CIDs when available. Require recursive pins for `full_pack` roots and file leaves. Check each intermediate directory and each `installed_only` root with targeted `pin/ls`. Only `DIRECT` or shared `RECURSIVE` coverage qualifies. `INDIRECT`, `UNKNOWN` or missing coverage gives `DRIFT_PIN`. Compare tracked MFS entries by CID and report `DRIFT_MFS` on mismatch.
   - Pin and MFS inspection exceptions mark the node audit incomplete and degrade node health; they are never reported as drift. Local managed-file inspection exceptions instead produce `localStatus: DRIFT`, `localDrift: true`, and a `Cannot inspect …` detail.
   - `seedingState` is derived from the audited peer record: direct pins → `PINNED_INSTALLED`, root only → `PINNED_FULL`, else `UNPINNED`. Report `UNKNOWN` when a reachable peer cannot be identified.
5. **Per publication:** `localStatus` is `OK` if `localDir` is an existing directory, else `MISSING`. A publication with `!ipnsPublished && !ipnsId.isBlank()` carries the detail `IPNS_PENDING: current CID has not been published to IPNS` and, when the node is reachable, the drift `IPNS_PENDING`. With a verified peer, check pins and MFS as above. For a nonblank `ipnsId` already published, previously published under this ID or listed on Kubo, compare its remote key ID using `ipnsKeyName`, falling back to `keyName` when the legacy name is blank.
6. **Merge and persist** (only for the configured endpoint; a transient probe with an override configuration persists nothing): take `L0` again (2 s backoff), reload the latest on-disk state without the journal overlay, and merge **only** `lastReconciledEpochMs` and, **only if it is blank**, `lastActivePeerId`. The audit writes nothing else, and because the save starts from the on-disk snapshot, journal lifecycle overlays are never persisted. Every package or publication whose recorded `lastCid`, `installedScope`, `resolvedCid`, `cid` or `ipnsPublished` differs from the snapshot, or whose package saw `tx.journal` appear or disappear, is marked with the drift `RECHECK` and a detail line. The report is still returned.

**`lastActivePeerId` stability.** Ordinary reconcile, sync, publication ownership recording, and unpin initialize `lastActivePeerId` only when it is blank and MUST NOT overwrite a non-blank value. Explicit acknowledgement (`peer-ack`) and successful confirmed key import may replace it. Acknowledgement requires a reachable PeerID (optionally equal to a confirmed value), and if the previous `lastActivePeerId` differs it arms `keyExportPendingPeerId` before updating `lastActivePeerId`. Automatic key import updates `lastActivePeerId` after successful IPNS publication. `keyExportPendingPeerId` is cleared only when it equals the confirmed PeerID; existing-key reuse and unknown-peer approval do not clear it.

### 5.3 Report Shape

`ReconcileReport`: `nodeState`, `kuboVersion`, `endpoint`, `peerId`, `previousPeerId`, `peerChanged`, `checkedAtEpochMs`, `hasLegacyUnattributed`, `packages[]`, `published[]`, `keyDrifts[]`, `keyDetails[]`.

- `packages[]`: `id`, `name`, `origin`, `lifecycle`, `installedScope`, `localStatus`, `localDrift`, `seedingState`, `lastCid`, `pinnedCid`, `mfsPath`, `mfsCid`, `actualMfsCid`, `drifts[]`, `details[]`.
- `installedScope` tells what the record holds, so an empty `index_only` record, a song-unit subset and a full install are not mistaken for one another: `NONE` (nothing installed, for example an `index_only` subscription that was never installed), `PARTIAL` (a `PARTIAL_APPLY` subset, §2.2) or `FULL` (a full apply, with or without BGA). A `PARTIAL` or `NONE` record is not drift merely because the stored generation is newer or larger than its installed files.
- `published[]`: `id`, `name`, `version`, `localDir`, `localStatus`, `localDrift`, `cid`, `pinnedCid`, `mfsPath`, `actualMfsCid`, `keyName`, `ipnsId`, `drifts[]`, `details[]`.

### 5.4 Opt-In Diagnostic Log

1. Enabled only by `policy.debug_log = true`. Logging is initialized at process startup; the GUI also reconfigures logging when local settings are applied or the debug checkbox changes. If the configuration cannot be loaded, logging stays disabled. When disabled, the logger MUST perform **zero filesystem I/O**.
2. File: `<dataDir>/debug.log`, UTF-8, append-only. Line format: `<ISO-8601 UTC instant> [<mode>:<pid>] <event> <detail>\n`, where `<mode>` ∈ {`stdio`, `gui`, `cli`}. While a correlation ID is set for the current thread, it follows the PID inside the brackets (`[<mode>:<pid> <id>]`). The daemon sets `job=<jobId>` for an asynchronous control job and `dl=<n>` for a `download` request for the duration of that work, so the lines of one request can be told apart in a log shared by several workers. The ID is sanitized like any other text and is cleared when the work ends.
3. **Rotation:** before a write, if `debug.log` is a regular file of at least **2 MiB**, it is renamed to `debug.log.1`, replacing any previous generation (one generation kept). Because several processes (GUI, daemon, CLI) can share one `dataDir`, each write, including its size check and any rotation, runs while holding a separate OS lock on `<dataDir>/debug.log.lock`. That file is distinct from `L0` (§2.6) and is acquired with a short bounded wait (about 250 ms), so a concurrent writer cannot lose lines or double-rotate and a log write never waits for `L0`. If the lock cannot be taken in that time, the line is dropped.
4. **Symlink refusal:** a symlinked `debug.log` suppresses writing. A symlinked `debug.log.1` suppresses rotation while allowing append to `debug.log`.
5. **Redaction** (applied to event, detail and correlation ID): every Unicode control character (category `Cc`, including CR, LF, U+007F and U+0085), the line and paragraph separators U+2028 and U+2029, and the bidirectional formatting controls (U+200E, U+200F, U+061C, U+202A–U+202E, U+2066–U+2069) become spaces, so one event can never span or visually forge a line. The values of the URL query parameters `token`, `access_token`, `api_key` and `auth` become `[REDACTED]`, as does the value of an `X-API-Key` header. PEM `-----BEGIN … PRIVATE KEY-----` through end of line → `[REDACTED_KEY]`. `privateKeyPkcs8B64` / `private_key_pkcs8` / `private_key` values → `private_key=[REDACTED]`. `Authorization` values → `Authorization=[REDACTED]`. `Bearer <token>` → `Bearer [REDACTED]`. Event and detail are sanitized and truncated independently to 600 UTF-16 code units plus `...` when exceeded; the complete line may therefore exceed 600 characters.
6. Successful bulk Kubo calls (`cat`, `pin/add`, `pin/ls`) faster than **500 ms** are not logged. Chart hashes in routing events are shortened to 12 characters.
7. Logging failures MUST be swallowed and MUST NOT affect the operation being logged.
