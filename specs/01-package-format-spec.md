# Package Format

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-01` |
| Status | Draft / Implemented in v0.1.0 |
| Schema Versions | `chick-pkg.toml` `schema = 1` · `chick-pkg-index.json` `schemaVersion = 1` (embedded `chick-pkg-sig-v4` signature) |
| Reference Implementation | chick-pkg v0.1.0 (Java 17), [package code](../src/main/java/chickpkg/pkg/), [ChickPkgIndex](../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PathSafety](../src/main/java/chickpkg/ipfs/PathSafety.java), [TomlCodec](../src/main/java/chickpkg/toml/TomlCodec.java), [JsonCodec](../src/main/java/chickpkg/json/JsonCodec.java) |

## 1. Scope and terminology

The uppercase keywords MUST, MUST NOT, SHOULD, SHOULD NOT and MAY have the RFC 2119 meanings defined in the [suite index](./README.md). A **Producer** supplies a directory tree. A **Client** derives or reads an index of **payload files**, keyed by normalized paths relative to its **package root**. A **song directory** directly contains at least one retained chart. A **subpackage** has a separate identity and a boundary within the parent tree.

`chick-pkg` `v0.1.0` freezes a **pure 2-file package wire format** at the package root:

1. `chick-pkg.toml` — human-authored package metadata (sections 2, 4–5).
2. `chick-pkg-index.json` — machine-derived package index containing the file list, chart lookup table, `toml` descriptor, and embedded `signature` object (`chick-pkg-sig-v4`, section 6 and [Signing and Trust](./02-signing-and-trust-spec.md)).

When reading a remote package root, a Client MUST require a non-directory `chick-pkg-index.json` (and its bound `chick-pkg.toml` when the index carries a `toml` descriptor). All legacy remote package fallbacks — separate `chick-pkg-sig.json`, explicit `chick-pkg.json`, TOML-without-index remote traversal, and unindexed plain-tree package sync — are retired in `v0.1.0` and MUST be rejected (`Package root must contain chick-pkg-index.json`). Legacy single-file/directory `appendIpfs` diff hints remain supported solely on the on-demand diff path ([Host Protocol §4.3](./03-host-protocol-spec.md#43-append-diffs-hintsappendipfs)).

Root metadata names are case-sensitive when selecting a representation. Any case spelling of `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`, `chick-pkg.sig.json`, or `chick-pkg.json` is a reserved metadata path and MUST be rejected as payload (section 5.1). A failure in `chick-pkg-index.json` or `chick-pkg.toml` MUST stop processing. A trusted source requires an embedded signature in `chick-pkg-index.json`. See [Signing and Trust](./02-signing-and-trust-spec.md). The standard publisher uploads the classified TOML tree plus the derived `chick-pkg-index.json` (with embedded `chick-pkg-sig-v4` signature). It never writes `chick-pkg-sig.json` or `chick-pkg.json`.

Throughout this specification, regexes match the entire input unless stated otherwise. Trimming means Java `String.trim()`, blank testing means `String.isBlank()`, and lowercasing uses `Locale.ROOT`. Lengths of Java strings count UTF-16 code units.

## 2. Author metadata — `chick-pkg.toml`

### 2.1 Parsing and fields

Producers MUST emit strictly TOML v1.0.0 in valid UTF-8. TOML v1.1.0 constructs—including multiline inline tables, trailing commas in inline tables, `\e` or `\xHH` basic-string escapes, and `HH:MM` time literals without seconds—are NOT supported and MUST be rejected. In the reference implementation, local reads fail on invalid UTF-8. For remote reads, `KuboClient.catString` replaces malformed byte sequences with U+FFFD before parsing.

Readers MUST reject null input and any syntax error, including duplicate definitions and TOML v1.1.0-only syntax. The reference uses TomlJ (TOML v1.0.0) and rejects the whole result when `hasErrors()` is true. It never uses a partial parse.

Typed reads are **fail-closed**. A key that is present with the wrong TOML type MUST be rejected with an error and MUST NOT be treated as absent or replaced by its default. Only an absent key selects its default. A string list is an array whose elements are all strings. A present value that is not an array, or an array containing any non-string element, is an error. A table-valued key (`[bga]`, `[preserve]`, `[sabun]`, `[ignore]`, `[x]`) whose value is not a table is an error. Unknown root keys, and unknown keys inside `[bga]` and `[preserve]`, do not affect classification. Unknown keys inside `[ignore]`, `[sabun]`, and `[[subpackages]]` are rejected (below). Tool- or community-specific metadata SHOULD live under `[x.<namespace>]` tables (`[x]` MUST be a table whose values are non-blank-named tables).

| Root key | Type | Requirement or default |
| --- | --- | --- |
| `schema` | integer | Required. MUST equal `1` at full integer width. |
| `id` | string | Required. MUST match `[a-z0-9][a-z0-9-]{0,63}` without trimming. |
| `name` | string | Missing or blank selects `id`. Validate as a package name (section 4). |
| `version` | string | Default `""`. Not trimmed. Accept empty or require the version grammar below. |
| `package_kind` | string | Default `"pack"`. When present, MUST be exactly `"pack"`, `"sabun"`, or `"collection"` (no trimming or case folding). Included in `chick-pkg-sig-v4` signing bytes. |
| `authors` | string list | Root key only. Default `[]`. |
| `event` | string | Root key only. Default `""`. |
| `preserve_stagefile` | boolean | Default `true`. Protect exact presentation references during automatic BGA detection. |
| `absorb_nested` | boolean | Default `false`. Controls undeclared nested roots (section 5.1). |
| `key_scope` | string | Absent inherits the selected signing key's scope. When present it MUST be exactly the string `publisher` or `package`, with no trimming or case folding. A blank or differently spelled value is rejected, not inherited. |

The legacy `[meta]` table is no longer read. A root document that supplies `authors` or `event` only under `[meta]` yields `[]` and `""`. The metadata editor removes those legacy entries when it rewrites the file (section 2.3).

There is a single version grammar. The legacy compact `YYYYMMDD` form is not accepted. The exact pattern is

```regex
\d+-(\d{1,2})-(\d{1,2})(?:-[A-Za-z0-9._-]+)?
```

Digits are ASCII. Producers SHOULD use `<year>-<month>-<day>-<tag>` or omit the tag and its hyphen, for example `2026-1-5-r1` or `2026-12-28`. Month and day are not zero-padded by requirement and each has one or two digits. After matching, the reader MUST require the month group to be in `1..12` and the day group to be in `1..31`. It does not check the number of days in a particular month or the year. A value outside those ranges, such as `2026-13-1` or `2026-1-0`, is rejected. A version MUST be quoted to encode a TOML string. The metadata editor requires a nonblank version (section 2.3).

| Table | Key | Meaning (default `[]` for lists, `""` for strings) |
| --- | --- | --- |
| `[bga]` | `include`, `exclude` | String lists. Force or clear BGA selection after automatic classification. Each element is a glob (section 5.1.1). |
| `[preserve]` | `paths` | String list. Set the per-file `preserve` flag on matching paths. Each element is a glob. |
| `[sabun]` | `org_md5`, `base_id`, `base_cid`, `base_ipns`, `base_public_key`, `overlay_mode` | `org_md5` is a descriptive base-chart MD5 string list. The remaining five keys are **Stage 2 pre-frozen schema fields** (validated and signed in `chick-pkg-sig-v4` in `v0.1.0`; automatic overlay runtime is deferred to `v0.2+`). Any other key in `[sabun]` MUST be rejected (`Unsupported key in [sabun]`). `base_id` (when nonempty) MUST match the root ID regex. `base_cid` (valid CID) and dynamic `base_ipns` (`k51...`) / `base_public_key` (32-byte Base64) are mutually exclusive. `overlay_mode` MUST be `"add_only"` or `"override"`, defaulting to `"add_only"` when any base target is present, else `""`. |
| `[ignore]` | `patterns` | String list. Additional exclusions. Each element is a glob. `patterns` is the only supported key. Any other key in `[ignore]`, including the former `paths`, MUST be rejected with `Only [ignore].patterns is supported`. There is no fallback between keys. |
| `[x.<namespace>]` | arbitrary | Extension namespace tables for external tools and communities. `[x]` MUST be a table whose entries are tables with non-blank namespace names; contents are preserved without affecting classification or `files_digest`. |

### 2.2 Composition — `[[subpackages]]` (Stage 2 pre-frozen schema)

Each array member MUST be a table containing only the supported keys below; any unknown key MUST be rejected (`Unsupported key in [[subpackages]] entry`). A missing `subpackages` value yields no references. A present value that is not an array of tables is an error. String fields are trimmed; wrong types are errors. In `v0.1.0`, subpackage declarations are parsed, validated, signed in `chick-pkg-sig-v4`, and excluded from parent scans; recursive subpackage synchronization runtime is deferred to `v0.2+`.

| Key | Type | Rule |
| --- | --- | --- |
| `id` | string | Required. Apply the root ID regex after trimming. IDs MUST be unique. |
| `path` | string | Use the trimmed child ID only when `path` is absent. Reject non-string values and explicitly blank strings. Normalize per section 4. Normalized paths MUST be unique after lowercasing. |
| `cid` | string | Default `""`. A nonempty value pins an exact snapshot and MUST match the CID pattern below. |
| `ipns` | string | Default `""`. A nonempty value MUST start with literal `k51`. |
| `public_key` | string | Default `""`. A nonempty value MUST decode as Java basic Base64 to exactly 32 bytes. |
| `required` | boolean | Default `true`. Marks whether a `v0.2+` runtime MUST resolve this subpackage or MAY treat it as optional. Included in `chick-pkg-sig-v4`. |
| `mode` | string | Optional declarative hint (`"pinned"` or `"dynamic"`). When `"pinned"`, `cid` MUST be nonempty; when `"dynamic"`, `ipns` or `public_key` MUST be nonempty. Any other value is rejected. |

```regex
Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,100}
```

After trimming, `ipns` and `public_key` MUST contain neither characters below U+0020 nor Java `Character.isWhitespace` characters. The CID check is lexical. TOML parsing checks the IPNS prefix only, deferring key derivation and comparison to chain verification.

A Producer declaring a verifiable child MUST supply either a fixed `cid` or a dynamic `ipns`, `public_key`, or both dynamic fields. The parser MUST reject mixed fixed and dynamic fields. With all three empty the parser retains an **unresolved** boundary. Chain verification MUST fail for that child, and a Producer MUST refuse to publish a package that contains any unresolved reference (`Cannot publish unresolved subpackages`). Both dynamic fields, when supplied, MUST identify the same key at verification.

### 2.3 Lossless editing

The metadata editor MUST require nonblank `id`, `name` and `version`. It MUST parse an existing document before editing and reject a present schema other than integer `1`. It MAY supply a missing schema. It MUST update only `schema`, `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile` and, when the caller supplies a value, `absorb_nested` at the root, removing the legacy `meta.authors` and `meta.event` entries. An omitted `absorb_nested` leaves the existing key untouched. When `event` is null or blank the editor MUST remove the root `event` key instead of writing `event = ""`. It MAY remove an emptied parent table only when no elements or attached comments remain.

A metadata reader (`meta-get`, `PackagePublisher.readMetadata`) reports `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile`, `absorb_nested` and `source_sha256`, the SHA-256 of the file's UTF-8 text. For a folder without `chick-pkg.toml` it reports `exists = false`, suggested defaults (`absorb_nested = false`, `event = ""`, `version` equal to today's local date as `<year>-<month>-<day>` without padding followed by `-r1`) and an empty `source_sha256`. An editor MAY pass the earlier `source_sha256` back as the expected hash. The save MUST then fail with `Metadata changed since it was loaded` when the current file's hash differs. The editor MUST also re-check the hash immediately before the atomic write and fail with `Metadata changed while saving` on a mismatch.

Editors MUST preserve unrelated keys, tables, ordering, comments and blank lines. TomlJ uses `Keep.LAYOUT`, skips unchanged values and emits CRLF if the original contains CRLF, otherwise LF. This permits changes to the spelling of edited values and normalization of mixed line endings. Before replacement, the editor MUST reparse the serialization and compare the requested metadata with the parsed values. It MUST refuse a mismatch, write atomically on success and reparse the saved file. Any byte change to the indexed TOML affects its hash.

## 3. JSON profile and Kubo delegation limits

### 3.1 JSON profile

Producers MUST emit a single JSON object in valid UTF-8. As in section 2.1, local reads fail on invalid UTF-8, while `KuboClient.catString` replaces malformed byte sequences with U+FFFD on remote reads.

Readers MUST apply the [strict JSON profile](./README.md) to the decoded text and require a single object. Reject duplicate member names at every level, trailing content, non-finite numeric conversions and nesting beyond the configured limit of 64. Integer fields require a token matching `-?(?:0|[1-9][0-9]*)` within signed 64-bit range. Compare the full value before any narrowing. Readers MUST reject `1.0`, `1e0`, `"1"` and `4294967297` as schema values.

*(Note: The former explicit `chick-pkg.json` manifest format is retired in `v0.1.0`; `chick-pkg.json` is now a reserved metadata filename and rejected as payload. All packages use `chick-pkg.toml` + `chick-pkg-index.json`.)*

### 3.2 Kubo delegation and metadata caps

`chick-pkg` `v0.1.0` maximizes delegation to Kubo for large package storage, transfer, and chunking. Artificial client-side payload size and entry-count caps (the former 100,000-entry, 4 GiB per-file, 16 GiB extraction, and 8 GiB download limits) are **retired**. Only the following metadata and chart-verification caps remain:

| Limit | Scope |
| --- | --- |
| 16 MiB | Each remote `chick-pkg.toml` or `chick-pkg-index.json` read via Kubo (`KuboClient.MAX_MANIFEST_BYTES`), and each locally generated `chick-pkg-index.json`. |
| 16 MiB | On-demand chart hash matching and single-file legacy `appendIpfs` downloads. A larger chart cannot satisfy an on-demand hash request. |

Streaming payload transfers remain protected by Kubo RPC idle watchdogs, expected-size/SHA-256 verification, and checked 64-bit byte accounting, without imposing artificial total-pack byte ceilings.

## 4. Path safety and portability

A Producer MUST use UTF-8 paths relative to the root with `/` separators. Readers MUST preserve spelling and case, including non-ASCII filenames. No Unicode normalization, transliteration or filename repair is applied.

1. Reject null or blank paths. Convert every `\` to `/`. Reject leading `/` (including UNC forms) and drive prefixes matching `^[A-Za-z]:.*`.
2. Split on `/`, retaining empty segments. Reject empty, `.` and `..` segments, including repeated or trailing separators.
3. Reject any segment ending in a period or ASCII space. Reject U+0000 through U+001F and any of `< > : " | ? *`. The colon ban includes Windows alternate data streams.
4. Reject any segment matching `(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\..*)?`, including device names with extensions. Rejoin the accepted segments with `/`.
5. Reject file paths that collide after lowercasing the whole normalized path. A Client SHOULD warn when a retained file path cannot be encoded as CP932 (MS932). This check MUST NOT reject the file. An unavailable encoder produces no warning.

