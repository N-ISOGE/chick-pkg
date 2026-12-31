# Stage 2 Subpackages — Dual-Mode Lock-First Resolution

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-05` |
| Status | Draft / Planned for v0.2+ (out of scope for v0.1.0 runtime) |
| Schema Versions | `chick-pkg.toml` `schema = 1` · `chick-pkg-index.json` `schemaVersion = 1` (embedded `chick-pkg-sig-v4` signature and `subpackages[]` lock snapshot) |
| Related Specs & Reference Code | [Package Format](./01-package-format-spec.md#22-composition--subpackages), [Signing & Trust](./02-signing-and-trust-spec.md#53-subpackage-chain), [Host Protocol](./03-host-protocol-spec.md), [Sync, WAL & State](./04-sync-wal-and-state-spec.md), [ChickPkgToml](../src/main/java/chickpkg/pkg/ChickPkgToml.java), [ChickPkgIndex](../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PackageSigner](../src/main/java/chickpkg/crypto/PackageSigner.java) |

## 1. Scope, release boundary, and invariants

The uppercase keywords `MUST`, `MUST NOT`, `REQUIRED`, `SHALL`, `SHALL NOT`, `SHOULD`, `SHOULD NOT`, `RECOMMENDED`, `MAY`, and `OPTIONAL` have the RFC 2119 meanings defined in the [suite index](./README.md).

This specification defines the **Stage 2 dual-mode lock-first resolution model** for compositional `[[subpackages]]` introduced in `v0.2+`. Inspired by Cargo (`Cargo.toml` vs. lock state) and Nix (`flake.nix` vs. lock snapshot), it separates human-authored intent from publish-time cryptographic lock snapshots **without introducing a third file or separate lockfile** at the package root.

### 1.1 Release boundary and non-goals

1. **Release separation.** Automatic recursive Stage 2 `[[subpackages]]` synchronization is **out of scope for `v0.1.0`** and is introduced in `v0.2+`. In `v0.1.0`, `[[subpackages]]` remains Stage 1 (local declarations, parent signing, `PackageSigner.verifySubpackageChain`, and exclusion of declared subpackage directories from parent scans).
2. **Storage & GC non-goal.** Internal local storage reference-counting (WAL v3/v4) and garbage-collection policies are governed by a separate track and are not redefined by this specification.

### 1.2 Preserved platform invariants

Every Stage 2 implementation MUST preserve all seven platform invariants:

1. **2-file root contract.** A Stage 2 package root MUST contain strictly two metadata files: human-authored `chick-pkg.toml` (`schema = 1`) and machine-generated `chick-pkg-index.json` (`schemaVersion = 1`, carrying the derived file/chart index, `subpackages[]` lock snapshot, and embedded `chick-pkg-sig-v4` signature). Implementations MUST NOT introduce a separate lockfile (such as `chick-pkg.lock`) or any third metadata file at the package root.
2. **External entrypoint ordering invariant.** A Client MUST ALWAYS start from an externally supplied parent `ipns` or `cid` entrypoint and resolve the parent root from Kubo **before** reading any bundled `chick-pkg.toml` or `chick-pkg-index.json`. No code path MAY assume or read `chick-pkg-index.json` prior to receiving and resolving the external parent `ipns`/`cid`.
3. **Standalone UI & dependency freeze.** The GUI remains standalone JavaFX 17 Modena (`ChickPkgGui`, `PublishBanner`, `PackageTreeRow`, `PanelText` with EN/JA/KO parity). Runtime third-party dependencies remain strictly pinned to `gson-2.15.0` and `tomlj-2.2.0`, accessed exclusively through `JsonCodec` and `TomlCodec`.
4. **Host process isolation.** `beatoraja 0.9.0+` integration remains strictly process-isolated (`--stdio`, `--gui`, `--cli`) with zero host Java API coupling (`verifyJarExcludesHostApi`).
5. **Legacy v1 pin quarantine.** `legacyUnattributed` v1 pins remain quarantined and protected; Stage 2 sync MUST NOT auto-bind or auto-release them.
6. **Read-only zero-`L0` invariant.** GUI `readLocal` startup and read-only CLI commands (`status`, `lookup`, `verify-offline`, `config-get`, `key-list`) MUST NOT acquire the `L0` data lock or perform writes.
7. **Non-blocking daemon initialization.** `StdioDaemon.handleInitialize()` MUST remain non-blocking and MUST NOT perform synchronous WAL recovery or recursive Kubo network lookups.

## 2. File role boundary and schema connection

### 2.1 Strict separation of intent vs. lock snapshot

| File | Owner | Role | Allowed subpackage fields |
| --- | --- | --- | --- |
| `chick-pkg.toml` (`schema = 1`) | Author (human) | Declares **intent** and trust anchors only. Never stores resolved lock snapshots. | `id`, `path`, and **either** fixed `cid` **or** dynamic `ipns`/`public_key` (mutually exclusive, per [Spec 01 §2.2](./01-package-format-spec.md#22-composition--subpackages) and `ChickPkgToml.java:L147-L155`). |
| `chick-pkg-index.json` (`schemaVersion = 1`) | Producer (machine) | Records the **publish-time lock snapshot** for every declared subpackage alongside `files[]`, `charts[]`, `toml`, and the embedded `chick-pkg-sig-v4` signature. | `subpackages[]` with `id`, `path`, `mode`, declared anchor (`cid` or `ipns`/`public_key`), plus lock fields `resolved_cid`, `files_digest`, `signed_at_epoch_ms`; and root `signature` (`chick-pkg-sig-v4`). |

- **No conflict with `ChickPkgToml.java:L147-L155` or `Spec 01 §2.2`.** Mutual exclusion between fixed `cid` and dynamic `ipns`/`public_key` in `chick-pkg.toml` is preserved unchanged. Authors declare *either* an immutable pinned snapshot (`cid`) *or* a dynamic trust anchor (`ipns`, `public_key`, or both). Publish-time resolution records the concrete `resolved_cid`, `files_digest`, and `signed_at_epoch_ms` exclusively in `chick-pkg-index.json`, eliminating any need to mix `cid` and `ipns` inside `chick-pkg.toml`.
- **Unresolved entries remain fail-closed.** An entry in `chick-pkg.toml` with `cid`, `ipns`, and `public_key` all empty remains **unresolved** ([Spec 01 §2.2](./01-package-format-spec.md#22-composition--subpackages)): the Producer MUST refuse publication (`Cannot publish unresolved subpackages`), and the Stage 2 Client MUST fail closed (`SUBPKG_UNRESOLVED`) without partial application.

### 2.2 `chick-pkg-index.json` `subpackages[]` and embedded `signature` schema

In `v0.2+`, `chick-pkg-index.json` (`schemaVersion = 1`) adds two additive top-level members while preserving `schemaVersion`, `id`, `version`, `charts`, `files`, and `toml` from [Spec 01 §6.2](./01-package-format-spec.md#62-schema):

| Top-level member | Type | Requirement |
| --- | --- | --- |
| `subpackages` | array of objects | Optional when empty; MUST be present whenever `chick-pkg.toml` declares any `[[subpackages]]`. Sorted ascending by `id` using Java `String.compareTo` (UTF-16 code unit order). |
| `signature` | object | Required for signed Stage 2 packages. Embedded `chick-pkg-sig-v4` envelope (replaces separate `chick-pkg-sig.json` under the 2-file contract). |

Each `subpackages[]` object MUST contain:

| Member | Type | Rule |
| --- | --- | --- |
| `id` | string | Required. Matches `[a-z0-9][a-z0-9-]{0,63}`. Unique within `subpackages[]`. |
| `path` | string | Required. Normalized relative path ([Spec 01 §4](./01-package-format-spec.md#4-path-safety-and-portability)). Unique after lowercasing. |
| `mode` | string | Required. Exactly `"pinned"` (declared with `cid`) or `"dynamic"` (declared with `ipns`/`public_key`). `"unresolved"` MUST NOT appear in a published index; if encountered on read, reject with `SUBPKG_UNRESOLVED`. |
| `cid` | string | Included when `mode == "pinned"`. Equals the fixed `cid` declared in `chick-pkg.toml`. |
| `ipns` | string | Included when declared in `chick-pkg.toml` (`k51...`). |
| `public_key` | string | Included when declared in `chick-pkg.toml` (32-byte basic Base64). |
| `resolved_cid` | string | Required. Valid CID matching `Qm[1-9A-HJ-NP-Za-km-z]{44}\|b[a-z2-7]{50,100}`. For `mode == "pinned"`, MUST equal `cid`. For `mode == "dynamic"`, records the exact child root CID resolved and verified at parent publish time. |
| `files_digest` | string | Required. 64 lowercase hexadecimal digits equal to the child's verified `files_digest` at parent publish time. |
| `signed_at_epoch_ms` | integer | Required exact positive signed 64-bit integer (`> 0`) for `mode == "dynamic"` (the child's verified `signed_at_epoch_ms` at publish time). MAY be `0` only for an unsigned `mode == "pinned"` snapshot. |

Example `chick-pkg-index.json` excerpt (informative):

```json
{
  "schemaVersion": 1,
  "id": "event-pack-2026",
  "version": "2026-12-28-r1",
  "charts": [],
  "files": [],
  "toml": {
    "path": "chick-pkg.toml",
    "fileSize": 214,
    "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
    "category": "other",
    "preserve": false
  },
  "subpackages": [
    {
      "id": "bonus-sabun",
      "path": "bonus",
      "mode": "dynamic",
      "ipns": "k51qzi5uqu5...",
      "public_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
      "resolved_cid": "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi",
      "files_digest": "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
      "signed_at_epoch_ms": 1766900000000
    }
  ],
  "signature": {
    "schema": 1,
    "payload_version": "chick-pkg-sig-v4",
    "id": "event-pack-2026",
    "version": "2026-12-28-r1",
    "key_algo": "ed25519",
    "key_format": "pem-pkcs8-cleartext",
    "key_scope": "publisher",
    "public_key": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
    "ipns_id": "k51qzi5uqu5...",
    "delegated_ipns": "k51qzi5uqu5...",
    "files_digest": "1111111111111111111111111111111111111111111111111111111111111111",
    "signed_at_epoch_ms": 1766900005000,
    "signature": "CCCCCCCC..."
  }
}
```

### 2.3 Canonical signing payload `chick-pkg-sig-v4` and connection to `PackageSigner.java`

`PackageSigner.java:L101-L197` defines `chick-pkg-sig-v3`, which frames `files_digest`, `signed_at`, `sub_count`, and per-child `sub.id`, `sub.path`, `sub.cid`, `sub.ipns`, and `sub.public_key` (sorted by `sub.id`) using length-prefixed UTF-8 framing (`name=byteLen:value\n`).

To bind child lock snapshots cryptographically without altering `v0.1.0`'s frozen `chick-pkg-sig-v3` format or RFC 8032 vectors:

1. `chick-pkg-sig-v3` (`PackageSigner.PAYLOAD_HEADER`) MUST remain unchanged for `v0.1.0` compatibility.
2. `chick-pkg-sig-v4` uses header line `chick-pkg-sig-v4\n` followed by the identical length-prefixed framing (`ASCII(name) || "=" || ASCII(decimal(length(UTF8(value)))) || ":" || UTF8(value) || LF`) and identical top-level field order (`id`, `version`, `key_algo`, `key_format`, `key_scope`, `public_key`, `ipns_id`, `delegated_ipns`, `files_digest`, `signed_at`, `sub_count`).
3. For each entry in `subpackages[]` (stable-sorted ascending by `id` via Java `String.compareTo`), `chick-pkg-sig-v4` emits **eight** frames in order:

```text
sub.id
sub.path
sub.cid
sub.ipns
sub.public_key
sub.resolved_cid
sub.files_digest
sub.signed_at
```

4. The embedded `signature` object inside `chick-pkg-index.json` MUST NOT duplicate the `subpackages[]` array; verifiers reconstruct the signed child frames directly from the sibling top-level `subpackages[]` array of `chick-pkg-index.json` and cross-check them against `chick-pkg.toml`.
5. `files_digest` calculation (`PackageSigner.computeFilesDigest`) is unchanged: it hashes `toml` + `files[]` only, excluding `chick-pkg-index.json` (and legacy `chick-pkg-sig.json`).

### 2.4 Cross-check between `chick-pkg.toml` and `chick-pkg-index.json`

Before any child block is fetched, the Client MUST verify exact alignment between `chick-pkg.toml` `[[subpackages]]` and `chick-pkg-index.json` `subpackages[]`:

1. Both lists MUST have the exact same length and the exact same set of `id` values.
2. For every matching `id`, the normalized `path` MUST match exactly (case-sensitive after normalization), and the declared mode and trust anchors (`cid`, `ipns`, `public_key`) MUST match exactly.
3. No entry MAY be `unresolved` (`cid`, `ipns`, and `public_key` all empty).
4. Any discrepancy (missing lock entry, extra lock entry, `path` mismatch, mode/anchor mismatch, or `mode == "pinned"` with `resolved_cid != cid`) MUST fail closed immediately with `SUBPKG_LOCK_MISMATCH` (or `SUBPKG_UNRESOLVED`) before any child transfer or local state mutation.

## 3. Five-step execution order and state transition table

### 3.1 Normative 5-step execution pipeline

Every Stage 2 remote sync MUST execute these five steps in strict order:

1. **Step 1 — External parent entrypoint receipt (`ENTRY_RECEIVED`).**
   Accept the parent `ipns` (e.g., `ipns://<package-k51>` or DNSLink) or fixed `cid` from external input (subscription `config.toml`, CLI argument, GUI action, or RPC request). Initialize the recursion guard set (`ancestors = {}`, `depth = 0`) and resolution mode (`locked` by default, or `refresh` only when `--refresh-subpackages` is explicitly supplied).
