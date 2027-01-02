# Package Format (`chick-pkg.toml`)

A `chick-pkg` package is a **BMS leaf-chart-based folder** (single song, multi-song pack, sabun/diff pack, or future Stage 2 composite pack) defined by two boundaries:
- **Upper boundary:** the folder containing `./chick-pkg.toml` is the package root.
- **Leaf boundary:** chart files (`.bms`, `.bme`, `.bml`, `.pms`, `.bmson`) at any nesting depth define chart nodes.

> **Target boundary:** `chick-pkg` officially targets BMS/BMSON chart-based song packages and is **not** a general-purpose executable or arbitrary archive distributor.

Authors write ~7 lines of metadata once; chart discovery, video BGA detection with optional author overrides, ignore filtering, and hash indexing are performed automatically.

---

## 1. Author Metadata (`./chick-pkg.toml`)

```toml
schema = 1
id = "sample-pack"            # lowercase [a-z0-9][a-z0-9-]{0,63}
name = "Sample Pack"          # display name (subscription folder name is configured per subscription; on-demand uses cid-<prefix>)
version = "2026-12-28-r1"     # <year>-<month>-<day>[-<tag>], no forced 0-padding (e.g. 2026-1-5-r1); month 1-12, day 1-31; the old YYYYMMDD form is no longer accepted
authors = ["Author / Team"]
event = "Sample Event"        # optional; omitted from the file when left blank
preserve_stagefile = true     # keep #STAGEFILE / #BANNER / #BACKBMP as normal files
```

Every field is type-checked strictly: a value of the wrong TOML type (for example `authors = "me"`, `preserve_stagefile = "yes"` or `[ignore] patterns = "private/**"`) is an error, never silently replaced by a default. Undefined top-level keys and tables (including the legacy `[meta]` table) are **rejected fail-closed**. For user or third-party tool metadata, use namespaced extension tables under `[x.<namespace>]` (for example `[x.event]` or `[x.my_tool]`); contents of `[x.<namespace>]` are passed through unvalidated and preserved verbatim across lossless metadata saves, while direct scalar keys under `[x]` are rejected.

> **TOML 1.0.0 only:** Configure editors and formatters for **TOML v1.0.0**. TOML v1.1.0 syntax—such as multiline inline tables, trailing commas in inline tables, `\e`/`\xHH` escapes, and `HH:MM` time literals—is rejected by the parser.

### Optional Sections (Exceptions Only)

```toml
absorb_nested = false             # true = absorb subfolders that have their own chick-pkg.toml
key_scope = "publisher"           # optional for signing. A package key can only maintain the IPNS pointer.

[bga]
include = ["bonus/movie/*.png"]   # force extra files to be treated as BGA
exclude = ["song01/title.mp4"]    # force files to remain normal files

[ignore]
patterns = ["work/**", "**/*.psd"]   # extra exclusions at packaging/index time ("patterns" is the only key)

[preserve]
paths = ["song01/custom.bms"]     # never overwrite a locally modified copy

[sabun]
org_md5 = ["fedcba9876543210fedcba9876543210"]   # base charts referenced by a diff pack

[x.event]
code = "BMS2026"                  # user/tool extension tables under [x.<namespace>] are preserved verbatim

[[subpackages]]
id = "extra-pack"
path = "extra"                    # defaults to id
cid = "bafy..."                   # fixed snapshot (covered by parent signature)

[[subpackages]]
id = "live-pack"
ipns = "k51..."                   # dynamic tracking (or public_key = "...")
```

Only a `publisher` key can sign a package. The parser recognizes `key_scope = "package"`, but signing rejects it. To delegate an IPNS pointer, use `--ipns-key` with a separate `package` key.

Each `[[subpackages]]` entry needs a unique `id` and `path`, and sets either `cid` or `ipns`/`public_key` (never both). An entry that sets none of the three is *unresolved*. It parses, but publishing a package that contains one is refused.

### Glob Rules

`[ignore].patterns`, `[bga].include`, `[bga].exclude` and `[preserve].paths` all use the same portable glob dialect, so the index (and the signed digest) comes out identical on Windows, Linux and macOS:

