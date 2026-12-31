# Release Cutline & Roadmap (`v0.1.0` / `v0.1.x` / `v0.2+`)

> **Languages:** English (this page) · [한국어 (Korean)](release-cutline.ko.md)

This document is the single authoritative release cutline for `chick-pkg`. It defines what **MUST** land before tagging `v0.1.0`, what is deferred to `v0.1.x` and `v0.2+ (Stage 2)`, and how open pull requests (`#54`–`#68` and subsequent PRs) are triaged.

Normative schema and protocol contracts live in the [Open Specifications (`specs/`)](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/README.md).

---

## 1. Priority Principle

In every milestone decision, **functional, wire-format, trust, and file-schema freeze (Track A)** takes strict precedence over **non-functional optimizations** (performance tuning, `L0` lock granularity, RPC latency optimization, and additional UX polish in Track B) and **Stage 2 runtime engines** (Track C).

- Locking the public `v0.1.0` 2-file package layout (`chick-pkg.toml` + `chick-pkg-index.json`), signature contract, and Stage 2-compatible `schemaVersion = 1` schemas *before* tagging prevents post-release breaking wire changes.
- Non-functional improvements and Stage 2 runtime implementations MUST NOT delay or destabilize the `v0.1.0` functional freeze.

---

## 2. Track A — `v0.1.0` MVP Functional & 2-File Contract Freeze (Pre-Tag Required)

All items in Track A MUST be completed and verified before tagging `v0.1.0`.

### 2.1 Functional, Wire-Format & Schema Freeze (Pillars 1 & 2)

| Area | `v0.1.0` Freeze Requirement |
| --- | --- |
| **Pure 2-File Package Root** | Standard package root consists exclusively of `chick-pkg.toml` (`schema = 1`) and `chick-pkg-index.json` (`schemaVersion = 1`), with signature embedded in the index rather than split across a third root metadata file. |
| **Embedded `chick-pkg-sig-v4`** | Canonical signing payload upgraded to `chick-pkg-sig-v4`: covers both `files_digest` and `charts_digest`, removes the redundant `key_format` wire field, reserves an optional `expires_at_epoch_ms` slot, and aligns `verifySubpackageChain` with 2-tier key separation. |
| **Legacy Package Metadata Removal** | Remove legacy package metadata fallbacks (`chick-pkg.json` explicit manifest and unsigned plain-tree package metadata fallback) from the `v0.1.0` package contract. **`legacyUnattributed` v1 Kubo pin quarantine in `state.json` v2 MUST be preserved** (never auto-bound or auto-released). |
| **Limits & Streaming Delegation** | Deprecate fixed `Limits.DEFAULT` download/extraction byte caps and delegate payload streaming transfer limits to Kubo, retaining **only** the **16 MiB** remote metadata read cap (`chick-pkg.toml`, `chick-pkg-index.json`). |
| **TOML Extension Namespace** | Reserve `[x.*]` in `chick-pkg.toml` as the structured, forward-compatible vendor/author extension namespace under strict TOML v1.0 parsing. |

### 2.2 Stage 2 Forward-Compatible 2-File Schema Pre-Freeze

To guarantee `schemaVersion = 1` forward compatibility without breaking changes in `v0.2+`, the following Stage 2 schemas are frozen in [Spec 01](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/01-package-format-spec.md) and [Spec 04](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/04-sync-wal-and-state-spec.md) during Track A, while their runtime execution engines remain deferred to Track C:

1. **`[[subpackages]]` declaration vs. locked snapshot:**
   - `chick-pkg.toml` declares author intent (`id`, `path`, and either fixed `cid` or dynamic `ipns`/`public_key`).
   - `chick-pkg-index.json` defines the corresponding resolved/locked subpackage snapshot structure.
   - Automatic recursive remote download/sync runtime stays in Track C (`v0.2+`).
2. **`[sabun]` base-package binding & overlay rules schema:**
   - `chick-pkg.toml` `[sabun]` table (`org_md5` and base-package binding / overlay rule fields) and `chick-pkg-index.json` chart `org_md5` hints are frozen under `schemaVersion = 1`.
   - Automatic overlay merge and conflict resolution runtime stays in Track C (`v0.2+`).

### 2.3 Release Integrity & Distribution Gates

- **`verifyDistZip` contract enforcement (PR `#56` scope):** Enforce all 10/10 distribution ZIP contract checks (exact JAR set, pinned SHA-256 hashes, zero host `beatoraja` classes across all JARs, `tool.json` manifest & `"lib/*"` classpath, bundled docs, license notices, and reproducible archive invariants).
- **v1 → v2 upgrade & pin/source cleanup (PR `#60` scope):** Complete v1→v2 state migration hardening, orphan pin handling, and partial `sourceCid` cleanup without weakening `legacyUnattributed` quarantine.
- **Documentation & bundle verification:** Keep `verifyBundleDocs` passing with zero broken links and maintain English/Korean synchronization for release-critical documentation.

### 2.4 Verification & Frozen Invariant Gate

Before tagging `v0.1.0`, the repository MUST pass:

```bash
./gradlew --no-daemon check distZip --warning-mode all
```

