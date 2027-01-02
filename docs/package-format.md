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
package_kind = "pack"             # optional: "pack" (default) | "sabun" | "collection"
key_scope = "publisher"           # optional for signing. A package key can only maintain the IPNS pointer.

[bga]
include = ["bonus/movie/*.png"]   # force extra files to be treated as BGA
exclude = ["song01/title.mp4"]    # force files to remain normal files

[ignore]
patterns = ["work/**", "**/*.psd"]   # extra exclusions at packaging/index time ("patterns" is the only key)

[preserve]
paths = ["song01/custom.bms"]     # never overwrite a locally modified copy

# Stage 2 schema pre-freeze (validated & signed in v0.1.0; overlay/recursive runtime ships in v0.2+)
[sabun]
org_md5 = ["fedcba9876543210fedcba9876543210"]   # base charts referenced by a diff pack
base_id = "base-pack"                            # optional base package id
base_cid = "bafy..."                             # optional fixed base CID (mutually exclusive with base_ipns/base_public_key)
overlay_mode = "add_only"                        # "add_only" (default when base target set) | "override"

[[subpackages]]
id = "extra-pack"
path = "extra"                    # defaults to id
cid = "bafy..."                   # fixed snapshot (covered by parent signature)
required = true                   # optional, defaults to true
mode = "pinned"                   # optional: "pinned" | "dynamic"

[[subpackages]]
id = "live-pack"
ipns = "k51..."                   # dynamic tracking (or public_key = "...")
required = false
mode = "dynamic"

[x.mytool]                        # reserved vendor/tool extension namespace ([x.<namespace>] tables)
custom_tag = "demo"
```

Only a `publisher` key can sign a package. The parser recognizes `key_scope = "package"`, but signing rejects it. To delegate an IPNS pointer, use `--ipns-key` with a separate `package` key.

`package_kind` defaults to `"pack"` and must be one of `"pack"`, `"sabun"`, or `"collection"`. `[x.<namespace>]` accepts arbitrary extension sub-tables (each namespace under `[x]` must be a table with a non-blank name).

`[sabun]` and `[[subpackages]]` schemas are **frozen in `v0.1.0`** and covered by `chick-pkg-sig-v4`, while automatic sabun overlay and recursive subpackage sync runtime are deferred to **`v0.2+` (Stage 2)**:
- `[sabun]` accepts only `org_md5`, `base_id`, `base_cid`, `base_ipns`, `base_public_key`, and `overlay_mode` (`"add_only"` or `"override"`). `base_cid` cannot be combined with `base_ipns`/`base_public_key`.
- Each `[[subpackages]]` entry accepts only `id`, `path`, `cid`, `ipns`, `public_key`, `required` (boolean, default `true`), and optional `mode` (`"pinned"` or `"dynamic"`). Each entry needs a unique `id` and `path`, and sets either `cid` or `ipns`/`public_key` (never both). An entry that sets none of the three is *unresolved*: it parses, but publishing a package that contains one is refused.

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
| Diff packs (`[sabun]`) | In `v0.1.0`, treated as normal packages without an overlay merge engine (`[sabun]` schema and `chick-pkg-sig-v4` coverage are frozen; overlay runtime ships in `v0.2+`). |

### Path Safety & Original Filenames
Filenames are preserved exactly as authored (including valid special characters and mojibake filenames referenced by charts; BMS headers parse UTF-8 with CP932 fallback). Only unsafe paths are rejected:
- `..` traversal or absolute paths, symlinks
- Windows reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM0-9`, `LPT0-9`)
- Forbidden characters (`< > : " / \ | ? *`, control chars) or trailing dot/space
- Case-insensitive (NTFS) path collisions
- Reserved metadata names: `chick-pkg.toml`, `chick-pkg-index.json`, `chick-pkg-sig.json`, `chick-pkg.sig.json`, and `chick-pkg.json` in **any letter case** (`CHICK-PKG-SIG.JSON`, `Chick-Pkg-Index.json`, `Chick-Pkg.toml`, ...) are refused as ordinary files. Only the exact lowercase `chick-pkg.toml` and `chick-pkg-index.json` may sit at the package root as metadata, not payload. The same rule applies to the derived `chick-pkg-index.json` file list and to packages read from IPFS.
- The plugin data directory (`--data-dir`) must not be inside the package folder, and the package folder must not be inside the data directory. Either overlap stops the scan with `Package and data directories must not overlap`.

