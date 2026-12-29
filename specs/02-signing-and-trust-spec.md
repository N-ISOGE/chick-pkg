# Signing and Trust

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-02` |
| Status | Draft / Implemented in v0.1.0 |
| Schema Versions | `chick-pkg-sig.json` `schema = 1` (`SIG_SCHEMA = 1`) · signing payload v2 · generated key record `schema = 1` |
| Reference Implementation | chick-pkg v0.1.0 (Java 17), [ChickPkgKeyStore](../src/main/java/chickpkg/crypto/ChickPkgKeyStore.java), [PackageSigner](../src/main/java/chickpkg/crypto/PackageSigner.java), [ChickPkgIndex](../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PackageIndexStore](../src/main/java/chickpkg/pkg/PackageIndexStore.java), [PackagePublisher](../src/main/java/chickpkg/pkg/PackagePublisher.java), [PackageService](../src/main/java/chickpkg/pkg/PackageService.java), [ChartDownloadService](../src/main/java/chickpkg/pkg/ChartDownloadService.java), [KuboClient](../src/main/java/chickpkg/ipfs/KuboClient.java) |

## 1. Scope and threat model

The uppercase keywords MUST, MUST NOT, SHOULD, SHOULD NOT and MAY have the RFC 2119 meanings defined in the [suite index](./README.md). This specification defines the bytes a Producer signs, the evidence a Client verifies and the conditions for sending a private key to Kubo.

A valid signature binds a package ID, version, key descriptors, signer identity, file index digest, timestamp and subpackage declarations to an Ed25519 key. The [Package Format](./01-package-format-spec.md) defines the index. TOML bytes enter the digest as a file. For a derived `chick-pkg-index.json` ([Package Format section 6](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson)), the signature authenticates the `toml` and `files` descriptors through the reconstructed digest and does not cover the `charts` lookup, which is cross-checked against those descriptors. For an explicit JSON index, the signature covers the selected fields below. It does not independently authenticate the JSON serialization, display name, `subscription`, `charts` or unlisted files.

Clients MUST distinguish signature validity from trust in the signer. A first signature without an external key establishes trust on first use (TOFU). It cannot establish who controls that key. Continuity depends on retaining the corresponding local state. A signature supplies neither confidentiality nor proof of availability, wall-clock accuracy or publication to IPNS.

An unsigned legacy plain tree has **no verified package signer**. The same applies to unsigned TOML or JSON accepted without a trust anchor. File hashes and requested chart matches alone MUST NOT be treated as publisher authentication. Clients MUST NOT fall back to unsigned processing after a signature verification failure.

## 2. Cryptographic identity

### 2.1 Generation, storage and scope

A Producer MUST generate an Ed25519 key pair. The reference takes the last 32 bytes of the generated X.509 public-key encoding as the raw public key `P`. For verification it constructs the X.509 encoding by prefixing `P` with hexadecimal `30 2a 30 05 06 03 2b 65 70 03 21 00`. Public keys and signatures use standard basic Base64, with padding on output and no line wrapping.

The reference stores UTF-8 JSON in `<dataDir>/keys/<name>.json`. Trim the name and require a full match of `[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}`. The name `self`, in any letter case, is reserved because Kubo uses it for the node's own identity. It MUST be rejected at generation, load, signing and import. Apply the package path containment and link checks to the key directory and entry. Generation MUST hold the data lock and MUST NOT replace an existing entry. The reference creates a new temporary file, requests owner-only read/write permissions where POSIX permissions are supported, forces the data and moves it without replacement.

| Generated member | Value |
| --- | --- |
| `schema`, `name` | Integer `1` and the validated key name. |
| `key_algo`, `key_format` | `"ed25519"` and `"pem-pkcs8-cleartext"`. |
| `key_scope` | `"publisher"` by default, or `"package"`. |
| `public_key`, `ipns_id` | Base64 of `P` and the identity from section 2.2. |
| `private_key_pkcs8` | Base64 of unencrypted PKCS#8 DER. This field MUST stay out of public records and envelopes. |
| `created_at_epoch_ms` | Creation time in milliseconds since the Unix epoch. |
| `bound_package_id` | Optional. Present only on a `package` key after its first signature or publication (section 6.4). It matches `[a-z0-9][a-z0-9-]{0,63}`. |

On load, the reference obtains the name from the lookup, accepts legacy `algorithm` as fallback for `key_algo`, defaults the algorithm and format as above, and defaults a missing creation time to zero. It rejects unsupported algorithms and requires `public_key`, `private_key_pkcs8` and `ipns_id`. Loading performs a **key-pair consistency check** (`verifyKeyPair`) and rejects the entry with `Ed25519 key pair mismatch` unless all of the following hold: the format is `pem-pkcs8-cleartext`, the `k51...` CIDv1 recomputed from the decoded public key (section 2.2) exactly equals the stored `ipns_id`, and a signature that the private key produces over a fixed probe message verifies under the stored public key. The same check MUST run before every signature is created, before a private key is exported to Kubo and when a key is bound to a package.

The loader requires `key_scope`. A missing, blank or unrecognized value is rejected with `Invalid keystore key_scope`. It trims and lowercases the value and accepts `publisher` or `package`. A present `bound_package_id` MUST be a string, MUST match the package ID regex and is accepted only on a `package` key. Anything else is rejected with `Invalid bound_package_id`. Signing decodes the private DER and uses an Ed25519 PKCS#8 key factory.

A `publisher` key signs any number of packages. A `package` key serves exactly one package: the first signature or publication under that key records the package ID in `bound_package_id` (section 6.4), and every later use with a different `id` MUST fail with `Key already bound to <id>`. An omitted TOML `key_scope` inherits the chosen key's scope. Signing MUST fail if an explicit scope differs.

### 2.2 IPNS identity

For exactly 32 raw public-key bytes `P`, concatenate the following byte strings. Numeric constants are hexadecimal.

```text
protobuf = 08 01 12 20 || P
multihash = 00 24 || protobuf
cid = 01 72 || multihash
```

The protobuf encodes field 1 (Ed25519 type 1) and field 2 (32 data bytes). The identity multihash embeds all 36 protobuf bytes. CID version 1 and the `libp2p-key` multicodec yield 40 bytes. Interpret these bytes as an unsigned big-endian integer. Emit lowercase base 36 without padding and prepend literal `k`. The resulting `k51...` string MUST equal the envelope's `ipns_id` exactly.

To resolve a trusted key, reject null or blank input, trim, then strip a leading `ipns://` and then a leading `/ipns/` if present. For a `k51` prefix, decode the portion after `k` as a base-36 integer. The reference requires at least 50 characters including `k`, allows a leading zero sign byte in a 41-byte integer representation, then requires exactly 40 bytes and the eight-byte prefix above. Return the final 32 bytes. Otherwise decode the input as basic Base64 and require exactly 32 bytes. Compare trusted keys as bytes.