Readers MUST trim surrounding whitespace from a **package name** before validation. The trimmed name MUST have 1–128 UTF-16 code units, pass the segment rules and never begin with `.`. It also forbids both separators and Java `\p{Cntrl}` characters. The 128-unit limit applies to package names. `PathSafety` sets no numeric length or depth cap for ordinary relative paths.

A filesystem operation MUST resolve paths strictly below its trusted base. Inspect the base and each existing component without following links. Reject symbolic links and entries reported as `isOther()`, including junctions exposed as reparse points. Check normalized containment and verify that the deepest existing component's real path stays within the real base. For an existing package directory, its real path MUST be a strict descendant of the trusted directory.

## 5. Deriving the TOML file index

### 5.1 Boundaries and two-tier ignores

**Package inclusion boundary.** A local Producer MUST start at a directory containing a regular `chick-pkg.toml`. The package contains every regular file below that root, at any depth, regardless of whether a chart file exists beside it. That includes charts, audio, static images, video, a root `README` and other author-bundled extras. The root `chick-pkg.toml` is also an indexed file. The only exclusions are the built-in and author ignores below, nested package roots and declared subpackage directories (below), and the derived index and signature files at the root. Empty directories hold no files and are not preserved. The song directories of section 5.2 decide only which directory *owns* a file for automatic BGA classification. They are not an inclusion filter.