### 2-Tier Ignore
Default built-in ignores always skip dot-directories (`.git/`, etc.), the root reserved metadata files (`chick-pkg-index.json`, `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`), and OS/runtime clutter at packaging time: `.beatoraja-*`, `.DS_Store`, `Thumbs.db`, `desktop.ini`, `._*`. Extend with `[ignore].patterns` (see [Glob Rules](#glob-rules)). Ignored files never enter the index. Always verify with `--cli scan-local --dir <path>` before publishing.

---

## 3. BGA Classification (3 Layers)

| Layer | Owner | Rule |
| --- | --- | --- |
| Level 0 (automatic) | Plugin / packer | Only **video** extensions count as BGA (`.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v`, `.avi`). Same-stem multi-format videos in one song folder (e.g. `BGA.mp4` + `BGA.mpg`) are grouped together. Static `#BMPxx` images and `#STAGEFILE` / `#BANNER` / `#BACKBMP` (including inside `#RANDOM` branches) remain normal files. |
| Level 1 (exceptions) | Author | `[bga].include` can mark non-video files such as PNGs as BGA. `[bga].exclude` wins if both match. Chart files retain their chart category. |
| Level 2 (index) | Machine-generated | Per-file role (`bga`, `chart`, `audio`, `other`) and SHA-256 (do not hand-edit). |

---

## 4. Pure 2-File Resolution, Derived Index & Kubo Delegation

Clients resolve every `chick-pkg` package root CID strictly via the **pure 2-file wire format**:
1. **`chick-pkg-index.json`** (required derived package index, `schemaVersion: 1`, carrying `files[]`, `toml`, `charts[]`, and the optional embedded `signature` object; see [Derived Index](#derived-index-chick-pkg-indexjson)).
2. **`chick-pkg.toml`** (required author metadata, bound by SHA-256 and byte length to `chick-pkg-index.json`'s `toml` descriptor).

Legacy remote package fallbacks (`chick-pkg-sig.json`, explicit `chick-pkg.json`, TOML-only remote tree traversal, and unindexed plain-tree package sync) are retired in `v0.1.0`. For legacy difficulty-table `hints.appendIpfs` diff placement, see [Legacy Table IPFS Rules](legacy-table-ipfs.md).

### Derived Index (`chick-pkg-index.json`)

`--cli sign` and `--cli publish` (and the GUI) generate `chick-pkg-index.json` from the scan and embed the `chick-pkg-sig-v4` signature inside its `signature` object (unsigned indexes omit `signature`). You never write it by hand. It lets a subscriber learn every file, size, SHA-256, chart hash, and signature of a release by reading two small files (`chick-pkg-index.json` and `chick-pkg.toml`) instead of walking the whole tree.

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
  "signature": {
    "schema": 1,
    "key_algo": "ed25519",
    "key_format": "pem-pkcs8-cleartext",
    "key_scope": "publisher",
    "id": "sample-pack",
    "version": "2026-12-28-r1",
    "files_digest": "…",
    "signed_at_epoch_ms": 1735344000000,
    "public_key": "…",
    "ipns_id": "k51…",
    "delegated_ipns": "",
    "signature": "…"
  }
}
```

| Member | Rule |
| --- | --- |
| `schemaVersion` | Exactly `1`. |
| `id`, `version` | Must equal the `id` and `version` of `chick-pkg.toml`. `version` may be empty, otherwise it uses the same `<year>-<month>-<day>[-<tag>]` form. |
| `files[]` | Every retained payload file **except** the root TOML. All five fields (`path`, `fileSize`, `sha256`, `category`, `preserve`) are required. Reserved metadata names are refused. |
| `toml` | The root `chick-pkg.toml` descriptor (same five fields, path exactly `chick-pkg.toml`, never category `chart`). It takes part in the signed digest. |
| `charts[]` | One lookup entry per chart: `path`, `md5`, `sha256` and optional `org_md5` (base-chart MD5 hints from `[sabun].org_md5`). Every chart must match a `files[]` entry with category `chart` and the **same `sha256`**, otherwise the whole index is rejected (`Chart disagrees with indexed file`). |
| `signature` | Optional embedded `chick-pkg-sig-v4` envelope (required for `subscription` sources; optional for literal-CID `snapshot` sources). Must not be covered by `files_digest`. |

The index itself (and its embedded `signature`) is excluded from `files_digest`, so regenerating `chick-pkg-index.json` never invalidates a signature. Charts' `md5` and `org_md5` are lookup hints only; a download always re-verifies the requested hash against real bytes. Subscribers keep the verified index (including its embedded signature) atomically in a single file `<dataDir>/indexes/<id>.json` (never inside `ipfs/<name>/`), and a volatile stat cache under `<dataDir>/cache/<id>.json` that only skips re-hashing unchanged managed files. The normative rules are in the repository-only [Package Format spec](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson) (not part of the bundled docs).

### Resource Limits & Kubo Delegation
`chick-pkg` delegates package payload sizing, chunking, streaming, and storage quotas to Kubo and the host OS — artificial client-side payload byte and entry-count caps are retired in `v0.1.0`:
- **Metadata file cap:** **16 MiB** (`chick-pkg-index.json` and `chick-pkg.toml`)
- **On-demand chart hash verification cap:** **16 MiB** per chart file

Updates use 3-way SHA-256 diffing (`MANAGED`, `MODIFIED_BY_USER` → `.orig` backup/preserve, `USER_DELETED`, `UNTRACKED`) and a same-volume, four-stage local recovery journal (`tx.journal` v3: `STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED`). File moves are separate. Recovery restores local state, while remote pin and MFS changes may require operator action.

See also: [Overview & Setup](README.md), [Publishing Guide](publishing.md), [Protocol & CLI](protocol.md), [Architecture & UML](architecture-uml.md).
