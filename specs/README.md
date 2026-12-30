# chick-pkg Open Specification Suite

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-00` (Suite Index) |
| Status | Draft / Implemented in v0.1.0 |
| Schema/Protocol Versions | Host protocol `1` · `state.json` `schemaVersion` `2` (reads `1`) · `tx.journal` `schemaVersion` `3` (reads `2`) · `tool.json` `manifestVersion` `1` · `chick-pkg-index.json` `schemaVersion` `1` · `chick-pkg-sig.json` `schema` `1` |
| Reference Implementation | `chick-pkg` 0.1.0 (Java 17, `src/main/java/chickpkg/`) |

## 1. Purpose

`chick-pkg` distributes BMS chart packages over IPFS through a local Kubo node and integrates with a rhythm-game host as a process-isolated external tool. This suite turns the behavior of the reference implementation into normative, implementation-independent contracts so that third parties can interoperate without reading Java source:

- **Package producers** can build, sign, and publish packages that any conforming client installs identically.
- **Difficulty-table maintainers** can keep emitting legacy IPFS hints and know exactly how a conforming client resolves, verifies, and places them.
- **Host integrators** can drive the tool over a stable NDJSON JSON-RPC 2.0 contract without linking any `chick-pkg` class.
- **Alternative IPFS clients and tool authors** can reimplement the synchronizer, crash-recovery journal, persistent state, and Kubo pin/MFS ownership model and remain state-compatible with the reference implementation.

Where a specification and the reference implementation disagree, the disagreement is a defect in one of them and SHOULD be reported; until resolved, the behavior of the latest tagged reference implementation is authoritative.

## 2. Specification Index

| ID | Document | Scope |
| --- | --- | --- |
| 01 | [Package Format](./01-package-format-spec.md) | `chick-pkg.toml` metadata, derived `chick-pkg-index.json` index, `chick-pkg.json` manifest, file categories, leaf-chart tracing, BGA classification, reserved metadata names, path rules, limits. |
| 02 | [Signing & Trust](./02-signing-and-trust-spec.md) | Ed25519 keys and scopes, `chick-pkg-sig.json` envelope, files digest, IPNS identity binding, rollback and signer-change rejection, snapshot versus subscription trust, offline self-verification. |
| 03 | [Host Protocol](./03-host-protocol-spec.md) | `tool.json` (`song.download`, `library.notify`, `chart.resolve`), process isolation, `--stdio` NDJSON JSON-RPC 2.0, four-step `download` order, read-only `chart.resolve`, error codes, legacy table IPFS hints, `--cli` (including `lookup` and `verify-offline`), `--gui`. |
| 04 | [Sync, WAL & State](./04-sync-wal-and-state-spec.md) | 3-way diff, indexed sync (`full_install` / `index_only`), 4-stage `tx.journal` and `PARTIAL_APPLY`, `state.json` v2, `config.toml` (`source_kind`, `mode`), per-subscription index, signature and stat-cache artifacts, Kubo RPC transport, pin/MFS ownership, reconciliation, diagnostic logging. |

Related non-normative documentation:

- [Project README](../README.md) — overview, installation, and build.
- [Documentation index](../docs/README.md) — guides, architecture, and UML.

## 3. Conformance Language

The key words `MUST`, `MUST NOT`, `REQUIRED`, `SHALL`, `SHALL NOT`, `SHOULD`, `SHOULD NOT`, `RECOMMENDED`, `MAY`, and `OPTIONAL` in this suite are to be interpreted as described in [RFC 2119](https://www.rfc-editor.org/rfc/rfc2119) and [RFC 8174](https://www.rfc-editor.org/rfc/rfc8174) when, and only when, they appear in all capitals.

### 3.1 Conformance Classes

| Class | Definition | Applicable specs |
| --- | --- | --- |
| **Producer** | Creates package directories, metadata, manifests, and signatures. | 01, 02 |
| **Client** | Resolves, verifies, installs, updates, and removes packages; owns local state. | 01, 02, 04 |
| **Tool** | A Client that exposes the host protocol (`--stdio`) and launch modes (`--cli`, `--gui`). | 03 (+ Client) |
| **Host** | Spawns a Tool and speaks the host protocol. | 03 |

A component conforms to a class if it satisfies every `MUST`/`MUST NOT` requirement of the specs listed for that class. `SHOULD` requirements MAY be deviated from only with a documented reason. Sections marked *informative* or *Implementation note* are non-normative.

### 3.2 Conformance Levels

- **Level 1 — Interoperable:** all `MUST` requirements of the applicable specs.
- **Level 2 — Recommended:** Level 1 plus all `SHOULD` requirements.
- **Level 3 — Reference-equivalent:** Level 2 plus every constant, timeout, and limit stated in the specs (byte caps, retry schedules, batch sizes, deadlines).

## 4. Versioning Policy

### 4.1 Version Identifiers

The following table lists selected versioned artifacts. Not every format carries a version: `config.toml` and the pending-chart outbox (`pending-added.jsonl`) are unversioned. Version validation is format-specific. The reference keystore writes `schema: 2`, validates `schema == 2` and key descriptors (`key_id`, `key_algo`, `key_format`, `key_scope`) on load, and accepts legacy `schema: 1` or absent-schema records only as fallback (see [Spec 02 §2.1](./02-signing-and-trust-spec.md#21-generation-storage-and-2-tier-key-separation)).

| Artifact | Field | Current | Accepted on read |
| --- | --- | --- | --- |
| Host protocol | `initialize.params.protocolVersion` | `1` | Hosts MUST send integer `1`; the reference daemon treats an absent or non-integral value as unspecified and compares the low 32 bits of a parsed signed 64-bit integer against `1` (see [Spec 03 §2.4](./03-host-protocol-spec.md#24-initialize)) |
| `tool.json` | `manifestVersion`, `rpc.protocol` | `1`, `[1]` | — (written by the Tool, read by the Host) |
| `tool.json` | `capabilities["song.download"]`, `capabilities["library.notify"]`, `capabilities["chart.resolve"]` | `[1]`, `[1]`, `[1]` | — (a Host reads them from the manifest, not from `initialize`) |
| `chick-pkg-index.json` | `schemaVersion` | `1` | `1` only (exact integer, [Spec 01 §6](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson)) |
| `chick-pkg-sig.json` | `schema` | `1` | `1` only ([Spec 02 §3](./02-signing-and-trust-spec.md#3-signature-envelope--chick-pkg-sigjson)) |
| `keys/<keyId>.json` / `.meta.json` | `schema` | `2` | `2` (validated with key descriptors); legacy `1` or absent-schema single-file records accepted only as fallback ([Spec 02 §2.1](./02-signing-and-trust-spec.md#21-generation-storage-and-2-tier-key-separation)) |
| `state.json` | `schemaVersion` | `2` | `1`, `2` (absent is treated as `1`) |
| `tx.journal` | `schemaVersion` | `3` | `2`, `3` (MUST be present for recovery) |

### 4.2 Fail-Closed Version Gates

1. A persisted-document version field (`state.json` `schemaVersion`, `tx.journal` `schemaVersion`) MUST be validated as an **exact JSON integer** (lexical form `-?(0|[1-9][0-9]*)`, fitting a signed 64-bit integer) on the parsed JSON tree, before any domain deserialization. Strings (`"2"`), fractions (`2.0`), exponents (`2e0`), booleans, `null`, and overflowing values MUST be rejected. This exact-integer gate does not apply to the `initialize.protocolVersion` handshake, whose weaker reference behavior is described in [Spec 03 §2.4](./03-host-protocol-spec.md#24-initialize).
2. A reader that encounters an unknown **future** version MUST refuse the artifact and MUST NOT modify, migrate, overwrite, or delete it, nor perform any filesystem mutation predicated on its contents.
3. A reader MAY accept older versions and migrate them in memory; persisting a migration MUST preserve the prior file as specified by the owning spec (for example `state.json.v1.bak`).

### 4.3 Additive Evolution

1. Within a major version, changes MUST be additive: new optional keys, new enum values in output-only positions, and new RPC methods. Existing key names, value types, and error-code meanings MUST NOT change.
2. Readers MUST ignore unknown keys in inbound JSON-RPC `params` and MUST preserve unknown top-level keys of persisted documents on rewrite (`state.json` top-level keys; `config.toml` comments, layout, and unknown keys/tables). For `state.json`, unknown top-level keys are preserved by key and decoded value: JSON formatting and numeric lexical representations are not preserved. Integer tokens fitting the signed 64-bit range are retained exactly; other numeric tokens are converted to finite doubles and may lose precision.
3. Unknown JSON-RPC methods MUST receive `-32601` (requests) or be ignored (notifications) and MUST NOT terminate the Tool.

## 5. External Dependency & Codec Isolation

The reference implementation guarantees the following; alternative implementations SHOULD provide equivalent properties.

1. **Zero host class contract.** The Tool's distributable JAR contains no host-application classes (no `bms/player/beatoraja/` entries, including multi-release `META-INF/versions/*/` paths), and the Host never loads Tool code into its own class loader. All integration is via process boundaries (see spec 03).
2. **Pinned runtime libraries.** The runtime classpath consists of exactly three JARs: `chick-pkg.jar`, `gson-2.15.0.jar`, and `tomlj-2.2.0.jar`. The two third-party JARs are verified against pinned SHA-256 digests at build time:
   - `gson-2.15.0.jar` — `96d3dd843dc2911de01cdabcd50064cb9e860353102a0a78c96fd833d396fc7d`
   - `tomlj-2.2.0.jar` — `e1fc98734f3b4285b4f87d1f1f473300c83791f2fb406feb86bca67e371896e7`
3. **Codec encapsulation and 8-layer acyclic DAG.** All JSON parsing and serialization passes through a single strict codec (`chickpkg.json.JsonCodec`) and all TOML through a single codec (`chickpkg.toml.TomlCodec`). No other module references codec-library types. Beyond codec isolation, `verifyArchitectureBoundaries` enforces an **8-layer acyclic package DAG** (`leaf (util, json, toml) <- ipfs <- crypto <- pkg <- {rpc, ui} <- Main`): leaf packages cannot import other `chickpkg.*` packages or `javafx.*`/`java.net.http.*`; `ipfs` may import only `json` and `util`; `crypto` cannot import `pkg`, `ui`, `rpc`, `Main`, `KuboClient`, `javafx.*`, or `java.net.http.*`; `pkg` cannot import `ui`, `rpc`, `Main`, `javafx.*`, or `java.net.http.*`; `rpc` cannot import `ui`, `crypto`, `Main`, `javafx.*`, or `java.net.http.*`; `ui` cannot import `rpc`, `Main`, or `java.net.http.*`; `Main` cannot import `javafx.*` directly; and the six `pureUi` helper and presentation-model classes (`PanelText.java`, `PackageTreeRow.java`, `GuiHelpers.java`, `PublishFlowModel.java`, `SyncFlowModel.java`, `LocaleResolver.java`) cannot import `javafx.*` so they remain unit-testable without starting the JavaFX toolkit. Replacing a codec library therefore cannot change any wire or on-disk format defined in this suite.
4. **Strict JSON profile.** Every JSON document defined in this suite is RFC 8259 JSON parsed in strict mode with: duplicate object keys rejected, maximum nesting depth 64, non-finite numbers rejected, trailing content rejected, and integer tokens fitting a signed 64-bit integer preserved exactly (other numeric tokens are decoded as finite doubles). Serialization disables HTML escaping (`<`, `>`, `&`, `=`, `'` are emitted literally) and serializes `null` values explicitly.
5. **Strict TOML profile.** TOML documents are parsed as TOML v1.0; any parse error MUST cause a fail-closed refusal without rewriting the file.