2. **Step 2 — Kubo parent root lookup (`PARENT_ROOT_RESOLVED`).**
   Resolve the external parent `ipns` via Kubo (or use the literal `cid` directly) to obtain `parentRootCid`. Inspect the parent root links with `resolve-type=false`, enforcing canonical lowercase metadata names and rejecting reserved-name collisions or directory metadata ([Spec 01 §5.1](./01-package-format-spec.md#51-boundaries-and-two-tier-ignores)).
3. **Step 3 — Bundled metadata parsing (`PARENT_METADATA_PARSED`).**
   Fetch and parse the bundled `chick-pkg.toml` and `chick-pkg-index.json` from `parentRootCid` (16 MiB cap each, strict TOML v1.0, strict JSON, exact integer `schemaVersion = 1`). Verify `id`/`version` equality, `toml` descriptor byte size and SHA-256 against the fetched TOML bytes, and §2.4 `[[subpackages]]` vs. `subpackages[]` alignment.
4. **Step 4 — Parent `chick-pkg-sig-v4` verification (`PARENT_VERIFIED`).**
   Reconstruct `files_digest` from `toml` + `files[]`, frame the canonical `chick-pkg-sig-v4` payload including all sorted `subpackages[]` lock entries (§2.3), and verify the embedded Ed25519 signature under the 2-tier `publisher` key rules ([Spec 02 §5.1–§5.2](./02-signing-and-trust-spec.md#5-verification-and-trust-continuity)): `key_scope == "publisher"`, `delegated_ipns` layer-1 binding for `ipns://<package-k51>`, TOFU/pinned `trustedIpnsId`, `authenticatedPackageId`, and monotonic `signed_at_epoch_ms` (rejecting rollbacks and same-timestamp equivocation). Record the parent in `ancestors`.
5. **Step 5 — Child resolution and verification (`CHILD_RESOLVING_*` → `CHILD_VERIFIED` → `GRAPH_VERIFIED`).**
   For each entry in the verified parent's `subpackages[]` (in sorted `id` order), enforce cycle detection and `depth + 1 <= MAX_SUBPACKAGE_DEPTH` (default `4`), then branch by resolution mode:
   - **Default `locked` mode:**
     - Perform **zero** Kubo IPNS lookups for any child.
     - Fetch the child root directly from Kubo using `parentLock.resolved_cid`.
     - Parse child `chick-pkg.toml` and `chick-pkg-index.json`, verify child `id == parentLock.id`, and recompute child `files_digest`.
     - Require `child.files_digest == parentLock.files_digest` (ignoring hex case); mismatch fails with `SUBPKG_DIGEST_MISMATCH`.
     - For `mode == "dynamic"`, verify child `chick-pkg-sig-v4` signature against the declared trust anchor (`public_key`/`ipns`; if both are present, resolve both to 32-byte raw keys and require byte equality, else fail with `SUBPKG_KEY_MISMATCH`) and require `child.signed_at_epoch_ms == parentLock.signed_at_epoch_ms`. For `mode == "pinned"`, if a signature is present it MUST verify; `resolved_cid == parentLock.cid` and `files_digest` match are mandatory.
     - Recurse into child's own `subpackages[]` with `depth + 1`.
   - **Opt-in `--refresh-subpackages` mode:**
     - Fixed `mode == "pinned"` children remain strictly locked (no IPNS query; identical to `locked` mode).
     - Dynamic children with declared `ipns` perform a live Kubo IPNS lookup to resolve `candidateCid`. (A dynamic child declaring only `public_key` without `ipns` has no mutable pointer to query and remains locked at `parentLock.resolved_cid`.)
     - Fetch `candidateCid` root, parse child `chick-pkg.toml` and `chick-pkg-index.json`, and verify child `chick-pkg-sig-v4` signature:
       - If both `public_key` and `ipns` are declared, require both to match the authorized trust anchor (for 2-tier `ipns://<package-k51>`, require `child.delegated_ipns == declared.ipns` and `child.ipns_id != declared.ipns`, plus `child.public_key` matching `declared.public_key` when specified or pinned TOFU publisher). Any key mismatch fails immediately with `SUBPKG_KEY_MISMATCH`.
       - Require `child.signed_at_epoch_ms >= parentLock.signed_at_epoch_ms` AND `child.signed_at_epoch_ms >= priorInstalledChild.signed_at_epoch_ms` (if previously installed). Strictly smaller timestamps fail with `SUBPKG_ROLLBACK_DETECTED`. Equal timestamps with a different `files_digest` or `candidateCid` also fail with `SUBPKG_ROLLBACK_DETECTED`.
       - Verify child's reconstructed `files_digest` equals `child.signature.files_digest` (mismatch fails with `SUBPKG_DIGEST_MISMATCH`).
     - Recurse into the refreshed child's `subpackages[]` with `depth + 1`.

Only after **every** node in the dependency graph reaches `CHILD_VERIFIED` (`GRAPH_VERIFIED`) may the Client proceed to stage payload files and commit local state. Any failure at any step or depth transitions immediately to `FAILED_CLOSED` with **zero partial filesystem or trust-state commits**.

### 3.2 Formal state transition table

| Current state | Event / Step | Guard condition | Next state | Kubo RPC allowed | On failure (fail-closed) |
| --- | --- | --- | --- | --- | --- |
| `INIT` | Receive external parent `ipns` or `cid` | Nonblank valid `ipns` or `cid`; no index read yet | `ENTRY_RECEIVED` | None | `FAILED_CLOSED` (`SUBPKG_ENTRY_ORDER_VIOLATION` or invalid input) |
| `ENTRY_RECEIVED` | Resolve parent root (Step 2) | Kubo resolves `ipns` (if dynamic) & lists root (`resolve-type=false`); canonical lowercase metadata only | `PARENT_ROOT_RESOLVED` | `name/resolve` (parent only, if IPNS), `ls` | `FAILED_CLOSED` (keep last verified state) |
| `PARENT_ROOT_RESOLVED` | Parse bundled `chick-pkg.toml` & `chick-pkg-index.json` (Step 3) | Both `<= 16 MiB`; valid TOML v1.0 & strict JSON `schemaVersion = 1`; `toml` digest matches; `[[subpackages]]` matches `subpackages[]`; zero `unresolved` | `PARENT_METADATA_PARSED` | `cat` (TOML + index only) | `FAILED_CLOSED` (`SUBPKG_UNRESOLVED` / `SUBPKG_LOCK_MISMATCH`) |
| `PARENT_METADATA_PARSED` | Verify parent `chick-pkg-sig-v4` (Step 4) | Valid Ed25519 sig over `chick-pkg-sig-v4`, `publisher` scope, `delegated_ipns` & TOFU/pinned signer, monotonic `signed_at_epoch_ms` | `PARENT_VERIFIED` | None | `FAILED_CLOSED` (`SUBPKG_PARENT_SIG_INVALID` / `SUBPKG_ROLLBACK_DETECTED`) |
| `PARENT_VERIFIED` | No `subpackages[]` | `subpackages.isEmpty()` | `GRAPH_VERIFIED` | None | — |
| `PARENT_VERIFIED` | Enter child loop (default `locked`) | `depth + 1 <= 4` and child not in `ancestors` | `CHILD_RESOLVING_LOCKED` | None (zero child IPNS) | `FAILED_CLOSED` (`SUBPKG_CYCLE_DETECTED` / `SUBPKG_MAX_DEPTH_EXCEEDED`) |
| `PARENT_VERIFIED` | Enter child loop (`--refresh-subpackages`) | `depth + 1 <= 4` and child not in `ancestors`; child is `dynamic` with `ipns` | `CHILD_RESOLVING_REFRESH` | `name/resolve` (dynamic child IPNS only) | `FAILED_CLOSED` (`SUBPKG_CYCLE_DETECTED` / `SUBPKG_MAX_DEPTH_EXCEEDED`) |
| `CHILD_RESOLVING_LOCKED` | Fetch & verify child by `resolved_cid` (Step 5) | `child.files_digest == parentLock.files_digest`; child sig matches `public_key`/`ipns`; `signed_at` matches | `CHILD_VERIFIED` | `ls`, `cat` (child TOML + index by `resolved_cid`) | `FAILED_CLOSED` (`SUBPKG_DIGEST_MISMATCH` / `SUBPKG_KEY_MISMATCH`) |
| `CHILD_RESOLVING_REFRESH` | Fetch & verify refreshed child (Step 5) | Child sig matches declared `public_key`/`ipns` & `delegated_ipns`; `signed_at` non-decreasing (no rollback/equivocation); child `files_digest` valid | `CHILD_VERIFIED` | `ls`, `cat` (candidate child TOML + index) | `FAILED_CLOSED` (`SUBPKG_KEY_MISMATCH` / `SUBPKG_ROLLBACK_DETECTED` / `SUBPKG_DIGEST_MISMATCH`) |
| `CHILD_VERIFIED` | More children or nested `subpackages[]` | Remaining unvisited children; `depth + 1 <= 4`; no cycle | `CHILD_RESOLVING_LOCKED` or `CHILD_RESOLVING_REFRESH` | Per child mode | `FAILED_CLOSED` (abort whole graph; zero partial apply) |
| `CHILD_VERIFIED` | All descendants verified | Every declared subpackage verified | `GRAPH_VERIFIED` | None | — |
| `GRAPH_VERIFIED` | Stage payload & commit state | All staged file hashes match verified indexes | `COMMITTED` | `cat` (changed payload files), pin/MFS per policy | `FAILED_CLOSED` (WAL rollback) |

### 3.3 Cycle detection and recursion depth limits

1. **Ancestor tracking.** Maintain an active ancestor set along the current DFS path containing:
   - Canonical package ID (`id`),
   - Resolved root CID (`rootCid`), and
   - Dynamic IPNS identity (`ipns`, when present).
   If a child's `id`, `resolved_cid`/`candidateCid`, or declared `ipns` matches any active ancestor, abort immediately with `SUBPKG_CYCLE_DETECTED`.
2. **Maximum recursion depth.** Root package depth is `0`. Direct children are depth `1`. A Client MUST enforce `MAX_SUBPACKAGE_DEPTH = 4` by default and reject any subpackage declaration at depth `> 4` with `SUBPKG_MAX_DEPTH_EXCEEDED`.
3. **Diamond dependencies.** A non-cyclic diamond (`A -> B -> D` and `A -> C -> D`) is permitted only if both paths resolve to the **same** `(id, resolved_cid, files_digest)` or install to disjoint `path` subtrees; conflicting versions of the same `(id, path)` or overlapping destination paths MUST fail closed with `SUBPKG_LOCK_MISMATCH`.

## 4. CLI flags, GUI display contract, and failure codes

### 4.1 CLI flags and JSON output contract

| Command | Mode | Behavior |
| --- | --- | --- |
| `--cli sync --id <id>` | Default (`locked`) | Resolves external parent `ipns`/`cid` once, verifies parent `chick-pkg-sig-v4`, and resolves all `subpackages[]` strictly by `resolved_cid` and `files_digest` with zero child IPNS lookups. |
| `--cli sync --id <id> --refresh-subpackages` | Opt-in (`refresh`) | Resolves external parent `ipns`/`cid` and verifies parent `chick-pkg-sig-v4`, then re-queries live IPNS for dynamic `ipns` subpackages with trust-anchor and rollback checks. Fixed `cid` children remain locked. |
| `--cli sync --id <id> --subpackages-mode locked\|refresh` | Explicit alias | Equivalent to default (`locked`) or `--refresh-subpackages` (`refresh`). Passing both `--refresh-subpackages` and `--subpackages-mode locked` is a parser usage error (exit `2`). |
| `--cli verify-offline --id <id> [--mode full\|non_bga\|installed_only]` | Lock-free offline | Verifies parent and all locked `subpackages[]` recursively without acquiring `L0` or contacting Kubo (§5). |

**Success JSON additions (`--cli sync`):**

```json
{
  "ok": true,
  "id": "event-pack-2026",
  "resolutionMode": "locked",
  "subpackages": [
    {
      "id": "bonus-sabun",
      "path": "bonus",
      "mode": "dynamic",
      "resolvedCid": "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi",
      "filesDigest": "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
      "signedAtEpochMs": 1766900000000,
      "refreshed": false,
      "status": "VERIFIED"
    }
  ]
}
```

**Failure JSON format (`--cli sync`, exit `1`):**

```json
{
  "ok": false,
  "errorCode": "SUBPKG_KEY_MISMATCH",
  "subpackageId": "bonus-sabun",
  "path": "bonus",
  "depth": 1,
  "error": "Subpackage signer key does not match declared public_key/ipns"
}
```

### 4.2 GUI display contract (JavaFX 17 Modena)

Stage 2 GUI integration preserves the frozen JavaFX 17 Modena architecture (`ChickPkgGui`, `PublishBanner`, `PackageTreeRow`, `PanelText`), zero Kubo RPC on window open (`UNCHECKED`), and ~30% text expansion headroom:

1. **Tree hierarchy (`PackageTreeRow`).** A parent package row with non-empty `subpackages[]` expands to display child rows indented beneath the parent. Each child row shows:
   - Child `id` and relative `path`,
   - Resolution badge: **Locked** (default lock snapshot), **Pinned** (fixed `cid`), **Refreshed** (live IPNS newer than parent lock), or **Unresolved** (authoring warning),
   - Truncated `resolved_cid`, trust anchor (`k51...`), and verification/sync status.
2. **Explicit opt-in refresh control.** The primary **Sync now** button ALWAYS runs in default **Locked** mode. Live IPNS refresh is exposed only as an explicit secondary action (**Refresh subpackages (live IPNS)** in the context/split menu or an unchecked-by-default option) accompanied by a brief notice that live IPNS may differ from the parent's locked snapshot.
3. **Banner progress & failure reporting (`PublishBanner` / sync status).** During sync, progress shows the current step (parent verification vs. child `i/N`). Any Stage 2 failure displays the localized summary and machine-readable `errorCode` without altering existing installed rows.
4. **Localization parity (`PanelText.java`, EN / JA / KO):**

| Key concept | English (EN) | Japanese (JA) | Korean (KO) |
| --- | --- | --- | --- |
| Locked mode badge | `Locked` | `ロック済み` | `잠금됨` |
| Pinned CID badge | `Pinned CID` | `固定CID` | `고정 CID` |
| Refreshed live badge | `Refreshed (IPNS)` | `最新化済み (IPNS)` | `최신화됨 (IPNS)` |
| Opt-in refresh action | `Refresh subpackages (live IPNS)` | `サブパッケージを最新化 (IPNS)` | `서브패키지 최신화 (라이브 IPNS)` |
| Fail-closed notice | `Subpackage verification failed (no changes applied)` | `サブパッケージ検証に失敗しました（変更なし）` | `서브패키지 검증 실패 (변경 사항 미적용)` |

### 4.3 Normative failure codes

| `errorCode` | CLI exit | RPC code | Trigger condition | Fail-closed behavior |
| --- | --- | --- | --- | --- |
| `SUBPKG_UNRESOLVED` | `1` | `-32010` | Any `[[subpackages]]` or `subpackages[]` entry has empty `cid`, `ipns`, and `public_key` (`unresolved`). | Abort before child fetch; zero partial apply. |
| `SUBPKG_LOCK_MISMATCH` | `1` | `-32011` | `chick-pkg.toml` `[[subpackages]]` and `chick-pkg-index.json` `subpackages[]` disagree on `id`, `path`, mode, or trust anchors; missing/extra lock entry; `pinned` `resolved_cid != cid`; or colliding diamond paths. | Abort before child fetch; zero partial apply. |
| `SUBPKG_PARENT_SIG_INVALID` | `1` | `-32012` | Parent `chick-pkg-sig-v4` verification fails (bad Ed25519 signature, non-`publisher` scope, `delegated_ipns` mismatch, signer swap, or invalid `files_digest`). | Abort before any child resolution; zero partial apply. |
| `SUBPKG_KEY_MISMATCH` | `1` | `-32013` | Child signer key or `delegated_ipns` does not match the parent's declared `public_key`/`ipns`, or declared `public_key` and `ipns` resolve to different 32-byte keys. | Abort immediately; zero partial apply. |
| `SUBPKG_DIGEST_MISMATCH` | `1` | `-32014` | Child reconstructed `files_digest` does not equal `parentLock.files_digest` (in `locked` mode) or `child.signature.files_digest`. | Abort immediately; zero partial apply. |
| `SUBPKG_ROLLBACK_DETECTED` | `1` | `-32015` | Child `signed_at_epoch_ms` is strictly less than `parentLock.signed_at_epoch_ms` or previously installed `signed_at_epoch_ms`, or equal timestamp with a different `files_digest`/CID (equivocation). | Abort immediately; retain prior trusted state. |
| `SUBPKG_CYCLE_DETECTED` | `1` | `-32016` | Direct or indirect cycle detected by `(id, rootCid, ipns)` in the active ancestor stack. | Abort immediately; zero partial apply. |
| `SUBPKG_MAX_DEPTH_EXCEEDED` | `1` | `-32017` | Subpackage recursion depth exceeds `MAX_SUBPACKAGE_DEPTH` (default `4`). | Abort immediately; zero partial apply. |
| `SUBPKG_ENTRY_ORDER_VIOLATION` | `1` | `-32018` | Internal invariant guard: index resolution attempted without a verified external parent `ipns`/`cid` entrypoint. | Abort immediately; zero partial apply. |
| *(CLI argument conflict)* | `2` | `-32602` | Conflicting flags (e.g., `--refresh-subpackages` combined with `--subpackages-mode locked`). | Parser-level usage error; no state touched. |

## 5. Lock-free offline recursive verification (`verify-offline`)

In `v0.1.0`, single-package `verify-offline` acquires `L0` ([Spec 02 §5.2.2](./02-signing-and-trust-spec.md#522-offline-self-verification)). In `v0.2+`, Stage 2 upgrades `verify-offline` to a **strictly read-only, zero-`L0`, zero-Kubo** recursive verification contract aligned with `--cli status`, `--cli lookup`, `config-get`, and `key-list`:

1. **Zero `L0` lock and zero network.** `verify-offline` MUST NOT acquire `L0`, MUST NOT write to disk, MUST NOT consult the volatile stat cache, and MUST NOT contact Kubo.
2. **Torn-read safety without `L0`.** Before reading stored generation artifacts and again after finishing verification, the Client checks for `<dataDir>/tx.journal` (no-follow) and compares the parent index file's size/mtime/SHA-256 snapshot. If `tx.journal` is present at either check or the stored index changed mid-read, `verify-offline` returns `status = "INCOMPLETE"` (`"Pending transaction"` or `"Concurrent state update detected"`) without blocking.
3. **Recursive verification from `chick-pkg-index.json` lock snapshots:**
   - **Stage 1 (Parent & child metadata graph):**
     1. Read the parent's stored `chick-pkg-index.json` (which embeds `chick-pkg-sig-v4` and `subpackages[]`) and `state.json` snapshot.
     2. Verify the parent's embedded `chick-pkg-sig-v4` signature, `files_digest`, `delegated_ipns`, and agreement with trusted state (`trustedIpnsId`, `authenticatedPackageId`, `signedAtEpochMs`, `signedFilesDigest`).
     3. For each entry in parent `subpackages[]` (enforcing cycle detection and `MAX_SUBPACKAGE_DEPTH = 4`):
        - Reject `unresolved` entries (`FAIL`, `SUBPKG_UNRESOLVED`).
        - Locate the child's stored `chick-pkg-index.json` (under `<dataDir>/indexes/`). A missing child index reports `INCOMPLETE` (`Missing signed child generation`).
        - In locked state (`refreshed == false`), require `child.rootCid == parentLock.resolved_cid` and `child.files_digest == parentLock.files_digest` (`FAIL`, `SUBPKG_DIGEST_MISMATCH` on mismatch).
        - Verify the child's embedded `chick-pkg-sig-v4` against the parent's declared `public_key`/`ipns` trust anchor (`FAIL`, `SUBPKG_KEY_MISMATCH` on mismatch) and verify non-rollback (`child.signed_at_epoch_ms >= parentLock.signed_at_epoch_ms`, else `FAIL`, `SUBPKG_ROLLBACK_DETECTED`).
        - Recurse into the child's own `subpackages[]`.
   - **Stage 2 (Installed bytes):**
     - For the parent and every verified child package in the graph, read and hash every installed file in scope according to `--mode full|non_bga|installed_only`, resolving child files under `<installRoot>/<parentDir>/<child.path>/` with `PathSafety.resolveContained` (no symlinks/junctions).
4. **Aggregate status and exit code:**
   - Overall `status` follows strict severity precedence across parent and all children: `FAIL` > `INCOMPLETE` > `DRIFT` > `PASS`.
   - `ok` is `true` and CLI exits `0` **only** when overall `status == "PASS"`; any other status sets `ok = false` and exits `1`.
   - Output JSON includes per-child verification entries (`subpackages[]` with `id`, `path`, `status`, `errorCode`, `driftFiles`, `missingFiles`, `tamperedFiles`).

## 6. Conformance matrix and future implementation gate

### 6.1 Conformance scenarios

| Scenario | Mode / Command | Expected outcome |
| --- | --- | --- |
| Valid parent + 1 dynamic child + 1 pinned child | `--cli sync --id p` (`locked`) | Exactly 1 Kubo IPNS lookup (parent only); child fetched directly by `resolved_cid`; child `files_digest` & `public_key`/`ipns` verified; exit `0`. |
| Parent with dynamic child updated on IPNS (newer `signed_at_epoch_ms`, matching signer) | `--cli sync --id p --refresh-subpackages` | Parent verified first; dynamic child IPNS re-queried; signer & monotonic `signed_at` verified; `refreshed = true`; fixed `cid` sibling stays locked; exit `0`. |
| Dynamic child signed by different key during `--refresh-subpackages` | `--cli sync --id p --refresh-subpackages` | Fail closed with `SUBPKG_KEY_MISMATCH`, exit `1`, zero local files or trust records modified. |
| Dynamic child with `signed_at_epoch_ms < parentLock.signed_at_epoch_ms` | `--cli sync --id p --refresh-subpackages` | Fail closed with `SUBPKG_ROLLBACK_DETECTED`, exit `1`, zero partial apply. |
| Child `files_digest` differs from `parentLock.files_digest` | `--cli sync --id p` (`locked`) | Fail closed with `SUBPKG_DIGEST_MISMATCH`, exit `1`, zero partial apply. |
| `chick-pkg.toml` `[[subpackages]]` omits or renames a `path` present in `chick-pkg-index.json` `subpackages[]` | `--cli sync --id p` | Fail closed with `SUBPKG_LOCK_MISMATCH`, exit `1`, before any child block fetch. |
| Unresolved child (`cid`, `ipns`, `public_key` all empty) | `--cli publish` or `--cli sync` | Publish refused (`Cannot publish unresolved subpackages`); sync fails closed with `SUBPKG_UNRESOLVED`, exit `1`. |
| Circular reference `A -> B -> A` (by `id`, `cid`, or `ipns`) | `--cli sync` or `--cli verify-offline` | Fail closed with `SUBPKG_CYCLE_DETECTED`, exit `1`. |
| Depth-5 nesting (`root -> c1 -> c2 -> c3 -> c4 -> c5`) | `--cli sync` or `--cli verify-offline` | Fail closed with `SUBPKG_MAX_DEPTH_EXCEEDED`, exit `1`. |
| Offline recursive check while another process holds `L0` (no `tx.journal`) | `--cli verify-offline --id p` | Completes without acquiring `L0` and without contacting Kubo; returns `PASS` (exit `0`) when parent and all locked children match on disk. |
| Conflicting CLI flags | `--cli sync --id p --refresh-subpackages --subpackages-mode locked` | Usage error, exit `2`, zero state changes. |

### 6.2 Future implementation verification gate

When Stage 2 runtime code is implemented in `v0.2+`, all changes MUST pass the standard local build, test, architecture, documentation, and packaging gate with zero warnings:

```bash
./gradlew --no-daemon check distZip --warning-mode all
```
