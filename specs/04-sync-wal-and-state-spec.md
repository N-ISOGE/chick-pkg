# Spec 04 — Synchronization, Crash-Recovery WAL, Persistent State & Kubo Ownership

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-04` |
| Status | Normative contract freeze for `v0.1.0` |
| Schema/Protocol Versions | `state.json` `schemaVersion` `2` (reads `1`, `2`) · `tx.journal` `schemaVersion` `3` (reads `2`, `3`; kinds `apply`, `append`) · `chick-pkg-index.json` `schemaVersion` `1` (read, [Spec 01](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson)) · `<dataDir>/indexes/<id>.json`, `cache/<id>.json` (unversioned, section 3.6) · `config.toml` (TOML 1.0.0, unversioned) · `pending-added.jsonl` (unversioned) · Kubo HTTP RPC `/api/v0` |
| Reference Implementation | `chickpkg.pkg.{ThreeWayDiff, WalUpdater, PinOwnership, ChickPkgConfig, PackageService, ChickPkgIndex, PackageIndexStore}`, `chickpkg.ipfs.{KuboClient, MultipartDirectoryStream}`, `chickpkg.toml.TomlCodec`, `chickpkg.util.{AtomicFiles, DebugLog}` |

Conformance language, classes, and versioning rules are defined in the [suite index](./README.md). This spec applies to **Clients**. Package metadata and the derived index are defined in [Spec 01](./01-package-format-spec.md), signatures in [Spec 02](./02-signing-and-trust-spec.md), and the host-facing surface in [Spec 03](./03-host-protocol-spec.md).

**Terminology.**
`dataDir`, `gameBaseDir`, and `ipfsRoot` are resolved per Spec 03 §1.4. A package is installed in `packageDir = <ipfsRoot>/<record.name>`. **H1** is the previously recorded file index, **H2** the target file list (the verified index, or the enumerated files of a plain legacy tree), and **L** the SHA-256 of the local regular file (symlinks are not followed). Hashes compare case-insensitively.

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
| `UNTRACKED` | Not in the index. Files removed upstream but kept locally, and files never listed by the index, are untracked. Normal WAL reconstruction does not generate `UNTRACKED` entries. The state reader accepts the enum value, and the serializer writes it when present. |

Legacy records with state `INSTALLED` or a blank state MUST be read as `MANAGED`.

### 1.2 Inputs

`compute(H1, H2, packageDir, includeBga, preserveOrig)` where each H2 entry has `path`, `category` (`CHART`, `BGA`, …; Spec 01), `sha256` (MAY be blank for legacy trees), `fileSize`, and `preserve`. An H1 entry is looked up by exact path, then case-insensitively. When an H1 entry matches only case-insensitively (a case-only rename) and the new-cased path is absent on a case-sensitive filesystem, the Client inspects the old-cased regular file (without following symlinks) to detect local user edits: pristine old-cased files plan `DOWNLOAD_UPDATE` (except disabled BGA which keeps `SKIP_EXCLUDED_BGA`), locally edited files with `H1 = H2` plan `KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT`, and locally edited files with `H1 ≠ H2` apply conflict rules `C1`–`C3`.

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
| R0 | H2 contains the same path case-insensitively (case-only rename), **and** both the old-cased and new-cased paths exist as regular files (without following symlinks) referring to the same physical file (`Files.isSameFile`) | none — MUST NOT delete; the physical file is shared on case-insensitive filesystems. On case-sensitive filesystems where the paths do not refer to the same physical regular file, evaluation falls through to R1–R3 so pristine old-cased paths are deleted (`DELETE_MANAGED`) during apply and locally edited old-cased files are preserved (`KEEP_MODIFIED_ON_REMOVAL`) |
| R1 | Local file absent or not a regular file | none |
| R2 | H1 sha256 known and L = H1 | `DELETE_MANAGED` |
| R3 | Otherwise | `KEEP_MODIFIED_ON_REMOVAL` (file becomes `UNTRACKED`; warning) |

If any chart is deleted by R2, the plan MUST include a warning that the Host's song database needs a rescan.

### 1.5 Plan Outputs

- `downloads` = `DOWNLOAD_NEW` ∪ `DOWNLOAD_UPDATE` ∪ `BACKUP_ORIG_AND_UPDATE`; `deletions` = `DELETE_MANAGED`.
- `estimatedDownloadBytes` = Σ max(0, `fileSize`) over downloads (overflow-checked). There is no package size limit. An overflow, or an estimate that does not fit the usable space of the `ipfsRoot` volume, MUST refuse the apply before any journal is written ([Spec 01 §3.2](./01-package-format-spec.md#32-transfer-limits)).

### 1.6 `.orig` Backups and Reservation

A backup of `<file>` uses the first free name among `<file>.orig`, `<file>.orig.1`, …, `<file>.orig.999`; if none is free the apply fails. A name is free iff nothing exists there (symlinks count) **and** its package-relative path, compared case-insensitively, is not reserved. Before backups are taken, every planned download path is reserved, and each chosen backup name is added to the reservation set, so a backup can never take a path that a planned download or an earlier backup will occupy.

### 1.7 Recorded Hashes After Apply

For each H2 entry: downloaded files record the SHA-256 and size of the bytes actually streamed; others record the H2 values. A downloaded file records the target root CID as its `sourceCid` (§3.1), and a file that was not downloaded keeps its previous `sourceCid`. An H1 hash and size are carried forward only for a non-downloaded entry with an exact matching relative-path key, an unchanged target CID, a blank H2 hash, and a non-blank H1 hash. `chartHashIndex` is rebuilt from the index `charts[]` (`sha256:<hex>` / `md5:<hex>` → relative path); for a plain legacy tree, chart-extension paths with non-blank hashes are indexed by SHA-256, and an MD5 entry is added only when the local file is a regular file and MD5 computation succeeds.

### 1.8 Subscription Sync Procedure

1. Take the WAL lock `<dataDir>/locks/wal.lock` and hold it for the whole sync (§2.6). In a short `L0` section run journal recovery, load the configuration and state and refresh subscription lifecycles, then release `L0` and open Kubo. Name resolution, listing, the metadata reads and the staging download of the following steps run **outside `L0`** on that snapshot. Every write of `state.json`, of a stored generation or of the library outbox happens in a short `L0` section.
2. For each enabled subscription (optionally a single `id`), check the configured `source_kind` against the address (`Source kind does not match address`) and against the recorded address (`Source kind changed; use explicit source conversion`, Spec 02 §5.2.1). Resolve the source: a `snapshot` is the literal CID, and a `subscription` goes through `name/resolve` (Spec 03 §2.5.2 step 5.1). **Offline fallback.** If name resolution fails, or listing the root or reading the indexed generation fails with a transport-level failure, and the record has a recorded generation, the Client MUST NOT fail. It keeps the recorded CID (`resolvedCid`, or `lastCid` for a record that predates `resolvedCid` and has no `installedScope`), reports `upToDate: true` and adds the warning `Resolution failed; keeping cached CID <cid>: <reason>`. **`stale` rule.** The Client sets `stale` (`PackageRecord.stale = true` in `state.json`, `stale: true` in `indexes/<id>.json`) **only** when the IPNS or DNSLink resolution itself (`name/resolve`) failed. A transport-level failure after the source was resolved leaves `stale` unchanged. A fixed-CID `snapshot` has no name to resolve and MUST NOT be marked `stale`. Being offline without a failed resolution attempt (opening the GUI, a `KUBO_OFFLINE` reconcile, `verify-offline`) MUST NOT set it either. No fallback changes `resolvedAtEpochMs`, so it remains the time of the last successful resolution, and the GUI displays it alongside `stale` (Spec 03 §5.5 item 10). A cancellation is never converted this way. A signature, schema, size or policy failure, including the refusal of signature format v3, is not a connectivity failure and propagates. A record with no recorded generation propagates the original error.
3. List the root once (`ls`, types unresolved) and select the representation by [Spec 01 §1.2](./01-package-format-spec.md#12-selecting-a-representation). `chick-pkg.toml` and `chick-pkg-index.json` are the only metadata names. One that is a directory, repeated or spelled differently MUST be refused (`Reserved metadata path`). A root that contains a retired metadata name MUST be refused, and for `chick-pkg-sig.json` the Client reports the distinct `v3 unsupported; republish with v4` message of [Spec 02 §5.5](./02-signing-and-trust-spec.md#55-clean-v3-to-v4-cut), identically in `inspect`, `sync` and the GUI. The root is a **package** when both files are present and a **plain legacy tree** when neither is. A root with only one of them fails closed.
4. *Trust gate.* An `ipns://k51…` (or `k51…`) subscription selects that `k51…` as `expectedDelegatedIpns` (Layer 1 delegation match: `envelope.delegated_ipns == <k51>` and `envelope.ipns_id != <k51>`), while `rec.trustedIpnsId` anchors the offline `publisher` signer via TOFU (Layer 2, Spec 02 §5.2). The index MUST carry an embedded `signature` when the kind is `subscription` (IPNS or DNSLink) or a trusted publisher signer is recorded (`Missing signature for trusted package`). A plain legacy tree can carry no signature and is refused in the same cases. A `snapshot` whose CID differs from the recorded one first has its trust record cleared (Spec 02 §5.2.1). A `mode = index_only` subscription MUST refuse a plain legacy tree (`Index-only sync requires chick-pkg-index.json`). A package also requires that the index artifact path of §3.6 is a regular file or absent (`Invalid generation path`).
5. *RESOLVING.* For a package the Client reads exactly two small documents: `chick-pkg-index.json` and `chick-pkg.toml` (16 MiB cap each). It applies the cross-checks of Spec 01 §6.3, binds the TOML to the index, recomputes `files_digest` and `charts_digest` from the index and verifies the embedded signature (Spec 02 §5.2). No payload file is read, hashed or transferred in this phase. A plain legacy tree is enumerated instead (Spec 03 §4.2). Its file list MAY be synthesized from H1 instead of re-read only when the CID is unchanged, the recorded `files` are nonempty, and either the record's `includeBga` or its `tracksExclusions` is true.
6. Record `resolvedCid`, set `resolvedAtEpochMs` to the current time and clear `stale`.
7. *`index_only`.* For `mode = index_only` the Client stops after step 6. It records `pendingIndexCid = resolvedCid`, sets the lifecycle to `UNINSTALLED` when nothing was ever installed (blank `lastCid`), `INSTALLED` when `resolvedCid` equals `lastCid` with recorded files, and `UPDATE_AVAILABLE` otherwise. It saves the verified generation (section 3.6) and `state.json` in one short `L0` section, after the re-check of §2.2 step 1.2, and reports zero downloaded and deleted files. No file, pin or MFS entry changes, **for every `seeding` value**: a new `index_only` subscription creates 0 pins and 0 MFS links, and under `full_pack` it neither pins nor downloads the pack. `upToDate` is true when `resolvedCid` equals the previously recorded `resolvedCid`.
8. *`full_install`, STAGING and apply.* Plan (§1), then apply (§2). For a package the plan MAY use the stat cache (§1.9) when the CID is unchanged and the recorded `installRoot` equals the current `ipfsRoot`. The record's `installedScope` becomes `FULL` when `include_bga` is true and `NON_BGA` otherwise, and `pendingIndexCid` is cleared. In `STAGING` the Client fetches only the planned downloads, each file once. The TOML bytes already read in RESOLVING are written into staging and verified against the indexed size and SHA-256 instead of being transferred again, so no byte is read twice from Kubo. If the apply throws, subscription sync attempts immediate recovery before surfacing the error. (On-demand downloads recover offline before lookup and again after opening Kubo when a remote hint is needed; an on-demand apply failure may leave the journal for the next recovery, see §2.3.)
9. After a successful apply of a package the Client saves the verified generation and a fresh stat cache (section 3.6). After a successful apply of a plain legacy tree that has a different CID than the recorded generation, it deletes the stored generation artifacts.
10. After the entire selected sync loop completes successfully, the accumulated newly added or updated chart paths are appended to the library outbox (Spec 03 §2.8). A lock or I/O failure may defer delivery.

