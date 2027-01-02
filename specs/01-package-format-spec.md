# Package Format

| Field | Value |
| --- | --- |
| Spec ID | `CHICKPKG-SPEC-01` |
| Status | Draft / Implemented in v0.1.0 |
| Schema Versions | `chick-pkg.toml` `schema = 1` · `chick-pkg-index.json` `schemaVersion = 1` (with optional embedded `signature`, `chick-pkg-sig-v4`) |
| Reference Implementation | chick-pkg v0.1.0 (Java 17), [package code](../src/main/java/chickpkg/pkg/), [ChickPkgIndex](../src/main/java/chickpkg/pkg/ChickPkgIndex.java), [PathSafety](../src/main/java/chickpkg/ipfs/PathSafety.java), [TomlCodec](../src/main/java/chickpkg/toml/TomlCodec.java), [JsonCodec](../src/main/java/chickpkg/json/JsonCodec.java) |

## 1. Scope and terminology

The uppercase keywords MUST, MUST NOT, SHOULD, SHOULD NOT and MAY have the RFC 2119 meanings defined in the [suite index](./README.md). A **Producer** supplies a directory tree. A **Client** derives or reads an index of **payload files**, keyed by normalized paths relative to its **package root**. A **song directory** directly contains at least one retained chart. A **subpackage** has a separate identity and a boundary within the parent tree.

**Official packaging target boundary.** `chick-pkg` officially targets **BMS leaf-chart-based packages** — single songs, multi-song packs, diff/sabun chart packs, and (in Stage 2) composite packs referencing declared subpackages. Automatic classification (`CHART`, `BGA`, `AUDIO`, `OTHER`), leaf-song reverse-tracing, and chart-hash lookup are designed around BMS/BMSON song trees. `chick-pkg` is **not** a general-purpose executable, OS-package, or arbitrary archive distributor.

**Pure 2-file root metadata contract.** A published package root allows **at most two** metadata files, both under exact lowercase names:

1. `chick-pkg-index.json` (**required** on every remote package root) — the derived package index (`schemaVersion = 1`, section 6), carrying an optional top-level embedded `signature` object (`chick-pkg-sig-v4`, [Signing and Trust](./02-signing-and-trust-spec.md)).
2. `chick-pkg.toml` (**required** on local authoring roots; optional on remote roots only when `chick-pkg-index.json` omits its `toml` descriptor) — author metadata (section 2).