**Reserved root metadata names.** A path whose first normalized segment equals `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`, `chick-pkg.sig.json`, or `chick-pkg.json` ignoring case is a *reserved metadata path* (`PathSafety.isReservedMetadataPath`). The predicate rejects every case variant of these five root names as payload. At the package root only the exact lowercase regular files `chick-pkg.toml` and `chick-pkg-index.json` are legitimate in `v0.1.0`. A local root entry that matches a reserved name case-insensitively but is a directory, a non-regular file or any other spelling (for example `CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json` or `Chick-Pkg.toml`) MUST fail the scan with `Non-canonical reserved metadata path`. A remote root listing that contains a non-canonical reserved entry, a directory with a reserved name, or a retired legacy root metadata file MUST be rejected with `Reserved metadata path`. A derived-index `files[].path` whose first segment is a reserved name MUST be rejected with `Reserved or non-normalized index path` (section 6.2). The exact lowercase `chick-pkg.toml` and `chick-pkg-index.json` files at the root of a TOML tree are handled as metadata, never as payload. A subscribing Client MUST NOT write `chick-pkg-index.json` into the installed package directory; it keeps its verified generation in `<dataDir>/indexes/<id>.json` ([Sync, WAL and State](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts)).

**Data directory isolation.** A local scan that is given the plugin data directory MUST fail with `Package and data directories must not overlap` when either directory lies inside the other. The check compares both the lexical absolute paths and the real paths (the nearest existing ancestor of a not-yet-created data directory is resolved first). It is therefore bidirectional: the data directory MUST NOT be a descendant of the package directory, and the package directory MUST NOT be a descendant of the data directory. Signing, publishing and `scan-local` supply the data directory. A scan without one skips only this check.

