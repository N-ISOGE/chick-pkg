# Package Format

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-01` |
| Status | Normative contract freeze for `v0.1.0` |
| Schema Versions | `chick-pkg.toml` `schema = 1` · `chick-pkg-index.json` `schemaVersion = 1` · embedded signature `chick-pkg-sig-v4` ([Signing and Trust](./02-signing-and-trust-spec.md)) |
| Reference Implementation | chick-pkg (Java 17), [package code](../src/main/java/chickpkg/pkg/), [ChickPkgIndex](../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PathSafety](../src/main/java/chickpkg/ipfs/PathSafety.java), [TomlCodec](../src/main/java/chickpkg/toml/TomlCodec.java), [JsonCodec](../src/main/java/chickpkg/json/JsonCodec.java) |

## 1. Scope and terminology

The uppercase keywords MUST, MUST NOT, SHOULD, SHOULD NOT and MAY have the RFC 2119 meanings defined in the [suite index](./README.md). A **Producer** supplies a directory tree. A **Client** derives or reads an index of **payload files**, keyed by normalized paths relative to its **package root**. A **song directory** directly contains at least one retained chart. A **subpackage** has a separate identity and a boundary within the parent tree.

### 1.1 The 2-file package root

A package root contains exactly two metadata files. Every other file is payload.

| File | Maintained by | Version field | Role |
| --- | --- | --- | --- |
| `chick-pkg.toml` | Author | `schema = 1` | Human-edited metadata and classification rules (section 2). |
| `chick-pkg-index.json` | Producer tool | `schemaVersion = 1` | Derived machine index of all files and charts, with the embedded `signature` (section 6). |

**Reserved root names.** The following names are reserved for the first path segment of any package path, ignoring case.

| Name | Status |
| --- | --- |
| `chick-pkg.toml`, `chick-pkg-index.json` | Metadata. MUST NOT appear in `files[]`. Only the exact lowercase regular files are legitimate at the root. |
| `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, `chick-pkg.manifest.json` | Retired. MUST be rejected as a payload entry **and** as remote root metadata. |

### 1.2 Selecting a representation

When reading a remote root, a Client MUST list it once and decide in this order.

