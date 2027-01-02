# Signing and Trust

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-02` |
| Status | Normative contract freeze for `v0.1.0` |
| Schema Versions | Embedded `signature` in `chick-pkg-index.json`, `payload_version = "chick-pkg-sig-v4"` · generated key record `schema = 2` (reads `1`, `2`) |
| Reference Implementation | chick-pkg (Java 17), [ChickPkgKeyStore](../src/main/java/chickpkg/crypto/ChickPkgKeyStore.java), [PublisherIdentityStore](../src/main/java/chickpkg/crypto/PublisherIdentityStore.java), [PublisherProfileMeta](../src/main/java/chickpkg/crypto/PublisherProfileMeta.java), [PublisherSigner](../src/main/java/chickpkg/crypto/PublisherSigner.java), [KeySyncBackend](../src/main/java/chickpkg/crypto/KeySyncBackend.java), [PackageSigner](../src/main/java/chickpkg/crypto/PackageSigner.java), [ChickPkgIndex](../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PackageIndexStore](../src/main/java/chickpkg/pkg/PackageIndexStore.java), [PackagePublisher](../src/main/java/chickpkg/pkg/PackagePublisher.java), [PackageService](../src/main/java/chickpkg/pkg/PackageService.java), [ChartDownloadService](../src/main/java/chickpkg/pkg/ChartDownloadService.java), [KuboClient](../src/main/java/chickpkg/ipfs/KuboClient.java) |

## 1. Scope and threat model

The uppercase keywords MUST, MUST NOT, SHOULD, SHOULD NOT and MAY have the RFC 2119 meanings defined in the [suite index](./README.md). This specification defines the bytes a Producer signs, the evidence a Client verifies and the conditions for sending a private key to Kubo.

A valid signature binds the package ID, version, package kind, key descriptors, signer identity, optional delegated package IPNS identity (`delegated_ipns`), file digest, chart digest, timestamp, sabun base binding and subpackage declarations to an offline Ed25519 publisher key. The [Package Format](./01-package-format-spec.md) defines the two metadata files. TOML bytes enter `files_digest` as a file. `charts_digest` covers every chart entry, including the `org_md5` and `org_sha256` hints, so no member of `chick-pkg-index.json` that a Client consumes is unauthenticated in a signed generation. The JSON layout of the index is not signed.

Clients MUST distinguish signature validity from trust in the signer. A first signature without an external key establishes trust on first use (TOFU). It cannot establish who controls that key. Continuity depends on retaining the corresponding local state. A signature supplies neither confidentiality nor proof of availability, wall-clock accuracy or publication to IPNS.

**First contact and subsequent updates.** All existing subscribers who retain their pinned offline `publisher` key reject forged updates even if the online `package` key is compromised. Its holder can redirect the name or disrupt availability. On first contact with `ipns://<package-k51>`, a replacement publisher could sign a new release delegating to that same pointer. Publisher TOFU accepts the first valid signer. Configurable `trusted_publisher` pinning is deferred to v0.1.x.

- **Cross-check official sources.** Compare both the `ipns://` address or CID and the publisher k51 on independent official channels, such as the event page and the author's repository or social account.
- **Inspect before installing.** For IPNS, preview via `--cli inspect` where supported or sync an `index_only` subscription first. Compare the signer (`ipns_id`) and `delegated_ipns` with those sources and review the chart list before downloading songs. Index sync itself can record TOFU. Stop on any mismatch.

An unsigned legacy plain tree has **no verified package signer**. The same applies to an unsigned package index accepted for a fixed CID without a trust anchor. File hashes and requested chart matches alone MUST NOT be treated as publisher authentication. Clients MUST NOT fall back to unsigned processing after a signature verification failure.

## 2. Cryptographic identity

### 2.1 Generation, storage and 2-tier key separation

A Producer MUST generate Ed25519 key pairs. The reference takes the last 32 bytes of the generated X.509 public-key encoding as the raw public key `P`. For verification it constructs the X.509 encoding by prefixing `P` with hexadecimal `30 2a 30 05 06 03 2b 65 70 03 21 00`. Public keys and signatures use the canonical Base64 of section 2.4.

`chick-pkg` enforces **2-tier TUF-lite key separation** so that long-lived signing authority never leaves the local machine:

- **Tier 1 — Offline `publisher` key (signing authority):** Stored 100% locally under `<dataDir>/keys/`. Signs the `signature` embedded in `chick-pkg-index.json` for any number of packages and optionally signs a `delegated_ipns` statement authorizing a Tier 2 key. A `publisher` key MUST NEVER be exported as PEM or imported into Kubo (`Publisher keys are offline-only and cannot be imported to Kubo`), and its `sync_state` is always `LOCAL_ONLY`.
- **Tier 2 — Online `package` key (optional IPNS pointer):** Bound 1:1 to a single package ID via `bound_package_id`. Used solely for Kubo `/api/v0/key/import` and `/api/v0/name/publish` to publish mutable IPNS pointers. A `package` key MUST NEVER sign a package (`Package signing requires an offline publisher key`). Compromise of a Kubo node exposes at most the online IPNS pointer, never the offline signing key.

Each profile separates its immutable ASCII identifier (`key_id` and Kubo-safe `kubo_key_name`, matching `[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}`, excluding `self` and the suffix `.meta` in any case) from its mutable human-readable `display_name` (trimmed, 1–80 characters, spaces and Unicode allowed, no ISO control characters or U+2028/U+2029, never `self`). When the requested `display_name` already is a permitted identifier and is unused, `key_id` equals `display_name`; otherwise the reference allocates `<slug>-<8hex>`. Generation, rename and recovery import MUST reject a display name matching another profile’s display name or key ID ignoring case.

The reference splits storage under `<dataDir>/keys/` into two UTF-8 JSON files per key:

- **`<keyId>.meta.json` (public metadata).** MUST omit `private_key_pkcs8`. Listing reads the sidecar for paired keys. Detecting legacy records requires parsing unpaired JSON, which can contain private material. Listing neither constructs `PrivateKey` objects nor signs probes.
- **`<keyId>.json` (secret record):** Contains the public fields plus `private_key_pkcs8`. A schema-2 secret without its sidecar MUST fail on load and MUST NOT appear as a legacy key. The fallback accepts only schema 1 or an absent schema.

Apply package path containment and symlink/reparse-point checks to `<dataDir>/keys/` and every entry. Generation MUST hold the data lock (`L0`) and MUST NOT overwrite an existing key or duplicate `display_name` (case-insensitive). The reference writes to a new temporary file created exclusively, requests owner-only permissions best-effort (POSIX `0600` on files and `0700` on `<dataDir>/keys/`, falling back to Windows `AclFileAttributeView` owner-only ACLs with `FILE_INHERIT`/`DIRECTORY_INHERIT` on the directory), forces the data to disk, and moves without replacement. Creation writes the secret first and removes it on a failed sidecar write where possible. Deletion removes the secret first. The two moves or deletions do not form one filesystem transaction.

| Generated member (`schema = 2`) | Value |
| --- | --- |
| `schema` | Integer `2` (readers also accept legacy `schema = 1` single-file records). |
| `key_id`, `display_name` | Immutable slug identifier and human-readable display name. |
| `name`, `kubo_key_name` | Validated Kubo-safe key name (equal to `key_id` on generation; `name` is emitted for compatibility). |
| `key_algo`, `key_format` | `"ed25519"` and the storage format of this local record, `"pem-pkcs8-cleartext"`. The signed wire token of the same name is independent of this member (section 3.2). |
| `key_scope` | `"publisher"` by default, or `"package"`. |
| `public_key`, `ipns_id` | Base64 of `P` and the identity from section 2.2. |
| `created_at_epoch_ms`, `last_used_at_epoch_ms` | Creation and most recent usage timestamps in Unix epoch milliseconds (`0` before first use). |
| `sync_state` | `"LOCAL_ONLY"` (always for `publisher` keys), `"PENDING_SYNC"`, `"SYNCED_KUBO"`, or `"DRIFT"` (for `package` keys). |
| `bound_package_id` | Optional. Present only on a `package` key (either pre-bound at generation or bound on first delegation, section 6.4). Matches `[a-z0-9][a-z0-9-]{0,63}`. |
| `private_key_pkcs8` | Secret file (`<keyId>.json`) **only**. Base64 of unencrypted PKCS#8 DER. MUST NEVER appear in `.meta.json`, public maps, CLI/RPC listings, or signature envelopes. |