The local walk checks each encountered entry for links before skipping it. Both local and remote TOML walks MUST exclude a declared subpackage directory by relative path, ignoring case, even if `absorb_nested = true`. An undeclared subdirectory containing a regular `chick-pkg.toml` is a separate root by default. With absorption enabled, traverse its contents under the parent's rules and omit its own TOML. Both walks detect and exclude nested `chick-pkg.toml` files case-insensitively.

Apply the following exclusions before song discovery.

1. **Built-in.** Skip dot-directories and files named `.DS_Store`, `Thumbs.db` or `desktop.ini`, or starting with `._` or `.beatoraja-`, ignoring case. The local walk omits the exact root file `chick-pkg-index.json` (and retired legacy root files are rejected if non-canonical). Files with those names below the root are ordinary payload, and a root spelling that differs only by case fails the scan (above). Other dot-files are eligible.
2. **Author.** Exclude paths matching any `[ignore].patterns` glob, except the exact root path `chick-pkg.toml`. A later inclusion or preservation rule MUST NOT restore an ignored path.

Producers SHOULD publish only the retained files and the canonical root `chick-pkg-index.json` (with embedded signature).

#### 5.1.1 Glob dialect

`[ignore].patterns`, `[bga].include`, `[bga].exclude` and `[preserve].paths` share one portable glob dialect (`GlobMatcher`). It does not use the host filesystem or Java NIO `glob:` matching, so a package yields the same index and `files_digest` on Windows, Linux and macOS. A pattern is matched against the **whole** normalized root-relative path, which always uses `/` separators.

