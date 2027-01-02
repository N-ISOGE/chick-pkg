# Package Format (`chick-pkg.toml`)

A `chick-pkg` package is a **folder** defined by two boundaries:
- **Upper boundary:** the folder containing `./chick-pkg.toml` is the package root.
- **Leaf boundary:** chart files (`.bms`, `.bme`, `.bml`, `.pms`, `.bmson`) at any nesting depth define chart nodes.

A package root has exactly **two metadata files**: `chick-pkg.toml`, which the author writes, and `chick-pkg-index.json`, which the tool generates and signs. Everything else is payload.

Authors write ~7 lines of metadata once; chart discovery, video BGA detection with optional author overrides, ignore filtering, and hash indexing are performed automatically.

---

## 1. Author Metadata (`./chick-pkg.toml`)

```toml
schema = 1
id = "sample-pack"            # lowercase [a-z0-9][a-z0-9-]{0,63}
name = "Sample Pack"          # display name (subscription folder name is configured per subscription; on-demand uses cid-<prefix>)
version = "2026-12-28-r1"     # <year>-<month>-<day>[-<tag>], no forced 0-padding (e.g. 2026-1-5-r1); must be a real calendar date; the old YYYYMMDD form is not accepted
authors = ["Author / Team"]
event = "Sample Event"        # optional; omitted from the file when left blank
package_kind = "pack"         # optional: pack (default) | sabun | collection
preserve_stagefile = true     # keep #STAGEFILE / #BANNER / #BACKBMP as normal files
```

Every field is type-checked strictly: a value of the wrong TOML type (for example `authors = "me"`, `preserve_stagefile = "yes"` or `[ignore] patterns = "private/**"`) is an error, never silently replaced by a default. An unknown key is an error too, and the message names its exact path (`Unknown key: bga.inclde`). The legacy `[meta]` table is rejected like any other unknown key; an editor may offer an explicit one-time migration. Hashes, globs, dates and paths are checked when the file is parsed and when it is saved. The file must be TOML 1.0.0.

> **TOML 1.0.0 only:** Configure editors and formatters for **TOML v1.0.0**. TOML v1.1.0 syntax—such as multiline inline tables, trailing commas in inline tables, `\e`/`\xHH` escapes, and `HH:MM` time literals—is rejected by the parser.

### Optional Sections (Exceptions Only)

```toml
absorb_nested = false             # true = absorb subfolders that have their own chick-pkg.toml
key_scope = "publisher"           # optional; "publisher" is the only accepted value

[bga]
include = ["bonus/movie/*.png"]   # force extra files to be treated as BGA
exclude = ["song01/title.mp4"]    # force files to remain normal files

[ignore]
patterns = ["work/**", "**/*.psd"]   # extra exclusions at packaging/index time ("patterns" is the only key)

[preserve]
paths = ["song01/custom.bms"]     # never overwrite a locally modified copy

[sabun]
org_md5 = ["fedcba9876543210fedcba9876543210"]   # base charts referenced by a diff pack
org_sha256 = ["fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"]   # recommended for .bmson diffs
base_id = "base-pack"             # optional base package, with either base_cid ...
base_cid = "bafy..."              # ... or base_ipns + base_publisher_key (+ optional base_publisher_key_format)
overlay_mode = "add_only"         # add_only (default) | override

[[subpackages]]
id = "extra-pack"
path = "extra"                    # defaults to id
cid = "bafy..."                   # fixed snapshot (covered by parent signature)

[[subpackages]]
id = "live-pack"
ipns = "k51..."                   # dynamic tracking: the child's online package pointer ...
publisher_key = "k51..."          # ... AND its offline publisher signing key (both required, different keys)
publisher_key_format = "libp2p-key-cidv1"   # optional: libp2p-key-cidv1 (default) | ed25519-raw-b64 | multikey
required = false                  # default true

[etc.example-tool]                # free-form extension namespace for users and vendors
theme = "night"
```

Only a `publisher` key can sign a package, so `key_scope = "package"` is rejected when the file is parsed. To delegate an IPNS pointer, use `--ipns-key` with a separate `package` key.

Each `[[subpackages]]` entry needs a unique `id` and `path`, and sets either `cid` or **both** `ipns` and `publisher_key` (never mixed). The two keys must be different: the offline publisher key signs, and the online package key only moves the pointer. `[sabun]` follows the same rule for `base_cid` versus `base_ipns` + `base_publisher_key`. An entry that sets none of the three is *unresolved*. It parses as a local draft, but publishing a package that contains one is refused. The earlier names `public_key` and `base_public_key` are rejected as unknown keys.

