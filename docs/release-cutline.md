# Release Cutline & Roadmap (`v0.1.0` / `v0.1.x` / `v0.2+`)

> **Languages:** English (this page) · [한국어 (Korean)](release-cutline.ko.md)

This document is the single authoritative release cutline for `chick-pkg`. It defines what **MUST** land before tagging `v0.1.0`, what is deferred to `v0.1.x` and `v0.2+ (Stage 2)`, and how open pull requests are triaged.

The normative schema and protocol contracts live in the [Open Specifications (`specs/`)](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/README.md). If this page and a specification disagree, the specification wins.

---

## 1. Priority Principle

In every milestone decision, the **functional, wire-format, trust and file-schema freeze (Track A)** takes precedence over **non-functional improvements** (Track B) and **Stage 2 runtimes** (Track C).

- The 2-file package layout, the signature contract and the Stage 2 schemas are locked *before* the tag, so that no breaking wire change is needed after it.
- Non-functional improvements and Stage 2 runtimes MUST NOT delay or destabilize the `v0.1.0` freeze.

---

## 2. Track A — `v0.1.0` Contract Freeze (Required Before the Tag)

All items in Track A MUST be completed and verified before tagging `v0.1.0`.

### 2.1 Package, Signature & Schema Freeze

| Area | `v0.1.0` freeze requirement |
| --- | --- |
| **Pure 2-file package root** | The root has exactly two metadata files: `chick-pkg.toml` (`schema = 1`) and `chick-pkg-index.json` (`schemaVersion = 1`). The signature is embedded in the index. |
| **Embedded `chick-pkg-sig-v4`** | The canonical payload covers `files_digest` **and** `charts_digest`, the package kind, the `[sabun]` base binding and every subpackage reference. Every frame is unconditional. A signature is mandatory for IPNS and DNSLink, and optional for a fixed CID. |
| **`key_format` is retained** | `key_format` stays a signed member. It is an opaque wire token (`pem-pkcs8-cleartext`) that is decoupled from how a private key is stored locally. |
| **Fail-closed evolution** | Versions are handled in a SemVer-aware way. An unsupported version or an unrecognized field is refused and never silently ignored. `chick-pkg-sig-v4` contains no speculative slots: no `ext.*`, no `expires_at` and no `rotation_*`. |
| **Retired metadata names** | `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json` and `chick-pkg.manifest.json` are rejected, both as payload and as remote root metadata. |
| **Clean v3 → v4 cut** | There is no conversion and no fallback. `inspect` and `sync` on a v3 package stop with republish guidance in English, Japanese or Korean. Installed files, subscriptions and pinned publishers are kept, and a republish with the same key continues as a normal update. |
| **Legacy difficulty tables** | Plain song directories without package metadata stay supported. See [Legacy Table IPFS Rules](legacy-table-ipfs.md). |
| **TOML extension namespace** | `[etc.<namespace>]` is the only open namespace. Every other unknown key is rejected with its exact key path. Parsing is strict TOML 1.0.0. |
| **Unicode policy** | Raw UTF-8 wire paths are preserved and never rewritten to NFC. Paths that collide after NFC and lowercasing are refused. Decomposed (NFD) combining marks produce a `scan-local` warning. |
| **Limits** | The fixed `Limits.DEFAULT` download and extraction caps are removed. The **16 MiB** metadata cap, stream length and SHA-256 verification, and the overflow and disk-space guards remain. |
| **CID profile** | `/api/v0/add` receives exactly nine explicit parameters, recorded as `cidProfile = "unixfs-v1-2025"`: `wrap-with-directory=true`, `cid-version=1`, `hash=sha2-256`, `raw-leaves=true`, `chunker=size-1048576`, `trickle=false`, `max-file-links=1024`, `max-directory-links=0`, `max-hamt-fanout=256`, matching upstream IPIP-0499 and Kubo 0.43.1 `ipfs config profile apply unixfs-v1-2025`. Any future parameter change requires a distinct `cidProfile`. |

