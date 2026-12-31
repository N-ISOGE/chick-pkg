# Legacy Difficulty-Table IPFS Rules

Prior to beatoraja 0.9.0, the built-in `MusicDownloadProcessor` read `ipfs`, `ipfs_diff`, and `org_md5` fields from difficulty tables without a formal specification:
- Only a hardcoded allowlist of table domains was permitted.
- Downloads requested `/api/v0/get` as `tar.gz` from a public gateway (`https://gateway.ipfs.io/`) that no longer exposes RPC endpoints.
- Tar entries were extracted into `ipfs/[Artist]Title` without path-traversal checks and overwrote colliding folders.
- Single-file `ipfs_diff` payloads were written as `<CID>.bms`, breaking `.bmson` diffs.

## How `chick-pkg` Handles Legacy Download Hints

When beatoraja sends a protocol v1 `download` request carrying `hints.ipfs`, `hints.appendIpfs`, and `hints.parentMd5`:

1. **Local Index First:** `chick-pkg` checks all locally indexed packages (`state.packages`) by requested `sha256` or `md5`. If no local match is available, an eligible stored subscription index can supply the song before legacy hints are used. This partial install adds cumulative file pins under `installed_only`, skips `full_pack` seeding with a warning and leaves MFS alone.
2. **Pure 2-File Package Resolution (`hints.ipfs`):**
   - `hints.ipfs` must resolve to a pure 2-file `chick-pkg` package containing both `chick-pkg-index.json` (`schemaVersion: 1`) and `chick-pkg.toml` (with embedded `chick-pkg-sig-v4` signature verification when `signature` is present; see [Package Format](package-format.md)). Legacy `chick-pkg.json` and unindexed plain-tree package sync are retired in `v0.1.0`.
   - For `ipns://<package-k51>` base hints, a `chick-pkg-sig-v4` signature from a distinct offline `publisher` delegating to that exact `package` pointer is required. A package key cannot sign a release.
   - All file paths undergo strict path validation (including rejecting all 5 reserved metadata names) and SHA-256 verification before committing.
3. **Safe Diff Placement (`hints.appendIpfs`):** When requested standalone (without `hints.ipfs`), requires an existing local base folder matching `hints.parentMd5` (refused with `-32002` otherwise). Single-file diff payloads are inspected (skipping optional UTF-8 BOM) to preserve `.bmson` vs `.bms` extensions, and committed charts are indexed in `chartHashIndex`.
4. **Node, Seeding & MFS Policy:** Requests use only the configured Kubo RPC node (`gateway_fallback = false` by default). Full base-package fetches are not pinned when `seeding = "none"`; with `seeding = "installed_only"`, installed files and the root are pinned (no MFS); with `seeding = "full_pack"`, the root is pinned and linked under `/chick-pkg/ondemand/<id>` with CID-guarded MFS (see [Protocol & CLI](protocol.md)).
5. **File State & Host Re-Verification:** Fetched files are tracked as `MANAGED` (when **Include BGA** is off, the manifest can exclude non-video BGA as well). `chick-pkg` verifies the requested chart hash in staging before committing standalone `hints.ipfs` / `hints.appendIpfs` downloads and returns absolute paths under `ipfs/`; beatoraja independently re-verifies the chart hash before updating `songdata.db`.

See also: [Overview & Setup](README.md), [Protocol & CLI](protocol.md), [Package Format](package-format.md).