`publisher_key_format` (and `base_publisher_key_format`) states how the publisher key is written. Each format accepts exactly one spelling of a key, and the value must match the declared format:

| Format | Value |
| --- | --- |
| `libp2p-key-cidv1` (default) | The publisher's `ipns_id` as shown by `--cli key-list`: lowercase `k51...`, without `ipns://` or `/ipns/`. |
| `ed25519-raw-b64` | The publisher's `public_key` as shown by `--cli key-list`: padded standard Base64 of the 32 raw key bytes. |
| `multikey` | `z6Mk...`: base58btc with the prefix `z` over exactly 34 bytes (`0xed 0x01` + the 32 raw key bytes), in canonical form. |

Any other format is refused, and so is a format without its key. The index always records the format explicitly, and the signature covers both the format and the key.

A `[sabun]` table must contain something: leave the table out instead of writing it empty or with only empty `org_md5` / `org_sha256` lists.

`[etc.<namespace>]` is the only place for your own keys. Editors keep it, the tool never interprets it or copies it into the index, and the signature still protects it because the SHA-256 of the whole `chick-pkg.toml` is signed.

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

`[ignore]` accepts `patterns` only. Any other key in `[ignore]`, such as `paths`, is rejected. The root `chick-pkg.toml` itself can never be ignored.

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
| Diff packs (`[sabun]`) | Treated as normal packages. `org_md5` and `org_sha256` let a host find the base chart. The base binding is validated and signed, but `v0.1.0` does not merge overlays. |

### Path Safety & Original Filenames
Filenames are preserved exactly as authored (including valid special characters and mojibake filenames referenced by charts; BMS headers parse UTF-8 with CP932 fallback). Paths are stored as raw UTF-8 and are **never rewritten to NFC**, because that would change some Japanese characters and break chart references. Only unsafe paths are rejected:
- `..` traversal or absolute paths, symlinks
- Windows reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM0-9`, `LPT0-9`)
- Forbidden characters (`< > : " / \ | ? *`, control chars) or trailing dot/space
- Two paths that become equal after NFC normalization and lowercasing (used for this comparison only)
- Reserved metadata names in **any letter case**: `chick-pkg.toml` and `chick-pkg-index.json` are refused as ordinary files, and only the exact lowercase files may sit at the package root.
- Retired metadata names in **any letter case**: `chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json` and `chick-pkg.manifest.json` are refused everywhere at the root, both locally and when a package is read from IPFS. Delete a leftover file before publishing.
- The plugin data directory (`--data-dir`) must not be inside the package folder, and the package folder must not be inside the data directory. Either overlap stops the scan with `Package and data directories must not overlap`.

`scan-local` also warns, without failing, about names that contain decomposed (NFD) combining marks. Such names usually come from macOS, and charts that use the composed spelling will not find them.