### 2.2 Stage 2 Schemas, Frozen Without Their Runtimes

The following schemas are frozen in [Spec 01](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md) and [Spec 02](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/02-signing-and-trust-spec.md), so that `v0.2+` can add behavior without a new schema version.

1. **`[[subpackages]]`:** `id`, `path`, `required`, and either a fixed `cid` or the dynamic pair `publisher_key` + `ipns`. An optional `publisher_key_format` is `libp2p-key-cidv1` (default), `ed25519-raw-b64` or `multikey`. The two keys of the pair must be different keys. The index carries the same references in resolved form, and the parent signature covers them.
2. **`[sabun]`:** `org_md5`, `org_sha256`, the base binding (`base_id` with either `base_cid` or `base_ipns` + `base_publisher_key`, with an optional `base_publisher_key_format` of the same three formats) and `overlay_mode` (`add_only` or `override`). An empty table is rejected.
3. **`package_kind`:** `pack`, `sabun` or `collection`.

`v0.1.0` parses, validates and signs these fields. It does not install children or merge overlays.

### 2.3 Storage, Host & CLI Freeze

| Area | `v0.1.0` freeze requirement |
| --- | --- |
| **`state.json` v2** | Per-file `sourceCid`, `lastSignerIpnsId` and `lastPublishedIpnsId`, unknown-key preservation in package, publication and peer records (file entries carry explicit additive fields only, with no `extraFields` map), and a retained ownership record with a warning whenever a pin cannot be released safely. The **`legacyUnattributed` v1 pin quarantine is preserved**: never auto-attributed and never auto-released. |
| **`tx.journal` v3** | Kinds `apply` and `append`. Both require `packageName` and both pass through `BACKUP_OLD`. |
| **Lock hierarchy** | `L1 (IPNS or WAL) -> L0 (DATA)`. The permanent lock `<dataDir>/locks/wal.lock` covers a whole sync or download, so network transfers run outside `L0` (`chick-pkg.lock`), which is held only for short commits. Taking an `L1` lock while holding `L0` throws `IllegalStateException`, and the IPNS and WAL locks are never nested. |
| **Stored generation** | `indexes/<id>.json` holds the embedded signature. The local `signatures/` directory is retired. |
| **Kubo pin queries** | Explicit pins only, by `type=recursive` and then `type=direct`, for every caller including `ipfs.pinControl` `list`. The `installed_only` HAMT/GC limitation is documented. |
| **Operator guardrails** | `legacyUnattributed` is warn-only. `DRIFT_MFS` has two remedies, Keep and Detach (`mfs-detach`). One active node is tracked, and a peer change arms `keyExportPendingPeerId`. |
| **Reconcile** | Read-only for files, pins, MFS, key profiles and records. A concurrent change is reported as `RECHECK`. |
| **Host protocol 1** | `params` must be an object, `protocolVersion` is compared exactly, `download/progress` sends no `message` during a normal transfer, and `chart.resolve` matches `org_sha256` parents. |
| **CLI** | `--help` returns JSON, `status` and `inspect` report `resolvedCid`, and `config-get` / `config-set` round-trip `[ui] locale`. |
| **Diagnostic export** | `--cli diag-export [--out <path>]` is local and read-only, with zero mutation and zero upload. It contains version, OS and policy, a reconcile summary, the presence and stage of `tx.journal`, and a bounded `debug.log` tail that is sanitized again. It never contains keys, raw `config.toml`, `state.json` or `tx.journal`, auth headers, tokens, environment variable values or remote response bodies. |

### 2.4 Release Integrity & Distribution Gates

- **`verifyDistZip`:** the ZIP root is **`chick-pkg/`** and extracts directly into `<beatoraja>/tools/`. The gate checks the exact set of 3 JARs with pinned SHA-256, zero host classes (including `META-INF/versions/*`), the parsed `tool.json`, the bundled documents and licenses, and reproducibility.
- **State migration:** v1 → v2 migration, orphan pins and `sourceCid` fallback are completed without weakening the `legacyUnattributed` quarantine.
- **Documentation:** `verifyBundleDocs` passes with zero broken links, and the English and Korean versions of this page stay identical in content.