Legacy single-file manifests (`chick-pkg.json`, `chick-pkg.manifest.json`), separate signature files (`chick-pkg-sig.json`, `chick-pkg.sig.json`), manifestless plain-directory traversal, and remote TOML-only traversal without `chick-pkg-index.json` are **removed**. A remote root lacking a canonical regular `chick-pkg-index.json` MUST be rejected (`Package root is missing required chick-pkg-index.json`). Any case variant of `chick-pkg.toml` or `chick-pkg-index.json` other than exact lowercase, and **all** case variants of `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, and `chick-pkg.manifest.json`, are reserved/forbidden metadata paths and MUST be rejected (section 5.1). A failure in the index, TOML, or embedded signature MUST stop processing. A trusted source requires a valid embedded signature. See [Signing and Trust](./02-signing-and-trust-spec.md). The standard publisher uploads the classified TOML tree plus the derived (and optionally signed) `chick-pkg-index.json` — pure 2-file metadata only.

Throughout this specification, regexes match the entire input unless stated otherwise. Trimming means Java `String.trim()`, blank testing means `String.isBlank()`, and lowercasing uses `Locale.ROOT`. Lengths of Java strings count UTF-16 code units.

## 2. Author metadata — `chick-pkg.toml`

### 2.1 Parsing and fields

Producers MUST emit strictly TOML v1.0.0 in valid UTF-8. TOML v1.1.0 constructs—including multiline inline tables, trailing commas in inline tables, `\e` or `\xHH` basic-string escapes, and `HH:MM` time literals without seconds—are NOT supported and MUST be rejected. In the reference implementation, local reads fail on invalid UTF-8. For remote reads, `KuboClient.catString` replaces malformed byte sequences with U+FFFD before parsing.

Readers MUST reject null input and any syntax error, including duplicate definitions and TOML v1.1.0-only syntax. The reference uses TomlJ (TOML v1.0.0) and rejects the whole result when `hasErrors()` is true. It never uses a partial parse.

Typed reads are **fail-closed**. A key that is present with the wrong TOML type MUST be rejected with an error and MUST NOT be treated as absent or replaced by its default. Only an absent key selects its default. A string list is an array whose elements are all strings. A present value that is not an array, or an array containing any non-string element, is an error. A table-valued key (`[bga]`, `[preserve]`, `[sabun]`, `[ignore]`, `[x]`) whose value is not a table is an error.

**Strict top-level schema and `[x.<namespace>]` extension tables.** Every top-level key in `chick-pkg.toml` MUST be one of the defined root keys (`schema`, `id`, `name`, `version`, `authors`, `event`, `preserve_stagefile`, `absorb_nested`, `key_scope`), defined tables (`bga`, `preserve`, `sabun`, `ignore`, `subpackages`), or the reserved extension namespace table `x`. Any other top-level key or table (including a legacy `[meta]` table) MUST be rejected fail-closed (`Unsupported top-level key in chick-pkg.toml: <key>`). Inside `[x]`, every direct member MUST be a namespaced table `[x.<namespace>]` (for example `[x.event]`, `[x.my_tool]`); scalar keys directly under `[x]` MUST be rejected (`Only [x.<namespace>] tables are allowed under [x]`). Contents of `[x.<namespace>]` tables are passed through unvalidated by the parser and preserved verbatim by lossless metadata edits (section 2.3). Unknown keys inside `[bga]`, `[preserve]` and `[sabun]` do not affect classification; unknown keys inside `[ignore]` are rejected (below).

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

The legacy `[meta]` table is rejected as an unsupported top-level key. Authors migrating from legacy files must move `authors` and `event` to the root level.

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
| `[x.<namespace>]` | *(any)* | User/tool extension tables. Passed through unvalidated and preserved across lossless edits. Direct scalar keys under `[x]` are rejected. |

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

## 3. Metadata caps and Kubo streaming limits

### 3.1 Strict JSON profile

Producers MUST emit a single JSON object in valid UTF-8 for `chick-pkg-index.json`. Local reads fail on invalid UTF-8, while `KuboClient.catString` replaces malformed byte sequences with U+FFFD on remote reads.

Readers MUST apply the [strict JSON profile](./README.md) to the decoded text and require a single object. Reject duplicate member names at every level, trailing content, non-finite numeric conversions and nesting beyond the configured limit of 64. Integer fields require a token matching `-?(?:0|[1-9][0-9]*)` within signed 64-bit range. Compare the full value before any narrowing. Readers MUST reject `1.0`, `1e0`, `"1"` and `4294967297` as schema values.

### 3.2 Metadata caps vs. payload streaming

`chick-pkg` enforces hard byte caps **only** on in-memory metadata documents and single-file chart hash checks. Bulk payload file counts, single payload file sizes, and cumulative package download/extract sizes are **not** capped by artificial `chick-pkg` constants (the former `Limits.DEFAULT` 100,000-entry / 4 GiB / 8 GiB / 16 GiB limits are removed); instead, payload transfers stream directly through Kubo bounded by Kubo's streaming idle watchdog and available disk space. One MiB is 2²⁰ bytes.

| Limit | Scope |
| --- | --- |
| 16 MiB (`MAX_MANIFEST_BYTES`) | Each remote or published `chick-pkg.toml` or `chick-pkg-index.json` (including its embedded `signature`) read or written. |
| 16 MiB (`MAX_CHART_BYTES`) | On-demand chart hash matching and single-file legacy `append_ipfs` downloads. A larger chart cannot satisfy an on-demand hash request. |

*(Legacy `chick-pkg.json` explicit manifests are removed and rejected as reserved/forbidden metadata paths; see section 5.1.)*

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

**Package inclusion boundary.** A local Producer MUST start at a directory containing a regular `chick-pkg.toml`. The package contains every regular file below that root, at any depth, regardless of whether a chart file exists beside it. That includes charts, audio, static images, video, a root `README` and other author-bundled extras. The root `chick-pkg.toml` is also an indexed file. The only exclusions are the built-in and author ignores below, nested package roots and declared subpackage directories (below), and the derived `chick-pkg-index.json` file at the root. Empty directories hold no files and are not preserved. The song directories of section 5.2 decide only which directory *owns* a file for automatic BGA classification. They are not an inclusion filter.

**Reserved and forbidden root metadata names.** A path whose first normalized segment equals any of the following ignoring case is a *reserved metadata path* (`PathSafety.isReservedMetadataPath`):

- **Canonical root metadata (exact lowercase regular files only):** `chick-pkg.toml`, `chick-pkg-index.json`.
- **Forbidden legacy/detached metadata (rejected in ALL case variants):** `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, `chick-pkg.manifest.json`.