| Rule | Behavior |
| --- | --- |
| Separator | Always `/`, matched against the whole path relative to the package root. A backslash is the escape character, not a separator. |
| Case | Always case-insensitive (`**/Readme.TXT` matches `docs/readme.txt`). |
| `*`, `?` | One run of characters, or exactly one character, **within a single path segment** (never `/`). `*.psd` therefore matches root files only; use `**/*.psd` for every depth. |
| `**` | As a whole segment (`**/x`, `a/**/x`, trailing `a/**`) it crosses directories. `**/x` matches both `x` and `a/b/x`. |
| Trailing `/` | `Extras/` means everything below the `Extras` folder (same as `Extras/**`). |
| `[abc]`, `[a-z]`, `[!b]` | One character (never `/`), optionally a range or negated. |
| `\` escape | Matches the next character literally: `**/\[SP\]/*.png` matches a folder literally named `[SP]`. |
| Mistakes | An empty pattern, an unclosed `[`, or a trailing `\` stops the scan with `Invalid glob in <section> '<pattern>'`. |

`[ignore]` accepts `patterns` only. A leftover `paths = [...]` key in `[ignore]` is rejected rather than ignored. The root `chick-pkg.toml` itself can never be ignored.

---

## 2. Folder Boundaries, Original Names & Ignore Rules

```text
my-pack/
  chick-pkg.toml
  day1/
    artist-a - song/       <- chart node (contains a chart)
      song_7key.bms
      bga.mp4
      nested-extra/        <- nested chart node (retained even if not standalone playable)
        extra.bme
  docs/readme.txt          <- non-chart folder: normal file
```

| Situation | Rule |
| --- | --- |
| Package root | Folder containing `chick-pkg.toml`. |
| What is packaged | **Every regular file** below the root, at any depth (charts, audio, images, video, a root `README`, other extras), minus the ignore rules below. Empty folders are not kept. A file does not need a chart beside it to be included. |
| Chart nodes | Any folder containing a chart file at any nesting depth (nested leaf folders are retained). Chart nodes only decide which folder *owns* a file for automatic BGA detection; they are not an inclusion filter. |
| Same filename across songs (`bga.mp4`) | `#BMPxx`, `#VIDEOFILE`, `#STAGEFILE` resolve strictly relative to the referencing chart's folder. |
| Author-bundled extras (`.bms_`, `.xxx`, `readme.txt`) | Preserved as regular files. |
| Nested `chick-pkg.toml` | Excluded as an independent package by default; set `absorb_nested = true` to absorb. |
| Diff packs (`[sabun]`) | Treated as normal packages without a special overlay merge engine; `org_md5` is descriptive metadata. |

### Path Safety & Original Filenames
Filenames are preserved exactly as authored (including valid special characters and mojibake filenames referenced by charts; BMS headers parse UTF-8 with CP932 fallback). Only unsafe paths are rejected:
- `..` traversal or absolute paths, symlinks
- Windows reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM0-9`, `LPT0-9`)
- Forbidden characters (`< > : " / \ | ? *`, control chars) or trailing dot/space
- Case-insensitive (NTFS) path collisions
- Reserved & forbidden metadata names: only exact lowercase `chick-pkg.toml` and `chick-pkg-index.json` may sit at the package root (as metadata, never payload). Non-lowercase spellings (`Chick-Pkg.toml`, `Chick-Pkg-Index.json`) and **all** case variants of forbidden legacy/detached metadata names (`chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, `chick-pkg.manifest.json`) are rejected at the root and in `files[]`.
- The plugin data directory (`--data-dir`) must not be inside the package folder, and the package folder must not be inside the data directory. Either overlap stops the scan with `Package and data directories must not overlap`.

### 2-Tier Ignore
Default built-in ignores always skip dot-directories (`.git/`, etc.), the root `chick-pkg-index.json` (generated at sign/publish time), and OS/runtime clutter at packaging time: `.beatoraja-*`, `.DS_Store`, `Thumbs.db`, `desktop.ini`, `._*`. Extend with `[ignore].patterns` (see [Glob Rules](#glob-rules)). Ignored files never enter the index. Always verify with `--cli scan-local --dir <path>` before publishing.

---

## 3. BGA Classification (3 Layers)

| Layer | Owner | Rule |
| --- | --- | --- |
| Level 0 (automatic) | Plugin / packer | Only **video** extensions count as BGA (`.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v`, `.avi`). Same-stem multi-format videos in one song folder (e.g. `BGA.mp4` + `BGA.mpg`) are grouped together. Static `#BMPxx` images and `#STAGEFILE` / `#BANNER` / `#BACKBMP` (including inside `#RANDOM` branches) remain normal files. |
| Level 1 (exceptions) | Author | `[bga].include` can mark non-video files such as PNGs as BGA. `[bga].exclude` wins if both match. Chart files retain their chart category. |
| Level 2 (index) | Machine-generated | Per-file role (`bga`, `chart`, `audio`, `other`) and SHA-256 (do not hand-edit). |

---

## 4. Pure 2-File Root Contract, Derived Index & Metadata Caps

Every published package root uses a **pure 2-file metadata contract**:
1. **`chick-pkg-index.json`** (**required**, `schemaVersion: 1`, with optional top-level embedded `signature` using `chick-pkg-sig-v4`)
2. **`chick-pkg.toml`** (author metadata; required locally, indexed via `toml` descriptor)

Remote roots lacking `chick-pkg-index.json` (plain directories, TOML-only roots, or legacy `chick-pkg.json` roots) and detached signature files (`chick-pkg-sig.json`, `chick-pkg.sig.json`) are rejected fail-closed.

### Derived Index (`chick-pkg-index.json`)

`--cli sign` and `--cli publish` (and the GUI) generate `chick-pkg-index.json` from the scan and embed the `chick-pkg-sig-v4` `signature` object directly inside it. You never write it by hand. It lets a subscriber learn every file, size, SHA-256, chart hash, and cryptographic signature of a release by reading only `chick-pkg-index.json` (and `chick-pkg.toml` when indexed) instead of walking the whole tree.

```json
{
  "schemaVersion": 1,
  "id": "sample-pack",
  "version": "2026-12-28-r1",
  "charts": [
    {
      "path": "song01/another.bms",
      "md5": "0123456789abcdef0123456789abcdef",
      "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
      "org_md5": ["fedcba9876543210fedcba9876543210"]
    }
  ],
  "files": [
    { "path": "song01/another.bms", "fileSize": 48120, "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", "category": "chart", "preserve": false }
  ],
  "toml": { "path": "chick-pkg.toml", "fileSize": 123, "sha256": "0c9a9dcba4408f8027f8643656a2e440b17987512e61263caa9c1c44611c6826", "category": "other", "preserve": false },
  "signature": { "schema": 1, "id": "sample-pack", "version": "2026-12-28-r1", "key_algo": "ed25519", "key_format": "pem-pkcs8-cleartext", "key_scope": "publisher", "...": "..." }
}
```

| Member | Rule |
| --- | --- |
| `schemaVersion` | Exactly `1`. |
| `id`, `version` | Must equal the `id` and `version` of `chick-pkg.toml`. `version` may be empty, otherwise it uses the same `<year>-<month>-<day>[-<tag>]` form. |
| `files[]` | Every retained payload file **except** the root TOML. All five fields (`path`, `fileSize`, `sha256`, `category`, `preserve`) are required. Reserved metadata names are refused. |
| `toml` | The root `chick-pkg.toml` descriptor (same five fields, path exactly `chick-pkg.toml`, never category `chart`). It takes part in the signed digest. |
| `charts[]` | One lookup entry per chart: `path`, `md5`, `sha256` and optional `org_md5` (base-chart MD5 hints from `[sabun].org_md5`). Every chart must match a `files[]` entry with category `chart` and the **same `sha256`**, otherwise the whole index is rejected (`Chart disagrees with indexed file`). |
| `signature` | Optional embedded `chick-pkg-sig-v4` signature envelope (`schema: 1`). Required for trusted/subscription sources. |

`chick-pkg-index.json` itself is excluded from `files_digest`, so regenerating or embedding the signature never invalidates the file digest. Charts' `md5` and `org_md5` are lookup hints only; a download always re-verifies the requested hash against real bytes. Subscribers keep the consolidated verified index (including its embedded `signature`) in a single file `<dataDir>/indexes/<id>.json` (never inside `ipfs/<name>/`, with no separate `signatures/` directory), and a volatile stat cache under `<dataDir>/cache/<id>.json` that only skips re-hashing unchanged managed files. The normative rules are in the repository-only [Package Format spec](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson) (not part of the bundled docs).

### Metadata Caps vs. Payload Streaming
- Max metadata document (`chick-pkg.toml`, `chick-pkg-index.json` including embedded `signature`): **16 MiB**
- Max single-file chart hash check / single-file `append_ipfs` download: **16 MiB**
- Payload file count, single payload file size, and total package size are **not** artificially capped by `chick-pkg`; transfers stream directly through Kubo bounded by Kubo's idle watchdog and available disk space.

Updates use 3-way SHA-256 diffing (`MANAGED`, `MODIFIED_BY_USER` → `.orig` backup/preserve, `USER_DELETED`, `UNTRACKED`) and a same-volume, four-stage local recovery journal (`tx.journal` v3: `STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED`). File moves are separate. Recovery restores local state, while remote pin and MFS changes may require operator action.

See also: [Overview & Setup](README.md), [Publishing Guide](publishing.md), [Protocol & CLI](protocol.md), [Architecture & UML](architecture-uml.md).