### 2.5 Verification Gate & Frozen Invariants

Before tagging `v0.1.0`, the repository MUST pass the following command with zero warnings.

```bash
./gradlew --no-daemon check distZip --warning-mode all
```

It MUST also comply with all **7 frozen architectural invariants**:

1. **Standalone Java 17 + JavaFX 17 Modena.** No return to Swing. `--stdio` and `--cli` never load JavaFX, and presentation models import no `javafx.*`.
2. **Zero host class contracts.** The tool is a separate process (`tool.json` + NDJSON JSON-RPC 2.0), and `verifyJarExcludesHostApi` passes.
3. **Pinned runtime dependencies.** Exactly `chick-pkg.jar`, `gson-2.15.0.jar` and `tomlj-2.2.0.jar`.
4. **2-tier key separation.** Offline `publisher` keys are never exported to Kubo. Only optional `package` IPNS keys may be imported, over loopback or HTTPS + Bearer and behind the peer confirmation gate. An encrypted recovery code is the only export format of a publisher key.
5. **Lock hierarchy & read-only startup.** Strict `L1 (IPNS or WAL) -> L0 (DATA)` order with `<dataDir>/locks/wal.lock`, zero Kubo RPC when the GUI opens, and no automatic WAL replay on `initialize` or GUI open.
6. **Pin quarantine & MFS CID guard.** `legacyUnattributed` pins stay protected, and every MFS write or removal verifies the live CID with `files/stat`.
7. **Strict fail-closed codecs & package boundaries.** RFC 8259 JSON, TOML 1.0.0 with layout preservation, and an acyclic internal package graph (`verifyArchitectureBoundaries`).

---

## 3. Track B — `v0.1.x` Improvements (After `v0.1.0`)

No item of this track changes a frozen wire format.

### 3.1 Trust & Key Operations

- **Four standalone trust documents.** Key rotation, revocation, delegation records and identity statements are added as four **orthogonal, separately signed documents**. Each is bound to a `package_id`, and their precedence is deterministic. They never extend `chick-pkg-sig-v4`.
- **One active package key with revoked history.** A package has at most one active online `package` IPNS key at a time. Replaced keys are kept as a revoked history, so that an old pointer can be recognized and refused. Section 5.3 defines the rotation procedure.
- **Offline publisher key recovery.** Guided recovery of an offline `publisher` key from an encrypted `chickpkg-key-v1:` recovery code or an offline backup. The plaintext key never leaves the local machine.
- **Cloud key backup (`KeySyncBackend`, OAuth).** An optional backend for encrypted key backups, implemented outside `chickpkg.crypto`. Its stages have the fixed priority **1A → 1B-P → 1B-S**, and a later stage does not start before the earlier one is complete. The scope of each stage is specified before its implementation starts.
  1. **1A — Encrypted vault with an optional passphrase.** Keys are encrypted locally and only the encrypted vault is stored in the cloud.
  2. **1B-P — Hosted IPNS.** A hosted service publishes the IPNS pointer.
  3. **1B-S — Hosted Signing.** Deferred. It needs its own, separate threat model before any design or implementation.

### 3.2 Non-Functional Improvements

- **Finer-grained concurrency:** per-package locks, so that transfers of different packages can run in parallel. The frozen direction `L1 (IPNS or WAL) -> L0 (DATA)` does not change.
- **IPNS latency:** tuning of resolution caching and of publish and resolve latency.
- **GUI subscription actions:** **Inspect** and **Offline Verify** buttons. In `v0.1.0` both functions are available through `--cli inspect` and `--cli verify-offline`.
- **GUI:** inline recovery actions for `DRIFT_*` states (for `DRIFT_MFS` only Keep and Detach) and further UI and translation polish.

---