Changing `mode` from `full_install` to `index_only` (for example through `config-set`) deletes nothing. Installed files, existing pins and MFS links and the recorded `lastCid` stay as they are until an explicit unpin or removal (§4.6, §2.7), and later syncs only refresh the stored generation and `pendingIndexCid`. Changing `mode` back to `full_install` lets the next sync plan the difference between the installed files and the generation as in step 8.

### 1.9 Stat-Cache Hint

`compute` accepts an optional map of cached file statistics (section 3.6). A hint MAY only skip an unchanged file. It MUST NOT authorize an overwrite, a backup or a deletion. A path is skipped, with no hashing, only when **all** of the following hold: a cache entry exists for the exact path; the local file exists as a regular file; the old record entry is `MANAGED`; the file is not BGA, or `include_bga` is true; the cached SHA-256 equals both the recorded SHA-256 and the H2 SHA-256; the cached size equals the H2 `fileSize` and the current file size; and the current last-modified time in milliseconds equals the cached `mtimeMs`. Otherwise the file takes the full decision of §1.3 with a freshly computed SHA-256. Self-verification, staging verification and every destructive deletion MUST ignore the cache (Spec 02 §5.2.2, §2.2).

---

## 2. Four-Stage Crash-Recovery WAL

### 2.1 Journal Document (`<dataDir>/tx.journal`, v3)

One file describes one pending transaction of either kind: **`apply`** installs or updates a package folder (§2.2), and **`append`** adds a diff to an existing folder (§2.8).

```json
{
  "schemaVersion": 3,
  "kind": "apply",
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

| Field | Kind | Semantics |
| --- | --- | --- |
| `schemaVersion` | both | Exact integer. Writers MUST write `3`; readers MUST accept `2` and `3` only. |
| `kind` | both | `"apply"` or `"append"`. Writers emit `"apply"` for apply journals and `"append"` for append journals. An absent `kind` means `apply`, for compatibility with earlier journals. Any other value, including `null` or a non-string, is corrupt. A version 2 journal MUST NOT have `kind = "append"`. |
| `stage` | both | `STAGING`, `BACKUP_OLD`, `MOVED_NEW`, `COMMITTED`, `ROLLED_BACK`. Both kinds pass through `BACKUP_OLD`. |
| `pending` | both | `CLEANUP_PENDING` when `stage = COMMITTED`, else `RECOVERY_PENDING`. Persisted so the outstanding obligation is known even if later writes fail. |
| `ipfsRoot` | both | Absolute placement root at write time. |
| `packageId` | both | State-record key used during recovery and lifecycle overlay. |
| `packageName` | both | **Required.** Folder name; re-validated on recovery. Every target of an `append` MUST lie inside this folder. |
| `targetCid` | both | Target content CID (the diff CID for `append`), retained in the rollback-completion journal. |
| `backups` | `apply` | Package-relative paths copied to the rollback area. |
| `createdTargets` | both | Paths of newly created files whose targets did not exist before the move (for `apply`, package-relative paths, plus reserved `.orig` backup copies created in `BACKUP_OLD`; for `append`, `ipfsRoot`-relative paths prefixed with `<packageName>/`). |
| `createdDirs` | `append` | `ipfsRoot`-relative paths prefixed with `<packageName>/` of directories that the transaction creates, parents first. |
| `origBackups` | `append` | Array of `{"target", "backup"}` objects with `ipfsRoot`-relative paths prefixed with `<packageName>/`: the existing file and the `.orig` name reserved for it (§1.6). |
| `stagingDir` | `append` | Name of the staging directory directly under `ipfsRoot`. One path segment that starts with `.staging-diff-` and contains only ASCII letters and digits after it. |
| `prevRecord` | both | Snapshot of the previous package record. When present, MUST be a JSON object or explicit `null` (`null` removes the record on rollback). A value that is neither an object nor `null` is corrupt. |

Entries in `apply` `backups` and `createdTargets` MUST be package-relative; entries in `append` `createdTargets`, `createdDirs` and `origBackups` MUST be `ipfsRoot`-relative and begin with `<packageName>/`. `ipfsRoot` is absolute and is checked against the trusted current root. Recovery MUST reconstruct every absolute path from the **current** trusted `ipfsRoot` and the validated `packageName`, never from absolute paths in the journal: `packageDir = <ipfsRoot>/<packageName>`. The staging directory is `<ipfsRoot>/.staging-<packageName>` with the subdirectories `payload/` and `rollback/` for `apply`, and `<ipfsRoot>/<stagingDir>` with `payload/` for `append`.

**Corruption.** An invalid `kind`, a wrong type, a missing required field, or a path that escapes `packageDir` or `ipfsRoot` makes the journal corrupt. The reader MUST stop with `Corrupt tx.journal: …` before any filesystem mutation, and the operator can move the file away with `journal-quarantine` (§2.3).

### 2.2 Apply Stages

```mermaid
stateDiagram-v2
    [*] --> PREPARE: wal.lock held, L0 free, staging wiped, no journal
    PREPARE --> PREPARE: fetch + verify into payload/
    PREPARE --> [*]: StagingVerifier or re-check fails (staging deleted)
    PREPARE --> STAGING: L0 taken, state re-checked, journal written
    STAGING --> BACKUP_OLD: rollback copies and .orig copies taken
    BACKUP_OLD --> MOVED_NEW: journal written BEFORE any move
    MOVED_NEW --> COMMITTED: files moved, deletions done, pins reconciled, state saved
    COMMITTED --> [*]: staging deleted, INSTALLED, journal deleted
    STAGING --> ROLLED_BACK: recovery
    BACKUP_OLD --> ROLLED_BACK: recovery
    MOVED_NEW --> ROLLED_BACK: recovery
    ROLLED_BACK --> [*]: staging deleted, journal deleted