### 2.3 PEM export

For Kubo import, decode `private_key_pkcs8` to DER and use the PEM label `PRIVATE KEY`. Emit the ASCII line `-----BEGIN PRIVATE KEY-----`, the Base64 body wrapped at 64 characters, and the line `-----END PRIVATE KEY-----`. Terminate every line, including the final line, with one LF. The export is cleartext. The key-pair consistency check of section 2.1 MUST pass immediately before the PEM is produced. Section 6 governs delivery.

## 3. Signature envelope — `chick-pkg-sig.json`

Producers MUST write the signature envelope as a JSON object in valid UTF-8 at the package root under the exact lowercase name `chick-pkg-sig.json`. A subscribing Client keeps its verified copy at `<dataDir>/signatures/<id>.json` and MUST NOT place it inside the installed package directory ([Sync, WAL and State](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts)). In the reference implementation, local reads fail on invalid UTF-8. For remote reads, `KuboClient.catString` replaces malformed byte sequences with U+FFFD before parsing. Remote envelope reads are capped at 16 MiB.

Apply the [strict JSON and integer rules](./01-package-format-spec.md#31-json-profile-and-root), including duplicate-key rejection at every depth and full-width schema comparison. The reader is **fail-closed**: a missing or wrong-type member is an error, never a default. A required text value MUST be a nonblank string and is retained without trimming or case folding.

| Member | Type | Requirement or read behavior |
| --- | --- | --- |
| `schema` | integer | Required, exactly `1`. The payload version is separate. |
| `id` | string | Required text. Match the expected package ID during verification. |
| `version` | string | Required string member, which MAY be empty. A missing or non-string value is rejected with `Invalid signed version`. Preserve exactly. |
| `key_algo` | string | Required text, exactly `ed25519`. Verification MUST reject other values. No trimming or case folding applies. |
| `key_format` | string | Required text, exactly `pem-pkcs8-cleartext`. Verification MUST reject other values. |
| `key_scope` | string | Required text, exactly `publisher` or `package`. Another spelling is rejected with `Invalid signed key_scope`. |
| `public_key` | string | Required text. Basic Base64 of the 32-byte raw Ed25519 key. |
| `ipns_id` | string | Required text. Derived identity from section 2.2. |
| `files_digest` | string | Required text. Producers emit the 64 lowercase hex digits from section 4.1. Verification compares the computed digest ignoring case. |
| `subpackages` | array | Required, MAY be empty. Emit the child objects below. A missing or non-array value is rejected with `Invalid signed subpackages`. |
| `signed_at_epoch_ms` | integer | Signing time in Unix epoch milliseconds. MUST be a positive integer. A missing, non-integer, zero or negative value is rejected with `Invalid signature timestamp`. |
| `signature` | string | Required text. Basic Base64 of the 64-byte Ed25519 signature. |

The reader does not apply the TOML ID regex or validate digest syntax at parse time. When reconstructing the signed payload, verifiers MUST preserve the original text, including the Base64 and digest spellings.

Each emitted child object contains `id`, `path` and a derived `mode`. Include `cid`, `ipns` and `public_key` only when nonempty. Mode is `pinned` for a nonblank CID, `dynamic` for a nonblank dynamic selector without a pin, otherwise `unresolved`. The reader requires every array item to be an object with nonblank string `id` and `path`. It rejects a non-object item, a missing `id` or `path`, or a present non-string `cid`, `ipns` or `public_key`. A missing `cid`, `ipns` or `public_key` is the empty string. The reader ignores `mode`. It does not trim or normalize these five strings again. A verifier MUST derive the mode from the selectors. Unknown envelope members contribute no signed bytes.

## 4. Normative byte encodings

### 4.1 `files_digest`

Use the [normalized file index](./01-package-format-spec.md), before any client-side BGA exclusion. The key of each entry is its normalized relative path. Sort keys in ascending Java `String.compareTo` order (lexicographic unsigned UTF-16 code units, case-sensitive). Do not sort by locale, by case-folded names or by encoded UTF-8 bytes.

Initialize a single SHA-256 context. For each sorted key, skip it if the **entire key** equals `chick-pkg-sig.json` or `chick-pkg-index.json` ignoring case. The derived index and the signature are metadata and are never part of the digest. Append the following record for its entry, with no added spaces. Here `||` means concatenation, `NUL` is byte `00` and `LF` is byte `0a`.

```text
UTF8(path) || NUL || ASCII(decimal(fileSize)) || NUL ||
ASCII(lowercase(sha256)) || NUL || ASCII(category) || NUL ||
ASCII(preserve) || LF
```

`fileSize` is the decimal byte count with no leading zeros except `0` itself. `sha256` is the hexadecimal SHA-256 of the file bytes. `category` is exactly `chart`, `audio`, `bga` or `other`. `preserve` is `true` or `false`. Include the last LF. Finalize once and encode the 32 digest bytes as lowercase hexadecimal. An empty set hashes the empty byte string.

### 4.2 Canonical signing payload v2

Signers MUST sign the values exactly as they appear in the envelope. Because section 3 admits only `ed25519` and `pem-pkcs8-cleartext`, no normalization step precedes framing.

Begin with the ASCII bytes of `chick-pkg-sig-v2` followed by one LF. For each field below, emit exactly

```text
ASCII(name) || "=" || ASCII(decimal(length(UTF8(value)))) || ":" || UTF8(value) || LF
```

The quotes denote literal ASCII delimiters. Map null to the empty string. Count only value bytes. Use decimal integers without padding or a plus sign. Do not escape, quote, trim or otherwise transform values during framing. An empty version produces the line `version=0:` followed by LF.

Emit the following names **in order**, taking each value from the same-named parsed field except where indicated.

```text
id
version
key_algo
key_format
key_scope
public_key
ipns_id
files_digest
signed_at
sub_count
```

`key_scope` uses the wire string. `signed_at` is the decimal signed 64-bit `signed_at_epoch_ms`. `sub_count` is the decimal number of parsed references, including unresolved ones. Stable-sort references by `id` using the same string order as in section 4.1. For **each** child append all five frames in order, including empty selectors.

```text
sub.id
sub.path
sub.cid
sub.ipns
sub.public_key
```

Use the corresponding child member without the `sub.` prefix as the value. The final frame ends in LF. The schema, mode, signature and JSON layout contribute no frames. Sign these exact bytes directly with Ed25519. Do not prehash the payload. Base64-encode the signature into `signature`.

## 5. Verification and trust continuity

### 5.1 Envelope checks and local states

Verification MUST reject unsupported algorithms, invalid Base64, incorrect key or signature lengths, a derived identity mismatch, a mismatch with any nonblank trusted key, or an invalid Ed25519 signature over section 4.2. Malformed input MAY raise an error instead of returning an invalid result. Neither outcome permits acceptance.

For each supplied expectation, `verifyEnvelope` MUST also check the package ID exactly, the signed `version` exactly, the signed `key_scope` exactly, the recomputed file digest ignoring case and the complete child list. Compare equal-length child lists after stable sorting by ID, with exact equality of all five child fields. A null expectation omits that comparison. **Local and remote verification are unified.** Both supply `id`, `version`, an explicit `key_scope`, `files_digest` and the `subpackages` derived from the TOML. The version and scope expectations apply when the TOML declares them. A TOML that omits `key_scope` supplies no scope expectation, and the envelope's scope then comes from the signing key. A mismatch is reported as `Signed version mismatch`, `Signed key_scope mismatch` or `Package id mismatch`. A JSON-manifest package supplies its manifest ID and version and no scope or child list.

The local authoring state is the first axis of the two-axis lifecycle model (section 6.5).

| `AuthoringState` | Meaning in `evaluateAuthoringState` |
| --- | --- |
| `DRAFT` | No regular root TOML file. |
| `INDEXED` | Root TOML exists without a regular signature file. This is the unsigned state. There is no `UNSIGNED` enum value. |
| `SIGNED` | Local verification succeeds without an external trust anchor. Offline signing also reports this state. |
| `DIRTY` | The signature itself is valid but the indexed files or the subpackage declarations differ from what it signed (`Package files modified after signing (DIRTY)` or `Subpackage references modified after signing (DIRTY)`). Re-signing restores `SIGNED`. |
| `INVALID` | The signature cannot be trusted as written: it is corrupt or unparsable, uses an unsupported algorithm or format, has a malformed key or a signature that fails to verify, mismatches the package ID, signed version or signed scope, or does not match a supplied trusted key. Re-signing restores `SIGNED`. |

`DIRTY` and `INVALID` are distinct. `DIRTY` means a genuine signature no longer covers the current files. `INVALID` means the signature record is unusable. A key-pair or trust failure never reports `DIRTY`. The existence checks use no-follow semantics. `verifyLocalPackage` scans first and returns invalid with `INDEXED` for a missing signature. Parse and I/O failures of the scan can propagate from the evaluator. A signature file that cannot be read or parsed yields `INVALID` with the failure message as the reason. The `verify-sig` CLI reports any caught verification error as `INVALID`. `SIGNED` alone gives no evidence that an upload succeeded.

### 5.2 Subscriptions and TOFU

A Client MUST evaluate a candidate record separately from the installed state.

1. Select the parsed IPNS target as the trusted key when its kind is `ipns` and it begins with `k51`. Otherwise use the record's `trustedIpnsId`. Reject a selected `k51` identity that conflicts with a nonblank existing pin. A CID or DNSLink address alone supplies no signer key.
2. Inspect the root listing. Subscription sync recognizes the exact lowercase names `chick-pkg-index.json` and `chick-pkg-sig.json`. A nonblank trust anchor requires a signature, even at an unchanged CID. Signed roots MUST be verified even on a cache hit. A signed root without an index, TOML or an explicit JSON manifest MUST fail.
3. For a derived index, read only `chick-pkg-index.json`, `chick-pkg.toml` and the signature, reconstruct the file index from the `toml` and `files` descriptors, and supply the child list parsed from the TOML (Package Format sections 6.2 and 6.3). Installed files are fetched later and verified against the same descriptors during staging, so verification transfers no payload byte twice. For TOML without an index, classify the remote tree, stream and hash **every retained file**, including policy-excluded BGA, and use actual byte counts and SHA-256 values. Supply the TOML child list. For JSON, use the normalized declared file entries and an empty child list. Reject any manifest, signed or not, that lists a reserved metadata path (`chick-pkg.toml`, `chick-pkg-index.json` or `chick-pkg-sig.json` in any letter case) as payload, and reject a remote root that contains a reserved name in a non-canonical spelling or as a directory ([Package Format](./01-package-format-spec.md#51-boundaries-and-two-tier-ignores)). During staging, verify the expected sizes and SHA-256 values of downloaded files. JSON signature verification alone does not fetch every listed file.
4. Verify the envelope against the manifest ID, version, explicit TOML `key_scope` (when declared), computed digest, child list and selected key, as in section 5.1. With an empty anchor, the first valid signature establishes the candidate pin. The envelope version MUST equal the manifest version exactly. If `chick-pkg.json` omits `version`, the manifest defaults to `"0.0.0"`, so the envelope MUST then specify `version` as `"0.0.0"`.
5. If `authenticatedPackageId` is nonblank, the signed ID MUST equal it. The local subscription ID is a record key and need not equal the signed ID. If the prior `signedAtEpochMs` is **positive**, reject `signed_at_epoch_ms` strictly less than that value as a rollback. If it is **equal** to the prior value, the candidate is accepted only when it is the same root CID as the recorded `lastCid` or its `files_digest` equals the recorded `signedFilesDigest`. Otherwise the Client MUST reject it with `Signed package equivocation rejected: different digest at the same signed_at`. No clock freshness check or version ordering is required.
6. Record the verified `trustedIpnsId`, `keyScope`, `signedAtEpochMs`, `signedFilesDigest` and `authenticatedPackageId` on the candidate. Commit the candidate through [Sync, WAL and State](./04-sync-wal-and-state-spec.md). A failed verification MUST NOT advance the installed trust record.

This policy rejects unsigned downgrades, signer changes, authenticated ID swaps, timestamp regressions and two different releases that claim the same signing millisecond within the same retained record. A conforming Producer never emits a non-increasing `signed_at` for a package it republishes (section 6.5), so a legitimate update always carries a strictly later timestamp.

### 5.2.1 Snapshot and subscription trust

A subscription record carries a `source_kind` of `snapshot` or `subscription` ([Sync, WAL and State section 3.5](./04-sync-wal-and-state-spec.md#35-configtoml)). The kind MUST agree with the configured address. `snapshot` requires a literal CID, and `subscription` requires an IPNS name, a `k51…` key or DNSLink. A Client MUST fail synchronization with `Source kind does not match address` otherwise. The two kinds have separate trust models.

| Kind | Content identity | Signature | Trust history |
| --- | --- | --- | --- |
| `snapshot` | The CID itself. A fixed CID names exactly one tree. | MAY be absent. A present signature MUST verify as in section 5.1. | None is carried across snapshots. When the resolved CID differs from the recorded one, the Client clears the recorded signer, authenticated ID, `signed_at`, digest and scope before verifying the new tree, so a different snapshot is never judged as a rollback or an equivocation of the previous one. |
| `subscription` | A mutable name that resolves to a new CID per release. | An indexed generation MUST be signed (`Missing signature for trusted package` otherwise). A nonblank trust anchor requires a signature for any layout. | Section 5.2 applies in full: TOFU, a `k51` pin, rollback, equivocation and package-ID continuity. |

A Client MUST NOT convert a stored record from one kind to the other implicitly. Synchronizing a configured kind that differs from the kind inferred from the recorded address fails with `Source kind changed; use explicit source conversion`. A changed `k51` identity under a pinned signer fails with `Signer key changed from previously trusted IPNS ID`.

The explicit conversion (`PackageService.convertSubscriptionSource(id, newSource, newKind, newMode, confirmSignerChange)`, a service operation that no RPC method or CLI command exposes) MUST obey the following rules.

1. It MUST hold the data lock, MUST refuse while `tx.journal` exists (`Recover the pending transaction before converting a subscription`) and MUST reject a kind that disagrees with the new address or a null kind or mode (`Invalid source kind or mode`).
2. The conversion is a **reset** when the kind changes, or when the address changes and the new address is not a `k51` key equal to the previously trusted key. A CID or DNSLink never identifies a key, and the Client MUST NOT infer a matching signer from the address. A reset MUST fail with `Source kind or signer change requires confirmation` unless the caller passes `confirmSignerChange = true`.
3. A reset rewrites the subscription row, deletes the three per-subscription artifacts of [Spec 04 section 3.6](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts), clears the recorded signer, authenticated ID, `signed_at`, digest and scope, and clears `resolvedCid`, `resolvedAtEpochMs`, `pendingIndexCid` and `stale`. It MUST NOT delete installed files, pins or the recorded `lastCid`.
4. A change that is not a reset (a mode change, or an address change that keeps the same trusted `k51` key) rewrites the row and keeps the trust record.

### 5.2.2 Offline self-verification

`verifyOffline(id, mode)` verifies an installed package against its stored generation without contacting Kubo and without writing. It takes the data lock with the bounded backoff of [Sync, WAL and State section 2.6](./04-sync-wal-and-state-spec.md#26-data-locks-l1--l0) and fails if another operation still holds it afterwards. The modes are `FULL` (every indexed file), `NON_BGA` (skips files of category `bga`) and `INSTALLED_ONLY` (considers only recorded `MANAGED` files). The result status is one of `PASS`, `DRIFT`, `INCOMPLETE` and `FAIL`, reported with `detail` and the `driftFiles`, `missingFiles` and `tamperedFiles` lists. Verification has two stages.

**Stage 1: the stored generation.** The Client MUST read `<dataDir>/indexes/<id>.json` and `<dataDir>/signatures/<id>.json` and evaluate the following in order.

1. A missing index, an unsigned generation or a missing signature file reports `INCOMPLETE` (`Missing signed generation`).
2. A stored `signedFilesDigest` that differs from the stored signature's `files_digest` is a generation pair mismatch and reports `INCOMPLETE` (`Index/signature generation mismatch`). This is the state that an interrupted generation swap leaves behind ([Spec 04 section 3.6](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts)).
3. The envelope MUST verify against the index `id` and `version`, the digest recomputed from the index and the stored signer IPNS ID. A failure reports `FAIL` with the verification reason. Unparsable metadata reports `FAIL` (`Invalid signed metadata: …`).
4. A stored `signedAtEpochMs` or signer that differs from the envelope reports `INCOMPLETE` (`Signer metadata mismatch`). A missing package record, or a record whose nonblank `resolvedCid` differs from the stored root CID, reports `INCOMPLETE` (`Missing matching package state`).
5. A record whose trusted IPNS ID, authenticated package ID or signed digest differs from the envelope, or whose `signedAtEpochMs` is greater than the envelope's, reports `FAIL` (`Generation disagrees with trusted state`).

**Stage 2: installed bytes.** The Client MUST NOT consult the stat cache. It MUST read and hash each file in scope.

1. A recorded `installRoot` that differs from the current placement root reports `INCOMPLETE` (`Installation root changed`). A record in `RECOVERY_PENDING` or `CLEANUP_PENDING` reports `INCOMPLETE` (`Pending transaction`).
2. For each indexed file in scope, a file that is not recorded as `MANAGED` is skipped in `INSTALLED_ONLY` mode, is a *drift* entry when recorded `MODIFIED_BY_USER` or `USER_DELETED`, and is a *missing* entry otherwise. A `MANAGED` file with a blank recorded hash, or with a recorded hash that differs from the index while an index-only update is pending (`pendingIndexCid`), is *missing*. An absent file is *missing*. A file that is not a regular file, or whose SHA-256 or size differs from the index, is *tampered*.
3. In `INSTALLED_ONLY` mode, every recorded `MANAGED` path that the index does not list is *missing*.
4. The status is `FAIL` when any file is tampered, otherwise `INCOMPLETE` when any file is missing, otherwise `DRIFT` when any file drifted, otherwise `INCOMPLETE` when no file was checked, otherwise `PASS`.

### 5.3 Subpackage chain

`verifySubpackageChain` assumes an already verified parent. Find its first signed reference with the requested child ID. An undeclared child MUST fail.

- **Pinned.** Require a non-null actual child CID equal to the signed `cid` string. This check relies on the parent signature and requires no child envelope or digest.
- **Dynamic.** Require a signed child envelope and a nonblank digest independently computed from the actual child index. If both `public_key` and `ipns` are present, resolve both and require identical raw keys. Use `public_key` when nonempty, otherwise `ipns`. Verify the child envelope with that trusted key, the requested child ID and the actual digest.
- **Unresolved.** Fail with `DRAFT`. The declaration establishes no child trust.

The dynamic helper passes no expected child subpackage list. It does not perform a separate version comparison, timestamp continuity check or recursive fetch. Clients MUST NOT infer verification of descendants from one successful link. In v0.1.0 the helper is a library operation. Remote sync checks the parent's declarations and excludes declared child trees without automatically syncing them.

### 5.4 On-demand requests

For a fetched base package, the Client MUST use the same trust selection, required-signature check, manifest verification and rollback rules before applying the package. The on-demand root probe recognizes the signature filename `chick-pkg-sig.json` ignoring case, then fetches the canonical spelling. A root that carries `chick-pkg-index.json` is read as an indexed generation (section 5.2 item 3). The local record and folder are named `cid-` plus the first 16 characters of the resolved CID (or the entire CID if shorter). Continuity is scoped to that record. Different CID prefixes do not share a TOFU history.

An existing local chart match can satisfy the request without a remote fetch. Requested chart matching uses SHA-256 when supplied, otherwise MD5. For a base request without an append, a match MUST exist among staged or surviving local charts before commit. The separate legacy append path checks the requested chart hash in staging. It does not run the signed base-package verifier on the append tree. See [Host Protocol](./03-host-protocol-spec.md).

## 6. Private key export and publication

### 6.1 Transport and target approval

The Kubo **PeerID** identifies the receiving node. It is distinct from the signing key's **IPNS ID**. A Producer MUST check both identities at their respective steps. The following rules apply to direct key import and automatic import for IPNS publication.

1. Use an HTTP or HTTPS endpoint with a host and no URI credentials. Automatic local-only configuration rejects non-loopback endpoints. Loopback means case-insensitive `localhost` or a numeric IP literal recognized as loopback by the reference. Other hostnames do not qualify by resolving to a local address.
2. For non-loopback private-key transfer, require **HTTPS and a nonempty Bearer token**. The TOML setting `[kubo].auth_token_env` names the environment variable containing the token. Never send a Bearer token over remote plain HTTP. The import transport MUST enforce this restriction even with explicit approval. The reference HTTP client does not follow redirects.
3. Query Kubo's key list by name. If the existing ID matches the local `ipns_id`, reuse that key without exporting private material. A different ID under the same name MUST stop publication or import.
4. For an absent key, invoke `verifyKeyExportTarget` on the **active Kubo client** with current state immediately before sending. Probe `/api/v0/id` again. HTTP 404, 405 or 501 yields an unknown peer. A malformed successful response or other request failure MUST NOT be converted into an approval.
5. Apply the decision table below. A mismatch requires fresh confirmation. An earlier display or cached probe alone MUST NOT authorize the transfer.

| `KeyExportApproval(endpoint, peerId, allowUnknownPeer)` | Required decision |
| --- | --- |
| No approval | Allow only loopback with a known current peer, no differing nonblank `lastActivePeerId` and no matching `keyExportPendingPeerId`. Otherwise require explicit approval. |
| Approval with nonblank `endpoint` | First require exact equality with the configured `kuboEndpoint`. Then apply the appropriate peer rule below. |
| Approval with nonblank `peerId` | Require exact equality with the freshly probed PeerID. Reject unknown or changed peers. |
| Approval with blank `peerId` | Require `allowUnknownPeer = true` and a still-unknown current peer. A newly known peer requires fresh confirmation. |

The GUI binds approval to the probed endpoint and peer state. CLI `--confirm-peer` supplies a trimmed, known PeerID with no endpoint binding and `allowUnknownPeer = false`. It cannot authorize an unknown peer. A loopback peer with no prior recorded ID still requires confirmation if its identity is unavailable.

### 6.2 Persistent gate and import result

`acknowledgePeer` MUST require a known PeerID and match any supplied nonblank expectation. When replacing a different nonblank `lastActivePeerId`, it stores the new ID in `keyExportPendingPeerId` as well as `lastActivePeerId`. The pending ID persists in `state.json` across restarts. Acknowledging the node change alone MUST NOT clear the export gate.

After approval, send the section 2.3 PEM as multipart field `file` with filename `key.pem` to `/api/v0/key/import` with `arg` set to the key name and `format=pem-pkcs8-cleartext`. Require HTTP 200 and a nonblank JSON `Id` exactly matching the expected signing IPNS ID. Errors MUST NOT echo the response body, which could contain private material.

For direct import, after success with a known confirmed peer, save it as `lastActivePeerId` and clear `keyExportPendingPeerId` only if equal to that peer. For automatic import the same update occurs after successful name publication. Unknown-peer approval and reuse of an existing key do not clear a pending ID.

### 6.3 Upload consistency and partial success

The publisher MUST reject a package directory and data directory that overlap in either direction (section 5.1 of the [Package Format](./01-package-format-spec.md#51-boundaries-and-two-tier-ignores)) and MUST reject a package with an unresolved subpackage. It scans the package and either reuses a still-valid existing signature (section 6.5) or signs it, which rescans and writes the envelope. Before signing, the publisher derives `chick-pkg-index.json` from the scan ([Package Format section 6.3](./01-package-format-spec.md#63-cross-checks-and-derivation)) and writes it atomically into the package root. It refuses an index whose JSON exceeds 16 MiB (`Package index exceeds size limit`). It re-reads `chick-pkg-sig.json` and MUST fail with `Package changed while signing` unless the bytes parse to the signature just chosen and its `files_digest` equals the digest of the scan.

The upload sends the sorted classified paths plus `chick-pkg-index.json` and `chick-pkg-sig.json` as one streamed multipart request with `pin=false`. Nothing is pinned by the upload itself. While streaming, the sender computes a SHA-256 and a byte count for every file it actually transmits (`MultipartDirectoryStream`). After Kubo returns the root CID the publisher MUST verify, from those transmitted values rather than from a second disk scan:

1. the CID is a valid CID, and the stream finished every file (`Incomplete directory upload` otherwise);
2. for every indexed file, the transmitted SHA-256 and size equal the scanned values (`Package changed while uploading: <path>` otherwise);
3. the transmitted SHA-256 of `chick-pkg-sig.json` equals the SHA-256 of the signature text that was read before upload (`Signature changed while uploading` otherwise);
4. the transmitted SHA-256 and byte count of `chick-pkg-index.json` equal those of the index text that was generated before signing (`Index changed while uploading` otherwise).

This closes the time-of-check/time-of-use gap between signing and upload: the signed digest, the bytes sent and the returned CID describe the same snapshot. A mismatch MUST stop the operation before any pin, MFS link or state record is written. The checks do not verify a separate download of the returned CID.

After verification the publisher takes the data lock and, inside it, re-reads the state and applies the republication guard (section 6.6). It then commits, as one critical section, the recursive `pin/add` of the new root, release of the previous root's pin, the MFS link and the `state.json` record. A failure of any step is compensated: the previous pin and link are restored and a pin the failed attempt newly created is removed, without touching pins that existed before or that another owner holds. An upload that fails or is cancelled therefore leaves no unreferenced pin. Disabling seeding and MFS (`--no-mfs`) skips the pin and the link but still records the CID.

The CID and publication record are committed **before** any optional IPNS publication. An IPNS error after upload leaves a partial result whose reason is one of `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` (the request was sent and the response was lost, so the name may or may not be updated) or `FAILED` (section 6.5). A retry via `publishIpnsOnly` MUST validate the CID, require that the stored publication record for the package ID has exactly that CID, the same key name and the same IPNS ID, and require a `package` key bound to that package ID. A stale CID or mismatched key is refused with `Refusing stale IPNS publish for <id>` or `Refusing IPNS publish with mismatched key`. The retry uses the same export boundary.

**Lock ordering and pending IPNS.** IPNS publication takes the per-IPNS-ID lock `L1` before any data-lock (`L0`) section, and `name/publish` runs outside `L0`; two publications of one IPNS ID are serialized while different IDs proceed in parallel ([Sync, WAL and State section 2.6](./04-sync-wal-and-state-spec.md#26-data-locks-l1--l0) and [section 4.4](./04-sync-wal-and-state-spec.md#44-seeding-policies-and-pin-replacement)). A publication whose CID is committed but not yet published to IPNS keeps `ipnsPublished = false`, including after a transient `name/publish` failure or a lost response, and a reconcile reports it as `IPNS_PENDING` ([section 5.1](./04-sync-wal-and-state-spec.md#51-planes)). The Client records `ipnsPublished = true` only if the stored publication still carries the CID that was published. If a newer CID was committed meanwhile, the older attempt leaves the newer record pending and emits the warning `IPNS_STALE`.

### 6.4 Key scope and IPNS eligibility

The two key scopes have different publication rights.

| Key scope | Signing | CID-only publication | Direct package IPNS publication |
| --- | --- | --- | --- |
| `publisher` | Any number of packages. | Allowed. | **Rejected** with `IPNS publishing requires a package key`. One shared name would let one package overwrite another. |
| `package` | One package ID. | Allowed. | Allowed, for the bound package only. |

The first signature or publication of a package under a `package` key MUST bind the key to the package ID. Binding holds the data lock, reloads and re-verifies the key pair, requires scope `package`, and rewrites the key file atomically with `bound_package_id`. It MUST fail with `Key already bound to <id>` when a different ID is already recorded, and MUST fail with `Keystore key changed` if the reloaded key's IPNS ID differs. Reusing an existing signature under a key bound to a different ID is refused. The bound ID appears as `bound_package_id` in public key records and is never a secret.

### 6.5 Signature reuse, monotonic time and lifecycle states

**Reuse.** A publish MUST NOT re-sign an unchanged package. It MAY reuse the existing `chick-pkg-sig.json` only when that envelope parses, was made by the selected key (same `public_key`, `ipns_id`, `key_algo`, `key_format` and `key_scope`), is not blocked by a key binding to a different ID, and verifies as `SIGNED` against the current scan, that is, the same `id`, `version`, scope, `files_digest` and `subpackages` ([section 5.1](#51-envelope-checks-and-local-states)). Reuse keeps `signed_at` and therefore the CID stable. The publisher re-signs instead when the reused `signed_at` is older than the last recorded publication's `signedAtEpochMs`, or equals it while the digest differs from the recorded `publishedFilesDigest`.

**Monotonic `signed_at`.** When a new signature is made, `signed_at_epoch_ms` MUST be `max(now, previous + 1)`, where `now` is the current wall-clock time in milliseconds and `previous` is the larger of the last recorded publication's `signedAtEpochMs` and the timestamp of any readable existing signature file (an unreadable file is ignored and repaired by signing again). The signer MUST fail with `Signature timestamp overflow` if `previous` is the maximum 64-bit value. A clock that moves backwards therefore cannot make a legitimate update look like a rollback, and two signatures of one package never share a timestamp.

**Self-verification.** After writing the envelope the signer MUST re-verify the package against the selected key's IPNS ID, re-parse the written file and require it to equal the envelope it created. Otherwise it fails with `Signature self-verification failed`.

**Two-axis state model.** Local authoring and remote publication are independent. A package can be locally `DIRTY` while its last upload is `PUBLISHED_IPNS`.

| Axis | Values | Defined by |
| --- | --- | --- |
| Local authoring (`AuthoringState`) | `DRAFT`, `INDEXED`, `SIGNED`, `DIRTY`, `INVALID` | Current files against `chick-pkg-sig.json` (section 5.1). Files excluded by the ignore rules never cause `DIRTY`. |
| Publication (`PublishState`) | `UNPUBLISHED`, `UPLOADING`, `CID_COMMITTED`, `PUBLISHED_CID`, `PARTIAL_CID_ONLY`, `PUBLISHED_IPNS` | The recorded publication and the IPNS outcome. |

Publication transitions are `UNPUBLISHED → UPLOADING` when an upload starts, `UPLOADING → CID_COMMITTED` after the pin, MFS link and state record are committed (section 6.3), then `CID_COMMITTED → PUBLISHED_CID` when no IPNS publication was requested, `→ PUBLISHED_IPNS` when it succeeded, or `→ PARTIAL_CID_ONLY` when it failed. `PARTIAL_CID_ONLY → PUBLISHED_IPNS` follows a successful `publishIpnsOnly`. A failed or cancelled upload before the commit leaves the previous publication state unchanged.

A partial failure carries a `PublishOutcomeReason`. `OK` is the success value. `CANCELLED` means the operation was cancelled. `REMOTE_OUTCOME_UNKNOWN` means the IPNS request was sent but no usable response arrived, so the remote name may or may not have changed. `FAILED` covers every other error, such as a rejected response. A refused connection and a cancellation are not reported as unknown. The partial result still contains the committed CID.

### 6.6 Republication guard and IPNS publication

**Change protection.** Republishing a package ID that already has a publication record MUST be refused with `Changing publication key or folder requires --allow-republish-change` when the selected key name or the local directory differs from the record. The explicit flag (`--allow-republish-change`) overrides the guard. The guard is evaluated before signing and again under the data lock. While holding the lock, the publisher also MUST refuse with `A newer publication was committed during upload` if another publication of the same package ID has since recorded a later `signedAtEpochMs`, or the same one with a different digest.

**Publication record.** The record stores, in addition to the CID and IPNS fields, the `publishedFilesDigest` and `signedAtEpochMs` of the signature that was uploaded and a `cidProfile` string (`kubo-v0-rawleaves-cidv1-1m`) identifying how the CID was built, so a later reader can reproduce or compare it. These are additive fields ([State](./04-sync-wal-and-state-spec.md)).

**IPNS publication.** Publication to a name MUST be serialized per IPNS ID, within one process and under the data lock when the record is updated. The publisher first lists Kubo's keys. A key of the same name with a different ID MUST stop publication (`Kubo already has a different key named '<name>'`). An absent key is imported under section 6.1. It then publishes `/ipfs/<cid>` with the lifetime option (default `8760h`). A request that fails before a response arrives is reported as `REMOTE_OUTCOME_UNKNOWN` (section 6.5). The response MUST contain a nonblank `Name` (`Missing published IPNS name`), and that name MUST equal the signing key's IPNS ID (`Published IPNS name does not match signing key`). A response that contains a `Value` MUST report exactly `/ipfs/<cid>` (`Published IPNS value does not match requested CID`). Only then is the record marked `ipnsPublished`.

## 7. Interoperability vector

Use exactly two indexed files, both `other` with `preserve = false`. File `a.txt` consists of ASCII `abc` without a newline. File `chick-pkg.toml` consists of the following six UTF-8 lines, each terminated by LF, with no BOM or blank lines. The child directory need not exist to compute the parent signature.

```toml
schema = 1
id = "demo"
[[subpackages]]
id = "art"
path = "絵"
public_key = "mD7Mi+e6gLheDSNu2cpm10TpRXI3dw/IGN5CmzzzPzE="
```

| File | Bytes | SHA-256 |
| --- | ---: | --- |
| `a.txt` | 3 | `ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad` |
| `chick-pkg.toml` | 123 | `0c9a9dcba4408f8027f8643656a2e440b17987512e61263caa9c1c44611c6826` |

The envelope is stored as `chick-pkg-sig.json`. The file name is not an input to the signed payload (section 4.2), so the 482-byte payload, its SHA-256 and the signature below are independent of it. The following envelope MUST verify against that index and the TOML child list, and local verification of a package that matches it reports `authoring_state = SIGNED` (never the retired `PUBLISHED`). The TOML declares neither `version` nor `key_scope`, so the signed empty version matches the empty parsed version and the envelope's `publisher` scope imposes no expectation. When extracting the vector from a Markdown checkout, use LF for the TOML and payload even if the surrounding document uses CRLF.

```json
{
  "schema": 1,
  "id": "demo",
  "version": "",
  "key_algo": "ed25519",
  "key_format": "pem-pkcs8-cleartext",
  "key_scope": "publisher",
  "public_key": "mD7Mi+e6gLheDSNu2cpm10TpRXI3dw/IGN5CmzzzPzE=",
  "ipns_id": "k51qzi5uqu5djz6ybq203q0mqmy6fn08sb9znr7ms0ctajo2692d6chroddpgx",
  "files_digest": "91a59b5a70cab57b5f0b5c4e4069a2da24fd5f1a04dda223812c34e30eeb65ef",
  "subpackages": [
    {"id":"art","path":"絵","mode":"dynamic","public_key":"mD7Mi+e6gLheDSNu2cpm10TpRXI3dw/IGN5CmzzzPzE="}
  ],
  "signed_at_epoch_ms": 1700000000000,
  "signature": "KenO4eiXnkEqOdNjVomnYUd3BvkQm96jeGDDtOzlfTu/YrqoiioL48cMz3sMadTrzqckWAx15zHT0GHA0KHkBA=="
}
```

The canonical payload is **482 bytes**, including the LF after the last line. Its SHA-256 for diagnostics is `6728b4f8b7a91bce0220d90596df247ee252066232b7c48b20b57a642cac1b91`. Verify the signature over the following payload itself.

```text
chick-pkg-sig-v2
id=4:demo
version=0:
key_algo=7:ed25519
key_format=19:pem-pkcs8-cleartext
key_scope=9:publisher
public_key=44:mD7Mi+e6gLheDSNu2cpm10TpRXI3dw/IGN5CmzzzPzE=
ipns_id=62:k51qzi5uqu5djz6ybq203q0mqmy6fn08sb9znr7ms0ctajo2692d6chroddpgx
files_digest=64:91a59b5a70cab57b5f0b5c4e4069a2da24fd5f1a04dda223812c34e30eeb65ef
signed_at=13:1700000000000
sub_count=1:1
sub.id=3:art
sub.path=3:絵
sub.cid=0:
sub.ipns=0:
sub.public_key=44:mD7Mi+e6gLheDSNu2cpm10TpRXI3dw/IGN5CmzzzPzE=
```

Changing `sub.path=3:絵` to `sub.path=1:絵` MUST fail signature verification. Changing only `a.txt` to `abc` followed by LF MUST fail the current-digest check. An installed timestamp of `1700000000001` MUST cause remote rollback rejection even though the original signature remains valid.

See also the [publishing guide](../docs/publishing.md).