On load (`loadKey`), the reference resolves `key_id`, `kubo_key_name`, or `display_name` (rejecting ambiguous references), reads the public metadata and secret record, uses the secret as authority and MUST reject disagreement in `key_id`, `key_scope`, `bound_package_id`, `key_algo`, `key_format`, `public_key` or `ipns_id`, accepts legacy `algorithm` as fallback for `key_algo`, rejects unsupported algorithms, and requires `public_key`, `private_key_pkcs8` and `ipns_id`. Loading performs a **key-pair consistency check** (`verifyKeyPair`) and rejects the entry unless all of the following hold: the format is `pem-pkcs8-cleartext`, the `k51...` CIDv1 recomputed from the decoded public key (section 2.2) exactly equals the stored `ipns_id`, and a signature that the private key produces over a fixed probe message verifies under the stored public key. The same check MUST run before every signature is created, before a `package` private key is exported to Kubo, when a key is bound to a package, and before a recovery import is persisted.

The loader requires `key_scope`. A missing, blank or unrecognized value is rejected with `Invalid keystore key_scope`. Schema 2 requires the exact wire value `publisher` or `package`. Only legacy records allow case and whitespace normalization. A present `bound_package_id` MUST be a string, MUST match the package ID regex and is accepted only on a `package` key. Anything else is rejected with `Invalid bound_package_id`. Signing decodes the private DER and uses an Ed25519 PKCS#8 key factory.

A `publisher` key signs any number of packages. A `package` key serves exactly one package as its IPNS pointer: it may be pre-bound at generation or bound on first delegation (section 6.4), and every later use with a different `id` MUST fail with `Key already bound to <id>`. A TOML `key_scope` other than `publisher` is rejected when the document is parsed.

**Encrypted recovery code (`chickpkg-key-v1:`).** For offline backup and cross-device transfer, a Producer MAY export any local profile as a single-line encrypted recovery string prefixed with `chickpkg-key-v1:` followed by unpadded URL-safe Base64 of `salt (16 B) || iv (12 B) || ciphertext+tag`. The plaintext is the compact UTF-8 JSON object containing the profile's public fields, `schema = 2`, and `private_key_pkcs8`. The key is derived from a user passphrase of at least 8 characters (`Recovery passphrase must be at least 8 characters`) via `PBKDF2WithHmacSHA256` (210,000 iterations, 256-bit key) and encrypted with `AES/GCM/NoPadding` (128-bit authentication tag). Importing a recovery code verifies the decrypted key pair, rejects duplicate `ipns_id` or `display_name` entries without overwriting existing keys, and writes the `<keyId>.json` / `<keyId>.meta.json` pair under `L0`. Import MUST reject inputs over 16 KiB before Base64 decoding and require the v1 prefix and exact schema-2 descriptors (`ed25519`, `pem-pkcs8-cleartext`). Clear derived AES bytes and plaintext buffers in `finally` blocks.

### 2.2 IPNS identity

For exactly 32 raw public-key bytes `P`, concatenate the following byte strings. Numeric constants are hexadecimal.

```text
protobuf = 08 01 12 20 || P
multihash = 00 24 || protobuf
cid = 01 72 || multihash
```

The protobuf encodes field 1 (Ed25519 type 1) and field 2 (32 data bytes). The identity multihash embeds all 36 protobuf bytes. CID version 1 and the `libp2p-key` multicodec yield 40 bytes. Interpret these bytes as an unsigned big-endian integer. Emit lowercase base 36 without padding and prepend literal `k`. The resulting `k51...` string MUST equal the signature's `ipns_id` exactly.

**Canonical form.** Every IPNS identity in package metadata, in a signature and in an `ipns://` address of a key MUST be this canonical `k51…` string. A Reader decodes the CIDv1 and its multihash, re-encodes the result and requires the output to equal the input verbatim. Other spellings or key types, such as `12D3KooW…`, `bafzaa…` and `k2k4…`, MUST be rejected.

To resolve a trusted key, reject null or blank input, trim, then strip a leading `ipns://` and then a leading `/ipns/` if present. For a `k51` prefix, decode the portion after `k` as a base-36 integer. The reference requires exactly 62 lowercase ASCII characters (`k51[0-9a-z]{59}`), rejects padded or mixed-case forms and requires exactly 40 bytes and the eight-byte prefix above. Return the final 32 bytes. Otherwise decode the input as canonical Base64 (section 2.4) and require exactly 32 bytes. Compare trusted keys as bytes.

### 2.3 PEM export (package keys only)

PEM export is restricted exclusively to Tier 2 `package` keys. Attempting to export a Tier 1 `publisher` key MUST fail with `Publisher keys are offline-only and cannot be imported to Kubo`. For Kubo import of a `package` key, decode `private_key_pkcs8` to DER and use the PEM label `PRIVATE KEY`. Emit the ASCII line `-----BEGIN PRIVATE KEY-----`, the Base64 body wrapped at 64 characters, and the line `-----END PRIVATE KEY-----`. Terminate every line, including the final line, with one LF. The export is cleartext. The key-pair consistency check of section 2.1 MUST pass immediately before the PEM is produced. Section 6 governs delivery.

### 2.4 Cryptographic strictness