1. If any entry matches a retired name, reject the root. For `chick-pkg-sig.json` the Client MUST report the republish guidance of [Signing and Trust section 5.5](./02-signing-and-trust-spec.md#55-clean-v3-to-v4-cut). For the other names it reports `Retired package metadata: <name>`.
2. If any entry matches `chick-pkg.toml` or `chick-pkg-index.json`, the root is a **package**. Both exact lowercase regular files MUST be present. A root with only one of them is rejected with `Incomplete package root`. The Client reads both files and takes the file list from the index. It never traverses the tree to classify a remote package.
3. Otherwise the root has none of the reserved names and MAY be read as a **legacy plain tree**, such as a difficulty-table song directory. Its file set MUST be nonempty, and it is acceptable only where no signature is required. The Client assigns `CHART` by chart extension and `OTHER` otherwise, with `preserve = false`, version `legacy` and locally supplied ID and name.

A failure in the selected representation MUST stop processing. A Client MUST NOT fall back from a package to a plain tree, and it MUST NOT convert a retired format. The former explicit `chick-pkg.json` manifest is retired from the package contract.

Throughout this specification, regexes match the entire input unless stated otherwise. Trimming means Java `String.trim()`, blank testing means `String.isBlank()`, and lowercasing uses `Locale.ROOT`. Lengths of Java strings count UTF-16 code units.

## 2. Author metadata — `chick-pkg.toml`

### 2.1 Parsing and fields

Producers MUST emit strictly TOML v1.0.0 in valid UTF-8 without a byte order mark. In the reference implementation, local reads fail on invalid UTF-8. For remote reads, `KuboClient.catString` replaces malformed byte sequences with U+FFFD before parsing.

Readers MUST reject null input and any syntax error, including duplicate definitions, and MUST NOT rewrite a file that fails to parse. TOML v1.1.0 constructs—including multiline inline tables, trailing commas in inline tables, `\e` or `\xHH` basic-string escapes, and `HH:MM` time literals without seconds—are NOT supported and MUST be rejected. The reference uses TomlJ (TOML v1.0.0) and rejects the whole result when `hasErrors()` is true. It never uses a partial parse.

Typed reads are **fail-closed**. A key that is present with the wrong TOML type MUST be rejected with an error and MUST NOT be treated as absent or replaced by its default. Only an absent key selects its default. A string list is an array whose elements are all strings. A present value that is not an array, or an array containing any non-string element, is an error. A table-valued key (`[bga]`, `[preserve]`, `[sabun]`, `[ignore]`, `[etc]`) whose value is not a table is an error.

**Strict unknown-key rejection.** Everywhere outside `[etc.*]`, a key that this specification does not list MUST be rejected, and the error MUST name the exact key path, for example `Unknown key: bga.inclde` or `Unknown key: subpackages[1].mode`. The complete set of root keys is `schema`, `id`, `name`, `version`, `package_kind`, `authors`, `event`, `preserve_stagefile`, `absorb_nested`, `key_scope`, `bga`, `preserve`, `sabun`, `ignore`, `subpackages` and `etc`.

**Validation at parse and save time.** Hashes, globs, dates, identifiers and paths are validated when a document is parsed and again when an editor saves it. A Reader MUST NOT defer a malformed value to the scan.

| Root key | Type | Requirement or default |
| --- | --- | --- |
| `schema` | integer | Required. MUST equal `1` at full integer width. |
| `id` | string | Required. MUST match `[a-z0-9][a-z0-9-]{0,63}` without trimming. |
| `name` | string | Missing or blank selects `id`. Validate as a package name (section 4). |
| `version` | string | Required. Not trimmed. MUST match the version grammar below and name a real calendar date. |
| `package_kind` | string | `pack`, `sabun` or `collection`, exactly. Default `pack`. The derived index and the signed payload always carry the resolved value explicitly. |
| `authors` | string list | Root key only. Default `[]`. |
| `event` | string | Root key only. Default `""`. |
| `preserve_stagefile` | boolean | Default `true`. Protect exact presentation references during automatic BGA detection. |
| `absorb_nested` | boolean | Default `false`. Controls undeclared nested roots (section 5.1). |
| `key_scope` | string | Optional. When present it MUST be exactly the string `publisher`, with no trimming or case folding. Any other value, including `package` and a blank string, is rejected. |

The legacy `[meta]` table MUST be rejected like any other unknown key. An editor MAY offer an explicit, user-confirmed one-time migration that moves `meta.authors` and `meta.event` to the root. It MUST NOT migrate silently.

There is a single version grammar. The legacy compact `YYYYMMDD` form is not accepted. The exact pattern is

```regex
\d+-(\d{1,2})-(\d{1,2})(?:-[A-Za-z0-9._-]+)?
```

Digits are ASCII. Producers SHOULD use `<year>-<month>-<day>-<tag>` or omit the tag and its hyphen, for example `2026-1-5-r1` or `2026-12-28`. Month and day are not zero-padded by requirement and each has one or two digits. After matching, the reader MUST require the month group to be in `1..12` and the three numbers to form a valid date of the proleptic Gregorian calendar. Values such as `2026-13-1`, `2026-1-0`, `2026-02-31` and `2026-2-29` are rejected. A version MUST be quoted to encode a TOML string.

| Table | Key | String-list meaning (default `[]`). Globs are compiled at parse time. |
| --- | --- | --- |
| `[bga]` | `include`, `exclude` | Force or clear BGA selection after automatic classification. Each element is a glob (section 5.1.1). |
| `[preserve]` | `paths` | Set the per-file `preserve` flag on matching paths. Each element is a glob. |
| `[ignore]` | `patterns` | Additional exclusions. Each element is a glob. `patterns` is the only supported key. Any other key, including the former `paths`, is an unknown key. There is no fallback between keys. |

#### 2.1.1 Base binding — `[sabun]`

| Key | Type | Rule |
| --- | --- | --- |
| `org_md5` | string list | Base-chart MD5 values. Each element MUST be 32 lowercase hexadecimal digits. |
| `org_sha256` | string list | Base-chart SHA-256 values. Each element MUST be 64 lowercase hexadecimal digits. RECOMMENDED for diffs of `.bmson` charts, and usable for BMS diffs whose base chart is known by SHA-256. |
| `base_id` | string | ID of the base package. MUST match the root ID regex. Required when any other `base_*` key is present. |
| `base_cid` | string | Fixed base snapshot. MUST be a CID accepted by section 7.2. Mutually exclusive with `base_ipns` and `base_publisher_key`. |
| `base_ipns` | string | The base package's online `package` pointer, a canonical `k51…` name ([Signing and Trust section 2.2](./02-signing-and-trust-spec.md#22-ipns-identity)). Requires `base_publisher_key`. |
| `base_publisher_key` | string | The base package's offline `publisher` signing key, spelled as `base_publisher_key_format` prescribes. Requires `base_ipns`. |
| `base_publisher_key_format` | string | `libp2p-key-cidv1` (default when `base_publisher_key` is present), `ed25519-raw-b64` or `multikey` ([Signing and Trust section 2.5](./02-signing-and-trust-spec.md#25-publisher-key-formats-in-references)). MUST NOT be present without `base_publisher_key`. |
| `overlay_mode` | string | `add_only` or `override`. Defaults to `add_only` when a base is declared. MUST NOT be present without a declared base. |

A malformed element fails the whole document. A *declared base* means that `base_id` is present. A dynamic base MUST satisfy `rawKey(base_publisher_key) != rawKey(base_ipns)`, compared as 32 raw bytes after decoding. The former key `base_public_key` is an unknown key.

**No empty table.** A present `[sabun]` MUST declare something. A table without any `base_*` key or `overlay_mode` whose `org_md5` and `org_sha256` are both absent or empty MUST be rejected (`Empty [sabun]`). Omit the table instead.

A base that has `base_id` but neither `base_cid` nor the dynamic pair is *unresolved*. It MAY exist in a local draft and MUST be rejected on publish. Declaring `[sabun]` does not trigger an overlay merge in `v0.1.0` (section 8).

#### 2.1.2 Extension namespace — `[etc.<namespace>]`

`[etc.*]` is the only open part of `chick-pkg.toml`. It is reserved for users and vendors.

- Each member of `etc` MUST be a table whose key is a nonblank namespace, for example `[etc.example-tool]`. A non-table member is rejected. Inside a namespace any valid TOML 1.0.0 content is accepted.
- Editors MUST preserve `[etc.*]` and its comments (`Keep.LAYOUT`).
- Its contents MUST NOT be projected into `chick-pkg-index.json` and MUST NOT influence classification, trust or installation.
- It is integrity-protected, because the SHA-256 of the complete `chick-pkg.toml` is part of `files_digest`.

```toml
[etc.example-tool]
theme = "night"
```

### 2.2 Composition — `[[subpackages]]`

Each array member MUST be a table. A missing `subpackages` value yields no references. A present value that is not an array of tables is an error. The allowed keys are listed below, a wrong type is an error, and string values are not trimmed. There is no `mode` key: whether a child is fixed or dynamic follows from the presence of `cid`.

| Key | Rule |
| --- | --- |
| `id` | Required. Apply the root ID regex. IDs MUST be unique. |
| `path` | Defaults to the child ID when absent. Reject blank strings. Validate per section 4. Paths MUST be unique after the collision key of section 4. |
| `cid` | A fixed snapshot. MUST be a CID accepted by section 7.2. Mutually exclusive with `ipns` and `publisher_key`. |
| `ipns` | The child's online `package` pointer, a canonical `k51…` name. Requires `publisher_key`. |
| `publisher_key` | The child's offline `publisher` signing key, spelled as `publisher_key_format` prescribes. Requires `ipns`. |
| `publisher_key_format` | `libp2p-key-cidv1` (default when `publisher_key` is present), `ed25519-raw-b64` or `multikey` ([Signing and Trust section 2.5](./02-signing-and-trust-spec.md#25-publisher-key-formats-in-references)). MUST NOT be present without `publisher_key`. |
| `required` | Boolean, default `true`. States whether a runtime that installs children must be able to resolve this child. It is signed. |

The location (`cid` or `ipns`) and the signer (`publisher_key` with `publisher_key_format`) are separate axes, and `[sabun]` uses the same pair with the prefix `base_`. The former key `public_key` is an unknown key.

A dynamic child MUST supply **both** `publisher_key` and `ipns`, and the two MUST identify different keys: `rawKey(publisher_key) != rawKey(ipns)`, compared as 32 raw bytes after decoding. Supplying only one of them, or mixing either with `cid`, is rejected. The chain rules are in [Signing and Trust section 5.3](./02-signing-and-trust-spec.md#53-subpackage-and-sabun-chains).

With `cid`, `ipns` and `publisher_key` all absent, the entry is **unresolved**. It MAY exist in a local draft. A Producer MUST refuse to publish a package that contains any unresolved reference (`Cannot publish unresolved subpackages`).

### 2.3 Lossless editing

The metadata editor MUST require nonblank `id`, `name` and `version`. It MUST parse an existing document before editing and reject a present schema other than integer `1`. It MAY supply a missing schema. It MUST update only `schema`, `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile` and, when the caller supplies a value, `absorb_nested` at the root, and it MUST validate the complete result with the rules of section 2.1 before writing. It leaves `package_kind`, `key_scope`, the other tables and `[etc.*]` as they are. An omitted `absorb_nested` leaves the existing key untouched. When `event` is null or blank the editor MUST remove the root `event` key instead of writing `event = ""`.

A metadata reader (`meta-get`, `PackagePublisher.readMetadata`) reports `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile`, `absorb_nested` and `source_sha256`, the SHA-256 of the file's UTF-8 text. For a folder without `chick-pkg.toml` it reports `exists = false`, suggested defaults (`absorb_nested = false`, `event = ""`, `version` equal to today's local date as `<year>-<month>-<day>` without padding followed by `-r1`) and an empty `source_sha256`. An editor MAY pass the earlier `source_sha256` back as the expected hash. The save MUST then fail with `Metadata changed since it was loaded` when the current file's hash differs. The editor MUST also re-check the hash immediately before the atomic write and fail with `Metadata changed while saving` on a mismatch.

Editors MUST preserve unrelated keys, tables (including `[etc.*]`), ordering, comments and blank lines. TomlJ uses `Keep.LAYOUT`, skips unchanged values and emits CRLF if the original contains CRLF, otherwise LF. This permits changes to the spelling of edited values and normalization of mixed line endings. Before replacement, the editor MUST reparse the serialization and compare the requested metadata with the parsed values. It MUST refuse a mismatch, write atomically on success and reparse the saved file. Any byte change to the indexed TOML affects its hash.

## 3. JSON profile and transfer limits

### 3.1 JSON profile

Producers MUST emit a single JSON object in valid UTF-8 without a byte order mark. In the reference implementation, local reads fail on invalid UTF-8, while `KuboClient.catString` replaces malformed byte sequences with U+FFFD on remote reads.

Readers MUST apply the [strict JSON profile](./README.md#5-external-dependency--codec-isolation) to the decoded text and require a single object. Reject duplicate member names at every level, trailing content, non-finite numeric conversions and nesting beyond the configured limit of 64. Integer fields require a token matching `-?(?:0|[1-9][0-9]*)` within signed 64-bit range. Compare the full value before any narrowing. Readers MUST reject `1.0`, `1e0`, `"1"` and `4294967297` as schema values. Strings that contain a lone UTF-16 surrogate MUST be rejected.

Typed members are fail-closed. A missing required member, a wrong type, `null` or an unknown member is an error. No member falls back to a default on a type mismatch.

### 3.2 Transfer limits

Fixed caps on payload size, total extraction size, total download size and entry count are **not** part of this contract. Payload streaming, chunking and storage quotas are delegated to Kubo and the host filesystem. A Client MUST still enforce the following.

| Guard | Scope |
| --- | --- |
| 16 MiB | Each remote read of `chick-pkg.toml` or `chick-pkg-index.json`. A Producer MUST refuse to write a larger index (`Package index exceeds size limit`). |
| 16 MiB | On-demand chart hash matching and single-file legacy append payloads ([Host Protocol](./03-host-protocol-spec.md)). A larger chart cannot satisfy an on-demand hash request. |
| Exact byte length and SHA-256 | Every payload file is counted and hashed while it is streamed and MUST equal its index descriptor. A stream that exceeds the declared `fileSize` MUST be aborted at once. |
| Checked 64-bit sum | The sum of declared sizes uses checked addition. An overflow is rejected. |
| Disk space | Before staging, a Client MUST refuse a plan whose download size exceeds the usable space of the target volume. |

## 4. Path safety and portability

A wire path is valid UTF-8, relative to the root, with `/` separators. Producers and Readers MUST preserve its spelling and case exactly. **No Unicode normalization, transliteration or filename repair is applied to a wire path.** Japanese CP932 filenames contain characters from the CJK compatibility ideograph block, such as `﨑` (U+FA11) and `神` (U+FA19). NFC rewriting is destructive for this block: it replaces U+FA19 with U+795E, for example, and a chart that references the original spelling would no longer find its file. Every such character therefore stays exactly as authored, whether or not NFC has a mapping for it.

1. Reject null or blank paths, lone surrogates, a leading `/` (including UNC forms) and drive prefixes matching `^[A-Za-z]:.*`. A local Producer converts the separator of its own filesystem to `/` when it derives a relative path. A `\` that remains in a path segment or appears in a wire document is rejected.
2. Split on `/`, retaining empty segments. Reject empty, `.` and `..` segments, including repeated or trailing separators.
3. Reject any segment ending in a period or ASCII space. Reject U+0000 through U+001F, U+007F and any of `< > : " / \ | ? *` inside a segment. The colon ban includes Windows alternate data streams.
4. Reject any segment matching `(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\..*)?`, including device names with extensions. Rejoin the accepted segments with `/`.
5. **Dual collision check.** Compute the collision key of each path by applying Unicode NFC and then lowercasing with `Locale.ROOT`. Fail closed when two paths have the same key, and when one key is a directory prefix of another, such as `a` and `a/b`. The key is used for comparison only and is never written to a document.
6. A Client SHOULD warn when a retained file path cannot be encoded as CP932 (MS932). `scan-local` MUST also emit a non-fatal warning for a path that contains a decomposed combining-mark sequence, such as the kana voiced and semi-voiced marks U+3099 and U+309A or decomposed Hangul Jamo. Such names usually come from a filesystem that decomposes filenames, and a chart reference in composed form will not match them. Neither check rejects the file.

Where a rule asks for a **single segment** (a package folder name, a subscription ID or a staging directory name), a value that contains a separator MUST be rejected, not truncated or joined.

Readers MUST trim surrounding whitespace from a **package name** before validation. The trimmed name MUST have 1–128 UTF-16 code units, pass the segment rules and never begin with `.`. It also forbids both separators and Java `\p{Cntrl}` characters. The 128-unit limit applies to package names. `PathSafety` sets no numeric length or depth cap for ordinary relative paths.

A filesystem operation MUST resolve paths strictly below its trusted base. Inspect the base and each existing component without following links. Reject symbolic links and entries reported as `isOther()`, including junctions exposed as reparse points. Check normalized containment and verify that the deepest existing component's real path stays within the real base. For an existing package directory, its real path MUST be a strict descendant of the trusted directory.

## 5. Deriving the TOML file index

### 5.1 Boundaries and two-tier ignores

**Package inclusion boundary.** A local Producer MUST start at a directory containing a regular `chick-pkg.toml`. The package contains every regular file below that root, at any depth, regardless of whether a chart file exists beside it. That includes charts, audio, static images, video, a root `README` and other author-bundled extras. The root `chick-pkg.toml` is also an indexed file. The only exclusions are the built-in and author ignores below, nested package roots and declared subpackage directories (below), and the derived index at the root. Empty directories hold no files and are not preserved. The song directories of section 5.2 decide only which directory *owns* a file for automatic BGA classification. They are not an inclusion filter.

**Reserved root metadata names.** A path whose first segment equals one of the six names of section 1.1 ignoring case is a *reserved metadata path* (`PathSafety.isReservedMetadataPath`). The predicate applies to the local scan, the derived index and remote trees.

- At a local package root, `chick-pkg.toml` and `chick-pkg-index.json` MUST be exact lowercase regular files. A directory, a non-regular file or another spelling such as `Chick-Pkg-Index.json` MUST fail the scan with `Non-canonical reserved metadata path`.
- A retired name at a local package root MUST fail the scan with `Retired package metadata: <name>`. The Producer tool MUST NOT delete or upload the file on its own. The author removes it before publishing.
- A remote root listing is handled by section 1.2.
- A `files[].path` whose first segment is a reserved name MUST be rejected with `Reserved or non-normalized index path` (section 6.2).

A subscribing Client MUST NOT write `chick-pkg-index.json` into the installed package directory. It keeps the verified index in its own data directory ([Sync, WAL and State](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts)).

**Classification invariant.** `chick-pkg.toml` always has `category = "other"` and `preserve = false`, even when a broad `[bga]` or `[preserve]` glob matches it.

**Data directory isolation.** A local scan that is given the plugin data directory MUST fail with `Package and data directories must not overlap` when either directory lies inside the other. The check compares both the lexical absolute paths and the real paths (the nearest existing ancestor of a not-yet-created data directory is resolved first). It is therefore bidirectional: the data directory MUST NOT be a descendant of the package directory, and the package directory MUST NOT be a descendant of the data directory. Signing, publishing and `scan-local` supply the data directory. A scan without one skips only this check.

The local walk checks each encountered entry for links before skipping it. It MUST exclude a declared subpackage directory by relative path, ignoring case, even if `absorb_nested = true`. An undeclared subdirectory containing a regular `chick-pkg.toml` is a separate root by default. With absorption enabled, traverse its contents under the parent's rules and omit its own TOML. The walk detects and excludes nested `chick-pkg.toml` files case-insensitively.

Apply the following exclusions before song discovery.

1. **Built-in.** Skip dot-directories and files named `.DS_Store`, `Thumbs.db` or `desktop.ini`, or starting with `._` or `.beatoraja-`, ignoring case. The walk omits the exact root file `chick-pkg-index.json`. A file with that name below the root is ordinary payload. Other dot-files are eligible.
2. **Author.** Exclude paths matching any `[ignore].patterns` glob, except the exact root path `chick-pkg.toml`. A later inclusion or preservation rule MUST NOT restore an ignored path.

The classifier checks the collision rule of section 4 after filtering. Producers MUST publish only the retained files, the root `chick-pkg.toml` and the derived `chick-pkg-index.json`.

#### 5.1.1 Glob dialect

`[ignore].patterns`, `[bga].include`, `[bga].exclude` and `[preserve].paths` share one portable glob dialect (`GlobMatcher`). It does not use the host filesystem or Java NIO `glob:` matching, so a package yields the same index, `files_digest` and `charts_digest` on Windows, Linux and macOS. A pattern is matched against the **whole** normalized root-relative path, which always uses `/` separators.

- **Case.** The pattern and the path are lowercased with `Locale.ROOT` before matching. Matching is always case-insensitive.
- **Separator.** `/` is the only separator. A backslash is never a separator. It is the escape character.
- **`*`** matches any run of zero or more characters other than `/`. **`?`** matches exactly one character other than `/`.
- **`**`** crosses directory boundaries only when it forms a whole path segment, meaning it is at the start of the pattern or follows `/`, and it is followed by `/` or ends the pattern. A segment `**/` matches zero or more complete leading directories, so `**/x` matches both the root file `x` and `a/b/x`. A trailing `**` matches everything below its prefix, including nested paths. A `**` that is not a whole segment, such as `a**b` or `**.psd`, behaves as two `*` and does not cross `/`.
- **Trailing `/`.** A pattern that ends with `/` is treated as that pattern followed by `**`. `Extras/` therefore matches every path below the directory `extras`, but not a file named `extras`.
- **Character classes.** `[abc]`, ranges such as `[a-z]` and negation with a leading `!` as in `[!b]` match exactly one character other than `/`. Inside a class a backslash escapes the next character. A missing closing `]` is an error.
- **Escapes.** `\` followed by any character matches that character literally. Use `\[SP\]` to match a folder named `[SP]` and `\*` for a literal asterisk. A trailing lone `\` is an error.
- **Errors.** An empty pattern, an unclosed class or a dangling escape MUST fail parsing with an error of the form `Invalid glob in <field> '<pattern>': <reason>`, where `<field>` is `[ignore].patterns`, `[bga].include`, `[bga].exclude` or `[preserve].paths`. Blank patterns are not skipped. Patterns are not trimmed, so surrounding whitespace is part of the pattern.

Because `*` never crosses `/`, `*.psd` matches only files at the package root. Use `**/*.psd` for every depth. Matching is a linear-time dynamic program over code points and does not backtrack.

### 5.2 Leaf song directory reverse-tracing

Discover every directory directly containing a `.bms`, `.bme`, `.bml`, `.pms` or `.bmson` file, ignoring extension case. Include the package root if applicable. A directory and a nested directory MAY both qualify.

For each retained file, walk upwards from its containing directory to the first song directory, stopping at the root. That closest directory owns the file. Without an owner, the file has no automatic BGA role. For each owner, combine references from all its direct charts and consider only its owned files. An ancestor's references MUST NOT classify files owned by a deeper song directory.

### 5.3 Chart references

Decode chart bytes as strict UTF-8, falling back to MS932 on decoding failure. Remove one initial U+FEFF. Normalize each reference by trimming, changing `\` to `/` and removing repeated leading `./`. Discard empty references, leading slashes and empty, `.` or `..` segments. Compare lowercased paths relative to the song directory.

- **BMS family.** Accept CR, CRLF and LF line endings. Strip surrounding whitespace. For a line starting with `#`, split at the first Java whitespace character and strip leading whitespace from the value. Ignore lines with no separator. Match directives case-insensitively across all branches, including `#RANDOM`. `#BMPxx` (exactly two ASCII alphanumerics) and `#VIDEOFILE` supply BGA references. `#STAGEFILE`, `#BANNER` and `#BACKBMP` supply protected references.
- **BMSON.** In the reference implementation, [BgaClassifier.java](../src/main/java/chickpkg/pkg/BgaClassifier.java) parses each `.bmson` file with `JsonCodec.parseObject`. A duplicate key, trailing content, nesting beyond 64 levels, a non-finite number or a non-object root raises `IllegalArgumentException`. Header extraction is optional. A decoding or parsing failure contributes no header references and leaves Level 0 extension classification in effect. JSON parsing remains strict. On successful parsing, read `bga.bga_header[].name` strings as BGA references. Read `info.eyecatch_image`, `info.title_image`, `info.banner_image` and `info.back_image` as protected references.

For each BGA reference record both the exact relative path and its stem. Remove only the last extension in the last component to obtain the stem. Protected references use exact paths only.

### 5.4 Video selection and precedence

The automatic classifier MUST consider only `.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v` and `.avi`, ignoring case. Static images (`.jpg`, `.jpeg`, `.gif`, `.bmp`, `.png`, `.tga`) never qualify automatically.

1. With `preserve_stagefile = true`, skip an exact protected video during automatic selection.
2. Select every other video directly in its song directory, even when unreferenced. Select a deeper owned video only on an exact path or stem match. Thus `fx/open.bmp` can select `fx/open.webm` and `fx/open.mpg`.
3. Apply `[bga].include`, then `[bga].exclude`. Inclusion can select a protected file or a non-video. Exclusion wins when both match.
4. Assign `CHART` first by chart extension, then `BGA` for selected files, then `AUDIO` for `.wav`, `.ogg`, `.flac`, `.mp3` or `.opus`, otherwise `OTHER`. Independently set `preserve` by `[preserve].paths`. A local scan records byte length and SHA-256 for every retained file, including the root TOML (see the invariant in section 5.1).

## 6. Derived package index — `chick-pkg-index.json`

### 6.1 Role

The derived index is the machine-readable document of a package. A Producer generates it from the scan of section 5 and embeds the signature in it. It lets a Client learn every path, size, SHA-256, category, `preserve` flag and chart hash of a generation by reading the two metadata files only, without traversing or hashing the remote tree. It is metadata, never payload, and it MUST NOT appear in the file set that it describes or in `files_digest`.

Producers sort `files` and `charts` by `path`, and `subpackages` by `id`, in Java `String.compareTo` order (UTF-16 code units). Directory iteration order, locale and platform case rules do not determine the order. The JSON encoding is UTF-8. Readers MUST apply the JSON profile of section 3.1.

### 6.2 Schema

| Member | Type | Rule |
| --- | --- | --- |
| `schemaVersion` | integer | Required, exactly `1`. Otherwise reject with `Unsupported package index schema`. |
| `id` | string | Required. MUST match the ID regex and equal the TOML `id`. |
| `version` | string | Required. MUST satisfy the version rules of section 2.1 and equal the TOML `version`. |
| `package_kind` | string | Required, `pack`, `sabun` or `collection`. MUST equal the resolved TOML value. |
| `toml` | object | Required file descriptor of the root `chick-pkg.toml`. It participates in `files_digest`. |
| `charts` | array of objects | Required, MAY be empty. One entry per chart file. |
| `files` | array of objects | Required, MAY be empty. Lists every retained payload file. `chick-pkg.toml` and `chick-pkg-index.json` MUST NOT appear in it. |
| `sabun` | object | Optional. Present exactly when the TOML declares a base (section 2.1.1). |
| `subpackages` | array of objects | Optional. Omitted when the TOML declares none. An empty array is rejected. |
| `signature` | object | The embedded `chick-pkg-sig-v4` signature ([Signing and Trust section 3](./02-signing-and-trust-spec.md#3-embedded-signature-object)). Mandatory for a generation reached through IPNS or DNSLink. It MAY be omitted for a fixed-CID snapshot or an unsigned local draft. `null` is rejected. |

An unknown member on the root or in any nested object MUST be rejected, and the error MUST name its path. An optional member that is not used is omitted. It is never `null` or an empty string.

Each `files[]` member and the `toml` member has exactly these five members. None has a default.

| Member | Type | Rule |
| --- | --- | --- |
| `path` | string | A path that satisfies section 4. Reject collisions. For `files[]` the first segment MUST NOT be a reserved name. For `toml` the path MUST be exactly `chick-pkg.toml`. Violations fail with `Reserved or non-normalized index path`. |
| `fileSize` | integer | Byte count, at least zero. |
| `sha256` | string | 64 lowercase hexadecimal digits. |
| `category` | string | `chart`, `audio`, `bga` or `other`, lowercase. Any other value fails with `Invalid category for <path>`. For `toml` it MUST be `other`. |
| `preserve` | boolean | `true` or `false`. For `toml` it MUST be `false`. |

On an incoming file conflict, `preserve = true` keeps a differing untracked file or user edit in place. An unchanged managed copy can still be updated. This flag is independent of BGA selection and `preserve_stagefile`. See [Sync, WAL and State](./04-sync-wal-and-state-spec.md).

Each `charts[]` member has the following members. Chart paths MUST be unique (`Invalid or duplicate chart path`).

| Member | Type | Rule |
| --- | --- | --- |
| `path` | string | Required. Names the `files[]` entry of the chart. |
| `md5` | string | Required, 32 lowercase hexadecimal digits. MD5 of the chart bytes. Used as a legacy lookup key. |
| `sha256` | string | Required, 64 lowercase hexadecimal digits. |
| `org_md5` | array of strings | Base-chart MD5 values, sorted and without duplicates. Omitted when empty. |
| `org_sha256` | array of strings | Base-chart SHA-256 values, sorted and without duplicates. Omitted when empty. |

`sabun` has `base_id`, `overlay_mode` (always the resolved value) and either `base_cid` or `base_ipns`, `base_publisher_key` and `base_publisher_key_format`. Each `subpackages[]` member has `id`, `path` (always the resolved value), `required` and either `cid` or `ipns`, `publisher_key` and `publisher_key_format`. A Producer MUST write the resolved format explicitly, including when the TOML omits it. A Reader resolves an absent format to `libp2p-key-cidv1`, so both spellings reconstruct the same signed payload. The value rules are those of sections 2.1.1 and 2.2. An unresolved reference in a local draft omits all its selectors. A Client MUST reject one in a remote index.

Malformed hash text anywhere in the document fails with `Invalid index hash`.

```json
{
  "schemaVersion": 1,
  "id": "demo",
  "version": "2026-1-5-r1",
  "package_kind": "pack",
  "toml": {"path":"chick-pkg.toml","fileSize":73,"sha256":"<64 hex>","category":"other","preserve":false},
  "charts": [
    {"path":"s/a.bms","md5":"900150983cd24fb0d6963f7d28e17f72","sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"}
  ],
  "files": [
    {"path":"s/a.bms","fileSize":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","category":"chart","preserve":false}
  ]
}
```

The placeholder stands for a real digest. A complete signed document is in [Signing and Trust section 7](./02-signing-and-trust-spec.md#7-interoperability-vector).

### 6.3 Cross-checks and derivation

1. **1:1 chart completeness.** Every `files[]` entry with `category = "chart"` MUST have exactly one `charts[]` entry with the same `path`, every `charts[]` entry MUST have such a `files[]` entry, and the two `sha256` values MUST be equal. Otherwise the Reader rejects the whole index with `Chart disagrees with indexed file: <path>`.
2. **Chart hashes.** A Producer computes the MD5 and the SHA-256 of a chart from the same single pass over its bytes. A Client that downloads a chart MUST verify both values.
3. **TOML binding.** The Client reads `chick-pkg.toml` (16 MiB cap), requires its size and SHA-256 to match the `toml` descriptor (`Indexed TOML digest mismatch`), parses it per section 2 and requires `id`, `version`, `package_kind`, the base binding and the subpackages to agree with the index (`Index and TOML metadata mismatch`). Subpackages are compared with the rule of section 6.5.
4. **Producer derivation.** The Producer derives the index from the same scan that it signs. Every `charts[]` entry carries the normalized `[sabun].org_md5` and `[sabun].org_sha256` lists when they are nonempty. `files[]` holds every retained payload file, including policy-excluded BGA. The Producer writes the index, with its signature, in one atomic replacement and MUST upload exactly those bytes ([Signing and Trust section 6.3](./02-signing-and-trust-spec.md#63-two-stage-publish-and-upload-consistency)).
5. **Hints are not proofs.** A Client MUST verify any requested chart hash against bytes that it has staged or installed ([Host Protocol](./03-host-protocol-spec.md#25-download-songdownload-v1)). A match in `md5`, `org_md5` or `org_sha256` alone MUST NOT satisfy a request.

### 6.4 Canonical digests

```text
files_digest  = SHA256( sort(path) -> path NUL size NUL sha256 NUL category NUL preserve LF )
charts_digest = SHA256( sort(path) -> path NUL sha256 NUL md5 NUL
                        join(",", sort(unique(org_md5))) NUL
                        join(",", sort(unique(org_sha256))) LF )
```

`files_digest` covers `toml` and every `files[]` member. It excludes `chick-pkg-index.json`. An empty `charts` array produces the SHA-256 of the empty byte string, `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`. The byte-level encoding is defined in [Signing and Trust section 4](./02-signing-and-trust-spec.md#4-normative-byte-encodings).

### 6.5 Subpackage equality (`sameSubpackages`)

Two subpackage lists are equal when they have the same length and, after sorting both by `id`, all seven resolved fields (`id`, `path`, `cid`, `ipns`, `publisher_key`, `publisher_key_format`, `required`) are equal pairwise, with an absent selector equal to an absent selector. An omitted format equals an explicit `libp2p-key-cidv1`. Two different spellings of one key are not equal. The sabun base binding is compared in the same resolved form. The order in the source documents is not significant. This rule applies to signature reuse and to the comparison of a remote index with its TOML.

## 7. Kubo import profile and CID grammar

### 7.1 UnixFS parameters

A CID depends on the UnixFS import parameters and not only on the bytes. A Producer MUST therefore pass all nine parameters of this table explicitly to `/api/v0/add` instead of relying on node defaults.

| Parameter | Value |
| --- | --- |
| `wrap-with-directory` | `true` |
| `cid-version` | `1` |
| `hash` | `sha2-256` |
| `raw-leaves` | `true` |
| `chunker` | `size-1048576` |
| `trickle` | `false` |
| `max-file-links` | `1024` |
| `max-directory-links` | `0` |
| `max-hamt-fanout` | `256` |

The publication record stores exactly this nine-parameter set as `cidProfile = "unixfs-v1-2025"`, aligned with [IPIP-0499](https://github.com/ipfs/specs/blob/main/src/ipips/ipip-0499.md) and Kubo 0.43.1 `ipfs config profile apply unixfs-v1-2025`. `pin` is orthogonal to the CID and is not part of the profile.

**Determinism scope.** The same input bytes and paths yield the same CID only with the same parameter set **and** the same node-level UnixFS settings that `/api/v0/add` does not expose — under `unixfs-v1-2025`, `Import.UnixFSHAMTDirectorySizeEstimation = "block"`, `Import.UnixFSHAMTDirectorySizeThreshold = "256KiB"`, and `Import.UnixFSPBNodeFieldOrder = "links-first"`. A CID difference alone MUST NOT be treated as evidence that package content changed. Content equality is decided by `files_digest` and `charts_digest`.

**Profile evolution.** Sending `max-file-links=1024` explicitly ensures deterministic CIDs matching the `unixfs-v1-2025` profile even on nodes whose unconfigured default is `174` (which otherwise diverges for files larger than 174 MiB). A Producer MUST NOT change any of the nine values under the same label; any future change to the parameter set MUST record a distinct `cidProfile` identifier.

### 7.2 CID grammar

```text
Root CID produced by a publish (CIDv1, dag-pb, SHA-256, base32):
  ^bafybei[a-z2-7]{52}$
CID read from any input:
  ^(Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,128})$
```

The regex is a pre-filter. A Reader MUST decode the multibase, version, codec and multihash and reject a string that matches the regex without being a valid CID.

## 8. Stage 2 forward compatibility

The schemas of `[[subpackages]]`, `[sabun]` and `package_kind` are frozen and signed in `v0.1.0`. Their runtimes are not part of `v0.1.0`.

| Schema | `v0.1.0` behavior | Deferred to `v0.2+` |
| --- | --- | --- |
| `[[subpackages]]` | Parse, validate, sign, exclude child trees from the parent, verify a single chain link | Automatic recursive fetch and installation |
| `[sabun]` base binding | Parse, validate, sign, expose `org_md5` and `org_sha256` for lookup | Automatic overlay and conflict resolution under `overlay_mode` |
| `package_kind` | Parse, validate, sign, display | Kind-specific behavior |

A `v0.1.0` Client treats a package that uses these fields as an ordinary package. It MUST NOT claim that a child or base was installed or verified when it was not. Stage 2 adds behavior to existing fields and needs no new field. A field that is added later requires a new schema version, because readers reject unknown keys.

## 9. Conformance and test vectors

The following document MUST parse. Expect `name = "demo"`, `package_kind = "pack"`, `authors = ["Team"]`, child path `extra` and `required = true`. The entry for `extra` is unresolved, so publishing this package MUST be refused.

```toml
schema = 1
id = "demo"
version = "2026-1-5-r1"
authors = ["Team"]
[[subpackages]]
id = "extra"
```

| Independent input or change | Expected result |
| --- | --- |
| TOML version `"2026-1-5"`, `"2026-01-05-r1"` or `"2026-12-28-r1"` | Accept each. |
| TOML version `"20260105"`, `"20260105-r1"`, `"2026-13-1"`, `"2026-1-0"`, `"2026-02-31"`, `""` or `" 2026-1-5"` | Reject each. |
| TOML ID `"Demo"`, version `"1.0.0"` or duplicate `schema` | Reject each. |
| `[ignore]` with `patterns = "private/**"` (string, not array), `patterns = ["a", 1]`, or a key other than `patterns` such as `paths` | Reject each. |
| `key_scope = ""`, `"Publisher"`, `"package"` or `1` | Reject each. Only the exact string `publisher` is accepted. |
| A `[meta]` table, a root key `expires_at`, `bga.inclde` or `subpackages[0].mode` | Reject each and name the key path. |
| `[etc.example]` with arbitrary content; `etc = 1`; `[etc]` with `x = 1` | Accept the first. Reject the other two. |
| An inline table that spans lines or ends with a trailing comma | Reject each (TOML 1.1.0 only). |
| `org_sha256 = ["ABC"]`, or a 64-digit value with uppercase letters | Reject each at parse time. |
| A child with `ipns` but no `publisher_key`, or with both identifying the same key in any format | Reject each. The same applies to the `base_*` keys of `[sabun]`. |
| `publisher_key_format` without `publisher_key`, or `base_publisher_key_format` without `base_publisher_key` | Reject each. |
| `subpackages[0].public_key` or `sabun.base_public_key` | Reject each as an unknown key. |
| A dynamic reference with the format omitted, and the same reference with `libp2p-key-cidv1` | Accept both. They are equal and have the same signed frames. |
| `[sabun]` with no keys, or with only `org_md5 = []` and `org_sha256 = []` | Reject each with `Empty [sabun]`. |
| Glob `**/X` against `x` and `a/b/x`; `Extras/` against `EXTRAS/sub/notes`; `**/\[sp\]/*.TMP` against `a/[SP]/z.tmp`; `**/[!b]1.pNg` against `a/[SP]/A1.PNG` | Match each. |
| Glob `*.psd` against `art/a.psd`; `[` or `a\` as a pattern | The first does not match. The other two fail parsing with `Invalid glob`. |
| A root entry or `files[].path` of `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json` or `chick-pkg.manifest.json` in any case | Reject each. |
| A root entry `Chick-Pkg.toml` or `Chick-Pkg-Index.json`, or `files[].path` of `chick-pkg.toml` or `chick-pkg-index.json` in any case | Reject each. |
| A remote root with `chick-pkg.toml` but no `chick-pkg-index.json`, or the reverse | Reject with `Incomplete package root`. |
| An index with an unknown member, `"signature": null` or `"subpackages": []` | Reject each. |
| A `chart` file without a `charts[]` entry | Reject with `Chart disagrees with indexed file`. |
| A derived index whose `charts[0].sha256` differs from the `sha256` of the `files[]` entry with the same `path`, or whose chart `path` is absent from `files[]` or not `chart` category | Reject with `Chart disagrees with indexed file`. |
| Child with both nonempty `cid` and `ipns` | Reject before checking either identifier. |
| JSON with a duplicate `files` member | Reject duplicate key. |
| JSON `fileSize` set to `4294967297` | Accept. There is no fixed payload size cap. |
| `a/clip.mp4` and `A/CLIP.mp4`, or composed and decomposed spellings of one kana name, in one index | Reject the collision. |
| `a` and `a/b` as two files | Reject the prefix collision. |
| `a\clip.mp4` in an index, or a segment with U+007F | Reject each. |
| A file name that contains U+FA11 or U+FA19 | Accept and preserve the exact code point. |
| `../x`, `a//x`, `x:stream`, `aux.txt` or `a/b.` | Reject each. |
| The tree contains `s/a.bms`, `s/fx/v.avi`, `s/fx/v.bmp`, `s/free.mp4` and `s/title.mp4`. The chart contains `#BMP01 fx/v.bmp`, a CR and `#BANNER title.mp4` in that order. | With defaults, `s/fx/v.avi` and `s/free.mp4` are BGA. `s/fx/v.bmp` and `s/title.mp4` are OTHER. |

See the [signing vector](./02-signing-and-trust-spec.md) for a byte-level example and the [package guide](../docs/package-format.md) for authoring guidance.
