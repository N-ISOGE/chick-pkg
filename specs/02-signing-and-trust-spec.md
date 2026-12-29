# Signing and Trust

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-02` |
| Status | Draft / Implemented in v0.1.0 |
| Schema Versions | `chick-pkg.sig.json` `schema = 1` (`SIG_SCHEMA = 1`) · signing payload v2 · generated key record `schema = 1` |
| Reference Implementation | chick-pkg v0.1.0 (Java 17), [ChickPkgKeyStore](../src/main/java/chickpkg/crypto/ChickPkgKeyStore.java), [PackageSigner](../src/main/java/chickpkg/crypto/PackageSigner.java), [PackagePublisher](../src/main/java/chickpkg/pkg/PackagePublisher.java), [PackageService](../src/main/java/chickpkg/pkg/PackageService.java), [ChartDownloadService](../src/main/java/chickpkg/pkg/ChartDownloadService.java), [KuboClient](../src/main/java/chickpkg/ipfs/KuboClient.java) |

## 1. Scope and threat model

The uppercase keywords MUST, MUST NOT, SHOULD, SHOULD NOT and MAY have the RFC 2119 meanings defined in the [suite index](./README.md). This specification defines the bytes a Producer signs, the evidence a Client verifies and the conditions for sending a private key to Kubo.

A valid signature binds a package ID, version, key descriptors, signer identity, file index digest, timestamp and subpackage declarations to an Ed25519 key. The [Package Format](./01-package-format-spec.md) defines the index. TOML bytes enter the digest as a file. For an explicit JSON index, the signature covers the selected fields below. It does not independently authenticate the JSON serialization, display name, `subscription`, `charts` or unlisted files.

Clients MUST distinguish signature validity from trust in the signer. A first signature without an external key establishes trust on first use (TOFU). It cannot establish who controls that key. Continuity depends on retaining the corresponding local state. A signature supplies neither confidentiality nor proof of availability, wall-clock accuracy or publication to IPNS.

An unsigned legacy plain tree has **no verified package signer**. The same applies to unsigned TOML or JSON accepted without a trust anchor. File hashes and requested chart matches alone MUST NOT be treated as publisher authentication. Clients MUST NOT fall back to unsigned processing after a signature verification failure.

## 2. Cryptographic identity

### 2.1 Generation, storage and scope

A Producer MUST generate an Ed25519 key pair. The reference takes the last 32 bytes of the generated X.509 public-key encoding as the raw public key `P`. For verification it constructs the X.509 encoding by prefixing `P` with hexadecimal `30 2a 30 05 06 03 2b 65 70 03 21 00`. Public keys and signatures use standard basic Base64, with padding on output and no line wrapping.

The reference stores UTF-8 JSON in `<dataDir>/keys/<name>.json`. Trim the name and require a full match of `[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}`. Apply the package path containment and link checks to the key directory and entry. Generation MUST hold the data lock and MUST NOT replace an existing entry. The reference creates a new temporary file, requests owner-only read/write permissions where POSIX permissions are supported, forces the data and moves it without replacement.

| Generated member | Value |
| --- | --- |
| `schema`, `name` | Integer `1` and the validated key name. |
| `key_algo`, `key_format` | `"ed25519"` and `"pem-pkcs8-cleartext"`. |
| `key_scope` | `"publisher"` by default, or `"package"`. |
| `public_key`, `ipns_id` | Base64 of `P` and the identity from section 2.2. |
| `private_key_pkcs8` | Base64 of unencrypted PKCS#8 DER. This field MUST stay out of public records and envelopes. |
| `created_at_epoch_ms` | Creation time in milliseconds since the Unix epoch. |

On load, the reference obtains the name from the lookup, accepts legacy `algorithm` as fallback for `key_algo`, defaults the algorithm and format as above, and defaults a missing creation time to zero. It rejects unsupported algorithms and requires `public_key`, `private_key_pkcs8` and `ipns_id`. It recomputes the `k51...` CIDv1 from the decoded public key (section 2.2) and rejects the entry unless it exactly matches the stored `ipns_id`.

The loader defaults a missing or blank `key_scope` to `publisher`. Otherwise it trims and lowercases the value and rejects anything other than `publisher` or `package`. Loading does not validate the stored schema or prove that the private key matches the public key. Signing decodes the private DER and uses an Ed25519 PKCS#8 key factory.

A `publisher` key MAY sign multiple packages. A `package` key is intended for one package. The scope field alone does not enforce exclusive use of that key for a particular ID. An omitted or blank TOML scope inherits the chosen key's scope. Signing MUST fail if an explicit scope differs.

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

For Kubo import, decode `private_key_pkcs8` to DER and use the PEM label `PRIVATE KEY`. Emit the ASCII line `-----BEGIN PRIVATE KEY-----`, the Base64 body wrapped at 64 characters, and the line `-----END PRIVATE KEY-----`. Terminate every line, including the final line, with one LF. The export is cleartext. Section 6 governs delivery.

## 3. Signature envelope — `chick-pkg.sig.json`

Producers MUST write the signature envelope as a JSON object in valid UTF-8 at the package root. In the reference implementation, local reads fail on invalid UTF-8. For remote reads, `KuboClient.catString` replaces malformed byte sequences with U+FFFD before parsing. Remote envelope reads are capped at 16 MiB.

Apply the [strict JSON and integer rules](./01-package-format-spec.md#31-json-profile-and-root), including duplicate-key rejection at every depth and full-width schema comparison. The table describes Producer output and the reference reader's compatibility defaults. A required text value MUST be a nonblank string and is retained without trimming.

| Member | Type | Requirement or read behavior |
| --- | --- | --- |
| `schema` | integer | Required, exactly `1`. The payload version is separate. |
| `id` | string | Required text. Match the expected package ID during verification. |
| `version` | string | Default `""`. Preserve exactly. |
| `key_algo` | string | Default `"ed25519"`. Trim and lowercase with `Locale.ROOT` before signing or verifying. Verification MUST reject other algorithms. |
| `key_format` | string | Default `"pem-pkcs8-cleartext"`. Trim before signing or verifying. Preserve case. The verifier applies no separate format allowlist. |
| `key_scope` | string | Default `"publisher"` if absent or blank. Trim and lowercase, then require `publisher` or `package`. |
| `public_key` | string | Required text. Basic Base64 of the 32-byte raw Ed25519 key. |
| `ipns_id` | string | Required text. Derived identity from section 2.2. |
| `files_digest` | string | Required text. Producers emit the 64 lowercase hex digits from section 4.1. Verification compares the computed digest ignoring case. |
| `subpackages` | array | Emit the child objects below. Defaults to `[]`. |
| `signed_at_epoch_ms` | integer | Signing time in Unix epoch milliseconds. Missing or non-integer typed value becomes `0` on read. |
| `signature` | string | Required text. Basic Base64 of the 64-byte Ed25519 signature. |

The parser uses defaults for wrong-type optional fields. It does not apply the TOML ID regex or validate digest syntax at parse time. When reconstructing the signed payload, verifiers MUST use the normalized `key_algo` and `key_format` and preserve the original Base64 and digest spellings.

Each emitted child object contains `id`, `path` and a derived `mode`. Include `cid`, `ipns` and `public_key` only when nonempty. Mode is `pinned` for a nonblank CID, `dynamic` for a nonblank dynamic selector without a pin, otherwise `unresolved`. The reader skips non-object array items, takes missing or non-string child fields as empty strings, and ignores `mode`. It does not trim or normalize these five strings again. A verifier MUST derive the mode from the selectors. Unknown envelope members contribute no signed bytes.

## 4. Normative byte encodings

### 4.1 `files_digest`

Use the [normalized file index](./01-package-format-spec.md), before any client-side BGA exclusion. The key of each entry is its normalized relative path. Sort keys in ascending Java `String.compareTo` order (lexicographic unsigned UTF-16 code units, case-sensitive). Do not sort by locale, by case-folded names or by encoded UTF-8 bytes.

Initialize a single SHA-256 context. For each sorted key, skip it if the **entire key** equals `chick-pkg.sig.json` ignoring case. Append the following record for its entry, with no added spaces. Here `||` means concatenation, `NUL` is byte `00` and `LF` is byte `0a`.

```text
UTF8(path) || NUL || ASCII(decimal(fileSize)) || NUL ||
ASCII(lowercase(sha256)) || NUL || ASCII(category) || NUL ||
ASCII(preserve) || LF
```

`fileSize` is the decimal byte count with no leading zeros except `0` itself. `sha256` is the hexadecimal SHA-256 of the file bytes. `category` is exactly `chart`, `audio`, `bga` or `other`. `preserve` is `true` or `false`. Include the last LF. Finalize once and encode the 32 digest bytes as lowercase hexadecimal. An empty set hashes the empty byte string.

### 4.2 Canonical signing payload v2

Signers MUST sign the normalized values from section 3. Before computing frame lengths, trim and lowercase `key_algo` with `Locale.ROOT` and trim `key_format` without changing its case.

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

For each supplied expectation, `verifyEnvelope` MUST also check the package ID exactly, the recomputed file digest ignoring case and the complete child list. Compare equal-length child lists after stable sorting by ID, with exact equality of all five child fields. A null expectation omits that comparison. Local verification rescans the TOML tree and supplies its ID, digest and references. It does not separately compare the TOML version with the envelope version. Remote verification adds that check.

| `AuthoringState` | Meaning in `evaluateAuthoringState` |
| --- | --- |
| `DRAFT` | No regular root TOML file. |
| `INDEXED` | Root TOML exists without a regular signature file. This is the unsigned state. There is no `UNSIGNED` enum value. |
| `PUBLISHED` | Local verification succeeds without an external trust anchor. Offline signing also reports this state. |
| `DIRTY` | Local verification returns invalid, for example after an indexed file changes. |

The existence checks use no-follow semantics. `verifyLocalPackage` scans first and returns invalid with `INDEXED` for a missing signature. Parse and I/O failures can propagate from the evaluator. The `verify-sig` CLI reports caught verification errors as `DIRTY`. `PUBLISHED` alone gives no evidence that an upload succeeded.

### 5.2 Subscriptions and TOFU

A Client MUST evaluate a candidate record separately from the installed state.

1. Select the parsed IPNS target as the trusted key when its kind is `ipns` and it begins with `k51`. Otherwise use the record's `trustedIpnsId`. Reject a selected `k51` identity that conflicts with a nonblank existing pin. A CID or DNSLink address alone supplies no signer key.
2. Inspect the root listing. Subscription sync recognizes the exact signature filename. A nonblank trust anchor requires a signature, even at an unchanged CID. Signed roots MUST be verified even on a cache hit. A signed root without TOML or an explicit JSON manifest MUST fail.
3. For TOML, classify the remote tree, stream and hash **every retained file**, including policy-excluded BGA, and use actual byte counts and SHA-256 values. Supply the TOML child list. For JSON, use the normalized declared file entries and an empty child list. Reject an explicit signed manifest that lists the exact root `chick-pkg.sig.json` as payload. During staging, verify the expected sizes and SHA-256 values of downloaded files. JSON signature verification alone does not fetch every listed file.
4. Verify the envelope against the manifest ID, computed digest, child list and selected key. With an empty anchor, the first valid signature establishes the candidate pin. Require exact equality of the envelope and manifest versions. If `chick-pkg.json` omits `version`, the manifest defaults to `"0.0.0"`. The envelope MUST then specify `version` as `"0.0.0"` because its own default is `""`.
5. If `authenticatedPackageId` is nonblank, the signed ID MUST equal it. The local subscription ID is a record key and need not equal the signed ID. If the prior `signedAtEpochMs` is **positive**, reject `signed_at_epoch_ms` strictly less than that value. Equal timestamps pass this test. No clock freshness check, version ordering or positive first timestamp is required.
6. Record the verified `trustedIpnsId`, `keyScope`, `signedAtEpochMs` and `authenticatedPackageId` on the candidate. Commit the candidate through [Sync, WAL and State](./04-sync-wal-and-state-spec.md). A failed verification MUST NOT advance the installed trust record.

This policy rejects unsigned downgrades, signer changes, authenticated ID swaps and timestamp regressions within the same retained record. It does not guarantee detection of two releases signed at the same millisecond.

### 5.3 Subpackage chain

`verifySubpackageChain` assumes an already verified parent. Find its first signed reference with the requested child ID. An undeclared child MUST fail.

- **Pinned.** Require a non-null actual child CID equal to the signed `cid` string. This check relies on the parent signature and requires no child envelope or digest.
- **Dynamic.** Require a signed child envelope and a nonblank digest independently computed from the actual child index. If both `public_key` and `ipns` are present, resolve both and require identical raw keys. Use `public_key` when nonempty, otherwise `ipns`. Verify the child envelope with that trusted key, the requested child ID and the actual digest.
- **Unresolved.** Fail with `DRAFT`. The declaration establishes no child trust.

The dynamic helper passes no expected child subpackage list. It does not perform a separate version comparison, timestamp continuity check or recursive fetch. Clients MUST NOT infer verification of descendants from one successful link. In v0.1.0 the helper is a library operation. Remote sync checks the parent's declarations and excludes declared child trees without automatically syncing them.

### 5.4 On-demand requests

For a fetched base package, the Client MUST use the same trust selection, required-signature check, manifest verification and rollback rules before applying the package. The on-demand root probe recognizes the signature filename ignoring case, then fetches the canonical spelling. The local record and folder are named `cid-` plus the first 16 characters of the resolved CID (or the entire CID if shorter). Continuity is scoped to that record. Different CID prefixes do not share a TOFU history.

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

The publisher MUST reject a data directory whose real path equals or lies below the package directory. It MUST sign the local scan, write the envelope, rescan and compare `files_digest` before upload. Upload the sorted classified paths plus the signature. After Kubo returns a CID, rescan and compare against the signed digest again before recording the publication or publishing IPNS. Either mismatch MUST stop the operation.

These before-and-after checks detect persistent changes during signing or upload. They do not cover the excluded signature file itself, guarantee an immutable snapshot, or verify a separate download of the returned CID. Producers SHOULD keep the tree unchanged throughout publication.

Save the CID and publication state before attempting optional IPNS publication. An IPNS error after upload leaves a partial result. A retry via `publishIpnsOnly` MUST validate the CID and reject a conflict with the latest nonblank recorded CID or key name when a matching package record exists. The retry uses the same export boundary.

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

The following envelope MUST verify against that index and the TOML child list. When extracting the vector from a Markdown checkout, use LF for the TOML and payload even if the surrounding document uses CRLF.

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
