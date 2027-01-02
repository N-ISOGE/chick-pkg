# Package Format (`chick-pkg.toml`)

A `chick-pkg` package is a **folder** defined by two boundaries:
- **Upper boundary:** the folder containing `./chick-pkg.toml` is the package root.
- **Leaf boundary:** chart files (`.bms`, `.bme`, `.bml`, `.pms`, `.bmson`) at any nesting depth define chart nodes.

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

Every field is type-checked strictly: a value of the wrong TOML type (for example `authors = "me"`, `preserve_stagefile = "yes"` or `[ignore] patterns = "private/**"`) is an error, never silently replaced by a default. The root `authors` and `event` keys are the only place they are read. A legacy `[meta]` table is ignored, and saving the metadata removes it.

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

[[subpackages]]
id = "extra-pack"
path = "extra"                    # defaults to id
cid = "bafy..."                   # fixed snapshot (covered by parent signature)

[[subpackages]]
id = "live-pack"
ipns = "k51..."                   # dynamic tracking (or public_key = "...")
```

Only a `publisher` key can sign a package. The parser recognizes `key_scope = "package"`, but signing rejects it. To delegate an IPNS pointer, use `--ipns-key` with a separate `package` key.

Each `[[subpackages]]` entry needs a unique `id` and a unique, non-overlapping `path` (case-insensitive `/` directory boundaries, so `packs/a` and `packs/a/b` are rejected while `packs/a` and `packs/ab` are valid; reserved metadata names are rejected), and sets either `cid` or `ipns`/`public_key` (never both). `ipns` must decode as a canonical `k51...` Ed25519 libp2p-key CIDv1, neither `ipns` nor `public_key` may contain whitespace, control characters (`< 0x20` or `0x7F`), or `|`, and when both are present they must match the same 32-byte key. An entry that sets none of the three is *unresolved*. It parses, but publishing a package that contains one is refused.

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
- Forbidden characters (`< > : " / \ | ? *`, control chars `U+0000–U+001F` and `U+007F`) or trailing dot/space
- Case-insensitive (NTFS) path collisions, including file-vs-directory prefix collisions (`song` vs `Song/chart.bms`) and case-variant ancestor directories (`Song/chart.bms` vs `song/bga.mp4`)
- Reserved metadata names: `chick-pkg.toml`, `chick-pkg-index.json` and `chick-pkg-sig.json` in **any letter case** (`CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json`, `Chick-Pkg.toml`, ...) are refused as ordinary files. Only the exact lowercase files may sit at the package root, and they are metadata, not payload. The same rule applies to a `chick-pkg.json` file list, to the derived `chick-pkg-index.json` file list and to packages read from IPFS.
- The plugin data directory (`--data-dir`) must not be inside the package folder, and the package folder must not be inside the data directory. Either overlap stops the scan with `Package and data directories must not overlap`.