## 4. Track C — `v0.2+ (Stage 2)` Runtimes

### 4.1 Package Runtimes & Storage

The `[[subpackages]]` and `[sabun]` schemas are already frozen in Track A.

- **`[[subpackages]]` runtime:** recursive fetch, trust-chain evaluation and synchronized installation of declared children.
- **`[sabun]` overlay runtime:** layering of a diff package onto its base under `overlay_mode`, with conflict resolution.
- **Local content-addressed storage:** a shared local object store and hardlink deduplication across packages.
- **Clean managed-files action:** removes the managed local files of a subscription while preserving the subscription and its index state.
- **Kubo pre-buffering option:** an optional setting that fetches content into Kubo before it is needed.

### 4.2 Trust & Safety

These items do not extend `chick-pkg-sig-v4`.

- **Trust/Block bundle expiry and freeze defense:** Trust and Block bundles expire, so that a withheld update (freeze attack) can be detected.
- **`compromised` trust state:** blocks new syncs while preserving already-installed local files on disk with a warning badge (see section 5.2).
- **VirusTotal (VT) lookup:** the default behavior is to warn and ask for confirmation.

---

## 5. Post-v0.1.0 Design Addendum (Non-Normative)

The following two post-`v0.1.0` design studies (5.1 and 5.2) and the finalized `v0.1.x` rotation procedure (5.3) are recorded for roadmap continuity. None of them changes any `v0.1.0` wire format, signature payload (`chick-pkg-sig-v4`), storage schema, or host protocol contract (**zero `v0.1.0` wire impact**).

### 5.1 Offline `publisher` Key Compromise & Loss Recovery

- **Kill-switch only (`chick-pkg-revocation-v1`):** The planned revocation document acts strictly as an orthogonal, standalone signed kill-switch bound to `package_id` (no replacement key is carried inside revocation, and `chick-pkg-sig-v4` is untouched).
- **Phased recovery path:**
  1. **`v0.1.x` — Model 1 (Fail-closed + explicit re-pinning UX):** On revocation or key loss, clients fail closed while preserving installed files and guide the user through explicit out-of-band verification and re-pinning to the publisher's new offline key.
  2. **`v0.2+` — Model 2 (`recovery_pubkeys[]` quorum) / Model 3 (Community attestation):** Optional threshold recovery via pre-registered offline recovery keys or independent community attestations, introduced without altering `chick-pkg-sig-v4`.

### 5.2 External Trust/Block Attestation Lifecycle

- **Expiry & read-only grace:** External Trust/Block attestation bundles carry an expiry timestamp; once expired, status degrades to `UNKNOWN`, with a **7-day read-only `Trust` grace window** for already-trusted entries while blocking silent trust extensions.
- **`reason = "compromised"` handling:** Blocks new syncs for the affected publisher/package while preserving already-installed local files on disk and displaying a clear warning badge.
- **Anti-freeze & anti-rollback envelope:** Standalone attestation bundles require explicit `schema`, `issuer_pubkey`, a strictly monotonic `seq`, and a bounded `max_ttl` to detect freeze and rollback attacks.
- **Local override auto-invalidation:** Any user-configured local override is automatically invalidated whenever a verified bundle reports `reason = "compromised"` or advances to a higher `seq`.

### 5.3 `package` Key Rotation: 4-Step Procedure (`v0.1.x`)

This procedure replaces the online `package` IPNS key of one package. The offline `publisher` key does not change, so subscribers keep their pinned publisher. Loss or compromise of the `publisher` key itself is covered by section 5.1.

**Key hierarchy.** `publisher (1) -> package id (N) -> active package key (<= 1) + revoked history`. One publisher key signs for any number of package IDs. Each package ID has at most one active `package` key. Its replaced keys stay in a local `KeyLifecycleStore` as revoked history and are never activated again.