- **Case.** The pattern and the path are lowercased with `Locale.ROOT` before matching. Matching is always case-insensitive.
- **Separator.** `/` is the only separator. A backslash is never a separator. It is the escape character.
- **`*`** matches any run of zero or more characters other than `/`. **`?`** matches exactly one character other than `/`.
- **`**`** crosses directory boundaries only when it forms a whole path segment, meaning it is at the start of the pattern or follows `/`, and it is followed by `/` or ends the pattern. A segment `**/` matches zero or more complete leading directories, so `**/x` matches both the root file `x` and `a/b/x`. A trailing `**` matches everything below its prefix, including nested paths. A `**` that is not a whole segment, such as `a**b` or `**.psd`, behaves as two `*` and does not cross `/`.
- **Trailing `/`.** A pattern that ends with `/` is treated as that pattern followed by `**`. `Extras/` therefore matches every path below the directory `extras`, but not a file named `extras`.
- **Character classes.** `[abc]`, ranges such as `[a-z]` and negation with a leading `!` as in `[!b]` match exactly one character other than `/`. Inside a class a backslash escapes the next character. A missing closing `]` is an error.
- **Escapes.** `\` followed by any character matches that character literally. Use `\[SP\]` to match a folder named `[SP]` and `\*` for a literal asterisk. A trailing lone `\` is an error.
- **Errors.** An empty pattern, an unclosed class or a dangling escape MUST fail the scan with an `IOException` of the form `Invalid glob in <field> '<pattern>': <reason>`, where `<field>` is `[ignore].patterns`, `[bga].include`, `[bga].exclude` or `[preserve].paths`. Blank patterns are not skipped. Patterns are not trimmed, so surrounding whitespace is part of the pattern.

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
4. Assign `CHART` first by chart extension, then `BGA` for selected files, then `AUDIO` for `.wav`, `.ogg`, `.flac`, `.mp3` or `.opus`, otherwise `OTHER`. Independently set `preserve` by `[preserve].paths`. A local scan records byte length and SHA-256 for every retained file, including the root TOML.

## 6. Derived package index — `chick-pkg-index.json`

### 6.1 Role

Producers sort normalized scan paths and both index arrays (`charts` and `files`) by Java `String.compareTo` on the path, in UTF-16 code unit order. The JSON encoding is UTF-8. Directory iteration order, locale and platform case rules do not determine the order.

The derived index is a machine-generated, JSON-encoded copy of the file index of section 5 plus a chart lookup table and the embedded `chick-pkg-sig-v4` `signature` object. A Producer emits it at the package root next to `chick-pkg.toml`. It lets a Client learn every path, size, SHA-256, category, `preserve` flag, chart hash, and cryptographic signature of a generation by reading `chick-pkg-index.json` and `chick-pkg.toml` only, without traversing or hashing the remote tree. It is metadata, never payload (section 5.1), and it MUST NOT appear in the index that it describes or in `files_digest` ([Signing and Trust](./02-signing-and-trust-spec.md#41-files_digest)). Its authenticity is indirect. A Client rebuilds the signed file index from the `toml` and `files` members (section 6.3), so any change to a `path`, `fileSize`, `sha256`, `category` or `preserve` value invalidates the embedded signature. The `md5` and `org_md5` chart members are lookup hints and are not independently signed.

Producers MUST emit UTF-8 JSON and Readers MUST apply the [strict JSON profile](./README.md#5-external-dependency--codec-isolation) and the [exact-integer gate](./README.md#42-fail-closed-version-gates) to `schemaVersion`. Remote reads are capped at 16 MiB (section 3.2). The reference serializes the index pretty-printed and `ChickPkgIndex` is the reference implementation.

### 6.2 Schema

| Member | Type | Rule |
| --- | --- | --- |
| `schemaVersion` | integer | Required, exactly `1`. Otherwise reject with `Unsupported package index schema`. |
| `id` | string | Required and nonblank. When a TOML is present it MUST equal the TOML `id` (section 6.3). |
| `version` | string | Required string, MAY be empty. A nonempty value MUST match the version grammar of section 2.1, with month `0?[1-9]\|1[0-2]` and day `0?[1-9]\|[12]\d\|3[01]`. Violations fail with `Invalid package index id or version`. |
| `charts` | array of objects | Optional, default empty. Each chart is defined below. |
| `files` | array of objects | Required, MAY be empty. Lists every retained payload file **except** the root `chick-pkg.toml`. |
| `toml` | object | Optional file descriptor of the root `chick-pkg.toml`. When present it participates in `files_digest`. |
| `signature` | object | Optional embedded `chick-pkg-sig-v4` signature envelope ([Signing and Trust §3](./02-signing-and-trust-spec.md#3-embedded-signature-envelope--chick-pkg-indexjsonsignature)). Present on all signed packages; omitted on unsigned snapshots. |

Each `files[]` member and the `toml` member is an object with all five members below. None has a default.

| Member | Type | Rule |
| --- | --- | --- |
| `path` | string | Normalized relative path (section 4), unchanged by normalization. Reject duplicates and case collisions (lowercased path). For `files[]` the first path segment MUST NOT be a reserved metadata name (section 5.1). For `toml` the path MUST be exactly `chick-pkg.toml`. Violations fail with `Reserved or non-normalized index path`. |
| `fileSize` | integer | Required byte count, at least zero. |
| `sha256` | string | Required, 64 hexadecimal digits. The reader lowercases it. |
| `category` | string | Required, `chart`, `audio`, `bga` or `other` (case-insensitive on input, lowercase on output). Any other value fails with `Invalid category for <path>`. The `toml` descriptor MUST NOT be `chart`. |
| `preserve` | boolean | Required literal `true` or `false`. |

Each `charts[]` member is an object with the following members. Chart paths MUST be unique, otherwise reject with `Invalid or duplicate chart path`.

| Member | Type | Rule |
| --- | --- | --- |
| `path` | string | Required. MUST name a `files[]` entry (section 6.3). |
| `md5` | string | Required, 32 hexadecimal digits, lowercased by the reader. MD5 of the chart bytes. Used only as a legacy lookup key. |
| `sha256` | string | Required, 64 hexadecimal digits, lowercased by the reader. |
| `org_md5` | array of strings | Optional, default `[]`. Each element is a 32-digit MD5 of a base chart (parent hint), lowercased by the reader. A Producer omits the member when the list is empty. A non-array value or a malformed element rejects the document with `Invalid index list: org_md5` or `Invalid index hash`. |

Malformed hash text anywhere in the document fails with `Invalid index hash`.

### 6.3 Cross-checks and derivation

1. **Charts against files.** For every `charts[]` entry the Reader MUST find a `files[]` entry with the same `path`, require its category to be `chart` and require its `sha256` to equal the chart's `sha256`. Otherwise it MUST reject the whole index with `Chart disagrees with indexed file: <path>`. The `charts[]` list is a derived lookup. It adds no file and MUST NOT change the signed digest.
2. **Signed digest reconstruction.** A Client builds the file index for `files_digest` from the `toml` descriptor (when present) and every `files[]` member, in the sorted order and encoding of [section 4.1 of Signing and Trust](./02-signing-and-trust-spec.md#41-files_digest). The index file itself is not a member of that set.
3. **TOML binding.** When the root contains `chick-pkg.toml`, the Client MUST read it (16 MiB cap), parse it per section 2 and require its `id` and `version` to equal the index values (`Index and TOML id or version mismatch`). When `toml` is present the TOML bytes MUST match the descriptor's size and SHA-256 (`Indexed TOML digest mismatch`). A `toml` descriptor without a root TOML is rejected (`Missing indexed TOML`). A generation whose signature covers the TOML therefore MUST carry the `toml` descriptor.
4. **Metadata cap and warnings.** `chick-pkg-index.json` MUST NOT exceed 16 MiB (`Package index exceeds size limit`). Artificial client-side payload entry-count and total-byte caps are retired in `v0.1.0` (section 3.2); checked 64-bit arithmetic is still applied when summing `fileSize`. A Client MAY warn about paths that cannot be encoded as CP932 (section 4).
5. **Producer derivation.** The Producer derives the index from the same scan that it signs. `charts[]` contains one entry per retained `CHART` file with `md5` computed from the file bytes, `sha256` from the scan and `org_md5` set to the normalized `[sabun].org_md5` list when nonempty. The `toml` member holds the root `chick-pkg.toml` descriptor, `files[]` holds every other retained file (including policy-excluded BGA), and `signature` holds the embedded `chick-pkg-sig-v4` envelope. A Producer writes `chick-pkg-index.json` atomically into the package root and MUST upload exactly those bytes (Signing and Trust, section 6.3). The serialized index JSON MUST NOT exceed 16 MiB (`Package index exceeds size limit`).
6. **Hints are not proofs.** A Client MUST verify any requested chart hash against bytes that it has staged or installed ([Host Protocol](./03-host-protocol-spec.md#25-download-songdownload-v1)). A match in `charts[].md5` or `org_md5` alone MUST NOT satisfy a request.

## 7. Conformance and test vectors

The following inputs MUST parse independently. The TOML entry for `extra` creates an unresolved boundary. Expect `name = "demo"`, inherited signing scope, `authors = ["Team"]` and child path `extra`. Verification of that child MUST fail, and publishing this package MUST be refused.

```toml
schema = 1
id = "demo"
version = "2026-1-5-r1"
authors = ["Team"]
[[subpackages]]
id = "extra"
```

```json
{
  "schemaVersion": 1,
  "id": "demo",
  "version": "2026-1-5-r1",
  "charts": [
    {"path":"s/a.bms","md5":"900150983cd24fb0d6963f7d28e17f72","sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","org_md5":["d41d8cd98f00b204e9800998ecf8427e"]}
  ],
  "files": [
    {"path":"s/a.bms","fileSize":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","category":"chart","preserve":false}
  ]
}
```

For the index vector, the file bytes are ASCII `abc` without a newline. Expect `preserve = false` and `org_md5` equal to `["d41d8cd98f00b204e9800998ecf8427e"]`.

| Independent input or change | Expected result |
| --- | --- |
| TOML version `"2026-1-5"`, `"2026-01-05-r1"` or `"2026-12-28-r1"` | Accept each. |
| TOML version `"20260105"`, `"20260105-r1"`, `"2026-13-1"`, `"2026-1-0"` or `" 2026-1-5"` | Reject each. |
| TOML ID `"Demo"`, version `"1.0.0"`, `package_kind = "invalid"`, or duplicate `schema` | Reject each. |
| `[ignore]` with `patterns = "private/**"` (string, not array), `patterns = ["a", 1]`, or a key other than `patterns` such as `paths` | Reject each. |
| `[sabun]` with an unknown key, or both `base_cid` and `base_ipns`, or `overlay_mode = "replace"` | Reject each. |
| `[[subpackages]]` with an unknown key, `mode = "lazy"`, or `mode = "pinned"` without `cid` | Reject each. |
| `[x.community]` table with arbitrary keys | Accept and preserve under `extensions["community"]`. |
| `key_scope = ""`, `"Package"`, `" package"` or `1` | Reject each. Only the exact strings `publisher` and `package` are accepted. |
| Glob `**/X` against `x` and `a/b/x`; `Extras/` against `EXTRAS/sub/notes`; `**/\[sp\]/*.TMP` against `a/[SP]/z.tmp`; `**/[!b]1.pNg` against `a/[SP]/A1.PNG` | Match each. |
| Glob `*.psd` against `art/a.psd`; `[` or `a\` as a pattern | The first does not match. The other two fail the scan with `Invalid glob`. |
| A root entry named `CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json`, `Chick-Pkg.toml`, `chick-pkg.sig.json`, or `chick-pkg.json`, or an index `files[].path` naming any of the 5 reserved metadata files in any case | Reject each. |
| A derived index whose `charts[0].sha256` differs from the `sha256` of the `files[]` entry with the same `path`, or whose chart `path` is absent from `files[]` or not `chart` category | Reject with `Chart disagrees with indexed file`. |
| Child with both nonempty `cid` and `ipns` | Reject before checking either identifier. |
| JSON `{"schemaVersion":1,"id":"x","files":[],"files":[]}` | Reject duplicate key. |
| Index `fileSize` set to `4294967297` (> 4 GiB) | Accept (Kubo delegation; no artificial 4 GiB per-file cap). |
| `a\clip.mp4` and `A/CLIP.mp4` in one file index | Reject collision after normalization. |
| `../x`, `a//x`, `x:stream`, `aux.txt` or `a/b.` | Reject each. |
| The tree contains `s/a.bms`, `s/fx/v.avi`, `s/fx/v.bmp`, `s/free.mp4` and `s/title.mp4`. The chart contains `#BMP01 fx/v.bmp`, a CR and `#BANNER title.mp4` in that order. | With defaults, `s/fx/v.avi` and `s/free.mp4` are BGA. `s/fx/v.bmp` and `s/title.mp4` are OTHER. |

See the [signing vector](./02-signing-and-trust-spec.md) for a byte-level example and the [package guide](../docs/package-format.md) for authoring guidance.