### 2-Tier Ignore
Default built-in ignores always skip dot-directories (`.git/`, etc.), the root `chick-pkg-index.json` and `chick-pkg-sig.json` (both are generated at publish time), and OS/runtime clutter at packaging time: `.beatoraja-*`, `.DS_Store`, `Thumbs.db`, `desktop.ini`, `._*`. Extend with `[ignore].patterns` (see [Glob Rules](#glob-rules)). Ignored files never enter the index. Always verify with `--cli scan-local --dir <path>` before publishing.

---

## 3. BGA Classification (3 Layers)

| Layer | Owner | Rule |
| --- | --- | --- |
| Level 0 (automatic) | Plugin / packer | Only **video** extensions count as BGA (`.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v`, `.avi`). Same-stem multi-format videos in one song folder (e.g. `BGA.mp4` + `BGA.mpg`) are grouped together. Static `#BMPxx` images and `#STAGEFILE` / `#BANNER` / `#BACKBMP` (including inside `#RANDOM` branches) remain normal files. |
| Level 1 (exceptions) | Author | `[bga].include` can mark non-video files such as PNGs as BGA. `[bga].exclude` wins if both match. Chart files retain their chart category. |
| Level 2 (index) | Machine-generated | Per-file role (`bga`, `chart`, `audio`, `other`) and SHA-256 (do not hand-edit). |

---

## 4. Client Resolution Order, `chick-pkg.json` & Safety Limits

Clients inspect a package root CID in order:
1. **`chick-pkg-index.json`** (derived package index, `schemaVersion: 1`, written by the standard publisher; see [Derived Index](#derived-index-chick-pkg-indexjson))
2. **`chick-pkg.toml`** (standard author metadata; the standard publisher writes `chick-pkg.toml` + `chick-pkg-index.json` + `chick-pkg-sig.json`)
3. **`chick-pkg.json`** (optional explicit index, `schemaVersion: 1`, supported for external/pre-indexed packs)
4. **Plain tree** (legacy difficulty-table fallback; see [Legacy Table IPFS Rules](legacy-table-ipfs.md))

```json
{
  "schemaVersion": 1,
  "id": "sample-pack",
  "name": "Sample Pack",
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
    { "path": "song01/another.bms", "fileSize": 48120, "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", "category": "chart", "preserve": false },
    { "path": "song01/bga.mp4", "fileSize": 12451840, "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "category": "bga", "preserve": false }
  ]
}
```

### Derived Index (`chick-pkg-index.json`)

`--cli publish` (and the GUI) generates `chick-pkg-index.json` from the same scan that it signs and uploads it next to `chick-pkg-sig.json`. You never write it by hand. It lets a subscriber learn every file, size, SHA-256 and chart hash of a release by reading three small files (index, TOML, signature) instead of walking the whole tree.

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
  "toml": { "path": "chick-pkg.toml", "fileSize": 123, "sha256": "0c9a9dcba4408f8027f8643656a2e440b17987512e61263caa9c1c44611c6826", "category": "other", "preserve": false }
}
```

| Member | Rule |
| --- | --- |
| `schemaVersion` | Exactly `1`. |
| `id`, `version` | Must equal the `id` and `version` of `chick-pkg.toml`. `version` may be empty, otherwise it uses the same `<year>-<month>-<day>[-<tag>]` form. |
| `files[]` | Every retained payload file **except** the root TOML. All five fields (`path`, `fileSize`, `sha256`, `category`, `preserve`) are required. Reserved metadata names are refused. |
| `toml` | The root `chick-pkg.toml` descriptor (same five fields, path exactly `chick-pkg.toml`, never category `chart`). It takes part in the signed digest. |
| `charts[]` | One lookup entry per chart: `path`, `md5`, `sha256` and optional `org_md5` (base-chart MD5 hints from `[sabun].org_md5`). Every chart must match a `files[]` entry with category `chart` and the **same `sha256`**, otherwise the whole index is rejected (`Chart disagrees with indexed file`). |

The index itself and `chick-pkg-sig.json` are excluded from `files_digest`, so adding or regenerating them never invalidates a signature. Charts' `md5` and `org_md5` are lookup hints only; a download always re-verifies the requested hash against real bytes. Subscribers keep the verified index and signature under `<dataDir>/indexes/<id>.json` and `<dataDir>/signatures/<id>.json` (never inside `ipfs/<name>/`), and a volatile stat cache under `<dataDir>/cache/<id>.json` that only skips re-hashing unchanged managed files. The normative rules are in the repository-only [Package Format spec](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson) (not part of the bundled docs).

### Default Resource Limits
- Max package download: **8 GiB**
- Max total extraction size: **16 GiB**
- Max single file size: **4 GiB**
- Max file entries: **100,000**

Updates use 3-way SHA-256 diffing (`MANAGED`, `MODIFIED_BY_USER` → `.orig` backup/preserve, `USER_DELETED`, `UNTRACKED`) and a same-volume, four-stage local recovery journal (`tx.journal` v3: `STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED`). File moves are separate. Recovery restores local state, while remote pin and MFS changes may require operator action.

See also: [Overview & Setup](README.md), [Publishing Guide](publishing.md), [Protocol & CLI](protocol.md), [Architecture & UML](architecture-uml.md).