1. **Generate an unbound key.** Create a new `package` key without a `bound_package_id`. The current key stays active.
2. **Sign the revocation offline.** The offline `publisher` key signs a standalone `chick-pkg-revoke-v1` document that names the revoked pointer and carries `package_id`, `reason = "rotated"` and `replacement_ipns` (the `k51...` of the new key). The old `package` key never signs it.
3. **Swap atomically on the local machine.** In one local commit, move the old key to the revoked history and bind the new key to the package ID. After an interruption, either the old key or the new key is active, never both and never neither.
4. **Re-sign, re-publish and distribute.** Sign the package again with the `publisher` key and the new `delegated_ipns`, publish it under the new pointer, and distribute the revocation document together with the new address.

`replacement_ipns` names only a new online pointer. It never introduces a new signing key, which is why it does not conflict with the kill-switch rule of section 5.1. A client follows it only when the document verifies under the publisher that is already pinned for that `package_id`, and the release at the new pointer must still pass every normal signature, delegation and rollback check.

### 5.4 Key Lifecycle & Attestation Document Taxonomy (Non-Normative Summary)

The four orthogonal document kinds below have distinct target keys, signers and failure modes; none of the post-`v0.1.0` documents modifies `chick-pkg-sig-v4`:

| Document Kind | Milestone | Role | Target Key | Signer | `replacement_ipns` | Consumer Behavior |
|---|---|---|---|---|---|---|
| `chick-pkg-sig-v4` | `v0.1.0` (frozen) | Package release signature (embedded in `chick-pkg-index.json`) | Content digests (`files_digest`, `charts_digest`) + `delegated_ipns` | Offline `publisher` key | No (`delegated_ipns` is current active pointer) | Online & `verifyOffline` integrity, delegation, rollback checks |
| `chick-pkg-revocation-v1` | Post-`v0.1.0` (§5.1) | Offline `publisher` root key compromise/loss kill-switch | Offline `publisher` key itself | Offline `publisher` key *(or `v0.2+` recovery quorum)* | **Forbidden** (root trust broken; no automatic key replacement) | Fail-closed (block new syncs, preserve installed files) + explicit out-of-band re-pinning UX |
| `chick-pkg-revoke-v1` | `v0.1.x` (§5.3) | Planned online `package` pointer key rotation | Online `package` IPNS pointer key for one `package_id` | Living offline `publisher` key *(never old `package` key)* | **Included** (new online pointer `k51...` only) | Follow new pointer only when verified under pinned `publisher`, then run full signature/delegation/rollback checks |
| External Trust/Block attestation bundle | `v0.1.x` / `v0.2+` (§5.2) | Third-party/community trust, block or compromise attestation | Publisher or package trust state | External `issuer_pubkey` | No (`schema`, monotonic `seq`, `max_ttl`, expiry) | Degrade to `UNKNOWN` on expiry (7-day read-only `Trust` grace); `reason="compromised"` blocks new syncs, preserves local files with badge, auto-invalidates local overrides |

---

## 6. Open Pull Request Triage

1. **Before the `v0.1.0` tag, merge Track A only.** Select and rebase only pull requests that deliver an item of section 2.
2. **Label and hold the rest.** A pull request for Track B is labeled `v0.1.x` and one for Track C is labeled `v0.2+`. Both wait until `v0.1.0` is tagged.
3. **Closed decisions stay closed.** Do not reopen a return to Swing, lenient JSON, automatic WAL replay at startup, automatic release of `legacyUnattributed` pins, reading or converting v3 packages, NFC rewriting of paths, or an early Stage 2 runtime.

---

## 7. Related References

- [Documentation Overview](README.md)
- [Package Format Reference](package-format.md)
- [Publishing & Signing Guide](publishing.md)
- [Host Protocol, State & CLI](protocol.md)
- [Normative Open Specifications](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/README.md)
- [Spec 01 — Package Format](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md)
- [Spec 02 — Signing & Trust](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/02-signing-and-trust-spec.md)
- [Spec 03 — Host Protocol](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/03-host-protocol-spec.md)
- [Spec 04 — Sync, WAL & State](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/04-sync-wal-and-state-spec.md)