1. Signatures are pure Ed25519 per [RFC 8032](https://www.rfc-editor.org/rfc/rfc8032). A verifier MUST reject a scalar `S` that is not in the range `0 <= S < L`, a public key that is not exactly 32 bytes and a signature that is not exactly 64 bytes.
2. Base64 is the standard alphabet with padding and no line breaks. A Reader decodes the text, encodes the bytes again and requires the result to equal the original string verbatim. This rejects missing padding, whitespace, the URL-safe alphabet and nonzero trailing bits.
3. Strings that contain a lone UTF-16 surrogate MUST be rejected before any encoding or hashing.

### 2.5 Publisher key formats in references

A `[[subpackages]]` entry (`publisher_key` with `publisher_key_format`) and a `[sabun]` base (`base_publisher_key` with `base_publisher_key_format`) name the offline `publisher` key of another package. The format is a closed, case-sensitive allowlist. An omitted format resolves to `libp2p-key-cidv1` when the key is present and to the empty string when it is absent. Any other value, and a format without its key, MUST be rejected.

| Format | The only accepted spelling |
| --- | --- |
| `libp2p-key-cidv1` | The canonical lowercase `k51…` of section 2.2, without an `ipns://` or `/ipns/` prefix. |
| `ed25519-raw-b64` | Canonical padded standard Base64 (section 2.4) of exactly the 32 raw key bytes. |
| `multikey` | Multibase base58btc: `z` followed by the base58btc text of exactly 34 bytes, which are the multicodec varint `ed 01` (`ed25519-pub`) and the 32 raw key bytes. |

For `multikey` a Reader MUST reject a missing `z`, a character outside the base58btc alphabet (including `0`, `O`, `I`, `l`, `=` and whitespace), a payload that is not exactly 34 bytes, and any other codec prefix, such as `ec 01` (`x25519-pub`), `80 26` (`ed25519-priv`) or an overlong varint. It MUST then encode the 34 bytes again and require `"z" || base58btc(bytes)` to equal the input verbatim, which rejects added leading `1` digits. Every valid value has 48 characters and begins with `z6Mk`.

A Reader MUST decode the key with the declared format only. It MUST NOT guess the format from the value or try another one. All three formats yield the same 32 raw bytes, and `rawKey` in this suite means that result. Key comparisons use raw bytes. The signed payload uses the declared format and the exact spelling (section 4.2), so changing the spelling requires a new signature. These fields are unrelated to the signer's own `public_key` and `key_format` members of section 3.

## 3. Embedded signature object

The signature is the `signature` member of `chick-pkg-index.json` ([Package Format section 6](./01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson)). There is no separate signature file. The [JSON profile](./01-package-format-spec.md#31-json-profile) applies.

### 3.1 Members

| Member | Type | Requirement |
| --- | --- | --- |
| `payload_version` | string | Required, exactly `chick-pkg-sig-v4`. Any other value fails closed with `Unsupported signature payload version`. |
| `key_algo` | string | Required, exactly `ed25519`. |
| `key_format` | string | Required. The `v0.1.0` value is `pem-pkcs8-cleartext` (section 3.2). Any other value fails closed. |
| `key_scope` | string | Required, exactly `publisher`. Otherwise `Package signing requires an offline publisher key`. |
| `public_key` | string | Required. Canonical Base64 of the raw 32-byte Ed25519 publisher key. |
| `ipns_id` | string | Required. Canonical `k51…` identity derived from `public_key` (section 2.2). |
| `delegated_ipns` | string | Optional. Omitted on CID-only releases. When present it MUST be a canonical `k51…` and MUST NOT equal `ipns_id` (`Delegated IPNS must not equal publisher signer key`). It authorizes the Tier 2 package pointer. `null` and `""` are rejected. |
| `files_digest` | string | Required, 64 lowercase hexadecimal digits (section 4.1). |
| `charts_digest` | string | Required, 64 lowercase hexadecimal digits (section 4.1). |
| `signed_at_epoch_ms` | integer | Required. Signing time in Unix epoch milliseconds, greater than zero (`Invalid signature timestamp`). |
| `signature` | string | Required. Canonical Base64 of the 64-byte Ed25519 signature. |

The object is closed. An unknown member, including the former `schema` member, a missing required member, `null` or a wrong type MUST be rejected. No member has a default.

**Single source of truth.** `id`, `version`, `package_kind`, `sabun` and `subpackages` are not repeated inside `signature`. A verifier reconstructs the signed payload from the root of `chick-pkg-index.json` plus this object.

**Presence.** `signature` is mandatory for every generation that is reached through an IPNS or DNSLink subscription. It MAY be omitted, never `null`, for a fixed-CID snapshot and for an unsigned local draft. When it is present it MUST verify in every case.

### 3.2 `key_format` is a wire token

`key_format` is a signed, opaque token. It is decoupled from the way a Producer stores the private key. Moving the local private key to an encrypted vault, an operating-system keystore or a hardware module MUST NOT change the token, so such a migration changes neither the signed payload layout nor a subscriber's trust. A verifier compares the token exactly and fails closed on an unknown value. It MUST NOT derive any statement about the publisher's key storage from it.

### 3.3 Evolution

Version negotiation is SemVer-aware and strictly fail-closed. A Reader MUST NOT ignore an unknown field, and `chick-pkg-sig-v4` defines no reserved or speculative slots. A change to the frame list, the frame order or the member set requires a new `payload_version`. Additional trust statements are separate documents (section 8).

## 4. Normative byte encodings

All strings are encoded as UTF-8 without a byte order mark. All sorting uses UTF-16 code unit order (Java `String.compareTo`, case-sensitive). Do not sort by locale, by case-folded names or by encoded UTF-8 bytes. `NUL` is byte `00`, `LF` is byte `0a` and `||` means concatenation.

### 4.1 `files_digest` and `charts_digest`

**`files_digest`.** Take the `toml` descriptor and every `files[]` member, before any client-side BGA exclusion. `chick-pkg-index.json` is never part of the set. Sort by `path` and append one record per entry to a single SHA-256 context.

```text
UTF8(path) || NUL || ASCII(decimal(fileSize)) || NUL ||
ASCII(sha256) || NUL || ASCII(category) || NUL ||
ASCII(preserve) || LF
```

**`charts_digest`.** Take every `charts[]` member. Sort by `path` and append one record per entry to a second SHA-256 context.

```text
UTF8(path) || NUL || ASCII(sha256) || NUL || ASCII(md5) || NUL ||
ASCII(join(",", sort(unique(org_md5)))) || NUL ||
ASCII(join(",", sort(unique(org_sha256)))) || LF
```

`fileSize` is the decimal byte count with no leading zeros except `0` itself. Hash values are lowercase hexadecimal. `category` is exactly `chart`, `audio`, `bga` or `other`, and `preserve` is `true` or `false`. An absent `org_md5` or `org_sha256` contributes the empty string. Include the last `LF`. Encode each 32-byte result as lowercase hexadecimal. An empty set hashes the empty byte string, so a package without charts has `charts_digest` `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`.

`charts_digest` is mandatory. A Client MUST recompute and compare it during remote synchronization **and** during offline verification (section 5.2.2) before it consumes any `charts[]` entry of a signed generation.

### 4.2 Canonical signing payload (`chick-pkg-sig-v4`)

```text
payload = "chick-pkg-sig-v4" LF frame*
frame   = ASCII(name) "=" ASCII(decimal(len(UTF8(value)))) ":" UTF8(value) LF
```

1. The length counts the UTF-8 bytes of the value only, in decimal without leading zeros (`0` for an empty value).
2. Booleans are `true` or `false`. Integers are signed 64-bit decimals without padding or a plus sign.
3. Values are not escaped, quoted, trimmed or transformed during framing. Lone surrogates are rejected before encoding.
4. **Every frame is emitted unconditionally.** An absent or empty value produces `name=0:` followed by `LF`.

The frames are emitted in exactly this order.

| # | Frame | Value |
| ---: | --- | --- |
| 1 | `id` | Package ID, `[a-z0-9][a-z0-9-]{0,63}`. |
| 2 | `version` | The exact TOML version string. |
| 3 | `package_kind` | `pack`, `sabun` or `collection`. Never empty. |
| 4 | `key_algo` | `ed25519`. |
| 5 | `key_format` | The wire token of section 3.2. |
| 6 | `key_scope` | `publisher`. |
| 7 | `public_key` | Canonical Base64 of the raw publisher key. |
| 8 | `ipns_id` | Canonical `k51…` derived from `public_key`. |
| 9 | `delegated_ipns` | Empty, or a canonical `k51…` distinct from `ipns_id`. |
| 10 | `files_digest` | Section 4.1. |
| 11 | `charts_digest` | Section 4.1. Never empty. |
| 12 | `signed_at` | `signed_at_epoch_ms`. |
| 13 | `sabun.base_id` | Empty when no base is declared. |
| 14 | `sabun.base_cid` | Empty unless the base is fixed. |
| 15 | `sabun.base_ipns` | Empty unless the base is dynamic. |
| 16 | `sabun.base_publisher_key_format` | The resolved format of section 2.5. Empty unless the base is dynamic. |
| 17 | `sabun.base_publisher_key` | The declared spelling. Empty unless the base is dynamic. |
| 18 | `sabun.overlay_mode` | `add_only` or `override`, or empty when no base is declared. |
| 19 | `sub_count` | Number of `subpackages`, `0` when absent. |

Then, for each subpackage in ascending order of `id`, emit seven frames. `sub.publisher_key_format` is the resolved format, so it is never empty for a dynamic child, and it is empty for a fixed or unresolved child.

```text
sub.id
sub.path
sub.cid
sub.ipns
sub.publisher_key_format
sub.publisher_key
sub.required
```

The final frame ends in `LF`. `payload_version` enters as the first line. `signature` contributes no frame. Sign these exact bytes directly with Ed25519 and do not prehash them.

## 5. Verification and trust continuity

### 5.1 Envelope checks and local states

Verification MUST reject an unsupported `payload_version`, unsupported algorithms or key formats, a non-`publisher` `key_scope` (`Package signing requires an offline publisher key`), non-canonical Base64, incorrect key or signature lengths, a non-canonical scalar, a derived identity mismatch, an invalid `delegated_ipns` or self-delegation (`Delegated IPNS must not equal publisher signer key`), a mismatch with any expected `delegated_ipns` (`Delegated IPNS mismatch`), a mismatch with any nonblank trusted key, or an invalid Ed25519 signature over the payload of section 4.2. Malformed input MAY raise an error instead of returning an invalid result. Neither outcome permits acceptance.

For each supplied expectation, `verifyEnvelope` MUST also check the package ID, `version`, `package_kind`, the expected `delegated_ipns` (distinct from `ipns_id`), the recomputed `files_digest` and `charts_digest`, the sabun base binding and the complete child list, all exactly. Child lists are compared with the order-insensitive rule of [Package Format section 6.5](./01-package-format-spec.md#65-subpackage-equality-samesubpackages). A null expectation omits that comparison. **Local and remote verification are unified.** Both supply the values that they derive from the TOML and from the recomputed digests, plus `expectedDelegatedIpns` when verifying an `ipns://<package-k51>` subscription. A mismatch is reported as `Signed version mismatch`, `Signed package_kind mismatch`, `Signed charts digest mismatch`, `Sabun binding mismatch`, `Delegated IPNS mismatch` or `Package id mismatch`.

The local authoring state is the first axis of the two-axis lifecycle model (section 6.5).

| `AuthoringState` | Meaning in `evaluateAuthoringState` |
| --- | --- |
| `DRAFT` | No regular root TOML file. |
| `INDEXED` | Root TOML exists and `chick-pkg-index.json` is absent or carries no `signature`. This is the unsigned state. There is no `UNSIGNED` enum value. |
| `SIGNED` | Local verification succeeds without an external trust anchor. Offline signing also reports this state. |
| `DIRTY` | The signature itself is valid but the current files, charts, base binding or subpackage declarations differ from what it signed (`Package files modified after signing (DIRTY)` or `Subpackage references modified after signing (DIRTY)`). Re-signing restores `SIGNED`. |
| `INVALID` | The signature cannot be trusted as written: it is corrupt or unparsable, uses an unsupported payload version, algorithm or format, has a malformed key or a signature that fails to verify, mismatches the package ID, signed version or package kind, or does not match a supplied trusted key. Re-signing restores `SIGNED`. |

`DIRTY` and `INVALID` are distinct. `DIRTY` means a genuine signature no longer covers the current files. `INVALID` means the signature record is unusable. A key-pair or trust failure never reports `DIRTY`. The existence checks use no-follow semantics. `verifyLocalPackage` scans first and returns invalid with `INDEXED` for a missing signature. Parse and I/O failures of the scan can propagate from the evaluator. An index or embedded signature that cannot be read or parsed yields `INVALID` with the failure message as the reason. The `verify-sig` CLI reports any caught verification error as `INVALID`. `SIGNED` alone gives no evidence that an upload succeeded.

### 5.2 Subscriptions and TOFU

A Client MUST evaluate a candidate record separately from the installed state.

1. **Two-layer trust selection for `ipns://<package-k51>`.** When the parsed IPNS target has kind `ipns` and begins with `k51`, treat that `k51...` as the **delegated package IPNS pointer** (`expectedDelegatedIpns`), NOT as the offline publisher signer:
   - **Layer 1 (delegation match):** `envelope.delegated_ipns` MUST equal `<package-k51>` AND `envelope.ipns_id` MUST NOT equal `<package-k51>` (rejecting self-delegation and replayed signatures signed for a different IPNS pointer).
   - **Layer 2 (publisher signature & TOFU):** `envelope.key_scope` MUST be `publisher`, the Ed25519 signature over the `chick-pkg-sig-v4` payload MUST verify under `envelope.public_key` / `envelope.ipns_id`, and `trustedSigner` comes from the record's `trustedIpnsId`. On the first valid sync (`trustedIpnsId` blank), TOFU pins `rec.trustedIpnsId = envelope.ipns_id`; every subsequent sync MUST reject any signer whose `ipns_id` differs from `rec.trustedIpnsId` (`Signer key changed from previously trusted IPNS ID`).
   DNSLink supplies no `expectedDelegatedIpns` and uses `rec.trustedIpnsId` for publisher continuity. A literal CID follows the snapshot rules below.
   - **No bypass.** Neither an IPNS name nor a DNSLink address exempts a generation from the signature, TOFU, rollback or same-timestamp equivocation checks.
2. Inspect the root listing. Sync, inspection and on-demand downloads request `resolve-type=false` and accept only canonical lowercase metadata files. Reject reserved case variants, directories and every retired metadata name ([Package Format section 1.2](./01-package-format-spec.md#12-selecting-a-representation)). For an unspecified metadata type, verify the candidate using UnixFS `files/stat` and fail if its type remains ambiguous. Child links alone cannot distinguish a multi-block file from a directory. A nonblank trust anchor requires a signature, even at an unchanged CID. Signed roots MUST be verified even on a cache hit. A package root without both metadata files MUST fail.
3. Read only `chick-pkg-index.json` and `chick-pkg.toml` (16 MiB cap each), apply the cross-checks of [Package Format section 6.3](./01-package-format-spec.md#63-cross-checks-and-derivation), recompute `files_digest` and `charts_digest` from the index and rebuild the signed payload. Installed files are fetched later and verified against the same descriptors during staging, so verification transfers no payload byte twice. A chart that is fetched MUST match both its SHA-256 and its MD5.
4. Verify the signature against the index root, both recomputed digests and the selected key, as in section 5.1. With an empty anchor, the first valid signature establishes the candidate pin.
5. If `authenticatedPackageId` is nonblank, the signed ID MUST equal it. The local subscription ID is a record key and need not equal the signed ID. If the prior `signedAtEpochMs` is **positive**, reject `signed_at_epoch_ms` strictly less than that value as a rollback. If it is **equal** to the prior value, the candidate is accepted only when it is the same root CID as the recorded `lastCid` or its `files_digest` equals the recorded `signedFilesDigest` and its `charts_digest` equals that of the stored generation. Otherwise the Client MUST reject it with `Signed package equivocation rejected: different digest at the same signed_at`. No clock freshness check or version ordering is required.
6. Record the verified `trustedIpnsId`, `keyScope`, `signedAtEpochMs`, `signedFilesDigest` and `authenticatedPackageId` on the candidate. Commit the candidate through [Sync, WAL and State](./04-sync-wal-and-state-spec.md). A failed verification MUST NOT advance the installed trust record.

This policy rejects unsigned downgrades, signer changes, authenticated ID swaps, timestamp regressions and two different releases that claim the same signing millisecond within the same retained record. A conforming Producer never emits a non-increasing `signed_at` for a package it republishes (section 6.5), so a legitimate update always carries a strictly later timestamp.

### 5.2.1 Snapshot and subscription trust

A subscription record carries a `source_kind` of `snapshot` or `subscription` ([Sync, WAL and State section 3.5](./04-sync-wal-and-state-spec.md#35-configtoml)). The kind MUST agree with the configured address. `snapshot` requires a literal CID, and `subscription` requires an IPNS name, a `k51…` key or DNSLink. A Client MUST fail synchronization with `Source kind does not match address` otherwise. The two kinds have separate trust models.

| Kind | Content identity | Signature | Trust history |
| --- | --- | --- | --- |
| `snapshot` | The CID itself. A fixed CID names exactly one tree. | MAY be absent from the index. A present signature MUST verify as in section 5.1. | None is carried across snapshots. When the resolved CID differs from the recorded one, the Client clears the recorded signer, authenticated ID, `signed_at`, digest and scope before verifying the new tree, so a different snapshot is never judged as a rollback or an equivocation of the previous one. |
| `subscription` | A mutable name that resolves to a new CID per release. | MUST be present (`Missing signature for trusted package` otherwise). | Section 5.2 applies in full: delegation to the package pointer where applicable, publisher TOFU, rollback, equivocation and package-ID continuity. |

A Client MUST NOT convert a stored record from one kind to the other implicitly. Synchronizing a configured kind that differs from the kind inferred from the recorded address fails with `Source kind changed; use explicit source conversion`. The delegated address is distinct from the pinned publisher. A change of signing identity fails the publisher check even when the pointer stays the same.

The explicit conversion (`PackageService.convertSubscriptionSource(id, newSource, newKind, newMode, confirmSignerChange)`, invoked by the GUI replace-subscription flow and not exposed as an RPC method or CLI command) MUST obey the following rules.

1. It MUST hold the data lock, MUST refuse while `tx.journal` exists (`Recover the pending transaction before converting a subscription`) and MUST reject a kind that disagrees with the new address or a null kind or mode (`Invalid source kind or mode`).
2. When `snapshot` is involved (switching to or from `snapshot`, or changing a `snapshot` CID), the conversion is a **trust reset** and MUST fail with `Snapshot source change requires confirmation` unless the caller passes `confirmSignerChange = true`. When both old and new kinds are `subscription` and the pointer changes to a different subscription address, the conversion MUST fail with `Package pointer change requires confirmation; the trusted publisher will be retained` unless `confirmSignerChange = true`, and retains the pinned publisher trust (`trustedIpnsId`, `authenticatedPackageId`, `signedAtEpochMs`, `signedFilesDigest`, `keyScope`) while clearing the old pointer's cached generation artifacts.
3. A `snapshot` trust reset rewrites the subscription row, deletes the per-subscription artifacts of [Spec 04 section 3.6](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts), clears the recorded signer, authenticated ID, `signed_at`, digest, delegation, source kind and scope, and clears `resolvedCid`, `resolvedAtEpochMs`, `pendingIndexCid` and `stale`. A `subscription`-to-`subscription` pointer change rewrites the subscription row, deletes the per-subscription artifacts, updates the recorded `address` and `sourceKind` and clears `delegatedIpns`, `resolvedCid`, `resolvedAtEpochMs`, `pendingIndexCid` and `stale`, while keeping the pinned publisher so the next sync still enforces the same publisher identity. Neither deletes installed files, pins or the recorded `lastCid`.
4. A mode-only change keeps the trust record. Equivalent spellings of the same package pointer do not establish a new signing identity.

### 5.2.2 Offline self-verification

`verifyOffline(id, mode)` verifies an installed package against its stored generation without contacting Kubo and without writing. It takes the data lock with the bounded backoff of [Sync, WAL and State section 2.6](./04-sync-wal-and-state-spec.md#26-data-locks-l1--l0) and fails if another operation still holds it afterwards. The modes are `FULL` (every indexed file), `NON_BGA` (skips files of category `bga`) and `INSTALLED_ONLY` (considers only recorded `MANAGED` files). The result status is one of `PASS`, `DRIFT`, `INCOMPLETE` and `FAIL`, reported with `detail` and the `driftFiles`, `missingFiles` and `tamperedFiles` lists. Verification has two stages.

**Stage 1: the stored generation.** The Client MUST read `<dataDir>/indexes/<id>.json`, take the embedded `signature` from the stored index and evaluate the following in order.

1. A missing stored generation, or one without an embedded `signature`, reports `INCOMPLETE` (`Missing signed generation`). This includes a generation that an older build stored with a separate signature file. The next successful sync replaces it.
2. A stored `signedFilesDigest` that differs from the embedded `files_digest` reports `INCOMPLETE` (`Index/signature generation mismatch`).
3. The signature MUST verify against the index `id`, `version` and `package_kind`, the `files_digest` **and the `charts_digest`** recomputed from the index, the stored package record's trusted publisher IPNS ID (`rec.trustedIpnsId`, falling back to `stored.signerIpnsId` only when verifying the envelope metadata), and the stored generation's recorded delegation (`rec.delegatedIpns`, or legacy `rec.address` when `rec.delegatedIpns` is blank on an older IPNS record) — NEVER by recomputing expected delegation from the current mutable `config.toml` subscription. A failure reports `FAIL` with the verification reason. Unparsable metadata reports `FAIL` (`Invalid signed metadata: …`).
4. A stored `signedAtEpochMs` or signer that differs from the envelope reports `INCOMPLETE` (`Signer metadata mismatch`). A missing package record, or a record whose nonblank `resolvedCid` differs from the stored root CID, reports `INCOMPLETE` (`Missing matching package state`).
5. A record whose trusted IPNS ID, authenticated package ID or signed digest differs from the envelope, or whose `signedAtEpochMs` is greater than the envelope's, reports `FAIL` (`Generation disagrees with trusted state`).

**Stage 2: installed bytes.** The Client MUST NOT consult the stat cache. It MUST read and hash each file in scope.

1. A recorded `installRoot` that differs from the current placement root reports `INCOMPLETE` (`Installation root changed`). A record in `RECOVERY_PENDING` or `CLEANUP_PENDING` reports `INCOMPLETE` (`Pending transaction`).
2. For each indexed file in scope, a file that is not recorded as `MANAGED` is skipped in `INSTALLED_ONLY` mode, is a *drift* entry when recorded `MODIFIED_BY_USER` or `USER_DELETED`, and is a *missing* entry otherwise. A `MANAGED` file with a blank recorded hash, or with a recorded hash that differs from the index while an index-only update is pending (`pendingIndexCid`), is *missing*. An absent file is *missing*. A file that is not a regular file, or whose SHA-256 or size differs from the index, is *tampered*.
3. In `INSTALLED_ONLY` mode, every recorded `MANAGED` path that the index does not list is *missing*.
4. The status is `FAIL` when any file is tampered, otherwise `INCOMPLETE` when any file is missing, otherwise `DRIFT` when any file drifted, otherwise `INCOMPLETE` when no file was checked, otherwise `PASS`.

### 5.3 Subpackage and sabun chains

`verifySubpackageChain` assumes an already verified parent. Find its signed reference with the requested child ID. An undeclared child MUST fail.

- **Fixed (`cid`).** Require the actual child CID to equal the signed `cid`. This check relies on the parent signature and requires no child signature.
- **Dynamic (`publisher_key` + `ipns`).** The parent names two different keys of the child: `publisher_key` is the child's offline `publisher` signing key and `ipns` is the child's online `package` pointer. Decode `publisher_key` under its signed `publisher_key_format` (section 2.5). Require `rawKey(publisher_key) != rawKey(ipns)` and a valid child signature, and require all of the following.

  ```text
  rawKey(child.signature.public_key) == rawKey(parent.publisher_key)
  child.signature.delegated_ipns     == parent.ipns
  child.id                           == parent.id
  ```

  Here `parent.*` means the fields of the parent's signed reference. The child's digests are recomputed from the actual child index as in section 5.2.
- **Unresolved.** Fail with `DRAFT`. The declaration establishes no child trust, and a publish rejects it.

**Sabun base.** The same rules apply to a `[sabun]` base binding. `base_cid` is the fixed form. `base_ipns` and `base_publisher_key` (with `base_publisher_key_format`) together are the dynamic form, with the same mutual exclusivity, the same key inequality and the same three equalities against `base_publisher_key`, `base_ipns` and `base_id`.

Clients MUST NOT infer verification of descendants from one successful link. In `v0.1.0` chain verification is a library operation. Remote sync checks the parent's declarations and excludes declared child trees without automatically syncing them.

### 5.4 On-demand requests

For a fetched base package, the Client MUST use the same trust selection, required-signature check, index verification and rollback rules before applying the package. For `ipns://<package-k51>`, apply both layers of `syncOne` (section 5.2). Require a valid `chick-pkg-sig-v4` signature with `delegated_ipns` equal to the pointer, then verify the distinct offline publisher against any prior record pinned for the same `delegatedIpns` pointer (carrying publisher TOFU, rollback floor, and package-ID continuity across CID updates for that IPNS pointer) or apply publisher TOFU on first use. Base and append requests use the same metadata probe as subscription sync (§5.2 item 2). A package root is read as in section 5.2 item 3. The local record and folder are named `cid-` plus the first 16 characters of the resolved CID (or the entire CID if shorter), and persist `delegatedIpns` and `sourceKind`.

An existing local chart match can satisfy the request without a remote fetch. Requested chart matching uses SHA-256 when supplied, otherwise MD5. For a base request without an append, a match MUST exist among staged or surviving local charts before commit. For the separate append path (`appendIpfsHint`), if the fetched append root is a package, the Client MUST apply the cross-checks of section 5.2 item 3 and verify a present signature before staging; in all cases, append MUST refuse to write any reserved metadata name ([Package Format section 1.1](./01-package-format-spec.md#11-the-2-file-package-root)) or to overwrite already-managed files, and MUST preserve existing files when `preserveOrig` is enabled. See [Host Protocol](./03-host-protocol-spec.md).

### 5.5 Clean v3 to v4 cut

Packages signed with `chick-pkg-sig-v3` in a separate `chick-pkg-sig.json` are not supported by `v0.1.0`.

1. A Client MUST NOT convert such a package, read its `chick-pkg-sig.json` as a trust source or fall back to `chick-pkg-sig-v3`.
2. When a remote root contains `chick-pkg-sig.json`, `inspect`, `sync` and `download` MUST fail closed with an explicit, localized republish guidance, called the **`v3 unsupported; republish with v4`** message in this suite. The CLI, the GUI and the protocol use the same message. It MUST be distinct from the errors for a missing signature, an invalid signature and a connectivity failure. It states that the package uses the unsupported signature format v3, that the publisher must republish it with signature format v4 (`v0.1.0` or later), and that installed files are untouched. The reference texts are:

   | Locale | Text |
   | --- | --- |
   | `en` | `This package uses the unsupported signature format v3. Ask the publisher to republish it with signature format v4 (chick-pkg v0.1.0 or later). Files that are already installed were not changed.` |
   | `ja` | `このパッケージは、サポートされていない署名形式 v3 を使用しています。発行者に署名形式 v4（chick-pkg v0.1.0 以降）での再公開を依頼してください。インストール済みのファイルは変更されていません。` |
   | `ko` | `이 패키지는 지원하지 않는 서명 형식 v3을 사용합니다. 발행자에게 서명 형식 v4(chick-pkg v0.1.0 이상)로 다시 게시해 달라고 요청하세요. 이미 설치된 파일은 변경되지 않았습니다.` |

3. The refusal changes nothing. Installed files, the subscription entry, the pinned TOFU publisher (`trustedIpnsId`) and the recorded `signedAtEpochMs` are preserved.
4. When the publisher republishes with the **same publisher key**, the next sync is a normal update: the pinned signer matches and the newer `signed_at_epoch_ms` passes the rollback check. A republish with a different key is a signer change and is refused as usual.

This refusal is a format decision and not a connectivity failure. It MUST NOT be converted into the offline `stale` state. Legacy difficulty-table song directories without any package metadata are unaffected ([Package Format section 1.2](./01-package-format-spec.md#12-selecting-a-representation)).

## 6. Private key export and publication

Only Tier 2 `package` keys are eligible for Kubo private-key export and IPNS name publication. Tier 1 `publisher` keys MUST NEVER leave `<dataDir>/keys/` (`Publisher keys are offline-only and cannot be imported to Kubo`).

### 6.1 Transport and target approval

The Kubo **PeerID** identifies the receiving node. It is distinct from both the offline publisher's **signer IPNS ID** and the online package key's **delegated IPNS ID**. A Producer MUST check both identities at their respective steps. The following rules apply to direct `package`-key import (`key-import-kubo`) and automatic `package`-key import for IPNS publication.

1. Use an HTTP or HTTPS endpoint with a host and no URI credentials. Automatic local-only configuration rejects non-loopback endpoints. Loopback means case-insensitive `localhost` or a numeric IP literal recognized as loopback by the reference. Other hostnames do not qualify by resolving to a local address.
2. For non-loopback private-key transfer, require **HTTPS and a nonempty Bearer token**. The TOML setting `[kubo].auth_token_env` names the environment variable containing the token. Never send a Bearer token over remote plain HTTP. The import transport MUST enforce this restriction even with explicit approval. The reference HTTP client does not follow redirects.
3. Query Kubo's key list by the package key's Kubo-safe `kuboKeyName`. If the existing ID matches the local package key's `ipns_id`, reuse that key without exporting private material. A different ID under the same name MUST stop publication or import.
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

After approval, send the section 2.3 PEM of the `package` key as multipart field `file` with filename `key.pem` to `/api/v0/key/import` with `arg` set to the key's `kuboKeyName` and `format=pem-pkcs8-cleartext`. Require HTTP 200 and a nonblank JSON `Id` exactly matching the package key's `ipns_id`. Errors MUST NOT echo the response body, which could contain private material.

For direct import, after success with a known confirmed peer, save it as `lastActivePeerId` and clear `keyExportPendingPeerId` only if equal to that peer. For automatic import the same update occurs after successful name publication. In both cases the reference records `sync_state = SYNCED_KUBO` and updates `last_used_at_epoch_ms` in `<keyId>.meta.json`. Unknown-peer approval and reuse of an existing key do not clear a pending ID.

### 6.3 Two-stage publish and upload consistency

The publisher MUST reject a package directory and data directory that overlap in either direction (section 5.1 of the [Package Format](./01-package-format-spec.md#51-boundaries-and-two-tier-ignores)) and MUST reject a package with an unresolved subpackage or sabun base. A publish then runs in this order.

**Stage A: prepare locally.** No step of this stage writes `state.json` or a key record.

1. `checkBinding`: a read-only check that the selected `package` IPNS key is unbound or already bound to this package ID, and that no other key is bound to it. A conflict stops the publish before anything is signed.
2. Scan the folder and validate the schema, paths and charts.
3. Compute `files_digest` and `charts_digest`.
4. Read the existing `chick-pkg-index.json` first. Reuse its signature when the package is unchanged (section 6.5). Otherwise sign with a monotonic `signed_at`.
5. Write `chick-pkg-index.json`, including the embedded `signature`, in a **single atomic replacement**. An index over 16 MiB is refused (`Package index exceeds size limit`).
6. Re-read the written file and verify it against the scan and the selected publisher key (`Signature self-verification failed` otherwise).

**Stage B: commit.**

7. Under `L0`, `bindPackageId` re-checks and commits the binding of the `package` key.
8. Upload to Kubo, verify the transmitted bytes as below, then persist the CID, pin and MFS link.
9. Publish to IPNS when requested.

A failed signing or self-verification MUST NOT mutate `state.json` and MUST NOT bind the package key. A failure after step 7 does not undo a successful binding.

The upload sends the sorted classified paths plus `chick-pkg-index.json` as one streamed multipart request with `pin=false` and the import parameters of [Package Format section 7.1](./01-package-format-spec.md#71-unixfs-parameters). Nothing is pinned by the upload itself. While streaming, the sender computes a SHA-256 and a byte count for every file it actually transmits (`MultipartDirectoryStream`). After Kubo returns the root CID the publisher MUST verify, from those transmitted values rather than from a second disk scan:

1. the CID matches the producer root grammar of [Package Format section 7.2](./01-package-format-spec.md#72-cid-grammar) and decodes, and the stream finished every file (`Incomplete directory upload` otherwise);
2. for every indexed file, the transmitted SHA-256 and size equal the scanned values (`Package changed while uploading: <path>` otherwise);
3. the transmitted SHA-256 and byte count of `chick-pkg-index.json` equal those of the text that passed self-verification in step 6 (`Index changed while uploading` otherwise).

This closes the time-of-check/time-of-use gap between signing and upload: the signed digests, the bytes sent and the returned CID describe the same snapshot. A mismatch MUST stop the operation before any pin, MFS link or state record is written. The checks do not verify a separate download of the returned CID.

After verification the publisher takes the data lock and, inside it, re-reads the state and applies the republication guard (section 6.6). It then commits, as one critical section, the recursive `pin/add` of the new root, release of the previous root's pin, the MFS link and the `state.json` record. A failure of any step is compensated: the previous pin and link are restored and a pin the failed attempt newly created is removed, without touching pins that existed before or that another owner holds. An upload that fails or is cancelled therefore leaves no unreferenced pin. Disabling seeding and MFS (`--no-mfs`) skips the pin and the link but still records the CID.

The CID and publication record are committed **before** any optional IPNS publication. An IPNS error after upload leaves a partial result whose reason is one of `CANCELLED`, `REMOTE_OUTCOME_UNKNOWN` (the request was sent and the response was lost, so the name may or may not be updated) or `FAILED` (section 6.5). A retry via `publishIpnsOnly` MUST validate the CID, require that the stored publication record for the package ID has exactly that CID, matching `ipnsId` and `ipnsKeyId`/`ipnsKeyName`, and require a Tier 2 `package` key bound to that package ID. A stale CID or mismatched key is refused with `Refusing stale IPNS publish for <id>` or `Refusing IPNS publish with mismatched key`. The retry uses the same export boundary.

**Lock ordering and pending IPNS.** IPNS publication takes the per-IPNS-ID lock `L1` (keyed by the delegated package key's `ipns_id`) before any data-lock (`L0`) section, and `name/publish` runs outside `L0`; two publications of one IPNS ID are serialized while different IDs proceed in parallel ([Sync, WAL and State section 2.6](./04-sync-wal-and-state-spec.md#26-data-locks-l1--l0) and [section 4.4](./04-sync-wal-and-state-spec.md#44-seeding-policies-and-pin-replacement)). A publication whose CID is committed with a delegated `ipnsId` (`!ipnsId.isBlank()`) but not yet published to IPNS keeps `ipnsPublished = false`, including after a transient `name/publish` failure or a lost response, and a reconcile reports it as `IPNS_PENDING` ([Spec 04 §5.1](./04-sync-wal-and-state-spec.md#51-planes)). CID-only publications (`ipnsId = ""`) are never reported as `IPNS_PENDING`. The Client records `ipnsPublished = true` only if the stored publication still carries the CID and delegated IPNS key that were published. If a newer CID was committed meanwhile, the older attempt leaves the newer record pending and emits the warning `IPNS_STALE`.

### 6.4 Key scope and 2-tier delegation eligibility

The two key tiers have strictly disjoint duties:

| Key tier (`key_scope`) | Sign packages | Export/import to Kubo | Direct package IPNS publication |
| --- | --- | --- | --- |
| Tier 1 `publisher` (offline) | **Allowed** for any number of packages (CID-only or delegating to a Tier 2 `package` key via `delegated_ipns`). | **Rejected** (`Publisher keys are offline-only and cannot be imported to Kubo`). | **Rejected** (`IPNS publishing requires a package key`). |
| Tier 2 `package` (online) | **Rejected** (`Package signing requires an offline publisher key`). | **Allowed** (with section 6.1 transport & peer gates). | **Allowed**, for the single bound package only (`--ipns --ipns-key <pkg>` or `publish-ipns-only --ipns-key <pkg>`). |

A `package` key may be bound to a package ID at generation (`--bind-package <id>`) or on first delegation. Both `--cli sign --ipns-key` and IPNS publication MUST run `checkBinding` before signing and commit `bindPackageId` for the package ID only after self-verification succeeds (section 6.3). A different package key bound to that ID MUST prevent binding, including at generation or recovery import. Binding holds the data lock (`L0`), reloads and re-verifies the key pair, requires scope `package`, and rewrites `<keyId>.json` and `<keyId>.meta.json` as separate replacements with `bound_package_id`. It MUST fail with `Key already bound to <id>` when a different ID is already recorded, and MUST fail with `Keystore key changed` if the reloaded key's IPNS ID differs. The bound ID appears as `bound_package_id` in public key records and is never a secret.

### 6.5 Signature reuse, monotonic time and lifecycle states

**Reuse.** A publish MUST NOT re-sign an unchanged package. It MAY reuse the `signature` of the existing `chick-pkg-index.json` only when that index parses, was made by the selected offline `publisher` key (same `public_key`, `ipns_id`, `key_algo`, `key_format`, `key_scope = publisher`, and matching `delegated_ipns` — empty for CID-only or equal to the selected `package` key's `ipns_id` for IPNS-delegated publish), and verifies as `SIGNED` against the current scan, that is, the same `id`, `version`, `package_kind`, `delegated_ipns`, `files_digest`, `charts_digest`, sabun binding and subpackages (compared with `sameSubpackages`) ([section 5.1](#51-envelope-checks-and-local-states)). Reuse keeps `signed_at` and therefore the CID stable. Switching between CID-only and IPNS-delegated publishing, or changing the delegated `package` key, changes `delegated_ipns` and therefore produces a new signature. The publisher re-signs instead when the reused `signed_at` is older than the last recorded publication's `signedAtEpochMs`, or equals it while the digest differs from the recorded `publishedFilesDigest`.

**Monotonic `signed_at`.** When a new signature is made, `signed_at_epoch_ms` MUST be `max(now, previous + 1)`, where `now` is the current wall-clock time in milliseconds and `previous` is the larger of the last recorded publication's `signedAtEpochMs` and the timestamp of the signature in a readable existing `chick-pkg-index.json` (an unreadable index is ignored and repaired by signing again). The signer MUST fail with `Signature timestamp overflow` if `previous` is the maximum 64-bit value. A clock that moves backwards therefore cannot make a legitimate update look like a rollback, and two signatures of one package never share a timestamp.

**Self-verification.** After writing the index the signer MUST re-read and re-parse the file, require it to equal the document it created and verify the package against the selected key's IPNS ID. Otherwise it fails with `Signature self-verification failed`.

**Two-axis state model.** Local authoring and remote publication are independent. A package can be locally `DIRTY` while its last upload is `PUBLISHED_IPNS`.

| Axis | Values | Defined by |
| --- | --- | --- |
| Local authoring (`AuthoringState`) | `DRAFT`, `INDEXED`, `SIGNED`, `DIRTY`, `INVALID` | Current files against the embedded `signature` (section 5.1). Files excluded by the ignore rules never cause `DIRTY`. |
| Publication (`PublishState`) | `UNPUBLISHED`, `UPLOADING`, `CID_COMMITTED`, `PUBLISHED_CID`, `PARTIAL_CID_ONLY`, `PUBLISHED_IPNS` | The recorded publication and the IPNS outcome. |

Publication transitions are `UNPUBLISHED → UPLOADING` when an upload starts, `UPLOADING → CID_COMMITTED` after the pin, MFS link and state record are committed (section 6.3), then `CID_COMMITTED → PUBLISHED_CID` when no IPNS publication was requested, `→ PUBLISHED_IPNS` when it succeeded, or `→ PARTIAL_CID_ONLY` when it failed. `PARTIAL_CID_ONLY → PUBLISHED_IPNS` follows a successful `publishIpnsOnly`. A failed or cancelled upload before the commit leaves the previous publication state unchanged.

A partial failure carries a `PublishOutcomeReason`. `OK` is the success value. `CANCELLED` means the operation was cancelled. `REMOTE_OUTCOME_UNKNOWN` means the IPNS request was sent but no usable response arrived, so the remote name may or may not have changed. `FAILED` covers every other error, such as a rejected response. A refused connection and a cancellation are not reported as unknown. The partial result still contains the committed CID.

### 6.6 Republication guard and IPNS publication

**Change protection.** A first CID-only → IPNS promotion with the same publisher and folder and no previously delegated key needs no `--allow-republish-change`. For an existing publication, changing the folder, publisher or established delegation requires that flag (`Changing publication key or folder requires --allow-republish-change`). Compare the actual publisher `signerIpnsId` and delegated `ipnsId` against the stored identities in addition to local key identifiers. Reusing a name or key ID MUST NOT conceal a changed k51. The flag does not waive the one-to-one binding rule. The guard is evaluated before signing and again under the data lock. While holding the lock, the publisher also MUST refuse with `A newer publication was committed during upload` if another publication of the same package ID has since recorded a later `signedAtEpochMs`, or the same one with a different digest.

**Publication record.** The record stores, in addition to the CID and delegated `ipnsId` (empty for CID-only releases), the publisher's `keyId`, `keyName` (display name), and `signerIpnsId`, the delegated package key's `ipnsKeyId` and `ipnsKeyName`, plus `publishedFilesDigest`, `signedAtEpochMs`, and `cidProfile` (`unixfs-v1-2025`, [Package Format section 7.1](./01-package-format-spec.md#71-unixfs-parameters)). `lastSignerIpnsId` and `lastPublishedIpnsId` keep the identities of the last committed signer and the last delegated pointer, so the guard still detects a change after an intermediate CID-only release. These are additive fields ([State](./04-sync-wal-and-state-spec.md)).

**IPNS publication.** Publication to a delegated package IPNS name MUST be serialized per package IPNS ID (`L1`), across processes and under `L0` when the record is updated. The publisher first lists Kubo's keys. A key named `ipnsKey.kuboKeyName()` with a different ID MUST stop publication (`Kubo already has a different key named '<kuboKeyName>'`). An absent `package` key is imported under section 6.1. It then publishes `/ipfs/<cid>` with the lifetime option (default `8760h`). A request that fails before a response arrives is reported as `REMOTE_OUTCOME_UNKNOWN` (section 6.5). The response MUST contain a nonblank `Name` (`Missing published IPNS name`), and that name MUST equal the package key's `ipns_id` (`Published IPNS name does not match signing key`). A response that contains a `Value` MUST report exactly `/ipfs/<cid>` (`Published IPNS value does not match requested CID`). Only then is the record marked `ipnsPublished`.

## 7. Interoperability vector

Use the deterministic [RFC 8032](https://www.rfc-editor.org/rfc/rfc8032) test vector 1 key pair for the offline `publisher` signer (32-byte seed `9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60`, 32-byte raw public key `d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a`, Base64 `11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=`, derived `ipns_id` `k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq`).

The package has one chart and the root TOML. File `s/a.bms` consists of ASCII `abc` without a newline and is a `chart`. File `chick-pkg.toml` consists of the following UTF-8 lines, each terminated by LF, with no BOM or blank lines. Both have `preserve = false`. The child pointer is derived from the RFC 8032 test vector 3 public key `fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025`. The TOML omits `publisher_key_format`, while the index and the signed payload carry the resolved `libp2p-key-cidv1`. The child directory need not exist to compute the parent signature. When extracting the vector from a Markdown checkout, use LF for the TOML and payload even if the surrounding document uses CRLF.

```toml
schema = 1
id = "demo"
version = "2026-1-5-r1"
package_kind = "pack"
[sabun]
org_md5 = ["d41d8cd98f00b204e9800998ecf8427e"]
[[subpackages]]
id = "art"
path = "絵"
ipns = "k51qzi5uqu5dmgzhp7n1yf37vqiaa9120i9f52c67s2jjxkghlckplsbn0jrxh"
publisher_key = "k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq"
required = true
```

| File | Bytes | SHA-256 |
| --- | ---: | --- |
| `chick-pkg.toml` | 333 | `ce8e2692668a8d625467e7d4d61f02bedff58cc25b7a7553f2f20588f66ccfd0` |
| `s/a.bms` | 3 | `ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad` |

The MD5 of `s/a.bms` is `900150983cd24fb0d6963f7d28e17f72`. The digests are `files_digest` `48084f9345123155a630e8d2989ecea691ad79b6e7d356d14811ceef034e23f3` and `charts_digest` `a9fb6908e682bf568f55b5b528a2a5c27302e52c868f821611bab18c08c53f1d`.

The following CID-only `chick-pkg-index.json` MUST verify. Local verification of the matching folder reports `valid = true`, `reason = OK` and `authoring_state = SIGNED`.

```json
{
  "schemaVersion": 1,
  "id": "demo",
  "version": "2026-1-5-r1",
  "package_kind": "pack",
  "toml": {"path":"chick-pkg.toml","fileSize":333,"sha256":"ce8e2692668a8d625467e7d4d61f02bedff58cc25b7a7553f2f20588f66ccfd0","category":"other","preserve":false},
  "charts": [
    {"path":"s/a.bms","md5":"900150983cd24fb0d6963f7d28e17f72","sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","org_md5":["d41d8cd98f00b204e9800998ecf8427e"]}
  ],
  "files": [
    {"path":"s/a.bms","fileSize":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","category":"chart","preserve":false}
  ],
  "subpackages": [
    {"id":"art","path":"絵","ipns":"k51qzi5uqu5dmgzhp7n1yf37vqiaa9120i9f52c67s2jjxkghlckplsbn0jrxh","publisher_key":"k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq","publisher_key_format":"libp2p-key-cidv1","required":true}
  ],
  "signature": {
    "payload_version": "chick-pkg-sig-v4",
    "key_algo": "ed25519",
    "key_format": "pem-pkcs8-cleartext",
    "key_scope": "publisher",
    "public_key": "11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
    "ipns_id": "k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq",
    "files_digest": "48084f9345123155a630e8d2989ecea691ad79b6e7d356d14811ceef034e23f3",
    "charts_digest": "a9fb6908e682bf568f55b5b528a2a5c27302e52c868f821611bab18c08c53f1d",
    "signed_at_epoch_ms": 1700000000000,
    "signature": "ZzIm+PBu+IvwMbDk5LPcE0q4U1RMTay62pp/RHYTzD4ht2AiZ2JE/e/X6gs7wJlbANJ5igr5hyml25E2yXWpBQ=="
  }
}
```

The canonical payload is **902 bytes**, including the LF after the last line. Its SHA-256 for diagnostics is `25af0678a51ab98da267efb9033383604e11747445f9128f78525fdead212352`. Verify the signature over the payload itself.

```text
chick-pkg-sig-v4
id=4:demo
version=11:2026-1-5-r1
package_kind=4:pack
key_algo=7:ed25519
key_format=19:pem-pkcs8-cleartext
key_scope=9:publisher
public_key=44:11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=
ipns_id=62:k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq
delegated_ipns=0:
files_digest=64:48084f9345123155a630e8d2989ecea691ad79b6e7d356d14811ceef034e23f3
charts_digest=64:a9fb6908e682bf568f55b5b528a2a5c27302e52c868f821611bab18c08c53f1d
signed_at=13:1700000000000
sabun.base_id=0:
sabun.base_cid=0:
sabun.base_ipns=0:
sabun.base_publisher_key_format=0:
sabun.base_publisher_key=0:
sabun.overlay_mode=0:
sub_count=1:1
sub.id=3:art
sub.path=3:絵
sub.cid=0:
sub.ipns=62:k51qzi5uqu5dmgzhp7n1yf37vqiaa9120i9f52c67s2jjxkghlckplsbn0jrxh
sub.publisher_key_format=16:libp2p-key-cidv1
sub.publisher_key=62:k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq
sub.required=4:true
```

**Delegated IPNS variant.** Adding `"delegated_ipns": "k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw"` to the signature object (RFC 8032 test vector 2 public key `3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c`) changes frame 9 to `delegated_ipns=62:k51qzi5uqu5dhpjot0f7ncinr7yh3njwtxy129qjgpbdu9rydw02vtek4g2ubw`. The payload is then **965 bytes** with SHA-256 `e7f2e94197aa6c89a73c9c5bf58db9a047c61f9bda73b201d8d5cd6d84ec5c76` and Ed25519 signature `QZ8DzbGf638qdrD5xvOTiJVOUrC2LA1+kZuWqnrjn2dHHFXZwqptbl7Vgbnujjz2iU0X2AYP9Enm8RsdlHcACQ==`. Verifying with that pointer as `expectedDelegatedIpns` MUST succeed, while supplying `expectedDelegatedIpns = ipns_id` MUST fail with `Delegated IPNS must not equal publisher signer key`.

**Publisher key formats.** The three accepted spellings of the signer key above MUST decode to the same 32 raw bytes.

| `publisher_key_format` | `publisher_key` |
| --- | --- |
| `libp2p-key-cidv1` | `k51qzi5uqu5dljtg5upm7x7ugan9lql3ewyknv4r4mhhkwzn8n7cnbd1unfwgq` |
| `ed25519-raw-b64` | `11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=` |
| `multikey` | `z6MktwupdmLXVVqTzCw4i46r4uGyosGXRnR3XjN4Zq7oMMsw` |

**Negative checks.** Each of the following MUST fail.

| Change | Expected result |
| --- | --- |
| `sub.required=4:true` to `sub.required=5:false`, or any other change of a signed value | Signature verification fails. |
| `s/a.bms` becomes `abc` followed by LF | Digest mismatch (`authoring_state = DIRTY`). |
| `org_md5` is removed from the `charts[]` entry of the index | `charts_digest` mismatch, online and offline. |
| The required `key_format` member is missing, or a member `schema` or `expires_at_epoch_ms` is added to `signature` | Rejected before the signature is evaluated. |
| `payload_version` is `chick-pkg-sig-v3` | Rejected as unsupported. |
| `public_key` without its final `=` | Rejected as non-canonical Base64. |
| A reference key from the table above under either of the other two formats, or `ipns://` before the `k51…` | Rejected. |
| The `multikey` above with `1` inserted after `z`, with the codec prefix `ec 01`, or with a payload that is not 34 bytes | Rejected. |
| The reference in the index respelled as the equivalent `multikey` without signing again | Signature verification fails. |
| An installed timestamp of `1700000000001` | Remote rollback rejection, even though the signature remains valid. |

See also the [publishing guide](../docs/publishing.md).

## 8. Deferred trust documents

Four trust features are deferred to `v0.1.x`. Each will be an **orthogonal, standalone signed document**. None of them changes or extends `chick-pkg-sig-v4`.

| Document | Purpose |
| --- | --- |
| Key rotation | A publisher hands over to a new offline signing key. |
| Revocation | A signing key or a release is declared no longer valid. |
| Delegation record | An authorization of a package pointer that is managed apart from a release. |
| Identity statement | A binding of a publisher key to an external identity. |

Every such document MUST be bound to a `package_id`, and their precedence MUST be deterministic when several apply. Until they are specified, a `v0.1.0` Client MUST NOT interpret any file, field or extension as one of them. In particular, `chick-pkg-sig-v4` has no expiry, rotation or extension fields, and a changed publisher key is a signer change that requires the explicit procedure of section 5.2.1.