The predicate rejects every case variant of all six names as payload. At the package root **only** the exact lowercase regular files `chick-pkg.toml` and `chick-pkg-index.json` are legitimate. A local root entry that matches a reserved name case-insensitively but is forbidden, a directory, a non-regular file or a non-lowercase spelling (for example `chick-pkg-sig.json`, `chick-pkg.json`, `Chick-Pkg-Index.json` or `Chick-Pkg.toml`) MUST fail the scan with `Non-canonical reserved metadata path`. A remote root listing that contains such an entry MUST be rejected with `Reserved metadata path`. A derived-index `files[]` path whose first segment is a reserved name MUST be rejected with `Reserved or non-normalized index path` (section 6.2). The exact lowercase `chick-pkg.toml` and `chick-pkg-index.json` files at the root are handled as metadata, never as payload. A subscribing Client MUST NOT write `chick-pkg-index.json` into the installed package directory; it keeps its single consolidated copy in `<dataDir>/indexes/<id>.json` ([Sync, WAL and State](./04-sync-wal-and-state-spec.md#36-per-subscription-artifacts)).

**Data directory isolation.** A local scan that is given the plugin data directory MUST fail with `Package and data directories must not overlap` when either directory lies inside the other. The check compares both the lexical absolute paths and the real paths (the nearest existing ancestor of a not-yet-created data directory is resolved first). It is therefore bidirectional: the data directory MUST NOT be a descendant of the package directory, and the package directory MUST NOT be a descendant of the data directory. Signing, publishing and `scan-local` supply the data directory. A scan without one skips only this check.

The local walk checks each encountered entry for links before skipping it. Both local and remote TOML walks MUST exclude a declared subpackage directory by relative path, ignoring case, even if `absorb_nested = true`. An undeclared subdirectory containing a regular `chick-pkg.toml` is a separate root by default. With absorption enabled, traverse its contents under the parent's rules and omit its own TOML. Both walks detect and exclude nested `chick-pkg.toml` files case-insensitively.

Apply the following exclusions before song discovery.

1. **Built-in.** Skip dot-directories and files named `.DS_Store`, `Thumbs.db` or `desktop.ini`, or starting with `._` or `.beatoraja-`, ignoring case. The local scan omits the exact root file `chick-pkg-index.json`. Forbidden root names (`chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, `chick-pkg.manifest.json`) and non-lowercase spellings of `chick-pkg.toml` or `chick-pkg-index.json` fail the scan (above). Other dot-files are eligible.
2. **Author.** Exclude paths matching any `[ignore].patterns` glob, except the exact root path `chick-pkg.toml`. A later inclusion or preservation rule MUST NOT restore an ignored path.

Producers MUST publish only the retained payload files, the root `chick-pkg.toml`, and the canonical root `chick-pkg-index.json` (with embedded `signature` when signed).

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

The derived index is a machine-generated, JSON-encoded copy of the file index of section 5 plus a chart lookup table and an optional embedded `signature` object (`chick-pkg-sig-v4`, [Signing and Trust](./02-signing-and-trust-spec.md)). A Producer emits it at the package root as `chick-pkg-index.json`. It lets a Client learn every path, size, SHA-256, category, `preserve` flag, chart hash, and cryptographic signature of a generation by reading only `chick-pkg-index.json` (and `chick-pkg.toml` when indexed), without traversing or hashing the remote tree. It is metadata, never payload (section 5.1), and it MUST NOT appear in the index that it describes or in `files_digest` ([Signing and Trust](./02-signing-and-trust-spec.md#41-files_digest)). Its authenticity is indirect. A Client rebuilds the signed file index from the `toml` and `files` members (section 6.3), so any change to a `path`, `fileSize`, `sha256`, `category` or `preserve` value invalidates the embedded signature. The `md5` and `org_md5` chart members are lookup hints and are not independently signed.

Producers MUST emit UTF-8 JSON and Readers MUST apply the [strict JSON profile](./README.md#5-external-dependency--codec-isolation) and the [exact-integer gate](./README.md#42-fail-closed-version-gates) to `schemaVersion`. Remote and published index reads/writes are capped at 16 MiB (section 3.2). The reference serializes the index pretty-printed and `ChickPkgIndex` is the reference implementation.

### 6.2 Schema

| Member | Type | Rule |
| --- | --- | --- |
| `schemaVersion` | integer | Required, exactly `1`. Otherwise reject with `Unsupported package index schema`. |
| `id` | string | Required and nonblank. When a TOML is present it MUST equal the TOML `id` (section 6.3). |
| `version` | string | Required string, MAY be empty. A nonempty value MUST match the version grammar of section 2.1, with month `0?[1-9]\|1[0-2]` and day `0?[1-9]\|[12]\d\|3[01]`. Violations fail with `Invalid package index id or version`. |
| `charts` | array of objects | Optional, default empty. Each chart is defined below. |
| `files` | array of objects | Required, MAY be empty. Lists every retained payload file **except** the root `chick-pkg.toml`. |
| `toml` | object | Optional file descriptor of the root `chick-pkg.toml`. When present it participates in `files_digest`. |
| `signature` | object | Optional embedded `chick-pkg-sig-v4` signature envelope ([Signing and Trust section 3](./02-signing-and-trust-spec.md#3-embedded-signature-envelope--chick-pkg-indexjson-signature)). Omitted on unsigned packages; if present and not an object, reject fail-closed. |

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
4. **Size validation.** Each `fileSize` MUST be a non-negative integer; there is no artificial entry-count, per-file, or cumulative extraction byte cap on payload files (section 3.2). A Client MAY warn about paths that cannot be encoded as CP932 (section 4).
5. **Producer derivation.** The Producer derives the index from the same scan that it signs. `charts[]` contains one entry per retained `CHART` file with `md5` computed from the file bytes, `sha256` from the scan and `org_md5` set to the normalized `[sabun].org_md5` list when nonempty. The `toml` member holds the root `chick-pkg.toml` descriptor and `files[]` holds every other retained file, including policy-excluded BGA. When signing, the Producer embeds the resulting `chick-pkg-sig-v4` `signature` object directly into `chick-pkg-index.json` (Signing and Trust, section 6.3) and MUST upload those exact bytes. The serialized index (including any embedded `signature`) is capped at 16 MiB of UTF-8 JSON (`Package index exceeds size limit`).
6. **Hints are not proofs.** A Client MUST verify any requested chart hash against bytes that it has staged or installed ([Host Protocol](./03-host-protocol-spec.md#25-download-songdownload-v1)). A match in `charts[].md5` or `org_md5` alone MUST NOT satisfy a request.

## 7. Conformance and test vectors

The following inputs MUST parse independently. The TOML entry for `extra` creates an unresolved boundary. Expect `name = "demo"`, inherited signing scope, `authors = ["Team"]` and child path `extra`. Verification of that child MUST fail, and publishing this package MUST be refused.

```toml
schema = 1
id = "demo"
version = "2026-1-5-r1"
authors = ["Team"]
[x.event]
code = "BMS2026"
[[subpackages]]
id = "extra"
```

```json
{
  "schemaVersion": 1,
  "id": "demo",
  "version": "2026-1-5-r1",
  "files": [
    {"path":"s/a.bms","fileSize":3,"sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","category":"chart","preserve":false}
  ],
  "charts": [
    {"path":"s/a.bms","md5":"900150983cd24fb0d6963f7d28e17f72","sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad","org_md5":["d41d8cd98f00b204e9800998ecf8427e"]}
  ]
}
```

For the `chick-pkg-index.json` vector, the file bytes are ASCII `abc` without a newline, and `org_md5` is `["d41d8cd98f00b204e9800998ecf8427e"]`.

| Independent input or change | Expected result |
| --- | --- |
| TOML version `"2026-1-5"`, `"2026-01-05-r1"` or `"2026-12-28-r1"` | Accept each. |
| TOML version `"20260105"`, `"20260105-r1"`, `"2026-13-1"`, `"2026-1-0"` or `" 2026-1-5"` | Reject each. |
| TOML ID `"Demo"`, version `"1.0.0"` or duplicate `schema` | Reject each. |
| TOML undefined top-level key (`foo = 1`, `[custom]`, `[meta]`) or scalar under `[x]` (`[x]` `flag = true`) | Reject each fail-closed. |
| TOML `[x.my_tool]` with arbitrary keys/values | Accept and preserve verbatim across lossless edits. |
| `[ignore]` with `patterns = "private/**"` (string, not array), `patterns = ["a", 1]`, or a key other than `patterns` such as `paths` | Reject each. |
| `key_scope = ""`, `"Package"`, `" package"` or `1` | Reject each. Only the exact strings `publisher` and `package` are accepted. |
| Glob `**/X` against `x` and `a/b/x`; `Extras/` against `EXTRAS/sub/notes`; `**/\[sp\]/*.TMP` against `a/[SP]/z.tmp`; `**/[!b]1.pNg` against `a/[SP]/A1.PNG` | Match each. |
| Glob `*.psd` against `art/a.psd`; `[` or `a\` as a pattern | The first does not match. The other two fail the scan with `Invalid glob`. |
| A root entry named `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, `chick-pkg.manifest.json` (any case), or `Chick-Pkg-Index.json` / `Chick-Pkg.toml`, or a `files[].path` matching any reserved name in any case | Reject each. |
| A remote root without `chick-pkg-index.json` (plain directory or TOML-only directory) | Reject with missing required `chick-pkg-index.json`. |
| A derived index whose `charts[0].sha256` differs from the `sha256` of the `files[]` entry with the same `path`, or whose chart `path` is absent from `files[]` or not `chart` category | Reject with `Chart disagrees with indexed file`. |
| Child with both nonempty `cid` and `ipns` | Reject before checking either identifier. |
| JSON `{"schemaVersion":1,"id":"x","files":[],"files":[]}` | Reject duplicate key. |
| `chick-pkg-index.json` or `chick-pkg.toml` exceeding 16 MiB | Reject metadata size limit. |
| `a\clip.mp4` and `A/CLIP.mp4` in one file index | Reject collision after normalization. |
| `../x`, `a//x`, `x:stream`, `aux.txt` or `a/b.` | Reject each. |
| The tree contains `s/a.bms`, `s/fx/v.avi`, `s/fx/v.bmp`, `s/free.mp4` and `s/title.mp4`. The chart contains `#BMP01 fx/v.bmp`, a CR and `#BANNER title.mp4` in that order. | With defaults, `s/fx/v.avi` and `s/free.mp4` are BGA. `s/fx/v.bmp` and `s/title.mp4` are OTHER. |

See the [signing vector](./02-signing-and-trust-spec.md) for a byte-level example and the [package guide](../docs/package-format.md) for authoring guidance.
