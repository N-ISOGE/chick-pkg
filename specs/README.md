# chick-pkg Open Specification Suite

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-00` (Suite Index) |
| Status | Normative contract freeze for `v0.1.0` |
| Schema/Protocol Versions | Host protocol `1` · `state.json` `schemaVersion` `2` (reads `1`) · `tx.journal` `schemaVersion` `3` (reads `2`) · `tool.json` `manifestVersion` `1` · `chick-pkg.toml` `schema` `1` · `chick-pkg-index.json` `schemaVersion` `1` · embedded signature payload `chick-pkg-sig-v4` |
| Reference Implementation | `chick-pkg` 0.1.0 (Java 17, `src/main/java/chickpkg/`) |

## 1. Purpose

`chick-pkg` distributes BMS chart packages over IPFS through a local Kubo node and integrates with a rhythm-game host as a process-isolated external tool. This suite turns the behavior of the reference implementation into normative, implementation-independent contracts so that third parties can interoperate without reading Java source:

- **Package producers** can build, sign, and publish packages that any conforming client installs identically.
- **Difficulty-table maintainers** can keep emitting legacy IPFS hints and know exactly how a conforming client resolves, verifies, and places them.
- **Host integrators** can drive the tool over a stable NDJSON JSON-RPC 2.0 contract without linking any `chick-pkg` class.
- **Alternative IPFS clients and tool authors** can reimplement the synchronizer, crash-recovery journal, persistent state, and Kubo pin/MFS ownership model and remain state-compatible with the reference implementation.

Where a specification and an implementation disagree, the disagreement is a defect in one of them and SHOULD be reported. The package, signature, state and protocol contracts frozen for `v0.1.0` (section 6) are authoritative: an implementation MUST NOT be released as `v0.1.0` while it deviates from them.

### 1.1 Architecture at a Glance

A package root has exactly two metadata files. Everything else in the root is payload.

```text
<package root>/
├── chick-pkg.toml          author-maintained metadata        (schema = 1)
├── chick-pkg-index.json    derived machine index             (schemaVersion = 1)
│     ├── toml, files[], charts[], sabun?, subpackages[]?
│     └── signature?        embedded chick-pkg-sig-v4 (mandatory for IPNS/DNSLink)
└── <payload files>         charts, audio, images, video, extras
```

There is no separate signature file and no alternative manifest. A subscriber verifies a release by reading the two metadata files only, and keeps the verified index (with its embedded signature) as one local document.

## 2. Specification Index

| ID | Document | Scope |
| --- | --- | --- |
| 01 | [Package Format](./01-package-format-spec.md) | The 2-file package root: `chick-pkg.toml` metadata, derived `chick-pkg-index.json`, reserved and retired root names, strict TOML 1.0.0 and unknown-key rejection, `[etc.*]` extensions, file categories, leaf-chart tracing, BGA classification, path and Unicode rules, chart completeness, transfer limits, the Kubo UnixFS import profile and CID grammar. |
| 02 | [Signing & Trust](./02-signing-and-trust-spec.md) | Ed25519 keys and 2-tier separation, the embedded `chick-pkg-sig-v4` signature, `files_digest` and `charts_digest`, canonical identity encodings, IPNS delegation and TOFU, rollback and equivocation rejection, snapshot versus subscription trust, subpackage and sabun chains, 2-stage publish, the v3 to v4 cut, offline self-verification. |
| 03 | [Host Protocol](./03-host-protocol-spec.md) | `tool.json` (`song.download`, `library.notify`, `chart.resolve`), process isolation, `--stdio` NDJSON JSON-RPC 2.0, four-step `download` order, read-only `chart.resolve`, error codes, legacy table IPFS hints, `--cli` (including `lookup`, `verify-offline` and the sanitized `diag-export`), `--gui`. |
| 04 | [Sync, WAL & State](./04-sync-wal-and-state-spec.md) | 3-way diff, indexed sync (`full_install` / `index_only`), 4-stage `tx.journal` (`apply` / `append`) and `PARTIAL_APPLY`, the lock hierarchy, `state.json` v2, `config.toml` (`source_kind`, `mode`, `[ui] locale`), per-subscription index and stat-cache artifacts, Kubo RPC transport, pin/MFS ownership, read-only reconciliation, diagnostic logging. |

Related non-normative documentation and translations:

- [Project README](../README.md) — overview, installation, and build.
- [Documentation index](../docs/README.md) — guides, architecture, and UML.
- [Release cutline](../docs/release-cutline.md) ([Korean](../docs/release-cutline.ko.md)) — what lands in `v0.1.0`, `v0.1.x` and `v0.2+`.
- [한국어 번역 스펙 인덱스 (Korean Specification Suite)](./ko/README.md) — 1:1 Korean translation of this suite.

## 3. Conformance Language

The key words `MUST`, `MUST NOT`, `REQUIRED`, `SHALL`, `SHALL NOT`, `SHOULD`, `SHOULD NOT`, `RECOMMENDED`, `MAY`, and `OPTIONAL` in this suite are to be interpreted as described in [RFC 2119](https://www.rfc-editor.org/rfc/rfc2119) and [RFC 8174](https://www.rfc-editor.org/rfc/rfc8174) when, and only when, they appear in all capitals.

### 3.1 Conformance Classes

| Class | Definition | Applicable specs |
| --- | --- | --- |
| **Producer** | Creates package directories, metadata, derived indexes, and signatures. | 01, 02 |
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

The following table lists selected versioned artifacts. Not every format carries a version: `config.toml` and the pending-chart outbox (`pending-added.jsonl`) are unversioned. Version validation is format-specific. The reference keystore writes `schema: 2`, reads `1` and `2`, fails closed on unpaired `schema: 2` secret files, and enforces strict `key_scope` validation on `schema: 2` records (see [Spec 02 §2.1](./02-signing-and-trust-spec.md#21-generation-storage-and-2-tier-key-separation)).

| Artifact | Field | Current | Accepted on read |
| --- | --- | --- | --- |
| Host protocol | `initialize.params.protocolVersion` | `1` | Exact integer `1` only (see [Spec 03 §2.4](./03-host-protocol-spec.md#24-initialize)) |
| `tool.json` | `manifestVersion`, `rpc.protocol` | `1`, `[1]` | — (written by the Tool, read by the Host) |
| `tool.json` | `capabilities["song.download"]`, `capabilities["library.notify"]`, `capabilities["chart.resolve"]` | `[1]`, `[1]`, `[1]` | — (a Host reads them from the manifest, not from `initialize`) |
| `chick-pkg.toml` | `schema` | `1` | `1` only (exact integer, [Spec 01 §2](./01-package-format-spec.md#2-author-metadata--chick-pkgtoml)) |
| `chick-pkg-index.json` | `schemaVersion` | `1` | `1` only (exact integer, [Spec 01 §6](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson)) |
| Embedded `signature` | `payload_version` | `chick-pkg-sig-v4` | `chick-pkg-sig-v4` only ([Spec 02 §3](./02-signing-and-trust-spec.md#3-embedded-signature-object)) |
| `state.json` | `schemaVersion` | `2` | `1`, `2` (absent is treated as `1`) |
| `tx.journal` | `schemaVersion` | `3` | `2`, `3` (MUST be present for recovery) |

### 4.2 Fail-Closed Version Gates

1. A persisted-document version field (`state.json` `schemaVersion`, `tx.journal` `schemaVersion`) MUST be validated as an **exact JSON integer** (lexical form `-?(0|[1-9][0-9]*)`, fitting a signed 64-bit integer) on the parsed JSON tree, before any domain deserialization. Strings (`"2"`), fractions (`2.0`), exponents (`2e0`), booleans, `null`, and overflowing values MUST be rejected. The same exact-integer rule applies to `chick-pkg.toml` `schema`, `chick-pkg-index.json` `schemaVersion` and the `initialize.protocolVersion` handshake.
2. A reader that encounters an unknown **future** version MUST refuse the artifact and MUST NOT modify, migrate, overwrite, or delete it, nor perform any filesystem mutation predicated on its contents.
3. A reader MAY accept older versions of **local state** and migrate them in memory; persisting a migration MUST preserve the prior file as specified by the owning spec (for example `state.json.v1.bak`). Package metadata and signatures are never migrated by a reader: a retired package format is refused ([Spec 02 §5.5](./02-signing-and-trust-spec.md#55-clean-v3-to-v4-cut)).
4. Version negotiation is SemVer-aware and fail-closed. Package documents and signatures MUST be refused when they carry an unsupported version **or an unrecognized field**. An implementation MUST NOT silently ignore a field that it does not understand, and the signed formats contain no speculative reserved slots.

### 4.3 Additive Evolution

1. For the host protocol, CLI output and local state, changes within a major version MUST be additive: new optional keys, new enum values in output-only positions, and new RPC methods. Existing key names, value types, and error-code meanings MUST NOT change. **Package documents are closed instead.** `chick-pkg.toml` outside `[etc.*]`, `chick-pkg-index.json` and its `signature` reject unknown keys, so a new field there requires a new schema or payload version.
2. Readers MUST ignore unknown keys in inbound JSON-RPC `params` and MUST preserve unknown top-level keys of persisted local documents on rewrite (`state.json` top-level keys; `config.toml` comments, layout, and unknown keys/tables). For `state.json`, unknown keys are preserved by key and decoded value: JSON formatting and numeric lexical representations are not preserved. Integer tokens fitting the signed 64-bit range are retained exactly; other numeric tokens are converted to finite doubles and may lose precision. Unknown keys inside `state.json` records follow [Spec 04 §3.2](./04-sync-wal-and-state-spec.md#32-loading-and-validation).
3. Unknown JSON-RPC methods MUST receive `-32601` (requests) or be ignored (notifications) and MUST NOT terminate the Tool.

## 5. External Dependency & Codec Isolation

The reference implementation guarantees the following; alternative implementations SHOULD provide equivalent properties.

1. **Zero host class contract.** The Tool's distributable JAR contains no host-application classes (no `bms/player/beatoraja/` entries, including multi-release `META-INF/versions/*/` paths), and the Host never loads Tool code into its own class loader. All integration is via process boundaries (see spec 03).
2. **Pinned runtime libraries.** The runtime classpath consists of exactly three JARs: `chick-pkg.jar`, `gson-2.15.0.jar`, and `tomlj-2.2.0.jar`. The two third-party JARs are verified against pinned SHA-256 digests at build time:
   - `gson-2.15.0.jar` — `96d3dd843dc2911de01cdabcd50064cb9e860353102a0a78c96fd833d396fc7d`
   - `tomlj-2.2.0.jar` — `e1fc98734f3b4285b4f87d1f1f473300c83791f2fb406feb86bca67e371896e7`
3. **Codec encapsulation.** All JSON parsing and serialization passes through a single strict codec (`chickpkg.json.JsonCodec`) and all TOML through a single codec (`chickpkg.toml.TomlCodec`). No other module references codec-library types; this is enforced by a build-time boundary check. Replacing a codec library therefore cannot change any wire or on-disk format defined in this suite.
4. **Strict JSON profile.** Every JSON document defined in this suite is RFC 8259 JSON parsed in strict mode with: duplicate object keys rejected, maximum nesting depth 64, non-finite numbers rejected, trailing content rejected, and integer tokens fitting a signed 64-bit integer preserved exactly (other numeric tokens are decoded as finite doubles). Serialization disables HTML escaping (`<`, `>`, `&`, `=`, `'` are emitted literally) and serializes `null` values explicitly.
5. **Strict TOML profile.** TOML documents are parsed as **TOML 1.0.0**. Constructs that exist only in TOML 1.1.0 (multiline inline tables, trailing commas in inline tables and the additional escape sequences) MUST be rejected. Any parse error MUST cause a fail-closed refusal without rewriting the file.

## 6. Release Train Cutline & Breaking-Change Gate

This section states which contracts are frozen by the `v0.1.0` tag. The [release cutline](../docs/release-cutline.md) holds the milestone plan.

### 6.1 Contracts Frozen at `v0.1.0`

| Contract | Frozen value | Owning spec |
| --- | --- | --- |
| Package root | Exactly two metadata files, `chick-pkg.toml` (`schema = 1`) and `chick-pkg-index.json` (`schemaVersion = 1`) | 01 |
| Reserved root names | `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json` and `chick-pkg.manifest.json` are retired and rejected | 01 |
| Signature | Embedded `chick-pkg-sig-v4` with the frozen frame order, mandatory `files_digest` and `charts_digest` | 02 |
| `key_format` | **Retained** as an opaque signed wire token (`pem-pkcs8-cleartext`), independent of how a private key is stored locally | 02 |
| Evolution | SemVer-aware and fail-closed on unsupported versions and unrecognized fields | 00, 02 |
| TOML extensions | `[etc.<namespace>]` is the only open namespace | 01 |
| Unicode | Raw UTF-8 wire paths are preserved without NFC rewriting; collisions are checked after NFC and lowercasing | 01 |
| Key separation | Offline `publisher` signing key and online `package` IPNS key are always different keys, also for children and sabun bases | 02 |
| CID profile | `cidProfile = "unixfs-v1-2025"` with the explicit `/api/v0/add` parameters | 01, 04 |
| Local state | `state.json` v2, `tx.journal` v3 (`apply` and `append`) | 04 |
| Lock hierarchy | `L1 (IPNS or WAL) -> L0 (DATA)`. `L1` is `<dataDir>/locks/ipns-<id>.lock` or `<dataDir>/locks/wal.lock`, which are never nested, and `L0` is `<dataDir>/chick-pkg.lock`. Network transfers run outside `L0` ([Spec 04 §2.6](./04-sync-wal-and-state-spec.md#26-data-locks-l1--l0)) | 04 |
| Host protocol | Protocol `1`, error codes, CLI result keys | 03 |
| Distribution | ZIP root `chick-pkg/`, extracted directly into `<beatoraja>/tools/` | 03 |

### 6.2 Breaking-Change Gate

After the `v0.1.0` tag, a change to any row above is breaking and MUST NOT ship in `v0.1.x`.

1. A new or changed signed field requires a new `payload_version`. A new or changed package-document field requires a new `schema` or `schemaVersion`.
2. An older reader refuses the newer document. It never guesses, ignores the difference or falls back to an older representation.
3. New optional host-protocol members, CLI result keys and local state fields remain additive (section 4.3).
4. Features that need more signed information are added as separate signed documents rather than by extending `chick-pkg-sig-v4` ([Spec 02 §8](./02-signing-and-trust-spec.md#8-deferred-trust-documents)).

### 6.3 Deferral Tracks

| Track | Content |
| --- | --- |
| `v0.1.x` | Operational improvements, such as finer-grained per-package concurrency below the frozen lock hierarchy, and the four standalone trust documents (key rotation, revocation, delegation records, identity statements). No change to the frozen wire formats. |
| `v0.2+` | Runtimes on top of the frozen schemas: recursive `[[subpackages]]` sync, `[sabun]` overlay application, local content-addressed storage. |
