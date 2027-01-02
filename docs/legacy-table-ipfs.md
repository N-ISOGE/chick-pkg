# Legacy Difficulty-Table IPFS Rules

Prior to beatoraja 0.9.0, the built-in `MusicDownloadProcessor` read `ipfs`, `ipfs_diff`, and `org_md5` fields from difficulty tables without a formal specification:
- Only a hardcoded allowlist of table domains was permitted.
- Downloads requested `/api/v0/get` as `tar.gz` from a public gateway (`https://gateway.ipfs.io/`) that no longer exposes RPC endpoints.
- Tar entries were extracted into `ipfs/[Artist]Title` without path-traversal checks and overwrote colliding folders.
- Single-file `ipfs_diff` payloads were written as `<CID>.bms`, breaking `.bmson` diffs.

## How `chick-pkg` Handles Legacy Download Hints

When beatoraja sends a protocol v1 `download` request carrying `hints.ipfs`, `hints.appendIpfs`, and `hints.parentMd5`:

1. **Local Index First:** `chick-pkg` checks all locally indexed packages (`state.packages`) by requested `sha256` or `md5`. If no local match is available, an eligible stored subscription index can supply the song before legacy hints are used. This partial install adds cumulative file pins under `installed_only`, skips `full_pack` seeding with a warning and leaves MFS alone.
2. **Package or Plain-Tree Resolution:**
   - If `hints.ipfs` resolves to a directory that contains both `chick-pkg.toml` and `chick-pkg-index.json`, it is processed as a regular package, and the signature embedded in the index is verified (see [Package Format](package-format.md)). A directory with only one of the two files is refused.
   - A directory with a retired metadata name (`chick-pkg-sig.json`, `chick-pkg.sig.json`, `chick-pkg.json`, `chick-pkg.manifest.json`) is refused. The former `chick-pkg.json` file list is no longer supported. For `chick-pkg-sig.json`, the message asks the publisher to republish with `v0.1.0` or later.
   - For `ipns://<package-k51>` base hints, require a signature from a distinct offline `publisher` delegating to that exact `package` pointer. A package key cannot sign a release.
   - **Existing difficulty-table song directories keep working unchanged.** A directory with none of these metadata names is a plain legacy tree. Where no signature is required, it is listed via `POST /api/v0/ls?arg=<cid>&size=false&resolve-type=true` and fetched via `POST /api/v0/cat` with strict path validation, optional `files/stat` size check, and SHA-256 recording for future 3-way updates (plain legacy trees classify files as `CHART`/`OTHER` without automatic video BGA classification). To subscribe to such a directory by CID, select `full_install` in the GUI Add bar: its default, `index_only`, needs `chick-pkg-index.json`.
3. **Safe Diff Placement (`hints.appendIpfs`):** When requested standalone (without `hints.ipfs`), requires an existing local base folder matching `hints.parentMd5` (refused with `-32002` otherwise). Single-file diff payloads are inspected (skipping optional UTF-8 BOM) to preserve `.bmson` vs `.bms` extensions, and committed charts are indexed in `chartHashIndex`. The placement is a journaled `append` transaction (`tx.journal` v3): the `.orig` backup names and new files are recorded before anything is copied, so an interrupted diff is rolled back by the next recovery.
4. **Node, Seeding & MFS Policy:** Requests use only the configured Kubo RPC node (`gateway_fallback = false` by default). Full base-package fetches are not pinned when `seeding = "none"`; with `seeding = "installed_only"`, installed files and the root are pinned (no MFS); with `seeding = "full_pack"`, the root is pinned and linked under `/chick-pkg/ondemand/<id>` with CID-guarded MFS (see [Protocol & CLI](protocol.md)).
5. **File State & Host Re-Verification:** Fetched files are tracked as `MANAGED` (when **Include BGA** is off, a package's `[bga].include` can exclude non-video BGA as well). `chick-pkg` verifies the requested chart hash in staging before committing standalone `hints.ipfs` / `hints.appendIpfs` downloads and returns absolute paths under `ipfs/`; beatoraja independently re-verifies the chart hash before updating `songdata.db`.

See also: [Overview & Setup](README.md), [Protocol & CLI](protocol.md), [Package Format](package-format.md).