### 2-Tier Ignore
Default built-in ignores always skip dot-directories (`.git/`, etc.), the root `chick-pkg-index.json` (generated at publish time), and OS/runtime clutter at packaging time: `.beatoraja-*`, `.DS_Store`, `Thumbs.db`, `desktop.ini`, `._*`. Extend with `[ignore].patterns` (see [Glob Rules](#glob-rules)). Ignored files never enter the index. Always verify with `--cli scan-local --dir <path>` before publishing.

---

## 3. BGA Classification (3 Layers)

| Layer | Owner | Rule |
| --- | --- | --- |
| Level 0 (automatic) | Plugin / packer | Only **video** extensions count as BGA (`.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v`, `.avi`). Same-stem multi-format videos in one song folder (e.g. `BGA.mp4` + `BGA.mpg`) are grouped together. Static `#BMPxx` images and `#STAGEFILE` / `#BANNER` / `#BACKBMP` (including inside `#RANDOM` branches) remain normal files. |
| Level 1 (exceptions) | Author | `[bga].include` can mark non-video files such as PNGs as BGA. `[bga].exclude` wins if both match. Chart files retain their chart category. |
| Level 2 (index) | Machine-generated | Per-file role (`bga`, `chart`, `audio`, `other`) and SHA-256 (do not hand-edit). |

---

## 4. Reading a Package Root

A client lists the root CID once and decides:

1. **Retired name present** (for example `chick-pkg-sig.json`): the package is refused. For the old signature format v3 the message asks the publisher to republish with `v0.1.0` or later. Installed files are not changed.
2. **`chick-pkg.toml` and `chick-pkg-index.json` present:** a package. Both files are required, and a root with only one of them is refused.
3. **No metadata file at all:** a plain tree, such as a song directory from an existing difficulty table (see [Legacy Table IPFS Rules](legacy-table-ipfs.md)). It is accepted only where no signature is required.

There is no fallback from a package to a plain tree, and there is no other manifest format.

### Derived Index (`chick-pkg-index.json`)

`--cli publish`, `--cli sign` and the GUI generate `chick-pkg-index.json` from the folder scan and embed the signature in it. You never write it by hand. A subscriber learns every file, size, SHA-256 and chart hash of a release from two small files (TOML and index) instead of walking the whole tree.

```json
{
  "schemaVersion": 1,
  "id": "sample-pack",
  "version": "2026-12-28-r1",
  "package_kind": "pack",
  "toml": { "path": "chick-pkg.toml", "fileSize": 123, "sha256": "<64 hex>", "category": "other", "preserve": false },
  "charts": [
    {
      "path": "song01/another.bms",
      "md5": "<32 hex>",
      "sha256": "<64 hex>",
      "org_md5": ["<32 hex>"],
      "org_sha256": ["<64 hex>"]
    }
  ],
  "files": [
    { "path": "song01/another.bms", "fileSize": 48120, "sha256": "<64 hex>", "category": "chart", "preserve": false }
  ],
  "signature": { "payload_version": "chick-pkg-sig-v4", "…": "see the Publishing Guide" }
}
```

| Member | Rule |
| --- | --- |
| `schemaVersion` | Exactly `1`. |
| `id`, `version`, `package_kind` | Must equal the values of `chick-pkg.toml`. |
| `toml` | Descriptor of the root `chick-pkg.toml` (always category `other`, `preserve = false`). It takes part in the signed digest. |
| `files[]` | Every retained payload file **except** the two metadata files. All five fields (`path`, `fileSize`, `sha256`, `category`, `preserve`) are required. |
| `charts[]` | Exactly one entry per file of category `chart`, with the **same `sha256`**. Otherwise the whole index is rejected (`Chart disagrees with indexed file`). `org_md5` and `org_sha256` are the base-chart hints from `[sabun]` and are omitted when empty. |
| `sabun`, `subpackages[]` | The resolved base binding and child references. Omitted when the TOML declares none. |
| `signature` | The embedded `chick-pkg-sig-v4` signature. Required for IPNS and DNSLink, optional for a fixed CID. Omitted when unsigned, never `null`. |

Two digests are signed. `files_digest` covers `chick-pkg.toml` and every payload file. `charts_digest` covers every chart entry, including its MD5 and its base-chart hints, so these lookup values cannot be altered either. The index itself is not part of `files_digest`. Unknown members are rejected.

The MD5 and base-chart hashes are lookup hints only; a download always re-verifies the requested hash against real bytes. Subscribers keep the verified index, including its signature, as `<dataDir>/indexes/<id>.json` (never inside `ipfs/<name>/`), and a volatile stat cache under `<dataDir>/cache/<id>.json` that only skips re-hashing unchanged managed files. The normative rules are in the repository-only [Package Format spec](https://github.com/N-ISOGE/chick-pkg/blob/main/specs/01-package-format-spec.md#6-derived-package-index--chick-pkg-indexjson) (not part of the bundled docs).

### Transfer Limits

There is no fixed limit on package size, extraction size, file size or file count. The following guards remain:

- `chick-pkg.toml` and `chick-pkg-index.json` are read up to **16 MiB** each.
- Every payload stream must match its declared length and SHA-256.
- The sum of file sizes is overflow-checked, and a download that does not fit the free disk space is refused before it starts.

Updates use 3-way SHA-256 diffing (`MANAGED`, `MODIFIED_BY_USER` → `.orig` backup/preserve, `USER_DELETED`, `UNTRACKED`) and a same-volume, four-stage local recovery journal (`tx.journal` v3: `STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED`). File moves are separate. Recovery restores local state, while remote pin and MFS changes may require operator action.

See also: [Overview & Setup](README.md), [Publishing Guide](publishing.md), [Protocol & CLI](protocol.md), [Architecture & UML](architecture-uml.md), [Release Cutline](release-cutline.md).
