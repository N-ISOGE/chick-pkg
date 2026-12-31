# Package Format

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-01` |
| Status | Draft / Implemented in v0.1.0 |
| Schema Versions | `chick-pkg.toml` `schema = 1` · `chick-pkg.json` `schemaVersion = 1` · `chick-pkg-index.json` `schemaVersion = 1` |
| Reference Implementation | chick-pkg v0.1.0 (Java 17), [package code](../src/main/java/chickpkg/pkg/), [ChickPkgIndex](../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PathSafety](../src/main/java/chickpkg/ipfs/PathSafety.java), [TomlCodec](../src/main/java/chickpkg/toml/TomlCodec.java), [JsonCodec](../src/main/java/chickpkg/json/JsonCodec.java) |

## 1. Scope and terminology

The uppercase keywords MUST, MUST NOT, SHOULD, SHOULD NOT and MAY have the RFC 2119 meanings defined in the [suite index](./README.md). A **Producer** supplies a directory tree. A **Client** derives or reads an index of **payload files**, keyed by normalized paths relative to its **package root**. A **song directory** directly contains at least one retained chart. A **subpackage** has a separate identity and a boundary within the parent tree.

When reading a remote root, a Client MUST select the first applicable representation in this order.

1. A non-directory `chick-pkg-index.json` supplies the derived package index (section 6). The Client then reads the file list from it instead of traversing the tree.
2. Otherwise a non-directory `chick-pkg.toml` defines a tree to classify (sections 2, 4–5).
3. Otherwise a non-directory `chick-pkg.json` supplies the explicit index (section 3).
4. Otherwise an unsigned, untrusted root MAY be read as a legacy plain tree. Its file set MUST be nonempty. The Client assigns `CHART` by chart extension and `OTHER` otherwise, with `preserve = false`, version `legacy` and locally supplied ID and name.

Root metadata names are case-sensitive when selecting a representation. Any other case spelling of `chick-pkg.toml`, `chick-pkg-index.json` or `chick-pkg-sig.json` is a reserved path and is rejected (section 5.1). A failure in the selected representation MUST stop processing. A signature requires a manifest, and a trusted source requires a signature. See [Signing and Trust](./02-signing-and-trust-spec.md). The standard publisher uploads the classified TOML tree plus the derived `chick-pkg-index.json` (section 6) and `chick-pkg-sig.json`. It does not generate the explicit `chick-pkg.json` manifest.

Throughout this specification, regexes match the entire input unless stated otherwise. Trimming means Java `String.trim()`, blank testing means `String.isBlank()`, and lowercasing uses `Locale.ROOT`. Lengths of Java strings count UTF-16 code units.

## 2. Author metadata — `chick-pkg.toml`

### 2.1 Parsing and fields

Producers MUST emit TOML v1.0 in valid UTF-8. In the reference implementation, local reads fail on invalid UTF-8. For remote reads, `KuboClient.catString` replaces malformed byte sequences with U+FFFD before parsing.

Readers MUST reject null input and any syntax error, including duplicate definitions. The reference uses TomlJ and rejects the whole result when `hasErrors()` is true. It never uses a partial parse.

Typed reads are **fail-closed**. A key that is present with the wrong TOML type MUST be rejected with an error and MUST NOT be treated as absent or replaced by its default. Only an absent key selects its default. A string list is an array whose elements are all strings. A present value that is not an array, or an array containing any non-string element, is an error. A table-valued key (`[bga]`, `[preserve]`, `[sabun]`, `[ignore]`) whose value is not a table is an error. Unknown root keys, and unknown keys inside `[bga]`, `[preserve]` and `[sabun]`, do not affect classification. Unknown keys inside `[ignore]` are rejected (below).

| Root key | Type | Requirement or default |
| --- | --- | --- |
| `schema` | integer | Required. MUST equal `1` at full integer width. |
| `id` | string | Required. MUST match `[a-z0-9][a-z0-9-]{0,63}` without trimming. |
| `name` | string | Missing or blank selects `id`. Validate as a package name (section 4). |
| `version` | string | Default `""`. Not trimmed. Accept empty or require the version grammar below. |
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

| Table | Key | String-list meaning (default `[]`) |
| --- | --- | --- |
| `[bga]` | `include`, `exclude` | Force or clear BGA selection after automatic classification. Each element is a glob (section 5.1.1). |
| `[preserve]` | `paths` | Set the per-file `preserve` flag on matching paths. Each element is a glob. |
| `[sabun]` | `org_md5` | Descriptive base-chart references. The TOML reader neither validates their hashes nor triggers an overlay merge. |
| `[ignore]` | `patterns` | Additional exclusions. Each element is a glob. `patterns` is the only supported key. Any other key in `[ignore]`, including the former `paths`, MUST be rejected with `Only [ignore].patterns is supported`. There is no fallback between keys. |

### 2.2 Composition — `[[subpackages]]`

Each array member MUST be a table. A missing `subpackages` value yields no references. A present value that is not an array of tables is an error. Each field below MUST be a string when present (a wrong type is an error). Trim each and use the following rules.

| Key | Rule |
| --- | --- |
| `id` | Required. Apply the root ID regex after trimming. IDs MUST be unique. |
| `path` | Use the trimmed child ID only when `path` is absent. Reject non-string values and explicitly blank strings. Normalize per section 4. Normalized paths MUST be unique after lowercasing. |
| `cid` | Default `""`. A nonempty value pins an exact snapshot and MUST match the CID pattern below. |
| `ipns` | Default `""`. A nonempty value MUST start with literal `k51`. |
| `public_key` | Default `""`. A nonempty value MUST decode as Java basic Base64 to exactly 32 bytes. |

```regex
Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,100}
```

After trimming, `ipns` and `public_key` MUST contain neither characters below U+0020 nor Java `Character.isWhitespace` characters. The CID check is lexical. TOML parsing checks the IPNS prefix only, deferring key derivation and comparison to chain verification.

A Producer declaring a verifiable child MUST supply either a fixed `cid` or a dynamic `ipns`, `public_key`, or both dynamic fields. The parser MUST reject mixed fixed and dynamic fields. With all three empty the parser retains an **unresolved** boundary. Chain verification MUST fail for that child, and a Producer MUST refuse to publish a package that contains any unresolved reference (`Cannot publish unresolved subpackages`). Both dynamic fields, when supplied, MUST identify the same key at verification.

### 2.3 Lossless editing

The metadata editor MUST require nonblank `id`, `name` and `version`. It MUST parse an existing document before editing and reject a present schema other than integer `1`. It MAY supply a missing schema. It MUST update only `schema`, `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile` and, when the caller supplies a value, `absorb_nested` at the root, removing the legacy `meta.authors` and `meta.event` entries. An omitted `absorb_nested` leaves the existing key untouched. When `event` is null or blank the editor MUST remove the root `event` key instead of writing `event = ""`. It MAY remove an emptied parent table only when no elements or attached comments remain.

A metadata reader (`meta-get`, `PackagePublisher.readMetadata`) reports `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile`, `absorb_nested` and `source_sha256`, the SHA-256 of the file's UTF-8 text. For a folder without `chick-pkg.toml` it reports `exists = false`, suggested defaults (`absorb_nested = false`, `event = ""`, `version` equal to today's local date as `<year>-<month>-<day>` without padding followed by `-r1`) and an empty `source_sha256`. An editor MAY pass the earlier `source_sha256` back as the expected hash. The save MUST then fail with `Metadata changed since it was loaded` when the current file's hash differs. The editor MUST also re-check the hash immediately before the atomic write and fail with `Metadata changed while saving` on a mismatch.

Editors MUST preserve unrelated keys, tables, ordering, comments and blank lines. TomlJ uses `Keep.LAYOUT`, skips unchanged values and emits CRLF if the original contains CRLF, otherwise LF. This permits changes to the spelling of edited values and normalization of mixed line endings. Before replacement, the editor MUST reparse the serialization and compare the requested metadata with the parsed values. It MUST refuse a mismatch, write atomically on success and reparse the saved file. Any byte change to the indexed TOML affects its hash.

## 3. Explicit manifest — `chick-pkg.json`

### 3.1 JSON profile and root

Producers MUST emit a single JSON object in valid UTF-8. As in section 2.1, local reads fail on invalid UTF-8, while `KuboClient.catString` replaces malformed byte sequences with U+FFFD on remote reads.

Readers MUST apply the [strict JSON profile](./README.md) to the decoded text and require a single object. Reject duplicate member names at every level, trailing content, non-finite numeric conversions and nesting beyond the configured limit of 64. Integer fields require a token matching `-?(?:0|[1-9][0-9]*)` within signed 64-bit range. Compare the full value before any narrowing. Readers MUST reject `1.0`, `1e0`, `"1"` and `4294967297` as schema values. Optional typed fields use their fallback on type mismatch unless specified below.

| Member | Type | Rule |
| --- | --- | --- |
| `schemaVersion` | integer | Required, exactly `1`. |
| `id`, `name` | strings | At least one MUST be nonblank. Missing or blank `name` uses `id`. Missing or blank `id` uses the resolved name. Validate both as package names (section 4). The TOML slug regex does not apply. |
| `version` | string | Default `"0.0.0"`. No TOML version check or trimming. |
| `subscription` | string | Default `""`. |
| `files` | array of objects | Required, MAY be empty. Keys in the resulting index are normalized file paths. |
| `charts` | array of objects | Optional, defaults to no entries. |

### 3.2 Files and charts

For every hash string, trim and lowercase first. Empty strings count as absent. A nonempty MD5 MUST match `[0-9a-f]{32}` and a nonempty SHA-256 MUST match `[0-9a-f]{64}`. Reject malformed supplied hashes even if another valid hash is present.

Each `files` member MUST be an object with these fields.

| Member | Type | Rule |
| --- | --- | --- |
| `path` | string | Required normalized relative path (section 4). Reject duplicates and case collisions. Reject a reserved metadata path (section 5.1) with `Reserved metadata path in payload`. |
| `fileSize` | integer | Required byte count, at least zero and subject to section 3.3. |
| `sha256` | string | Required SHA-256 of the file bytes. |
| `category` | string | Emit `chart`, `audio`, `bga` or `other`. Trim and lowercase on input. Map the first three to `CHART`, `AUDIO`, `BGA`. All other or absent values yield `OTHER`. |
| `preserve` | boolean | Only literal `true` enables preservation. Default `false`. |

On an incoming file conflict, `preserve = true` keeps a differing untracked file or user edit in place. An unchanged managed copy can still be updated. This flag is independent of BGA selection and `preserve_stagefile`. See [Sync, WAL and State](./04-sync-wal-and-state-spec.md).

Each `charts` member MUST be an object with a safe `path` and at least one of the strings `md5` and `sha256`. Optional `org_sha256` is a SHA-256 string. Optional `org_md5` has the following normalization.

- Missing or null yields `[]`. A single string yields a singleton list after normalization, or `[]` if empty.
- For an array, normalize string elements in order, dropping empty strings and non-string elements. Retain duplicates.
- Reject any other outer type.

A chart is a diff chart if its normalized `org_md5` is nonempty or `org_sha256` is present after normalization. A diff-only manifest MUST contain at least one chart and every chart MUST be a diff chart. The parser does not enforce chart-path uniqueness, an extension check or membership in `files`. The explicit file index controls installation.

### 3.3 Limits

The reference defaults below are inclusive. A Client MUST reject an excess at the indicated stage. Configurable limits apply independently. One GiB is 2³⁰ bytes and one MiB is 2²⁰ bytes.

| Default | Scope |
| --- | --- |
| 100,000 entries | `files` length or files collected by remote tree traversal. No separate `charts` count check. |
| 4 GiB | Single indexed file, signed remote file hash or staged file download. |
| 16 GiB | Sum of declared `fileSize` values, using checked addition. |
| 8 GiB | Planned and cumulative package downloads. The manifest parser alone does not enforce this budget. |
| 16 MiB | Each remote TOML, JSON manifest or signature read via Kubo. |
| 64 MiB | Each chart read for remote TOML classification, also bounded by the single-file limit and remaining chart-read budget. |
| 16 MiB | On-demand chart hash matching and single-file legacy append downloads. A larger chart cannot satisfy an on-demand hash request. |

Remote chart reads share one download budget. Signed TOML verification separately hashes all classified files under the smaller of the extraction and download budgets. Staged transfers have their own download budget. These limits do not impose a local scan size cap.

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

**Reserved root metadata names.** A path whose first normalized segment equals `chick-pkg.toml`, `chick-pkg-index.json` or `chick-pkg-sig.json` ignoring case is a *reserved metadata path* (`PathSafety.isReservedMetadataPath`). The predicate rejects every case variant of these three root names as payload. The same predicate applies to the TOML scan, to a JSON manifest, to the derived index and to remote trees. At the package root only the exact lowercase regular files `chick-pkg.toml`, `chick-pkg-index.json` and `chick-pkg-sig.json` are legitimate. A local root entry that matches a reserved name case-insensitively but is a directory, a non-regular file or any other spelling (for example `CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json` or `Chick-Pkg.toml`) MUST fail the scan with `Non-canonical reserved metadata path`. A remote root listing that contains such an entry MUST be rejected with `Reserved metadata path`. A remote tree walk or a JSON `files[].path` that yields a reserved path as ordinary payload MUST be rejected with `Reserved metadata path in payload`. A derived-index `files[].path` whose first segment is a reserved name MUST be rejected with `Reserved or non-normalized index path` (section 6.2). The exact lowercase `chick-pkg.toml`, `chick-pkg-index.json` and `chick-pkg-sig.json` files at the root of a TOML tree are handled as metadata, never as payload. A subscribing Client MUST NOT write `chick-pkg-index.json` or `chick-pkg-sig.json` into the installed package directory; it keeps them in its own data directory ([Sync, WAL and State](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts)).

**Data directory isolation.** A local scan that is given the plugin data directory MUST fail with `Package and data directories must not overlap` when either directory lies inside the other. The check compares both the lexical absolute paths and the real paths (the nearest existing ancestor of a not-yet-created data directory is resolved first). It is therefore bidirectional: the data directory MUST NOT be a descendant of the package directory, and the package directory MUST NOT be a descendant of the data directory. Signing, publishing and `scan-local` supply the data directory. A scan without one skips only this check.

The local walk checks each encountered entry for links before skipping it. Both local and remote TOML walks MUST exclude a declared subpackage directory by relative path, ignoring case, even if `absorb_nested = true`. An undeclared subdirectory containing a regular `chick-pkg.toml` is a separate root by default. With absorption enabled, traverse its contents under the parent's rules and omit its own TOML. Both walks detect and exclude nested `chick-pkg.toml` files case-insensitively.

Apply the following exclusions before song discovery.

1. **Built-in.** Skip dot-directories and files named `.DS_Store`, `Thumbs.db` or `desktop.ini`, or starting with `._` or `.beatoraja-`, ignoring case. Both walks omit the exact root files `chick-pkg-index.json` and `chick-pkg-sig.json`. Files with those names below the root are ordinary payload, and a root spelling that differs only by case fails the scan (above). Other dot-files are eligible.
2. **Author.** Exclude paths matching any `[ignore].patterns` glob, except the exact root path `chick-pkg.toml`. A later inclusion or preservation rule MUST NOT restore an ignored path.

Remote TOML walks skip dot-directories and declared subpackages before descending. An absorbed child’s signature and index are ordinary payload. Only its TOML is omitted. For each retained entry, normalize the relative path before checking reserved names and duplicates. Reject repeated normalized paths before insertion and reject link names containing path separators.

After built-in exclusions, remote traversal normalizes paths, limits entries and checks case collisions before the classifier filters ignored paths. The classifier checks collisions again after filtering. Producers SHOULD publish only the retained files and the canonical root index and signature.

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

The derived index is a machine-generated, JSON-encoded copy of the file index of section 5 plus a chart lookup table. A Producer emits it at the package root next to the signature. It lets a Client learn every path, size, SHA-256, category, `preserve` flag and chart hash of a generation by reading the index, the TOML and the signature only, without traversing or hashing the remote tree. It is metadata, never payload (section 5.1), and it MUST NOT appear in the index that it describes or in `files_digest` ([Signing and Trust](./02-signing-and-trust-spec.md#41-files_digest)). Its authenticity is indirect. A Client rebuilds the signed file index from the `toml` and `files` members (section 6.3), so any change to a `path`, `fileSize`, `sha256`, `category` or `preserve` value invalidates the signature. The `md5` and `org_md5` chart members are lookup hints and are not independently signed.

Producers MUST emit UTF-8 JSON and Readers MUST apply the [strict JSON profile](./README.md#5-external-dependency--codec-isolation) and the [exact-integer gate](./README.md#42-fail-closed-version-gates) to `schemaVersion`. Remote reads are capped at 16 MiB (section 3.3). The reference serializes the index pretty-printed and `ChickPkgIndex` is the reference implementation.

### 6.2 Schema

| Member | Type | Rule |
| --- | --- | --- |
| `schemaVersion` | integer | Required, exactly `1`. Otherwise reject with `Unsupported package index schema`. |
| `id` | string | Required and nonblank. When a TOML is present it MUST equal the TOML `id` (section 6.3). |
| `version` | string | Required string, MAY be empty. A nonempty value MUST match the version grammar of section 2.1, with month `0?[1-9]\|1[0-2]` and day `0?[1-9]\|[12]\d\|3[01]`. Violations fail with `Invalid package index id or version`. |
| `charts` | array of objects | Optional, default empty. Each chart is defined below. |
| `files` | array of objects | Required, MAY be empty. Lists every retained payload file **except** the root `chick-pkg.toml`. |
| `toml` | object | Optional file descriptor of the root `chick-pkg.toml`. When present it participates in `files_digest`. |
| `subpackages` | array of objects | Optional lock overlay for declared `[[subpackages]]` entries (section 6.4). Omitted when empty. |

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
4. **Limits.** The `files` plus `toml` count MUST NOT exceed the entry limit (100,000), each `fileSize` MUST NOT exceed the single-file limit and the sum MUST NOT exceed the extraction limit (section 3.3), checked with the remaining-budget arithmetic of the reference (`Index exceeds entry limit`, `Indexed file exceeds extraction limits`). A Client MAY warn about paths that cannot be encoded as CP932 (section 4).
5. **Producer derivation.** The Producer derives the index from the same scan that it signs. `charts[]` contains one entry per retained `CHART` file with `md5` computed from the file bytes, `sha256` from the scan and `org_md5` set to the normalized `[sabun].org_md5` list when nonempty. The `toml` member holds the root `chick-pkg.toml` descriptor and `files[]` holds every other retained file, including policy-excluded BGA. A Producer MUST write the index text before signing and MUST upload exactly those bytes (Signing and Trust, section 6.3). The index limits the generation to 16 MiB of JSON (`Package index exceeds size limit`).
6. **Hints are not proofs.** A Client MUST verify any requested chart hash against bytes that it has staged or installed ([Host Protocol](./03-host-protocol-spec.md#25-download-songdownload-v1)). A match in `charts[].md5` or `org_md5` alone MUST NOT satisfy a request.

### 6.4 Optional subpackage lock overlay

Producers MAY include an optional `subpackages` array inside `chick-pkg-index.json` (`schemaVersion = 1`) to pin dynamic `[[subpackages]]` snapshots without modifying `chick-pkg.toml` or introducing additional root metadata files. The `[[subpackages]]` XOR rules of section 2.2 remain unchanged.

**Entrypoint boundary.** A Client MUST always resolve the external parent `ipns` or `cid` address via Kubo first to obtain the parent root CID, then read the bundled `chick-pkg.toml`, `chick-pkg-index.json` and `chick-pkg-sig.json`, and verify the parent signature ([Signing and Trust](./02-signing-and-trust-spec.md#52-subscriptions-and-tofu)) before interpreting any subpackage declaration or lock overlay.

Each `subpackages[]` item MUST be an object with the following members. Duplicate `id` values fail with `Duplicate index subpackage id: <id>`.

| Member | Type | Rule |
| --- | --- | --- |
| `id` | string | Required. Trimmed value MUST match `[a-z0-9][a-z0-9-]{0,63}` and MUST refer to a declared `[[subpackages]]` entry (`Undeclared subpackage overlay: <id>`). |
| `pin_cid` | string | Optional, default `""`. When present MUST be a string; when nonempty MUST match the CID pattern of section 2.2 (`Invalid index subpackage pin_cid: <id>`). |
| `files_digest` | string | Optional, default `""`. When present MUST be a string; when nonempty MUST be 64 hexadecimal digits, lowercased by the reader (`Invalid index hash`). |

**Resolution priority table:**

| `chick-pkg.toml` declaration | `chick-pkg-index.json` overlay | Mode | Runtime rule | Reproducible |
| --- | --- | --- | --- | --- |
| Fixed `cid` | Absent, or `pin_cid == cid` | `pinned_toml` | Resolve `cid`; verify `files_digest` when supplied. | Yes |
| Fixed `cid` | `pin_cid != cid` | **Error** | Reject immediately (`Subpackage overlay pin_cid conflicts with fixed cid: <id>`). | — |
| Dynamic `ipns`/`public_key` | Nonempty `pin_cid` | `dynamic_pinned_overlay` | Prefer `pin_cid` (skip live IPNS lookup); verify optional `files_digest` and child signature against `public_key`/`ipns`. | Yes |
| Dynamic `ipns`/`public_key` | Absent or empty `pin_cid` | `dynamic_live_ipns` | Fall back to live `ipns` resolution, verify child signature against `public_key`/`ipns`, and emit an explicit non-reproducibility warning. | No (warning) |
| Unresolved | Absent | `unresolved` | Publishing refused; chain verification fails. | No |
| Unresolved | Present | **Error** | Reject (`Cannot overlay unresolved subpackage: <id>`). | — |

A declaration whose `id` equals the parent package ID or any ancestor ID MUST fail with `Circular subpackage reference detected: <id>`. Automatic recursive remote subpackage downloading (Stage 2) is deferred to `v0.2+`; in `v0.1.0` clients validate overlays, surface resolution modes and warnings in `inspect`, sync and `verify-offline`, and verify individual child links via `verifySubpackageChain`.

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
  "files": [
    {"path":"s/a.bms","fileSize":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","category":"chart"}
  ],
  "charts": [
    {"path":"s/a.bms","md5":"900150983cd24fb0d6963f7d28e17f72","org_md5":" D41D8CD98F00B204E9800998ECF8427E "}
  ]
}
```