with zero warnings and 100% compliance with all **7 Frozen Architectural Invariants**:

1. **Standalone Java 17 + JavaFX 17 Modena** — no Swing reversion; `--stdio` and `--cli` never load JavaFX.
2. **Zero host `beatoraja` class contracts** — process-isolated external tool (`tool.json` + NDJSON JSON-RPC 2.0); `verifyJarExcludesHostApi` passes.
3. **Pinned zero-transitive runtime dependencies** — exactly `chick-pkg.jar`, `gson-2.15.0.jar`, and `tomlj-2.2.0.jar` (verified by SHA-256 in `verifyDistZip`).
4. **2-tier TUF-lite key separation** — offline `publisher` keys never leave `<dataDir>/keys/` and are never exported to Kubo; only optional Tier 2 `package` IPNS pointer keys may be imported to Kubo under loopback or HTTPS+Bearer + peer-change confirmation gates.
5. **Lock hierarchy & read-only startup** — strict `L1 -> L0` lock ordering, zero Kubo RPC on GUI open, and read-only startup (no unconditional WAL auto-replay in `initialize` or GUI open).
6. **`legacyUnattributed` v1 pin quarantine & MFS CID guard** — v1 migrated pins remain quarantined and protected; MFS writes/removals always verify live CID via `files/stat`.
7. **Strict fail-closed codecs & package boundaries** — RFC 8259 strict JSON (`JsonCodec`), TOML v1.0 strict parsing (`TomlCodec` with `Keep.LAYOUT`), and acyclic internal package DAG (`verifyArchitectureBoundaries`).

---

## 3. Track B — `v0.1.x` Non-Functional & Operational Improvements (Deferred Post-`v0.1.0`)

The following improvements are explicitly deferred until **after** `v0.1.0` functional and wire-format freeze is tagged:

- **`L0` lock granularity & concurrency/throughput:** Fine-grained locking or reduced `L0` hold times during sync/download transfers (non-functional).
- **IPNS `resolveName` `nocache` & publish/resolve latency optimization:** Tuning IPNS resolution caching behavior and publish/resolve latency (non-functional).
- **`KeySyncBackend` (`drive.appdata` PKCE):** External cloud key-backup backend implemented outside `chickpkg.crypto` so offline crypto boundaries remain isolated.
- **JavaFX GUI inline drift remediation UX & additional localization:** Inline recovery actions for `DRIFT_*` states and further UI/localization polish.
- **Publisher key rotation chain & optional `expires_at` warnings:** Multi-generation publisher key rotation verification and client-side warnings using the `expires_at_epoch_ms` slot reserved in `chick-pkg-sig-v4`.

---

## 4. Track C — `v0.2+ (Stage 2)` Runtime Implementations (Deferred; Schemas Pre-Frozen in Track A)

The following runtime features are deferred to `v0.2+` while their 2-file schema contracts remain frozen at `schemaVersion = 1` in Track A:

- **`[[subpackages]]` automatic recursive remote sync runtime:** Recursive fetching, trust-chain evaluation, and synchronized installation of declared child packages.
- **`[sabun]` overlay merge & conflict resolution runtime:** Automated layering of diff/sabun packages onto base packages with conflict policies.
- **Local content-addressed storage (CAS) & hardlink deduplication:** Shared local object store and cross-package hardlink deduplication under `ipfs/`.

---

## 5. Open PR Backlog (`#54`–`#68`) Triage Rules

To prevent scope creep and merge conflicts across the open PR backlog (`#54`–`#68`):

1. **Track A PRs only before `v0.1.0` tag:** Select, rebase, and merge **only** PRs that directly deliver Track A deliverables (pure 2-file root + `chick-pkg-sig-v4` + Stage 2 schema pre-freeze + legacy metadata fallback removal + Kubo streaming limit cleanup + `verifyDistZip` 10/10 gate + v1→v2 upgrade/orphan-pin/partial `sourceCid` cleanup + doc/spec sync).
2. **Defer Track B & Track C PRs with milestone labels:** PRs targeting `L0` lock optimization, RPC/IPNS latency tuning, GUI inline drift UX, `KeySyncBackend`, or Stage 2 runtimes MUST be labeled for `v0.1.x` (Track B) or `v0.2+` (Track C) and held until after `v0.1.0` is tagged.
3. **Closed policy decisions stay closed:** Do not reopen rejected approaches (e.g., Swing reversion, lenient JSON fallback, unconditional startup WAL replay, auto-releasing `legacyUnattributed` pins, or premature Stage 2 recursive sync runtime).

---

## 6. Related References

- [Documentation Overview (`docs/README.md`)](README.md)
- [Package Format Reference (`docs/package-format.md`)](package-format.md)
- [Publishing & Signing Guide (`docs/publishing.md`)](publishing.md)
- [Host Protocol, State & CLI (`docs/protocol.md`)](protocol.md)
- [Normative Open Specifications (`specs/README.md`)](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/README.md)
- [Spec 01 — Package Format](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/01-package-format-spec.md)
- [Spec 04 — Sync, WAL & State](https://github.com/N-ISOGE/chick-pkg/tree/main/specs/04-sync-wal-and-state-spec.md)