```

`PREPARE` in the diagram is the lock-free part of step 1. It is not a journal stage.

0. **Preconditions.** Hold the WAL lock (§2.6) until the transaction ends. In a short `L0` section, recover any existing journal and read the configuration and the package record, then release `L0`. Check cancellation; validate `record.name` as a package name; reject a symlinked or reparse-point `ipfsRoot`; enforce the overflow and disk-space guards (§1.5).
1. **`STAGING`.** This stage has two parts.
   1. *Prepare, outside `L0`.* Wipe and recreate `payload/` and `rollback/`. No journal is written yet. Fetch each planned download into `payload/<path>` with:
      - the overflow and remaining disk-space guards of Spec 01 §3.2 (there is no fixed size cap);
      - the expected size from H2, or from `files/stat` when H2 has neither size nor hash;
      - the expected SHA-256 from H2 when known.

      A mismatch MUST fail the apply. Then run the `StagingVerifier` (Spec 03 §3.3). On any failure or cancellation the Client MUST delete the staging tree and rethrow, leaving no trace. A crash in this part leaves only a staging directory without a journal. Such a directory is never installed, and the next apply of the same package wipes it.
   2. *Start the commit, under `L0`.* Take `L0`, reload the configuration and state from disk and re-check the snapshot that the plan was computed from. The Client MUST abort, delete the staging tree and write no journal when `tx.journal` exists, when the subscription was removed, disabled or edited, when `ipfs_root`, `include_bga` or `preserve_orig` changed, when the record's `lastCid`, `installRoot` or `files` changed, or when a staged payload file is missing or no longer has its verified size. It MAY then plan again from the new state. Otherwise snapshot the current record as `prevRecord`, compute `createdTargets` and write the journal at `STAGING`.

   `L0` is held without interruption from the `STAGING` journal write to the end of step 4.
2. **`BACKUP_OLD`.** For every `DOWNLOAD_UPDATE`, `BACKUP_ORIG_AND_UPDATE`, or `DELETE_MANAGED` whose target is an existing regular file:
   - for `DELETE_MANAGED` and `DOWNLOAD_UPDATE`, re-hash the target and abort (`Local file changed during staging`) unless it still equals the recorded hash;
   - copy the target to `rollback/<path>`;
   - for `BACKUP_ORIG_AND_UPDATE`, reserve its `.orig` slot (§1.6) and add that `.orig` path to `createdTargets`.
   Write the journal at `BACKUP_OLD` with `backups` and `createdTargets` **before** writing the `.orig` copies, then copy each `BACKUP_ORIG_AND_UPDATE` target to its reserved `.orig` slot.
3. **`MOVED_NEW`.** Write the journal at `MOVED_NEW` **before** the first move. Immediately before moving a file listed in `createdTargets`, check again that its target does not exist and abort otherwise (`Target appeared during staging`), so a file that someone else created meanwhile is never overwritten. Move each payload file to its target, delete each `DELETE_MANAGED` target, rebuild the record (`lifecycle = RECOVERY_PENDING`, `lastCid`, `includeBga`, `tracksExclusions = true`, `lastSyncEpochMs`, `files`, `chartHashIndex`), apply the configured Kubo pin and MFS changes (`reconcilePins`, §4.4), set `installRoot = ipfsRoot`, and save `state.json`.
4. **`COMMITTED`.** Write the journal at `COMMITTED`, save the record as `CLEANUP_PENDING`, delete the staging tree, save the record as `INSTALLED`, then delete the journal.

**`PARTIAL_APPLY`.** A subset of a generation, such as one song unit installed by `download` (Spec 03 §2.5.2 step 3), uses the same stages with a subset of the index and differs only in the commit rebuild of step 3. The stat cache of the package is invalidated first.

- Out-of-scope recorded files and their `chartHashIndex` entries stay as they were. Only the subset's entries are added or updated. The record's `files` is not cleared.
- `lastCid` is set to the target CID only when it was blank. `includeBga` and `tracksExclusions` keep their values and the recorded policy is untouched.
- `installedScope` becomes `PARTIAL` unless it is already `FULL` or `NON_BGA` **for the same `lastCid` generation** (when the target CID differs from `lastCid`, `installedScope` drops to `PARTIAL`).
- MFS is never touched, and no existing pin is released or replaced. Pins follow `policy.seeding` (§4.4) and **accumulate across generations**: `none` adds no pin; `installed_only` direct-pins each intermediate directory (`recursive=false`) and adds a recursive pin `<targetCid>/<path>` for each `MANAGED` file of the installed song unit, without pinning the root, and merges it with the pins recorded for earlier generations, so a record can hold `<cid1>/<song1>` and `<cid2>/<song2>` pins at once; `full_pack` neither pins nor downloads the rest of the pack and adds the warning `Partial install skipped full_pack seeding and MFS`. Whole-pack seeding only follows a full `sync`.
- The `StagingVerifier` of Spec 03 §3.3 still runs before `BACKUP_OLD`, and recovery (§2.3) is identical.

A later full `sync` of the same package computes the plan against the recorded files and installs whatever is missing, so a partial install never blocks a full one.

Cancellation is cooperative and is checked at selected boundaries (file operations and stage transitions up to `COMMITTED`). A cancellation arriving after the last applicable checkpoint may still permit commitment and success.

### 2.3 Recovery

**Read-only startup.** Opening the GUI or handling `initialize` MUST NOT replay the journal. `handleInitialize` reports `recoveryPending` and defers the pending `library/added` drain while `tx.journal` exists. The GUI displays a recovery banner. Use `--cli recover` for explicit local recovery under `L0` without starting a transfer. A corrupt journal requires the separate quarantine procedure below.

Recovery runs under `L0` and needs no WAL lock: a transaction holds `L0` from its first journal write to the journal's deletion, so a journal that is visible while `L0` is free was left by a crash or a failed apply. Recovery MUST run before every sync and at the start of every apply. On-demand downloads recover offline before lookup and again after opening Kubo when a remote hint is needed. Subscription sync attempts immediate recovery after an apply failure; an on-demand apply failure may leave the journal for the next recovery. Staging-verifier failures explicitly attempt cleanup (§2.2 step 1).

1. No journal file → nothing to do.
2. Parse strictly (suite index §5) with the single journal validator shared with the state-load overlay below. `schemaVersion` MUST be **present** and an exact integer in **{2, 3}** (writers write `3`), `kind` MUST be absent, `apply` or `append`, `stage` MUST be a known stage, and `packageName` MUST be a string that passes package-name validation (Spec 01). For both kinds every field of §2.1 MUST have its documented type. Otherwise refuse with an error (`Corrupt tx.journal: …`) and perform **no filesystem mutation**. A missing or unsupported `schemaVersion` is rejected on both paths.
3. If the journal has `ipfsRoot` and it differs from the current `ipfsRoot`, refuse (`Restore previous ipfs_root before journal recovery`).
4. Check containment of the package and staging directories under the configured `ipfsRoot` using the validated name.
5. **`COMMITTED`:** delete the staging tree, set the record (if any) to `INSTALLED`, save, delete the journal.
6. **`ROLLED_BACK`:** delete the staging tree, delete the journal.
7. **`STAGING`, `BACKUP_OLD`, `MOVED_NEW`** (`apply`; the `append` rules are in §2.8):
   1. Before any file mutation, validate the entries of `backups` and `createdTargets`: each `backups` entry must be a string resolving inside `packageDir` and `rollback/`, and the rollback copy must exist as a regular file; each `createdTargets` entry must be a string resolving inside `packageDir`. A missing array is treated as empty, and a value of any other type is corrupt.
   2. Never delete unmoved `createdTargets`:
      - At `STAGING`, no file in `packageDir` was created or moved; delete zero `createdTargets`.
      - At `BACKUP_OLD`, no payload file was moved; delete only a `createdTargets` entry that is a reserved `.orig` copy of a `backups` entry whose bytes match (or form a leading prefix of) the corresponding rollback copy, and leave every unmoved download target untouched.
      - At `MOVED_NEW`, delete every `createdTargets` path whose staged payload file is gone, because only a completed move (or a `BACKUP_OLD` `.orig` copy) leaves no staged payload file. A target whose payload is still staged in `payload/` was not placed by this transaction and MUST be left alone.
   3. **Copy** (not move) each rollback file back to its target, creating parent directories, so a retried recovery still has its source.
   4. After restoring files, process `prevRecord` only for a non-blank `packageId`: `null` removes the record; an object replaces it, **except** that `pinnedCid` and `directPins` keep their current values, because Kubo pin ownership changes independently of the local transaction. The type of `prevRecord` was already checked in step 2, so a wrong value never removes a record. Record deserialization can fail after file restoration. Save `state.json`.
   5. Write the journal at `ROLLED_BACK` (empty lists, `prevRecord: null`) **before** deleting rollback data, so a crash during cleanup is idempotent.
   6. Delete the staging tree, then the journal.
8. If any step fails, the journal MUST be retained so recovery can be retried.

Rollback restores journaled backup targets, removes journaled newly created download targets (when moved) and `BACKUP_OLD` `.orig` copies, and restores the record. Newly created package directories are not journaled for removal and may remain after rollback.

**Remote effects before commit.** Pin and MFS calls run during `MOVED_NEW`, before saving the updated state and writing `COMMITTED`. A failure can leave only some remote changes applied, or leave the peer record out of step with Kubo. Local rollback preserves `kuboPeers` and cannot undo those remote calls. `reconcile` audits the recorded ownership and reports observable drift without modifying pins or MFS. Inspect the node for unrecorded effects. A subsequent sync can reapply policy, and foreign MFS entries require an operator decision.

**Lifecycle overlay.** When `State.load` reads `state.json` and a journal exists, the journal's `packageId` record MUST be presented as `CLEANUP_PENDING` (stage `COMMITTED` or `ROLLED_BACK`) or `RECOVERY_PENDING` (other stages), creating a placeholder record if needed. This read path applies the same validation as recovery step 2 (one shared parser) and fails closed on a journal that does not pass it. The overlay MUST NOT be persisted by read-only operations (§5.1).

**Corrupt-journal quarantine.** A journal that fails the validation above blocks every sync, recovery and overlay-aware state load, and nothing deletes it automatically. The operator command `--cli journal-quarantine` (Spec 03 §5.3) is the only recovery path. Under `L0` (§2.6) it re-reads `tx.journal` and MUST move it, by rename, to the first free name `tx.journal.corrupt-<epochMs>` **only if** reading it as UTF-8 text or the validation of step 2 fails. A missing, blank or unsafe `packageName`, an invalid `kind`, a wrong type and an out-of-root path all fail step 2. A root mismatch or containment failure does not establish corruption. The command MUST refuse a valid journal (`Refusing to quarantine valid tx.journal`) and a missing, non-regular or symlinked one, and an I/O error while reading it is not evidence of corruption and is raised unchanged. Quarantine changes no record, file, pin or staging tree; the next sync recomputes its plan.

### 2.4 Junction-Safe Tree Deletion

`deleteTree(dir)` MUST refuse when `dir` or any directory reached during the walk is a symbolic link or a reparse point (NTFS junction or mount point). It MUST NOT follow links. A symbolic-link file encountered as a leaf is unlinked, never followed. Each file and directory deletion uses the backoff of §2.5.

### 2.5 Durable Writes and Filesystem Backoff

1. **Atomic durable write** (used for `state.json`, `config.toml`, `tx.journal`, the per-subscription artifacts of §3.6, and the publisher's `chick-pkg-index.json`): write to the sibling `<name>.tmp.<uuid>` created exclusively, `fsync` the data, rename over the target atomically (falling back to a replacing non-atomic move only where atomic move is unsupported), and always remove the temporary file.
2. **NTFS backoff:** operations routed through the backoff helpers (sharing violations, transient locks from scanners or indexers) retry a `FileSystemException` after **50, 100, 200, 400, 800 ms** (6 attempts total); the last error is then raised. The v1 backup copy does not use these helpers.

### 2.6 Data Locks (`L1` → `L0`)

Two levels of OS file locks serialize persistent state. They are always acquired in one direction, **`L1 (IPNS or WAL) -> L0 (DATA)`**.

| Level | File | Protects |
| --- | --- | --- |
| `L1` (IPNS lock) | `<dataDir>/locks/ipns-<id>.lock` | One `name/publish` per IPNS ID across all processes. `<id>` is the IPNS ID when it matches `[A-Za-z0-9_-]{1,80}`, otherwise the lowercase hex SHA-256 of its UTF-8 bytes. Locks of different IDs never block one another. The lock file is permanent and MUST NOT be deleted. |
| `L1` (WAL lock) | `<dataDir>/locks/wal.lock` | One sync, `download` or append transaction per `dataDir` across all processes, from its first recovery check through the network transfer to the end of its commit. Every writer of a new `tx.journal` MUST hold it. The lock file is permanent and MUST NOT be deleted. |
| `L0` (data lock) | `<dataDir>/chick-pkg.lock` | The short persistent-state read-modify-write sections of `state.json`, `config.toml` and `tx.journal`, including the pin and MFS ownership commits. |

1. Every persistent-state read-modify-write section in every launch mode (GUI, CLI, daemon) MUST hold an exclusive OS file lock on `L0`. The lock is not re-entrant.
2. **Backoff.** Acquiring `L0` polls every **25 ms** for up to **2,000 ms**, checking cancellation between polls, and then fails with `Another chick-pkg operation is already in progress in this JVM` or `Another chick-pkg operation is already in progress (<lockFile>)`. A holder in the same JVM counts as contention in the same way as another process. A `download` request reports the final failure as `Data lock busy: another chick-pkg write still holds it after 2000 ms` (Spec 03 §2.5.2 step 1). The library outbox append and drain (Spec 03 §2.8) do not wait and fail immediately. `chart.resolve` and `--cli lookup` never take a lock (Spec 03 §2.10). The WAL lock is acquired through the same primitive (`AtomicFiles.acquireLock`) with the same backoff, cancellation checks and failure reports, so a second sync or `download` fails in the same way when another process is still transferring.
3. **Process coordination.** Reserve the canonical lock path inside the JVM before opening its channel. Release the OS lock and close the channel before freeing that reservation. A second descriptor closed by a contender can release the process’s POSIX lock.
4. **Short sections.** `L0` MUST NOT be held across long Kubo operations:
   - the transfer part of a sync, `download` or append: `name/resolve`, listing, the metadata (manifest) fetch, the `STAGING` download and the `StagingVerifier`. These run under the WAL lock only;
   - the audit of `reconcile` (§5.2), which holds no lock;
   - the upload of a publication, which holds no lock, and its `name/publish`, which holds only the IPNS lock (Spec 02 §6.3, §4.4 below).

   The commit of a transaction is one `L0` section: `STAGING` journal write → `BACKUP_OLD` → `MOVED_NEW` → `reconcilePins` → `state.save` → `COMMITTED` (§2.2). Operations that need only `L0`, such as `config-set`, `remove` or `unpin`, can therefore run during a transfer, and the re-check of §2.2 step 1.2 detects their changes. The only Kubo calls allowed inside `L0` are brief control checks (`/api/v0/id`, targeted `pin/ls`) and the pin and MFS ownership commits (`pin/add`, `pin/rm`, `files/*`), each bounded by the timeouts of §4.1, so that ownership records and Kubo state change in one critical section. Unpin by ID is such a commit and runs as an asynchronous daemon job (Spec 03 §2.9), so that no control deadline can abandon a running holder.
5. **`L1` before `L0`.** The IPNS phase of a publication takes the IPNS lock first, and a sync, `download` or append takes the WAL lock first. Each takes `L0` only for short sections while holding its `L1` lock. Waiting for the IPNS lock is cancellable and polls every 250 ms without a deadline, so two processes that publish the same IPNS ID are serialized while different IDs proceed in parallel. A thread that holds `L0` and tries to acquire either `L1` lock, IPNS (`ipns-<id>.lock`) or WAL (`wal.lock`), MUST fail immediately with `IllegalStateException` (`Lock hierarchy violation`) rather than wait, because the reverse order can deadlock.
6. **No nesting inside `L1`.** The IPNS lock and the WAL lock MUST NEVER be nested, in either order. An operation that needs both releases the first before it takes the second.

### 2.7 Removal Guards

Removing a subscription (`removeSubscription`) MUST:

1. Refuse while `tx.journal` exists.
2. Delete the folder only when an existing record has a non-blank `lastCid` or nonempty `files` and a non-blank name. A non-blank `installRoot` MUST match the current `ipfsRoot`; otherwise skip deleting the folder (with a warning). The caller's expected-directory guard applies only when supplied: a differing resolved folder is skipped (with a warning).
3. Resolve the folder only via contained-child validation: validated package name, no escape from `ipfsRoot`, no symlink or junction, real-path containment.
4. Skip deleting the folder when it equals, contains, or is contained by any `published.<id>.localDir`, so a subscription can never delete a publisher's source tree. The overlap compares real paths, falling back to normalized absolute paths when resolution fails. Skipping package deletion also skips staging-directory deletion.
5. Release pins and MFS for the record's owner key before deleting files (§4.6), unless the caller passes `releasePins = false`. `releasePins` defaults to `true`; `--cli remove --keep-pins` and the GUI confirmation checkbox set it to `false`. With `false` the Client does not contact Kubo: Kubo pins and MFS links stay in place, and the per-peer records `kuboPeers.<peerId>.packages.<id>` are retained as orphans that keep protecting their CIDs (§3.4) and can still be released by ID (§4.6 item 1). With `true`, Kubo is contacted only when recorded Kubo state exists. If Kubo is then unreachable, fail with a dedicated offline error unless the caller explicitly allows offline removal (`--allow-offline`), in which case continue with a warning.
6. Delete the folder and its `.staging-<name>` directory (unless skipped per item 4) with `deleteTree`, delete the subscription's index and stat-cache artifacts (§3.6), remove the record (and empty per-peer records unless an MFS removal was blocked), remove the subscription from `config.toml`, then save `state.json` and `config.toml`.

### 2.8 Append Transactions

An `append` transaction commits a staged diff (Spec 03 §4.3) into an existing package folder. It uses the same journal file, the same locks (WAL, then `L0`) and the same stages as `apply`, so at most one transaction of either kind is pending.

```json
{
  "schemaVersion": 3,
  "kind": "append",
  "stage": "BACKUP_OLD",
  "pending": "RECOVERY_PENDING",
  "ipfsRoot": "/abs/game/ipfs",
  "packageId": "sample-pack",
  "packageName": "Sample Pack",
  "stagingDir": ".staging-diff-bafybeigdyrzt5sf",
  "targetCid": "bafy…",
  "createdTargets": ["Sample Pack/song/extra/another.bms"],
  "createdDirs": ["Sample Pack/song/extra"],
  "origBackups": [{ "target": "Sample Pack/song/a.bms", "backup": "Sample Pack/song/a.bms.orig" }],
  "prevRecord": { "id": "sample-pack", "…": "…" }
}
```

1. **`STAGING`.** Recover any existing journal, validate `packageName`, and check that the base folder lies inside `<ipfsRoot>/<packageName>` with no symlink or junction. Outside `L0`, recreate the staging directory, fetch the diff into `payload/` and verify the requested hash. Then take `L0`, repeat the re-check of §2.2 step 1.2 and the base-folder check, and write the journal at `STAGING`. `L0` stays held to the end of step 4. A failure deletes the staging directory, and the journal if it was written, and leaves no trace.
2. **`BACKUP_OLD`.** Compute `createdTargets`, `createdDirs` and `origBackups`. Each `.orig` name is reserved as in §1.6 and MUST NOT collide with another staged target or a directory to be created. Write the journal at `BACKUP_OLD` with these lists **before** any file is copied. Then copy each existing target to its recorded backup name with exclusive creation and `fsync`.
3. **`MOVED_NEW`.** Write the journal at `MOVED_NEW` before the first change to the folder. Create `createdDirs`. For each new file, check again immediately before the move that its target does not exist and abort otherwise. For each existing file, abort if it no longer equals its backup. Move the payload files, add the new charts to `chartHashIndex` and save `state.json`.
4. **`COMMITTED`.** Write the journal at `COMMITTED`, delete the staging directory and delete the journal. The `.orig` copies are user data and remain.

**Recovery** runs offline with the preconditions of §2.3 steps 1 to 4. Before any mutation it checks that every recorded path resolves inside `packageDir` and that `stagingDir` has the required form.

| Stage | Action |
| --- | --- |
| `STAGING` | Nothing in the package folder was touched. Delete the staging directory and the journal. |
| `BACKUP_OLD` | The targets are still the originals. Delete each recorded `.orig` copy that equals its target or is an incomplete leading part of it, keep any other file with a warning, then finish as `ROLLED_BACK`. |
| `MOVED_NEW` | Consider only targets whose staged payload file is gone, because only those were replaced or created by this transaction. For such a target in `origBackups`, the recorded backup MUST exist as a regular file, otherwise stop and keep the journal; copy it back to the target. Delete such a target in `createdTargets`. Leave every other target as it is, so an edit that the user made meanwhile is never overwritten. Remove the empty `createdDirs` in reverse order and keep a directory that holds other files. Restore `prevRecord` as in §2.3 step 7.4 and save `state.json`. Write the journal at `ROLLED_BACK` with `origBackups` retained. |
| `ROLLED_BACK` | Delete each recorded `.orig` copy that equals its target and keep any other one, then the staging directory, then the journal. |
| `COMMITTED` | Delete the staging directory and the journal. |

A failing step keeps the journal, and every action above can be repeated safely.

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

**`PackageRecord`** (`packages.<id>`): `id`; `origin` (`SUBSCRIPTION` | `ON_DEMAND`; default `ON_DEMAND` iff `id` starts with `cid-`); `name`; `installRoot` (omitted when blank); `address`; `sourceKind` (`snapshot` | `subscription`, additive; omitted when blank on older records and inferred from `address`); `delegatedIpns` (additive; omitted when blank; the delegated Tier 2 package `k51…` recorded for the stored generation, verified by `verifyOffline` per Spec 02 §5.2.2); `lifecycle`; `trustedIpnsId`; `signedAtEpochMs`; `authenticatedPackageId`; `signedFilesDigest` (omitted when blank; the `files_digest` of the last verified signature, used to detect two different releases at one `signedAtEpochMs`, Spec 02 §5.2); `keyScope`; `lastCid`; `installedScope`, `resolvedCid`, `resolvedAtEpochMs`, `stale` and `pendingIndexCid` (the additive indexed-sync fields below); `directPins`; `pinnedCid`; `includeBga`; `tracksExclusions`; `lastSyncEpochMs`; `files` (`<relPath>` → **`ManagedFile`** `{sha256, fileSize, category, preserve, state, sourceCid?}`, described below); `chartHashIndex` (`sha256:<hex>` / `md5:<hex>` → relPath). The record-level `pinnedCid`/`directPins` are a compatibility mirror; per-peer records are authoritative.

The following **additive** `PackageRecord` fields do not change `schemaVersion`. A writer omits each when it has its default value, and a reader MUST treat a missing field as the default. A record written before they existed loads with the defaults.

| Field | Type | Default | Semantics |
| --- | --- | --- | --- |
| `sourceKind` | string | omitted (`""`) | Recorded subscription kind (`snapshot` or `subscription`) persisted at sync or on-demand install time (Spec 02 §5.2.1, §5.4). When absent on an older record, inferred from `address`. |
| `delegatedIpns` | string | omitted (`""`) | Recorded canonical `k51…` delegated package pointer for the stored generation (Spec 02 §5.2.1, §5.2.2, §5.4). Cleared on trust reset or `subscription`-to-`subscription` pointer conversion until the next sync. |
| `installedScope` | string | omitted (`""`) | What the last apply installed: `FULL` (all files, `include_bga = true`), `NON_BGA` (`include_bga = false`) or `PARTIAL` (a song-unit subset, §2.2). A reader MUST ignore any other value. |
| `resolvedCid` | string | omitted (`""`) | Root CID of the most recently resolved and verified generation. It can be newer than `lastCid` under `index_only` or after a failed update. |
| `resolvedAtEpochMs` | integer | omitted (`0`) | Time of that last successful sync or resolution. A failed attempt leaves it unchanged. The GUI subscription tree displays it alongside `stale`. A negative value is read as `0`. |
| `stale` | boolean | omitted (`false`) | `true` only while the recorded generation is kept after a failed IPNS or DNSLink resolution (§1.8 step 2). Never set for a fixed-CID `snapshot` or for a node that is merely offline. The next successful sync clears it. |
| `pendingIndexCid` | string | omitted (`""`) | Set to the resolved CID by an `index_only` sync. It marks a stored generation that is newer than the installed files. A full apply clears it. |

**`ManagedFile`** (`packages.<id>.files.<path>`) evolves through explicit optional fields that are listed here. `sourceCid` is the first. It has **no** per-file `extraFields` map.

| Field | Type | Default | Semantics |
| --- | --- | --- | --- |
| `sourceCid` | string, optional | omitted when blank | Root CID of the generation that installed **this** file. After partial installs (§2.2) one record can hold files of several generations. |

A record written before `sourceCid` existed falls back to the record's `lastCid`. Whenever a Client fetches or pins an installed file again, it MUST prefer `<sourceCid>/<path>` over `<lastCid>/<path>`, so a file of an older generation is never looked up in a root that does not contain it. On load (`State.loadSnapshot`), a present non-null `sourceCid` that is not a string, or a non-empty string that is not a valid CID (including whitespace-only or padded values), MUST fail closed as corrupt `state.json`. An unknown `ManagedFile` key is ignored on read and is not written back (§3.2 item 5).

**`PublishedRecord`** (`published.<id>`): `id`, `name`, `version`, `localDir`, `cid`, `ipnsId` (the delegated Tier 2 package `k51…` when IPNS-delegated, or `""` for CID-only publications), `ipnsPublished`, `keyName` (the offline publisher key's display name), `publishedAtEpochMs`, and nine additive fields that a reader MUST treat as optional and that a writer omits when blank or zero: `keyId` (immutable publisher key ID; defaults on read to `keyName` for older records), `signerIpnsId` (the offline publisher's `k51…` identity), `ipnsKeyId` (the delegated Tier 2 package key's immutable ID), `ipnsKeyName` (the delegated package key's Kubo-safe `kuboKeyName`), `publishedFilesDigest` (the `files_digest` of the signature that was uploaded), `signedAtEpochMs` (that signature's `signed_at_epoch_ms`, omitted when `0`), `cidProfile` (an identifier of how the CID was built, `unixfs-v1-2025`, [Spec 01 §7.1](./01-package-format-spec.md#71-unixfs-parameters)), `lastSignerIpnsId` (the publisher identity of the last committed release) and `lastPublishedIpnsId` (the last delegated package `k51…` of this publication). `lastPublishedIpnsId` is kept when a later release is CID-only and has a blank `ipnsId`, so returning to IPNS with a different pointer is still detected as a changed delegation. An unknown or older `cidProfile` value, such as `kubo-v0-rawleaves-cidv1-1m`, is kept as written until the next publish and is never used to rebuild a CID. The digest, timestamp, key IDs and the two `last…IpnsId` values feed the republication guard and the monotonic `signed_at` rule (Spec 02 §6.5, §6.6). A record written before these fields existed loads with empty or zero values. `ipnsPublished` is `false` while the record's current `cid` has not been published to IPNS. When `!ipnsPublished && !ipnsId.isBlank()`, this persistent marker is the only IPNS-pending state (§4.4), and a reachable reconcile reports it as `IPNS_PENDING` (§5.1); CID-only records (`ipnsId = ""`) are never `IPNS_PENDING`.

**`PeerPinRecord`**: `pinnedCid` (root pin), `directPins` (pinned IPFS paths; under `installed_only` this contains the root CID on full installs, intermediate directories and eligible file paths, §4.4), `resolvedPins` (pinned path → resolved directory or file CID; omitted when empty; MAY include the root-to-root mapping), `mfsPath`, `mfsCid`.

**`LegacyPinRecord`**: `pinnedCid`, `directPins`, `resolvedPins` (optional map of pinned path → resolved leaf or directory CID; omitted when empty).

**`PackageLifecycle`**: `UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`. Reported lifecycle: a persisted `RECOVERY_PENDING`/`CLEANUP_PENDING` wins; a disabled subscription is `DISABLED`; no record is `UNINSTALLED`; an installed record whose subscription source is a literal CID different from `lastCid` is `UPDATE_AVAILABLE`. A record whose `installedScope` is `PARTIAL` is the exception: it is reported `INSTALLED`, not `UPDATE_AVAILABLE`, while the source CID equals its recorded `resolvedCid` (also when `lastCid` is blank), so a song unit installed from the current generation never leaves a record stuck in `UPDATE_AVAILABLE`.

### 3.2 Loading and Validation

1. An absent file is an empty v2 state.
2. Parse strictly. Validate `schemaVersion` on the **JSON tree** before deserialization (suite index §4.2): if present it MUST be an exact integer in **{1, 2}**; absent means `1`. Anything else MUST fail closed without writing.
3. A version-1 (explicit or implicit) document containing any of the six v2-only top-level keys — `lastActivePeerId`, `keyExportPendingPeerId`, `lastReconciledEpochMs`, `published`, `kuboPeers`, `legacyUnattributed` — MUST be rejected (explicit v1: `schemaVersion 1 cannot contain v2 fields`; unversioned: `missing schemaVersion with v2 fields`).
4. `packages`, `published`, `kuboPeers` (and each peer's `packages`/`published`), and `legacyUnattributed` MUST each be an object of objects when present and non-null; otherwise reject as corrupt. An unknown `lifecycle` or file `state` enum value MUST be rejected as corrupt.
5. **Unknown top-level keys** (anything other than `schemaVersion`, `packages`, and the six v2 keys) MUST be preserved by key and decoded value on every rewrite. JSON formatting and numeric lexical representations are not preserved: integer tokens fitting the signed 64-bit range are retained exactly, while other numeric tokens are converted to finite doubles and may lose precision. Unknown keys **inside** `PackageRecord`, `PublishedRecord` and `PeerPinRecord` objects (including those under `kuboPeers`) MUST be preserved in the same way on every load and save, so a newer writer's additive field (for example `"futureField": 1`) survives a rewrite by an older build. A known key always takes precedence over a preserved key of the same name. `ManagedFile` entries are the exception inside a `PackageRecord`: they carry only the explicit fields of §3.1 and have no `extraFields` map, so a rewrite drops any other key of a file entry. A later per-file field MUST be optional and MUST have a safe default for a record that lost it, as `sourceCid` falls back to `lastCid`. Unknown keys inside `legacyUnattributed` entries are not preserved either.

### 3.3 v1 → v2 Migration

1. Loading a v1 document migrates it in memory only; read-only operations MUST NOT write it.
2. Every v1 package record that carries `pinnedCid` or `directPins` MUST be quarantined into `legacyUnattributed.<id>`. Quarantined pins are never attributed to a peer, never released automatically, and still protect their CIDs from raw unpin (§4.5). No sync, publish, reconcile or key import may move an entry out of `legacyUnattributed`.
3. On the first save of a document loaded as v1, if `state.json.v1.bak` does not exist, the original file MUST be copied there first. An existing backup MUST NOT be overwritten. The document is then written as v2.

### 3.4 Pin Ownership Keys

`OwnerKey(kind, id)` with `kind` ∈ {`SUBSCRIPTION`, `ON_DEMAND`, `PUBLISHED`}. `SUBSCRIPTION` and `ON_DEMAND` share the `packages` namespace; `PUBLISHED` uses `published`. A subscription and a publication with the same `id` are distinct owners.

Ownership queries, each excluding the querying owner:

- **`isCidPinnedByOther(peer, owner, cid)`** — with a known peer: any other record of that peer whose `pinnedCid` equals `cid`, whose `directPins` contains it, or whose `resolvedPins` values contain it, **or any `legacyUnattributed` record that holds it**. With an unknown peer: the same test across record-level pins, `published.*.cid`, all peers, and all `legacyUnattributed` records. Both forms MUST return `true` for a CID held by a `legacyUnattributed` record, so no managed `replacePins` path can release a pin migrated from v1 (§3.3) without an explicit operator action.
- **`isCidPinnedByAny(peer, cid)`** — the above without exclusion. With a known PeerID it checks that peer's ownership records, all `legacyUnattributed` records, and all `published.*.cid`; with an unknown PeerID it additionally checks package mirrors and every peer. Ownership recorded solely against another known peer does not block a raw unpin on the current peer.
- **`isMfsPathUsedByOther(peer, owner, path)`** — any other record of that peer with the same path or a segment-boundary ancestor or descendant. Ignore trailing slashes. `/sub/a` and `/sub/ab` are disjoint.

`resolvedPins` protects file and directory CIDs shared through different paths. Before removal compare the actual CID against the new set, other owners on this peer and `legacyUnattributed` (§4.4). An unresolved path never authorizes removal.

**Peer scoping.** Only a live `id` response authorizes changes to `kuboPeers.<peerId>`, pin removal or MFS writes. The saved `lastActivePeerId` supports offline display and peer change detection. If the endpoint lacks `id`, retain all peer records. A full install with no peer history may add pins and quarantine them under `legacyUnattributed`, preserving all already-resolved leaf and directory CIDs in `legacyUnattributed.<id>.resolvedPins` so subsequent root GC or unpin of unrelated packages is not blocked when the quarantined root is later unavailable. Partial installs skip seeding without a verified peer.

**Kubo pin model and operational boundary.**

1. Kubo keeps one pin table per node and does not reference-count it: a CID is pinned or it is not, and the table does not record who asked. The Client therefore cannot tell whether a pin was made by itself, by another tool or by the user, and it MUST NOT infer an "external" owner. Ownership exists only as the per-peer records of this section. A CID that no record claims is left alone, and a CID that a record claims (including `legacyUnattributed`) is never released while another record still claims it.
2. Whether a shared pin should disappear is therefore a choice of the operator, made when removing or unpinning (`releasePins`, §2.7; `unpin`, §4.6).
3. One Kubo instance MUST be managed by exactly one `dataDir`. Two data directories that manage the same Kubo instance can release each other's pins and MFS links, and the Client does not detect that situation.

**Identifier namespaces.** `SUBSCRIPTION` and `ON_DEMAND` owners share the `packages` namespace, and on-demand IDs are `cid-` followed by the first 16 characters of the CID (Spec 03 §2.5.2 step 5.2). To keep the two apart:

1. A new subscription `id` MUST NOT begin with `cid-` (any case) and MUST be a single safe path segment: no `/`, `\`, `..`, leading or trailing whitespace or control characters, and a valid package name (`Invalid or reserved subscription ID`). It MUST NOT be a Windows reserved device name, compared case-insensitively and also when an extension follows (`con`, `NUL.txt`): `CON`, `NUL`, `PRN`, `AUX`, `COM0` to `COM9`, `LPT0` to `LPT9`. The rule applies on every operating system and to an `id` that is not yet in the configuration; an existing legacy ID is never renamed. An ID that the GUI generates passes the same check and receives a deduplication suffix when needed (Spec 03 §5.5).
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

[ui]
locale = "auto"                          # auto | ko | ja | en

[[subscriptions]]
id = "sample-pack"
name = "Sample Pack"
source = "_dnslink.pack.example.org"
enabled = true
source_kind = "subscription"             # snapshot | subscription (default inferred from source: a literal CID is snapshot)
mode = "full_install"                    # full_install | index_only (an omitted key is read as full_install; the GUI Add bar writes index_only by default)
```

**Validation** (fail closed, exact TOML types, defaults shown above):

1. The document MUST parse as TOML 1.0.0. Any parse error refuses loading **and** rewriting.
2. `kubo`, `policy` MUST be tables and `subscriptions` an array of tables when present. Each known key of these sections MUST have the documented type. `[ui]` is the exception of item 7.
3. `rpc_url`, when non-blank, MUST be an `http`/`https` URL with a host and no user-info. A blank value selects auto-discovery and enforces a loopback-only node (§4.1).
4. `auth_token_env` defaults to `""` (no environment-based authentication); `CHICK_PKG_KUBO_TOKEN` is only an example name. When non-blank, it MUST match `[A-Za-z_][A-Za-z0-9_]{0,127}`, and opening Kubo fails if the named variable's value is absent or blank. The error MUST NOT echo the value, which may be a mistakenly pasted secret.
5. `seeding` MUST be one of `none`, `installed_only`, `full_pack`.
6. Each subscription MUST have a non-blank `id` and `source`. `id` values MUST be unique and `name` values (default: `id`) MUST be unique case-insensitively and valid package names (Spec 01). `enabled` defaults to `true`. `source_kind` MUST be `snapshot` or `subscription`, and `mode` MUST be `full_install` or `index_only`. Any other value, or a non-string, fails with `Invalid source_kind or mode for <id>`. A missing `source_kind` is inferred from `source` (a literal CID is `snapshot`, every other address is `subscription`), and a missing `mode` is read as `full_install`, so that records written before the field existed keep their behavior. This compatibility fallback is not the GUI default: the GUI Add bar preselects `index_only` and always writes `mode` explicitly (Spec 03 §5.5 item 9). Subscription `id` values are unique case-insensitively. `config-get` always emits both fields, and `config-set` writes them with the other managed keys (Spec 03 §5.4). Preserve legacy IDs on read, including historical trimming of stored lookup keys. Validate new IDs before trimming. An unsafe legacy ID allows local inspection, WAL recovery and explicit record removal. Skip unsafe artifact paths and remote changes.
7. `[ui] locale` is `auto`, `ko`, `ja` or `en`. It only selects the display language (Spec 03 §5.6), so it never fails loading. An absent, unreadable, wrong-typed or unsupported value is treated as `auto` and resolution falls through to the next step. The raw content of the file is preserved, and a rewrite of another section MUST NOT normalize or remove it.

**Layout-preserving writes.** All writes go through the managed-section merge of Spec 03 §5.4, serialized with TomlJ `Keep.LAYOUT` semantics: comments, blank lines, key order, unknown keys and tables, and the file's line-separator style (CRLF iff the existing file contains CRLF) MUST be preserved. The output MUST be re-parsed and decoded to verify equality with the requested configuration before an atomic durable write.

**Saving during recovery.** Under `L0`, `saveLocked` validates any active `tx.journal` before writing configuration and MUST reject a changed `ipfs_root` while the journal exists. Recover the transaction at its original root or quarantine a corrupt journal first. For an allowed edit, write `config.toml` and refresh subscription lifecycles from the raw `State.loadSnapshot` result. Never persist the journal view's synthetic records or `RECOVERY_PENDING` / `CLEANUP_PENDING` overlays. The configuration and state replacements are separate writes.

*Legacy:* when `config.toml` is absent, a pre-TOML `config.json` is read (never written) as a fallback.

### 3.6 Per-subscription artifacts

For each subscription that resolved a package, the Client keeps two artifacts under `<dataDir>`. `<id>` MUST be a valid package name equal to the subscription ID, and each directory MUST be a contained child of `<dataDir>` that is not a link. A symlink or non-regular artifact path is refused. Neither of them is ever placed inside `<ipfsRoot>/<name>/`, so the installed folder holds payload files only.

For an `ipns://<package-k51>` subscription, `verifyOffline` (Spec 02 §5.2.2) verifies the `signature` embedded in the stored `indexes/<id>.json` against **both** the recorded offline publisher signer (`rec.trustedIpnsId`, falling back to `stored.signerIpnsId` only when checking envelope metadata) and the stored generation's recorded delegated package pointer (`rec.delegatedIpns`, or legacy `rec.address` when `rec.delegatedIpns` is blank on an older IPNS record) — NEVER by recomputing expected delegation from the current mutable `config.toml` subscription.

**Retired artifact.** `<dataDir>/signatures/<id>.json` is no longer written or read. A file left by an older build is ignored, is never a trust source, and is deleted together with the other artifacts of its subscription.

**Keystore layout (`<dataDir>/keys/`).** Local cryptographic profiles are stored as a two-file pair per key: `<keyId>.meta.json` (public profile metadata only — read by listings and reconcile without touching secrets) and `<keyId>.json` (secret record containing `private_key_pkcs8`, created with owner-only permissions per Spec 02 §2.1).

| Artifact | Contents | Written by |
| --- | --- | --- |
| `indexes/<id>.json` | The verified generation record: `id`, `rootCid`, `resolvedAtEpochMs`, `signed`, `stale`, `signerIpnsId`, `signedAtEpochMs`, `signedFilesDigest` and `index` (the parsed `chick-pkg-index.json`, [Spec 01 §6](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson), including `toml` and the embedded `signature` exactly as verified). `signed` MUST agree with the presence of `signature`. Readers MUST reject a record that lacks any of these members or whose `id` differs from the file name. | Sync, after verification. `markStale` rewrites only `stale`. |
| `cache/<id>.json` | The volatile stat cache: `rootCid`, `signedFilesDigest`, `ipfsRoot` and `entries` (`<relPath>` → `{size, mtimeMs, sha256}`). | Sync, after a successful indexed apply. |

**Generation swap.** A writer MUST invalidate the stat cache first and then write `indexes/<id>.json` with one atomic durable write (§2.5). The index and its signature are one document, so a crash leaves either the previous or the new generation and never a mixed pair. A record whose `signedFilesDigest` differs from the embedded `files_digest` was altered afterwards and is reported as `INCOMPLETE` by `verify-offline` (Spec 02 §5.2.2). Writers and readers of a generation share the data lock, except that `chart.resolve` reads without it and re-checks `tx.journal` (Spec 03 §2.10).

**Stat cache.** The cache is an acceleration hint for `ThreeWayDiff` (§1.9) and nothing else. It is loaded only when its `rootCid`, `signedFilesDigest` and `ipfsRoot` equal the values of the current sync and all of its entries are well formed. Any malformed or mismatched cache is treated as empty without an error, and saving it never fails an operation. The cache MUST NOT be consulted by self-verification, staging verification or a destructive deletion. A Client MUST invalidate (delete) it when any of the following happens: the generation is swapped or deleted, a WAL apply starts or journal recovery processes the package, the package is removed or reset by a source conversion, or `ipfs_root` changes (a cache whose `ipfsRoot` differs is ignored and replaced). The saved entries cover only `MANAGED` files that exist with their recorded size.

Removing a subscription and a reset conversion (Spec 02 §5.2.1) delete both artifacts. A failed IPNS or DNSLink resolution (§1.8 step 2) rewrites only the `stale` flag of the index.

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
7. **CID grammar:** readers accept `^(Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,128})$` and MUST also decode the value as a CID. The root returned by `add` MUST match the narrower producer form `^bafybei[a-z2-7]{52}$` ([Spec 01 §7.2](./01-package-format-spec.md#72-cid-grammar)).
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
| `pin/ls` | `type=recursive` or `type=direct`, zero or more `arg`. `type` is never omitted, and its values `all` and `indirect` are never sent (§4.3). |
| `add` | `wrap-with-directory=true`, `cid-version=1`, `hash=sha2-256`, `raw-leaves=true`, `chunker=size-1048576`, `trickle=false`, `max-file-links=1024`, `max-directory-links=0`, `max-hamt-fanout=256`, `pin=<bool>`. The nine parameters except `pin` form the profile `cidProfile = "unixfs-v1-2025"`, matching upstream IPIP-0499 and Kubo 0.43.1 `ipfs config profile apply unixfs-v1-2025` (including `max-file-links=1024` so files larger than 174 MiB match the profile deterministically across Kubo nodes). Any future parameter change MUST use a distinct `cidProfile` ([Spec 01 §7.1](./01-package-format-spec.md#71-unixfs-parameters)). |
| `key/import` | `arg=<name>`, `format=pem-pkcs8-cleartext` (multipart) |
| `key/rm` | `arg` |

### 4.2 Single-Stream Directory Upload

Publishing uploads a whole directory as one `multipart/form-data` request body produced by a single streaming source (`MultipartDirectoryStream`):

1. Boundary `chickpkg-<uuid>`. Each part: `--<boundary>\r\nContent-Disposition: form-data; name="file"; filename="<path>"\r\nContent-Type: application/octet-stream\r\n\r\n<bytes>\r\n`, terminated by `--<boundary>--\r\n`.
2. `<path>` is the package-relative path, URL-encoded with `/` kept literal, space as `%20`, `*` as `%2A`, and `~` literal.
3. Exactly one file is open at a time. Each path is re-validated as a contained, non-symlink regular file when opened. The stream is wrapped in a **256 KiB** buffer so small files are coalesced into large reads, while Kubo chunks content into **1 MiB** blocks (`chunker=size-1048576`).
4. Cancellation closes the stream and the open file immediately.
5. The NDJSON `add` response is parsed line by line (each line ≤ 1 MiB). The root CID is the `Hash` of the entry whose `Name` is empty.
6. While streaming, the source feeds every byte of each file into a SHA-256 context and counts it. When a file's last byte has been read it records the digest and the length under that part's `<path>`. These per-file digests and sizes are returned to the caller together with the root CID. The upload is complete only after the closing boundary has been queued, so a stream that ended early yields `Incomplete directory upload` and no result. A publisher compares the recorded values with the scanned files and with the exact index text before committing anything (Spec 02 §6.3).

### 4.3 Explicit Pin Queries

Pin state is read with two queries only: `pin/ls?type=recursive` and then `pin/ls?type=direct`. Each is a lookup in the pin index and its cost does not depend on the size of the pinned DAGs. A Client MUST NOT send the `type` values `all` or `indirect`, and MUST NOT omit `type`, because Kubo then walks every recursively pinned DAG. This ban is universal. It covers sync, reconcile, unpin, publish, diagnostics **and the `ipfs.pinControl` `list` action**.

**Single target** (`pinKind(t)`):

1. Query `pin/ls?type=recursive&arg=<t>`. A matching entry yields `RECURSIVE`.
2. Otherwise query `pin/ls?type=direct&arg=<t>`. A matching entry yields `DIRECT`.
3. Otherwise the result is `ABSENT`: neither query reports an explicit pin. `not pinned` is the normal negative answer of each query and not an error.
4. An entry with an unrecognized type, or an answer that cannot be interpreted, yields `UNKNOWN`. Any other HTTP status is an error.

**`PinKind`** is one of `RECURSIVE`, `DIRECT`, `ABSENT` and `UNKNOWN`. Absence from both queries means "no explicit pin" and nothing more. The Client MUST NOT infer or report an indirect pin. A block that is retained only through another pinned root has no pin of its own, so it satisfies no expected pin and needs no removal.

**Batches** (`findMissingPins(targets, recursiveOnly)`):

1. Targets are sent in chunks of at most **64** `arg`s and at most **6,000** characters of the complete encoded `/api/v0/pin/ls?type=…` path and query (always at least one `arg`), with `type=recursive`. Unless `recursiveOnly` is set, the targets still missing are then sent with `type=direct`.
2. A 200 response with non-empty `Keys` marks the whole chunk present. A 200 with empty `Keys`, a 500 whose body contains `not pinned`, or a 400 triggers a per-target fallback for that chunk only. Any other status is an error.
3. Reconciliation always names its targets. Only the explicit `ipfs.pinControl` `list` action (Spec 03 §2.9) sends the two queries without `arg`. It MUST merge the `type=recursive` and `type=direct` answers and nothing else, and it MUST NOT report an unverified `INDIRECT` pin.

### 4.4 Seeding Policies and Pin Replacement

`policy.seeding` drives the desired pins for every subscription and on-demand apply:

| Policy | Root pin | Direct pins | MFS link |
| --- | --- | --- | --- |
| `none` (default) | none | none | removed (CID-guarded) |
| `installed_only` | `<cid>` with `recursive=false` | Pin each intermediate directory with `recursive=false` and each eligible `MANAGED` file with `recursive=true`. | Remove the link to avoid retaining excluded BGA. |
| `full_pack` | `<cid>` with `recursive=true` | none | `/chick-pkg/sub/<id>` (subscription) or `/chick-pkg/ondemand/<id>` (on-demand). A warning is emitted when `include_bga = false`. |

The table describes a full apply. An `index_only` subscription never applies it: it creates 0 pins and 0 MFS links under every policy (§1.8 step 7). A `PARTIAL_APPLY` follows §2.2: `installed_only` accumulates intermediate directory and file pins without pinning the root with 0 MFS links, `none` adds nothing, and `full_pack` is skipped with a warning.

**`installed_only` HAMT/GC limitation.** `installed_only` pins the CIDs of the installed files one by one, tracked in `directPins`, and never pins the package root recursively. Each file pin uses `recursive=true` only so that all chunks of that file are kept. The package directory tree is therefore not protected as a whole:

- A `recursive=false` directory pin keeps only the addressed block. Intermediate UnixFS/HAMT directory nodes, such as the internal shards of a large directory, are not protected from Kubo garbage collection (`repo/gc`). After a partial install the root itself is unpinned as well.
- Files that were not installed, such as excluded BGA or the other songs of a pack, have no pin and can be collected.
- After a collection, traversing a directory from the root or fetching an unpinned sibling file again requires resolving and fetching the missing blocks from the network. The stored `chick-pkg-index.json` (`indexes/<id>.json`, §3.6) still supplies the paths, sizes and hashes without directory traversal, but not the file contents.

Installed files and their pins are not affected. Stored CIDs in `resolvedPins` allow verification and release without reloading the root. This is a documented limitation and not drift. An operator who needs the whole tree to stay available uses `full_pack`.

Publications use `OwnerKind.PUBLISHED`. The uploaded root is pinned recursively and linked at `/chick-pkg/pub/<id>`. Disabling seeding and MFS for a publish (`--no-mfs`) skips both the pin and the link and releases any previous pin and link of that publication. Cleanup and MFS-drift conditions produce warnings while publication continues. A publish runs in two phases (§2.6):

1. **Phase 1: upload and commit.** Signing, the upload with `pin=false` (so a failed or cancelled upload leaves nothing pinned) and its verification run without any lock, except for the short `L0` section in which `bindPackageId` commits the key binding before the upload (Spec 02 §6.3). When seeding is kept (the default) the PeerID MUST be known, or the publish fails with `Cannot identify Kubo peer for pin ownership`; this is checked **before** the upload starts, so a long upload cannot fail at its end for that reason. The publisher then takes `L0` and, in that one short critical section, re-reads the state, applies the republication guard (Spec 02 §6.6), adds the recursive root pin, releases the previous root pin of the same publication, creates or updates the MFS link and saves `state.json` with `ipnsPublished = false`. A step that fails is rolled back (previous pin and link restored, a pin newly created by the attempt removed) and the failure propagates. The CID is reported as committed only after this section.
2. **Phase 2: IPNS.** Using the delegated Tier 2 `package` key (`ipnsKey.ipnsId()`, `ipnsKey.kuboKeyName()`), the publisher takes `L1` for the package IPNS ID, verifies in a short `L0` section that the stored publication still carries the CID and delegated IPNS key being published, and then performs the key check, any `package`-key import (offline `publisher` keys are never imported) and `name/publish` **outside `L0`**. It takes `L0` once more and records `ipnsPublished = true` only if the stored publication still carries that same CID and delegated key. If a newer CID was committed during `name/publish`, the older attempt MUST NOT mark the newer record as published: it leaves the record unchanged and emits the warning `IPNS_STALE`. A failure leaves `ipnsPublished = false`, the committed CID, pin and MFS link are kept, and `publishIpnsOnly` completes the publication later (Spec 02 §6.3).

**MFS replacement recovery.** If replacing an existing publication link fails after the old entry was already removed (for example `files/rm` succeeded and `files/cp` failed), the compensation MUST NOT rely on in-memory values. It queries the actual path with `files/stat` and restores the previous link only when the path is absent or holds the CID of this attempt. If the path holds any other CID, that entry is preserved and a warning reports that the previous link could not be restored.

**`replacePins(owner, record, root, direct)`** MUST:

1. Compute obsolete = previous `directPins` ∪ {previous `pinnedCid`}.
2. **Downgrade** (`full_pack` → `installed_only` on the same root): the new direct path pins (step 3) MUST be added **before** the recursive root pin is removed (`pin/add` before `pin/rm`), so no chart is ever left unprotected between the two calls. Only then, if the root is not shared with another owner and its current kind is `RECURSIVE` or `UNKNOWN`, remove the recursive pin and pin the root with `recursive=false`.
3. For `installed_only`, classify directory paths once from the parents of the desired entries. Pin directories directly and files recursively. Pin a full-install root once. If already pinned recursively, retain that coverage. Store actual CIDs from `pin/add` (`Pins[]`), a previous mapping for the same immutable path, or the single CID key of targeted `pin/ls` (`Keys`), including after a recursive conflict.
4. Process obsolete paths deepest first. Resolve the actual CID before `pin/rm`. Withhold removal and retain tracking with a warning for an unresolved CID or `UNKNOWN` pin kind. Re-resolve a recorded file path through `<sourceCid>/<path>` first (§3.1). Skip an active or shared path or CID (§3.4). Remove by CID according to actual kind (`recursive=true` for `RECURSIVE`, `false` for `DIRECT`). `ABSENT` requires no removal.
5. Store the new `pinnedCid`, `directPins`, and `resolvedPins`. The caller mirrors them on the package record and sets `lastActivePeerId` only if it was blank.

**Withheld pins.** Sometimes a Client cannot prove that releasing an obsolete pin is safe. That is the case when the pin's own CID cannot be resolved, when its kind is `UNKNOWN`, or when a path held by `legacyUnattributed` cannot be resolved to a CID (`legacyResolved == false`), so that a shared CID cannot be excluded. The Client MUST then withhold the removal, keep the corresponding entries in `directPins` and `resolvedPins` of the owner record, report a **retention warning** that names the path, and retry on the next release. It MUST NOT drop the record, because a pin without an owner record could never be released by ID again. A publish or sync that only withheld an obsolete pin still succeeds.

### 4.5 MFS CID Guard

All Client-owned MFS entries live under `/chick-pkg/{sub,pub,ondemand}/<id>`. An MFS path MUST be absolute and contain no `\`, no `//`, no characters below U+0020, and no `.`/`..` segments (this check does not cover every Unicode control character). A trailing `/` is trimmed, and `/` itself is never linked or removed. An entry is "missing" on HTTP 404, or on HTTP 500 whose body contains `does not exist` or `not found`.

**Link** (`safeMfsLink(path, expectedPrev, newCid)`):

1. Refuse if another owner on this peer uses the same path, an ancestor or a descendant. Preserve any existing tracking and store nothing new.
2. `files/stat` the path. If it exists with a CID that is neither `newCid` nor the CID this owner recorded (`expectedPrev`), refuse and emit a `DRIFT_MFS` warning that names the path. Foreign content is never overwritten.
3. Otherwise (`mfsLinkPathChecked`): if it already equals `newCid`, do nothing. Else `files/mkdir parents=true` the parent, remove an existing entry only via `filesRmIfMatches` against the CID just observed (a concurrent change aborts with `DRIFT_MFS`), then `files/cp /ipfs/<newCid> <path>`.
4. `mfsPath` and `mfsCid` are recorded only after the link exists with `newCid`. A refusal keeps the values that were already recorded and MUST NOT store the blocked path. A path that this owner never created is a phantom entry: it would claim ownership of foreign content and block other owners.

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

**MFS detach.** For a `DRIFT_MFS` entry the operator has exactly two choices, *Keep* and *Detach*. *Keep* is the default: the foreign entry and the record are retained and flagged. *Detach* (`--cli mfs-detach --id <id> [--published]`, `detachMfsDrift`) clears only this peer's local tracking, `mfsPath` and `mfsCid` of the selected package (or publication) record. It MUST NOT call `files/rm` or change any remote MFS entry or pin, and it fails for a target the current peer does not track. A forced overwrite of foreign MFS content is not defined, and a Client MUST NOT offer one.

### 4.7 Operator Guardrails

These rules hold for every launch mode and every command.

1. **`legacyUnattributed` is warn-only.** Quarantined v1 pins (§3.3) are reported (`hasLegacyUnattributed`) and protect their CIDs. They are never attributed to a peer and never released automatically.
2. **`DRIFT_MFS` has two remedies, Keep and Detach.** Keep is the default. Detach (`mfs-detach`, §4.6) clears local tracking only. No sync, publish or reconcile overwrites or removes the foreign entry.
3. **One active node.** A Client tracks a single active node, `lastActivePeerId`. Records of other peers stay in `kuboPeers` unchanged and are never merged into the active one (§3.4). When the operator acknowledges a different peer, `keyExportPendingPeerId` is armed with the new PeerID before `lastActivePeerId` changes (§5.2), and it blocks private-key export to that node until the export is confirmed (Spec 02 §6.1).

---

## 5. Three-Plane Reconciliation and Diagnostic Logging

### 5.1 Planes

Reconciliation is an audit. It MUST NOT modify any of the following, on disk or on the node:

- installed files and staging directories;
- Kubo pins and MFS entries;
- key profiles, including `sync_state`;
- package, publication and per-peer records.

The only permitted writes are `lastReconciledEpochMs` and the initialization of an **empty** `lastActivePeerId` (§5.2 step 6). Reconcile never repairs what it finds.

It reports three orthogonal planes that never mask one another:

| Plane | Values |
| --- | --- |
| Local | `lifecycle` (§3.1); `localStatus` ∈ {`OK`, `DRIFT`, `MISSING`, `CLEANUP_PENDING`, `RECOVERY_PENDING`}; boolean `localDrift = (localStatus ≠ OK)` |
| Node | `NodeReconcileState` ∈ {`UNCHECKED`, `CHECKING`, `ONLINE`, `DEGRADED`, `KUBO_OFFLINE`}. `UNCHECKED`/`CHECKING` are UI-only and never returned by a reconcile. |
| Drift | Set of `DRIFT_PIN`, `DRIFT_MFS`, `DRIFT_KEY`, `KEY_MISMATCH`, `PEER_CHANGED`, `RECHECK`, `IPNS_PENDING`, reported as an array in enum order |

`IPNS_PENDING` applies ONLY to a publication whose `ipnsPublished` is `false` **and** whose delegated `ipnsId` is non-blank (`!ipnsPublished && !ipnsId.isBlank()`, §4.4 phase 2), and is reported when the node is reachable. CID-only publications (`ipnsId = ""`) never raise `IPNS_PENDING`. `RECHECK` marks an entry whose record, publication or per-peer pin state changed while the audit ran without a lock (§5.2 step 6); its other planes describe the earlier snapshot, and the caller SHOULD reconcile again.

### 5.2 Algorithm

1. In a short `L0` section, load config and state (with the journal overlay) as a snapshot, then release `L0`. Steps 2 to 5 run on that snapshot **without holding any lock** (§2.6 item 4). The snapshot and merge still contend for `L0`.
2. Health check → `ONLINE` / `DEGRADED` / `KUBO_OFFLINE`. A reachable endpoint with a missing or failed `id` is `DEGRADED`. Report the peer as unverified and skip remote package, publication and key checks. Otherwise read `key/list` (failure degrades the node). Check public profiles for `package` keys only. Skip a never-imported key unless Kubo lists it, its sync state is `SYNCED_KUBO` or `DRIFT`, or publication history indicates prior use. For expected keys, a missing `kuboKeyName` gives `DRIFT_KEY` and a different `Id` gives `KEY_MISMATCH`. Never expect offline `publisher` keys in Kubo.
3. `peerChanged` = current and previous `lastActivePeerId` are both known and differ. The peer plane audited is the current peer when reachable, else the last active peer.
4. **Per package** (optionally one `id`):
   - Local: records in `RECOVERY_PENDING`/`CLEANUP_PENDING` report that value. Otherwise every `MANAGED` file must exist as a regular file with the recorded size and, with `verifyHashes`, the recorded SHA-256, else `DRIFT` with a detail line.
   - For a verified peer, add `PEER_CHANGED` if applicable. Check stored resolved CIDs when available. Require recursive pins for `full_pack` roots and file leaves. Check each intermediate directory and each `installed_only` root with targeted `pin/ls`. Only `DIRECT` or shared `RECURSIVE` coverage qualifies. `UNKNOWN` or `ABSENT` gives `DRIFT_PIN`. Targets that are checked again through a path use the file's `sourceCid` (§3.1). Compare tracked MFS entries by CID and report `DRIFT_MFS` on mismatch.
   - Pin and MFS inspection exceptions mark the node audit incomplete and degrade node health; they are never reported as drift. Local managed-file inspection exceptions instead produce `localStatus: DRIFT`, `localDrift: true`, and a `Cannot inspect …` detail.
   - `seedingState` is derived from the audited peer record: direct pins → `PINNED_INSTALLED`, root only → `PINNED_FULL`, else `UNPINNED`. Report `UNKNOWN` when a reachable peer cannot be identified.
5. **Per publication:** `localStatus` is `OK` if `localDir` is an existing directory, else `MISSING`. A publication with `!ipnsPublished && !ipnsId.isBlank()` carries the detail `IPNS_PENDING: current CID has not been published to IPNS` and, when the node is reachable, the drift `IPNS_PENDING`. With a verified peer, check pins and MFS as above. For a nonblank `ipnsId` already published, previously published under this ID or listed on Kubo, compare its remote key ID using `ipnsKeyName`, falling back to `keyName` when the legacy name is blank.
6. **Merge and persist** (only for the configured endpoint; a transient probe with an override configuration persists nothing): take `L0` again (2 s backoff), reload the latest on-disk state without the journal overlay, and merge **only** `lastReconciledEpochMs` and, **only if it is blank**, `lastActivePeerId`. The audit writes nothing else, and because the save starts from the on-disk snapshot, journal lifecycle overlays are never persisted. Every package or publication whose recorded `lastCid`, `installedScope`, `resolvedCid`, `cid` or `ipnsPublished` differs from the snapshot, or whose package saw `tx.journal` appear or disappear, is marked with the drift `RECHECK` and a detail line. The same comparison covers the peer's pin state (`pinnedCid`, `directPins`, `resolvedPins`, `mfsPath`, `mfsCid`). When it changed concurrently, the pin and MFS findings of that entry describe an outdated expectation, so the Client MUST report `RECHECK` **instead of** `DRIFT_PIN` or `DRIFT_MFS` for it. The report is still returned.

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

---

## 6. Release Cutline Alignment

This section maps the storage contracts to the [release cutline](../docs/release-cutline.md). The suite-wide gate is in [suite index §6](./README.md#6-release-train-cutline--breaking-change-gate).

### 6.1 Frozen at `v0.1.0`

| Contract | Frozen value |
| --- | --- |
| `state.json` | `schemaVersion` `2`, per-peer ownership, `legacyUnattributed` quarantine, `files.<path>.sourceCid`, `lastSignerIpnsId`, `lastPublishedIpnsId`, unknown-key preservation in `PackageRecord`, `PublishedRecord` and `PeerPinRecord`, explicit additive fields only (no `extraFields` map) in `ManagedFile` |
| Lock hierarchy | `L1 (IPNS or WAL) -> L0 (DATA)` with `<dataDir>/locks/ipns-<id>.lock`, `<dataDir>/locks/wal.lock` and `<dataDir>/chick-pkg.lock`. Network transfers run outside `L0`. |
| `tx.journal` | `schemaVersion` `3`, kinds `apply` and `append`, the five stages, required `packageName`, corruption and quarantine rules |
| Stored generation | `indexes/<id>.json` with the embedded signature. `signatures/` is retired. |
| `config.toml` | `[kubo]`, `[policy]`, `[ui]`, `[[subscriptions]]`, layout-preserving writes |
| Kubo | Explicit pin queries by `type=recursive` and `type=direct` only, for every caller including `ipfs.pinControl` `list`, `cidProfile = "unixfs-v1-2025"` |
| Reconcile | The read-only persistence invariant and `RECHECK` |

### 6.2 Later Releases

- **`v0.1.x`** may refine the WAL lock into finer-grained per-package locks without changing the direction `L1 -> L0`, and may add optional `state.json` fields, `config.toml` keys and diagnostics under the additive rules of [suite index §4.3](./README.md#43-additive-evolution). The standalone trust documents of [Spec 02 §8](./02-signing-and-trust-spec.md#8-deferred-trust-documents) are stored beside the existing artifacts and do not change them.
- **`v0.2+`** may introduce new storage, such as a local content-addressed store, or a new transaction kind. An unknown `kind` is corrupt for a `v0.1.x` reader, so a new kind requires a new journal `schemaVersion`.