For the JSON vector, the file bytes are ASCII `abc` without a newline. Expect `name = "demo"`, `preserve = false` and `org_md5` equal to `["d41d8cd98f00b204e9800998ecf8427e"]`. The manifest is diff-only.

| Independent input or change | Expected result |
| --- | --- |
| TOML version `"2026-1-5"`, `"2026-01-05-r1"` or `"2026-12-28-r1"` | Accept each. |
| TOML version `"20260105"`, `"20260105-r1"`, `"2026-13-1"`, `"2026-1-0"` or `" 2026-1-5"` | Reject each. |
| TOML ID `"Demo"`, version `"1.0.0"` or duplicate `schema` | Reject each. |
| `[ignore]` with `patterns = "private/**"` (string, not array), `patterns = ["a", 1]`, or a key other than `patterns` such as `paths` | Reject each. |
| `key_scope = ""`, `"Package"`, `" package"` or `1` | Reject each. Only the exact strings `publisher` and `package` are accepted. |
| Glob `**/X` against `x` and `a/b/x`; `Extras/` against `EXTRAS/sub/notes`; `**/\[sp\]/*.TMP` against `a/[SP]/z.tmp`; `**/[!b]1.pNg` against `a/[SP]/A1.PNG` | Match each. |
| Glob `*.psd` against `art/a.psd`; `[` or `a\` as a pattern | The first does not match. The other two fail the scan with `Invalid glob`. |
| A root entry named `CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json` or `Chick-Pkg.toml`, or a JSON `files[].path` of `chick-pkg.toml`, `chick-pkg-index.json` or `chick-pkg-sig.json` in any case | Reject each. |
| A derived index whose `charts[0].sha256` differs from the `sha256` of the `files[]` entry with the same `path`, or whose chart `path` is absent from `files[]` or not `chart` category | Reject with `Chart disagrees with indexed file`. |
| Child with both nonempty `cid` and `ipns` | Reject before checking either identifier. |
| JSON `{"schemaVersion":1,"id":"x","files":[],"files":[]}` | Reject duplicate key. |
| JSON `fileSize` set to `4294967297` with default limits | Reject a file over 4 GiB. |
| `a\clip.mp4` and `A/CLIP.mp4` in one file index | Reject collision after normalization. |
| `../x`, `a//x`, `x:stream`, `aux.txt` or `a/b.` | Reject each. |
| The tree contains `s/a.bms`, `s/fx/v.avi`, `s/fx/v.bmp`, `s/free.mp4` and `s/title.mp4`. The chart contains `#BMP01 fx/v.bmp`, a CR and `#BANNER title.mp4` in that order. | With defaults, `s/fx/v.avi` and `s/free.mp4` are BGA. `s/fx/v.bmp` and `s/title.mp4` are OTHER. |

See the [signing vector](./02-signing-and-trust-spec.md) for a byte-level example and the [package guide](../docs/package-format.md) for authoring guidance.
